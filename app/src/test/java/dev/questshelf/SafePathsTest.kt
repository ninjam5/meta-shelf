package dev.questshelf

import dev.questshelf.util.SafePaths
import dev.questshelf.util.UnsafePathException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class SafePathsTest {

    @get:Rule
    val temp = TemporaryFolder()

    private val hostile = listOf("", " ", "\t", ".", "..", "../x", "a/b", "a\\b", "/", "\\", "..\\..", "x/..", "a\u0000b")

    @Test
    fun onlyPlainNamesAreSingleSegments() {
        for (name in hostile) assertFalse("'$name'", SafePaths.isSingleSegment(name))
        for (name in listOf("com.example.game", "main.3.com.example.game.obb", "My Game.apk", "...", "a..b")) {
            assertTrue("'$name'", SafePaths.isSingleSegment(name))
        }
    }

    @Test
    fun givesADirectChildOfTheRoot() {
        val root = temp.newFolder("root")
        assertEquals(File(root, "com.example.game"), SafePaths.childOf(root, "com.example.game"))
        // Works for something that does not exist yet, too.
        assertEquals(root.canonicalFile, SafePaths.childOf(root, "not-there-yet").canonicalFile.parentFile)
    }

    @Test
    fun refusesAnythingElse() {
        val root = temp.newFolder("root")
        for (name in hostile) {
            try {
                SafePaths.childOf(root, name)
                fail("'$name' was accepted")
            } catch (e: UnsafePathException) {
                // Expected.
            }
        }
    }
}
