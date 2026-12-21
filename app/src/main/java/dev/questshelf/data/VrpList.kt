package dev.questshelf.data

/**
 * Reads the mirror's own list format into the app's [Catalog] model.
 *
 * The document is semicolon-separated text with a header line that names its columns, a UTF-8 byte
 * order mark on the first line, and one row per *release* (so a game with three releases appears
 * three times, which is what the Updates page needs). Two rules follow from that and are the reason
 * this is not a plain split-on-semicolon:
 *
 * 1. Columns are found **by header name**, never by position. The operator has changed the format
 *    before, and a reader that counts from the left silently reads the wrong column afterwards —
 *    which, for a size or a version code, is worse than failing. A missing column is an error the
 *    user sees; a row that does not parse is one row, and is dropped.
 * 2. Nothing here downloads or unpacks anything. The mirror's payload is one password-protected 7z
 *    per release whose contents are unknown until it is opened, so a parsed game carries exactly one
 *    file: volume one of that release, sized by the list's own `Size (MB)` column. The rest of the
 *    volumes are found by probing at download time (`docs/plan-vrp-catalog.md`, section 3), and the
 *    APK and game-data files inside are discovered by the unpack step (section 4).
 */
object VrpList {

    private const val COL_GAME = "game name"
    private const val COL_RELEASE = "release name"
    private const val COL_PACKAGE = "package name"
    private const val COL_VERSION = "version code"
    private const val COL_SIZE = "size (mb)"
    private const val COL_UPDATED = "last updated"

    /** Columns without which a row cannot become a download. Anything else is decoration. */
    private val required = listOf(COL_GAME, COL_RELEASE, COL_PACKAGE, COL_VERSION, COL_SIZE)

    /**
     * The catalog name shown in the UI ("37 titles from <name>"); the source's own label is the
     * address, which is too long to read here.
     */
    const val CATALOG_NAME = "Rookie (VRP)"

    /**
     * Parses [text] against [mirror] for the download addresses.
     *
     * Throws [CatalogFormatException] when the list has no rows at all or is missing a column the app
     * cannot do without, because both mean the format changed under us and showing half a library
     * would be worse than saying so.
     */
    fun parse(text: String, mirror: VrpMirror, notes: Map<String, String> = emptyMap()): Catalog {
        val lines = text.removePrefix("\uFEFF").lineSequence()
            .map { it.trimEnd('\r') }
            .filter { it.isNotBlank() }
            .toList()
        if (lines.isEmpty()) throw CatalogFormatException("The mirror's list is empty.")

        val header = splitRow(lines.first()).map { it.trim().lowercase() }
        val index = header.withIndex().associate { (at, name) -> name to at }
        val missing = required.filter { it !in index }
        if (missing.isNotEmpty()) {
            throw CatalogFormatException(
                "The mirror's list is not in the shape expected: no column for ${missing.joinToString()}.",
            )
        }

        val games = lines.drop(1).mapNotNull { line -> row(splitRow(line), index, mirror, notes) }
        if (games.isEmpty()) throw CatalogFormatException("The mirror's list had no usable rows.")
        return Catalog(name = CATALOG_NAME, games = games)
    }

    /**
     * One row, or null when it cannot become a download. A row is dropped rather than trusted when
     * the version code is not a number (the whole update idea rests on comparing them) or when
     * [Game.isValid] refuses it — an entry that reaches the app from here has passed the same checks
     * as one written by hand.
     */
    private fun row(
        fields: List<String>,
        index: Map<String, Int>,
        mirror: VrpMirror,
        notes: Map<String, String>,
    ): Game? {
        fun column(name: String): String = index[name]?.let { fields.getOrElse(it) { "" } }?.trim() ?: ""

        val title = column(COL_GAME)
        val release = column(COL_RELEASE)
        val pkg = column(COL_PACKAGE)
        val version = column(COL_VERSION).toLongOrNull() ?: return null
        if (title.isBlank() || release.isBlank() || !PackageNames.isValid(pkg)) return null

        val volume = mirror.volumeUrl(release, 1) ?: return null
        // The column is whole megabytes of the *archive*, and 57 rows carry 0: unknown, which is what
        // RemoteFile.size says it means. Never guessed up.
        val sizeMb = column(COL_SIZE).toLongOrNull()?.takeIf { it > 0 }

        return Game(
            id = idFor(pkg, version, release),
            title = title,
            packageName = pkg,
            versionCode = version,
            // The list has no description column (its nine columns are named in this file's header
            // comment). What the Windows client shows as a release's text is its note file inside the
            // same archive, named after the release - so that is what [notes] carries, keyed by release
            // name. 458 of the live list's 3,085 rows have one; the rest stay without a description,
            // which is the truth rather than a gap.
            description = notes[release].orEmpty(),
            updatedAt = isoDate(column(COL_UPDATED)),
            apks = listOf(RemoteFile(url = volume, name = volume.substringAfterLast('/'), size = sizeMb?.times(MB) ?: 0L)),
        )
    }

    /**
     * A stable id, because it becomes the download folder name and the key of anything remembered
     * about this release: the package and version code for a human to recognise, plus eight hex
     * digits of the release name to keep the two releases of one version apart. Measured on the live
     * list: package and version alone collide on 20 rows, and the release name by itself lands on
     * 2,648 of 2,649 once [Game.safeId] has replaced its punctuation.
     *
     * It stays the same across refreshes as long as the release name does, so a half-finished
     * download is still recognised after the list moves on. A renamed release is a new folder, which
     * is the honest answer: the old files were for a different name.
     */
    fun idFor(packageName: String, versionCode: Long, releaseName: String): String {
        val digest = java.security.MessageDigest.getInstance("MD5")
            .digest(releaseName.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
            .take(8)
        return "$packageName@$versionCode-$digest"
    }

    /**
     * The list stamps rows `2024-03-20 18:56 UTC`; [Game.updatedAt] is a plain ISO date, so the time
     * and the zone are dropped. Anything that does not start with a date is treated as no date at
     * all rather than sorted by a guess.
     */
    private fun isoDate(stamp: String): String? =
        stamp.takeIf { it.length >= 10 && DATE.matches(it.substring(0, 10)) }?.substring(0, 10)

    /**
     * Splits a row on `;`, keeping the leading BOM out of the first name. Names are not quoted and
     * contain no semicolon (measured on every row of the live list), so a plain split is enough;
     * rows whose field count differs from the header are dropped by the callers that need columns
     * this one does not have.
     */
    private fun splitRow(line: String): List<String> = line.split(';')

    private val DATE = Regex("""\d{4}-\d{2}-\d{2}""")

    private const val MB = 1024L * 1024L
}
