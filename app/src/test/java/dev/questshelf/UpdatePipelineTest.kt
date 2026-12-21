package dev.questshelf

import android.app.Application
import dev.questshelf.data.Game
import dev.questshelf.data.CatalogFormatException
import dev.questshelf.data.RemoteFile
import dev.questshelf.download.FileDownloader
import dev.questshelf.install.AppInstaller
import dev.questshelf.install.InstallProgress
import dev.questshelf.install.InstallResult
import dev.questshelf.install.InstalledVersions
import dev.questshelf.install.ObbInstaller
import dev.questshelf.tasks.GameTaskManager
import dev.questshelf.tasks.FailureKind
import dev.questshelf.tasks.ReadyWhy
import dev.questshelf.tasks.TaskState
import dev.questshelf.update.ApkFacts
import dev.questshelf.update.DownloadFolderRecord
import dev.questshelf.update.InstallRecord
import dev.questshelf.update.InstallRecordStore
import dev.questshelf.update.InstalledFacts
import dev.questshelf.update.PackageFacts
import dev.questshelf.update.RecordedFile
import dev.questshelf.update.SigningFacts
import dev.questshelf.unpack.ReleaseContents
import dev.questshelf.unpack.ReleaseLayout
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger

/**
 * The download-and-install job for updates, with a fake system installer, a fake list of installed
 * apps and a local web server. Files are real (in a temporary folder standing in for Android/obb).
 * PC tests only: nothing here runs the real PackageInstaller.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class UpdatePipelineTest {

    @get:Rule
    val temp = TemporaryFolder()

    private val app = RuntimeEnvironment.getApplication()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val server = MockWebServer()
    private val notices = NoticeBoard()

    private val pkg = "com.beat.game"
    private val main10 = "main.10.$pkg.obb"
    private val main11 = "main.11.$pkg.obb"

    /** What happened, in order: "place:<name>", "install", "remove:<name>". */
    private val events: MutableList<String> = Collections.synchronizedList(mutableListOf())

    /** Bodies the server answers with, by path; and every path asked for. */
    private val bodies = mutableMapOf<String, String>()
    private val requested: MutableList<String> = Collections.synchronizedList(mutableListOf())

    private val obbRoot get() = File(temp.root, "Android/obb")
    private val obbDir get() = File(obbRoot, pkg)

    @Volatile
    private var removeWorks = true

    private val obbInstaller by lazy {
        ObbInstaller(
            obbRoot = { obbRoot },
            move = { from, to ->
                events += "place:${to.name.removeSuffix(".tmp")}"
                from.renameTo(to)
            },
            remove = { file ->
                events += "remove:${file.name}"
                removeWorks && file.delete()
            },
        )
    }

    // ---- the fake system ----

    /** Installed versions as Android would list them; [visible] is what the list shows so far. */
    private inner class FakeVersions : InstalledVersions {
        @Volatile
        var actual: Map<String, Long> = mapOf(pkg to 10L)

        /** How many more refreshes it takes before the list shows [actual]. */
        val lag = AtomicInteger(0)
        val visible = MutableStateFlow<Map<String, Long>>(actual)
        override val versions: StateFlow<Map<String, Long>> = visible

        /** Scans fail: the decision list is empty, as InstalledApps makes it after a failed scan. */
        @Volatile
        var failing = false

        /** Scans made so far. */
        val refreshes = AtomicInteger(0)

        /** Runs before scan n (1 is the first) publishes: something else changes what is installed. */
        @Volatile
        var beforeScan: (Int) -> Unit = {}

        override suspend fun refreshNow() {
            beforeScan(refreshes.incrementAndGet())
            if (failing) {
                visible.value = emptyMap()
                return
            }
            if (lag.getAndDecrement() <= 0) visible.value = actual
        }
    }

    private val installed = FakeVersions()

    /** When Android last installed or updated each package; version 10 long before any file of a test was written. */
    private val updatedAt = java.util.concurrent.ConcurrentHashMap<String, Long>(mapOf(pkg to 1_000L))

    /** What the downloaded APK and the installed copy say about themselves. */
    @Volatile
    private var apkFacts: ApkFacts? = ApkFacts(pkg, 11, SigningFacts(setOf("aaaa"), setOf("aaaa")))

    @Volatile
    private var installedSigning = SigningFacts(setOf("aaaa"), setOf("aaaa"))

    @Volatile
    private var installResult: InstallResult = InstallResult.Success

    /** The content of the APK handed to the system. */
    @Volatile
    private var installedApk: String? = null

    private val installer = object : AppInstaller {
        override fun canInstall() = true
        override suspend fun install(packageName: String, apks: List<File>, progress: InstallProgress): InstallResult {
            events += "install"
            installedApk = apks.single().readText()
            val result = installResult
            if (result == InstallResult.Success) {
                updatedAt[packageName] = System.currentTimeMillis()
                installed.actual = installed.actual + (packageName to (apkFacts?.versionCode ?: 11L))
            }
            return result
        }

        // Each install is answered before it returns: nothing stays with Android.
        override fun hasOpenInstall(packageName: String): Boolean? = false
    }

    /** False: Android cannot be asked about a single package either (both readers say "cannot tell"). */
    @Volatile
    private var factsWork = true

    private val facts = object : PackageFacts {
        override fun readApk(apk: File): ApkFacts? = apkFacts
        override fun installed(packageName: String): InstalledFacts? =
            if (!factsWork) null else installed.actual[packageName]?.let { InstalledFacts(it, installedSigning, updatedAt[packageName]) }
        override fun installerOf(packageName: String): String? = app.packageName
        override fun isInstalled(packageName: String): Boolean? = if (!factsWork) null else packageName in installed.actual
    }

    private val hashes = AtomicInteger(0)

    private val records by lazy { InstallRecordStore(File(temp.root, "private/installed.json"), report = notices::show) }

    private val manager by lazy {
        GameTaskManager(
            context = app,
            scope = scope,
            downloader = FileDownloader(OkHttpClient()),
            apkInstaller = installer,
            obbInstaller = obbInstaller,
            installedApps = installed,
            isAppInForeground = { true },
            headersFor = { emptyMap() },
            notices = notices,
            installRecords = records,
            packageFacts = facts,
            hash = { file, progress ->
                hashes.incrementAndGet()
                FileDownloader.sha256(file, progress)
            },
            installedListTimeoutMs = listTimeoutMs,
        )
    }

    /** Set before the manager is first used. */
    private var listTimeoutMs = 10_000L

    @Before
    fun setUp() {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                requested += path
                val body = bodies[path] ?: return MockResponse().setResponseCode(404)
                return MockResponse().setBody(Buffer().writeUtf8(body))
            }
        }
        server.start()
    }

    @After
    fun tearDown() {
        scope.cancel()
        server.shutdown()
    }

    // ---- helpers ----

    private fun serve(path: String, body: String): RemoteFile {
        bodies[path] = body
        val name = path.substringAfterLast('/')
        return RemoteFile(url = server.url(path).toString(), name = name, size = body.length.toLong(), sha256 = sha(body))
    }

    private fun sha(text: String): String {
        val file = temp.newFile()
        file.writeText(text)
        return FileDownloader.sha256(file)
    }

    private fun game(version: Long, apks: List<RemoteFile>, obbs: List<RemoteFile> = emptyList()) =
        Game(id = "beat", title = "Beat Game", packageName = pkg, versionCode = version, apks = apks, obbs = obbs)

    /** Game data already in Android/obb, as QuestShelf placed it for version 10. */
    private fun placedEarlier(name: String, content: String) {
        val file = File(obbDir, name).apply { parentFile!!.mkdirs(); writeText(content) }
        records.update(pkg) {
            it.copy(
                versionCode = 10,
                placed = it.placed + RecordedFile(name, file.length(), sha(content), file.lastModified()),
            )
        }
    }

    private fun downloadFolder(game: Game) = File(manager.downloadRoot, game.safeId)

    private fun finalState(game: Game): TaskState = runBlocking {
        withTimeout(20_000) {
            manager.tasks.first { tasks ->
                val state = tasks[game.id]?.state
                state != null && !state.isBusy
            }
        }[game.id]!!.state
    }

    // ---- the folder belongs to one version ----

    @Test
    fun aFolderFromAnOlderVersionIsDiscardedBeforeDownloading() {
        val v2Apk = serve("/v2/beat.apk", "NEW")
        val v1 = game(10, listOf(v2Apk.copy(url = server.url("/v1/beat.apk").toString(), sha256 = null)))
        val v2 = game(11, listOf(v2Apk))
        // Version 1's APK finished downloading under the same name and size, with its record.
        downloadFolder(v1).apply { mkdirs() }
        File(downloadFolder(v1), "beat.apk").writeText("OLD")
        File(downloadFolder(v1), DownloadFolderRecord.FILE_NAME).writeText(DownloadFolderRecord.encode(DownloadFolderRecord.recordFor(v1)))

        manager.start(v2)

        assertEquals(TaskState.Done, finalState(v2))
        assertEquals("the old version's file was installed", "NEW", installedApk)
        assertTrue(requested.contains("/v2/beat.apk"))
    }

    @Test
    fun aPartFileFromAnOlderVersionIsNotResumed() {
        val v2Apk = serve("/beat.apk", "NEWER-APK")
        val v1 = game(10, listOf(v2Apk.copy(size = 0, sha256 = null)))
        val v2 = game(11, listOf(v2Apk))
        downloadFolder(v1).apply { mkdirs() }
        File(downloadFolder(v1), "beat.apk.part").writeText("OLD")
        File(downloadFolder(v1), DownloadFolderRecord.FILE_NAME).writeText(DownloadFolderRecord.encode(DownloadFolderRecord.recordFor(v1)))

        manager.start(v2)

        assertEquals(TaskState.Done, finalState(v2))
        assertEquals("NEWER-APK", installedApk)
        assertTrue("the old part was resumed", server.takeRequest().getHeader("Range") == null)
    }

    @Test
    fun aStaleFolderIsNeverRestoredAsReady() {
        val apk = serve("/v2/beat.apk", "NEW")
        val v1 = game(10, listOf(apk.copy(url = server.url("/v1/beat.apk").toString())))
        val v2 = game(11, listOf(apk))
        downloadFolder(v1).apply { mkdirs() }
        File(downloadFolder(v1), "beat.apk").writeText("OLD")
        File(downloadFolder(v1), DownloadFolderRecord.FILE_NAME).writeText(DownloadFolderRecord.encode(DownloadFolderRecord.recordFor(v1)))

        manager.restore(listOf(v2))
        runBlocking { withTimeout(5_000) { notices.pending.first { it.isNotEmpty() } } }

        assertNull(manager.tasks.value[v2.id])
        assertFalse(downloadFolder(v2).exists())
        assertTrue(notices.pending.value.single().message.contains("different version"))
    }

    @Test
    fun aFolderOfTheCurrentVersionIsRestoredAsReady() {
        val apk = serve("/beat.apk", "NEW")
        val v2 = game(11, listOf(apk))
        downloadFolder(v2).apply { mkdirs() }
        File(downloadFolder(v2), "beat.apk").writeText("NEW")
        File(downloadFolder(v2), DownloadFolderRecord.FILE_NAME).writeText(DownloadFolderRecord.encode(DownloadFolderRecord.recordFor(v2)))

        manager.restore(listOf(v2))
        val state = runBlocking { withTimeout(5_000) { manager.tasks.first { it.containsKey(v2.id) } } }[v2.id]!!.state
        assertEquals(TaskState.ReadyToInstall(ReadyWhy.Downloaded), state)
    }

    // ---- the order of an update ----

    @Test
    fun anUpdatePlacesNewGameDataFirstSwapsSameNamedDataAfterTheAppAndRemovesOldDataLast() {
        placedEarlier(main10, "old main data")
        placedEarlier("levels.pak", "old levels")
        val v11 = game(
            11,
            apks = listOf(serve("/beat.apk", "APK 11")),
            obbs = listOf(serve("/$main11", "new main data"), serve("/levels.pak", "new levels")),
        )

        manager.start(v11)

        assertEquals(TaskState.Done, finalState(v11))
        assertEquals(listOf("place:$main11", "install", "place:levels.pak", "remove:$main10"), events.toList())
        assertEquals("new main data", File(obbDir, main11).readText())
        assertEquals("new levels", File(obbDir, "levels.pak").readText())
        assertFalse("the renamed old file was left", File(obbDir, main10).exists())
        assertFalse("the download folder was left", downloadFolder(v11).exists())
        // What QuestShelf installed is on record, so the next update knows these files.
        val record = records.find(pkg)!!
        assertEquals(11L, record.versionCode)
        assertEquals(setOf(main11, "levels.pak"), record.placed.map { it.name }.toSet())
    }

    @Test
    fun aFirstInstallKeepsTheAppFirstOrder() {
        installed.actual = emptyMap()
        installed.visible.value = emptyMap()
        val v11 = game(11, apks = listOf(serve("/beat.apk", "APK 11")), obbs = listOf(serve("/$main11", "data")))

        manager.start(v11)

        assertEquals(TaskState.Done, finalState(v11))
        assertEquals(listOf("install", "place:$main11"), events.toList())
    }

    @Test
    fun unchangedGameDataIsNotDownloadedAgain() {
        placedEarlier(main10, "same data")
        val v11 = game(11, apks = listOf(serve("/beat.apk", "APK 11")), obbs = listOf(serve("/$main10", "same data")))

        manager.start(v11)

        assertEquals(TaskState.Done, finalState(v11))
        assertEquals(listOf("/beat.apk"), requested.toList())
        assertEquals(listOf("install"), events.toList())
        assertEquals("the record vouched for it; nothing needed hashing", 0, hashes.get())
    }

    @Test
    fun gameDataOfUnknownContentIsHashedOnceAndTheResultKept() {
        // Installed by another app: QuestShelf has no record of the file.
        File(obbDir, main10).apply { parentFile!!.mkdirs(); writeText("same data") }
        val v11 = game(11, apks = listOf(serve("/beat.apk", "APK 11")), obbs = listOf(serve("/$main10", "same data")))

        manager.start(v11)

        assertEquals(TaskState.Done, finalState(v11))
        assertEquals(1, hashes.get())
        assertEquals(listOf("/beat.apk"), requested.toList())
        val record = records.find(pkg)!!
        assertEquals(listOf(main10), record.checked.map { it.name })
        assertTrue("it was not placed by QuestShelf", record.placed.isEmpty())
    }

    @Test
    fun gameDataThatTurnsOutDifferentIsDownloaded() {
        File(obbDir, main10).apply { parentFile!!.mkdirs(); writeText("old data!") }
        val v11 = game(11, apks = listOf(serve("/beat.apk", "APK 11")), obbs = listOf(serve("/$main10", "new data!")))

        manager.start(v11)

        assertEquals(TaskState.Done, finalState(v11))
        assertTrue(requested.contains("/$main10"))
        assertEquals("new data!", File(obbDir, main10).readText())
        assertEquals(listOf("install", "place:$main10"), events.toList())
    }

    // ---- cleanup ----

    @Test
    fun oldDataThatCannotBeRemovedIsANoticeNotAFailedUpdate() {
        placedEarlier(main10, "old main data")
        removeWorks = false
        val v11 = game(11, apks = listOf(serve("/beat.apk", "APK 11")), obbs = listOf(serve("/$main11", "new main data")))

        manager.start(v11)

        assertEquals(TaskState.Done, finalState(v11))
        assertTrue(File(obbDir, main10).exists())
        val messages = notices.pending.value.map { it.message }
        assertTrue(messages.toString(), messages.any { it.contains("could not be removed") && it.contains(main10) })
        // Still on record as placed by QuestShelf, so the next update tries again.
        assertTrue(records.find(pkg)!!.placed.any { it.name == main10 })
    }

    // ---- blocked updates ----

    @Test
    fun anUpdateFromAnotherPublisherIsBlockedAndChangesNothing() {
        placedEarlier(main10, "old main data")
        val before = records.find(pkg)
        apkFacts = ApkFacts(pkg, 11, SigningFacts(setOf("ffff"), setOf("ffff")))
        val v11 = game(11, apks = listOf(serve("/beat.apk", "APK 11")), obbs = listOf(serve("/$main11", "new main data")))

        manager.start(v11)

        val state = finalState(v11)
        assertTrue("$state", state is TaskState.Failed && state.message.contains("different publisher"))
        assertTrue((state as TaskState.Failed).message.contains("saves are untouched"))
        assertTrue("known to fail again for this entry", state.blocked)
        assertEquals("nothing may reach the system or Android/obb", emptyList<String>(), events.toList())
        assertEquals("old main data", File(obbDir, main10).readText())
        assertFalse(File(obbDir, main11).exists())
        assertEquals(10L, installed.actual[pkg])
        assertEquals(before, records.find(pkg))
        // The download is kept for Try again / Delete download.
        assertTrue(File(downloadFolder(v11), "beat.apk").isFile)
    }

    @Test
    fun anOlderVersionIsBlockedBeforeTheSystemPrompt() {
        apkFacts = ApkFacts(pkg, 9, SigningFacts(setOf("aaaa"), setOf("aaaa")))
        val v11 = game(11, apks = listOf(serve("/beat.apk", "APK 9")))

        manager.start(v11)

        val state = finalState(v11)
        assertTrue("$state", state is TaskState.Failed && state.message.contains("older version"))
        assertTrue(events.isEmpty())
    }

    @Test
    fun theWrongAppIsBlockedAsAWrongCatalogEntry() {
        apkFacts = ApkFacts("com.other.app", 11, null)
        val v11 = game(11, apks = listOf(serve("/beat.apk", "APK")))

        manager.start(v11)

        val state = finalState(v11)
        assertTrue("$state", state is TaskState.Failed && state.message.contains("library entry"))
        assertTrue(events.isEmpty())
    }

    @Test
    fun anUnreadableApkGoesOnToTheSystem() {
        apkFacts = null
        val v11 = game(11, apks = listOf(serve("/beat.apk", "APK 11")))

        manager.start(v11)

        assertEquals(TaskState.Done, finalState(v11))
        assertEquals(listOf("install"), events.toList())
    }

    @Test
    fun aRefusalFromTheSystemKeepsNewGameDataBesideTheOldAndSaysSo() {
        placedEarlier(main10, "old main data")
        installResult = InstallResult.Failure("refused", isConflict = true, detail = "INSTALL_FAILED_UPDATE_INCOMPATIBLE")
        val v11 = game(11, apks = listOf(serve("/beat.apk", "APK 11")), obbs = listOf(serve("/$main11", "new main data")))

        manager.start(v11)

        val state = finalState(v11)
        assertTrue("$state", state is TaskState.Failed && state.message.contains("saves are untouched"))
        assertTrue("a conflict meets the same file again", (state as TaskState.Failed).blocked)
        assertFalse(state.toString(), state.toString().contains("uninstall", ignoreCase = true))
        // The installed game still finds its own data; nothing old was removed.
        assertEquals("old main data", File(obbDir, main10).readText())
        assertEquals(listOf("place:$main11", "install"), events.toList())
    }

    @Test
    fun aCancelledPromptLeavesAWorkingGameAndCanBeInstalledLater() {
        placedEarlier(main10, "old main data")
        installResult = InstallResult.Cancelled
        val v11 = game(11, apks = listOf(serve("/beat.apk", "APK 11")), obbs = listOf(serve("/$main11", "new main data")))

        manager.start(v11)
        assertEquals(TaskState.ReadyToInstall(ReadyWhy.PromptClosed), finalState(v11))
        assertEquals("old main data", File(obbDir, main10).readText())

        // Install pressed again: the placed file is not downloaded or placed again.
        installResult = InstallResult.Success
        events.clear()
        requested.clear()
        manager.start(v11)

        assertEquals(TaskState.Done, finalState(v11))
        assertEquals(listOf("install", "remove:$main10"), events.toList())
        assertFalse(requested.contains("/$main11"))
    }

    // ---- M1: what is installed changed between deciding and installing ----

    @Test
    fun anUpdateWhoseGameWasUpdatedElsewhereBeforeItsInstallStopsWithoutTouchingAnything() {
        placedEarlier(main10, "old main data")
        val v11 = game(11, apks = listOf(serve("/beat.apk", "APK 11")), obbs = listOf(serve("/$main11", "new main data")))
        // The job decided on the first scan (version 10). Before its install step scans again, the
        // store installs version 12 with its own new data.
        installed.beforeScan = { n ->
            if (n == 2) {
                File(obbDir, "main.12.$pkg.obb").writeText("store data v12")
                installed.actual = installed.actual + (pkg to 12L)
            }
        }

        manager.start(v11)

        val state = finalState(v11)
        assertTrue("$state", state is TaskState.Failed && state.message.contains("changed on the headset"))
        assertFalse("blocked: Try again must work", (state as TaskState.Failed).blocked)
        assertTrue(state.message, state.message.contains("It was build 10") && state.message.contains("build 12 now"))
        assertFalse(state.message, state.message.contains("uninstall", ignoreCase = true))
        // Nothing was placed, handed to Android or removed.
        assertEquals(emptyList<String>(), events.toList())
        assertEquals("old main data", File(obbDir, main10).readText())
        assertEquals("store data v12", File(obbDir, "main.12.$pkg.obb").readText())
        assertFalse(File(obbDir, main11).exists())
        // The download is kept for Try again.
        assertTrue(File(downloadFolder(v11), "beat.apk").isFile)
    }

    @Test
    fun anUpdateWhoseInstallStepCannotCheckWhatIsInstalledStopsWithoutSayingItChanged() {
        placedEarlier(main10, "old main data")
        val v11 = game(11, apks = listOf(serve("/beat.apk", "APK 11")), obbs = listOf(serve("/$main11", "new main data")))
        // The job decided on the first scan (version 10). When its install step scans again, the scan
        // fails and Android cannot be asked about the package either: nothing is known.
        installed.beforeScan = { n ->
            if (n == 2) {
                installed.failing = true
                factsWork = false
            }
        }

        manager.start(v11)

        val state = finalState(v11)
        assertEquals(
            TaskState.Failed(
                "QuestShelf could not check which version of Beat Game is installed just now, so nothing was installed " +
                    "or changed. Press Try again.",
            ),
            state,
        )
        assertEquals(emptyList<String>(), events.toList())
        assertEquals("old main data", File(obbDir, main10).readText())
    }

    // ---- decisions rest on a scan of this run ----

    @Test
    fun withoutAWorkingScanNothingIsRemoved() {
        placedEarlier(main10, "old main data")
        installed.failing = true
        // Android cannot be asked about the one package either: nothing at all is known.
        factsWork = false
        listTimeoutMs = 1_000
        val v11 = game(11, apks = listOf(serve("/beat.apk", "APK 11")), obbs = listOf(serve("/$main11", "new main data")))

        manager.start(v11)

        assertEquals(TaskState.Done, finalState(v11))
        assertEquals("old main data", File(obbDir, main10).readText())
        assertTrue(events.toString(), events.none { it.startsWith("remove:") })
        // Not knowing it is installed, the job keeps the first-install order.
        assertEquals(listOf("install", "place:$main11"), events.toList())
        assertTrue(notices.pending.value.any { it.message.contains("does not show the new version") })
    }

    @Test
    fun withoutAWorkingScanAndroidIsAskedAboutTheOnePackageAndTheUpdateOrderIsKept() {
        placedEarlier(main10, "old main data")
        installed.failing = true
        listTimeoutMs = 1_000
        val v11 = game(11, apks = listOf(serve("/beat.apk", "APK 11")), obbs = listOf(serve("/$main11", "new main data")))

        manager.start(v11)

        assertEquals(TaskState.Done, finalState(v11))
        // Android said version 10 is installed: an update, so new-named data goes in before the app.
        assertEquals(listOf("place:$main11", "install"), events.toList())
        // Decided without the list of installed apps: nothing is removed.
        assertEquals("old main data", File(obbDir, main10).readText())
    }

    @Test
    fun withoutAWorkingScanARefusedDowngradeIsStillExplainedAsOne() {
        installed.failing = true
        installResult = InstallResult.Failure("refused", isInvalid = true, detail = "INSTALL_FAILED_VERSION_DOWNGRADE")
        val v11 = game(11, apks = listOf(serve("/beat.apk", "APK 11")))

        manager.start(v11)

        val state = finalState(v11)
        assertTrue("$state", state is TaskState.Failed && state.message.contains("older than the one installed"))
        assertTrue((state as TaskState.Failed).blocked)
    }

    @Test
    fun aFailureThatMayGoAwayIsNotMarkedBlocked() {
        installResult = InstallResult.Failure("Not enough storage to install")
        val v11 = game(11, apks = listOf(serve("/beat.apk", "APK 11")))

        manager.start(v11)

        val state = finalState(v11)
        assertTrue("$state", state is TaskState.Failed && !state.blocked)
    }

    @Test
    fun withoutAWorkingScanTheAppIsNotInstalledAgainWhenAndroidSaysThisVersionIsThere() {
        // A retry after the app went in but its game data did not: version 11 is already installed,
        // by QuestShelf (it records the version as soon as Android accepts the APK).
        installed.actual = mapOf(pkg to 11L)
        records.update(pkg) { it.copy(versionCode = 11) }
        installed.failing = true
        listTimeoutMs = 1_000
        val v11 = game(11, apks = listOf(serve("/beat.apk", "APK 11")), obbs = listOf(serve("/$main11", "new main data")))

        manager.start(v11)

        assertEquals(TaskState.Done, finalState(v11))
        assertEquals(listOf("place:$main11"), events.toList())
    }

    // ---- game data placed for an update that did not finish ----

    private fun awaitGone(game: Game) {
        runBlocking { withTimeout(10_000) { manager.tasks.first { it[game.id] == null } } }
    }

    /** Version 11 is downloaded and its new-named game data placed, but the user said no to the system prompt. */
    private fun unfinishedUpdate(): Game {
        placedEarlier(main10, "old main data")
        placedEarlier("levels.pak", "old levels")
        installResult = InstallResult.Cancelled
        val v11 = game(11, apks = listOf(serve("/beat.apk", "APK 11")), obbs = listOf(serve("/$main11", "new main data")))
        manager.start(v11)
        assertEquals(TaskState.ReadyToInstall(ReadyWhy.PromptClosed), finalState(v11))
        assertTrue(File(obbDir, main11).isFile)
        return v11
    }

    private fun assertInstalledGameUntouched() {
        assertEquals("old main data", File(obbDir, main10).readText())
        assertEquals("old levels", File(obbDir, "levels.pak").readText())
        val record = records.find(pkg)!!
        assertEquals(10L, record.versionCode)
        assertEquals(setOf(main10, "levels.pak"), record.placed.map { it.name }.toSet())
    }

    @Test
    fun deletingTheDownloadOfAnUnfinishedUpdateRemovesTheGameDataItPlacedAndNothingElse() {
        val v11 = unfinishedUpdate()

        manager.cancel(v11.id)
        awaitGone(v11)

        assertFalse("the unfinished update's game data was left", File(obbDir, main11).exists())
        assertInstalledGameUntouched()
        assertTrue(events.toString(), events.none { it == "remove:$main10" || it == "remove:levels.pak" })
    }

    @Test
    fun deletingItFromTheStoragePageRemovesItToo() {
        placedEarlier(main10, "old main data")
        placedEarlier("levels.pak", "old levels")
        installResult = InstallResult.Failure("refused", isConflict = true, detail = "INSTALL_FAILED_UPDATE_INCOMPATIBLE")
        val v11 = game(11, apks = listOf(serve("/beat.apk", "APK 11")), obbs = listOf(serve("/$main11", "new main data")))
        manager.start(v11)
        assertTrue(finalState(v11) is TaskState.Failed)
        assertTrue(File(obbDir, main11).isFile)

        runBlocking { manager.deleteDownloadFolder(v11.safeId) }

        assertFalse(File(obbDir, main11).exists())
        assertInstalledGameUntouched()
    }

    @Test
    fun aNewCatalogEntryRemovesTheGameDataPlacedForTheOldOne() {
        val v11 = unfinishedUpdate()
        val v12 = game(12, apks = listOf(serve("/v12/beat.apk", "APK 12")), obbs = listOf(serve("/v12/main.12.$pkg.obb", "v12 data")))

        manager.restore(listOf(v12))
        awaitGone(v11)

        assertFalse(File(obbDir, main11).exists())
        assertInstalledGameUntouched()
    }

    @Test
    fun withoutAWorkingScanAbandoningRemovesNothing() {
        val v11 = unfinishedUpdate()
        installed.failing = true

        manager.cancel(v11.id)
        awaitGone(v11)

        assertEquals("new main data", File(obbDir, main11).readText())
        assertInstalledGameUntouched()
    }

    @Test
    fun aFileThatChangedSinceItWasPlacedIsNotRemoved() {
        val v11 = unfinishedUpdate()
        // Something else wrote a file of that name since (the installed game, for example).
        File(obbDir, main11).writeText("written by the installed game")

        manager.cancel(v11.id)
        awaitGone(v11)

        assertEquals("written by the installed game", File(obbDir, main11).readText())
        assertInstalledGameUntouched()
    }

    @Test
    fun gameDataOfAnUnfinishedUpdateIsRecordedAsPendingNotAsTheInstalledGames() {
        unfinishedUpdate()

        val record = records.find(pkg)!!
        assertEquals(setOf(main10, "levels.pak"), record.placed.map { it.name }.toSet())
        val pending = record.pending.single()
        assertEquals(listOf(main11), pending.files.map { it.name })
        assertEquals(10L, pending.installedVersion)
        assertEquals("beat", pending.folder)
    }

    @Test
    fun aRetryReusesThePendingDataAndThenItIsTheInstalledGames() {
        val v11 = unfinishedUpdate()
        installResult = InstallResult.Success
        events.clear()
        requested.clear()

        manager.start(v11)

        assertEquals(TaskState.Done, finalState(v11))
        assertFalse("downloaded again", requested.contains("/$main11"))
        assertTrue(events.none { it == "place:$main11" })
        val record = records.find(pkg)!!
        assertTrue(record.pending.isEmpty())
        assertTrue(record.placed.any { it.name == main11 })
        assertEquals(11L, record.versionCode)
    }

    @Test
    fun abandonedDataThatCannotBeRemovedIsANoticeAndIsTriedAgainLater() {
        val v11 = unfinishedUpdate()
        removeWorks = false

        manager.cancel(v11.id)
        awaitGone(v11)

        assertTrue(File(obbDir, main11).isFile)
        val messages = notices.pending.value.map { it.message }
        assertTrue(messages.toString(), messages.any { it.contains("could not all be removed") && it.contains(main11) })
        assertEquals(listOf(main11), records.find(pkg)!!.pending.single().files.map { it.name })
        assertInstalledGameUntouched()

        // Next time the library is published, the sweep tries again.
        removeWorks = true
        manager.restore(listOf(v11))
        runBlocking { withTimeout(10_000) { while (File(obbDir, main11).exists()) delay(50) } }
        runBlocking { withTimeout(10_000) { while (records.find(pkg)!!.pending.isNotEmpty()) delay(50) } }
        assertInstalledGameUntouched()
    }

    @Test
    fun afterARestartDataOfAnUpdateWhoseDownloadIsGoneIsRemoved() {
        unfinishedUpdate()
        // The app was closed; the download folder was deleted outside QuestShelf (or never came back).
        scope.cancel()
        val restarted = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val again = GameTaskManager(
            context = app, scope = restarted, downloader = FileDownloader(OkHttpClient()), apkInstaller = installer,
            obbInstaller = obbInstaller, installedApps = installed, isAppInForeground = { true }, headersFor = { emptyMap() },
            notices = notices, installRecords = records, packageFacts = facts,
        )
        try {
            assertTrue(File(again.downloadRoot, "beat").deleteRecursively())
            val v11 = game(11, apks = listOf(serve("/beat.apk", "APK 11")), obbs = listOf(serve("/$main11", "new main data")))

            again.restore(listOf(v11))

            runBlocking { withTimeout(10_000) { while (File(obbDir, main11).exists()) delay(50) } }
            assertInstalledGameUntouched()
        } finally {
            restarted.cancel()
        }
    }

    // ---- E2: a notice about a folder without a task names the game, not the folder ----

    private fun restartedManager(restarted: CoroutineScope) = GameTaskManager(
        context = app, scope = restarted, downloader = FileDownloader(OkHttpClient()), apkInstaller = installer,
        obbInstaller = obbInstaller, installedApps = installed, isAppInForeground = { true }, headersFor = { emptyMap() },
        notices = notices, installRecords = records, packageFacts = facts,
    )

    @Test
    fun deletingAFolderWithoutATaskNamesTheGameByItsCatalogTitle() {
        unfinishedUpdate()
        removeWorks = false
        val restarted = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val again = restartedManager(restarted)
            // The catalog now lists the game under another id (and title), so no task comes back
            // for the old folder "beat"; the folder's record still names the package.
            val renamed = Game(id = "beat-deluxe", title = "Beat Deluxe", packageName = pkg, versionCode = 11, apks = listOf(serve("/beat.apk", "APK 11")))
            runBlocking { again.restore(listOf(renamed)).join() }
            assertNull(again.tasks.value["beat"])

            runBlocking { again.deleteDownloadFolder("beat") }

            val messages = notices.pending.value.map { it.message }
            assertTrue(messages.toString(), messages.any { it.contains("unfinished update of Beat Deluxe could not all be removed") })
            assertTrue(messages.toString(), messages.none { it.contains("update of beat ") })
        } finally {
            restarted.cancel()
        }
    }

    @Test
    fun deletingAFolderTheCatalogDoesNotKnowNamesItByItsFolder() {
        unfinishedUpdate()
        removeWorks = false
        val restarted = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            runBlocking { restartedManager(restarted).deleteDownloadFolder("beat") }
            val messages = notices.pending.value.map { it.message }
            assertTrue(messages.toString(), messages.any { it.contains("unfinished update of beat could not all be removed") })
        } finally {
            restarted.cancel()
        }
    }

    @Test
    fun aDownloadThatIsStillThereKeepsItsPendingDataOverARestart() {
        unfinishedUpdate()
        val restarted = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val again = GameTaskManager(
            context = app, scope = restarted, downloader = FileDownloader(OkHttpClient()), apkInstaller = installer,
            obbInstaller = obbInstaller, installedApps = installed, isAppInForeground = { true }, headersFor = { emptyMap() },
            notices = notices, installRecords = records, packageFacts = facts,
        )
        try {
            val v11 = game(11, apks = listOf(serve("/beat.apk", "APK 11")), obbs = listOf(serve("/$main11", "new main data")))
            // Wait for the whole restore, including its sweep of pending game data.
            runBlocking { again.restore(listOf(v11)).join() }
            assertEquals(TaskState.ReadyToInstall(ReadyWhy.Downloaded), again.tasks.value[v11.id]?.state)
            assertTrue(File(obbDir, main11).isFile)
            assertEquals(1, records.find(pkg)!!.pending.size)
        } finally {
            restarted.cancel()
        }
    }

    @Test
    fun ifTheNewVersionGotInstalledAfterAllItsGameDataIsKept() {
        val v11 = unfinishedUpdate()
        // The system prompt went through after all (the app had stopped waiting for it).
        installed.actual = mapOf(pkg to 11L)

        manager.cancel(v11.id)
        awaitGone(v11)

        assertEquals("new main data", File(obbDir, main11).readText())
        assertEquals("old main data", File(obbDir, main10).readText())
        // Now the installed version's data, like any file QuestShelf placed for it.
        val record = records.find(pkg)!!
        assertTrue(record.pending.isEmpty())
        assertTrue(record.placed.any { it.name == main11 })
    }

    @Test
    fun deletingWhileTheSystemPromptIsOpenIsRefusedAndStopThenDeleteRemovesTheDataOnlyOnceAndroidAnswered() {
        placedEarlier(main10, "old main data")
        val prompt = kotlinx.coroutines.CompletableDeferred<InstallResult>()
        val waiting = object : AppInstaller {
            override fun canInstall() = true
            override suspend fun install(packageName: String, apks: List<File>, progress: InstallProgress): InstallResult {
                events += "install"
                // As Android does: the APK is handed over and committed, then the system prompt is
                // shown. Cancelling QuestShelf's side would not withdraw it; only an answer ends it.
                val size = apks.sumOf { it.length() }
                progress.copied(size, size)
                if (!progress.mayCommit()) return InstallResult.Cancelled
                progress.committed { /* This Android ignores a late abandon. */ }
                progress.promptShown()
                return prompt.await()
            }

            override fun hasOpenInstall(packageName: String): Boolean? = !prompt.isCompleted
        }
        val promptManager = GameTaskManager(
            context = app, scope = scope, downloader = FileDownloader(OkHttpClient()), apkInstaller = waiting,
            obbInstaller = obbInstaller, installedApps = installed, isAppInForeground = { true }, headersFor = { emptyMap() },
            notices = notices, installRecords = records, packageFacts = facts,
        )
        val v11 = game(11, apks = listOf(serve("/beat.apk", "APK 11")), obbs = listOf(serve("/$main11", "new main data")))
        promptManager.start(v11)
        runBlocking { withTimeout(10_000) { promptManager.tasks.first { it[v11.id]?.state == TaskState.Installing } } }

        // Stop install, then Delete download, while the prompt is open: the delete is refused, the data stays.
        promptManager.pause(v11.id)
        promptManager.cancel(v11.id)
        assertTrue(notices.pending.value.any { it.message.contains("Android has the install now") && it.message.contains("Nothing was deleted") })
        assertEquals(TaskState.Installing, promptManager.tasks.value[v11.id]?.state)
        assertEquals("new main data", File(obbDir, main11).readText())
        assertEquals(1, records.find(pkg)!!.pending.size)

        // The user closes the prompt: now it is known the update did not go in.
        prompt.complete(InstallResult.Cancelled)
        assertEquals(
            TaskState.ReadyToInstall(ReadyWhy.Stopped),
            runBlocking { withTimeout(10_000) { promptManager.tasks.first { it[v11.id]?.state?.isBusy == false } } }[v11.id]!!.state,
        )
        promptManager.cancel(v11.id)
        runBlocking { withTimeout(10_000) { promptManager.tasks.first { it[v11.id] == null } } }

        assertFalse(File(obbDir, main11).exists())
        assertEquals("old main data", File(obbDir, main10).readText())
        assertEquals(10L, records.find(pkg)!!.versionCode)
    }

    // ---- Done only once the installed list shows it ----

    @Test
    fun doneWaitsForTheListOfInstalledApps() {
        installed.lag.set(3)
        val v11 = game(11, apks = listOf(serve("/beat.apk", "APK 11")))
        val seen = Collections.synchronizedList(mutableListOf<Long?>())
        // Records the installed version the list shows at the moment the task first says Done.
        val watcher = scope.launch {
            manager.tasks.first { it[v11.id]?.state == TaskState.Done }
            seen += installed.versions.value[pkg]
        }

        manager.start(v11)

        assertEquals(TaskState.Done, finalState(v11))
        runBlocking { watcher.join() }
        assertEquals("when Done appeared, the list said", listOf<Long?>(11L), seen.toList())
    }

    // ---- E: a release that arrives in pieces ----

    /** A manager whose library answers that a release is cut into parts. */
    private fun splitManager(running: CoroutineScope, parts: (RemoteFile) -> List<RemoteFile>) = GameTaskManager(
        context = app, scope = running, downloader = FileDownloader(OkHttpClient()), apkInstaller = installer,
        obbInstaller = obbInstaller, installedApps = installed, isAppInForeground = { true }, headersFor = { emptyMap() },
        volumesOf = { file -> parts(file) }, notices = notices, installRecords = records, packageFacts = facts,
    )

    private fun finalStateOn(running: GameTaskManager, game: Game): TaskState = runBlocking {
        withTimeout(20_000) {
            running.tasks.first { tasks ->
                val state = tasks[game.id]?.state
                state != null && !state.isBusy
            }
        }[game.id]!!.state
    }

    @Test
    fun aReleaseThatArrivesInPiecesDownloadsEveryPieceBeforeItInstalls() {
        val first = serve("/beat.7z.001", "PART-ONE")
        val second = serve("/beat.7z.002", "PART-TWO")
        val third = serve("/beat.7z.003", "PART-THREE")
        val v11 = game(11, listOf(first))
        val running = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val tasks = splitManager(running) { listOf(first, second, third) }
        try {
            tasks.start(v11)

            assertEquals("events: " + events, TaskState.Done, finalStateOn(tasks, v11))
            assertTrue("every part was fetched: $requested",
                requested.containsAll(listOf("/beat.7z.001", "/beat.7z.002", "/beat.7z.003")))
            // The folder is gone by now (a finished job cleans it), so the parts are proven by the
            // requests the server saw, and by only the first of them reaching the installer.
            assertTrue("the download folder was cleaned up", File(tasks.downloadRoot, v11.safeId).list()?.isEmpty() != false)
            assertEquals("the first part is what reaches the installer today", "PART-ONE", installedApk)
        } finally {
            running.cancel()
        }
    }

    @Test
    fun aMirrorThatWillNotSayHowManyPartsThereAreEndsTheJobWithWhatItSaid() {
        val first = serve("/beat.7z.001", "PART-ONE")
        val v11 = game(11, listOf(first))
        val running = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val tasks = splitManager(running) { throw CatalogFormatException("vrp.example could not be asked about its files.") }
        try {
            tasks.start(v11)

            val state = finalStateOn(tasks, v11)
            assertTrue("was: $state", state is TaskState.Failed)
            assertTrue((state as TaskState.Failed).message.contains("could not be asked"))
            assertTrue("nothing was downloaded before the parts were known: $requested", requested.isEmpty())
        } finally {
            running.cancel()
        }
    }

    @Test
    fun aSplitReleaseIsHeldToTheSizesOfItsPartsAndNotToTheSizeTheListGave() {
        // The list states a release in whole megabytes, for the archive as a whole; what the mirror
        // hands over is one volume of it (measured live: a row of 107 MB whose .001 is 95,783,841
        // bytes). That number belongs on the library row, nowhere else: a stated file size is held to
        // the byte, so a release promised at its own total would answer "does not match the catalog"
        // every time, and a part already finished on disk could never be seen as finished.
        val listed = serve("/beat.7z.001", "PART-ONE").copy(size = 40L)
        val second = serve("/beat.7z.002", "PART-TWO")
        val v11 = game(11, listOf(listed))
        val running = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val tasks = splitManager(running) { listOf(listed.copy(size = 8L), second) }
        try {
            tasks.start(v11)

            val state = finalStateOn(tasks, v11)
            assertEquals("was: $state", TaskState.Done, state)
            assertTrue(
                "both parts were fetched at their own size: $requested",
                requested.containsAll(listOf("/beat.7z.001", "/beat.7z.002")),
            )
            assertEquals("the first part is what reaches the installer today", "PART-ONE", installedApk)
        } finally {
            running.cancel()
        }
    }

    // ---- F: a release that has to be unpacked before it can be installed ----

    private val packedApk = "Big/Beat.apk"
    private val packedData = "Big/Android/obb/$pkg/$main11"

    /** What the archive's header would answer for this release: an app, its game data, a cover nobody installs. */
    private val packedContents = ReleaseContents.Planned(
        layout = ReleaseLayout.Planned(apk = packedApk, obb = mapOf(packedData to main11), skipped = listOf("Big/cover.jpg")),
        sizes = mapOf(packedApk to 7L, packedData to 8L),
        outputBytes = 15L,
    )

    /**
     * A manager that treats every entry as a release packed in one archive. The archive is read and
     * written by fakes: these tests ask what the *job* does with the answer, in which order, and what it
     * refuses to do at all. The library itself is covered on real split archives by `ReleaseArchiveTest`
     * and `ReleaseUnpackerTest`.
     */
    private fun packedManager(
        running: CoroutineScope,
        parts: List<RemoteFile>,
        contents: ReleaseContents = packedContents,
        write: (volumes: List<File>, targetOf: (name: String) -> File?, onProgress: (Long, Long) -> Unit) -> Unit,
    ) = GameTaskManager(
        context = app, scope = running, downloader = FileDownloader(OkHttpClient()), apkInstaller = installer,
        obbInstaller = obbInstaller, installedApps = installed, isAppInForeground = { true }, headersFor = { emptyMap() },
        volumesOf = { parts }, releasePassword = { "test-password" },
        readContents = { _, _, _ -> contents },
        writeRelease = { _, volumes, targetOf, onProgress -> write(volumes, targetOf, onProgress) },
        notices = notices, installRecords = records, packageFacts = facts, installedListTimeoutMs = listTimeoutMs,
    )

    /**
     * The writer a working job needs: write what the job asks for, at the size the header promised, and
     * remember the names. A file the job asks for that is already in the folder at that size is not asked
     * for at all, which is what [written] shows.
     */
    private fun writer(written: MutableList<String>) =
        { _: List<File>, targetOf: (String) -> File?, progress: (Long, Long) -> Unit ->
            var done = 0L
            listOfNotNull(
                targetOf(packedApk)?.let { "APK-OUT" to it },
                targetOf(packedData)?.let { "DATA-OUT" to it },
            ).forEach { (content, file) ->
                file.parentFile?.mkdirs()
                file.writeText(content)
                written += file.name
                done += content.length
                progress(done, 15)
            }
        }

    @Test
    fun aReleaseIsUnpackedIntoItsFolderAndItsGameDataIsPlacedLikeAnyOther() {
        val first = serve("/beat.7z.001", "PART-ONE")
        val second = serve("/beat.7z.002", "PART-TWO")
        val v11 = game(11, listOf(first))
        val running = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val written = Collections.synchronizedList(mutableListOf<String>())
        val tasks = packedManager(running, listOf(first, second), write = writer(written))
        try {
            tasks.start(v11)

            assertEquals("events: $events", TaskState.Done, finalStateOn(tasks, v11))
            assertTrue("both parts were fetched first: $requested",
                requested.containsAll(listOf("/beat.7z.001", "/beat.7z.002")))
            assertEquals("what the job asked to have written: $written", listOf("Beat.apk", main11), written)
            // Version 11 over 10 is an update, so game data with a new name goes in *before* the APK
            // (installAll's order), and it goes in through ObbInstaller rather than a new path.
            assertTrue("order of events: $events", events.indexOf("place:$main11") in 0 until events.indexOf("install"))
            assertEquals("the app written out of the release, not the archive part", "APK-OUT", installedApk)
            assertEquals("DATA-OUT", File(obbDir, main11).readText())
            assertTrue("the folder, archive and unpacked files alike, went with the finished job",
                File(tasks.downloadRoot, v11.safeId).list()?.isEmpty() != false)
        } finally {
            running.cancel()
        }
    }

    @Test
    fun aReleaseQuestShelfCannotUnpackFailsBeforeAByteIsWrittenAndKeepsItsDownload() {
        val first = serve("/beat.7z.001", "PART-ONE")
        val v11 = game(11, listOf(first))
        val running = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        var askedToWrite = false
        val tasks = packedManager(
            running, listOf(first),
            contents = ReleaseContents.Refused(
                "This release brings its own save data in Android/data, which QuestShelf cannot put in place. " +
                    "Nothing was changed.",
            ),
            write = { _, _, _ -> askedToWrite = true },
        )
        try {
            tasks.start(v11)

            val state = finalStateOn(tasks, v11)
            assertTrue("was: $state", state is TaskState.Failed && state.blocked)
            assertTrue((state as TaskState.Failed).message.contains("Nothing was changed"))
            assertFalse("the archive was never opened for writing", askedToWrite)
            assertTrue("nothing was placed or installed: $events", events.isEmpty())
            assertEquals("PART-ONE", File(File(tasks.downloadRoot, v11.safeId), "beat.7z.001").readText())
        } finally {
            running.cancel()
        }
    }

    @Test
    fun aReleaseWhoseFilesWouldNotFitStopsBeforeWritingAndKeepsWhatItDownloaded() {
        val first = serve("/beat.7z.001", "PART-ONE")
        val v11 = game(11, listOf(first))
        val running = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        var askedToWrite = false
        // More room than any headset has, so the check is against the real free space of the folder.
        val huge = packedContents.copy(outputBytes = 20L * 1024 * 1024 * 1024 * 1024)
        val tasks = packedManager(running, listOf(first), contents = huge, write = { _, _, _ -> askedToWrite = true })
        try {
            tasks.start(v11)

            val state = finalStateOn(tasks, v11)
            assertTrue("was: $state", state is TaskState.Failed && state.kind == FailureKind.NotEnoughSpace)
            assertTrue((state as TaskState.Failed).message.contains("unpack"))
            assertFalse("nothing was written for a release that will not fit", askedToWrite)
            assertTrue("nothing was placed or installed: $events", events.isEmpty())
            assertEquals("PART-ONE", File(File(tasks.downloadRoot, v11.safeId), "beat.7z.001").readText())
        } finally {
            running.cancel()
        }
    }

    /**
     * An interrupted job must not have to write the release out again. Nothing is installed, so a fresh
     * install leaves both unpacked files in the folder (game data of a first install goes in after the
     * APK, and this install never got that far). Then the app is deleted, as a job cut off between two
     * files would leave it: the next job asks for that one and not for the other.
     */
    @Test
    fun aFileAlreadyWrittenOutOfTheArchiveIsNotWrittenAgain() {
        val first = serve("/beat.7z.001", "PART-ONE")
        val v11 = game(11, listOf(first))
        installed.actual = emptyMap()
        val running = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        installResult = InstallResult.Cancelled
        val firstRun = Collections.synchronizedList(mutableListOf<String>())
        val tasks = packedManager(running, listOf(first), write = writer(firstRun))
        try {
            tasks.start(v11)

            assertEquals(TaskState.ReadyToInstall(ReadyWhy.PromptClosed), finalStateOn(tasks, v11))
            assertEquals("both files came out", listOf("Beat.apk", main11), firstRun)
            val folder = File(tasks.downloadRoot, v11.safeId)
            assertTrue("the cut-off job kept its downloaded release", File(folder, "beat.7z.001").isFile)
            File(folder, "Beat.apk").delete()

            // The same job again: only the file that is not there at the size the archive promises is
            // asked for. A five-gigabyte release must not be written out twice.
            installResult = InstallResult.Success
            val secondRun = Collections.synchronizedList(mutableListOf<String>())
            val again = packedManager(running, listOf(first), write = writer(secondRun))
            again.start(v11)

            assertEquals("events: $events", TaskState.Done, finalStateOn(again, v11))
            assertEquals("only what was missing was written: $secondRun", listOf("Beat.apk"), secondRun)
            assertEquals("APK-OUT", installedApk)
            // A first install places its game data after the app is installed (installAll's order).
            assertTrue("order of events: $events", events.indexOf("install") in 0 until events.indexOf("place:$main11"))
            assertEquals("DATA-OUT", File(obbDir, main11).readText())
        } finally {
            running.cancel()
        }
    }

    /**
     * A game looks its own data up by name, so a name the catalog's file-name rules would clean up is a
     * release QuestShelf must not install rather than one it installs with the data renamed. The APK's own
     * name may still be cleaned, because nothing reads it after the install - which is why only this half
     * is refused.
     */
    /**
     * A release whose game data carries brackets was refused here on a real headset, which is how the
     * name rule came to be a blacklist of what cannot be a file name rather than a list of safe ASCII
     * characters (measured: `localizations-asset-tables-arabic(ar)_assets_all.obb`, one of the data
     * files of a 7 GB release). Brackets, spaces, brackets again and accented letters are kept as they
     * are, and written under exactly that name - a game would not find data that had been renamed.
     */
    @Test
    fun gameDataNamedWithBracketsOrAccentsIsWrittenUnderExactlyThatName() {
        val first = serve("/beat.7z.001", "PART-ONE")
        val v11 = game(11, listOf(first))
        val running = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val dataName = "localizations-asset-tables-arabic(ar)_assets_all.obb"
        val written = Collections.synchronizedList(mutableListOf<String>())
        val awkward = packedContents.copy(
            layout = ReleaseLayout.Planned(apk = packedApk, obb = mapOf(packedData to dataName), skipped = emptyList()),
        )
        val tasks = packedManager(running, listOf(first), contents = awkward, write = writer(written))
        try {
            tasks.start(v11)

            val state = finalStateOn(tasks, v11)
            assertEquals("was: $state", TaskState.Done, state)
            assertEquals("written under its own name: $written", listOf("Beat.apk", dataName), written.toList())
            assertTrue("the release's own data name was placed: $events", events.any { it.startsWith("place:") })
        } finally {
            running.cancel()
        }
    }

    @Test
    fun gameDataNamedWithCharactersQuestShelfCannotUseIsRefusedRatherThanRenamed() {
        val first = serve("/beat.7z.001", "PART-ONE")
        val v11 = game(11, listOf(first))
        val running = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        var askedToWrite = false
        val awkward = packedContents.copy(
            layout = ReleaseLayout.Planned(
                apk = packedApk,
                obb = mapOf(packedData to "main.11:old.$pkg.obb"),
                skipped = emptyList(),
            ),
        )
        val tasks = packedManager(running, listOf(first), contents = awkward, write = { _, _, _ -> askedToWrite = true })
        try {
            tasks.start(v11)

            val state = finalStateOn(tasks, v11)
            assertTrue("was: $state", state is TaskState.Failed && state.blocked)
            assertTrue((state as TaskState.Failed).message.contains("cannot use"))
            assertTrue(state.message.contains("Nothing was changed"))
            assertFalse("nothing was written for a name that would have been changed", askedToWrite)
            assertTrue("nothing was placed or installed: $events", events.isEmpty())
        } finally {
            running.cancel()
        }
    }

}
