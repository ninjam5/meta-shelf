package dev.questshelf.data

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException

/**
 * Where a library listing comes from. The rest of the app only talks to this interface,
 * so a new kind of library (a cloud folder, a NAS, ...) is one new class here.
 */
interface CatalogSource {
    /**
     * Shown in the UI so the user knows what they are looking at. It is read mid-sentence
     * ("5 titles from <label>"), so it starts in lower case unless it is an address or a name.
     */
    val label: String

    suspend fun load(): Catalog

    /** Extra HTTP headers for downloading [url], for sources that need authorization. */
    fun headersFor(url: String): Map<String, String> = emptyMap()

    /**
     * The files [file] actually is, in the order they have to be downloaded.
     *
     * Most libraries store one file, and the answer is that file. A source that cuts a release into
     * pieces (the Rookie mirror splits its archive into `.001`, `.002`, …) answers with all of them,
     * so the job can plan, reserve room and resume against the real set instead of one piece. The
     * answer always contains at least [file] itself.
     */
    suspend fun volumesOf(file: RemoteFile): List<RemoteFile> = listOf(file)

    /**
     * The password a release of [game] is packed with, or null when its listed files are used exactly
     * as they are. A library that ships a release as one password-protected archive answers with it:
     * the app and the game data then exist only inside that archive, so the job writes them out before
     * it installs anything ([volumesOf] says what the archive was cut into).
     *
     * A password is a secret. It is never shown, never logged and never part of a message
     * (`AGENTS.md` rule 9, extended to this password by `docs/plan-vrp-catalog.md`).
     */
    fun releasePasswordOf(game: Game): String? = null
}

/** A catalog that could not be used, with a message written for the user (a bad answer, invalid JSON, a bad address). */
class CatalogFormatException(message: String, cause: Throwable? = null) : IOException(message, cause)

val CatalogJson = Json {
    ignoreUnknownKeys = true
    isLenient = true
    coerceInputValues = true
}

/** Parses catalog JSON and passes it through [sanitizeCatalog]. */
fun parseCatalog(text: String, baseUrl: HttpUrl? = null): Catalog {
    val raw = try {
        CatalogJson.decodeFromString<Catalog>(text)
    } catch (e: SerializationException) {
        throw CatalogFormatException("The catalog is not valid JSON: ${e.message?.lineSequence()?.firstOrNull()}", e)
    } catch (e: IllegalArgumentException) {
        throw CatalogFormatException("The catalog is not valid JSON: ${e.message?.lineSequence()?.firstOrNull()}", e)
    }
    return sanitizeCatalog(raw, baseUrl)
}

/**
 * Makes a decoded catalog safe to use. Relative links are resolved against [baseUrl], entries
 * that are invalid after that ([Game.isValid]) are dropped, then duplicate ids, then games whose
 * download folder ([Game.safeId], compared without case) is already taken by an earlier game.
 * Every file gets its final on-disk name. Pictures (icon, banner, screenshots) follow the same
 * http(s) rule as files, but a picture that breaks it is only dropped: the game stays, without it.
 *
 * Every catalog the app shows goes through here: fresh ones from [parseCatalog] and the saved
 * copy read back by `CatalogRepository`.
 */
fun sanitizeCatalog(raw: Catalog, baseUrl: HttpUrl? = null): Catalog {
    fun absolute(link: String?): String? = when {
        link.isNullOrBlank() -> null
        baseUrl == null -> link
        else -> baseUrl.resolve(link)?.toString() ?: link
    }

    // The image loader would also open file: and content: addresses (private files, other apps' data).
    fun picture(link: String?): String? = absolute(link)?.toHttpUrlOrNull()?.toString()

    fun RemoteFile.resolved() = copy(url = absolute(url) ?: url, name = fileName)

    val folders = mutableSetOf<String>()
    val games = raw.games
        .map { game ->
            game.copy(
                iconUrl = picture(game.iconUrl),
                bannerUrl = picture(game.bannerUrl),
                screenshots = game.screenshots.mapNotNull { picture(it) },
                apks = game.apks.map { it.resolved() },
                obbs = game.obbs.map { it.resolved() },
            )
        }
        .filter { it.isValid }
        .distinctBy { it.id }
        .filter { folders.add(it.safeId.lowercase()) }
    return raw.copy(games = games)
}

/** A catalog JSON file served over http(s), for example from your own server. */
class UrlCatalogSource(
    private val url: String,
    private val client: OkHttpClient,
) : CatalogSource {
    override val label: String get() = url

    override suspend fun load(): Catalog = withContext(Dispatchers.IO) {
        val httpUrl = url.toHttpUrlOrNull()
            ?: throw CatalogFormatException("Not a valid http(s) address: $url")
        client.newCall(Request.Builder().url(httpUrl).build()).execute().use { response ->
            if (!response.isSuccessful) {
                throw CatalogFormatException("The catalog server answered ${response.code} for ${httpUrl.encodedPath}")
            }
            val body = response.body ?: throw CatalogFormatException("The catalog server sent an empty reply")
            parseCatalog(body.string(), httpUrl)
        }
    }
}
