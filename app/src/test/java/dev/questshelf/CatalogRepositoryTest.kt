package dev.questshelf

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import android.app.Application
import dev.questshelf.data.CatalogRepository
import dev.questshelf.data.CatalogState
import dev.questshelf.data.Settings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.util.concurrent.TimeUnit
import dev.questshelf.data.AssetCatalogSource
import dev.questshelf.data.UrlCatalogSource
import dev.questshelf.data.VrpCatalogSource
import dev.questshelf.data.VrpMirror

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class CatalogRepositoryTest {

    private val app = RuntimeEnvironment.getApplication()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val server = MockWebServer()
    private val settings = Settings(app)

    @Before
    fun setUp() {
        server.start()
    }

    @After
    fun tearDown() {
        scope.cancel()
        server.shutdown()
    }

    private fun catalogJson(name: String, vararg games: String) =
        """{"name": "$name", "games": [${games.joinToString(",")}]}"""

    private fun game(id: String, packageName: String = "com.example.$id", url: String = "http://h/$id.apk") =
        """{"id": "$id", "title": "Title $id", "packageName": "$packageName", "apks": [{"url": "$url"}]}"""

    private fun repository() = CatalogRepository(app, settings, OkHttpClient(), scope)

    private fun settled(repo: CatalogRepository): CatalogState = runBlocking {
        withTimeout(10_000) { repo.state.first { !it.loading } }
    }

    @Test
    fun theLatestAddressWins() {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                // The first address answers slowly, after the second one has already loaded.
                "/old.json" -> MockResponse().setBody(catalogJson("old", game("a")))
                    .setHeadersDelay(1500, TimeUnit.MILLISECONDS)
                else -> MockResponse().setBody(catalogJson("new", game("b")))
            }
        }
        val oldUrl = server.url("/old.json").toString()
        val newUrl = server.url("/new.json").toString()
        val repo = repository()

        settings.setCatalogUrl(oldUrl)
        repo.refresh()
        settings.setCatalogUrl(newUrl)
        repo.refresh()

        assertEquals("new", settled(repo).catalog?.name)
        // Give the slow answer time to arrive; it must not replace the newer catalog.
        Thread.sleep(2500)
        val state = repo.state.value
        assertEquals("new", state.catalog?.name)
        assertEquals(newUrl, state.sourceLabel)
        assertEquals(newUrl, repo.source.label)
    }

    @Test
    fun theSavedCopyIsCheckedLikeAFreshCatalog() {
        val url = server.url("/catalog.json").toString()
        // A cache file written by an older version, or changed on disk, holding unsafe entries.
        File(app.filesDir, "catalog_cache.json").writeText(
            """{"source": "$url", "catalog": ${
                catalogJson(
                    "saved",
                    game("good"),
                    game("path-trick", packageName = "../../data"),
                    game("local-file", url = "file:///sdcard/evil.apk"),
                )
            }}""",
        )
        server.enqueue(MockResponse().setResponseCode(500))
        settings.setCatalogUrl(url)
        val repo = repository()
        repo.refresh()

        val state = settled(repo)
        assertNotNull(state.error)
        assertEquals(listOf("good"), state.catalog?.games?.map { it.id })
    }

    @Test
    fun onlyASuccessfulLoadCountsAsAnUpdateCheck() {
        val url = server.url("/catalog.json").toString()
        server.enqueue(MockResponse().setBody(catalogJson("lib", game("a"))))
        server.enqueue(MockResponse().setResponseCode(500))
        settings.setCatalogUrl(url)
        var now = 1_000L
        val repo = CatalogRepository(app, settings, OkHttpClient(), scope, clock = { now })
        repo.refresh()
        assertEquals(1_000L, settled(repo).checkedAt)

        now = 9_000L
        repo.refresh()
        val failed = settled(repo)
        assertNotNull(failed.error)
        assertEquals("a failed check keeps the last good time", 1_000L, failed.checkedAt)

        // The time is kept across restarts, for the same catalog address only.
        assertEquals(1_000L, repository().state.value.checkedAt)
        settings.setCatalogUrl(server.url("/other.json").toString())
        assertNull(repository().state.value.checkedAt)
    }

    // ---- B14: the error of the last load stays until the new load has a result ----

    @Test
    fun theLastErrorStaysWhileTheCatalogLoadsAgain() {
        val url = server.url("/catalog.json").toString()
        server.enqueue(MockResponse().setResponseCode(500))
        server.enqueue(MockResponse().setBody(catalogJson("lib", game("a"))).setHeadersDelay(1500, TimeUnit.MILLISECONDS))
        settings.setCatalogUrl(url)
        val repo = repository()
        repo.refresh()
        val failed = settled(repo)
        assertNotNull(failed.error)

        repo.refresh()
        val loading = repo.state.value
        assertTrue(loading.loading)
        assertEquals("the error must not flicker away while it loads again", failed.error, loading.error)
        val loaded = settled(repo)
        assertNull(loaded.error)
        assertEquals("lib", loaded.catalog?.name)
    }

    // ---- B13: a failed load is said in plain words ----

    @Test
    fun aServerThatIsNotThereIsSaidPlainly() {
        val port = java.net.ServerSocket(0).use { it.localPort }
        settings.setCatalogUrl("http://127.0.0.1:$port/catalog.json")
        val repo = repository()
        repo.refresh()
        val state = settled(repo)
        assertEquals("Can't reach 127.0.0.1. Is the PC server running, on the same Wi-Fi as the headset?", state.error)
        assertFalse(state.fromSavedCopy)
    }

    /**
     * The words themselves are [dev.questshelf.data.catalogProblemText]'s business; what this proves is
     * that a mirror load is *passed* as a mirror, so the user is not told to check a PC server they do
     * not run. It failed when the call site still said `mirror = false`.
     */
    @Test
    fun aMirrorThatCannotBeReachedIsSaidAsAMirrorProblem() {
        val port = java.net.ServerSocket(0).use { it.localPort }
        settings.setCatalogUrl("http://own-server/catalog.json")
        settings.setVrpMirrorEnabled(true)
        settings.setVrpMirrorUrl("http://127.0.0.1:$port/")
        val repo = repository()
        repo.refresh()
        val state = settled(repo)
        assertEquals(
            "Can't reach the mirror at 127.0.0.1. Try again, or turn it off in Settings.",
            state.error,
        )
    }

    @Test
    fun aSavedCopyIsMarkedAsOne() {
        val url = server.url("/catalog.json").toString()
        server.enqueue(MockResponse().setBody(catalogJson("lib", game("a"))))
        server.enqueue(MockResponse().setResponseCode(503))
        settings.setCatalogUrl(url)
        val repo = repository()
        repo.refresh()
        assertFalse(settled(repo).fromSavedCopy)
        // The copy is written just after the catalog is shown.
        val cache = File(app.filesDir, "catalog_cache.json")
        runBlocking { withTimeout(5_000) { while (!cache.isFile) kotlinx.coroutines.delay(20) } }
        repo.refresh()
        val failed = settled(repo)
        assertTrue(failed.fromSavedCopy)
        assertEquals("The catalog server answered 503 for /catalog.json.", failed.error)
    }

    // --- which source the settings ask for (nothing is loaded: `source` is chosen at construction) ---

    @Test
    fun `the mirror wins over the catalog address only while it is switched on`() {
        settings.setCatalogUrl("http://own-server/catalog.json")
        settings.setVrpMirrorEnabled(false)
        assertTrue(
            "the catalog address while the mirror is off",
            repository().source is UrlCatalogSource,
        )
        settings.setVrpMirrorEnabled(true)
        assertTrue(
            "the mirror once the switch is on, even with an address saved",
            repository().source is VrpCatalogSource,
        )
        settings.setVrpMirrorEnabled(false)
        assertTrue(
            "back to the address when the switch comes off",
            repository().source is UrlCatalogSource,
        )
    }

    @Test
    fun `the mirror is used with a blank catalog address and the demo is used with neither`() {
        settings.setCatalogUrl("")
        settings.setVrpMirrorEnabled(true)
        assertTrue("the mirror, with no address saved", repository().source is VrpCatalogSource)
        settings.setVrpMirrorEnabled(false)
        assertTrue("the built-in demo, with neither", repository().source is AssetCatalogSource)
    }

    @Test
    fun `a blank mirror field falls back to the address the mirror was measured at`() {
        settings.setVrpMirrorEnabled(true)
        settings.setVrpMirrorUrl("")
        val source = repository().source as VrpCatalogSource
        val expected = VrpMirror(VrpMirror.DEFAULT_BASE_URL, "", "").address?.host
        assertEquals("a blank field must not produce an address of its own", expected, source.label)
    }

    @Test
    fun `mirror settings left alone hold the values that were measured`() {
        assertFalse("the mirror is off until the user turns it on", settings.vrpMirrorEnabled.value)
        assertEquals(VrpMirror.DEFAULT_BASE_URL, settings.vrpMirrorUrl.value)
        assertEquals(VrpMirror.DEFAULT_API_KEY, settings.vrpApiKey.value)
        assertEquals("a stored password is the published one, decoded", "gL59VfgPxoHR", settings.vrpArchivePassword.value)
    }

    @Test
    fun `a mirror setting keeps what was typed, without the spaces around it`() {
        settings.setVrpMirrorUrl("  https://mirror.example/  ")
        settings.setVrpApiKey("  key-with-spaces  ")
        settings.setVrpArchivePassword("  word  ")
        assertEquals("https://mirror.example/", settings.vrpMirrorUrl.value)
        assertEquals("key-with-spaces", settings.vrpApiKey.value)
        assertEquals("word", settings.vrpArchivePassword.value)
        settings.setVrpMirrorEnabled(true)
        assertEquals("mirror.example", (repository().source as VrpCatalogSource).label)
    }

}
