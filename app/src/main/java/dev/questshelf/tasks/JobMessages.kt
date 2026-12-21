package dev.questshelf.tasks

import dev.questshelf.download.FatalDownloadException
import dev.questshelf.update.InstalledNow
import dev.questshelf.util.formatBytes
import java.io.EOFException
import java.io.InterruptedIOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.ProtocolException
import java.net.SocketException
import java.net.UnknownHostException
import javax.net.ssl.SSLException

/*
 * What the task manager tells the user about a job: why a download ended, why there is no room,
 * which downloads QuestShelf's closing cut off, and why a download cannot be deleted right now.
 * Plain sentences that say what happened and what to do next, never an exception's class name or
 * a raw network message for a known cause. Pure; tested by JobMessagesTest.
 */

/**
 * "The server answered 503 for notes.apk": the downloader's wording of an HTTP refusal, from its
 * start, so a file name that happens to contain "answered 404" in another message is not read as one.
 */
private val HTTP_STATUS = Regex("""^The server answered (\d{3}) for """)

/**
 * The failed state of [title]'s job when downloading [fileName] ended with [error], for good (a
 * refusal retrying cannot fix) or after the retries. A [FatalDownloadException] the downloader
 * worded for the user (a file that does not match the catalog, a checksum mismatch) is shown exactly
 * as it is; one that only carries the server's HTTP status (a 404, say) gets a sentence of its own.
 * Otherwise a known cause gets a plain sentence and the next step; running out of storage is
 * [FailureKind.NotEnoughSpace], so the screen can offer the Storage page. An unknown cause keeps its
 * own words after a plain lead.
 */
fun downloadFailure(title: String, fileName: String, error: Throwable): TaskState.Failed {
    val message = error.message.orEmpty()
    val status = HTTP_STATUS.find(message)?.groupValues?.get(1)?.toIntOrNull()
    // A refusal retrying cannot fix, worded for the user by the downloader. Shown exactly as it is,
    // unless all it says is the server's status code.
    if (error is FatalDownloadException && message.isNotBlank() && status == null) return TaskState.Failed(message)
    if (message.contains("ENOSPC") || message.contains("No space left", ignoreCase = true)) {
        return TaskState.Failed(
            "The headset ran out of storage while $title downloaded. Free up space on the Storage page, then press " +
                "Try again. What was downloaded is kept.",
            kind = FailureKind.NotEnoughSpace,
        )
    }
    val text = when {
        // A retried HTTP answer: 408, 429 and 5xx (the downloader gives up on other 4xx at once).
        status != null && (status == 408 || status == 429 || status >= 500) ->
            "The server is having trouble sending $fileName (it answered $status). Try again later; what was " +
                "downloaded is kept."
        // The rest are refusals that the same request meets again: the next step is the catalog entry.
        status == 404 || status == 410 ->
            "The server does not have $fileName (it answered $status). Check that the catalog entry for $title points " +
                "to the right address, then press Try again."
        status == 401 || status == 403 ->
            "The server would not send $fileName (it answered $status). It may need a sign-in or block downloads " +
                "from the headset. Check the server and the catalog entry for $title, then press Try again."
        status != null ->
            "The server refused the request for $fileName (it answered $status). Check the catalog entry for $title, " +
                "then press Try again."
        error is UnknownHostException ->
            "QuestShelf could not find the server for $title: its address did not resolve. Check that the headset is " +
                "on Wi-Fi and that the address in the catalog is right, then press Try again."
        error is ConnectException || error is NoRouteToHostException ->
            "QuestShelf could not reach the server for $title. If the files come from your PC, check that its server " +
                "is running and that the PC and the headset are on the same Wi-Fi, then press Try again."
        error is SSLException ->
            "A secure connection to the server for $title could not be set up. Check that the address in the catalog " +
                "is right (http or https), then press Try again."
        message.contains("keeps rejecting", ignoreCase = true) ->
            "$fileName on the server seems to have changed while it downloaded. Press Try again to download it from " +
                "the start."
        // A read that timed out (SocketTimeoutException is one).
        error is InterruptedIOException ->
            "The server for $title stopped answering. Check that the headset is on Wi-Fi and that the server is still " +
                "running, then press Try again. What was downloaded is kept."
        error is SocketException || error is EOFException || error is ProtocolException ||
            message.contains("incomplete", ignoreCase = true) ||
            message.contains("unexpected end of stream", ignoreCase = true) ->
            "The connection to the server kept breaking off while $title downloaded. Check the headset's Wi-Fi and " +
                "that the server is still running, then press Try again. What was downloaded is kept."
        // The cause comes first, alone in its sentence (a notice quotes only the first one); the
        // unknown reason's own words, which may hold sentences of their own, come last. Nothing is
        // said about what is on disk: for an unknown cause the downloader may have discarded the
        // part file (a server that sent more than it announced, for example).
        message.isNotBlank() -> "The download of $title did not finish. Press Try again. The reason given: $message"
        else -> "The download of $title did not finish. Press Try again."
    }
    return TaskState.Failed(text)
}

/**
 * The failed state when [title]'s download of [fileName] kept breaking off and the server sent the
 * file from the beginning again on retries instead of continuing where it stopped (seen by the task
 * manager), so each try had to start over. Says what was seen, not why.
 */
fun startedOverFailure(title: String, fileName: String): TaskState.Failed = TaskState.Failed(
    "The connection to the server kept breaking off while $title downloaded, and the server sent $fileName from " +
        "the beginning again each time instead of continuing where it stopped, so every try had to start over. " +
        "Check the headset's Wi-Fi and that the server is still running, then press Try again. A server that can " +
        "continue downloads where they stopped helps with large files.",
)

/**
 * Why [title]'s job stopped before installing because what is installed is not what it decided on
 * ([before]): it changed ([installedChangedText]), or it could not be checked just now ([now] is
 * [InstalledNow.Unknown]: nothing is known to have changed). Nothing was installed or changed either
 * way. Never suggests uninstalling.
 */
fun installedNotAsDecidedText(title: String, before: InstalledNow, now: InstalledNow): String =
    if (now == InstalledNow.Unknown) {
        "QuestShelf could not check which version of $title is installed just now, so nothing was installed or " +
            "changed. Press Try again."
    } else {
        installedChangedText(title, before, now)
    }

/** Not enough free space to download [title]: what it needs, what is free, and how much to free where. */
fun notEnoughSpaceText(title: String, neededBytes: Long, freeBytes: Long): String =
    "There is not enough free space to download $title: it needs about ${formatBytes(neededBytes)} free, and " +
        "${formatBytes(freeBytes)} is free. Free up at least ${formatBytes((neededBytes - freeBytes).coerceAtLeast(0))} " +
        "on the Storage page, then press Try again."

/**
 * Not enough free space to write the files inside [title]'s release out: what they need, what is free,
 * and what was not done. Said apart from [notEnoughSpaceText] because the numbers and the next step
 * differ: nothing needs fetching again — the archive is already on the headset, and is what the room
 * is needed alongside.
 */
fun notEnoughSpaceToUnpackText(title: String, neededBytes: Long, freeBytes: Long): String =
    "There is not enough free space to unpack $title: the files inside it need about ${formatBytes(neededBytes)} " +
        "free, and ${formatBytes(freeBytes)} is free. Nothing was installed and nothing was deleted. Free up at " +
        "least ${formatBytes((neededBytes - freeBytes).coerceAtLeast(0))} on the Storage page, then press Try " +
        "again; the archive it downloaded is kept, so it is not fetched again."

/** The one notice about downloads found cut off at start (QuestShelf closed while they ran); null when there are none. */
fun interruptedDownloadsText(titles: List<String>): String? = when (titles.size) {
    0 -> null
    1 -> "The download of ${titles.single()} stopped when QuestShelf closed. Resume it on the Downloads page."
    else -> "${titles.size} downloads stopped when QuestShelf closed: ${titles.joinToString(", ")}. Resume them on the " +
        "Downloads page."
}

/** Why "Delete download" cannot run for a task now ([deleteRefusal]). */
enum class DeleteRefusal {
    /** It waits for another game's install before its own: Stop install comes first. */
    InLineToInstall,

    /** The APK is being handed to Android, or Android has it and its answer is awaited (the prompt may be open). */
    WithAndroid,

    /** Past the point of no return without Android: the app is installed, game data is placed, or the job finishes. */
    Installing,
}

/**
 * Whether "Delete download" may run for a task in [state]: null if it may, otherwise why not. The
 * rule of the game page and the Storage page. [committed]: the job is past its point of no return
 * (`JobGate`). Only the task manager knows that, so a page passes false. The task manager uses this
 * same rule when a delete is confirmed (`GameTaskManager.deleteRefusalNow`, `stopForDelete`), with
 * whether its job is committed, and words its refusal with [deleteRefusedReason], so a page and the
 * task manager refuse the same states with the same words.
 */
fun deleteRefusal(state: TaskState, committed: Boolean): DeleteRefusal? = when {
    state is TaskState.HandingOver || state == TaskState.Installing -> DeleteRefusal.WithAndroid
    state is TaskState.WaitingForInstall && !committed -> DeleteRefusal.InLineToInstall
    committed || (state.isBusy && !state.canStop) -> DeleteRefusal.Installing
    else -> null
}

/**
 * Why a download cannot be deleted now ([refusal]), written to follow "Could not delete the
 * download of X: ". Always says that nothing was deleted, and what to do instead.
 */
fun deleteRefusedReason(refusal: DeleteRefusal): String = when (refusal) {
    DeleteRefusal.InLineToInstall ->
        "it waits to be installed next, so the download is still needed. Nothing was deleted. Press Stop install " +
            "first; then the download can be deleted."
    DeleteRefusal.WithAndroid ->
        "Android has the install now and is waiting for its answer, so the download is still needed. Nothing was " +
            "deleted. If the system install prompt is still open, answer or close it first."
    DeleteRefusal.Installing ->
        "it is being installed right now, so the download is still needed. Nothing was deleted. QuestShelf deletes " +
            "it when the install has finished."
}

/** The notice when Delete download on [title]'s task is refused ([deleteRefusedReason]): the same words everywhere. */
fun deleteRefusedText(title: String, refusal: DeleteRefusal): String =
    "Could not delete the download of $title: ${deleteRefusedReason(refusal)}"
