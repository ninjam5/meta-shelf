package dev.questshelf.privileged

import dadb.AdbAuthException
import dadb.AdbConnectException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.EOFException
import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class AdbShellHelperTest {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @After
    fun tearDown() = scope.cancel()

    private class FakeLink(private val answer: (ShellCommand) -> ShellResult) : AdbLink {
        val ran: MutableList<String> = Collections.synchronizedList(mutableListOf())

        @Volatile
        var closed = false

        override fun shell(command: ShellCommand): ShellResult {
            ran += command.text
            return answer(command)
        }

        override fun close() {
            closed = true
        }
    }

    private val shellId = ShellResult(0, "uid=2000(shell) gid=2000(shell) groups=2000(shell) context=u:r:shell:s0\n")

    private fun shellLink(other: (ShellCommand) -> ShellResult = { ShellResult(0, "Success\n") }) =
        FakeLink { if (it == ShellCommand.identity()) shellId else other(it) }

    private fun helper(opener: AdbLinkOpener, hintMs: Long = 10_000) =
        AdbShellHelper(scope, opener, Dispatchers.IO, approvalHintDelayMs = hintMs)

    private fun AdbShellHelper.awaitState(test: (HelperState) -> Boolean): HelperState =
        runBlocking { withTimeout(5_000) { state.first(test) } }

    private fun AdbShellHelper.awaitSettled(): HelperState = awaitState {
        it is HelperState.Connected || it is HelperState.Failed || it is HelperState.NotConnected ||
            it is HelperState.NotConnectedAtStart
    }

    private val notListening = AdbConnectException("Failed to connect to 127.0.0.1:5555", ConnectException("Connection refused"))

    // ---- connecting ----

    @Test
    fun connectsOnlyAfterTheShellUserIsConfirmed() {
        val link = shellLink()
        val helper = helper({ link })
        assertEquals(HelperState.NotConnected, helper.state.value)

        helper.connect()
        assertEquals(HelperState.Connected, helper.awaitSettled())
        assertEquals(listOf("id"), link.ran.toList())
    }

    @Test
    fun aShellThatIsNotTheShellUserIsRefused() {
        for (answer in listOf(ShellResult(0, "uid=0(root) gid=0(root)\n"), ShellResult(0, "garbage"), ShellResult(1, ""))) {
            val link = FakeLink { answer }
            val helper = helper({ link })
            helper.connect()
            assertEquals(HelperState.Failed(AdbShellHelper.WRONG_IDENTITY), helper.awaitSettled())
            assertTrue("the link was left open", link.closed)
        }
    }

    @Test
    fun aRefusedConnectionSaysToRunAdbTcpip() {
        val helper = helper({ throw AdbConnectException("Failed to connect to 127.0.0.1:5555", ConnectException("Connection refused")) })
        helper.connect()
        val state = helper.awaitSettled()
        assertEquals(HelperState.Failed(AdbShellHelper.NOT_LISTENING), state)
        assertTrue(AdbShellHelper.NOT_LISTENING.contains("adb tcpip 5555"))
        assertTrue(AdbShellHelper.NOT_LISTENING.contains("after every headset restart"))
    }

    @Test
    fun aRejectedKeySaysToAllowThePrompt() {
        val helper = helper({ throw AdbAuthException("Device rejected authentication (unauthorized)") })
        helper.connect()
        assertEquals(HelperState.Failed(AdbShellHelper.NOT_ALLOWED), helper.awaitSettled())
        assertTrue(AdbShellHelper.NOT_ALLOWED.contains("Allow USB debugging?"))
        assertTrue(AdbShellHelper.NOT_ALLOWED.contains("Always allow"))
    }

    @Test
    fun anUnansweredPromptSaysSo() {
        val helper = helper({ throw AdbConnectException("Connection handshake failed", SocketTimeoutException("Read timed out")) })
        helper.connect()
        assertEquals(HelperState.Failed(AdbShellHelper.NO_ANSWER), helper.awaitSettled())
    }

    @Test
    fun failuresAreDescribedByTheirCause() {
        assertEquals(AdbShellHelper.NOT_ALLOWED, AdbShellHelper.describeConnectFailure(AdbConnectException("x", EOFException())))
        assertEquals(
            "Could not connect to the archive helper: this headset's ADB service does not offer the shell QuestShelf needs",
            AdbShellHelper.describeConnectFailure(IOException("this headset's ADB service does not offer the shell QuestShelf needs")),
        )
        assertEquals(
            "Could not connect to the archive helper: something went wrong",
            AdbShellHelper.describeConnectFailure(IllegalStateException()),
        )
    }

    @Test
    fun aSlowConnectWaitsForTheUsersApproval() {
        val approved = CountDownLatch(1)
        val link = shellLink()
        val helper = helper({
            approved.await(5, TimeUnit.SECONDS)
            link
        }, hintMs = 50)
        helper.connect()
        assertTrue(helper.awaitState { it is HelperState.WaitingForApproval } is HelperState.WaitingForApproval)

        approved.countDown()
        assertEquals(HelperState.Connected, helper.awaitState { it == HelperState.Connected })
    }

    @Test
    fun theApprovalWaitCarriesWhenTheAttemptBegan() {
        // The countdown on the Settings page reads this, so opening the page again does not restart it.
        val approved = CountDownLatch(1)
        val clock = java.util.concurrent.atomic.AtomicLong(1_000_000)
        val helper = AdbShellHelper(scope, {
            approved.await(5, TimeUnit.SECONDS)
            shellLink()
        }, Dispatchers.IO, approvalHintDelayMs = 50, clock = clock::get)
        helper.connect()
        clock.set(1_060_000)
        assertEquals(HelperState.WaitingForApproval(sinceMs = 1_000_000), helper.awaitState { it is HelperState.WaitingForApproval })
        approved.countDown()
        helper.awaitState { it == HelperState.Connected }
    }

    @Test
    fun aQuickConnectNeverShowsTheApprovalWait() {
        val seen = Collections.synchronizedList(mutableListOf<HelperState>())
        val helper = helper({ shellLink() }, hintMs = 200)
        val watcher = scope.launch { helper.state.collect { seen += it } }
        helper.connect()
        helper.awaitSettled()
        Thread.sleep(400)
        watcher.cancel()
        assertTrue("states: $seen", seen.none { it is HelperState.WaitingForApproval })
        assertEquals(HelperState.Connected, helper.state.value)
    }

    @Test
    fun connectIsIgnoredWhileConnectingOrConnected() {
        val opened = AtomicInteger()
        val release = CountDownLatch(1)
        val helper = helper({
            opened.incrementAndGet()
            release.await(5, TimeUnit.SECONDS)
            shellLink()
        })
        helper.connect()
        helper.connect()
        release.countDown()
        helper.awaitState { it == HelperState.Connected }
        helper.connect()
        Thread.sleep(100)
        assertEquals(1, opened.get())
    }

    @Test
    fun disconnectingWhileConnectingWins() {
        val release = CountDownLatch(1)
        val link = shellLink()
        val helper = helper({
            release.await(5, TimeUnit.SECONDS)
            link
        })
        helper.connect()
        helper.disconnect()
        assertEquals(HelperState.NotConnected, helper.state.value)

        release.countDown()
        // The attempt finishes, sees it was given up, and closes what it opened.
        val deadline = System.currentTimeMillis() + 5_000
        while (!link.closed && System.currentTimeMillis() < deadline) Thread.sleep(10)
        assertTrue(link.closed)
        assertEquals(HelperState.NotConnected, helper.state.value)
    }

    @Test
    fun itCanConnectAgainAfterAFailure() {
        val attempts = AtomicInteger()
        val helper = helper({
            if (attempts.incrementAndGet() == 1) throw AdbConnectException("Failed", ConnectException("refused"))
            shellLink()
        })
        helper.connect()
        assertTrue(helper.awaitSettled() is HelperState.Failed)
        helper.connect()
        assertEquals(HelperState.Connected, helper.awaitState { it == HelperState.Connected })
    }

    // ---- the quiet try at start-up ----

    @Test
    fun aQuietTryAtStartThatFindsNoListenerIsNotAnError() {
        // After a headset restart nothing listens until adb tcpip 5555 is run again; the user did nothing wrong.
        val helper = helper({ throw notListening })
        helper.connectQuietly()
        val state = helper.awaitSettled()

        assertEquals(HelperState.NotConnectedAtStart(AdbShellHelper.START_NOT_LISTENING), state)
        assertTrue(AdbShellHelper.START_NOT_LISTENING.contains("adb tcpip 5555"))
        assertTrue(AdbShellHelper.START_NOT_LISTENING.contains("headset restart"))
        assertTrue(AdbShellHelper.START_NOT_LISTENING.contains("press Connect"))
    }

    @Test
    fun aQuietTryThatFailsForAnotherReasonKeepsItsAdviceButIsNotAnError() {
        val helper = helper({ throw AdbAuthException("Device rejected authentication (unauthorized)") })
        helper.connectQuietly()
        assertEquals(HelperState.NotConnectedAtStart(AdbShellHelper.NOT_ALLOWED), helper.awaitSettled())
    }

    @Test
    fun aQuietTryCanConnect() {
        val helper = helper({ shellLink() })
        helper.connectQuietly()
        assertEquals(HelperState.Connected, helper.awaitSettled())
    }

    @Test
    fun pressingConnectAfterAQuietFailureReportsARealFailure() {
        val helper = helper({ throw notListening })
        helper.connectQuietly()
        assertTrue(helper.awaitSettled() is HelperState.NotConnectedAtStart)

        // Now the user asked: a failure is shown as one.
        helper.connect()
        assertEquals(HelperState.Failed(AdbShellHelper.NOT_LISTENING), helper.awaitState { it is HelperState.Failed })
    }

    // ---- running commands ----

    @Test
    fun nothingRunsWithoutAConnection() {
        val opened = AtomicInteger()
        val helper = helper({
            opened.incrementAndGet()
            shellLink()
        })
        try {
            runBlocking { helper.run(ShellCommand.uninstallKeepingData("com.example.game", 0)) }
            fail("ran without a connection")
        } catch (e: HelperNotConnectedException) {
            assertEquals(AdbShellHelper.NOT_CONNECTED, e.message)
        }
        assertEquals("running a command must not connect by itself", 0, opened.get())
    }

    @Test
    fun aCommandRunsOnTheLinkAndReturnsItsAnswer() {
        val link = shellLink { ShellResult(0, "package:com.example.game\n") }
        val helper = helper({ link })
        helper.connect()
        helper.awaitState { it == HelperState.Connected }

        val command = ShellCommand.listPackages("com.example.game", 0, includeUninstalled = true)
        val result = runBlocking { helper.run(command) }
        assertEquals(ShellResult(0, "package:com.example.game\n"), result)
        assertEquals(listOf("id", command.text), link.ran.toList())
    }

    @Test
    fun aLostConnectionIsReportedAndClosed() {
        val link = shellLink { throw IOException("Connection reset") }
        val helper = helper({ link })
        helper.connect()
        helper.awaitState { it == HelperState.Connected }

        try {
            runBlocking { helper.run(ShellCommand.uninstallKeepingData("com.example.game", 0)) }
            fail("a broken connection was not reported")
        } catch (e: HelperNotConnectedException) {
            assertEquals(AdbShellHelper.CONNECTION_LOST, e.message)
        }
        assertEquals(HelperState.Failed(AdbShellHelper.CONNECTION_LOST), helper.state.value)
        assertTrue(link.closed)
    }

    @Test
    fun disconnectClosesTheLinkAndStopsCommands() {
        val link = shellLink()
        val helper = helper({ link })
        helper.connect()
        helper.awaitState { it == HelperState.Connected }

        helper.disconnect()
        assertEquals(HelperState.NotConnected, helper.state.value)
        assertTrue(link.closed)
        try {
            runBlocking { helper.run(ShellCommand.identity()) }
            fail("ran after disconnect")
        } catch (e: HelperNotConnectedException) {
            // Expected.
        }
    }
}
