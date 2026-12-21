package dev.questshelf

import dev.questshelf.data.CatalogFormatException
import dev.questshelf.data.catalogHost
import dev.questshelf.data.catalogProblemText
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException

/** A failed catalog load is told in plain words, never as the network library's own text (B13). Pure. */
class CatalogProblemTextTest {

    private val url = "http://192.168.1.20:8000/catalog.json"

    @Test
    fun networkFailuresAreSaidPlainly() {
        assertEquals(
            "Can't reach 192.168.1.20. Is the PC server running, on the same Wi-Fi as the headset?",
            catalogProblemText(ConnectException("Failed to connect to /192.168.1.20:8000"), url, online = true),
        )
        assertEquals(
            "Can't find 192.168.1.20. Check the catalog address in Settings.",
            catalogProblemText(UnknownHostException("Unable to resolve host"), url, online = true),
        )
        assertEquals(
            "192.168.1.20 did not answer in time. Is the PC server running, on the same Wi-Fi as the headset?",
            catalogProblemText(SocketTimeoutException("timeout"), url, online = true),
        )
        val other = catalogProblemText(IOException("unexpected end of stream on http://192.168.1.20:8000/..."), url, online = true)
        assertEquals("The connection to 192.168.1.20 broke off while loading the catalog. Try again.", other)
        assertFalse(other.contains("unexpected end of stream"))
    }

    @Test
    fun aMirrorProblemIsSaidAboutTheMirror() {
        val host = "go.srcdl1.xyz"
        // Never the PC-server advice: the mirror is not a PC the user runs.
        val timeout = catalogProblemText(SocketTimeoutException("timeout"), host, online = true, mirror = true)
        assertTrue(timeout.startsWith("go.srcdl1.xyz did not answer in time."))
        assertFalse(timeout.contains("PC server"))
        // The way out of a mirror that will not serve is named, because it is the user's own library.
        assertTrue(
            catalogProblemText(ConnectException("x"), host, online = true, mirror = true)
                .contains("turn it off in Settings"),
        )
        assertTrue(
            catalogProblemText(UnknownHostException("x"), host, online = true, mirror = true)
                .contains("Check the mirror address in Settings"),
        )
        assertEquals(
            "The mirror refused the request (403).",
            catalogProblemText(CatalogFormatException("The mirror refused the request (403)"), host, online = true, mirror = true),
        )
        // Offline still outranks all of it.
        assertEquals(
            "The headset is offline. Connect it to Wi-Fi and try again.",
            catalogProblemText(UnknownHostException("x"), host, online = false, mirror = true),
        )
    }

    @Test
    fun anOfflineHeadsetIsSaidFirst() {
        assertEquals(
            "The headset is offline. Connect it to Wi-Fi and try again.",
            catalogProblemText(UnknownHostException("x"), url, online = false),
        )
    }

    @Test
    fun messagesQuestShelfWroteItselfAreKept() {
        assertEquals(
            "The catalog server answered 404 for /catalog.json.",
            catalogProblemText(CatalogFormatException("The catalog server answered 404 for /catalog.json"), url, online = true),
        )
        assertEquals("192.168.1.20", catalogHost(url))
        assertEquals("the built-in demo catalog", catalogHost("the built-in demo catalog"))
    }
}
