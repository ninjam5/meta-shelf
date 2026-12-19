package dev.questshelf.util

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardOpenOption

/**
 * Keeping a copy of a private list file (archive records, install records, the ledger) that
 * could not be read, so nothing in it is lost. Each problem gets its own copy:
 * `<name>.unreadable`, then `<name>.unreadable-2`, `-3` and so on. A copy is never written over,
 * so a second problem cannot destroy the copy kept from the first.
 *
 * There are at most [MAX_COPIES] names. When all are taken (or a copy cannot be written for any
 * other reason) both functions throw, and every caller then leaves the original file exactly as it
 * is and saves nothing over it; the stores say so to the user and try again later. A fixed limit
 * means a file that keeps getting damaged cannot fill the storage with copies; reaching it takes a
 * thousand separate problems, and the price is that the list stops being saved, never that
 * something is lost.
 */
object UnreadableCopies {
    private const val SUFFIX = ".unreadable"
    private const val MAX_COPIES = 1000

    /** The first copy name next to [file] that is not taken yet; null if all [MAX_COPIES] are. */
    fun nextFor(file: File): File? {
        val dir = file.absoluteFile.parentFile
        return (1..MAX_COPIES)
            .map { n -> File(dir, file.name + SUFFIX + if (n == 1) "" else "-$n") }
            .firstOrNull { !it.exists() }
    }

    /** Moves [file] to a new copy name. Returns the copy, or throws if it could not be moved (the file then stays). */
    @Throws(IOException::class)
    fun moveAside(file: File): File {
        val aside = nextFor(file) ?: throw IOException("too many unreadable copies of ${file.name}")
        // No REPLACE_EXISTING: a name taken in the meantime fails rather than replacing that copy.
        Files.move(file.toPath(), aside.toPath())
        return aside
    }

    /** Writes [text] (the original file's content) to a new copy. Returns the copy, or throws if it could not be written. */
    @Throws(IOException::class)
    fun writeCopy(file: File, text: String): File {
        val aside = nextFor(file) ?: throw IOException("too many unreadable copies of ${file.name}")
        Files.write(aside.toPath(), text.toByteArray(Charsets.UTF_8), StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)
        return aside
    }
}
