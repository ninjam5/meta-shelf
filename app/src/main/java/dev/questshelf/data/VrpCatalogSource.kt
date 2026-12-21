package dev.questshelf.data

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.apache.commons.compress.archivers.sevenz.SevenZArchiveEntry
import org.apache.commons.compress.archivers.sevenz.SevenZFile
import java.io.ByteArrayOutputStream
import java.io.File

/**
 * The Rookie (VRP) mirror's library listing.
 *
 * This is not a JSON fetch. The mirror publishes its list only inside `meta.7z` — a
 * password-protected, solid LZMA2 archive with an encrypted header, about 64 MB — and the list is one
 * entry inside it (either name [LIST_NAMES] accepts; [VrpList] reads what comes out). The header is encrypted and
 * 7z keeps it at the end, so the bytes have to be somewhere seekable before anything can be read:
 * they are written to a scratch file, the entry is taken out, and the scratch file is deleted on the
 * way out whatever happens. Nothing here buffers a whole archive in memory (measured at about 93 MB
 * of heap for the whole thing, `docs/plan-vrp-catalog.md` section 1).
 *
 * Two other things live in the same archive and are taken in the same pass: the cover pictures under
 * `.meta/thumbnails/`, which go to [thumbnails] (they cannot be catalog picture addresses, so they are
 * looked up by package — see [LocalThumbnails]), and the short notes under `.meta/notes/`, which are a
 * few dozen kilobytes in total and go into the entries as [Game.description]. Both are the mirror's own
 * layout, so both names are matched exactly and anything else in the archive is skipped.
 *
 * The key, the User-Agent and the address all come from [mirror]; the password is separate because
 * the mirror guards its archives with one. Both secrets stay out of every message this class can
 * produce — rule 9 of `AGENTS.md` for the ADB key, extended to these by `docs/plan-vrp-catalog.md`.
 */
class VrpCatalogSource(
    private val mirror: VrpMirror,
    private val password: String,
    private val client: OkHttpClient,
    private val scratchDir: File,
    private val thumbnails: ThumbnailCache,
) : CatalogSource {

    /** An address reads well mid-sentence, and the address is what the user typed. */
    override val label: String get() = mirror.address?.host ?: mirror.baseUrl

    override suspend fun load(): Catalog = withContext(Dispatchers.IO) {
        val base = mirror.address
            ?: throw CatalogFormatException("Not a valid http(s) address: ${mirror.baseUrl}")
        val url = base.newBuilder().addPathSegment(ARCHIVE_NAME).build()
        val request = Request.Builder().url(url).apply {
            mirror.headersFor(url.toString()).forEach { (name, value) -> header(name, value) }
        }.build()

        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw CatalogFormatException(answerProblem(response.code, base.host))
            val body = response.body ?: throw CatalogFormatException("The mirror sent an empty reply.")
            val scratch = File.createTempFile("vrp-meta-", ".7z", scratchDir)
            try {
                scratch.outputStream().use { out -> body.byteStream().copyTo(out, COPY_BUFFER) }
                val contents = readArchive(scratch)
                // Tiles already drawn on screen look again, once, if covers arrived in this load.
                thumbnails.finishLoad()
                VrpList.parse(contents.list, mirror, contents.notes)
            } finally {
                // A 64 MB file that has already given up its one useful entry has no business
                // staying in the app's cache. A failed delete is not worth failing the load over.
                runCatching { scratch.delete() }
            }
        }
    }

    /**
     * The same identity the list needed, on every file of the mirror's: it guards its releases the way
     * it guards `meta.7z`, and a request that arrives as plain `okhttp` is answered 403 [measured on
     * the live mirror]. [VrpMirror.headersFor] sends it only to the mirror's own host, so a key never
     * travels to a server the catalog happens to mention elsewhere.
     */
    override fun headersFor(url: String): Map<String, String> = mirror.headersFor(url)

    /**
     * The parts this release is cut into, with their real sizes where the mirror gives them.
     *
     * The list names the archive, never its parts ([VrpVolumes] explains why only a probe can answer),
     * so this asks the mirror for `.001`, `.002`, … until a part is not there. Sizes come back from the
     * same request: a size the mirror does not give stays `0` ("unknown") rather than a guess. The
     * list's size for the archive is not a substitute for one part's — it counts every part, rounded up
     * to whole megabytes, and `download/FileDownloader.kt` holds a stated size to the byte.
     *
     * A mirror that refuses, or does not answer, is a failure the user hears about: stopping the probe
     * early would download half a game and call it finished.
     */
    override suspend fun volumesOf(file: RemoteFile): List<RemoteFile> = withContext(Dispatchers.IO) {
        val parts = VrpVolumes.find(file.url) { url -> lengthOf(url) }
        if (parts.isEmpty()) return@withContext listOf(file)
        parts.map { part ->
            RemoteFile(
                url = part.url,
                name = part.url.substringAfterLast('/'),
                // What the mirror states for this one volume, or 0 for "unknown". The list's figure is
                // never used, not even on the first part: it is the whole release in whole megabytes,
                // and a promise the server cannot meet fails the download outright.
                size = part.size,
            )
        }
    }

    /**
     * Every release on this mirror is one password-protected archive, so the job writes its app and its
     * game data out of it before it installs them (`unpack/ReleaseArchive.kt` reads the archive,
     * `unpack/ReleaseUnpacker.kt` writes it). The password itself never reaches a message.
     */
    override fun releasePasswordOf(game: Game): String = password

    /**
     * Asks the mirror for [url]'s length without fetching it: its size, `0` when it gives none, or
     * null only when it says the file is not there (404).
     *
     * Any other answer throws. A refusal or a server fault is not "the release ends here", and a
     * part that looks missing because the mirror was rude would silently shorten a release.
     */
    private fun lengthOf(url: String): Long? {
        val request = Request.Builder().url(url).head().apply {
            mirror.headersFor(url).forEach { (name, value) -> header(name, value) }
        }.build()
        val host = mirror.address?.host ?: mirror.baseUrl
        val response = try {
            client.newCall(request).execute()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw CatalogFormatException("The mirror at $host could not be asked about its files.", e)
        }
        response.use {
            return when {
                // OkHttp hands back no body for a HEAD, so its body length is always absent: the
                // stated Content-Length is the answer. Without one (a chunked server) the size stays unknown.
                it.isSuccessful -> it.header("Content-Length")?.toLongOrNull()?.takeIf { size -> size > 0 }
                    ?: it.body?.contentLength()?.takeIf { size -> size > 0 } ?: 0L
                it.code == 404 -> null
                else -> throw CatalogFormatException(answerProblem(it.code, host))
            }
        }
    }

    /** The list, and the notes the archive carries for some releases. */
    private class ArchiveContents(val list: String, val notes: Map<String, String>)

    /**
     * Reads the list out of the archive at [archive], with the password, and takes the covers and notes
     * on the way.
     *
     * Two opens, like unpack/ReleaseArchive.kt: the first reads only the header to learn which entry is
     * the list, the second walks the archive once. The walk does not stop at the list, because the
     * mirror has the list last today and could put it first tomorrow: everything before the list has to
     * be streamed through anyway to reach it, and everything after it is streamed anyway to finish the
     * archive, so reading the covers in the same pass costs no decoding at all — only the writes.
     *
     * A wrong password, a damaged download and an archive without the list all arrive as different
     * exceptions from the library (and the library's wording is not something to show a user on a
     * headset), so they are turned into one [CatalogFormatException] each, keeping the cause. Nothing
     * here repeats the password: it would end up on screen and in a notice, which is exactly what
     * rule 9 forbids for a secret. A cancelled job is passed straight back.
     */
    private fun readArchive(archive: File): ArchiveContents {
        // Two opens, like unpack/ReleaseArchive.kt: the first reads only the header to learn which
        // entry is the list, the second walks to that entry and reads it. A header read is cheap and
        // choosing before reading means an archive that offers nothing fails before any bytes move.
        val wanted = open(archive) { file -> listEntryName(file.entries.filterNot { it.isDirectory }.map { it.name }) }
            ?: throw CatalogFormatException(
                "The mirror's archive did not contain its list (${LIST_NAMES.joinToString(" or ")}).",
            )
        return open(archive) { file ->
            var list: String? = null
            val notes = LinkedHashMap<String, String>()
            var entry = file.nextEntry
            while (entry != null) {
                if (!entry.isDirectory) {
                    if (list == null && entry.name.segmentName() == wanted) list = readAll(file)
                    else readExtras(file, entry, notes)
                }
                entry = file.nextEntry
            }
            ArchiveContents(
                list ?: throw CatalogFormatException("The mirror's archive lost its list ($wanted) while reading it."),
                notes,
            )
        }
    }

    /**
     * Uses one entry that is not the list, if it is one of the two things the mirror ships beside it.
     *
     * Both names are matched exactly, because they are the mirror's own layout: a cover is
     * `.meta/thumbnails/<package>.jpg` and a note is `.meta/notes/<release name>.txt`. A cover whose
     * `<package>` is not a package name is skipped rather than turned into a path (section 5 of
     * `AGENTS.md`), and a note is kept only for the release its file name names — which is why the note
     * for a release reaches the app as that entry's [Game.description] and no lookup by name is needed
     * later. The whole notes set on the live mirror is 458 files and 36 KB, so holding them costs
     * nothing; the caps are there so an archive that changed shape cannot fill the heap.
     *
     * Neither is worth failing a load over: a game with no cover, or no note, is the ordinary case.
     */
    private fun readExtras(file: SevenZFile, entry: SevenZArchiveEntry, notes: MutableMap<String, String>) {
        val path = entry.name.replace('\\', '/')
        when {
            path.startsWith(THUMBNAIL_DIR) && path.endsWith(".jpg") -> {
                val packageName = path.substringAfterLast('/').removeSuffix(".jpg")
                if (thumbnails.needsWrite(packageName, entry.size.coerceAtLeast(0L))) {
                    // A picture that will not reach the disk leaves that tile as it was (optional work).
                    runCatching { thumbnails.write(packageName) { buffer -> file.read(buffer) } }
                }
            }
            path.startsWith(NOTE_DIR) && path.endsWith(".txt") && notes.size < MAX_NOTES -> {
                val release = path.substringAfterLast('/').removeSuffix(".txt")
                val text = runCatching { readAll(file).trim() }.getOrNull().orEmpty()
                if (release.isNotBlank() && text.isNotEmpty() && text.length <= MAX_NOTE_CHARS) notes[release] = text
            }
            else -> Unit
        }
    }

    /** Opens [archive] with the password and runs [block], turning a library failure into the user's words. */
    private inline fun <R> open(archive: File, block: (SevenZFile) -> R): R =
        try {
            SevenZFile(archive, password.toCharArray()).use(block)
        } catch (e: CancellationException) {
            throw e
        } catch (e: CatalogFormatException) {
            throw e
        } catch (e: Exception) {
            throw CatalogFormatException(
                "The mirror's list archive could not be read. If its password has changed, set the new one in Settings.",
                e,
            )
        }

    /**
     * Which of [names] is the list, or null when none of them is. The match is on the **last path
     * segment** and must equal one of [LIST_NAMES]: the archive also carries `.meta/thumbnails/…jpg`
     * and `.meta/upload.config`, and `endsWith` would let a `GameList.txt.bak` or some future
     * `notes/GameList.old` be taken for the library. A nested entry whose name is exactly right is
     * accepted (the mirror has moved things before, and a wrapper folder must not break a load).
     */
    internal fun listEntryName(names: List<String>): String? =
        LIST_NAMES.firstNotNullOfOrNull { wanted -> names.firstOrNull { it.segmentName() == wanted } }

    /** The last `/`-or-`\` separated part of an archive entry name. */
    private fun String.segmentName(): String = this.substringAfterLast('/').substringAfterLast('/').substringAfterLast('\\')
    /** The rest of the current entry. The list is a few hundred KB, so holding it is reasonable. */
    private fun readAll(file: SevenZFile): String {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(COPY_BUFFER)
        var count = file.read(buffer)
        while (count > 0) {
            out.write(buffer, 0, count)
            count = file.read(buffer)
        }
        return out.toString(Charsets.UTF_8.name())
    }

    /** What to tell the user about an answer that is not the file. Never the key, never the password. */
    private fun answerProblem(code: Int, host: String): String = when (code) {
        401, 403 -> "The mirror refused the request ($code). Its key or address may have changed; both are in Settings."
        404 -> "The mirror at $host has no list to give ($code)."
        429 -> "$host is answering too many requests right now ($code). Try again in a few minutes."
        in 500..599 -> "$host could not serve the list ($code). Try again later."
        else -> "The mirror answered $code."
    }

    companion object {
        /** The archive the mirror publishes its list in. */
        const val ARCHIVE_NAME = "meta.7z"

        /** The entry inside it. The mirror keeps the list at the top level under this exact name. */
        const val LIST_NAME = "VRP-GameList.txt"

        /**
         * Every name the mirror has used for that entry. It renamed the file once — the older
         * `VRP-GameList.txt`, plain `GameList.txt` today (measured on the live archive 2026-12-21:
         * 3,085 rows, and exactly one entry named either) — and a load that knew only the first one
         * would report a list that is plainly there as missing. Listed in preference order: today's
         * spelling first, so an archive that somehow carried both would be read as the mirror reads it.
         */
        val LIST_NAMES = listOf("GameList.txt", LIST_NAME)

        /** The mirror's covers, one per package (see [LocalThumbnails]). */
        const val THUMBNAIL_DIR = ".meta/thumbnails/"

        /** The mirror's short per-release notes, which become [Game.description]. */
        const val NOTE_DIR = ".meta/notes/"

        /** Bounds on what is held in memory: the live archive is far under both. */
        const val MAX_NOTES = 4_096
        const val MAX_NOTE_CHARS = 4_096

        private const val COPY_BUFFER = 64 * 1024
    }
}
