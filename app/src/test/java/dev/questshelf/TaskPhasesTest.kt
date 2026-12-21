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
import dev.questshelf.tasks.CheckKind
import dev.questshelf.tasks.FinishStep
import dev.questshelf.tasks.GameTaskManager
import dev.questshelf.tasks.PrepStep
import dev.questshelf.tasks.ReadyWhy
import dev.questshelf.tasks.TaskState
import dev.questshelf.update.ApkFacts
import dev.questshelf.update.InstallRecordStore
import dev.questshelf.update.InstalledFacts
import dev.questshelf.update.PackageFacts
import dev.questshelf.unpack.ReleaseContents
import dev.questshelf.unpack.ReleaseLayout
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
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
import okhttp3.mockwebserver.SocketPolicy
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
import java.net.ServerSocket
import java.util.Collections
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * What a job says while it runs: each phase is modelled in its state, with measured progress where
 * a number exists (B1 to B6, B22, Stop). A local web server, a fake system installer and a fake list
 * of installed apps; PC tests only.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class TaskPhasesTest {

    @get:Rule
    val temp = TemporaryFolder()

    private val app = RuntimeEnvironment.getApplication()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val server = MockWebServer()
    private val notices = NoticeBoard()

    /** What the server answers, by path; a path missing here is a 404. */
    private val answers = Collections.synchronizedMap(mutableMapOf<String, (RecordedRequest) -> MockResponse>())

    /** Every state each task was set to, in order, as the manager reports it (nothing is dropped, unlike a flow collector). */
    private val seen = Collections.synchronizedList(mutableListOf<Pair<String, TaskState>>())

    private val installed = object : InstalledVersions {
        val actual = MutableStateFlow<Map<String, Long>>(emptyMap())

        /** How many more refreshes it takes before the list shows a new install. */
        val lag = AtomicInteger(0)
        val visible = MutableStateFlow<Map<String, Long>>(mapOf("android" to 34L))
        override val versions: StateFlow<Map<String, Long>> = visible
        override suspend fun refreshNow() {
            if (lag.getAndDecrement() <= 0) visible.value = mapOf("android" to 34L) + actual.value
        }
    }

    /** The system installer: [install] runs this instead; Success by default. */
    @Volatile
    private var onInstall: suspend (String, List<File>, InstallProgress) -> InstallResult = { pkg, _, _ ->
        installed.actual.value = installed.actual.value + (pkg to 1L)
        InstallResult.Success
    }

    private val installer = object : AppInstaller {
        override fun canInstall() = true
        override suspend fun install(packageName: String, apks: List<File>, progress: InstallProgress): InstallResult =
            onInstall(packageName, apks, progress)

        // These tests leave no install with Android between jobs.
        override fun hasOpenInstall(packageName: String): Boolean? = false
    }

    private val facts = object : PackageFacts {
        override fun readApk(apk: File): ApkFacts? = null
        override fun installed(packageName: String): InstalledFacts? = installed.actual.value[packageName]?.let { InstalledFacts(it, null) }
        override fun installerOf(packageName: String): String? = null
        override fun isInstalled(packageName: String): Boolean? = packageName in installed.actual.value
    }

    private val records by lazy { InstallRecordStore(File(temp.root, "private/installed.json"), report = notices::show) }

    private fun manager(
        retryDelayMs: Long = 10,
        stallAfterMs: Long = 5_000,
        hash: ((File, (Long) -> Unit) -> String)? = null,
    ) = GameTaskManager(
        context = app,
        scope = scope,
        downloader = if (hash != null) FileDownloader(OkHttpClient(), hash) else FileDownloader(OkHttpClient()),
        apkInstaller = installer,
        obbInstaller = ObbInstaller(obbRoot = { File(temp.root, "Android/obb") }),
        installedApps = installed,
        isAppInForeground = { true },
        headersFor = { emptyMap() },
        notices = notices,
        installRecords = records,
        packageFacts = facts,
        installedListTimeoutMs = 3_000,
        retryDelayMs = retryDelayMs,
        stallAfterMs = stallAfterMs,
        onStateChange = { id, state -> seen += id to state },
    )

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

    private fun serve(path: String, body: String, sha: String? = null): RemoteFile {
        answers[path] = { MockResponse().setBody(Buffer().writeUtf8(body)) }
        return RemoteFile(url = server.url(path).toString(), name = path.substringAfterLast('/'), size = body.length.toLong(), sha256 = sha)
    }

    private fun game(id: String, title: String, apk: RemoteFile) =
        Game(id = id, title = title, packageName = "com.example.$id", versionCode = 1, apks = listOf(apk))

    private fun states(id: String) = synchronized(seen) { seen.filter { it.first == id }.map { it.second } }

    private fun awaitState(m: GameTaskManager, id: String, timeoutMs: Long = 10_000, test: (TaskState) -> Boolean): TaskState =
        runBlocking { withTimeout(timeoutMs) { m.tasks.first { it[id]?.state?.let(test) == true } } }[id]!!.state

    private fun finalState(m: GameTaskManager, id: String, timeoutMs: Long = 20_000) =
        awaitState(m, id, timeoutMs) { !it.isBusy }

    // ---- B1: a server that refuses the connection is not retried forever ----

    @Test
    fun aDownloadThatNeverConnectsFailsAfterItsRetries() {
        // A port nothing listens on: every attempt fails before its first byte.
        val port = ServerSocket(0).use { it.localPort }
        val apk = RemoteFile(url = "http://127.0.0.1:$port/game.apk", name = "game.apk", size = 10)
        val g = game("refused", "Refused Game", apk)
        val m = manager(retryDelayMs = 5)

        m.start(g)

        val end = finalState(m, g.id)
        // Said plainly, with what to check, not as "Failed to connect to /127.0.0.1:port".
        assertTrue("$end", end is TaskState.Failed && end.message.contains("could not reach the server"))
        assertTrue("$end", (end as TaskState.Failed).message.contains("same Wi-Fi"))
        assertFalse(end.message, end.message.contains("127.0.0.1"))
        // Each retry was shown, counting up to the last one.
        val retries = states(g.id).mapNotNull { (it as? TaskState.Downloading)?.retry?.retry }.distinct()
        assertTrue("$retries", retries.size >= 3 && retries == retries.sorted() && retries.last() == 5)
    }

    // ---- E3: a file of another size on the server is refused for this catalog entry ----

    @Test
    fun aServerFileOfAnotherSizeEndsBlockedForThisEntryWithoutRetrying() {
        // The catalog says 9 bytes; the server's file is 5.
        answers["/wrong.apk"] = { MockResponse().setBody("12345") }
        val apk = RemoteFile(url = server.url("/wrong.apk").toString(), name = "wrong.apk", size = 9)
        val g = game("wrong", "Wrong Game", apk)
        val m = manager(retryDelayMs = 5)

        m.start(g)

        val end = finalState(m, g.id)
        assertTrue("$end", end is TaskState.Failed && end.blocked)
        assertTrue((end as TaskState.Failed).message, end.message.contains("does not match the catalog"))
        // Refused at once, never retried.
        assertTrue(states(g.id).toString(), states(g.id).none { (it as? TaskState.Downloading)?.retry != null })
        assertEquals(1, states(g.id).count { it is TaskState.Failed })
    }

    // ---- E4: a release that arrives as one archive ----

    /**
     * A manager whose library packs every release into one password-protected archive. The archive is
     * read and written by fakes, because what these tests watch is *when* the job says it is unpacking,
     * not whether the 7z library works (that is `ReleaseArchiveTest` and `ReleaseUnpackerTest`, on real
     * archives).
     */
    private fun packedManager(
        contents: ReleaseContents,
        write: (volumes: List<File>, targetOf: (name: String) -> File?, onProgress: (Long, Long) -> Unit) -> Unit,
    ) = GameTaskManager(
        context = app,
        scope = scope,
        downloader = FileDownloader(OkHttpClient()),
        apkInstaller = installer,
        obbInstaller = ObbInstaller(obbRoot = { File(temp.root, "Android/obb") }),
        installedApps = installed,
        isAppInForeground = { true },
        headersFor = { emptyMap() },
        releasePassword = { "test-password" },
        readContents = { _, _, _ -> contents },
        writeRelease = { _, volumes, targetOf, onProgress -> write(volumes, targetOf, onProgress) },
        notices = notices,
        installRecords = records,
        packageFacts = facts,
        installedListTimeoutMs = 3_000,
        onStateChange = { id, state -> seen += id to state },
    )

    @Test
    fun unpackingIsShownAfterTheDownloadAndBeforeTheAppIsChecked() {
        val apkEntry = "Big/Packed.apk"
        val dataEntry = "Big/Android/obb/com.example.packed/main.1.com.example.packed.obb"
        val contents = ReleaseContents.Planned(
            layout = ReleaseLayout.Planned(apk = apkEntry, obb = mapOf(dataEntry to "main.1.com.example.packed.obb"), skipped = listOf("Big/cover.jpg")),
            sizes = mapOf(apkEntry to 3L, dataEntry to 5L),
            outputBytes = 8L,
        )
        val g = game("packed", "Packed Game", serve("/rel.7z.001", "PART-ONE"))
        val m = packedManager(contents) { volumes, targetOf, progress ->
            assertEquals("one archive, read across the parts that were downloaded", listOf("rel.7z.001"), volumes.map { it.name })
            var done = 0L
            // The cover is inside the release but belongs nowhere: the job does not ask for it.
            assertTrue("a file the release does not use is left alone", targetOf("Big/cover.jpg") == null)
            listOfNotNull(targetOf(apkEntry), targetOf(dataEntry)).forEach { file ->
                file.parentFile?.mkdirs()
                file.writeBytes(ByteArray(if (file.name.endsWith(".obb")) 5 else 3))
                done += file.length()
                progress(done, 8)
            }
        }

        m.start(g)

        finalState(m, g.id)
        val order = states(g.id)
        val unpack = order.indexOfFirst { it is TaskState.Unpacking }
        assertTrue("unpacking was shown at all: $order", unpack >= 0)
        assertTrue("after the download: $order", order.indexOfLast { it is TaskState.Downloading } in 0 until unpack)
        assertTrue("before the app is checked: $order", unpack < order.indexOfFirst { it is TaskState.Checking && it.kind == CheckKind.App })
        assertTrue("measured, not a spinner: $order", order.any { (it as? TaskState.Unpacking)?.totalBytes == 8L })
        assertTrue("left behind once the files are out: $order", order.last() is TaskState.Done)
        // The game data really came out of the archive and reached Android/obb by the usual path
        // (ObbInstaller's move), which is the point of writing it into the download folder first.
        val obb = File(temp.root, "Android/obb/com.example.packed/main.1.com.example.packed.obb")
        assertTrue("the game data was placed: $obb", obb.isFile)
        assertEquals(5L, obb.length())

        // A library whose files are used exactly as listed never shows the step.
        val plain = game("plain", "Plain Game", serve("/plain.apk", "APK"))
        val plainManager = manager()
        plainManager.start(plain)
        finalState(plainManager, plain.id)
        assertTrue(states(plain.id).toString(), states(plain.id).none { it is TaskState.Unpacking })
    }

    // ---- B2: the bar does not jump back while it retries ----

    @Test
    fun aRetryKeepsShowingWhatWasDownloaded() {
        val body = "x".repeat(64 * 1024)
        val calls = AtomicInteger(0)
        answers["/big.apk"] = { request ->
            when (calls.incrementAndGet()) {
                // Half the file, then the connection drops.
                1 -> MockResponse().setBody(Buffer().writeUtf8(body)).setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY)
                // The next attempt fails before its first byte.
                2 -> MockResponse().setResponseCode(503)
                // Then the rest.
                else -> {
                    val from = request.getHeader("Range")?.removePrefix("bytes=")?.removeSuffix("-")?.toLong() ?: 0
                    MockResponse().setResponseCode(if (from > 0) 206 else 200)
                        .setHeader("Content-Range", "bytes $from-${body.length - 1}/${body.length}")
                        .setBody(Buffer().writeUtf8(body.substring(from.toInt())))
                }
            }
        }
        val apk = RemoteFile(url = server.url("/big.apk").toString(), name = "big.apk", size = body.length.toLong())
        val g = game("bar", "Bar Game", apk)
        val m = manager(retryDelayMs = 300)

        m.start(g)
        assertEquals(TaskState.Done, finalState(m, g.id))

        val downloading = states(g.id).filterIsInstance<TaskState.Downloading>()
        val retries = downloading.filter { it.retry != null }
        assertTrue("no retry was seen: $downloading", retries.size >= 2)
        val firstRetry = retries.first().doneBytes
        assertTrue("nothing was downloaded before the drop", firstRetry > 0)
        for (state in retries) assertTrue("the bar went back to ${state.doneBytes} from $firstRetry", state.doneBytes >= firstRetry)
    }

    // ---- B3: checking a downloaded file is shown and can be paused ----

    @Test
    fun checkingTheDownloadedFileIsShownAndPauseStopsIt() {
        val apk = serve("/checked.apk", "APK BYTES", sha = "0".repeat(64))
        val g = game("checked", "Checked Game", apk)
        // A slow checksum: it only ends early if the job stops it.
        val m = manager(hash = { file, progress ->
            repeat(1_000) {
                Thread.sleep(10)
                progress(file.length() * (it + 1) / 1_000)
            }
            "0".repeat(64)
        })

        m.start(g)
        val verifying = awaitState(m, g.id) { it is TaskState.Verifying }
        assertEquals("checked.apk", (verifying as TaskState.Verifying).fileName)
        assertEquals(9L, verifying.totalBytes)

        val pressed = System.nanoTime()
        m.pause(g.id)
        val paused = awaitState(m, g.id, timeoutMs = 5_000) { !it.isBusy }
        val tookMs = (System.nanoTime() - pressed) / 1_000_000
        assertTrue("$paused", paused is TaskState.Paused)
        assertTrue("Pause took $tookMs ms", tookMs < 3_000)
    }

    // ---- B4: getting ready is not "waiting for another download" ----

    @Test
    fun aTaskSaysItIsGettingReadyAndThenWhichGameItWaitsFor() {
        val slowBody = "s".repeat(4 * 1024)
        answers["/slow.apk"] = { MockResponse().setBody(Buffer().writeUtf8(slowBody)).throttleBody(512, 200, TimeUnit.MILLISECONDS) }
        val first = game("first", "First Game", RemoteFile(url = server.url("/slow.apk").toString(), name = "slow.apk", size = slowBody.length.toLong()))
        val second = game("second", "Second Game", serve("/second.apk", "SECOND"))
        val m = manager()

        m.start(first)
        awaitState(m, first.id) { it is TaskState.Downloading }
        assertEquals(TaskState.Preparing(PrepStep.CheckingInstalled), states(first.id).first())

        m.start(second)
        val waiting = awaitState(m, second.id) { it is TaskState.WaitingForDownload }
        assertEquals(TaskState.WaitingForDownload("First Game", 1), waiting)
        assertEquals(TaskState.Done, finalState(m, second.id))
        // Never "waiting" before it actually waited for the slot.
        assertTrue(states(second.id).first() is TaskState.Preparing)
    }

    // ---- B5: handing over, the prompt and finishing are told apart ----

    @Test
    fun theInstallSaysHandingOverThenThePromptThenFinishing() {
        val copied = CompletableDeferred<Unit>()
        val answered = CompletableDeferred<Unit>()
        onInstall = { pkg, apks, progress ->
            val size = apks.sumOf { it.length() }
            progress.copied(size / 2, size)
            copied.await()
            progress.copied(size, size)
            progress.promptShown()
            answered.await()
            installed.actual.value = installed.actual.value + (pkg to 1L)
            InstallResult.Success
        }
        installed.lag.set(4)
        val g = game("prompt", "Prompt Game", serve("/prompt.apk", "0123456789"))
        val m = manager()

        m.start(g)
        assertEquals(TaskState.HandingOver(5, 10), awaitState(m, g.id) { it is TaskState.HandingOver && it.doneBytes > 0 })
        assertTrue("the prompt was claimed while copying", states(g.id).none { it == TaskState.Installing })
        copied.complete(Unit)
        awaitState(m, g.id) { it == TaskState.Installing }
        answered.complete(Unit)
        awaitState(m, g.id) { it == TaskState.Finishing(FinishStep.ConfirmingInstall) }
        assertEquals(TaskState.Done, finalState(m, g.id))
        val order = states(g.id).map { it::class.simpleName }.distinct()
        assertTrue(order.toString(), order.indexOf("HandingOver") < order.indexOf("Installing"))
        assertTrue(order.toString(), order.indexOf("Installing") < order.indexOf("Finishing"))
    }

    @Test
    fun aDeleteWhileFinishingCannotCutTheInstallShort() {
        installed.lag.set(6)
        val g = game("finish", "Finish Game", serve("/finish.apk", "APK"))
        val m = manager()

        m.start(g)
        awaitState(m, g.id) { it == TaskState.Finishing(FinishStep.ConfirmingInstall) }
        // Nothing on screen offers it now, but a delete from the Storage page (or a stop pressed at the
        // last moment) must not cut the install off: it is refused, with the reason.
        assertFalse(m.tasks.value[g.id]!!.state.canStop)
        m.cancel(g.id)
        assertTrue(notices.pending.value.toString(), notices.pending.value.any { it.message.contains("Nothing was deleted") })
        assertEquals(TaskState.Done, finalState(m, g.id))
        assertEquals(1L, records.find(g.packageName)?.versionCode)
    }

    // ---- B6: waiting for another game's install is said as such ----

    @Test
    fun aTaskWaitingForAnotherInstallSaysSo() {
        val answer = CompletableDeferred<Unit>()
        onInstall = { pkg, apks, progress ->
            if (pkg == "com.example.firstin") {
                val size = apks.sumOf { it.length() }
                progress.copied(size, size)
                progress.promptShown()
                answer.await()
            }
            installed.actual.value = installed.actual.value + (pkg to 1L)
            InstallResult.Success
        }
        val first = game("firstin", "First In", serve("/a.apk", "A"))
        val second = game("secondin", "Second In", serve("/b.apk", "B"))
        val m = manager()

        m.start(first)
        awaitState(m, first.id) { it == TaskState.Installing }
        m.start(second)
        assertEquals(TaskState.WaitingForInstall("First In"), awaitState(m, second.id) { it is TaskState.WaitingForInstall })
        answer.complete(Unit)
        assertEquals(TaskState.Done, finalState(m, second.id))
        // Once it waits, it never claims to be checking again.
        val history = states(second.id)
        val waitedAt = history.indexOfFirst { it is TaskState.WaitingForInstall }
        assertTrue(history.toString(), history.drop(waitedAt).none { it is TaskState.Checking })
    }

    // ---- Stop install keeps the download ----

    @Test
    fun stopDuringThePromptAsksAndroidToDropItAndKeepsTheDownloadReadyToInstall() {
        // As Android after the commit: cancelling the caller does not withdraw the session; only
        // Android's answer ends it. This Android drops the session when asked.
        val answer = CompletableDeferred<InstallResult>()
        val abandoned = AtomicInteger(0)
        onInstall = { _, apks, progress ->
            val size = apks.sumOf { it.length() }
            progress.copied(size, size)
            if (!progress.mayCommit()) {
                InstallResult.Cancelled
            } else {
                progress.committed {
                    abandoned.incrementAndGet()
                    answer.complete(InstallResult.Cancelled)
                }
                progress.promptShown()
                answer.await()
            }
        }
        val g = game("stop", "Stop Game", serve("/stop.apk", "APK"))
        val m = manager()

        m.start(g)
        awaitState(m, g.id) { it == TaskState.Installing }
        m.pause(g.id)
        assertTrue("stopping is shown at once", m.tasks.value[g.id]!!.stopping)
        assertEquals(TaskState.ReadyToInstall(ReadyWhy.Stopped), finalState(m, g.id))
        assertEquals(1, abandoned.get())
        // Never said before Android answered: the prompt was still up while it stopped.
        assertTrue(states(g.id).none { it == TaskState.ReadyToInstall(ReadyWhy.PromptClosed) })
        assertTrue(File(m.downloadRoot, "${g.safeId}/stop.apk").isFile)
        assertFalse(m.tasks.value[g.id]!!.stopping)
    }

    @Test
    fun stopWhileTheAppIsStillCopiedIntoTheInstallerNeverReachesAndroid() {
        val copying = CompletableDeferred<Unit>()
        onInstall = { _, apks, progress ->
            val size = apks.sumOf { it.length() }
            progress.copied(size / 2, size)
            copying.complete(Unit)
            // The copy goes on until the job is stopped (each block checks for it, as the real one does).
            awaitCancellation()
        }
        val g = game("copying", "Copying Game", serve("/copying.apk", "0123456789"))
        val m = manager()

        m.start(g)
        runBlocking { withTimeout(10_000) { copying.await() } }
        m.pause(g.id)

        // Not committed yet: the job was cancelled at once, and the download is kept.
        assertEquals(TaskState.ReadyToInstall(ReadyWhy.Stopped), finalState(m, g.id))
        assertTrue(File(m.downloadRoot, "${g.safeId}/copying.apk").isFile)
    }

    // ---- B22: a stalled download is shown as waiting, not with an old speed ----

    @Test
    fun aStalledDownloadIsShownAsWaitingForTheServer() {
        val body = "z".repeat(2_000)
        answers["/stall.apk"] = { MockResponse().setBody(Buffer().writeUtf8(body)).throttleBody(1_000, 1_500, TimeUnit.MILLISECONDS) }
        val g = game("stall", "Stall Game", RemoteFile(url = server.url("/stall.apk").toString(), name = "stall.apk", size = body.length.toLong()))
        val m = manager(stallAfterMs = 300)

        m.start(g)
        val stalled = awaitState(m, g.id) { it is TaskState.Downloading && it.stalled } as TaskState.Downloading
        assertEquals(0L, stalled.bytesPerSecond)
        assertEquals(TaskState.Done, finalState(m, g.id))
    }

    // ---- the job's steps ----

    @Test
    fun aRunningJobKnowsItsSteps() {
        val gate = CompletableDeferred<Unit>()
        onInstall = { pkg, apks, progress ->
            val size = apks.sumOf { it.length() }
            progress.copied(size, size)
            progress.promptShown()
            gate.await()
            installed.actual.value = installed.actual.value + (pkg to 1L)
            InstallResult.Success
        }
        val g = game("steps", "Steps Game", serve("/steps.apk", "APK"))
        val m = manager()

        m.start(g)
        awaitState(m, g.id) { it == TaskState.Installing }
        assertEquals("Step 3 of 4: installing", dev.questshelf.tasks.stepText(m.tasks.value[g.id]!!))
        gate.complete(Unit)
        assertEquals(TaskState.Done, finalState(m, g.id))
        assertTrue(m.tasks.value[g.id]!!.steps.isEmpty())
    }
}
