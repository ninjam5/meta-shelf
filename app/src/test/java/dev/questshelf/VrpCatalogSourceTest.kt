package dev.questshelf

import dev.questshelf.data.CatalogFormatException
import dev.questshelf.data.VrpCatalogSource
import dev.questshelf.data.ThumbnailCache
import dev.questshelf.data.VrpMirror
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.io.FileInputStream
import java.nio.file.Files

/**
 * The mirror's list arrives as one entry inside a password-protected 7z, so these run the real
 * decoder over real fixture archives — the same shape the mirror publishes (`LZMA2:12 7zAES:19`,
 * encrypted header, built with the operator's own 7-Zip), only small. What is checked is what a user
 * would see go wrong: a rotated password, a moved mirror, a refusal, and a scratch file left behind.
 */
class VrpCatalogSourceTest {

    private lateinit var server: MockWebServer
    private lateinit var scratch: File

    private val key = "test-api-key"
    private val agent = "rclone/v1.70"

    @Before
    fun start() {
        server = MockWebServer().apply { start() }
        scratch = Files.createTempDirectory("vrp-scratch").toFile()
    }

    @After
    fun stop() {
        server.shutdown()
        scratch.walkBottomUp().forEach { it.delete() }
    }

    private fun source(
        password: String = "testpass",
        base: String = server.url("/").toString(),
        thumbnails: ThumbnailCache = ThumbnailCache(Files.createTempDirectory("vrp-covers").toFile()),
    ) = VrpCatalogSource(
        mirror = VrpMirror(base, key, agent),
        password = password,
        client = OkHttpClient(),
        scratchDir = scratch,
        thumbnails = thumbnails,
    )

    /**
     * A `meta.7z` shaped like the mirror's in the way these tests ask about: the list last, covers under
     * `.meta/thumbnails/`, notes under `.meta/notes/`, and something nobody asked for. It is solid LZMA2
     * with an encrypted header, written with the same 7-Zip the mirror's own archive came from, so the
     * backslash-separated entry names are the real thing and not a convenience - and it carries the same
     * password the rest of these fixtures use.
     */
    private val mirrorShape get() = "meta-shape.7z"


    private fun fixture(name: String): MockResponse =
        MockResponse().setBody(Buffer().apply { readFrom(FileInputStream(File("src/test/resources/vrp/$name"))) })

    private fun load(password: String = "testpass", base: String = server.url("/").toString()) =
        runBlocking { source(password, base).load() }

    /** One row, in the mirror's own nine columns, for an archive written below. */
    private val listBody =
        "Game Name;Release Name;Package Name;Version Code;Last Updated;Size (MB);Downloads;Rating;Rating Count\r\n" +
            "One Game;One Game v1+1 -VRP;com.example.one;1;2026-01-01 00:00 UTC;10;0;0;0\r\n"

    /**
     * A plain (unencrypted, single-part) 7z holding [entries]. Fine for a question about entry names —
     * which is what this is; questions about split, solid or CRC behaviour use the real fixtures.
     */
    private fun listArchive(entries: List<Pair<String, String>>): ByteArray {
        // 1.21's writer takes a File, not a stream, so the archive is written where the source is
        // allowed to keep scratch and read back.
        val temp = java.io.File.createTempFile("vrp-list-", ".7z", scratch)
        org.apache.commons.compress.archivers.sevenz.SevenZOutputFile(temp).use { archive ->
            for (item in entries) {
                val body = item.second.toByteArray()
                val entry = org.apache.commons.compress.archivers.sevenz.SevenZArchiveEntry()
                entry.name = item.first
                entry.size = body.size.toLong()
                archive.putArchiveEntry(entry)
                archive.write(body)
                archive.closeArchiveEntry()
            }
        }
        return temp.readBytes().also { temp.delete() }
    }

    @Test
    fun `the list entry is matched on its whole name, not a suffix`() {
        val mirrorSource = source()
        assertEquals("GameList.txt", mirrorSource.listEntryName(listOf(".meta/thumbnails/a.jpg", "GameList.txt")))
        assertEquals("VRP-GameList.txt", mirrorSource.listEntryName(listOf("VRP-GameList.txt", "notes/x.txt")))
        // The live archive also carries .meta/thumbnails and .meta/upload.config: none of that is a list,
        // and a suffix match would take a renamed or extended look-alike for one.
        assertNull(mirrorSource.listEntryName(listOf(".meta/GameList.txt.bak", "notes/GameList.old", ".meta/upload.config")))
        assertNull(mirrorSource.listEntryName(emptyList()))
        // Both spellings in one archive: today's wins, so the read matches what the mirror publishes.
        assertEquals("GameList.txt", mirrorSource.listEntryName(listOf("VRP-GameList.txt", "GameList.txt")))
    }

    @Test
    fun `the list is read from the name the mirror uses today`() {
        // Written as the current archive is: the list at the top level under plain `GameList.txt`, with
        // a .meta tree beside it. A load that knew only the older name called this an empty mirror.
        server.enqueue(MockResponse().setBody(Buffer().write(listArchive(listOf(
            ".meta/thumbnails/com.example.one.jpg" to "not really a jpeg",
            "GameList.txt" to listBody,
        )))))
        val catalog = load()
        assertEquals(1, catalog.games.size)
        assertEquals("com.example.one", catalog.games[0].packageName)
    }

    @Test
    fun `an archive whose only look-alike is renamed says the list is missing`() {
        server.enqueue(MockResponse().setBody(Buffer().write(listArchive(listOf(".meta/GameList.txt.bak" to listBody)))))
        val failure = runCatching { load() }.exceptionOrNull()
        assertTrue(failure is CatalogFormatException)
        assertTrue(failure!!.message!!, failure.message!!.contains("GameList.txt"))
    }

    @Test
    fun readsTheListOfReleasesOutOfAProtectedArchive() {
        server.enqueue(fixture("meta-sample.7z"))
        val catalog = load()

        // The fixture holds three rows and one of them names a package that is not a package.
        assertEquals(listOf("BattleGlide", "Amid Evil"), catalog.games.map { it.title })
        val battleGlide = catalog.games.first()
        assertEquals(52L, battleGlide.versionCode)
        assertTrue(battleGlide.apks.single().url.startsWith(server.url("/").toString()))
        assertTrue(battleGlide.apks.single().url.endsWith(".7z.001"))
    }

    @Test
    fun asksForTheArchiveWithTheKeyAndTheAgent() {
        server.enqueue(fixture("meta-sample.7z"))
        load()
        val request = server.takeRequest()
        assertEquals("/" + VrpCatalogSource.ARCHIVE_NAME, request.path)
        assertEquals(key, request.getHeader("X-API-Key"))
        assertEquals(agent, request.getHeader("User-Agent"))
    }

    @Test
    fun aWrongPasswordIsToldWithoutTellingThePassword() {
        server.enqueue(fixture("meta-sample.7z"))
        val failure = runCatching { load(password = "the-wrong-one") }.exceptionOrNull()
        assertTrue("expected a CatalogFormatException, got $failure", failure is CatalogFormatException)
        val message = failure!!.message!!
        assertFalse("the password must not reach the screen: $message", message.contains("testpass"))
        assertFalse("the key must not reach the screen: $message", message.contains(key))
    }

    @Test
    fun anArchiveWithoutTheListSaysWhatIsMissing() {
        server.enqueue(fixture("no-list.7z"))
        val failure = runCatching { load() }.exceptionOrNull()
        assertTrue(failure is CatalogFormatException)
        assertTrue(failure!!.message!!, failure.message!!.contains(VrpCatalogSource.LIST_NAME))
    }

    @Test
    fun answersThatAreNotTheFileAreSaidWithTheirCode() {
        for ((code, expect) in listOf(403 to "Settings", 404 to "404", 429 to "429", 503 to "503")) {
            server.enqueue(MockResponse().setResponseCode(code))
            val failure = runCatching { load() }.exceptionOrNull()
            assertTrue("$code: $failure", failure is CatalogFormatException)
            val message = failure!!.message!!
            assertTrue("$code: $message", message.contains(code.toString()))
            assertTrue("$code: $message", message.contains(expect))
            assertFalse("$code leaked the key: $message", message.contains(key))
        }
    }

    @Test
    fun theSixtyMegabyteScratchFileIsLeftNowhere() {
        server.enqueue(fixture("meta-sample.7z"))
        load()
        assertTrue("scratch left behind: ${scratch.list()?.toList()}", scratch.list()?.isEmpty() != false)

        server.enqueue(fixture("no-list.7z"))
        runCatching { load() }
        assertTrue("scratch left behind after a failure: ${scratch.list()?.toList()}", scratch.list()?.isEmpty() != false)
    }

    @Test
    fun anAddressThatIsNotHttpIsRefusedBeforeAsking() {
        val failure = runCatching { load(base = "not an address") }.exceptionOrNull()
        assertTrue(failure is CatalogFormatException)
        assertTrue(failure!!.message!!, failure.message!!.contains("not an address"))
        assertEquals("nothing may be asked of a bad address", 0, server.requestCount)
    }

    @Test
    fun theLabelIsTheAddressTheUserTyped() {
        assertEquals(server.url("/").host, source().label)
        assertEquals("not an address", source(base = "not an address").label)
    }

    // ---- the parts a release is cut into ----

    /**
     * A client that closes after every answer. MockWebServer answers a HEAD with the bytes it was
     * given, and OkHttp reads no body for a HEAD, so the leftover bytes would sit on a reused
     * connection and confuse the next probe.
     */
    private fun probeSource() = VrpCatalogSource(
        mirror = VrpMirror(server.url("/").toString(), key, agent),
        password = "testpass",
        client = OkHttpClient.Builder()
            .connectionPool(okhttp3.ConnectionPool(0, 1, java.util.concurrent.TimeUnit.MILLISECONDS))
            .build(),
        scratchDir = scratch,
        thumbnails = ThumbnailCache(Files.createTempDirectory("vrp-covers").toFile()),
    )

    /** An answer whose length is [length] bytes. MockWebServer states the length from the bytes. */
    private fun head(length: Int) = MockResponse().setBody(Buffer().write(ByteArray(length)))

    private fun partsOf(url: String, size: Long = 0L, source: VrpCatalogSource = probeSource()) = runBlocking {
        source.volumesOf(dev.questshelf.data.RemoteFile(url = url, size = size))
    }

    @Test
    fun `a release is asked for part by part and stops at the part that is not there`() {
        server.enqueue(head(100))
        server.enqueue(head(200))
        server.enqueue(MockResponse().setResponseCode(404))
        val parts = partsOf(server.url("/abc/abc.7z.001").toString())
        assertEquals(
            listOf(server.url("/abc/abc.7z.001").toString() to 100L, server.url("/abc/abc.7z.002").toString() to 200L),
            parts.map { it.url to it.size },
        )
        assertEquals("the parts keep their own names", listOf("abc.7z.001", "abc.7z.002"), parts.map { it.fileName })
    }

    @Test
    fun `parts are asked for as HEADs, with the key and the identity the mirror expects`() {
        server.enqueue(head(100))
        server.enqueue(MockResponse().setResponseCode(404))
        partsOf(server.url("/abc/abc.7z.001").toString())
        val request = server.takeRequest()
        assertEquals("HEAD", request.method)
        assertEquals(key, request.getHeader("X-API-Key"))
        assertEquals(agent, request.getHeader("User-Agent"))
    }

    @Test
    fun `a part with no stated length is unknown, never the release's size`() {
        // The list states a whole release in whole megabytes. A part is one piece of it, and handing
        // that figure to the first part made a promise the server could not keep - which is how a real
        // download on a Quest ended in "the catalog says 107 MB but the server's file is 91.3 MB".
        server.enqueue(head(0))
        server.enqueue(head(0))
        server.enqueue(MockResponse().setResponseCode(404))
        val url = server.url("/abc/abc.7z.001").toString()
        val parts = partsOf(url, size = 4_000L)
        assertEquals("no part is promised at the whole release's size", listOf(0L, 0L), parts.map { it.size })
    }

    @Test
    fun `a mirror that refuses mid-release is a failure, not the end of the release`() {
        server.enqueue(head(100))
        server.enqueue(MockResponse().setResponseCode(503))
        val failure = runCatching { partsOf(server.url("/abc/abc.7z.001").toString()) }.exceptionOrNull()
        assertTrue("was: $failure", failure is CatalogFormatException)
        assertTrue((failure as CatalogFormatException).message!!.contains("503"))
    }

    @Test
    fun `an answer that is not the file never repeats the key or the password`() {
        server.enqueue(MockResponse().setResponseCode(403))
        val failure = runCatching { partsOf(server.url("/abc/abc.7z.001").toString()) }.exceptionOrNull()
        val message = (failure as CatalogFormatException).message.orEmpty()
        assertFalse("the key must not reach the screen: $message", message.contains(key))
        assertFalse("the password must not reach the screen: $message", message.contains("testpass"))
    }

    @Test
    fun `the covers and notes that ride along with the list arrive with it`() {
        val covers = Files.createTempDirectory("vrp-covers").toFile()
        server.enqueue(fixture(mirrorShape))
        val cache = ThumbnailCache(covers)

        val catalog = runBlocking { source(thumbnails = cache).load() }

        val one = catalog.games.first { it.packageName == "com.example.one" }
        val two = catalog.games.first { it.packageName == "com.example.two" }
        assertEquals("A small game about boxes.", one.description)
        assertEquals("a release with no note keeps none", "", two.description)
        val picture = File(covers, "com.example.one.jpg")
        assertTrue("the cover should be on disk: ${covers.list()?.toList()}", picture.isFile)
        assertEquals("JPEG-BYTES", picture.readText())
        assertEquals(
            "a name that is not a package name never becomes a file",
            listOf("com.example.one.jpg"),
            covers.list()?.sorted(),
        )
        assertEquals("the tiles are told to look again, once", 1, cache.version.value)
        covers.deleteRecursively()
    }

    @Test
    fun `a cover already on disk at the size the archive states is not written again`() {
        // A load happens on every start, and the live mirror carries 65 MB of covers: rewriting them
        // each time would be the expensive part of a load that changed nothing.
        val covers = Files.createTempDirectory("vrp-covers").toFile()
        val cache = ThumbnailCache(covers)

        server.enqueue(fixture(mirrorShape))
        runBlocking { source(thumbnails = cache).load() }
        server.enqueue(fixture(mirrorShape))
        runBlocking { source(thumbnails = cache).load() }

        assertEquals("the second load wrote nothing new", 1, cache.version.value)
        assertEquals("the picture is still there and still right", "JPEG-BYTES", File(covers, "com.example.one.jpg").readText())
        covers.deleteRecursively()
    }

    @Test
    fun `a release download is given the identity the mirror asks for`() {
        // The mirror guards its release files exactly as it guards the list (measured on the live
        // mirror: a request without the key, or with okhttp's own User-Agent, is answered 403). The
        // job asks its source for headers per file, so this is the whole of what a download gets.
        val headers = source().headersFor(server.url("/fde5c156e1c0923a6d6aa230c7d82b26/fde5c156e1c0923a6d6aa230c7d82b26.7z.001").toString())
        assertEquals(key, headers["X-API-Key"])
        assertEquals(agent, headers["User-Agent"])
    }

    @Test
    fun `the mirror's key is never sent to another host`() {
        // A catalog may point an icon or a file at some other server; the key must not travel with it.
        assertTrue(source().headersFor("https://some-elsewhere.example/art.png").isEmpty())
    }

    @Test
    fun `a file that is not a split release is itself, and the mirror is not asked`() {
        val whole = server.url("/abc/game.apk").toString()
        assertEquals(listOf(whole), partsOf(whole).map { it.url })
        assertEquals("no probe for a file that has no parts", 0, server.requestCount)
    }

}

