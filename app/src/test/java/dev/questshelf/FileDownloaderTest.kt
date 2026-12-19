package dev.questshelf

import dev.questshelf.data.RemoteFile
import dev.questshelf.download.FatalDownloadException
import dev.questshelf.download.FileDownloader
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit

class FileDownloaderTest {

    @get:Rule
    val temp = TemporaryFolder()

    private lateinit var server: MockWebServer
    private val downloader = FileDownloader(OkHttpClient())
    private val content = "hello world"

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    private fun remote(size: Long = content.length.toLong(), sha256: String? = null) =
        RemoteFile(url = server.url("/game.apk").toString(), size = size, sha256 = sha256)

    private fun dest() = File(temp.root, "game.apk")

    @Test
    fun downloadsAWholeFile() = runBlocking {
        server.enqueue(MockResponse().setBody(content))
        var lastDone = 0L
        downloader.download(remote(), dest()) { done, _ -> lastDone = done }

        assertEquals(content, dest().readText())
        assertEquals(content.length.toLong(), lastDone)
        assertFalse(FileDownloader.partFile(dest()).exists())
        assertNull(server.takeRequest().getHeader("Range"))
    }

    @Test
    fun resumesFromAPartFile() = runBlocking {
        FileDownloader.partFile(dest()).writeText("hello")
        server.enqueue(
            MockResponse().setResponseCode(206)
                .setHeader("Content-Range", "bytes 5-10/11")
                .setBody(" world"),
        )
        downloader.download(remote(), dest())

        assertEquals(content, dest().readText())
        assertEquals("bytes=5-", server.takeRequest().getHeader("Range"))
    }

    @Test
    fun startsOverWhenTheServerIgnoresTheRange() = runBlocking {
        FileDownloader.partFile(dest()).writeText("XXXXX")
        server.enqueue(MockResponse().setResponseCode(200).setBody(content))
        downloader.download(remote(), dest())

        assertEquals(content, dest().readText())
    }

    @Test
    fun startsOverWhenTheServerRejectsTheOffset() = runBlocking {
        FileDownloader.partFile(dest()).writeText("stale")
        server.enqueue(MockResponse().setResponseCode(416))
        server.enqueue(MockResponse().setBody(content))
        downloader.download(remote(), dest())

        assertEquals(content, dest().readText())
        assertEquals(2, server.requestCount)
    }

    @Test
    fun skipsAFileThatIsAlreadyComplete() = runBlocking {
        dest().writeText(content)
        downloader.download(remote(), dest())

        assertEquals(0, server.requestCount)
    }

    @Test
    fun finishesAFullyDownloadedPartWithoutARequest() = runBlocking {
        FileDownloader.partFile(dest()).writeText(content)
        downloader.download(remote(), dest())

        assertEquals(content, dest().readText())
        assertEquals(0, server.requestCount)
    }

    @Test
    fun acceptsAMatchingChecksum() = runBlocking {
        server.enqueue(MockResponse().setBody(content))
        // SHA-256 of "hello world"
        val sha = "b94d27b9934d3e08a52e52d7da7dabfac484efe37a5380ee9088f7ace2efcde9"
        downloader.download(remote(sha256 = sha.uppercase()), dest())

        assertTrue(dest().exists())
    }

    @Test
    fun discardsAFileWithTheWrongChecksum() = runBlocking {
        server.enqueue(MockResponse().setBody(content))
        try {
            downloader.download(remote(sha256 = "00".repeat(32)), dest())
            fail("expected a checksum failure")
        } catch (e: FatalDownloadException) {
            assertFalse(dest().exists())
            assertFalse(FileDownloader.partFile(dest()).exists())
        }
    }

    @Test
    fun aMissingFileIsNotRetried() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(404))
        try {
            downloader.download(remote(), dest())
            fail("expected a failure")
        } catch (e: FatalDownloadException) {
            assertEquals(1, server.requestCount)
        }
    }

    @Test
    fun cancellingStopsAStalledDownloadPromptly() = runBlocking {
        // The app's own read timeout, so a missed cancel would hang far longer than the limit below.
        val slowClient = OkHttpClient.Builder().readTimeout(30, TimeUnit.SECONDS).build()
        val size = 256 * 1024
        // 16 KB arrive, then the connection goes quiet for 4 seconds at a time. (Kept under the
        // 5 seconds MockWebServer waits for its threads when it shuts down.)
        server.enqueue(
            MockResponse().setBody(Buffer().write(ByteArray(size))).throttleBody(16 * 1024, 4, TimeUnit.SECONDS),
        )
        val receiving = CompletableDeferred<Unit>()
        val job = launch(Dispatchers.Default) {
            FileDownloader(slowClient).download(remote(size = size.toLong()), dest()) { done, _ ->
                if (done > 0) receiving.complete(Unit)
            }
        }
        withTimeout(10_000) { receiving.await() }
        delay(200) // Let it block on the next read.

        val started = System.nanoTime()
        withTimeout(1_500) { job.cancelAndJoin() }
        val tookMs = (System.nanoTime() - started) / 1_000_000

        assertTrue("cancelling took $tookMs ms", tookMs < 1_500)
        assertTrue(job.isCancelled)
        assertFalse(dest().exists())
        // What arrived is kept for a resume.
        assertTrue(FileDownloader.partFile(dest()).length() > 0)
    }

    @Test
    fun worksWhenTheSizeIsUnknown() = runBlocking {
        server.enqueue(MockResponse().setBody(content))
        downloader.download(remote(size = 0), dest())

        assertEquals(content, dest().readText())
    }

    // ---- resuming only the same file ----

    /**
     * A file on a server that honours `Range` and `If-Range` like a real one: a `Range` request
     * without `If-Range` gets the rest of whatever the file is now; with an `If-Range` that no
     * longer matches it gets the whole file. [cutAfter] bytes into the next answer, the connection drops.
     */
    private inner class ServedFile(var body: String, var etag: String?, var lastModified: String?) : Dispatcher() {
        @Volatile
        var cutAfter: Int? = null

        override fun dispatch(request: RecordedRequest): MockResponse {
            val range = request.getHeader("Range")?.removePrefix("bytes=")?.removeSuffix("-")?.toIntOrNull()
            val ifRange = request.getHeader("If-Range")
            val sameFile = ifRange == null || ifRange == etag || ifRange == lastModified
            val from = if (range != null && sameFile) range else 0
            val response = MockResponse().setResponseCode(if (from > 0) 206 else 200)
            etag?.let { response.setHeader("ETag", it) }
            lastModified?.let { response.setHeader("Last-Modified", it) }
            if (from > 0) response.setHeader("Content-Range", "bytes $from-${body.length - 1}/${body.length}")
            val rest = body.substring(from)
            val cut = cutAfter
            cutAfter = null
            return if (cut == null) {
                response.setBody(rest)
            } else {
                // The full length is announced, then the connection ends early.
                response.setBody(rest.substring(0, cut)).setHeader("Content-Length", rest.length)
                    .setSocketPolicy(SocketPolicy.DISCONNECT_AT_END)
            }
        }
    }

    /** Starts a download from [file] that stops after [bytes] bytes, leaving a part file. */
    private fun interrupted(file: ServedFile, remote: RemoteFile, bytes: Int) = runBlocking {
        file.cutAfter = bytes
        try {
            downloader.download(remote, dest())
            fail("the download should have been cut off")
        } catch (e: IOException) {
            // Expected: the connection dropped.
        }
        assertEquals(bytes.toLong(), FileDownloader.partFile(dest()).length())
    }

    @Test
    fun aResumeAsksForTheSameFileWithIfRange() = runBlocking {
        val file = ServedFile(content, etag = "\"v1\"", lastModified = "Tue, 01 Dec 2026 10:00:00 GMT")
        server.dispatcher = file
        interrupted(file, remote(size = 0), 5)

        downloader.download(remote(size = 0), dest())

        assertEquals(content, dest().readText())
        server.takeRequest()
        val resumed = server.takeRequest()
        assertEquals("bytes=5-", resumed.getHeader("Range"))
        assertEquals("\"v1\"", resumed.getHeader("If-Range"))
    }

    @Test
    fun aFileThatChangedOnTheServerIsDownloadedAgainNotJoined() = runBlocking {
        val file = ServedFile(content, etag = "\"v1\"", lastModified = null)
        server.dispatcher = file
        interrupted(file, remote(size = 0), 5)
        // The server now has another file under the same address; the catalog gives no size or checksum.
        file.body = "HELLO WORLD, AGAIN"
        file.etag = "\"v2\""

        downloader.download(remote(size = 0), dest())

        assertEquals("HELLO WORLD, AGAIN", dest().readText())
    }

    @Test
    fun theRestOfAnotherFileFromAServerThatIgnoresIfRangeIsNotJoined() = runBlocking {
        val file = ServedFile(content, etag = "\"v1\"", lastModified = null)
        server.dispatcher = file
        interrupted(file, remote(size = 0), 5)
        // This server sends the rest of its new file whatever If-Range says, but names the new file.
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                if (request.getHeader("Range") != null) {
                    MockResponse().setResponseCode(206).setHeader("ETag", "\"v2\"").setBody(" WORLD, AGAIN")
                } else {
                    MockResponse().setHeader("ETag", "\"v2\"").setBody("HELLO WORLD, AGAIN")
                }
        }

        downloader.download(remote(size = 0), dest())

        assertEquals("HELLO WORLD, AGAIN", dest().readText())
    }

    @Test
    fun theValidatorIsGoneOnceTheFileIsComplete() = runBlocking {
        val file = ServedFile(content, etag = "\"v1\"", lastModified = null)
        server.dispatcher = file
        interrupted(file, remote(size = 0), 5)
        assertTrue(FileDownloader.validatorFile(dest()).isFile)

        downloader.download(remote(size = 0), dest())

        assertFalse(FileDownloader.validatorFile(dest()).exists())
        // The name can never be a catalog file's (those never start with a dot).
        assertTrue(FileDownloader.validatorFile(dest()).name.startsWith("."))
    }

    @Test
    fun withoutAStrongETagTheLastModifiedDateIsTheValidator() = runBlocking {
        val date = "Tue, 01 Dec 2026 10:00:00 GMT"
        val file = ServedFile(content, etag = "W/\"weak\"", lastModified = date)
        server.dispatcher = file
        interrupted(file, remote(size = 0), 5)

        downloader.download(remote(size = 0), dest())

        assertEquals(content, dest().readText())
        server.takeRequest()
        assertEquals(date, server.takeRequest().getHeader("If-Range"))
    }

    @Test
    fun fromAServerWithoutValidatorsAPartIsNotResumedWhenNothingCouldCatchAMix() = runBlocking {
        val file = ServedFile(content, etag = null, lastModified = null)
        server.dispatcher = file
        interrupted(file, remote(size = 0), 5)
        file.body = "HELLO WORLD, AGAIN"

        downloader.download(remote(size = 0), dest())

        assertEquals("HELLO WORLD, AGAIN", dest().readText())
        server.takeRequest()
        assertNull("resumed with nothing to tell the files apart", server.takeRequest().getHeader("Range"))
    }

    @Test
    fun fromAServerWithoutValidatorsAPartIsStillResumedWhenTheCatalogGivesTheSize() = runBlocking {
        val file = ServedFile(content, etag = null, lastModified = null)
        server.dispatcher = file
        interrupted(file, remote(), 5)

        downloader.download(remote(), dest())

        assertEquals(content, dest().readText())
        server.takeRequest()
        val resumed = server.takeRequest()
        assertEquals("bytes=5-", resumed.getHeader("Range"))
        assertNull(resumed.getHeader("If-Range"))
    }
}
