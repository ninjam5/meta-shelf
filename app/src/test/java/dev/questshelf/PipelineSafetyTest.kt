package dev.questshelf

import android.app.Application
import dev.questshelf.data.Game
import dev.questshelf.data.RemoteFile
import dev.questshelf.download.FileDownloader
import dev.questshelf.install.AppInstaller
import dev.questshelf.install.InstallProgress
import dev.questshelf.install.InstallResult
import dev.questshelf.install.InstalledApp
import dev.questshelf.install.InstalledLedger
import dev.questshelf.install.InstalledVersions
import dev.questshelf.install.ObbInstaller
import dev.questshelf.storage.StorageRepository
import dev.questshelf.tasks.DeleteRefusal
import dev.questshelf.tasks.FailureKind
import dev.questshelf.tasks.deleteRefusedReason
import dev.questshelf.tasks.deleteRefusedText
import dev.questshelf.tasks.FinishStep
import dev.questshelf.tasks.GameTask
import dev.questshelf.tasks.GameTaskManager
import dev.questshelf.tasks.ReadyWhy
import dev.questshelf.tasks.TaskState
import dev.questshelf.ui.measuredFraction
import dev.questshelf.update.ApkFacts
import dev.questshelf.update.DownloadFolderRecord
import dev.questshelf.update.InstallRecord
import dev.questshelf.update.InstallRecordStore
import dev.questshelf.update.InstalledFacts
import dev.questshelf.update.PackageFacts
import dev.questshelf.update.RecordedFile
import dev.questshelf.update.SigningFacts
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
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
import java.io.IOException
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * The job's safety around Android's installer, game data and stops, driving the real
 * [GameTaskManager] against fakes that behave like Android does as far as QuestShelf can see it:
 * a committed install stays with Android until its prompt is answered (cancelling QuestShelf's
 * side does not withdraw it, and the prompt can still be confirmed later), the list of installed
 * apps changes only when a scan runs, and files are real (a temporary folder stands in for
 * Android/obb). No test waits a fixed time: each waits for a condition. PC tests only.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class PipelineSafetyTest {

    @get:Rule
    val temp = TemporaryFolder()

    private val app = RuntimeEnvironment.getApplication()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val server = MockWebServer()
    private val notices = NoticeBoard()

    private val pkg = "com.beat.game"
    private val main10 = "main.10.$pkg.obb"
    private val main11 = "main.11.$pkg.obb"

    private val obbRoot get() = File(temp.root, "Android/obb")
    private val obbDir get() = File(obbRoot, pkg)

    /** What the server answers, by path (a path missing here is a 404), and every path asked for. */
    private val answers = ConcurrentHashMap<String, (RecordedRequest) -> MockResponse>()
    private val requested: MutableList<String> = Collections.synchronizedList(mutableListOf())

    /** What happened on the headset, in order: "place:<name>", "remove:<name>". */
    private val events: MutableList<String> = Collections.synchronizedList(mutableListOf())

    /** Every state each task was set to, in order, as the manager reports it. */
    private val history: MutableList<Pair<String, TaskState>> = Collections.synchronizedList(mutableListOf())

    private fun states(id: String) = synchronized(history) { history.filter { it.first == id }.map { it.second } }

    // ---- Android, as far as QuestShelf can see it ----

    /** Installed versions as Android would list them; [visible] is what the last scan published. */
    private inner class FakeVersions : InstalledVersions {
        @Volatile
        var actual: Map<String, Long> = mapOf("android" to 34L, pkg to 10L)
        val visible = MutableStateFlow(actual)
        override val versions: StateFlow<Map<String, Long>> = visible
        override suspend fun refreshNow() {
            visible.value = actual
        }
    }

    private val installed = FakeVersions()

    /**
     * When Android last installed or updated each package (`PackageInfo.lastUpdateTime`). Version 10
     * was installed long before any file of a test was written.
     */
    private val updatedAt = ConcurrentHashMap<String, Long>(mapOf(pkg to 1_000L))

    /** The installer Android names for every package; QuestShelf unless a test says otherwise. */
    @Volatile
    private var installerName: String? = null

    /** Android names no installer at all (adb, SideQuest, or a system that does not say). */
    @Volatile
    private var noInstallerNamed = false

    /** The version each package's new APK installs as (what the downloaded file says about itself). */
    private val newVersion = ConcurrentHashMap<String, Long>()

    /**
     * Android's installer. Each install is handed over and committed, then waits for its prompt to
     * be answered. Cancelling the caller does not withdraw a committed session (Android may ignore
     * a late abandon): the prompt stays and can still be confirmed, which installs the app.
     */
    private inner class AndroidInstaller : AppInstaller {
        /** The user answers every prompt with Yes at once. */
        @Volatile
        var answerAtOnce = true

        /** The system shows a prompt (false: a silent update, which completes on its own). */
        @Volatile
        var showsPrompt = true

        private val open = ConcurrentHashMap<String, CompletableDeferred<Boolean>>()
        val handedOver: MutableList<String> = Collections.synchronizedList(mutableListOf())

        /** How often QuestShelf asked Android to drop a committed session. */
        val abandonRequests = MutableStateFlow(0)

        /** Whether QuestShelf is allowed to install apps ("Install unknown apps"); set per test. */
        @Volatile
        var canInstallAllowed = true

        override fun canInstall() = canInstallAllowed

        /** Android drops a committed session when asked (as it may); by default it ignores the request. */
        @Volatile
        var honoursAbandon = false

        /** Runs once the APK is copied, just before QuestShelf is asked whether it may commit. */
        @Volatile
        var beforeCommit: (() -> Unit)? = null

        /** Runs after the session is committed and before QuestShelf is told how to ask Android to drop it. */
        @Volatile
        var betweenCommitAndAbandonHandle: (() -> Unit)? = null

        override suspend fun install(packageName: String, apks: List<File>, progress: InstallProgress): InstallResult {
            val size = apks.sumOf { it.length() }
            progress.copied(size, size)
            beforeCommit?.invoke()
            if (!progress.mayCommit()) return InstallResult.Cancelled
            // Committed: from here only an answer to the prompt ends it.
            val answer = CompletableDeferred<Boolean>()
            open[packageName] = answer
            handedOver += packageName
            betweenCommitAndAbandonHandle?.invoke()
            progress.committed {
                abandonRequests.update { it + 1 }
                if (honoursAbandon) open.remove(packageName)?.complete(false)
            }
            if (showsPrompt) progress.promptShown()
            if (answerAtOnce) confirm(packageName)
            return if (answer.await()) InstallResult.Success else InstallResult.Cancelled
        }

        override fun hasOpenInstall(packageName: String): Boolean? = open.containsKey(packageName)

        /** The user closes the prompt: Android drops the install, nothing changes. */
        fun decline(packageName: String = pkg) {
            open.remove(packageName)!!.complete(false)
        }

        /** The user confirms the prompt (or a silent update completes): the app is installed, whoever still listens. */
        fun confirm(packageName: String = pkg) {
            updatedAt[packageName] = System.currentTimeMillis()
            installed.actual = installed.actual + (packageName to (newVersion[packageName] ?: 1L))
            open.remove(packageName)!!.complete(true)
        }
    }

    private val android = AndroidInstaller()

    @Volatile
    private var readApkStarted: CountDownLatch? = null

    private val facts = object : PackageFacts {
        override fun readApk(apk: File): ApkFacts? {
            readApkStarted?.let {
                it.countDown()
                // Reading a huge APK: only a stop ends it.
                Thread.sleep(Long.MAX_VALUE)
            }
            val packageName = apk.parentFile!!.name.let { folder -> games[folder]?.packageName } ?: return null
            val version = newVersion[packageName] ?: return null
            return ApkFacts(packageName, version, SigningFacts(setOf("aaaa"), setOf("aaaa")))
        }

        override fun installed(packageName: String): InstalledFacts? =
            installed.actual[packageName]?.let { InstalledFacts(it, SigningFacts(setOf("aaaa"), setOf("aaaa")), updatedAt[packageName]) }

        override fun installerOf(packageName: String): String? = if (noInstallerNamed) null else installerName ?: app.packageName
        override fun isInstalled(packageName: String): Boolean? = packageName in installed.actual
    }

    /** Games by folder, so the fake can say which package a downloaded APK is. */
    private val games = ConcurrentHashMap<String, Game>()

    // ---- the headset's storage ----

    /** While set, moving game data into Android/obb waits for it (a multi-gigabyte copy). */
    @Volatile
    private var holdPlacing: CountDownLatch? = null

    /** Moving this file into Android/obb fails (a disk error). */
    @Volatile
    private var failPlacing: String? = null

    private val obbInstaller by lazy {
        ObbInstaller(
            obbRoot = { obbRoot },
            move = { from, to ->
                val name = to.name.removeSuffix(".tmp")
                events += "place:$name"
                if (name == failPlacing) throw IOException("disk error while placing $name")
                holdPlacing?.await(30, TimeUnit.SECONDS)
                from.renameTo(to)
            },
            remove = { file ->
                events += "remove:${file.name}"
                file.delete()
            },
        )
    }

    private val records by lazy { InstallRecordStore(File(temp.root, "private/installed.json"), report = notices::show) }

    /** The install record as it was each time a download folder was deleted. */
    private val recordWhenFolderDeleted: MutableList<InstallRecord?> = Collections.synchronizedList(mutableListOf())

    /** The install record as it was when the task first said it waits for Android's list. */
    @Volatile
    private var recordWhenConfirming: InstallRecord? = null

    /** Hashing game data already on the headset; replaced per test. */
    @Volatile
    private var checkHash: (File, (Long) -> Unit) -> String = { file, progress -> FileDownloader.sha256(file, progress) }

    /** Hashing a finished download; replaced per test. */
    @Volatile
    private var downloadHash: (File, (Long) -> Unit) -> String = { file, progress -> FileDownloader.sha256(file, progress) }

    @Volatile
    private var onScreen = true

    /** While set, the next folder delete waits for it (a large download being deleted); [deleteStarted] says it began. */
    @Volatile
    private var holdDelete: CountDownLatch? = null

    @Volatile
    private var deleteStarted: CountDownLatch? = null

    private fun newManager(scope: CoroutineScope) = GameTaskManager(
        context = app,
        scope = scope,
        downloader = FileDownloader(OkHttpClient()) { file, progress -> downloadHash(file, progress) },
        apkInstaller = android,
        obbInstaller = obbInstaller,
        installedApps = installed,
        isAppInForeground = { onScreen },
        headersFor = { emptyMap() },
        notices = notices,
        installRecords = records,
        packageFacts = facts,
        deleteTree = { dir ->
            recordWhenFolderDeleted += records.find(pkg)
            holdDelete?.let { hold ->
                holdDelete = null
                deleteStarted?.countDown()
                hold.await(30, TimeUnit.SECONDS)
            }
            dir.deleteRecursively()
        },
        hash = { file, progress -> checkHash(file, progress) },
        installedListTimeoutMs = 5_000,
        retryDelayMs = 1,
        installWaitPollMs = 20,
        onStateChange = { id, state ->
            history += id to state
            if (state == TaskState.Finishing(FinishStep.ConfirmingInstall) && recordWhenConfirming == null) {
                recordWhenConfirming = records.find(pkg)
            }
        },
    )

    /** A manager whose downloads go through [fetch] instead of a web server. */
    private fun managerWithFetch(
        fetch: suspend (RemoteFile, File, Map<String, String>, (Long, Long) -> Unit, (Long, Long) -> Unit) -> Unit,
    ) = GameTaskManager(
        context = app,
        scope = scope,
        downloader = FileDownloader(OkHttpClient()),
        apkInstaller = android,
        obbInstaller = obbInstaller,
        installedApps = installed,
        isAppInForeground = { onScreen },
        headersFor = { emptyMap() },
        notices = notices,
        installRecords = records,
        packageFacts = facts,
        retryDelayMs = 1,
        onStateChange = { id, state -> history += id to state },
        fetch = fetch,
    )

    private val m by lazy { newManager(scope) }

    @Before
    fun setUp() {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                requested += path
                return answers[path]?.invoke(request) ?: MockResponse().setResponseCode(404)
            }
        }
        server.start()
        newVersion[pkg] = 11
    }

    @After
    fun tearDown() {
        scope.cancel()
        server.shutdown()
    }

    // ---- helpers ----

    private fun sha(text: String): String = FileDownloader.sha256(temp.newFile().apply { writeText(text) })

    private fun serve(path: String, body: String, withSha: Boolean = true): RemoteFile {
        answers[path] = { MockResponse().setBody(Buffer().writeUtf8(body)) }
        return RemoteFile(
            url = server.url(path).toString(),
            name = path.substringAfterLast('/'),
            size = body.length.toLong(),
            sha256 = if (withSha) sha(body) else null,
        )
    }

    private fun game(
        version: Long,
        apks: List<RemoteFile>,
        obbs: List<RemoteFile> = emptyList(),
        id: String = "beat",
        packageName: String = pkg,
    ) = Game(id = id, title = id.replaceFirstChar { it.uppercase() } + " Game", packageName = packageName, versionCode = version, apks = apks, obbs = obbs)
        .also { games[it.safeId] = it }

    /** Game data already in Android/obb, as QuestShelf placed it when it installed version 10. */
    private fun placedEarlier(name: String, content: String) {
        val file = File(obbDir, name).apply { parentFile!!.mkdirs(); writeText(content) }
        records.update(pkg) {
            it.copy(versionCode = 10, placed = it.placed + RecordedFile(name, file.length(), sha(content), file.lastModified()))
        }
    }

    /** A download folder holding every file of [game], complete, as an earlier run left it. */
    private fun downloaded(game: Game, contents: Map<String, String>) {
        val dir = File(m.downloadRoot, game.safeId).apply { mkdirs() }
        for ((name, text) in contents) File(dir, name).writeText(text)
        File(dir, DownloadFolderRecord.FILE_NAME).writeText(DownloadFolderRecord.encode(DownloadFolderRecord.recordFor(game)))
    }

    private fun task(id: String, timeoutMs: Long = 10_000, test: (GameTask?) -> Boolean): GameTask? =
        runBlocking { withTimeout(timeoutMs) { m.tasks.first { test(it[id]) } } }[id]

    private fun finalState(id: String, timeoutMs: Long = 20_000): TaskState =
        task(id, timeoutMs) { it != null && !it.state.isBusy }!!.state

    /** A Stop was dealt with: the job ended, or QuestShelf asked Android to drop the install it holds. */
    private fun awaitStopHandled(id: String) {
        runBlocking {
            withTimeout(10_000) {
                combine(m.tasks, android.abandonRequests) { tasks, asked -> tasks[id]?.state?.isBusy != true || asked > 0 }.first { it }
            }
        }
    }

    /** Hashing a multi-gigabyte file: only a stop ends it (each block reports, and the report checks for one). */
    private fun hashUntilStopped(progress: (Long) -> Unit): Nothing {
        while (true) {
            progress(0)
            Thread.sleep(5)
        }
    }

    // ---- F1: once Android installed the app, the job runs to its end ----

    @Test
    fun deletingWhileGameDataIsPlacedAfterTheInstallCannotCutTheInstallShort() {
        installed.actual = mapOf("android" to 34L)
        installed.visible.value = installed.actual
        newVersion[pkg] = 1
        val first = game(
            1,
            apks = listOf(serve("/beat.apk", "APK 1")),
            obbs = listOf(serve("/main.1.$pkg.obb", "data one"), serve("/extra.pak", "extra data")),
        )
        val gate = CountDownLatch(1)
        holdPlacing = gate

        m.start(first)
        task(first.id) { it?.state is TaskState.PlacingData }
        // Delete download on the game page, and Delete on the Storage page, while the data is moved.
        m.cancel(first.id)
        val fromStorage = scope.async(start = CoroutineStart.UNDISPATCHED) {
            runCatching { m.deleteDownloadFolder(first.safeId) }.exceptionOrNull()
        }
        gate.countDown()

        val refused = runBlocking { withTimeout(10_000) { fromStorage.await() } }
        assertEquals(TaskState.Done, finalState(first.id))
        assertEquals("data one", File(obbDir, "main.1.$pkg.obb").readText())
        assertEquals("extra data", File(obbDir, "extra.pak").readText())
        assertEquals(1L, records.find(pkg)?.versionCode)
        assertEquals(setOf("main.1.$pkg.obb", "extra.pak"), records.find(pkg)!!.placed.map { it.name }.toSet())
        assertTrue("the Storage page's delete was not refused: $refused", refused is IOException && refused.message.orEmpty().contains("being installed"))
        assertNotNull(notices.pending.value.firstOrNull { it.message.contains("Nothing was deleted") })
    }

    // ---- F2: a stop after the APK was committed does not pretend the install stopped ----

    @Test
    fun stopThenDeleteWhileAndroidStillHoldsTheInstallKeepsItsGameDataAndFinishesWhenConfirmed() {
        placedEarlier(main10, "old main data")
        android.answerAtOnce = false
        val v11 = game(11, apks = listOf(serve("/beat.apk", "APK 11")), obbs = listOf(serve("/$main11", "new main data")))

        m.start(v11)
        task(v11.id) { it?.state == TaskState.Installing }
        // Stop install, then Delete download, while the system prompt is still open somewhere.
        m.pause(v11.id)
        awaitStopHandled(v11.id)
        m.cancel(v11.id)
        // The delete has been dealt with: done (the task is gone) or refused with a reason.
        runBlocking {
            withTimeout(10_000) {
                combine(m.tasks, notices.pending) { tasks, told ->
                    tasks[v11.id] == null || told.any { it.message.contains("Nothing was deleted") }
                }.first { it }
            }
        }
        // The user finds the prompt and confirms it: Android installs version 11.
        android.confirm()

        runBlocking { withTimeout(20_000) { m.tasks.first { it[v11.id] == null || it[v11.id]?.state == TaskState.Done } } }
        assertTrue("the new version's game data was deleted", File(obbDir, main11).isFile)
        assertEquals("new main data", File(obbDir, main11).readText())
        assertEquals(TaskState.Done, m.tasks.value[v11.id]?.state)
        val record = records.find(pkg)!!
        assertEquals(11L, record.versionCode)
        assertTrue(record.placed.any { it.name == main11 })
        assertTrue("it said the install stopped", states(v11.id).none { it == TaskState.ReadyToInstall(ReadyWhy.Stopped) })
    }

    @Test
    fun deletingOnTheStoragePageWhileAndroidHoldsTheInstallThrowsAndTouchesNothing() {
        placedEarlier(main10, "old main data")
        android.answerAtOnce = false
        val v11 = game(11, apks = listOf(serve("/beat.apk", "APK 11")), obbs = listOf(serve("/$main11", "new main data")))
        m.start(v11)
        task(v11.id) { it?.state == TaskState.Installing }

        val refused = runCatching { runBlocking { m.deleteDownloadFolder(v11.safeId) } }.exceptionOrNull()

        // The Storage page shows "Could not delete the download of X: <reason>" for a throw, and
        // "Deleted ..." only when it returns.
        assertTrue("$refused", refused is IOException)
        assertTrue(refused!!.message, refused.message!!.contains("Nothing was deleted"))
        assertTrue(File(m.downloadRoot, "${v11.safeId}/beat.apk").isFile)
        assertTrue(File(obbDir, main11).isFile)
        assertEquals(TaskState.Installing, m.tasks.value[v11.id]?.state)

        // The install goes on as usual once the user answers.
        android.confirm()
        assertEquals(TaskState.Done, finalState(v11.id))
    }

    @Test
    fun aSilentUpdateStoppedAfterItWasHandedOverEndsAsInstalled() {
        android.answerAtOnce = false
        android.showsPrompt = false
        val v11 = game(11, apks = listOf(serve("/beat.apk", "APK 11")))

        m.start(v11)
        task(v11.id) { val s = it?.state; s is TaskState.HandingOver && s.totalBytes > 0 && s.doneBytes == s.totalBytes }
        m.pause(v11.id)
        awaitStopHandled(v11.id)
        // Android completes the update anyway.
        android.confirm()

        assertEquals(TaskState.Done, finalState(v11.id))
        assertTrue(states(v11.id).none { it == TaskState.ReadyToInstall(ReadyWhy.Stopped) })
    }

    @Test
    fun gameDataIsKeptWhileAnInstallHandedOverBeforeARestartIsStillOpen() {
        placedEarlier(main10, "old main data")
        android.answerAtOnce = false
        val v11 = game(11, apks = listOf(serve("/beat.apk", "APK 11")), obbs = listOf(serve("/$main11", "new main data")))
        m.start(v11)
        task(v11.id) { it?.state == TaskState.Installing }
        // QuestShelf is closed while the system prompt is open; the prompt stays.
        scope.cancel()
        val restarted = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val again = newManager(restarted)
            // The download folder was deleted outside QuestShelf.
            assertTrue(File(again.downloadRoot, v11.safeId).deleteRecursively())

            runBlocking { again.restore(listOf(v11)).join() }
            assertTrue("removed while Android still held the install", File(obbDir, main11).isFile)
            assertEquals(1, records.find(pkg)!!.pending.size)

            // The user confirms the old prompt; the next sweep sees version 11 and keeps its data.
            android.confirm()
            runBlocking { again.restore(listOf(v11)).join() }
            assertEquals("new main data", File(obbDir, main11).readText())
            assertTrue(records.find(pkg)!!.pending.isEmpty())
            assertTrue(records.find(pkg)!!.placed.any { it.name == main11 })
        } finally {
            restarted.cancel()
        }
    }

    // ---- F3: a server that restarts every attempt from zero cannot loop forever ----

    @Test
    fun aServerThatStartsOverOnEveryAttemptRunsOutOfRetries() {
        val body = "x".repeat(64 * 1024)
        // Always the whole file from the start, and the connection always drops half way.
        answers["/loop.apk"] = { MockResponse().setBody(Buffer().writeUtf8(body)).setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY) }
        val g = game(1, apks = listOf(RemoteFile(url = server.url("/loop.apk").toString(), name = "loop.apk", size = body.length.toLong())), id = "loop", packageName = "com.example.loop")

        m.start(g)

        val end = finalState(g.id, timeoutMs = 30_000)
        assertTrue("$end", end is TaskState.Failed)
        assertTrue("${requested.size} attempts", requested.size <= GameTaskManager.MAX_RETRIES + 1)
    }

    // ---- F4: game data without an app file never replaces another app's data ----

    @Test
    fun aGameDataOnlyEntryCannotReplaceTheDataOfAGameQuestShelfDidNotInstall() {
        // Version 10 was installed by another app, with its own game data; QuestShelf has no record of it.
        File(obbDir, main10).apply { parentFile!!.mkdirs(); writeText("the game's own data") }
        val dataOnly = game(11, apks = emptyList(), obbs = listOf(serve("/$main11", "someone else's data")))

        m.start(dataOnly)

        val end = finalState(dataOnly.id)
        assertTrue("$end", end is TaskState.Failed && end.blocked)
        assertEquals("the game's own data", File(obbDir, main10).readText())
        assertFalse(File(obbDir, main11).exists())
        assertTrue("downloaded anyway: $requested", requested.isEmpty())
        assertTrue(events.isEmpty())
    }

    @Test
    fun aGameDataOnlyEntryForAGameQuestShelfInstalledStillUpdatesItsData() {
        placedEarlier(main10, "old main data")
        val dataOnly = game(11, apks = emptyList(), obbs = listOf(serve("/$main11", "new main data")))

        m.start(dataOnly)

        assertEquals(TaskState.Done, finalState(dataOnly.id))
        assertEquals("new main data", File(obbDir, main11).readText())
        assertFalse(File(obbDir, main10).exists())
    }

    // ---- F9: Install on a ready game does not wait for another game's download ----

    @Test
    fun installingAReadyGameDoesNotWaitForAnotherGamesDownload() {
        val release = CountDownLatch(1)
        val asked = CountDownLatch(1)
        answers["/slow.apk"] = {
            asked.countDown()
            release.await(30, TimeUnit.SECONDS)
            MockResponse().setBody("SLOW")
        }
        val slow = game(1, apks = listOf(RemoteFile(url = server.url("/slow.apk").toString(), name = "slow.apk", size = 4)), id = "slow", packageName = "com.example.slow")
        val ready = game(1, apks = listOf(RemoteFile(url = server.url("/ready.apk").toString(), name = "ready.apk", size = 5)), id = "ready", packageName = "com.example.ready")
        downloaded(ready, mapOf("ready.apk" to "READY"))
        try {
            m.start(slow)
            assertTrue(asked.await(10, TimeUnit.SECONDS))

            m.start(ready)

            assertEquals(TaskState.Done, finalState(ready.id))
            assertTrue(states(ready.id).toString(), states(ready.id).none { it is TaskState.WaitingForDownload })
            assertTrue(m.tasks.value[slow.id]!!.state.isBusy)
        } finally {
            release.countDown()
        }
    }

    // ---- F10: after waiting for another install, it checks again that it is on screen ----

    @Test
    fun aGameThatWaitedForAnotherInstallIsNotHandedOverOnceQuestShelfIsOffScreen() {
        android.answerAtOnce = false
        val first = game(1, apks = listOf(serve("/first.apk", "FIRST")), id = "first", packageName = "com.example.first")
        val second = game(1, apks = listOf(RemoteFile(url = server.url("/second.apk").toString(), name = "second.apk", size = 6)), id = "second", packageName = "com.example.second")
        downloaded(second, mapOf("second.apk" to "SECOND"))

        m.start(first)
        task(first.id) { it?.state == TaskState.Installing }
        m.start(second)
        task(second.id) { it?.state is TaskState.WaitingForInstall }
        onScreen = false
        android.confirm("com.example.first")

        assertEquals(TaskState.ReadyToInstall(ReadyWhy.NotOnScreen), finalState(second.id))
        assertEquals("nothing was handed over while QuestShelf was off screen", listOf("com.example.first"), android.handedOver.toList())

        // ...and it does not wait to be asked: coming back on screen is enough.
        onScreen = true
        task(second.id, 20_000) { it?.state == TaskState.Installing }
        assertEquals(listOf("com.example.first", "com.example.second"), android.handedOver.toList())
        android.confirm("com.example.second")
    }

    // ---- F11: the wait to hand over ends by itself ----

    @Test
    fun aGameThatWasReadyWhileQuestShelfWasOffScreenHandsItselfOverWhenItComesBack() {
        // The system prompt is only worth showing while QuestShelf is in front of the user, so a
        // download that finished behind the panel stops there and says so - but it is the app's job to
        // notice, not the user's: coming back to the foreground hands it over by itself.
        val v11 = game(11, apks = listOf(serve("/beat.apk", "APK 11")))
        onScreen = false
        m.start(v11)

        task(v11.id) { it?.state == TaskState.ReadyToInstall(ReadyWhy.NotOnScreen) }
        assertEquals("nothing was handed over while QuestShelf was off screen", emptyList<String>(), android.handedOver.toList())

        onScreen = true
        task(v11.id, 20_000) { it?.state == TaskState.Done }
        assertEquals(listOf(pkg), android.handedOver.toList())
    }

    @Test
    fun aGameThatWaitedForTheInstallPermissionIsHandedOverAsSoonAsItIsAllowed() {
        // The other reason the prompt cannot appear. "Install unknown apps" is granted away from
        // QuestShelf, so the job waits for it the same way and continues on its own when it arrives.
        android.canInstallAllowed = false
        val v11 = game(11, apks = listOf(serve("/beat.apk", "APK 11")))
        m.start(v11)

        task(v11.id) { it?.state == TaskState.ReadyToInstall(ReadyWhy.NoPermission) }
        assertEquals("nothing was handed over without the permission", emptyList<String>(), android.handedOver.toList())

        android.canInstallAllowed = true
        task(v11.id, 20_000) { it?.state == TaskState.Done }
        assertEquals(listOf(pkg), android.handedOver.toList())
    }

    // ---- F12: the install record is saved before the download is deleted ----

    @Test
    fun theInstallRecordIsSavedBeforeTheDownloadIsDeletedAndBeforeWaitingForAndroidsList() {
        placedEarlier(main10, "old main data")
        val v11 = game(11, apks = listOf(serve("/beat.apk", "APK 11")), obbs = listOf(serve("/$main11", "new main data")))

        m.start(v11)

        assertEquals(TaskState.Done, finalState(v11.id))
        assertEquals(11L, recordWhenConfirming?.versionCode)
        assertEquals(listOf(11L), recordWhenFolderDeleted.map { it?.versionCode })
        assertTrue(recordWhenFolderDeleted.single()!!.placed.any { it.name == main11 })
    }

    // ---- F13: a pause while game data is checked keeps the files already checked ----

    @Test
    fun pausingWhileGameDataIsCheckedKeepsTheFilesAlreadyChecked() {
        File(obbDir, main10).apply { parentFile!!.mkdirs(); writeText("main data") }
        File(obbDir, "levels.pak").writeText("levels")
        val secondStarted = CountDownLatch(1)
        checkHash = { file, progress ->
            if (file.name == "levels.pak") {
                secondStarted.countDown()
                hashUntilStopped(progress)
            } else {
                FileDownloader.sha256(file, progress)
            }
        }
        val v11 = game(
            11,
            apks = listOf(serve("/beat.apk", "APK 11")),
            obbs = listOf(serve("/$main10", "main data"), serve("/levels.pak", "levels")),
        )

        m.start(v11)
        assertTrue(secondStarted.await(10, TimeUnit.SECONDS))
        m.pause(v11.id)

        assertTrue(finalState(v11.id) is TaskState.Paused)
        assertEquals(listOf(main10), records.find(pkg)?.checked?.map { it.name })
    }

    // ---- F15: data placed for an install Android accepted is the installed app's ----

    @Test
    fun gameDataPlacedForAnUpdateWithTheSameVersionCodeIsNotRemovedOnceAndroidAcceptedIt() {
        placedEarlier(main10, "old main data")
        placedEarlier("levels.pak", "old levels")
        // The catalog gives no version and the new APK has the installed version code.
        newVersion[pkg] = 10
        failPlacing = "levels.pak"
        val same = game(0, apks = listOf(serve("/beat.apk", "APK")), obbs = listOf(serve("/$main11", "new main data"), serve("/levels.pak", "new levels")))

        m.start(same)
        assertTrue(finalState(same.id) is TaskState.Failed)
        assertTrue(File(obbDir, main11).isFile)

        m.cancel(same.id)
        task(same.id) { it == null }

        assertTrue("the installed app's data was removed", File(obbDir, main11).isFile)
        assertEquals("new main data", File(obbDir, main11).readText())
        assertEquals("old levels", File(obbDir, "levels.pak").readText())
    }

    // ---- F18: a finished task goes when the game is gone ----

    @Test
    fun aFinishedTaskIsDroppedWhenAScanNoLongerShowsTheGame() {
        newVersion["com.example.gone"] = 1
        val g = game(1, apks = listOf(serve("/gone.apk", "GONE")), id = "gone", packageName = "com.example.gone")
        m.start(g)
        assertEquals(TaskState.Done, finalState(g.id))

        // Uninstalled; the next scan no longer lists it.
        installed.actual = installed.actual - "com.example.gone"
        installed.visible.value = installed.actual

        task(g.id) { it == null }
    }

    // ---- F20: a download failure says what happened and what to do ----

    @Test
    fun aServerThatKeepsFailingEndsWithAPlainSentenceAndWhatToDo() {
        answers["/busy.apk"] = { MockResponse().setResponseCode(503) }
        val g = game(1, apks = listOf(RemoteFile(url = server.url("/busy.apk").toString(), name = "busy.apk", size = 5)), id = "busy", packageName = "com.example.busy")

        m.start(g)

        val end = finalState(g.id) as TaskState.Failed
        assertFalse(end.message, end.message.contains("answered 503 for"))
        assertFalse(end.message, end.message.contains("kept failing"))
        assertTrue(end.message, end.message.contains("having trouble sending busy.apk"))
        assertTrue(end.message, end.message.contains("Try again later"))
    }

    // ---- F2: a stop Android honours ends ready to install, and only then is the data removable ----

    @Test
    fun stopWhenAndroidDropsTheInstallKeepsTheDownloadAndDeleteThenRemovesTheUnfinishedData() {
        placedEarlier(main10, "old main data")
        android.answerAtOnce = false
        android.honoursAbandon = true
        val v11 = game(11, apks = listOf(serve("/beat.apk", "APK 11")), obbs = listOf(serve("/$main11", "new main data")))

        m.start(v11)
        task(v11.id) { it?.state == TaskState.Installing }
        m.pause(v11.id)

        assertEquals(TaskState.ReadyToInstall(ReadyWhy.Stopped), finalState(v11.id))
        assertTrue(File(m.downloadRoot, "${v11.safeId}/beat.apk").isFile)
        assertTrue("kept until the delete", File(obbDir, main11).isFile)

        m.cancel(v11.id)
        task(v11.id) { it == null }
        assertFalse(File(obbDir, main11).exists())
        assertEquals("old main data", File(obbDir, main10).readText())
    }

    // ---- F3: a downloader that keeps starting the file over cannot loop forever ----

    @Test
    fun aDownloadThatKeepsStartingOverWithinEachAttemptRunsOutOfRetries() {
        val attempts = AtomicInteger()
        val restarting = managerWithFetch { _, _, _, _, onProgress ->
            attempts.incrementAndGet()
            // Each attempt gets some way, starts the file over (the server ignored the range, or the
            // file changed), gets less far, and breaks off.
            for (done in listOf(0L, 300L, 600L, 0L, 200L)) onProgress(done, 1_000)
            throw IOException("unexpected end of stream")
        }
        val g = game(1, apks = listOf(RemoteFile(url = server.url("/again.apk").toString(), name = "again.apk", size = 1_000)), id = "again", packageName = "com.example.again")

        restarting.start(g)

        val end = runBlocking { withTimeout(20_000) { restarting.tasks.first { it[g.id]?.state?.isBusy == false } } }[g.id]!!.state
        assertTrue("$end", end is TaskState.Failed && end.message.contains("kept breaking off"))
        assertEquals(GameTaskManager.MAX_RETRIES + 1, attempts.get())
    }

    // ---- game data for an update is placed only once its record is saved ----

    @Test
    fun newGameDataIsNotPlacedWhenItsRecordCannotBeSaved() {
        placedEarlier(main10, "old main data")
        // From now on the list of installed game files cannot be written.
        File(temp.root, "private/installed.json.tmp").mkdirs()
        val v11 = game(11, apks = listOf(serve("/beat.apk", "APK 11")), obbs = listOf(serve("/$main11", "new main data")))

        m.start(v11)

        val end = finalState(v11.id)
        assertTrue("$end", end is TaskState.Failed && end.message.contains("did not put the new game data"))
        assertFalse("placed without a record", File(obbDir, main11).exists())
        assertTrue("handed to Android anyway", android.handedOver.isEmpty())
        assertEquals("old main data", File(obbDir, main10).readText())
        // The download is kept for Try again.
        assertTrue(File(m.downloadRoot, "${v11.safeId}/$main11").isFile)
    }

    // ---- a part file an older build wrote past the catalog size ----

    @Test
    fun anOversizedPartFileNeverShowsMoreThanTheWholeDownload() {
        val g = game(1, apks = listOf(RemoteFile(url = server.url("/big.apk").toString(), name = "big.apk", size = 100)), id = "big", packageName = "com.example.big")
        val dir = File(m.downloadRoot, g.safeId).apply { mkdirs() }
        File(dir, "big.apk.part").writeText("x".repeat(150))
        File(dir, DownloadFolderRecord.FILE_NAME).writeText(DownloadFolderRecord.encode(DownloadFolderRecord.recordFor(g)))

        runBlocking { m.restore(listOf(g)).join() }

        assertEquals(TaskState.Paused(doneBytes = 100, totalBytes = 100, byUser = false), m.tasks.value[g.id]?.state)
    }

    // ---- F21: the bar follows the whole job while files are checked ----

    @Test
    fun theBarNeverGoesBackWhileFilesAreDownloadedAndChecked() {
        newVersion["com.example.bar"] = 1
        downloadHash = { file, progress ->
            val size = file.length()
            for (step in 1..4) progress(size * step / 4)
            FileDownloader.sha256(file)
        }
        val g = game(
            1,
            apks = listOf(serve("/bar.apk", "A".repeat(1_000))),
            obbs = listOf(serve("/main.1.com.example.bar.obb", "B".repeat(3_000))),
            id = "bar",
            packageName = "com.example.bar",
        )

        m.start(g)
        assertEquals(TaskState.Done, finalState(g.id))

        val bar = states(g.id).filter { it is TaskState.Downloading || it is TaskState.Verifying }.mapNotNull { measuredFraction(it) }
        assertTrue(bar.toString(), bar.size >= 4)
        assertEquals("the bar went back: $bar", bar.sorted(), bar)
    }

    // ---- F23: downloads cut off when QuestShelf closed are announced ----

    @Test
    fun downloadsCutOffWhenQuestShelfClosedAreAnnouncedOnceWithAWayToDownloads() {
        val g = game(1, apks = listOf(RemoteFile(url = server.url("/cut.apk").toString(), name = "cut.apk", size = 100)), id = "cut", packageName = "com.example.cut")
        val dir = File(m.downloadRoot, g.safeId).apply { mkdirs() }
        File(dir, "cut.apk.part").writeText("partial")
        File(dir, DownloadFolderRecord.FILE_NAME).writeText(DownloadFolderRecord.encode(DownloadFolderRecord.recordFor(g)))

        runBlocking { m.restore(listOf(g)).join() }
        // The next catalog publish brings back nothing new, so it says nothing new.
        runBlocking { m.restore(listOf(g)).join() }

        val told = notices.pending.value.filter { it.action == NoticeAction.OpenDownloads }
        assertEquals(told.toString(), 1, told.size)
        assertEquals(NoticeKind.Info, told.single().kind)
        assertTrue(told.single().message, told.single().message.contains(g.title))
    }

    // ---- F29: not enough space says how much to free, and where ----

    @Test
    fun notEnoughSpaceSaysHowMuchToFreeOnTheStoragePage() {
        val huge = game(1, apks = listOf(RemoteFile(url = server.url("/huge.apk").toString(), name = "huge.apk", size = 1L shl 50)), id = "huge", packageName = "com.example.huge")

        m.start(huge)

        val end = finalState(huge.id) as TaskState.Failed
        assertEquals(FailureKind.NotEnoughSpace, end.kind)
        assertTrue(end.message, end.message.contains("Storage page"))
        assertTrue(end.message, end.message.contains("Free up"))
        assertTrue(requested.isEmpty())
    }

    // ---- F31: Pause while the app is checked is a pause, not a stopped install ----

    @Test
    fun pausingWhileTheDownloadedAppIsCheckedDoesNotSayTheInstallStopped() {
        val started = CountDownLatch(1)
        readApkStarted = started
        val g = game(1, apks = listOf(serve("/check.apk", "CHECK")), id = "check", packageName = "com.example.check")

        m.start(g)
        assertTrue(started.await(10, TimeUnit.SECONDS))
        m.pause(g.id)

        assertEquals(TaskState.ReadyToInstall(ReadyWhy.Downloaded), finalState(g.id))
    }

    // ---- M2: a job that installs no APK touches only the data of a game QuestShelf installed ----

    @Test
    fun anEntryWhoseAppStepIsSkippedCannotReplaceTheDataOfAGameQuestShelfDidNotInstall() {
        // Version 10 is installed by another app, with its own data; QuestShelf has no record. A
        // download of the catalog's build 10 sits ready; the user presses Install.
        installerName = "com.oculus.store"
        File(obbDir, main10).apply { parentFile!!.mkdirs(); writeText("the store game's own data") }
        val entry = game(10, apks = listOf(serve("/beat.apk", "APK 10")), obbs = listOf(serve("/$main10", "catalog data, other build")))

        m.start(entry)
        val end = finalState(entry.id)

        assertEquals("the store game's own data", File(obbDir, main10).readText())
        assertTrue("$end", end is TaskState.Failed && end.blocked)
        val message = (end as TaskState.Failed).message
        assertTrue(message, message.startsWith("Beat Game build 10 is already installed, and QuestShelf has no record that it installed that build, so nothing was changed."))
        assertFalse(message, message.contains("uninstall", ignoreCase = true))
        assertTrue("touched the headset: $events", events.isEmpty())
        assertTrue(android.handedOver.isEmpty())
        assertTrue("downloaded anyway: $requested", requested.isEmpty())
    }

    @Test
    fun aRecordOfTheSameVersionDoesNotCountWhenAndroidSaysAnotherAppInstalledIt() {
        // QuestShelf installed version 10 once, but the game was installed again from the store since
        // (same version, while QuestShelf was not running): Android names the store as the installer.
        placedEarlier(main10, "old main data")
        installerName = "com.oculus.store"
        val entry = game(10, apks = listOf(serve("/beat.apk", "APK 10")), obbs = listOf(serve("/$main10", "other main data!")))

        m.start(entry)
        val end = finalState(entry.id)

        assertTrue("$end", end is TaskState.Failed && end.blocked)
        assertEquals("old main data", File(obbDir, main10).readText())
        assertTrue(events.isEmpty())
        assertTrue(requested.isEmpty())
    }

    @Test
    fun aJobWithoutAnApkStepStillPutsDataIntoAGameQuestShelfInstalled() {
        // A retry after QuestShelf installed build 10 but its game data did not go in.
        placedEarlier(main10, "old main data")
        val entry = game(10, apks = listOf(serve("/beat.apk", "APK 10")), obbs = listOf(serve("/$main10", "fixed main data")))

        m.start(entry)

        assertEquals(TaskState.Done, finalState(entry.id))
        assertEquals("fixed main data", File(obbDir, main10).readText())
        assertTrue("the APK was installed again", android.handedOver.isEmpty())
    }

    // ---- M1: what is installed changed while the job waited for the install lock ----

    @Test
    fun aJobWithoutAnApkForAGameQuestShelfDidNotInstallIsRefusedBeforeItWaitsForAnotherInstall() {
        android.answerAtOnce = false
        newVersion["com.example.first"] = 1
        File(obbDir, main10).apply { parentFile!!.mkdirs(); writeText("store data v10") }
        val first = game(1, apks = listOf(serve("/first.apk", "FIRST")), id = "first", packageName = "com.example.first")
        val entry = game(10, apks = listOf(serve("/beat.apk", "APK 10")), obbs = listOf(serve("/$main10", "store data v10")))

        m.start(first)
        task(first.id) { it?.state == TaskState.Installing }
        m.start(entry)
        val end = finalState(entry.id)
        // The store updates the game to version 11 and adds its new main file; the other install ends.
        File(obbDir, main11).writeText("store data v11")
        installed.actual = installed.actual + (pkg to 11L)
        android.confirm("com.example.first")
        assertEquals(TaskState.Done, finalState(first.id))

        assertTrue("$end", end is TaskState.Failed && end.blocked)
        assertTrue("the store version's data was deleted (events: $events)", File(obbDir, main11).isFile)
        assertEquals("store data v10", File(obbDir, main10).readText())
    }

    @Test
    fun aVersionChangeWhileWaitingForTheInstallLockStopsAJobWithoutAnApkAndDeletesNothing() {
        android.answerAtOnce = false
        newVersion["com.example.first"] = 1
        // QuestShelf installed version 10 and its data, so a job without an APK may go ahead.
        placedEarlier(main10, "store data v10")
        val first = game(1, apks = listOf(serve("/first.apk", "FIRST")), id = "first", packageName = "com.example.first")
        val entry = game(10, apks = listOf(serve("/beat.apk", "APK 10")), obbs = listOf(serve("/$main10", "store data v10")))

        m.start(first)
        task(first.id) { it?.state == TaskState.Installing }
        m.start(entry)
        task(entry.id) { it?.state is TaskState.WaitingForInstall }

        // Meanwhile the store updates the game to version 11 and adds its new main file.
        File(obbDir, main11).writeText("store data v11")
        installed.actual = installed.actual + (pkg to 11L)
        android.confirm("com.example.first")

        val end = finalState(entry.id)
        assertTrue("the store version's data was deleted by a job that installed no APK (end: $end, events: $events)", File(obbDir, main11).isFile)
        assertTrue("$end", end is TaskState.Failed && end.message.contains("changed on the headset"))
        assertFalse("Try again must work", (end as TaskState.Failed).blocked)
        assertEquals("store data v10", File(obbDir, main10).readText())
        assertTrue(events.toString(), events.none { it.contains(pkg) })
        assertEquals(listOf("com.example.first"), android.handedOver.toList())
    }

    @Test
    fun aVersionChangeWhileWaitingForTheInstallLockStopsAnUpdateBeforeItsAppIsHandedOver() {
        android.answerAtOnce = false
        newVersion["com.example.first"] = 1
        placedEarlier(main10, "old main data")
        val first = game(1, apks = listOf(serve("/first.apk", "FIRST")), id = "first", packageName = "com.example.first")
        val v11 = game(11, apks = listOf(serve("/beat.apk", "APK 11")), obbs = listOf(serve("/$main11", "new main data")))

        m.start(first)
        task(first.id) { it?.state == TaskState.Installing }
        m.start(v11)
        task(v11.id) { it?.state is TaskState.WaitingForInstall }
        // The store installs version 12 meanwhile.
        installed.actual = installed.actual + (pkg to 12L)
        android.confirm("com.example.first")

        val end = finalState(v11.id)
        assertTrue("$end", end is TaskState.Failed && end.message.contains("changed on the headset"))
        assertEquals("handed over on a stale check", listOf("com.example.first"), android.handedOver.toList())
        assertFalse(File(obbDir, main11).exists())
        assertEquals("old main data", File(obbDir, main10).readText())
        assertEquals(12L, installed.actual[pkg])
    }

    // ---- S3: the same version code does not prove the update never went in ----

    @Test
    fun afterARestartDataOfAnInstallAndroidAcceptedWithTheSameVersionCodeIsKept() {
        val file = File(obbDir, main10).apply { parentFile!!.mkdirs(); writeText("old main data") }
        records.update(pkg) { it.copy(versionCode = 10, placed = listOf(RecordedFile(main10, file.length(), sha("old main data"), file.lastModified()))) }
        android.answerAtOnce = false
        newVersion[pkg] = 10
        val v11 = game(11, apks = listOf(serve("/beat.apk", "APK")), obbs = listOf(serve("/$main11", "new main data")))
        // The APK cannot be read on the headset; the catalog says 11, the APK really is 10.
        games.remove(v11.safeId)

        m.start(v11)
        task(v11.id) { it?.state == TaskState.Installing }
        assertTrue(File(obbDir, main11).isFile)
        // QuestShelf is closed with the prompt open; the user confirms it later.
        scope.cancel()
        val restarted = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val again = newManager(restarted)
            android.confirm()
            runBlocking { again.restore(listOf(v11)).join() }
            runBlocking { again.deleteDownloadFolder(v11.safeId) }
            assertTrue("the accepted install's data was deleted (events: $events)", File(obbDir, main11).isFile)
            assertEquals("new main data", File(obbDir, main11).readText())
            val record = records.find(pkg)!!
            assertTrue(record.pending.isEmpty())
            assertTrue(record.placed.any { it.name == main11 })
        } finally {
            restarted.cancel()
        }
    }

    @Test
    fun afterARestartDataOfAnUpdateThatNeverWentInIsStillRemoved() {
        placedEarlier(main10, "old main data")
        android.answerAtOnce = false
        newVersion[pkg] = 10
        val v11 = game(11, apks = listOf(serve("/beat.apk", "APK")), obbs = listOf(serve("/$main11", "new main data")))
        games.remove(v11.safeId)

        m.start(v11)
        task(v11.id) { it?.state == TaskState.Installing }
        scope.cancel()
        val restarted = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val again = newManager(restarted)
            // The user closes the old prompt: Android never installed anything.
            android.decline()
            runBlocking { again.restore(listOf(v11)).join() }
            runBlocking { again.deleteDownloadFolder(v11.safeId) }
            assertFalse(File(obbDir, main11).exists())
            assertEquals("old main data", File(obbDir, main10).readText())
            assertTrue(records.find(pkg)!!.pending.isEmpty())
        } finally {
            restarted.cancel()
        }
    }

    // ---- adoptPending: data placed before the app is the installed app's once Android took it ----

    @Test
    fun dataPlacedBeforeTheAppIsTheInstalledGamesOnceAndroidAcceptsItEvenIfTheJobFailsAfterwards() {
        placedEarlier(main10, "old main data")
        placedEarlier("levels.pak", "old levels")
        // The APK cannot be read; the catalog says 11, the APK really is 10: the new-named data goes in
        // first, as pending, and the version code will not show that the update went in.
        newVersion[pkg] = 10
        failPlacing = "levels.pak"
        val v11 = game(11, apks = listOf(serve("/beat.apk", "APK")), obbs = listOf(serve("/$main11", "new main data"), serve("/levels.pak", "new levels")))
        games.remove(v11.safeId)

        m.start(v11)
        assertTrue(finalState(v11.id) is TaskState.Failed)
        assertEquals(listOf("com.beat.game"), android.handedOver.toList())

        val record = records.find(pkg)!!
        assertTrue("still pending after Android accepted the app: ${record.pending}", record.pending.isEmpty())
        assertTrue(record.placed.any { it.name == main11 })

        m.cancel(v11.id)
        task(v11.id) { it == null }
        assertEquals("new main data", File(obbDir, main11).readText())
        assertEquals("old levels", File(obbDir, "levels.pak").readText())
    }

    // ---- S1: progress counts against the content being downloaded now ----

    @Test
    fun aDownloadThatProgressesOnEveryAttemptAfterItStartedOverFinishes() {
        newVersion["com.example.slow"] = 1
        val attempts = AtomicInteger()
        val manager = managerWithFetch { file, dest, _, _, onProgress ->
            val n = attempts.incrementAndGet()
            val part = File(dest.path + ".part")
            if (n == 1) part.delete() // the downloader started the file over
            val start = part.takeIf { it.isFile }?.length() ?: 0L
            val end = minOf(start + 100, file.size)
            part.appendText("x".repeat((end - start).toInt()))
            onProgress(start, file.size)
            onProgress(end, file.size)
            if (end < file.size) throw IOException("connection dropped")
            part.renameTo(dest)
        }
        val g = Game(id = "slow", title = "Slow Game", packageName = "com.example.slow", versionCode = 1, apks = listOf(RemoteFile(url = server.url("/slow.apk").toString(), name = "slow.apk", size = 1_000)))
            .also { games[it.safeId] = it }
        val dir = File(manager.downloadRoot, g.safeId).apply { mkdirs() }
        File(dir, "slow.apk.part").writeText("y".repeat(900))
        File(dir, DownloadFolderRecord.FILE_NAME).writeText(DownloadFolderRecord.encode(DownloadFolderRecord.recordFor(g)))

        manager.start(g)

        val end = runBlocking { withTimeout(20_000) { manager.tasks.first { it[g.id]?.state?.isBusy == false } } }[g.id]!!.state
        assertEquals("gave up after ${attempts.get()} attempts that each got further", TaskState.Done, end)
    }

    /**
     * R1. A home PC server that ignores Range (for example `python -m http.server`) makes every retry
     * start the file over. Here each attempt gets further than every attempt before it, and the
     * tenth gets through: each such attempt is progress, so the download finishes.
     */
    @Test
    fun aNonResumingServerWhoseEveryAttemptGetsFurtherStillFinishes() {
        newVersion["com.example.slow"] = 1
        val attempts = AtomicInteger()
        val manager = managerWithFetch { file, dest, _, _, onProgress ->
            val n = attempts.incrementAndGet()
            val part = File(dest.path + ".part")
            // The server ignored Range: the downloader drops the part and starts over from 0.
            val had = part.takeIf { it.isFile }?.length() ?: 0L
            part.delete()
            onProgress(0, file.size)
            // Each attempt gets 100 bytes further than the one before; the tenth is whole.
            val end = minOf(n * 100L, file.size)
            part.writeText("x".repeat(end.toInt()))
            onProgress(end, file.size)
            if (end < file.size) throw IOException("connection dropped (had $had)")
            part.renameTo(dest)
        }
        val g = Game(
            id = "slow",
            title = "Slow Game",
            packageName = "com.example.slow",
            versionCode = 1,
            apks = listOf(RemoteFile(url = "http://192.168.1.2:8000/slow.apk", name = "slow.apk", size = 1_000)),
        ).also { games[it.safeId] = it }

        manager.start(g)

        val end = runBlocking { withTimeout(20_000) { manager.tasks.first { it[g.id]?.state?.isBusy == false } } }[g.id]!!.state
        assertEquals("gave up after ${attempts.get()} attempts, each further than all before", TaskState.Done, end)
    }

    @Test
    fun aServerThatStartsEveryTryFromTheBeginningAndNeverGetsFurtherSaysSoWhenItGivesUp() {
        val attempts = AtomicInteger()
        val manager = managerWithFetch { file, dest, _, _, onProgress ->
            attempts.incrementAndGet()
            val part = File(dest.path + ".part")
            part.delete()
            onProgress(0, file.size)
            part.writeText("x".repeat(300))
            onProgress(300, file.size)
            throw IOException("unexpected end of stream")
        }
        val g = game(1, apks = listOf(RemoteFile(url = server.url("/again.apk").toString(), name = "again.apk", size = 1_000)), id = "again", packageName = "com.example.again")

        manager.start(g)

        val end = runBlocking { withTimeout(20_000) { manager.tasks.first { it[g.id]?.state?.isBusy == false } } }[g.id]!!.state
        assertTrue("$end", end is TaskState.Failed)
        assertEquals(GameTaskManager.MAX_RETRIES + 1, attempts.get())
        val message = (end as TaskState.Failed).message
        assertTrue(message, message.contains("from the beginning"))
        assertFalse(message, message.contains("What was downloaded is kept"))
    }

    @Test
    fun aServerThatStartsOverEveryOtherAttemptStillRunsOutOfRetries() {
        val attempts = AtomicInteger()
        val manager = managerWithFetch { file, dest, _, _, onProgress ->
            val n = attempts.incrementAndGet()
            val part = File(dest.path + ".part")
            // Odd attempts start the file over; even ones resume and get a little further. It never finishes.
            if (n % 2 == 1) part.delete()
            val start = part.takeIf { it.isFile }?.length() ?: 0L
            part.appendText("x".repeat(100))
            onProgress(start, file.size)
            onProgress(start + 100, file.size)
            throw IOException("connection dropped")
        }
        val g = game(1, apks = listOf(RemoteFile(url = server.url("/flip.apk").toString(), name = "flip.apk", size = 1_000)), id = "flip", packageName = "com.example.flip")
        val dir = File(manager.downloadRoot, g.safeId).apply { mkdirs() }
        File(dir, "flip.apk.part").writeText("y".repeat(500))
        File(dir, DownloadFolderRecord.FILE_NAME).writeText(DownloadFolderRecord.encode(DownloadFolderRecord.recordFor(g)))

        manager.start(g)

        val end = runBlocking { withTimeout(20_000) { manager.tasks.first { it[g.id]?.state?.isBusy == false } } }[g.id]!!.state
        assertTrue("$end", end is TaskState.Failed)
        assertTrue("${attempts.get()} attempts", attempts.get() <= 2 * (GameTaskManager.MAX_RETRIES + 1))
    }

    // ---- S2: a catalog change never deletes the folder of a job that is starting ----

    @Test
    fun installPressedWhileACatalogChangeDeletesTheDownloadDoesNotStartAJobOnIt() {
        newVersion[pkg] = 11
        val v11 = game(11, apks = listOf(serve("/beat.apk", "APK 11")), obbs = listOf(serve("/$main11", "new main data")))
        downloaded(v11, mapOf("beat.apk" to "APK 11", main11 to "new main data"))
        runBlocking { m.restore(listOf(v11)).join() }
        assertEquals(TaskState.ReadyToInstall(ReadyWhy.Downloaded), m.tasks.value[v11.id]?.state)

        // The catalog now lists version 12; deleting the old download takes a while.
        val started = CountDownLatch(1)
        deleteStarted = started
        val hold = CountDownLatch(1)
        holdDelete = hold
        val v12 = game(12, apks = listOf(serve("/v12/beat.apk", "APK 12")))
        val restoring = m.restore(listOf(v12))
        assertTrue(started.await(10, TimeUnit.SECONDS))

        // The user presses Install on the old download right then.
        m.start(v11)
        hold.countDown()
        runBlocking { withTimeout(10_000) { restoring.join() } }

        assertTrue("a job started on a folder being deleted: ${states(v11.id)}", states(v11.id).none { it is TaskState.Preparing })
        assertEquals(null, m.tasks.value[v11.id])
        assertTrue(android.handedOver.isEmpty())
        assertTrue("downloaded the old version again: $requested", requested.isEmpty())
        assertFalse(File(m.downloadRoot, v11.safeId).exists())
    }

    // ---- S5: the Storage page cannot delete the data of a game being installed as "leftover" ----

    @Test
    fun leftoverDataOfAGameWhoseFirstInstallIsPlacingItsDataCannotBeDeleted() {
        installed.actual = mapOf("android" to 34L)
        installed.visible.value = installed.actual
        newVersion[pkg] = 1
        val first = game(1, apks = listOf(serve("/beat.apk", "APK 1")), obbs = listOf(serve("/main.1.$pkg.obb", "data one"), serve("/extra.pak", "extra data")))
        val gate = CountDownLatch(1)
        holdPlacing = gate
        // The Storage page's view: a scan of this run that does not list the game yet.
        val inventory = object : AppInventory {
            override val versions: StateFlow<Map<String, Long>> = MutableStateFlow(mapOf("android" to 34L))
            override val apps: StateFlow<List<InstalledApp>> = MutableStateFlow(emptyList())
            override val ledger: StateFlow<InstalledLedger> = MutableStateFlow(InstalledLedger())
            override fun refresh() = Unit
            override fun launch(packageName: String) = false
        }
        val storage = StorageRepository(app, scope, inventory, obbInstaller, downloadRoot = { m.downloadRoot }, gameJobs = m)
        try {
            m.start(first)
            task(first.id) { it?.state is TaskState.PlacingData }

            val refused = runCatching { runBlocking { storage.deleteLeftover(pkg) } }.exceptionOrNull()

            assertTrue("$refused", refused is IOException && refused.message.orEmpty().contains("nothing was deleted"))
        } finally {
            gate.countDown()
        }
        assertEquals(TaskState.Done, finalState(first.id))
        assertEquals("data one", File(obbDir, "main.1.$pkg.obb").readText())
        assertEquals("extra data", File(obbDir, "extra.pak").readText())
    }

    // ---- a stop that lands between the commit and the way to drop the install ----

    @Test
    fun aStopBetweenTheCommitAndTheAbandonHandleStillAsksAndroidToDropTheInstall() {
        android.answerAtOnce = false
        android.honoursAbandon = true
        val v11 = game(11, apks = listOf(serve("/beat.apk", "APK 11")))
        val committed = CountDownLatch(1)
        val go = CountDownLatch(1)
        android.betweenCommitAndAbandonHandle = {
            committed.countDown()
            go.await(10, TimeUnit.SECONDS)
        }

        m.start(v11)
        assertTrue(committed.await(10, TimeUnit.SECONDS))
        // Stop now: the job is past its point of no return, and QuestShelf has no way yet to ask Android.
        m.pause(v11.id)
        task(v11.id) { it?.stopping == true }
        go.countDown()

        assertEquals(TaskState.ReadyToInstall(ReadyWhy.Stopped), finalState(v11.id))
        assertEquals("Android was not asked to drop the install", 1, android.abandonRequests.value)
        assertEquals(10L, installed.actual[pkg])
    }

    // ---- J1/J2: Delete download is refused, never waited for, by the one rule ----

    private fun awaitNotice(text: String) {
        runBlocking { withTimeout(10_000) { notices.pending.first { all -> all.any { it.message == text } } } }
    }

    @Test
    fun deleteDownloadPressedAsTheAppIsCommittedIsRefusedAtOnceInsteadOfWaitingForAndroid() {
        android.answerAtOnce = false
        val v11 = game(11, apks = listOf(serve("/beat.apk", "APK 11")))
        // The user presses Delete download (and confirms) just as the copied app is committed.
        android.beforeCommit = { m.cancel(v11.id) }

        m.start(v11)

        // Answered with a refusal while the system prompt is still open: nobody waits for Android.
        awaitNotice(deleteRefusedText(v11.title, DeleteRefusal.WithAndroid))
        assertEquals(TaskState.Installing, task(v11.id) { it?.state == TaskState.Installing }?.state)
        assertTrue(File(m.downloadRoot, "${v11.safeId}/beat.apk").isFile)
        assertEquals(0, android.abandonRequests.value)
        android.confirm()
        assertEquals(TaskState.Done, finalState(v11.id))
    }

    @Test
    fun deleteDownloadWhileTheGameWaitsInLineForAnotherInstallIsRefused() {
        android.answerAtOnce = false
        newVersion["com.example.first"] = 1
        val first = game(1, apks = listOf(serve("/first.apk", "FIRST")), id = "first", packageName = "com.example.first")
        val v11 = game(11, apks = listOf(serve("/beat.apk", "APK 11")))
        m.start(first)
        task(first.id) { it?.state == TaskState.Installing }
        m.start(v11)
        task(v11.id) { it?.state is TaskState.WaitingForInstall }

        m.cancel(v11.id)
        val fromStorage = runCatching { runBlocking { m.deleteDownloadFolder(v11.safeId) } }.exceptionOrNull()

        awaitNotice(deleteRefusedText(v11.title, DeleteRefusal.InLineToInstall))
        assertEquals(deleteRefusedReason(DeleteRefusal.InLineToInstall), fromStorage?.message)
        assertTrue(m.tasks.value[v11.id]?.state is TaskState.WaitingForInstall)
        assertTrue(File(m.downloadRoot, "${v11.safeId}/beat.apk").isFile)
        android.confirm("com.example.first")
        task(v11.id) { it?.state == TaskState.Installing }
        android.confirm()
        assertEquals(TaskState.Done, finalState(v11.id))
    }

    @Test
    fun deleteDownloadWhileGameDataIsPlacedIsRefusedAsInstalling() {
        installed.actual = mapOf("android" to 34L)
        installed.visible.value = installed.actual
        newVersion[pkg] = 1
        val first = game(1, apks = listOf(serve("/beat.apk", "APK 1")), obbs = listOf(serve("/main.1.$pkg.obb", "data one")))
        val gate = CountDownLatch(1)
        holdPlacing = gate
        try {
            m.start(first)
            task(first.id) { it?.state is TaskState.PlacingData }
            m.cancel(first.id)
            awaitNotice(deleteRefusedText(first.title, DeleteRefusal.Installing))
        } finally {
            gate.countDown()
        }
        assertEquals(TaskState.Done, finalState(first.id))
        assertEquals("data one", File(obbDir, "main.1.$pkg.obb").readText())
    }

    // ---- R3: a reinstall of the same version that names no installer ----

    @Test
    fun aReinstallOfTheSameVersionThatNamesNoInstallerMakesTheRecordNotCount() {
        // QuestShelf installed version 10 (Android's time then: 1,000); later it was installed again
        // through adb or SideQuest, which names no installer but changes Android's time.
        placedEarlier(main10, "old main data")
        records.update(pkg) { it.copy(installedAt = 1_000) }
        updatedAt[pkg] = 5_000
        noInstallerNamed = true
        val entry = game(10, apks = listOf(serve("/beat.apk", "APK 10")), obbs = listOf(serve("/$main10", "other main data!")))

        m.start(entry)
        val end = finalState(entry.id)

        assertTrue("$end", end is TaskState.Failed && end.blocked)
        assertEquals("old main data", File(obbDir, main10).readText())
        assertTrue(events.isEmpty())
    }

    @Test
    fun withNoInstallerNamedQuestShelfsOwnRecordStillCounts() {
        // Android names no installer, and its time is the one QuestShelf recorded (or the record is
        // older than the time was kept): the record decides, as before.
        placedEarlier(main10, "old main data")
        records.update(pkg) { it.copy(installedAt = 1_000) }
        updatedAt[pkg] = 1_000
        noInstallerNamed = true
        val entry = game(10, apks = listOf(serve("/beat.apk", "APK 10")), obbs = listOf(serve("/$main10", "fixed main data")))

        m.start(entry)

        assertEquals(TaskState.Done, finalState(entry.id))
        assertEquals("fixed main data", File(obbDir, main10).readText())
        assertTrue(android.handedOver.isEmpty())
    }

    @Test
    fun questShelfsOwnInstallPassesItsOwnCheckOnTheRetryAfterItsDataFailed() {
        installed.actual = mapOf("android" to 34L)
        installed.visible.value = installed.actual
        newVersion[pkg] = 10
        failPlacing = main10
        val entry = game(10, apks = listOf(serve("/beat.apk", "APK 10")), obbs = listOf(serve("/$main10", "main data")))

        m.start(entry)
        assertTrue(finalState(entry.id) is TaskState.Failed)
        // Android installed the app; the record says so, with Android's own time.
        assertEquals(10L, records.find(pkg)?.versionCode)
        assertEquals(updatedAt[pkg], records.find(pkg)?.installedAt)

        failPlacing = null
        m.start(entry)

        assertEquals(TaskState.Done, finalState(entry.id))
        assertEquals("main data", File(obbDir, main10).readText())
        assertEquals("the app was installed again", listOf(pkg), android.handedOver.toList())
    }

    // ---- R5: a catalog publish cannot bring back the task of a folder being deleted ----

    @Test
    fun aCatalogPublishedWhileAFolderWithoutATaskIsDeletedDoesNotBringItsTaskBack() {
        val v11 = game(11, apks = listOf(serve("/beat.apk", "APK 11")), obbs = listOf(serve("/$main11", "new main data")))
        downloaded(v11, mapOf("beat.apk" to "APK 11", main11 to "new main data"))
        val started = CountDownLatch(1)
        deleteStarted = started
        val hold = CountDownLatch(1)
        holdDelete = hold

        val deleting = scope.async { m.deleteDownloadFolder(v11.safeId) }
        assertTrue(started.await(10, TimeUnit.SECONDS))
        val restoring = m.restore(listOf(v11))
        // While the folder is being deleted, the publish waits for it (it would otherwise find the
        // folder still there and bring its task back).
        val wentAhead = runBlocking { withTimeoutOrNull(2_000) { restoring.join() } } != null
        hold.countDown()
        runBlocking { withTimeout(10_000) { deleting.await() } }
        runBlocking { withTimeout(10_000) { restoring.join() } }

        assertFalse("the catalog publish went ahead while the folder was being deleted", wentAhead)
        assertEquals(null, m.tasks.value[v11.id])
        assertFalse(File(m.downloadRoot, v11.safeId).exists())
    }

    // ---- J3: no job starts on a folder Delete is removing, task or not ----

    @Test
    fun installPressedWhileAFolderWithoutATaskIsDeletedDoesNotStartAJobOnIt() {
        val v11 = game(11, apks = listOf(serve("/beat.apk", "APK 11")), obbs = listOf(serve("/$main11", "new main data")))
        // A download left from an earlier run; no task for it (the catalog was not published yet).
        downloaded(v11, mapOf("beat.apk" to "APK 11", main11 to "new main data"))
        val started = CountDownLatch(1)
        deleteStarted = started
        val hold = CountDownLatch(1)
        holdDelete = hold

        val deleting = scope.async { m.deleteDownloadFolder(v11.safeId) }
        assertTrue(started.await(10, TimeUnit.SECONDS))
        // The user presses Install on the game right then.
        m.start(v11)
        hold.countDown()
        runBlocking { withTimeout(10_000) { deleting.await() } }

        assertTrue("a job started on a folder being deleted: ${states(v11.id)}", states(v11.id).none { it is TaskState.Preparing })
        assertEquals(null, m.tasks.value[v11.id])
        assertTrue(android.handedOver.isEmpty())
        assertTrue("downloaded again into the folder: $requested", requested.isEmpty())
        assertFalse(File(m.downloadRoot, v11.safeId).exists())
    }
}
