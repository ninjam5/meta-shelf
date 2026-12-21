package dev.questshelf.data

import dev.questshelf.util.SafePaths
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File

/**
 * Cover pictures a library source keeps in a place the catalog cannot point at.
 *
 * The mirror publishes its covers inside its own `meta.7z`, as `.meta/thumbnails/<package>.jpg`. They
 * cannot become an [Game.iconUrl]: [sanitizeCatalog] deliberately drops any picture address that is not
 * http(s), so a catalog someone else wrote cannot point the image loader at a private file or another
 * app's data (`AGENTS.md` section 5). A source that ships its own pictures therefore hands them over by
 * package name instead, and the trust rule stays exactly as it was.
 */
interface LocalThumbnails {
    /** The saved cover for [packageName], or null when there is none. */
    fun fileFor(packageName: String): File?

    /**
     * Counts the times a load put new pictures where a tile could see them. A tile asks once per game
     * (a folder stat is not something to repeat on every frame), so this is what makes an already drawn
     * letter turn into a cover after the load that brought it.
     */
    val version: StateFlow<Int>
}

/** A library that ships no pictures: every tile keeps its coloured letter. */
object NoThumbnails : LocalThumbnails {
    override fun fileFor(packageName: String): File? = null
    override val version = MutableStateFlow(0)
}

/**
 * The mirror's covers, as `<package>.jpg` in one folder of the app's cache.
 *
 * In the cache and not in private storage because every one of them can be fetched again from the
 * mirror at any time; the catalog is the thing worth keeping. The whole set measured on the live mirror
 * is 2,984 pictures and 65.5 MB for 3,055 titles (`docs/plan-vrp-catalog.md` section 16).
 *
 * A name only becomes a path after [PackageNames.isValid] and [SafePaths.childOf], and a picture is
 * written under a temporary name and moved into place, so the loader is never handed half a JPEG and
 * keeps a torn one.
 */
class ThumbnailCache(private val dir: File) : LocalThumbnails {

    private val _version = MutableStateFlow(0)
    override val version: StateFlow<Int> = _version.asStateFlow()

    /** Set while this cache writes a picture; [finishLoad] turns that into a new [version]. */
    private var wroteOne = false

    /** The cover on disk for [packageName], or null if there is no whole one. */
    override fun fileFor(packageName: String): File? =
        targetFor(packageName)?.takeIf { it.isFile && it.length() > 0L }

    /**
     * True when [packageName]'s cover has to be written: nothing there, or something the size the
     * archive does not state. The size the archive gives for its own entry is the only cheap check that
     * the file on disk is that picture, so a load of an unchanged mirror writes nothing at all.
     */
    fun needsWrite(packageName: String, declaredSize: Long): Boolean {
        val file = targetFor(packageName) ?: return false
        if (!file.isFile || file.length() == 0L) return true
        return declaredSize > 0L && file.length() != declaredSize
    }

    /**
     * Copies the bytes [read] hands back (the archive's entry, already positioned at its first byte;
     * it answers -1 or 0 when it is finished) to [packageName]'s cover, and returns whether a whole
     * picture is now on disk. A function and not a stream, because the archive's own reader is not one.
     *
     * A picture that will not write is not a failure to report: a game shown with its letter is a
     * normal sight in this app, and nothing about the game itself changes. The half-written temporary
     * file is removed so it cannot grow into a picture later.
     */
    fun write(packageName: String, read: (ByteArray) -> Int): Boolean {
        if (!PackageNames.isValid(packageName)) return false
        val target = targetFor(packageName) ?: return false
        val temp = child(target.name + TMP_SUFFIX) ?: return false
        return try {
            dir.mkdirs()
            temp.outputStream().use { out ->
                val buffer = ByteArray(BUFFER)
                var count = read(buffer)
                while (count > 0) {
                    out.write(buffer, 0, count)
                    count = read(buffer)
                }
            }
            if (temp.length() > 0L && temp.renameTo(target)) {
                wroteOne = true
                true
            }
            else {
                temp.delete()
                false
            }
        } catch (e: Exception) {
            // Optional work (rule 7 of AGENTS.md): a cover is missing, the library is still the library.
            temp.delete()
            false
        }
    }

    /** The cover of one package: `<package>.jpg` in [dir], or null if [packageName] is not a package name. */
    private fun targetFor(packageName: String): File? =
        if (!PackageNames.isValid(packageName)) null else child("$packageName.jpg")

    /**
     * Called by the source once an archive has been walked: the tiles look again, once, if anything
     * actually arrived.
     */
    fun finishLoad() {
        if (!wroteOne) return
        wroteOne = false
        _version.value += 1
    }

    /**
     * [name] as a file inside [dir], or null when it is not one plain name. [SafePaths.childOf] is the
     * check that decides, because this is where a name from outside becomes a path (section 5 of
     * `AGENTS.md`); it refuses anything with a separator, and anything that would land elsewhere.
     */
    private fun child(name: String): File? =
        if (!SafePaths.isSingleSegment(name)) null else runCatching { SafePaths.childOf(dir, name) }.getOrNull()

    private companion object {
        const val TMP_SUFFIX = ".part"
        const val BUFFER = 32 * 1024
    }
}
