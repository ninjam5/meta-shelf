package dev.questshelf.data

import kotlinx.serialization.Serializable
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.net.URLDecoder

/** A library listing: the JSON document a [CatalogSource] returns. */
@Serializable
data class Catalog(
    val name: String = "Library",
    val games: List<Game> = emptyList(),
)

@Serializable
data class Game(
    val id: String,
    val title: String,
    val packageName: String,
    val versionCode: Long = 0,
    val versionName: String = "",
    val developer: String = "",
    val description: String = "",
    val genres: List<String> = emptyList(),
    val tags: List<String> = emptyList(),
    val iconUrl: String? = null,
    val bannerUrl: String? = null,
    val screenshots: List<String> = emptyList(),
    /** ISO date (yyyy-MM-dd), used for the "recently updated" sort. */
    val updatedAt: String? = null,
    /** The base APK, plus any split APKs. */
    val apks: List<RemoteFile> = emptyList(),
    /** Files that belong in Android/obb/<packageName>/. */
    val obbs: List<RemoteFile> = emptyList(),
) {
    val totalBytes: Long get() = apks.sumOf { it.size } + obbs.sumOf { it.size }

    /**
     * Folder name used for this game's downloads: one plain path segment (never `.` or `..`,
     * no separators, no leading dot). Two ids can give the same folder name; [sanitizeCatalog]
     * keeps only the first such game.
     */
    val safeId: String get() = id.replace(UNSAFE_ID_CHARS, "_").trimStart('.').ifBlank { "game" }

    /**
     * Entries from a catalog are untrusted input: the package name becomes part of a
     * file path, so it has to look like a real package name. Every file must be fetched over
     * http(s) with a size that is not negative, and file names must not clash with each other
     * or with another file's working name (`<name>.part` while downloading, `<name>.tmp` while
     * game data is copied). Shared storage on the headset ignores case, so names are compared
     * without it.
     */
    val isValid: Boolean
        get() {
            val files = apks + obbs
            val names = files.map { it.fileName.lowercase() }
            val workingNames = files.map { (it.fileName + ".part").lowercase() } +
                obbs.map { (it.fileName + ".tmp").lowercase() }
            return id.isNotBlank() &&
                title.isNotBlank() &&
                PackageNames.isValid(packageName) &&
                files.all { it.isValid } &&
                names.size == names.toSet().size &&
                names.none { it in workingNames }
        }

    private companion object {
        val UNSAFE_ID_CHARS = Regex("[^A-Za-z0-9._-]")
    }
}

/**
 * The one definition of a package name QuestShelf accepts: dotted Java-style segments of
 * letters, digits and `_`, each starting with a letter, at least two segments. Catalog entries
 * ([Game.isValid]) and every command sent to the archive helper
 * (`dev.questshelf.privileged.ShellCommand`) use it, because the name becomes part of file
 * paths (`Android/obb/<package>`) and of shell commands. Nothing that passes can contain a
 * space, quote, `/`, `..`, `-`, `$`, `;`, a backtick or a line break.
 */
object PackageNames {
    private val PATTERN = Regex("^[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+$")

    fun isValid(name: String): Boolean = PATTERN.matches(name)
}

@Serializable
data class RemoteFile(
    val url: String,
    /** File name on disk. Defaults to the last part of the URL. */
    val name: String = "",
    /** Size in bytes, or 0 if unknown. */
    val size: Long = 0,
    /** Optional hex SHA-256 of the file, checked after download. */
    val sha256: String? = null,
) {
    /** A name that is safe to use as a single path segment. */
    val fileName: String
        get() {
            val raw = name.ifBlank {
                val last = url.substringBefore('?').substringBefore('#').substringAfterLast('/')
                runCatching { URLDecoder.decode(last, "UTF-8") }.getOrDefault(last)
            }
            val clean = raw.replace(UNSAFE_NAME_CHARS, "_").trim().trimStart('.')
            return clean.ifBlank { "file" }
        }

    /**
     * The address is http or https (after relative links were resolved) and the size is not
     * negative. Anything else (file:, content:, ftp:, a link that could not be resolved) is
     * refused rather than handed to the downloader.
     */
    val isValid: Boolean get() = size >= 0 && url.toHttpUrlOrNull() != null

    private companion object {
        /**
         * The characters a file name may not keep. This used to be an allow-list of ASCII letters,
         * digits, dot, underscore, space and hyphen - which quietly refused names that are perfectly
         * safe on the headset and common in real releases: a game on the Rookie mirror keeps its Unity
         * localization bundles as `localizations-asset-tables-arabic(ar)_assets_all.obb`, and because
         * game data must be written under exactly the name the game reads it by, the brackets refused
         * the whole release, a 7 GB download and all. So this refuses a blacklist instead: the
         * characters that could turn a name into a path (separators), mean no character at all (NUL and
         * the rest of the control range), or are reserved on some filesystem this app might one day
         * write to. Everything else is kept as it came.
         *
         * This is not the containment check, and is not meant to be: `util/SafePaths.kt` is the only
         * check that decides whether a name stays inside a folder, and it is unchanged. What is
         * guaranteed here is that the result is one path segment - no separator survives, leading dots
         * are trimmed, and an empty result becomes `file`.
         */
        val UNSAFE_NAME_CHARS = Regex("[\\u0000-\\u001F\\u007F/\\\\:*?\"<>|]")
    }
}
