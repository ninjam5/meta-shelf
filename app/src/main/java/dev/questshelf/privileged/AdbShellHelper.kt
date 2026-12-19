package dev.questshelf.privileged

import dadb.AdbAuthException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.Closeable
import java.io.EOFException
import java.net.ConnectException
import java.net.SocketTimeoutException

/** One open, authorised ADB connection to the headset. Blocking; called on an IO thread. */
interface AdbLink : Closeable {
    /** Runs [command] in the shell. Throws if the connection fails. */
    fun shell(command: ShellCommand): ShellResult
}

/**
 * Opens an [AdbLink]: connects and authorises with QuestShelf's key. Blocks, possibly for a
 * long time, while the headset asks the user "Allow USB debugging?".
 */
fun interface AdbLinkOpener {
    fun open(): AdbLink
}

/**
 * The archive helper. Every decision lives here, so it can be tested without a headset;
 * [opener] is the only part that touches real ADB ([DadbLinkOpener] in the app).
 *
 * Connecting: [HelperState.Connecting], then [HelperState.WaitingForApproval] (carrying when the
 * attempt began) if it takes longer than [approvalHintDelayMs] (on the headset's own loopback the
 * only slow part is the user answering the prompt), then [HelperState.Connected] only after `id` proved the shell runs as
 * the shell user. A failure becomes [HelperState.Failed] with advice ([describeConnectFailure]),
 * except after the quiet try at start-up ([connectQuietly]), which leaves
 * [HelperState.NotConnectedAtStart]. Commands run one at a time.
 */
class AdbShellHelper(
    private val scope: CoroutineScope,
    private val opener: AdbLinkOpener,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val approvalHintDelayMs: Long = APPROVAL_HINT_DELAY_MS,
    /** The wall clock, for when an attempt began ([HelperState.WaitingForApproval.sinceMs]). */
    private val clock: () -> Long = System::currentTimeMillis,
) : PrivilegedShell {

    private val _state = MutableStateFlow<HelperState>(HelperState.NotConnected)
    override val state: StateFlow<HelperState> = _state.asStateFlow()

    /** Guards [link] and [attempt] together with state changes, so an old attempt cannot win. */
    private val lock = Any()
    private var link: AdbLink? = null
    private var attempt = 0L

    private val oneCommandAtATime = Mutex()

    /** The user asked to connect: a failure is shown as [HelperState.Failed]. */
    override fun connect() = connect(quiet = false)

    /**
     * The try QuestShelf makes by itself at start-up, with a key the headset may already trust.
     * The user did not ask for it, so a failure leaves the helper as
     * [HelperState.NotConnectedAtStart] with calm advice ([describeQuietFailure]), not as
     * [HelperState.Failed]. After a headset restart this is the normal outcome.
     */
    fun connectQuietly() = connect(quiet = true)

    private fun connect(quiet: Boolean) {
        val generation: Long
        // The headset starts waiting for an answer when the connection is opened, which is now.
        val startedAt = clock()
        synchronized(lock) {
            val now = _state.value
            if (now is HelperState.Connected || now is HelperState.Connecting || now is HelperState.WaitingForApproval) return
            generation = ++attempt
            _state.value = HelperState.Connecting
        }
        scope.launch {
            val hint = launch {
                delay(approvalHintDelayMs)
                synchronized(lock) {
                    if (attempt == generation && _state.value == HelperState.Connecting) {
                        _state.value = HelperState.WaitingForApproval(startedAt)
                    }
                }
            }
            val opened: AdbLink? = try {
                withContext(io) { openAndCheck() }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                hint.cancel()
                synchronized(lock) {
                    if (attempt == generation) {
                        _state.value = if (quiet) {
                            HelperState.NotConnectedAtStart(describeQuietFailure(e))
                        } else {
                            HelperState.Failed(describeConnectFailure(e))
                        }
                    }
                }
                null
            }
            hint.cancel()
            if (opened != null) {
                val kept = synchronized(lock) {
                    if (attempt == generation) {
                        link = opened
                        _state.value = HelperState.Connected
                        true
                    } else {
                        false
                    }
                }
                // The user disconnected (or connected again) while this attempt was running.
                if (!kept) closeQuietly(opened)
            }
        }
    }

    /** Connects and makes sure the shell is the shell user (uid 2000), not something else. */
    private fun openAndCheck(): AdbLink {
        val opened = opener.open()
        try {
            val uid = ShellAnswers.uid(opened.shell(ShellCommand.identity()))
            if (uid != ShellAnswers.SHELL_UID) throw WrongIdentityException()
            return opened
        } catch (e: Exception) {
            closeQuietly(opened)
            throw e
        }
    }

    override fun disconnect() {
        val old = synchronized(lock) {
            attempt++
            _state.value = HelperState.NotConnected
            link.also { link = null }
        }
        old?.let(::closeQuietly)
    }

    override suspend fun run(command: ShellCommand): ShellResult = oneCommandAtATime.withLock {
        val current = synchronized(lock) { link.takeIf { _state.value == HelperState.Connected } }
            ?: throw HelperNotConnectedException(NOT_CONNECTED)
        try {
            withContext(io) { current.shell(command) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            synchronized(lock) {
                if (link === current) {
                    link = null
                    _state.value = HelperState.Failed(CONNECTION_LOST)
                }
            }
            closeQuietly(current)
            throw HelperNotConnectedException(CONNECTION_LOST)
        }
    }

    // Releasing a connection that is being dropped anyway: a failure to close changes nothing.
    private fun closeQuietly(link: AdbLink) {
        runCatching { link.close() }
    }

    private class WrongIdentityException : Exception()

    companion object {
        const val APPROVAL_HINT_DELAY_MS = 1_500L

        const val NOT_CONNECTED = "The archive helper is not connected. Connect it on the Settings page."
        const val CONNECTION_LOST =
            "The connection to the archive helper was lost. Press Connect on the Settings page to connect again."
        const val NOT_LISTENING =
            "The headset is not listening for the helper. Plug it into a PC and run adb tcpip 5555, then " +
                "press Connect. This is needed again after every headset restart."
        const val NOT_ALLOWED =
            "The headset did not allow the connection. Press Connect again, then choose Allow in the " +
                "\"Allow USB debugging?\" prompt in the headset, with Always allow ticked."
        const val NO_ANSWER =
            "The \"Allow USB debugging?\" prompt in the headset was not answered in time. Press Connect again " +
                "and choose Allow, with Always allow ticked."
        const val START_NOT_LISTENING =
            "This is normal after a headset restart. To archive games, plug the headset into a PC, run adb " +
                "tcpip 5555 again, then press Connect."
        const val WRONG_IDENTITY =
            "The helper connected, but not with the rights QuestShelf expects, so it will not be used."

        /** What to tell the user when connecting failed with [e]. */
        fun describeConnectFailure(e: Throwable): String {
            val chain = generateSequence(e) { it.cause }.take(10).toList()
            return when {
                chain.any { it is WrongIdentityException } -> WRONG_IDENTITY
                chain.any { it is ConnectException } -> NOT_LISTENING
                chain.any { it is AdbAuthException } -> NOT_ALLOWED
                chain.any { it is SocketTimeoutException } -> NO_ANSWER
                chain.any { it is EOFException } -> NOT_ALLOWED
                else -> "Could not connect to the archive helper: " +
                    (e.message?.takeIf { it.isNotBlank() } ?: "something went wrong")
            }
        }

        /**
         * What to tell the user when the quiet try at start-up failed with [e]. Nobody listening is
         * expected after a headset restart and gets calm advice; any other cause keeps the advice
         * of [describeConnectFailure], which says what to do.
         */
        fun describeQuietFailure(e: Throwable): String {
            val advice = describeConnectFailure(e)
            return if (advice == NOT_LISTENING) START_NOT_LISTENING else advice
        }
    }
}
