package dev.questshelf.install

import android.os.Environment
import dev.questshelf.data.RemoteFile
import dev.questshelf.update.DiskFile
import dev.questshelf.util.SafePaths
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * Puts game data files into Android/obb/<package>/ on shared storage.
 *
 * Since Android 11 apps cannot normally write there. Apps that hold the "install unknown
 * apps" permission are the exception, which is how store and installer apps deliver
 * expansion files.
 */
class ObbInstaller(
    private val obbRoot: () -> File = { File(Environment.getExternalStorageDirectory(), "Android/obb") },
    /** Renames a file; false if that is not possible (for example across file systems). Replaced in tests. */
    private val move: (from: File, to: File) -> Boolean = { from, to -> from.renameTo(to) },
    /** Deletes one file; false if it is still there. Replaced in tests. */
    private val remove: (File) -> Boolean = { it.delete() },
) {
    /** The shared Android/obb folder. */
    val root: File get() = obbRoot()

    /** `Android/obb/<packageName>`. Throws if [packageName] is not a plain folder name directly in it. */
    @Throws(IOException::class)
    fun dirFor(packageName: String): File = SafePaths.childOf(root, packageName)

    /**
     * The plain files directly in `Android/obb/<packageName>` (folders left out); empty if there is
     * no such folder or it cannot be listed. Whether one of them is the catalog's file is decided by
     * `dev.questshelf.update.planUpdate`, never by its name alone.
     */
    @Throws(IOException::class)
    fun listFiles(packageName: String): List<DiskFile> =
        dirFor(packageName).listFiles().orEmpty()
            .filter { it.isFile }
            .map { DiskFile(it.name, it.length(), it.lastModified()) }

    /** The game-data file [name] of [packageName]. Throws if [name] is not a plain file name directly in that folder. */
    @Throws(IOException::class)
    fun fileFor(packageName: String, name: String): File = SafePaths.childOf(dirFor(packageName), name)

    /**
     * Deletes the one file [name] in `Android/obb/<packageName>`. Only a plain file directly in
     * that folder ([SafePaths.childOf]); a folder of that name is never touched. True once it is
     * gone (or was not there), false if it could not be deleted.
     */
    @Throws(IOException::class)
    fun deleteFile(packageName: String, name: String): Boolean {
        val target = fileFor(packageName, name)
        if (!target.exists()) return true
        if (!target.isFile) return false
        return remove(target) || !target.exists()
    }

    /**
     * Moves each downloaded file into the game's data folder.
     *
     * The new file is first put next to the target as `<name>.tmp` (moved there, or copied if
     * a move is not possible), and only then swapped in with one atomic rename. Until that
     * rename, an existing file of the same name is left untouched, so any failure keeps the
     * game data that was there before.
     *
     * The download is never deleted before it is in place. If the swap fails after the
     * download was moved (not copied) into `<name>.tmp`, it is put back where it was, by a move
     * or else a copy, so a retry finds it. Only if neither works is it left as `<name>.tmp`,
     * and the error says so; it is not deleted.
     *
     * [onProgress] gets the index of the file being placed and the bytes of it placed so far: a
     * move reports the whole file at once, a copy every block. It is only a report: placing is not
     * stopped part way.
     */
    @Throws(IOException::class)
    fun install(
        packageName: String,
        files: List<Pair<RemoteFile, File>>,
        onProgress: (file: Int, doneBytes: Long) -> Unit = { _, _ -> },
    ) {
        val dir = dirFor(packageName)
        dir.mkdirs()
        if (!dir.isDirectory) {
            throw IOException(
                "Could not create the game data folder Android/obb/$packageName. " +
                    "Allow QuestShelf under \"Install unknown apps\", restart it and try again",
            )
        }
        for ((index, pair) in files.withIndex()) {
            val (remote, source) = pair
            val target = SafePaths.childOf(dir, remote.fileName)
            // Only files that were just downloaded are passed in (what is already in place is
            // decided by the update plan), so a missing one is a real problem.
            if (!source.isFile) throw IOException("${remote.fileName} is missing, download it again")
            val temp = SafePaths.childOf(dir, remote.fileName + ".tmp")
            // A working copy left by an earlier attempt that stopped half way.
            temp.delete()
            onProgress(index, 0)
            val size = source.length()
            val moved = move(source, temp)
            if (moved) {
                onProgress(index, size)
            } else {
                // A plain move is not possible between these folders: copy instead.
                try {
                    copy(source, temp) { done -> onProgress(index, done) }
                } catch (e: IOException) {
                    // Only a partial copy is lost; the download itself was not touched.
                    temp.delete()
                    throw IOException("Could not copy ${remote.fileName} into Android/obb/$packageName: ${e.message}", e)
                }
            }
            try {
                Files.move(temp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            } catch (e: IOException) {
                val failure = "Could not finish copying ${remote.fileName} into Android/obb/$packageName"
                if (!moved) {
                    // The download is still where it was; the working copy is not needed.
                    temp.delete()
                    throw IOException(failure, e)
                }
                // The working copy is the download itself: put it back for a retry, never delete it.
                if (!putBack(temp, source)) {
                    throw IOException(
                        "$failure. The downloaded file could not be put back and was left as " +
                            "Android/obb/$packageName/${temp.name}",
                        e,
                    )
                }
                throw IOException(failure, e)
            }
            // After a copy the download is no longer needed; after a move it is already gone.
            source.delete()
        }
    }

    private fun copy(from: File, to: File, onCopied: (Long) -> Unit = {}) {
        from.inputStream().use { input ->
            to.outputStream().use { output ->
                val buffer = ByteArray(1 shl 20)
                var done = 0L
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    output.write(buffer, 0, read)
                    done += read
                    onCopied(done)
                }
            }
        }
    }

    /** Moves [temp] back to [source], or copies it there. True once [source] holds the whole file again. */
    private fun putBack(temp: File, source: File): Boolean {
        if (move(temp, source)) return true
        return try {
            copy(temp, source)
            // The download is whole again in its own place; the working copy can go.
            temp.delete()
            true
        } catch (e: IOException) {
            // A partial copy back is useless and in the way; the working copy keeps the data.
            source.delete()
            false
        }
    }
}
