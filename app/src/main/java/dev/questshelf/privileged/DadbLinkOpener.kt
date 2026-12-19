package dev.questshelf.privileged

import dadb.Dadb
import java.io.IOException

/**
 * The only code that talks to real ADB: the `dadb` library connecting to the headset's own
 * adbd at [host]:[port] (it listens there after `adb tcpip 5555`). Kept as thin as possible;
 * every decision about the answers is in [AdbShellHelper] and [ShellAnswers].
 *
 * [socketTimeoutMs] bounds every read, including the wait while the headset shows "Allow USB
 * debugging?" and a slow `rm -rf` of a large game folder, so it is generous.
 */
class DadbLinkOpener(
    private val keys: AdbKeyStore,
    private val host: String = "127.0.0.1",
    private val port: Int = 5555,
    private val connectTimeoutMs: Int = 5_000,
    private val socketTimeoutMs: Int = HelperState.APPROVAL_WINDOW_MS.toInt(),
) : AdbLinkOpener {

    override fun open(): AdbLink {
        val dadb = Dadb.create(host, port, keys.loadOrCreate(), connectTimeoutMs, socketTimeoutMs)
        try {
            // dadb connects lazily: asking about a feature connects and authorises now.
            if (!dadb.supportsFeature("shell_v2")) {
                throw IOException("this headset's ADB service does not offer the shell QuestShelf needs")
            }
        } catch (e: Exception) {
            // Closing what never fully opened; the original failure is what matters.
            runCatching { dadb.close() }
            throw e
        }
        return DadbLink(dadb)
    }

    private class DadbLink(private val dadb: Dadb) : AdbLink {
        override fun shell(command: ShellCommand): ShellResult {
            val response = dadb.shell(command.text)
            return ShellResult(response.exitCode, response.allOutput)
        }

        override fun close() = dadb.close()
    }
}
