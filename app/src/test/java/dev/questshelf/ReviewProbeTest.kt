package dev.questshelf

import android.app.Application
import dev.questshelf.data.Game
import dev.questshelf.data.RemoteFile
import dev.questshelf.download.FileDownloader
import dev.questshelf.install.AppInstaller
import dev.questshelf.install.InstallProgress
import dev.questshelf.install.InstallResult
import dev.questshelf.install.InstalledVersions
import dev.questshelf.install.ObbInstaller
import dev.questshelf.tasks.GameTask
import dev.questshelf.tasks.GameTaskManager
import dev.questshelf.tasks.TaskState
import dev.questshelf.update.ApkFacts
import dev.questshelf.update.DownloadFolderRecord
import dev.questshelf.update.InstallRecordStore
import dev.questshelf.update.InstalledFacts
import dev.questshelf.update.PackageFacts
import dev.questshelf.update.RecordedFile
import dev.questshelf.update.SigningFacts
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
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
import java.util.concurrent.atomic.AtomicInteger

/**
 * Review probes for commit b862e46 (independent review). Each test states what the fix claims and
 * drives the real [GameTaskManager] into a case where the claim does not hold. Harness copied from
 * [PipelineSafetyTest] (same fakes: a committed install stays with Android until answered). PC tests only.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ReviewProbeTest {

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

    private val answers = ConcurrentHashMap<String, (RecordedRequest) -> MockResponse>()
    private val events: MutableList<String> = Collections.synchronizedList(mutableListOf())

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
    private val newVersion = ConcurrentHashMap<String, Long>()

    private inner class AndroidInstaller : AppInstaller {
        @Volatile
        var answerAtOnce = true
        private val open = ConcurrentHashMap<String, CompletableDeferred<Boolean>>()

        override fun canInstall() = true

        override suspend fun install(packageName: String, apks: List<File>, progress: InstallProgress): InstallResult {
            val size = apks.sumOf { it.length() }
            progress.copied(size, size)
            if (!progress.mayCommit()) return InstallResult.Cancelled
            val answer = CompletableDeferred<Boolean>()
            open[packageName] = answer
            progress.committed { /* Android ignores a late abandon. */ }
            progress.promptShown()
            if (answerAtOnce) confirm(packageName)
            return if (answer.await()) InstallResult.Success else InstallResult.Cancelled
        }

        override fun hasOpenInstall(packageName: String): Boolean? = open.containsKey(packageName)

        fun confirm(packageName: String = pkg) {
            installed.actual = installed.actual + (packageName to (newVersion[packageName] ?: 1L))
            open.remove(packageName)!!.complete(true)
        }
    }

    private val android = AndroidInstaller()
    private val games = ConcurrentHashMap<String, Game>()

    private val facts = object : PackageFacts {
        override fun readApk(apk: File): ApkFacts? {
            val packageName = apk.parentFile!!.name.let { folder -> games[folder]?.packageName } ?: return null
            val version = newVersion[packageName] ?: return null
            return ApkFacts(packageName, version, SigningFacts(setOf("aaaa"), setOf("aaaa")))
        }

        override fun installed(packageName: String): InstalledFacts? =
            installed.actual[packageName]?.let { InstalledFacts(it, SigningFacts(setOf("aaaa"), setOf("aaaa"))) }

        override fun installerOf(packageName: String): String? = "com.oculus.store"
        override fun isInstalled(packageName: String): Boolean? = packageName in installed.actual
    }

    private val obbInstaller by lazy {
        ObbInstaller(
            obbRoot = { obbRoot },
            move = { from, to ->
                events += "place:${to.name.removeSuffix(".tmp")}"
                from.renameTo(to)
            },
            remove = { file ->
                events += "remove:${file.name}"
                file.delete()
            },
        )
    }

    private val records by lazy { InstallRecordStore(File(temp.root, "private/installed.json"), report = notices::show) }

    private fun newManager(
        scope: CoroutineScope,
        fetch: (suspend (RemoteFile, File, Map<String, String>, (Long, Long) -> Unit, (Long, Long) -> Unit) -> Unit)? = null,
    ): GameTaskManager {
        val downloader = FileDownloader(OkHttpClient())
        return GameTaskManager(
            context = app,
            scope = scope,
            downloader = downloader,
            apkInstaller = android,
            obbInstaller = obbInstaller,
            installedApps = installed,
            isAppInForeground = { true },
            headersFor = { emptyMap() },
            notices = notices,
            installRecords = records,
            packageFacts = facts,
            installedListTimeoutMs = 5_000,
            retryDelayMs = 1,
            fetch = fetch ?: { file, dest, headers, onVerify, onProgress -> downloader.download(file, dest, headers, onVerify, onProgress) },
        )
    }

    private val m by lazy { newManager(scope) }

    @Before
    fun setUp() {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                answers[request.path.orEmpty()]?.invoke(request) ?: MockResponse().setResponseCode(404)
        }
        server.start()
    }

    @After
    fun tearDown() {
        scope.cancel()
        server.shutdown()
    }

    private fun sha(text: String): String = FileDownloader.sha256(temp.newFile().apply { writeText(text) })

    private fun serve(path: String, body: String): RemoteFile {
        answers[path] = { MockResponse().setBody(Buffer().writeUtf8(body)) }
        return RemoteFile(url = server.url(path).toString(), name = path.substringAfterLast('/'), size = body.length.toLong(), sha256 = sha(body))
    }

    private fun game(version: Long, apks: List<RemoteFile>, obbs: List<RemoteFile> = emptyList(), id: String = "beat", packageName: String = pkg) =
        Game(id = id, title = id.replaceFirstChar { it.uppercase() } + " Game", packageName = packageName, versionCode = version, apks = apks, obbs = obbs)
            .also { games[it.safeId] = it }

    private fun task(manager: GameTaskManager, id: String, test: (GameTask?) -> Boolean): GameTask? =
        runBlocking { withTimeout(15_000) { manager.tasks.first { test(it[id]) } } }[id]

    private fun finalState(manager: GameTaskManager, id: String): TaskState =
        task(manager, id) { it != null && !it.state.isBusy }!!.state

    /**
     * F4 claim: game data the catalog gives without a usable APK never touches a game QuestShelf did
     * not install. Here the entry HAS an APK, but the installed version code equals the catalog's,
     * so the APK step is skipped (needsApkStep false) and the entry's data replaces the installed
     * game's file of the same name with no publisher check at all.
     * Real route: a download made earlier sits as "Ready to install"; meanwhile the same version is
     * installed from the store or a PC; the user presses Install.
     */
    @Test
    fun probeF4_skippedApkStepReplacesTheDataOfAGameQuestShelfDidNotInstall() {
        // Version 10 is installed by another app, with its own data; QuestShelf has no record.
        File(obbDir, main10).apply { parentFile!!.mkdirs(); writeText("the store game's own data") }
        val entry = game(10, apks = listOf(serve("/beat.apk", "APK 10")), obbs = listOf(serve("/$main10", "catalog data, other build")))

        m.start(entry)
        val end = finalState(m, entry.id)

        assertEquals("the store game's own data", File(obbDir, main10).readText())
        assertTrue("$end", end is TaskState.Failed && end.blocked)
    }

    /**
     * F4 claim: nothing is selected as superseded unless an APK was installed in this job (or
     * QuestShelf installed the installed version). The job decides "no APK step" in runPipeline,
     * then waits for another game's install; meanwhile the store updates the game to 11. installAll
     * re-plans with needsApkStep(entry 10, installed 11) == true, so main.11 (the store version's
     * own data) is "superseded" and deleted, though this job installs no APK.
     */
    @Test
    fun probeF4_versionChangeWhileWaitingForTheInstallLockDeletesTheInstalledGamesData() {
        android.answerAtOnce = false
        newVersion["com.example.first"] = 1
        File(obbDir, main10).apply { parentFile!!.mkdirs(); writeText("store data v10") }
        val first = game(1, apks = listOf(serve("/first.apk", "FIRST")), id = "first", packageName = "com.example.first")
        val entry = game(10, apks = listOf(serve("/beat.apk", "APK 10")), obbs = listOf(serve("/$main10", "store data v10")))

        m.start(first)
        task(m, first.id) { it?.state == TaskState.Installing }
        m.start(entry)
        task(m, entry.id) { it?.state is TaskState.WaitingForInstall }

        // The store updates the game to version 11 and adds its new main file.
        File(obbDir, main11).writeText("store data v11")
        installed.actual = installed.actual + (pkg to 11L)
        android.confirm("com.example.first")

        val end = finalState(m, entry.id)
        assertTrue("the store version's data was deleted by a job that installed no APK (end: $end, events: $events)", File(obbDir, main11).isFile)
    }

    /**
     * F15 claim: data placed for an update Android accepted is never removed when the version code
     * did not change. Holds in-process (adoptPending). Not after a restart: the APK could not be read
     * (apkVersion null), the catalog says 11, the APK really is 10; the update's new-named data is
     * placed first as pending (11 > 10); QuestShelf is closed with the prompt open; the user confirms
     * it (installed stays 10); Delete download then sees "installed == version when placed" and
     * deletes the accepted install's data. Low likelihood (needs unreadable APK and a wrong catalog code).
     */
    @Test
    fun probeF15_afterARestartSameVersionCodeDataOfTheAcceptedInstallIsDeleted() {
        val file = File(obbDir, main10).apply { parentFile!!.mkdirs(); writeText("old main data") }
        records.update(pkg) { it.copy(versionCode = 10, placed = listOf(RecordedFile(main10, file.length(), sha("old main data"), file.lastModified()))) }
        android.answerAtOnce = false
        newVersion[pkg] = 10
        val v11 = game(11, apks = listOf(serve("/beat.apk", "APK")), obbs = listOf(serve("/$main11", "new main data")))
        // The APK cannot be read on the headset.
        games.remove(v11.safeId)

        m.start(v11)
        task(m, v11.id) { it?.state == TaskState.Installing }
        assertTrue(File(obbDir, main11).isFile)
        scope.cancel()
        val restarted = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val again = newManager(restarted)
            android.confirm()
            runBlocking { again.restore(listOf(v11)).join() }
            runBlocking { again.deleteDownloadFolder(v11.safeId) }
            assertTrue("the accepted install's data was deleted (events: $events)", File(obbDir, main11).isFile)
        } finally {
            restarted.cancel()
        }
    }

    /**
     * F3 claim: a healthy slow download does not give up. A part file left from an earlier attempt
     * sets the "furthest point"; the downloader has to start the file over (the server's file
     * changed, If-Range answered 200). From then on every attempt resumes and gets 100 bytes
     * further before the connection drops, yet none passes the old part's 900 bytes before the
     * sixth drop, so the job fails while it is making progress on every attempt.
     */
    @Test
    fun probeF3_aDownloadThatProgressesOnEveryAttemptGivesUpAfterTheFileWasStartedOver() {
        newVersion["com.example.slow"] = 1
        val attempts = AtomicInteger()
        val manager = newManager(scope) { file, dest, _, _, onProgress ->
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

        val end = finalState(manager, g.id)
        assertEquals("gave up after ${attempts.get()} attempts that each got further", TaskState.Done, end)
    }
}
