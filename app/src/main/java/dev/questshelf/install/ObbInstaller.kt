package dev.questshelf.install

import android.os.Environment
import dev.questshelf.data.RemoteFile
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
) {
    /** The shared Android/obb folder. */
    val root: File get() = obbRoot()

    /** `Android/obb/<packageName>`. Throws if [packageName] is not a plain folder name directly in it. */
    @Throws(IOException::class)
    fun dirFor(packageName: String): File = SafePaths.childOf(root, packageName)

    /** True if [file] is already in the game's data folder. */
    @Throws(IOException::class)
    fun isInPlace(packageName: String, file: RemoteFile): Boolean {
        val target = SafePaths.childOf(dirFor(packageName), file.fileName)
        return target.isFile && (file.size <= 0 || target.length() == file.size)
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
     */
    @Throws(IOException::class)
    fun install(packageName: String, files: List<Pair<RemoteFile, File>>) {
        val dir = dirFor(packageName)
        dir.mkdirs()
        if (!dir.isDirectory) {
            throw IOException(
                "Could not create the game data folder Android/obb/$packageName. " +
                    "Allow QuestShelf under \"Install unknown apps\", restart it and try again",
            )
        }
        for ((remote, source) in files) {
            val target = SafePaths.childOf(dir, remote.fileName)
            if (!source.isFile) {
                if (isInPlace(packageName, remote)) continue
                throw IOException("${remote.fileName} is missing, download it again")
            }
            val temp = SafePaths.childOf(dir, remote.fileName + ".tmp")
            // A working copy left by an earlier attempt that stopped half way.
            temp.delete()
            val moved = move(source, temp)
            if (!moved) {
                // A plain move is not possible between these folders: copy instead.
                try {
                    copy(source, temp)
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

    private fun copy(from: File, to: File) {
        from.inputStream().use { input ->
            to.outputStream().use { output -> input.copyTo(output, 1 shl 20) }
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
