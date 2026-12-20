package dev.questshelf

import dev.questshelf.data.VrpMirror
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.MessageDigest

/**
 * The mirror's request identity and its address rule. The important cases are the ones that cost a
 * download: a missing header, a key sent to the wrong server, and a hash computed one byte off.
 */
class VrpMirrorTest {

    private val mirror = VrpMirror("https://go.srcdl1.xyz/", "a-key", "rclone/v1.70")

    private fun md5(text: String): String =
        MessageDigest.getInstance("MD5").digest(text.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

    @Test
    fun hashesTheReleaseNameTheWayRookieDoes() {
        // Measured, not invented: Rookie's own log (C:\RSL\debuglog.txt) downloads the release
        // "BattleGlide v52+0.4.0 -VRP" as the folder fde5c156e1c0923a6d6aa230c7d82b26.
        assertEquals(
            "fde5c156e1c0923a6d6aa230c7d82b26",
            mirror.folderHash("BattleGlide v52+0.4.0 -VRP"),
        )
    }

    @Test
    fun theNewlineIsPartOfWhatGetsHashed() {
        val name = "BattleGlide v52+0.4.0 -VRP"
        assertEquals(md5(name + "\n"), mirror.folderHash(name))
        assertFalse("a hash of the bare name finds nothing", mirror.folderHash(name) == md5(name))
    }

    @Test
    fun trimsTheNameButNothingElse() {
        assertEquals(mirror.folderHash("Beat Saber v1 -VRP"), mirror.folderHash("  Beat Saber v1 -VRP "))
    }

    @Test
    fun volumeOneIsTheShapeTheMirrorAnswersTo() {
        val hash = "fde5c156e1c0923a6d6aa230c7d82b26"
        assertEquals(
            "https://go.srcdl1.xyz/$hash/$hash.7z.001",
            mirror.volumeUrl("BattleGlide v52+0.4.0 -VRP", 1),
        )
    }

    @Test
    fun volumeNumbersAreAlwaysThreeDigits() {
        val base = VrpMirror("https://go.srcdl1.xyz/", "k", "u")
        val url2 = base.volumeUrl("x", 2)!!
        val url10 = base.volumeUrl("x", 10)!!
        assertTrue(url2, url2.endsWith(".7z.002"))
        assertTrue(url10, url10.endsWith(".7z.010"))
        assertNotNull(base.volumeUrl("x", VrpMirror.MAX_VOLUMES))
        assertNull("volume numbering starts at 1", base.volumeUrl("x", 0))
        assertNull(base.volumeUrl("x", VrpMirror.MAX_VOLUMES + 1))
    }

    @Test
    fun aTrailingSlashOnTheAddressChangesNothing() {
        val withSlash = VrpMirror("https://go.srcdl1.xyz/", "k", "u").volumeUrl("x", 1)
        val without = VrpMirror("https://go.srcdl1.xyz", "k", "u").volumeUrl("x", 1)
        assertEquals(withSlash, without)
    }

    @Test
    fun aReleaseNameNeverReachesTheAddress() {
        // Only the hash is in the address, so a name with a slash or a query mark cannot escape the
        // mirror's folder or add a query to the request.
        val hostile = "One/Two?x#y  v1"
        val url = mirror.volumeUrl(hostile, 1)!!
        val hash = mirror.folderHash(hostile)
        assertEquals("https://go.srcdl1.xyz/$hash/$hash.7z.001", url)
        assertFalse(url.contains("One"))
    }

    @Test
    fun aBlankNameOrAnUnusableAddressGivesNoUrl() {
        assertNull(mirror.volumeUrl("   ", 1))
        assertNull(mirror.volumeUrl("", 1))
        val broken = VrpMirror("not an address", "k", "u")
        assertFalse(broken.isUsable)
        assertNull(broken.volumeUrl("x", 1))
    }

    @Test
    fun keyAndAgentGoToTheMirrorHostOnly() {
        val url = mirror.volumeUrl("x", 1)!!
        assertEquals(mapOf("X-API-Key" to "a-key", "User-Agent" to "rclone/v1.70"), mirror.headersFor(url))
        assertTrue("host names are compared without case", mirror.headersFor("https://GO.SRCDL1.XYZ/a").isNotEmpty())
        assertTrue("another port on that host is still that mirror", mirror.headersFor("https://go.srcdl1.xyz:8443/a").isNotEmpty())
        assertTrue("the user's own server gets nothing", mirror.headersFor("http://192.168.1.20:8000/catalog.json").isEmpty())
        assertTrue("a different host that ends in the same words gets nothing", mirror.headersFor("https://evil.example/go.srcdl1.xyz/a").isEmpty())
        assertTrue("a CDN on a subdomain is a different host, so no key", mirror.headersFor("https://cdn.go.srcdl1.xyz/a").isEmpty())
        assertTrue("an address that is not a URL gets nothing", mirror.headersFor("meta.7z").isEmpty())
    }

    @Test
    fun aBlankSecretIsLeftOutRatherThanSentEmpty() {
        val url = mirror.volumeUrl("x", 1)!!
        assertEquals(mapOf("User-Agent" to "rclone/v1.70"), VrpMirror("https://go.srcdl1.xyz/", "  ", "rclone/v1.70").headersFor(url))
        assertEquals(mapOf("X-API-Key" to "a-key"), VrpMirror("https://go.srcdl1.xyz/", "a-key", "").headersFor(url))
        assertTrue(VrpMirror("https://go.srcdl1.xyz/", "", "").headersFor(url).isEmpty())
    }

    @Test
    fun theKeyNeverLeaksIntoAnAddressOrAHeaderName() {
        val configured = VrpMirror("https://go.srcdl1.xyz/", VrpMirror.DEFAULT_API_KEY, VrpMirror.DEFAULT_USER_AGENT)
        val url = configured.volumeUrl("BattleGlide v52+0.4.0 -VRP", 1)!!
        assertFalse(url.contains(VrpMirror.DEFAULT_API_KEY))
        assertEquals(listOf("X-API-Key", "User-Agent"), configured.headersFor(url).keys.toList())
    }

    @Test
    fun defaultsAreUsableOutOfTheBox() {
        val configured = VrpMirror(VrpMirror.DEFAULT_BASE_URL, VrpMirror.DEFAULT_API_KEY, VrpMirror.DEFAULT_USER_AGENT)
        assertTrue(configured.isUsable)
        assertTrue(configured.headersFor(configured.volumeUrl("x", 1)!!).isNotEmpty())
    }

    @Test
    fun thePublishedPasswordIsBase64AndIsDecodedOnce() {
        // Measured: the mirror's published config holds Z0w1OVZmZ1B4b0hS, and the archive password is
        // what that decodes to (proven by decoding the mirror's own meta.7z with it).
        assertEquals("gL59VfgPxoHR", VrpMirror.passwordFromConfig("Z0w1OVZmZ1B4b0hS"))
        assertNull("decoding the result again is not a password", VrpMirror.passwordFromConfig("gL59VfgPxoHR"))
    }

    @Test
    fun aPasswordThatIsNotUsableBase64IsRefused() {
        assertNull(VrpMirror.passwordFromConfig(""))
        assertNull(VrpMirror.passwordFromConfig("   "))
        assertNull(VrpMirror.passwordFromConfig("not base64 at all!!"))
        assertNull(VrpMirror.passwordFromConfig("="))
        // Base64 that decodes to nothing, or to control characters, is not a password either.
        assertNull(VrpMirror.passwordFromConfig(java.util.Base64.getEncoder().encodeToString(ByteArray(0))))
        assertNull(VrpMirror.passwordFromConfig(java.util.Base64.getEncoder().encodeToString(byteArrayOf(0, 1, 2, 3))))
    }
}
