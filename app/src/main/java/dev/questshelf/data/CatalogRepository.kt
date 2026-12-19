package dev.questshelf.data

import android.content.Context
import dev.questshelf.CatalogStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import java.io.File

data class CatalogState(
    val loading: Boolean = false,
    val catalog: Catalog? = null,
    val error: String? = null,
    val sourceLabel: String = "",
)

/** The bundled demo listing, shown until a catalog address is set. */
class AssetCatalogSource(
    private val context: Context,
    private val assetName: String,
) : CatalogSource {
    override val label: String get() = "the built-in demo catalog"

    override suspend fun load(): Catalog = withContext(Dispatchers.IO) {
        parseCatalog(context.assets.open(assetName).bufferedReader().use { it.readText() })
    }
}

/** Loads the catalog from the configured source and keeps the last good copy for offline use. */
class CatalogRepository(
    private val context: Context,
    private val settings: Settings,
    private val client: OkHttpClient,
    private val scope: CoroutineScope,
) : CatalogStore {
    private val _state = MutableStateFlow(CatalogState(loading = true))
    override val state: StateFlow<CatalogState> = _state.asStateFlow()

    /** The source currently in use. Downloads ask it for request headers. */
    @Volatile
    var source: CatalogSource = sourceFor(settings.catalogUrl.value)
        private set

    private val cacheFile = File(context.filesDir, "catalog_cache.json")

    /** Guards [latest] and [loading], so a superseded load can never publish its result. */
    private val lock = Any()
    private var latest = 0L
    private var loading: Job? = null

    /**
     * Loads the catalog from the current source. A newer call supersedes an older one: the
     * older load is cancelled, and if it finishes anyway its result is dropped, so a slow
     * answer from an old address cannot replace the catalog of the new one.
     */
    override fun refresh() {
        val current = sourceFor(settings.catalogUrl.value)
        val generation: Long
        synchronized(lock) {
            generation = ++latest
            loading?.cancel()
            source = current
            _state.update { it.copy(loading = true, error = null, sourceLabel = current.label) }
        }
        val job = scope.launch {
            try {
                val catalog = current.load()
                if (publish(generation, CatalogState(catalog = catalog, sourceLabel = current.label)) &&
                    current is UrlCatalogSource
                ) {
                    saveCache(current.label, catalog)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val message = e.message ?: e.javaClass.simpleName
                val cached = loadCache(current.label)
                publish(
                    generation,
                    CatalogState(
                        catalog = cached,
                        error = if (cached != null) "Could not reach the catalog, showing the saved copy. ($message)" else message,
                        sourceLabel = current.label,
                    ),
                )
            }
        }
        synchronized(lock) { if (generation == latest) loading = job }
    }

    /** Sets [state] if [generation] is still the latest request. Returns whether it did. */
    private fun publish(generation: Long, state: CatalogState): Boolean = synchronized(lock) {
        if (generation != latest) return false
        _state.value = state
        true
    }

    private fun sourceFor(url: String): CatalogSource =
        if (url.isBlank()) AssetCatalogSource(context, "demo_catalog.json") else UrlCatalogSource(url, client)

    @Serializable
    private data class Cached(val source: String, val catalog: Catalog)

    private suspend fun saveCache(source: String, catalog: Catalog) = withContext(Dispatchers.IO) {
        runCatching { cacheFile.writeText(CatalogJson.encodeToString(Cached.serializer(), Cached(source, catalog))) }
    }

    /**
     * The saved copy for [source], checked exactly like a fresh catalog: the file could be from
     * an older version of the app or changed on disk. A missing or unreadable cache is simply
     * "no saved copy" (the caller then shows the load error itself).
     */
    private suspend fun loadCache(source: String): Catalog? = withContext(Dispatchers.IO) {
        runCatching { CatalogJson.decodeFromString(Cached.serializer(), cacheFile.readText()) }
            .getOrNull()
            ?.takeIf { it.source == source }
            ?.catalog
            ?.let { sanitizeCatalog(it, source.toHttpUrlOrNull()) }
    }
}
