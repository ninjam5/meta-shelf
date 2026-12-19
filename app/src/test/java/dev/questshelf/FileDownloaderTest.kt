package dev.questshelf

import dev.questshelf.data.RemoteFile
import dev.questshelf.download.FatalDownloadException
import dev.questshelf.download.FileDownloader
import dev.questshelf.download.FileSizeMismatchException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.MediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import okio.Buffer
import okio.BufferedSource
import okio.Source
import okio.Timeout
import okio.buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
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

    @Test
    fun aPartIsNotGivenTheValidatorOfAnotherFileBeforeItIsReplaced() = runBlocking {
        val file = ServedFile(content, etag = "\"v1\"", lastModified = null)
        server.dispatcher = file
        interrupted(file, remote(size = 0), 5)
        file.body = "HELLO WORLD, AGAIN"
        file.etag = "\"v2\""
        // The server answers with the whole new file, and the old part cannot be written to.
        val part = FileDownloader.partFile(dest())
        assertTrue(part.setReadOnly())
        try {
            downloader.download(remote(size = 0), dest())
        } catch (e: IOException) {
            // Allowed: the old part could not be replaced this time.
        } finally {
            part.setWritable(true)
        }
        if (!dest().exists()) downloader.download(remote(size = 0), dest())

        // Not "hello" joined to the rest of the new file under the new file's name.
        assertEquals("HELLO WORLD, AGAIN", dest().readText())
    }

    // ---- the file on the server is not the size the catalog gives ----

    private val larger = "hello world, but longer" // 23 bytes; the catalog says 11
    private val smaller = "hello" // 5 bytes

    /** Every progress report, to check none goes past the total. */
    private class Progress : (Long, Long) -> Unit {
        val seen = mutableListOf<Pair<Long, Long>>()
        override fun invoke(done: Long, total: Long) {
            seen += done to total
        }

        fun assertNeverPast(limit: Long) {
            for ((done, total) in seen) {
                assertTrue("reported $done of $total", done <= limit && (total < 0 || done <= total))
            }
        }
    }

    private suspend fun mismatchOf(block: suspend () -> Unit): FileSizeMismatchException {
        val caught = try {
            block()
            null
        } catch (e: FileSizeMismatchException) {
            e
        }
        assertNotNull("expected the download to stop because the sizes differ", caught)
        return caught!!
    }

    /** Nothing of a mismatched file is left to be resumed or mistaken for the real one. */
    private fun assertNothingKept() {
        assertFalse("final file", dest().exists())
        assertFalse("part file", FileDownloader.partFile(dest()).exists())
        assertFalse("validator", FileDownloader.validatorFile(dest()).exists())
    }

    /** A body without Content-Length or chunking: only the end of the connection ends it. */
    private fun unframed(body: String) =
        MockResponse().setBody(body).removeHeader("Content-Length").setSocketPolicy(SocketPolicy.DISCONNECT_AT_END)

    @Test
    fun aLargerFileWithItsLengthIsAPermanentMismatchAndNothingIsWritten() = runBlocking {
        server.enqueue(MockResponse().setBody(larger))
        val progress = Progress()

        val e = mismatchOf { downloader.download(remote(), dest(), onProgress = progress) }

        assertEquals(11L, e.expectedBytes)
        assertEquals(larger.length.toLong(), e.serverBytes)
        assertTrue(e.message!!, e.message!!.contains("does not match the catalog"))
        // Permanent: the task manager does not retry a FatalDownloadException, and shows the downloader's
        // own words for it. Checked through what the task manager makes of it, typed as any exception.
        val thrown: Exception = e
        assertEquals(
            "a mismatch is permanent and shown as the downloader words it",
            e.message,
            dev.questshelf.tasks.downloadFailure("Game", dest().name, thrown).message,
        )
        assertNothingKept()
        assertEquals(1, server.requestCount)
        progress.assertNeverPast(11)
    }

    @Test
    fun aLargerFileWithoutALengthStopsAtTheCatalogSize() = runBlocking {
        server.enqueue(unframed(larger))
        val progress = Progress()

        val e = mismatchOf { downloader.download(remote(), dest(), onProgress = progress) }

        assertNull("the real size is not known", e.serverBytes)
        assertNothingKept()
        progress.assertNeverPast(11)
    }

    @Test
    fun aLargerChunkedFileStopsAtTheCatalogSize() = runBlocking {
        server.enqueue(MockResponse().setChunkedBody(larger, 4))
        val progress = Progress()

        mismatchOf { downloader.download(remote(), dest(), onProgress = progress) }

        assertNothingKept()
        progress.assertNeverPast(11)
    }

    @Test
    fun aSmallerFileWithItsLengthIsAPermanentMismatch() = runBlocking {
        server.enqueue(MockResponse().setBody(smaller))

        val e = mismatchOf { downloader.download(remote(), dest()) }

        assertEquals(5L, e.serverBytes)
        assertNothingKept()
    }

    @Test
    fun aSmallerChunkedFileIsAPermanentMismatch() = runBlocking {
        // A chunked answer has a definite end, so a short one is the whole file.
        server.enqueue(MockResponse().setChunkedBody(smaller, 2))

        val e = mismatchOf { downloader.download(remote(), dest()) }

        assertEquals(5L, e.serverBytes)
        assertNothingKept()
    }

    @Test
    fun aSmallerFileWithoutALengthIsRetriedOnceThenCaughtByTheServersSize() = runBlocking {
        // Without a length a short answer may be a dropped connection, so it is worth one more try...
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                if (request.getHeader("Range") == null) {
                    unframed(smaller)
                } else {
                    // ...which asks for the rest, and the server says how long its file really is.
                    MockResponse().setResponseCode(416).setHeader("Content-Range", "bytes */${smaller.length}")
                }
        }
        try {
            downloader.download(remote(), dest())
            fail("a short file was accepted")
        } catch (e: FatalDownloadException) {
            fail("one short answer without a length is not proof yet: ${e.message}")
        } catch (e: IOException) {
            // Expected: retryable.
        }

        val e = mismatchOf { downloader.download(remote(), dest()) }

        assertEquals(5L, e.serverBytes)
        assertNothingKept()
        assertEquals(2, server.requestCount)
    }

    @Test
    fun a416NamingAnotherSizeIsAPermanentMismatch() = runBlocking {
        FileDownloader.partFile(dest()).writeText("hello")
        server.enqueue(MockResponse().setResponseCode(416).setHeader("Content-Range", "bytes */3"))

        val e = mismatchOf { downloader.download(remote(), dest()) }

        assertEquals(3L, e.serverBytes)
        assertNothingKept()
        assertEquals(1, server.requestCount)
    }

    @Test
    fun a416WithoutASizeStartsOverAndTheWholeAnswerIsCompared() = runBlocking {
        FileDownloader.partFile(dest()).writeText("hello")
        server.enqueue(MockResponse().setResponseCode(416))
        server.enqueue(MockResponse().setBody(larger))

        val e = mismatchOf { downloader.download(remote(), dest()) }

        assertEquals(larger.length.toLong(), e.serverBytes)
        assertNothingKept()
    }

    @Test
    fun resumingIntoAFileOfAnotherSizeIsAPermanentMismatch() = runBlocking {
        FileDownloader.partFile(dest()).writeText("hello")
        server.enqueue(
            MockResponse().setResponseCode(206)
                .setHeader("Content-Range", "bytes 5-${larger.length - 1}/${larger.length}")
                .setBody(larger.substring(5)),
        )
        val progress = Progress()

        val e = mismatchOf { downloader.download(remote(), dest(), onProgress = progress) }

        assertEquals(larger.length.toLong(), e.serverBytes)
        assertNothingKept()
        progress.assertNeverPast(11)
    }

    @Test
    fun aServerIgnoringTheRangeWithAFileOfAnotherSizeIsAPermanentMismatch() = runBlocking {
        FileDownloader.partFile(dest()).writeText("hello")
        server.enqueue(MockResponse().setResponseCode(200).setBody(larger))

        mismatchOf { downloader.download(remote(), dest()) }

        assertNothingKept()
    }

    @Test
    fun aPartialAnswerForAnotherOffsetIsNotJoined() = runBlocking {
        FileDownloader.partFile(dest()).writeText("hello")
        // This server answers every Range with the whole file as a 206; a plain request gets a 200.
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                if (request.getHeader("Range") != null) {
                    MockResponse().setResponseCode(206).setHeader("Content-Range", "bytes 0-10/11").setBody(content)
                } else {
                    MockResponse().setBody(content)
                }
        }

        downloader.download(remote(), dest())

        assertEquals(content, dest().readText())
    }

    @Test
    fun aPartReachesTheCatalogSizeOnlyOnceTheAnswerHasEnded() = runBlocking {
        // The server's file is longer, sent without a length, and the connection breaks right after
        // the catalog's 11 bytes: those 11 bytes must not later pass as the whole file.
        val breaksAfterElevenBytes = OkHttpClient.Builder().addInterceptor { chain ->
            val source = object : Source {
                private var sent = false
                override fun read(sink: Buffer, byteCount: Long): Long {
                    if (sent) throw IOException("connection reset")
                    sent = true
                    sink.writeUtf8(larger.substring(0, 11))
                    return 11
                }

                override fun timeout() = Timeout.NONE
                override fun close() = Unit
            }
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(
                    object : ResponseBody() {
                        override fun contentType(): MediaType? = null
                        override fun contentLength() = -1L
                        override fun source(): BufferedSource = source.buffer()
                    },
                ).build()
        }.build()
        try {
            FileDownloader(breaksAfterElevenBytes).download(remote(), dest())
            fail("a broken connection was not reported")
        } catch (e: FatalDownloadException) {
            fail("a broken connection is retryable: ${e.message}")
        } catch (e: IOException) {
            // Expected.
        }
        assertTrue(FileDownloader.partFile(dest()).length() < 11)

        // The next attempt asks for the rest and learns the real size.
        server.enqueue(
            MockResponse().setResponseCode(206)
                .setHeader("Content-Range", "bytes 10-${larger.length - 1}/${larger.length}")
                .setBody(larger.substring(10)),
        )
        mismatchOf { downloader.download(remote(), dest()) }
        assertNothingKept()
    }

    @Test
    fun withoutACatalogSizeChunkedAndUnframedAnswersStillWork() = runBlocking {
        server.enqueue(MockResponse().setChunkedBody(larger, 4))
        val progress = Progress()
        downloader.download(remote(size = 0), dest(), onProgress = progress)
        assertEquals(larger, dest().readText())
        assertEquals(larger.length.toLong(), progress.seen.last().first)

        dest().delete()
        server.enqueue(unframed(larger))
        downloader.download(remote(size = 0), dest())
        assertEquals(larger, dest().readText())
    }

    @Test
    fun withoutACatalogSizeProgressStaysWithinTheAnnouncedLength() = runBlocking {
        server.enqueue(MockResponse().setBody(larger))
        val progress = Progress()

        downloader.download(remote(size = 0), dest(), onProgress = progress)

        assertEquals(larger, dest().readText())
        assertTrue(progress.seen.all { (_, total) -> total == larger.length.toLong() })
        progress.assertNeverPast(larger.length.toLong())
    }
}
