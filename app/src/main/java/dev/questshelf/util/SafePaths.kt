package dev.questshelf.util

import java.io.File
import java.io.IOException

/** A name that must not be turned into a path: it could point outside the folder it was meant for. */
class UnsafePathException(message: String) : IOException(message)

/**
 * The one check used wherever a name from outside (a catalog entry, a folder listing, the
 * UI) becomes a path that is written to or deleted. Pure JVM, so it is unit tested.
 */
object SafePaths {

    /**
     * True if [name] can only mean one entry directly inside a folder: not blank, not `.` or
     * `..`, no path separator and no NUL character.
     */
    fun isSingleSegment(name: String): Boolean =
        name.isNotBlank() &&
            name != "." &&
            name != ".." &&
            name.none { it == '/' || it == '\\' || it == '\u0000' }

    /**
     * Returns `root/name`, after checking that it really is a direct child of [root]: [name] is a
     * single segment, and the canonical path of the result (links and `..` resolved) has the
     * canonical [root] as its parent. Throws [UnsafePathException] otherwise.
     */
    @Throws(IOException::class)
    fun childOf(root: File, name: String): File {
        if (!isSingleSegment(name)) throw UnsafePathException("\"$name\" is not a valid file or folder name")
        val child = File(root, name)
        val canonicalRoot = root.canonicalFile
        if (child.canonicalFile.parentFile != canonicalRoot) {
            throw UnsafePathException("\"$name\" points outside ${root.name}")
        }
        return child
    }
}
