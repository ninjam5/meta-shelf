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
import okhttp3.Response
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
 *
 * A resume must not join the start of one file to the rest of another (the file on the server
 * may have changed in between). So the server's validator for the part file (a strong ETag, or
 * else Last-Modified) is kept next to it ([validatorFile]) and sent with the Range request as
 * `If-Range`: a server whose file changed answers with the whole new file, which replaces the
 * part. A part without a validator (the server sent none) is resumed only if the catalog gives
 * a size or a checksum to check the result by; otherwise it is downloaded again from the start.
 */
class FileDownloader(
    private val client: OkHttpClient,
    /** SHA-256 of a file, reporting bytes read; the callback may throw to stop. Replaced in tests. */
    private val hash: (File, (Long) -> Unit) -> String = { file, progress -> sha256(file, progress) },
) {

    /**
     * Downloads [file] to [dest]. [onProgress] gets the bytes on disk so far; [onVerify] gets the
     * bytes read so far while the finished file is checked against the catalog's checksum (which,
     * for a large file, takes a while). A cancellation stops either at the next block.
     */
    suspend fun download(
        file: RemoteFile,
        dest: File,
        headers: Map<String, String> = emptyMap(),
        onVerify: (doneBytes: Long, totalBytes: Long) -> Unit = { _, _ -> },
        onProgress: (doneBytes: Long, totalBytes: Long) -> Unit = { _, _ -> },
    ) = withContext(Dispatchers.IO) {
        if (dest.isFile && (file.size <= 0 || dest.length() == file.size)) {
            validatorFile(dest).delete()
            onProgress(dest.length(), dest.length())
            return@withContext
        }
        dest.delete()
        dest.parentFile?.mkdirs()
        val part = partFile(dest)
        val expected = file.sha256?.trim().orEmpty()

        var restarted = false
        while (true) {
            var have = if (part.isFile) part.length() else 0L
            if (file.size > 0 && have > file.size) {
                discardPart(dest)
                have = 0
            }
            if (file.size > 0 && have == file.size) break // Fully downloaded earlier; only the checks are left.

            val validator = if (have > 0) readValidator(dest) else null
            if (have > 0 && validator == null && file.size <= 0 && expected.isEmpty()) {
                // Nothing could tell the saved bytes of an older file from the new ones: start over.
                discardPart(dest)
                have = 0
            }

            val request = Request.Builder().url(file.url).apply {
                headers.forEach { (key, value) -> header(key, value) }
                if (have > 0) {
                    header("Range", "bytes=$have-")
                    if (validator != null) header("If-Range", validator)
                }
            }.build()

            val call = client.newCall(request)
            val mustRestart = try {
                abortOnCancel(call) { fetch(call, file, dest, part, have, validator, onProgress) }
            } catch (e: IOException) {
                // A Pause or Cancel aborts the call, which surfaces as an IOException from the
                // read. Report it as the cancellation it is, so it is not retried or shown as an error.
                ensureActive()
                throw e
            }
            if (!mustRestart) break
            if (restarted) throw IOException("The server keeps rejecting the download of ${dest.name}")
            restarted = true
            discardPart(dest)
        }

        if (file.size > 0 && part.length() != file.size) {
            throw IOException("${dest.name} is incomplete (${part.length()} of ${file.size} bytes)")
        }
        if (expected.isNotEmpty()) {
            ensureActive()
            val size = part.length()
            onVerify(0, size)
            // Pause and Delete work while a multi-gigabyte file is read: each block checks for them.
            val actual = hash(part) { done ->
                ensureActive()
                onVerify(done, size)
            }
            if (!actual.equals(expected, ignoreCase = true)) {
                discardPart(dest)
                throw FatalDownloadException("${dest.name} does not match its checksum, so it was discarded")
            }
        }
        if (!part.renameTo(dest)) throw IOException("Could not save ${dest.name}")
        validatorFile(dest).delete()
    }

    /** Deletes the part file of [dest] and the validator that belonged to it. */
    private fun discardPart(dest: File) {
        partFile(dest).delete()
        validatorFile(dest).delete()
    }

    /** The validator saved for [dest]'s part file; null if there is none or it cannot be read. */
    private fun readValidator(dest: File): String? = try {
        validatorFile(dest).takeIf { it.isFile }?.readText()?.trim()?.takeIf { it.isNotEmpty() }
    } catch (e: IOException) {
        // Unreadable counts as missing: the part is then resumed only if the result can be checked.
        null
    }

    /** Remembers [validator] for the part file of [dest] that is about to be written, or forgets the old one. */
    private fun saveValidator(dest: File, validator: String?) {
        val target = validatorFile(dest)
        if (validator != null) {
            target.writeText(validator)
        } else if (!target.delete() && target.exists()) {
            // A validator left from an earlier file would later vouch for these bytes.
            throw IOException("Could not prepare the download of ${dest.name}")
        }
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
     * Sends [call] (asking for the rest of the file when [haveAtStart] bytes are already in [part],
     * if it is still the file [validator] names) and appends the body to [part]. Returns true if the
     * saved part must be thrown away and the download started over.
     */
    private fun CoroutineScope.fetch(
        call: Call,
        file: RemoteFile,
        dest: File,
        part: File,
        haveAtStart: Long,
        validator: String?,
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
                // The rest of another file: a server that ignored If-Range. Start over.
                response.code == 206 && have > 0 && validator != null &&
                    validatorOf(response).let { it != null && it != validator } -> true
                else -> {
                    // 200 instead of 206 means the server ignored the Range header, or its file
                    // changed since the part was saved (If-Range): start over.
                    val resumed = response.code == 206 && have > 0
                    if (!resumed) {
                        have = 0
                        // Before the first byte, so a part cut short later knows which file it is from.
                        saveValidator(dest, validatorOf(response))
                    }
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

        /**
         * Where the server's validator for [dest]'s part file is kept: next to it, under a name
         * that starts with a dot, which no catalog file name can (`RemoteFile.fileName`).
         */
        fun validatorFile(dest: File) = File(dest.absoluteFile.parentFile, ".${dest.name}.validator")

        /**
         * What identifies the exact file [response] is about, for `If-Range`: its ETag if that is a
         * strong one (a weak `W/` tag is not allowed there), otherwise its Last-Modified date; null if
         * it has neither.
         */
        internal fun validatorOf(response: Response): String? =
            response.header("ETag")?.trim()?.takeIf { it.isNotEmpty() && !it.startsWith("W/") }
                ?: response.header("Last-Modified")?.trim()?.takeIf { it.isNotEmpty() }

        /** Bytes of [dest] already on disk, finished or partial. */
        fun bytesOnDisk(dest: File): Long = when {
            dest.isFile -> dest.length()
            else -> partFile(dest).let { if (it.isFile) it.length() else 0L }
        }

        fun sha256(file: File): String = sha256(file) { }

        /**
         * The lower-case hex SHA-256 of [file]. [onProgress] gets the bytes read so far after each
         * block; it may throw (a cancellation, for example) to stop early.
         */
        fun sha256(file: File, onProgress: (doneBytes: Long) -> Unit): String {
            val digest = MessageDigest.getInstance("SHA-256")
            file.inputStream().use { input ->
                val buffer = ByteArray(128 * 1024)
                var done = 0L
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    digest.update(buffer, 0, read)
                    done += read
                    onProgress(done)
                }
            }
            return digest.digest().joinToString("") { "%02x".format(it) }
        }
    }
}
