package dev.questshelf.download

import dev.questshelf.data.RemoteFile
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.security.MessageDigest

/** A download error that retrying will not fix (missing file, wrong checksum, ...). */
class FatalDownloadException(message: String) : IOException(message)

/**
 * Downloads one file with resume support.
 *
 * Data goes to "<dest>.part" first. If that file already exists the download continues
 * from where it stopped, using an HTTP Range request. The part file only becomes [dest]
 * once its size and checksum have been checked.
 */
class FileDownloader(private val client: OkHttpClient) {

    suspend fun download(
        file: RemoteFile,
        dest: File,
        headers: Map<String, String> = emptyMap(),
        onProgress: (doneBytes: Long, totalBytes: Long) -> Unit = { _, _ -> },
    ) = withContext(Dispatchers.IO) {
        if (dest.isFile && (file.size <= 0 || dest.length() == file.size)) {
            onProgress(dest.length(), dest.length())
            return@withContext
        }
        dest.delete()
        dest.parentFile?.mkdirs()
        val part = partFile(dest)

        var restarted = false
        while (true) {
            var have = if (part.isFile) part.length() else 0L
            if (file.size > 0 && have > file.size) {
                part.delete()
                have = 0
            }
            if (file.size > 0 && have == file.size) break // Fully downloaded earlier; only the checks are left.

            val request = Request.Builder().url(file.url).apply {
                headers.forEach { (key, value) -> header(key, value) }
                if (have > 0) header("Range", "bytes=$have-")
            }.build()

            val call = client.newCall(request)
            val mustRestart = try {
                abortOnCancel(call) { fetch(call, file, dest, part, have, onProgress) }
            } catch (e: IOException) {
                // A Pause or Cancel aborts the call, which surfaces as an IOException from the
                // read. Report it as the cancellation it is, so it is not retried or shown as an error.
                ensureActive()
                throw e
            }
            if (!mustRestart) break
            if (restarted) throw IOException("The server keeps rejecting the download of ${dest.name}")
            restarted = true
            part.delete()
        }

        if (file.size > 0 && part.length() != file.size) {
            throw IOException("${dest.name} is incomplete (${part.length()} of ${file.size} bytes)")
        }
        val expected = file.sha256?.trim().orEmpty()
        if (expected.isNotEmpty()) {
            ensureActive()
            val actual = sha256(part)
            if (!actual.equals(expected, ignoreCase = true)) {
                part.delete()
                throw FatalDownloadException("${dest.name} does not match its checksum, so it was discarded")
            }
        }
        if (!part.renameTo(dest)) throw IOException("Could not save ${dest.name}")
    }

    /**
     * Runs the blocking [block] and cancels [call] as soon as the coroutine is cancelled, so a
     * read stuck on a quiet connection ends at once instead of after the read timeout.
     */
    private suspend fun <T> abortOnCancel(call: Call, block: CoroutineScope.() -> T): T = coroutineScope {
        // UNDISPATCHED: the watcher is waiting before the blocking call starts, so no cancel is missed.
        val watcher = launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                awaitCancellation()
            } finally {
                call.cancel()
            }
        }
        try {
            block()
        } finally {
            watcher.cancel()
        }
    }

    /**
     * Sends [call] (asking for the rest of the file when [haveAtStart] bytes are already in [part])
     * and appends the body to [part]. Returns true if the saved part must be thrown away and the
     * download started over.
     */
    private fun CoroutineScope.fetch(
        call: Call,
        file: RemoteFile,
        dest: File,
        part: File,
        haveAtStart: Long,
        onProgress: (doneBytes: Long, totalBytes: Long) -> Unit,
    ): Boolean {
        var have = haveAtStart
        return call.execute().use { response ->
            when {
                // The server refuses our offset: the saved part no longer matches the file.
                response.code == 416 -> true
                !response.isSuccessful -> {
                    val message = "The server answered ${response.code} for ${dest.name}"
                    if (response.code in 400..499 && response.code != 408 && response.code != 429) {
                        throw FatalDownloadException(message)
                    }
                    throw IOException(message)
                }
                else -> {
                    // 200 instead of 206 means the server ignored the Range header: start over.
                    val resumed = response.code == 206 && have > 0
                    if (!resumed) have = 0
                    val body = response.body ?: throw IOException("Empty reply for ${dest.name}")
                    val length = body.contentLength()
                    val total = when {
                        file.size > 0 -> file.size
                        length >= 0 -> have + length
                        else -> -1L
                    }
                    FileOutputStream(part, resumed).use { out ->
                        val input = body.byteStream()
                        val buffer = ByteArray(128 * 1024)
                        var done = have
                        onProgress(done, total)
                        while (true) {
                            ensureActive()
                            val read = input.read(buffer)
                            if (read < 0) break
                            out.write(buffer, 0, read)
                            done += read
                            onProgress(done, total)
                        }
                    }
                    false
                }
            }
        }
    }

    companion object {
        fun partFile(dest: File) = File(dest.path + ".part")

        /** Bytes of [dest] already on disk, finished or partial. */
        fun bytesOnDisk(dest: File): Long = when {
            dest.isFile -> dest.length()
            else -> partFile(dest).let { if (it.isFile) it.length() else 0L }
        }

        fun sha256(file: File): String {
            val digest = MessageDigest.getInstance("SHA-256")
            file.inputStream().use { input ->
                val buffer = ByteArray(128 * 1024)
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    digest.update(buffer, 0, read)
                }
            }
            return digest.digest().joinToString("") { "%02x".format(it) }
        }
    }
}
