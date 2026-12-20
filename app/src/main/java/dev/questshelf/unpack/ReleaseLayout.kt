package dev.questshelf.unpack

import dev.questshelf.data.PackageNames
import dev.questshelf.util.SafePaths

/**
 * What the entry names inside a mirror release mean.
 *
 * The rules come from what the Windows client does with the same archives — the first `.apk` at the
 * release's own root is the app, and the game data sits under a folder named the package (which it
 * then pushes to `/sdcard/Android/obb/<package>`, keeping the shape inside it), with an
 * `install.txt` release driving its own list of `adb` commands. See `MainForm.cs` and
 * `ADB.CopyOBBWithProgressAsync` in `github.com/VRPirates/rookie`.
 *
 * A release that asks for something QuestShelf cannot do is **[Refused]** rather than approximated:
 * guessing here means writing to a place nobody expects, and the game data of an installed title is
 * not something to experiment with (rule 15 of `AGENTS.md`).
 */
sealed interface ReleaseLayout {

    /**
     * A release that can be unpacked: [apk] is the entry to install, [obb] maps each game-data entry
     * to the one file name it gets inside `Android/obb/<package>`, and [skipped] names what stays
     * inside the archive (covers, thumbnails, notes — the mirror ships them with some releases).
     *
     * Every key here is the archive's own entry name, exactly as it came, so a caller can hand it
     * back to [ReleaseUnpacker] unchanged.
     */
    data class Planned(
        /** The entry to install, or null for a release whose install list installs game data only. */
        val apk: String?,
        val obb: Map<String, String>,
        val skipped: List<String>,
    ) : ReleaseLayout

    /**
     * A release QuestShelf will not unpack, with the reason for the user. Nothing has been written
     * and nothing was deleted when this is the answer.
     */
    data class Refused(val reason: String) : ReleaseLayout
}

/**
 * Reads [entries] (the archive's own names, in any order) as the release of [packageName].
 *
 * The archive may hold everything inside one folder named after the game — both layouts are out
 * there — so a folder shared by every entry is taken as that wrapper and ignored. Names are compared
 * without case, the way file systems here are.
 *
 * This is where a release is accepted or turned down, so it is deliberately strict about the things
 * that matter: the app must be exactly one plain `.apk`, game data must belong to [packageName], and
 * it must be one file name, because that is all QuestShelf's game-data folder model can hold.
 */
fun releaseLayout(entries: List<String>, packageName: String): ReleaseLayout {
    val names = entries.map { it.replace('\\', '/').trimStart('/') }.filter { it.isNotBlank() }
    if (names.isEmpty()) return ReleaseLayout.Refused("The archive holds no files.")
    if (!PackageNames.isValid(packageName)) {
        return ReleaseLayout.Refused("The catalog's package name for this release cannot be used.")
    }

    // One top folder around everything is the release's own name, not part of any path that matters.
    val wrapper = names.map { it.substringBefore('/', "").ifBlank { null } }.distinct().singleOrNull()
        ?.takeIf { prefix -> names.all { it.contains('/') && it.startsWith("$prefix/") } }
    val paths = names.map { name -> if (wrapper != null && name.startsWith("$wrapper/")) name.removePrefix("$wrapper/") else name }
    val listed = names.zip(paths).map { (name, path) -> ArchiveEntry(name, path) }

    if (installListName(names) != null) {
        return ReleaseLayout.Refused(
            "This release installs itself with a list of commands (install.txt), which QuestShelf cannot run. " +
                "Nothing was changed.",
        )
    }
    nestedArchive(names)?.let { return ReleaseLayout.Refused(it) }
    val otherSaves = listed.filter { it.folded.startsWith("android/data/") && it.path.count { c -> c == '/' } >= 2 }
    if (otherSaves.isNotEmpty()) {
        return ReleaseLayout.Refused(
            "This release brings its own save data in Android/data, which QuestShelf cannot put in place. " +
                "Nothing was changed.",
        )
    }

    val packageLower = packageName.lowercase()
    val apks = listed.filter { it.folded.endsWith(".apk") && !it.path.contains('/') }
    val apk = when {
        apks.isEmpty() -> return ReleaseLayout.Refused(
            "No app (an .apk file) was found in this release. Nothing was changed.",
        )

        apks.size > 1 -> return ReleaseLayout.Refused(
            "This release holds " + apks.size + " apps at its top level, so QuestShelf cannot tell which one " +
                "to install. Nothing was changed.",
        )

        else -> apks.first()
    }

    val obb = mutableMapOf<String, String>()
    val skipped = mutableListOf<String>()
    for (item in listed) {
        if (item == apk) continue
        val dataName = obbNameOf(item.path, item.folded, packageLower)
        when {
            dataName == null -> skipped += item.name
            !SafePaths.isSingleSegment(dataName) -> return ReleaseLayout.Refused(
                "This release keeps game data in folders inside the game's own folder, which QuestShelf cannot " +
                    "place. Nothing was changed.",
            )

            else -> {
                val previous = obb.entries.firstOrNull { it.value == dataName }?.key
                if (previous != null) {
                    return ReleaseLayout.Refused(
                        "This release has two game-data files with the same name ($dataName). Nothing was changed.",
                    )
                }
                obb[item.name] = dataName
            }
        }
    }
    return ReleaseLayout.Planned(apk.name, obb, skipped.sorted())
}

/**
 * The file name this entry gets inside `Android/obb/<packageName>`, or null when the entry is not
 * game data (a cover picture, a note, anything else the mirror ships).
 *
 * Two shapes are game data: `Android/obb/<package>/<file>` and — the shape the mirror's own releases
 * use — `<package>/<file>` at the top. The package part must match [packageLower] exactly, because
 * placing another package's data would be a file nobody ever removes.
 */
private fun obbNameOf(path: String, foldedPath: String, packageLower: String): String? {
    // The prefix is matched without case but cut from the name as it is, so a file keeps the
    // spelling the release gave it: a game looks its own data up by name.
    val obbPrefix = "android/obb/$packageLower/"
    if (foldedPath.startsWith(obbPrefix)) return path.substring(obbPrefix.length).ifBlank { null }
    val folderPrefix = "$packageLower/"
    if (foldedPath.startsWith(folderPrefix)) return path.substring(folderPrefix.length).ifBlank { null }
    return null
}

/**
 * The entry that is this release's install list, as the archive holds its name, or null when the
 * release has none. The rule is the one [releaseLayout] applies: the list counts at the release's own
 * root, which may be one folder deep. Read this to decide *whether* a sheet has to be opened; the
 * sheet's bytes then decide what the release does ([releaseLayout] with its text).
 */
internal fun installListName(names: List<String>): String? {
    val clean = names.map { it.replace('\\', '/').trimStart('/') }.filter { it.isNotBlank() }
    val wrapper = clean.map { it.substringBefore('/', "").ifBlank { null } }.distinct().singleOrNull()
        ?.takeIf { prefix -> clean.all { it.contains('/') && it.startsWith("$prefix/") } }
    return clean.firstOrNull { name ->
        (if (wrapper != null && name.startsWith("$wrapper/")) name.removePrefix("$wrapper/") else name)
            .equals("install.txt", ignoreCase = true)
    }
}

/**
 * An archive inside the archive, or null when there is none. The Windows client unpacks these as well
 * (`RunADBCommandsFromFile` looks for `*.7z` in the folder before it runs anything), so a release with
 * one inside is not fully understood by QuestShelf yet: leaving it inside would ship a game whose data
 * never arrived, which is worse than not starting.
 */
internal fun nestedArchive(names: List<String>): String? =
    names.firstOrNull { it.substringAfterLast('/').lowercase().endsWith(".7z") }?.substringAfterLast('/')
        ?.let {
            "This release holds another archive inside it ($it), which QuestShelf cannot open yet. " +
                "Nothing was changed."
        }

/**
 * One entry of the archive: the name as the archive holds it, the same path with any wrapper folder
 * removed, and a case-folded copy used only for matching. Names are compared without case but written
 * as they came, because game data is looked up by name by the game itself.
 */
private data class ArchiveEntry(val name: String, val path: String) {
    val folded: String = path.lowercase()
}
