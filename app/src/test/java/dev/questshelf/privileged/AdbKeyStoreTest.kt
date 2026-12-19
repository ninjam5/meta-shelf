package dev.questshelf.privileged

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class AdbKeyStoreTest {

    @get:Rule
    val temp = TemporaryFolder()

    private val dir get() = File(temp.root, "helper")

    @Test
    fun aKeyIsMadeOnceAndThenKept() {
        val store = AdbKeyStore(dir)
        assertFalse(store.hasKey())

        store.loadOrCreate()
        assertTrue(store.hasKey())
        val privateKey = File(dir, "adbkey").readBytes()
        val publicKey = File(dir, "adbkey.pub").readBytes()

        AdbKeyStore(dir).loadOrCreate()
        assertArrayEquals("the key changed", privateKey, File(dir, "adbkey").readBytes())
        assertArrayEquals(publicKey, File(dir, "adbkey.pub").readBytes())
    }

    @Test
    fun onlyTheTwoKeyFilesAreLeftInItsOwnFolder() {
        AdbKeyStore(dir).loadOrCreate()
        assertEquals(setOf("adbkey", "adbkey.pub"), dir.list()!!.toSet())
        assertEquals(listOf("helper"), temp.root.list()!!.toList())
    }

    @Test
    fun aHalfWrittenPairIsReplaced() {
        dir.mkdirs()
        File(dir, "adbkey.pub").writeText("left over")
        val store = AdbKeyStore(dir)
        assertFalse("a lone public key is not a key pair", store.hasKey())

        store.loadOrCreate()
        assertTrue(store.hasKey())
        assertTrue(File(dir, "adbkey").readText().startsWith("-----BEGIN PRIVATE KEY-----"))
        assertFalse(File(dir, "adbkey.pub").readText() == "left over")
    }

    @Test
    fun anUnreadableKeyIsReplaced() {
        dir.mkdirs()
        File(dir, "adbkey").writeText("not a key")
        File(dir, "adbkey.pub").writeText("not a key either")
        val store = AdbKeyStore(dir)
        assertTrue(store.hasKey())

        store.loadOrCreate()
        assertTrue(File(dir, "adbkey").readText().startsWith("-----BEGIN PRIVATE KEY-----"))
    }
}
