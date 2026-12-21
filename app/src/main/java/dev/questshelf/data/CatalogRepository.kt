package dev.questshelf.data

import android.content.Context
import android.net.ConnectivityManager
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
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketTimeoutException
import java.net.UnknownHostException

data class CatalogState(
    val loading: Boolean = false,
    val catalog: Catalog? = null,
    /**
     * Why the last load failed, in plain words (no exception text); null if it worked. It stays
     * while a new load runs, until that one has a result.
     */
    val error: String? = null,
    val sourceLabel: String = "",
    /**
     * When the catalog was last loaded successfully from this source (ms since 1970), which is when
     * updates were last checked; null if never. A saved copy shown after a failed load does not count.
     */
    val checkedAt: Long? = null,
    /** True when [catalog] is the saved copy, shown because the last load failed. */
    val fromSavedCopy: Boolean = false,
)

/** The host part of a catalog address, for sentences ("Can't reach 192.168.1.20"); the address itself if it has none. */
fun catalogHost(source: String): String = source.toHttpUrlOrNull()?.host ?: source

/**
 * Why loading the catalog from [source] failed, in plain words with what to do next. Never the
 * exception's own text for network failures (those read like "Failed to connect to /192..."); the
 * messages QuestShelf writes itself (a bad answer, invalid JSON) are already plain and are kept.
 * [online] false means the headset has no network at all.
 */
fun catalogProblemText(e: Throwable, source: String, online: Boolean, mirror: Boolean = false): String {
    val host = catalogHost(source)
    // Offline comes first whatever the source: nothing else is worth saying until that is fixed.
    if (!online) return "The headset is offline. Connect it to Wi-Fi and try again."
    // [mirror] matters because the advice differs. "Is the PC server running?" is the right question
    // about an address the user typed; asked about the mirror it is nonsense, and the way back is to
    // turn the mirror off. A list load fetches nothing else, so "nothing was downloaded" is true.
    if (mirror) return when (e) {
        is CatalogFormatException -> oneSentence(e.message.orEmpty())
        is UnknownHostException -> "Can't find $host. Check the mirror address in Settings."
        is SocketTimeoutException ->
            "$host did not answer in time. Nothing was downloaded. Try again, or turn the mirror off " +
                "in Settings to use your own library."
        is ConnectException, is NoRouteToHostException ->
            "Can't reach the mirror at $host. Try again, or turn it off in Settings."
        else -> "The connection to $host broke off while loading its list. Nothing was downloaded. Try again."
    }
    return when {
        e is UnknownHostException -> "Can't find $host. Check the catalog address in Settings."
        e is SocketTimeoutException -> "$host did not answer in time. Is the PC server running, on the same Wi-Fi as the headset?"
        e is ConnectException || e is NoRouteToHostException ->
            "Can't reach $host. Is the PC server running, on the same Wi-Fi as the headset?"
        e is CatalogFormatException -> oneSentence(e.message.orEmpty())
        else -> "The connection to $host broke off while loading the catalog. Try again."
    }
}

/** One sentence, shown the way the app's own messages are shown: with a full stop. */
private fun oneSentence(text: String): String = if (text.endsWith(".")) text else "$text."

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
    private val clock: () -> Long = System::currentTimeMillis,
    /** False when the headset has no network at all. Replaced in tests. */
    private val isOnline: () -> Boolean = { hasNetwork(context) },
    /** Where a source's own cover pictures live, for the source that ships them (`VrpCatalogSource`). */
    private val thumbnails: ThumbnailCache = ThumbnailCache(File(context.cacheDir, "thumbnails")),
) : CatalogStore {
    /** The source currently in use. Downloads ask it for request headers. */
    @Volatile
    var source: CatalogSource = sourceFor(settings.catalogUrl.value)
        private set

    private val _state = MutableStateFlow(CatalogState(loading = true, checkedAt = settings.lastCatalogCheck(source.label)))
    override val state: StateFlow<CatalogState> = _state.asStateFlow()

    private val cacheFile = File(context.filesDir, "catalog_cache.json")

    /**
     * The saved copy of the mirror list is kept in its own file: it replaces the whole library, so
     * caching it in the shared file would throw the user's own saved catalog away — and a saved copy
     * of one source must never be offered as the saved copy of another.
     */
    private fun cacheFileFor(source: CatalogSource): File =
        if (source is VrpCatalogSource) File(context.filesDir, "vrp_catalog_cache.json") else cacheFile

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
            _state.update {
                val sameSource = it.sourceLabel == current.label
                it.copy(
                    loading = true,
                    // The last error stays until this load has a result, so it does not flicker;
                    // for another address it no longer applies.
                    error = if (sameSource) it.error else null,
                    sourceLabel = current.label,
                    checkedAt = settings.lastCatalogCheck(current.label),
                )
            }
        }
        val job = scope.launch {
            try {
                val catalog = current.load()
                val now = clock()
                if (publish(generation, CatalogState(catalog = catalog, sourceLabel = current.label, checkedAt = now))) {
                    settings.setLastCatalogCheck(current.label, now)
                    if (current is UrlCatalogSource || current is VrpCatalogSource) saveCache(current, catalog)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val problem = catalogProblemText(
                    e,
                    current.label,
                    online = runCatching(isOnline).getOrDefault(true),
                    mirror = current is VrpCatalogSource,
                )
                val cached = loadCache(current)
                publish(
                    generation,
                    CatalogState(
                        catalog = cached,
                        error = problem,
                        sourceLabel = current.label,
                        checkedAt = settings.lastCatalogCheck(current.label),
                        fromSavedCopy = cached != null,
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

    private companion object {
        /** False only when Android reports no network at all; anything it cannot tell counts as online. */
        fun hasNetwork(context: Context): Boolean {
            val manager = context.getSystemService(ConnectivityManager::class.java) ?: return true
            return manager.activeNetwork != null
        }
    }

    /**
     * The source the settings ask for: the mirror when it is switched on, otherwise the catalog
     * address (the built-in demo when that is blank). A source is built for every load, so an edited
     * address, key or password applies to the next refresh without restarting the app.
     */
    private fun sourceFor(url: String): CatalogSource = when {
        settings.vrpMirrorEnabled.value -> vrpSource()
        url.isBlank() -> AssetCatalogSource(context, "demo_catalog.json")
        else -> UrlCatalogSource(url, client)
    }

    /** The mirror as the settings describe it. A blank field means the value the mirror was measured at. */
    private fun vrpSource(): CatalogSource = VrpCatalogSource(
        mirror = VrpMirror(
            baseUrl = settings.vrpMirrorUrl.value.ifBlank { VrpMirror.DEFAULT_BASE_URL },
            apiKey = settings.vrpApiKey.value.ifBlank { VrpMirror.DEFAULT_API_KEY },
            userAgent = VrpMirror.DEFAULT_USER_AGENT,
        ),
        password = settings.vrpArchivePassword.value.ifBlank { VrpMirror.DEFAULT_PASSWORD },
        client = client,
        scratchDir = context.cacheDir,
        thumbnails = thumbnails,
    )

    @Serializable
    private data class Cached(val source: String, val catalog: Catalog)

    private suspend fun saveCache(source: CatalogSource, catalog: Catalog) = withContext(Dispatchers.IO) {
        runCatching { cacheFileFor(source).writeText(CatalogJson.encodeToString(Cached.serializer(), Cached(source.label, catalog))) }
    }

    /**
     * The saved copy for [source], checked exactly like a fresh catalog: the file could be from
     * an older version of the app or changed on disk. A missing or unreadable cache is simply
     * "no saved copy" (the caller then shows the load error itself).
     */
    private suspend fun loadCache(source: CatalogSource): Catalog? = withContext(Dispatchers.IO) {
        runCatching { CatalogJson.decodeFromString(Cached.serializer(), cacheFileFor(source).readText()) }
            .getOrNull()
            ?.takeIf { it.source == source.label }
            ?.catalog
            ?.let { sanitizeCatalog(it, source.label.toHttpUrlOrNull()) }
    }
}
