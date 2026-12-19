package dev.questshelf

import dev.questshelf.install.InstallResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicLong

/** A short message for the user, shown by `AppRoot` until they dismiss it. */
data class Notice(val id: Long, val message: String)

/**
 * The one way to tell the user about a problem that has no other place on screen, for
 * example an uninstall the system refused or a delete that did not happen. Safe to call
 * from any thread.
 */
interface Notices {
    /** Messages not dismissed yet, oldest first. */
    val pending: StateFlow<List<Notice>>

    fun show(message: String)

    fun dismiss(id: Long)
}

class NoticeBoard : Notices {
    private val nextId = AtomicLong(1)
    private val _pending = MutableStateFlow<List<Notice>>(emptyList())
    override val pending: StateFlow<List<Notice>> = _pending.asStateFlow()

    override fun show(message: String) {
        val notice = Notice(nextId.getAndIncrement(), message)
        _pending.update { it + notice }
    }

    override fun dismiss(id: Long) {
        _pending.update { list -> list.filterNot { it.id == id } }
    }
}

/**
 * Starts [block] in this scope for something the user asked for. If it fails, the user is
 * told "[failure]: <reason>" through [notices] instead of the app crashing. Cancellation is
 * not a failure and stays silent.
 */
fun CoroutineScope.launchReporting(
    notices: Notices,
    failure: String,
    block: suspend CoroutineScope.() -> Unit,
): Job = launch {
    try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        notices.show(problemText(failure, e))
    }
}

/** "[failure]: <reason>", where the reason is the exception's own message when it has one. */
fun problemText(failure: String, e: Throwable): String =
    "$failure: ${e.message?.takeIf { it.isNotBlank() } ?: "something went wrong"}"

/**
 * What to tell the user after asking the system to uninstall [label]: null when there is
 * nothing to say (it worked, or the user said no in the system prompt).
 */
fun uninstallProblem(label: String, result: InstallResult): String? = when (result) {
    InstallResult.Success, InstallResult.Cancelled -> null
    is InstallResult.Failure -> "Could not uninstall $label: ${result.message}"
}
