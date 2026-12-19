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

/** What a notice is about; the bar shows the kinds apart, so a success never looks like a problem. */
enum class NoticeKind {
    /** Something went wrong or was refused. Always plain. */
    Problem,

    /** Something the user should know or do (a download waits for Install). */
    Info,

    /** Something finished well. */
    Success,
}

/** A place a notice can take the user to. */
enum class NoticeAction(val label: String) {
    OpenDownloads("Open Downloads"),
    OpenStorage("Open Storage"),
}

/**
 * Which kind of good news a success notice is. [Installed] and [Updated] may get an optional playful
 * line under them. [Freed] says the notice is about a deleted download: it never gets one, whoever
 * posts it, because a delete is never joked about (rule 18; `noticeQuip` in `ui/AppRoot.kt`).
 */
enum class Cheer { Installed, Updated, Freed }

/**
 * A short message for the user, shown by `AppRoot` until they dismiss it. [cheer] is only ever
 * set on a [NoticeKind.Success] notice.
 */
data class Notice(
    val id: Long,
    val message: String,
    val kind: NoticeKind = NoticeKind.Problem,
    val action: NoticeAction? = null,
    val cheer: Cheer? = null,
)

/**
 * The one way to tell the user about something that has no other place on screen, for
 * example an uninstall the system refused, a delete that did not happen, or a download that
 * finished while they were on another page. Safe to call from any thread.
 */
interface Notices {
    /** Messages not dismissed yet, oldest first. */
    val pending: StateFlow<List<Notice>>

    /** A problem. */
    fun show(message: String) = post(message, NoticeKind.Problem)

    /** A notice of [kind]; [action] adds a button that goes there; [cheer] is ignored unless it is a success. */
    fun post(message: String, kind: NoticeKind, action: NoticeAction? = null, cheer: Cheer? = null)

    fun dismiss(id: Long)

    fun dismissAll()
}

class NoticeBoard : Notices {
    private val nextId = AtomicLong(1)
    private val _pending = MutableStateFlow<List<Notice>>(emptyList())
    override val pending: StateFlow<List<Notice>> = _pending.asStateFlow()

    override fun post(message: String, kind: NoticeKind, action: NoticeAction?, cheer: Cheer?) {
        val notice = Notice(nextId.getAndIncrement(), message, kind, action, cheer.takeIf { kind == NoticeKind.Success })
        _pending.update { it + notice }
    }

    override fun dismiss(id: Long) {
        _pending.update { list -> list.filterNot { it.id == id } }
    }

    override fun dismissAll() {
        _pending.value = emptyList()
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

/** The information notice after Android reported that [label] was uninstalled. Plain: never playful. */
fun uninstalledText(label: String): String = "$label is uninstalled."
