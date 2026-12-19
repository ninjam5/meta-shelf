package dev.questshelf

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
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.util.concurrent.TimeUnit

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
}
