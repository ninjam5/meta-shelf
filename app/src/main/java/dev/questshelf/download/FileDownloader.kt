package dev.questshelf.download

import dev.questshelf.data.RemoteFile
import dev.questshelf.util.formatBytes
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
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.security.MessageDigest
import java.util.Locale

/** A download error that retrying will not fix (missing file, wrong checksum, ...). */
open class FatalDownloadException(message: String) : IOException(message)

/**
 * The file on the server is not the size the catalog gives ([expectedBytes]): it is [serverBytes]
 * long, or, when that is null, longer than the catalog says. Nothing of it is kept. Retrying
 * downloads the same wrong file again, so this is permanent until the catalog or the server changes.
 */
class FileSizeMismatchException(
    message: String,
    val expectedBytes: Long,
    val serverBytes: Long?,
) : FatalDownloadException(message)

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
 * A 206 answer is joined to the part only if its `Content-Range` starts exactly where the part ends.
 *
 * When the catalog gives a size, nothing is written past it, and a file on the server of another
 * size ends the download for good ([FileSizeMismatchException]) as soon as that is certain: the
 * answer announces another length (`Content-Length`, or the total in the `Content-Range` of a 206
 * or a 416), a byte arrives past the catalog size, or an answer with a definite end
 * (a length, chunked, HTTP/2) ends short. An answer without any of these that ends short may be
 * a dropped connection, so that stays a retryable [IOException]. The last byte of the catalog size
 * is written only once the answer has ended, so a part never reaches the catalog size (which
 * counts as complete) unless the file really ended there. Progress never passes the catalog size.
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
            } catch (e: FileSizeMismatchException) {
                // Not the file the catalog lists: nothing of it may be resumed later.
                discardPart(dest)
                throw e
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
            // An answer that ended short without showing that the server's file is shorter (see
            // receive): it may have been cut off, so this is worth another try.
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
     * saved part must be thrown away and the download started over. Throws
     * [FileSizeMismatchException] (the caller discards the part) when the server's file is certainly
     * not the catalog's size.
     */
    private fun CoroutineScope.fetch(
        call: Call,
        file: RemoteFile,
        dest: File,
        part: File,
        haveAtStart: Long,
        validator: String?,
        onProgress: (doneBytes: Long, totalBytes: Long) -> Unit,
    ): Boolean = call.execute().use { response ->
        val range = parseContentRange(response.header("Content-Range"))
        when {
            // The server refuses our offset: the saved part does not fit its file. If it says how
            // long its file is and that is not the catalog's size, starting over cannot help.
            response.code == 416 -> {
                val serverSize = range?.total
                if (file.size > 0 && serverSize != null && serverSize != file.size) {
                    throw mismatch(dest, file.size, serverSize)
                }
                true
            }
            !response.isSuccessful -> {
                val message = "The server answered ${response.code} for ${dest.name}"
                if (response.code in 400..499 && response.code != 408 && response.code != 429) {
                    throw FatalDownloadException(message)
                }
                throw IOException(message)
            }
            // The rest of another file: a server that ignored If-Range. Start over.
            response.code == 206 && haveAtStart > 0 && validator != null &&
                validatorOf(response).let { it != null && it != validator } -> true
            // A part of the file that does not start where ours ends (or does not say where it
            // starts) cannot be joined to it. Start over.
            response.code == 206 && range?.start != haveAtStart -> {
                if (haveAtStart == 0L) throw IOException("The server sent the wrong part of ${dest.name}")
                true
            }
            else -> {
                receive(response, range, file, dest, part, haveAtStart, onProgress)
                false
            }
        }
    }

    /**
     * Writes the body of a successful [response] to [part]: appended for a 206 that continues it,
     * from the start otherwise (200 instead of 206 means the server ignored the Range header, or its
     * file changed since the part was saved and If-Range made it send the whole new one).
     */
    private fun CoroutineScope.receive(
        response: Response,
        range: ContentRange?,
        file: RemoteFile,
        dest: File,
        part: File,
        haveAtStart: Long,
        onProgress: (doneBytes: Long, totalBytes: Long) -> Unit,
    ) {
        val resumed = response.code == 206 && haveAtStart > 0
        val have = if (resumed) haveAtStart else 0L
        val body = response.body ?: throw IOException("Empty reply for ${dest.name}")
        val length = body.contentLength()
        // The size of the whole file on the server, if this answer says it.
        val announced = when {
            response.code == 206 && range?.total != null -> range.total
            length >= 0 -> have + length
            else -> null
        }
        if (file.size > 0 && announced != null && announced != file.size) throw mismatch(dest, file.size, announced)

        if (!resumed) {
            // The old bytes go before the new file's validator is saved: a part must never be
            // named as a file it is not from, or a later resume would join the two.
            if (part.exists() && !part.delete()) throw IOException("Could not prepare the download of ${dest.name}")
            // Before the first byte, so a part cut short later knows which file it is from.
            saveValidator(dest, validatorOf(response))
        }
        val total = if (file.size > 0) file.size else announced ?: -1L
        // Nothing is written past this: the catalog's size, else what the server announced.
        val limit = if (total >= 0) total else Long.MAX_VALUE
        var done = have
        var held = -1 // The byte that reaches the limit, written only once the answer has ended.
        var overflow = false
        FileOutputStream(part, resumed).use { out ->
            val input = body.byteStream()
            val buffer = ByteArray(128 * 1024)
            onProgress(done, total)
            while (true) {
                ensureActive()
                val read = input.read(buffer)
                if (read < 0) break
                val room = if (limit == Long.MAX_VALUE) read else (limit - 1 - done).coerceIn(0, read.toLong()).toInt()
                if (room > 0) {
                    out.write(buffer, 0, room)
                    done += room
                    onProgress(done, total)
                }
                val extra = read - room
                if (extra > 0) {
                    if (held >= 0 || extra > 1 || done + 1 > limit) {
                        overflow = true
                        break
                    }
                    held = buffer[room].toInt() and 0xFF
                }
            }
            if (!overflow && held >= 0) {
                out.write(held)
                done += 1
                onProgress(done, total)
            }
        }
        if (overflow) {
            if (file.size > 0) throw mismatch(dest, file.size, null)
            // No catalog size: the server sent more than it announced. Those bytes cannot be trusted.
            discardPart(dest)
            throw IOException("The server sent more of ${dest.name} than it said it would")
        }
        // A short answer with a definite end is the whole file the server has. Without one (the
        // connection simply closed) it may have been cut off: the caller reports it as incomplete.
        if (file.size > 0 && done < file.size && announced == null && endIsDefinite(response, length)) {
            throw mismatch(dest, file.size, done)
        }
    }

    /** Where a 206 answer's bytes start and how long the whole file is; either may be unknown. */
    internal data class ContentRange(val start: Long?, val total: Long?)

    companion object {
        private val CONTENT_RANGE = Regex("""^\s*bytes\s+(?:(\d+)-\d+|\*)\s*/\s*(\d+|\*)\s*$""", RegexOption.IGNORE_CASE)

        /**
         * Reads a `Content-Range` value: `bytes 5-10/11` (a 206), or the 416 form with an asterisk in
         * place of the range; the total may be an asterisk too (unknown). Null if absent or malformed.
         */
        internal fun parseContentRange(value: String?): ContentRange? {
            val match = value?.let { CONTENT_RANGE.matchEntire(it) } ?: return null
            return ContentRange(
                start = match.groupValues[1].takeIf { it.isNotEmpty() }?.toLongOrNull(),
                total = match.groupValues[2].toLongOrNull(),
            )
        }

        /**
         * True if a body that ended without an error is certainly all the server sent: it had a
         * length, was chunked (the last chunk marks the end), or came over HTTP/2 or QUIC (the stream
         * is closed explicitly). An HTTP/1 body with neither ends when the connection closes, which
         * looks the same as a connection that broke.
         */
        private fun endIsDefinite(response: Response, length: Long): Boolean =
            length >= 0 ||
                response.header("Transfer-Encoding")?.contains("chunked", ignoreCase = true) == true ||
                response.protocol == Protocol.HTTP_2 ||
                response.protocol == Protocol.H2_PRIOR_KNOWLEDGE ||
                response.protocol == Protocol.QUIC

        /** The file on the server is [serverBytes] long (null: longer than [catalogBytes]), not [catalogBytes]. */
        private fun mismatch(dest: File, catalogBytes: Long, serverBytes: Long?): FileSizeMismatchException {
            val server = when {
                serverBytes == null -> "larger"
                formatBytes(serverBytes) != formatBytes(catalogBytes) -> formatBytes(serverBytes)
                else -> exactBytes(serverBytes)
            }
            val catalog = if (serverBytes != null && formatBytes(serverBytes) == formatBytes(catalogBytes)) {
                exactBytes(catalogBytes)
            } else {
                formatBytes(catalogBytes)
            }
            return FileSizeMismatchException(
                "The file ${dest.name} on the server does not match the catalog: the catalog says $catalog, but the " +
                    "server's file is $server. QuestShelf did not keep it, and trying again will not help. The catalog " +
                    "entry needs to list the file that is on the server now (or the server needs the file the catalog lists).",
                expectedBytes = catalogBytes,
                serverBytes = serverBytes,
            )
        }

        private fun exactBytes(bytes: Long) = String.format(Locale.US, "%,d bytes", bytes)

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
