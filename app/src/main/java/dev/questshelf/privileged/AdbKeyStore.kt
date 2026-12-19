package dev.questshelf.privileged

import dadb.AdbKeyPair
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * QuestShelf's own ADB key pair, made once and kept in [dir] (the app's private files folder in
 * the app; backups are off for this app, so it never leaves the headset). The headset
 * remembers the key after the user ticks "Always allow", so it must not change without need.
 * The key is never logged, shown, exported or written to shared storage.
 */
class AdbKeyStore(private val dir: File) {

    private val privateFile get() = File(dir, PRIVATE_NAME)
    private val publicFile get() = File(dir, PUBLIC_NAME)

    /** True if a complete key pair was made before (so a quiet connect at start makes sense). */
    fun hasKey(): Boolean = privateFile.isFile && publicFile.isFile

    /**
     * The key pair, made now if there is none. A half-written or unreadable pair is replaced by a
     * new one; the headset then asks the user to allow it once more.
     */
    @Synchronized
    @Throws(IOException::class)
    fun loadOrCreate(): AdbKeyPair {
        if (hasKey()) {
            try {
                return AdbKeyPair.read(privateFile, publicFile)
            } catch (e: Exception) {
                // Unreadable: fall through and make a new pair, which the headset will ask about.
            }
        }
        create()
        return AdbKeyPair.read(privateFile, publicFile)
    }

    /** Writes both halves under temporary names, then moves them in place, the private key last. */
    private fun create() {
        if (!dir.isDirectory && !dir.mkdirs()) throw IOException("Could not create the folder for the helper's key")
        val newPrivate = File(dir, "$PRIVATE_NAME.new")
        val newPublic = File(dir, "$PUBLIC_NAME.new")
        privateFile.delete()
        AdbKeyPair.generate(newPrivate, newPublic)
        Files.move(newPublic.toPath(), publicFile.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        Files.move(newPrivate.toPath(), privateFile.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
    }

    private companion object {
        const val PRIVATE_NAME = "adbkey"
        const val PUBLIC_NAME = "adbkey.pub"
    }
}
