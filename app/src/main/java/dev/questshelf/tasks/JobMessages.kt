package dev.questshelf.tasks

import dev.questshelf.download.FatalDownloadException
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

/** "The server answered 503 for notes.apk": the downloader's wording of an HTTP refusal. */
private val HTTP_STATUS = Regex("""answered (\d{3})\b""")

/**
 * The failed state of [title]'s job when downloading [fileName] ended with [error], for good (a
 * refusal retrying cannot fix) or after the retries. A [FatalDownloadException] is already worded
 * for the user by the downloader and is shown exactly as it is. Otherwise a known cause gets a
 * plain sentence and the next step; running out of storage is [FailureKind.NotEnoughSpace], so the
 * screen can offer the Storage page. An unknown cause keeps its own words after a plain lead.
 */
fun downloadFailure(title: String, fileName: String, error: Throwable): TaskState.Failed {
    val message = error.message.orEmpty()
    // A refusal retrying cannot fix: the downloader words it for the user (a file on the server that
    // does not match the catalog, a checksum mismatch, a missing file). Shown exactly as it is.
    if (error is FatalDownloadException && message.isNotBlank()) return TaskState.Failed(message)
    if (message.contains("ENOSPC") || message.contains("No space left", ignoreCase = true)) {
        return TaskState.Failed(
            "The headset ran out of storage while $title downloaded. Free up space on the Storage page, then press " +
                "Try again. What was downloaded is kept.",
            kind = FailureKind.NotEnoughSpace,
        )
    }
    val status = HTTP_STATUS.find(message)?.groupValues?.get(1)?.toIntOrNull()
    val text = when {
        // A retried HTTP answer: 408, 429 and 5xx (the downloader gives up on other 4xx at once, above).
        status != null && (status == 408 || status == 429 || status >= 500) ->
            "The server is having trouble sending $fileName (it answered $status). Try again later; what was " +
                "downloaded is kept."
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
        // unknown reason's own words, which may hold sentences of their own, come last.
        message.isNotBlank() -> "The download of $title did not finish. Press Try again; what was downloaded is kept. " +
            "The reason given: $message"
        else -> "The download of $title did not finish. Press Try again; what was downloaded is kept."
    }
    return TaskState.Failed(text)
}

/** Not enough free space to download [title]: what it needs, what is free, and how much to free where. */
fun notEnoughSpaceText(title: String, neededBytes: Long, freeBytes: Long): String =
    "There is not enough free space to download $title: it needs about ${formatBytes(neededBytes)} free, and " +
        "${formatBytes(freeBytes)} is free. Free up at least ${formatBytes((neededBytes - freeBytes).coerceAtLeast(0))} " +
        "on the Storage page, then press Try again."

/** The one notice about downloads found cut off at start (QuestShelf closed while they ran); null when there are none. */
fun interruptedDownloadsText(titles: List<String>): String? = when (titles.size) {
    0 -> null
    1 -> "The download of ${titles.single()} stopped when QuestShelf closed. Resume it on the Downloads page."
    else -> "${titles.size} downloads stopped when QuestShelf closed: ${titles.joinToString(", ")}. Resume them on the " +
        "Downloads page."
}

/**
 * Why a download cannot be deleted now, written to follow "Could not delete the download of X: ":
 * its install is past the point where it can be stopped. [withAndroid]: the APK is with Android,
 * waiting for its answer (the system prompt may still be open); otherwise the app is installed and
 * the rest of the job is running. Always says that nothing was deleted.
 */
fun deleteRefusedReason(withAndroid: Boolean): String =
    if (withAndroid) {
        "Android has the install now and is waiting for its answer, so the download is still needed. Nothing was " +
            "deleted. If the system install prompt is still open, answer or close it first."
    } else {
        "it is being installed right now, so the download is still needed. Nothing was deleted. QuestShelf deletes " +
            "it when the install has finished."
    }

/** The notice when Delete download on [title]'s task is refused ([deleteRefusedReason]). */
fun deleteRefusedText(title: String, withAndroid: Boolean): String =
    "Could not delete the download of $title: ${deleteRefusedReason(withAndroid)}"
