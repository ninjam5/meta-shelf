package dev.questshelf.privileged

import kotlinx.coroutines.flow.StateFlow
import java.io.IOException

/** Where the archive helper's connection stands. */
sealed interface HelperState {
    /** Not connected, and nothing went wrong (never tried, or the user disconnected). */
    data object NotConnected : HelperState

    /**
     * Not connected: the quiet try when QuestShelf started did not reach the helper. The user did
     * not ask for it, so it is not shown as a failure; [advice] calmly says what to do (after a
     * headset restart, run `adb tcpip 5555` again and press Connect).
     */
    data class NotConnectedAtStart(val advice: String) : HelperState

    data object Connecting : HelperState

    /**
     * The headset is showing "Allow USB debugging?" and waits for the user to answer it. [sinceMs]
     * is when this connection attempt began (wall clock, ms since 1970): the headset's wait, and
     * [APPROVAL_WINDOW_MS], run from then. The Settings page counts down from it, so the countdown
     * does not start again when the page is opened again.
     */
    data class WaitingForApproval(val sinceMs: Long) : HelperState

    /** Connected, and checked to be running as the shell user. */
    data object Connected : HelperState

    /** The last attempt failed. [reason] is written for the user and says what to do. */
    data class Failed(val reason: String) : HelperState

    companion object {
        /** How long a connection attempt waits for the user to answer "Allow USB debugging?" before it gives up. */
        const val APPROVAL_WINDOW_MS = 120_000L
    }
}

/** Thrown by [PrivilegedShell.run] when there is no working connection. The message is for the user. */
class HelperNotConnectedException(message: String) : IOException(message)

/**
 * A shell with ADB rights on the headset itself (the "archive helper"). Only the archive code
 * holds one; screens see [HelperController], which cannot run anything.
 */
interface PrivilegedShell : HelperController {
    /**
     * Runs [command] and waits for it. Throws [HelperNotConnectedException] if not
     * [HelperState.Connected] or if the connection breaks while it runs.
     */
    suspend fun run(command: ShellCommand): ShellResult
}

/** What a screen may do with the helper: watch its state, connect and disconnect. */
interface HelperController {
    val state: StateFlow<HelperState>

    /** Starts connecting unless already connected or connecting. Progress and failure go to [state]. */
    fun connect()

    fun disconnect()
}
