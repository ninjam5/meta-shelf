package dev.questshelf.privileged

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.net.InetAddress
import java.net.ServerSocket

/**
 * The real `dadb` client in [DadbLinkOpener], driven by [AdbShellHelper], against [FakeAdbd] on
 * this PC's loopback. This checks the protocol use, the key handling and how failures are
 * reported. It is not the headset: Horizon OS's adbd was never part of these tests.
 */
class DadbLinkOpenerTest {

    @get:Rule
    val temp = TemporaryFolder()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val closeLater = mutableListOf<AutoCloseable>()

    @After
    fun tearDown() {
        scope.cancel()
        closeLater.forEach { runCatching { it.close() } }
    }

    private val shellId = ShellResult(0, "uid=2000(shell) gid=2000(shell) groups=2000(shell) context=u:r:shell:s0\n")

    private fun adbd(onNewKey: FakeAdbd.NewKey, answer: (String) -> ShellResult = { if (it == "id") shellId else ShellResult(0, "Success\n") }) =
        FakeAdbd(onNewKey, answer).also { closeLater += it }

    private fun helper(port: Int, socketTimeoutMs: Int = 5_000, hintMs: Long = 10_000): AdbShellHelper {
        val opener = DadbLinkOpener(
            keys = AdbKeyStore(temp.root.resolve("helper")),
            port = port,
            connectTimeoutMs = 2_000,
            socketTimeoutMs = socketTimeoutMs,
        )
        return AdbShellHelper(scope, opener, Dispatchers.IO, approvalHintDelayMs = hintMs)
    }

    private fun AdbShellHelper.awaitState(test: (HelperState) -> Boolean): HelperState =
        runBlocking { withTimeout(15_000) { state.first(test) } }

    private fun AdbShellHelper.awaitSettled(): HelperState =
        awaitState { it is HelperState.Connected || it is HelperState.Failed }

    @Test
    fun nothingListeningMeansRunAdbTcpip() {
        // A port that was free a moment ago: nothing listens there.
        val port = ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { it.localPort }
        val helper = helper(port)
        helper.connect()
        assertEquals(HelperState.Failed(AdbShellHelper.NOT_LISTENING), helper.awaitSettled())
    }

    @Test
    fun aNewKeyIsApprovedOnceAndThenTrusted() {
        val adbd = adbd(FakeAdbd.NewKey.Approve(rememberIt = true, delayMs = 600))
        val first = helper(adbd.port, hintMs = 200)
        first.connect()
        assertEquals(HelperState.WaitingForApproval, first.awaitState { it == HelperState.WaitingForApproval })
        assertEquals(HelperState.Connected, first.awaitState { it == HelperState.Connected })
        assertEquals(1, adbd.prompts)
        assertEquals(listOf("id"), adbd.commands.toList())
        first.disconnect()

        // Same key on disk, already allowed: no second prompt.
        val second = helper(adbd.port)
        second.connect()
        assertEquals(HelperState.Connected, second.awaitSettled())
        assertEquals(1, adbd.prompts)
    }

    @Test
    fun commandsRunAndReturnTheirOutputAndStatus() {
        val adbd = adbd(FakeAdbd.NewKey.Approve(rememberIt = true)) { command ->
            when (command) {
                "id" -> shellId
                "pm uninstall -k --user 0 com.example.game" -> ShellResult(0, "Success\n")
                else -> ShellResult(1, "ls: /sdcard/Android/data/com.example.game: No such file or directory\n")
            }
        }
        val helper = helper(adbd.port)
        helper.connect()
        assertEquals(HelperState.Connected, helper.awaitSettled())

        val uninstall = runBlocking { helper.run(ShellCommand.uninstallKeepingData("com.example.game", 0)) }
        assertEquals(ShellResult(0, "Success\n"), uninstall)
        val check = runBlocking { helper.run(ShellCommand.folderExists(ShellCommand.SharedFolder.Data, "com.example.game")) }
        assertEquals(1, check.exitCode)
        assertEquals(false, ShellAnswers.folderExists(check, "/sdcard/Android/data/com.example.game"))
        assertEquals(
            listOf("id", "pm uninstall -k --user 0 com.example.game", "ls -d /sdcard/Android/data/com.example.game"),
            adbd.commands.toList(),
        )
    }

    @Test
    fun aRejectedKeySaysToAllowThePrompt() {
        val adbd = adbd(FakeAdbd.NewKey.Reject)
        val helper = helper(adbd.port)
        helper.connect()
        assertEquals(HelperState.Failed(AdbShellHelper.NOT_ALLOWED), helper.awaitSettled())
    }

    @Test
    fun anUnansweredPromptTimesOutWithAdvice() {
        val adbd = adbd(FakeAdbd.NewKey.NoAnswer)
        val helper = helper(adbd.port, socketTimeoutMs = 700)
        helper.connect()
        assertEquals(HelperState.Failed(AdbShellHelper.NO_ANSWER), helper.awaitSettled())
    }

    @Test
    fun aShellThatIsNotTheShellUserIsNotUsed() {
        val adbd = adbd(FakeAdbd.NewKey.Approve(rememberIt = true)) { ShellResult(0, "uid=0(root) gid=0(root)\n") }
        val helper = helper(adbd.port)
        helper.connect()
        assertEquals(HelperState.Failed(AdbShellHelper.WRONG_IDENTITY), helper.awaitSettled())
    }

    @Test
    fun aDroppedConnectionIsReported() {
        val adbd = adbd(FakeAdbd.NewKey.Approve(rememberIt = true))
        val helper = helper(adbd.port)
        helper.connect()
        assertEquals(HelperState.Connected, helper.awaitSettled())

        adbd.close()
        val failure = runCatching { runBlocking { helper.run(ShellCommand.identity()) } }.exceptionOrNull()
        assertTrue("$failure", failure is HelperNotConnectedException)
        assertEquals(HelperState.Failed(AdbShellHelper.CONNECTION_LOST), helper.state.value)
    }
}
