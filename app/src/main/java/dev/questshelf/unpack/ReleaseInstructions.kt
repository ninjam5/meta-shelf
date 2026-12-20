package dev.questshelf.unpack

import dev.questshelf.data.PackageNames
import dev.questshelf.util.SafePaths

/**
 * The two shapes a mirror release's `install.txt` asks for, in QuestShelf's own words.
 *
 * The Windows client runs the sheet's lines as `adb` commands (`Sideloader.RunADBCommandsFromFile`:
 * a line is acted on only when it starts with `adb`, everything else is ignored). This app installs
 * through the package manager and writes its game-data folder directly, so a command is not something
 * to execute — it is a request to do one of the two things QuestShelf already knows how to do. That
 * keeps the sheet from being a way for a server to name a command on the headset (rule 8 of
 * `AGENTS.md`), and it means **a sheet asking for anything else is turned down whole**, before a file
 * is written, instead of being half done.
 */
sealed interface ReleaseInstructions {

    /**
     * Everything the sheet asked for is something QuestShelf does anyway: [apk] is the app to install
     * (null when the sheet installs game data only), [data] maps each file to push to the one file
     * name it gets inside `Android/obb/<package>`, and [ignored] names the commands that asked for
     * something QuestShelf does without being told (make a folder, wait for the device). Paths are
     * written as the sheet wrote them, so the caller can find them among the archive's entries.
     */
    data class Planned(
        val apk: String?,
        val data: Map<String, String>,
        val ignored: List<String>,
    ) : ReleaseInstructions

    /** A sheet QuestShelf will not follow, with the reason for the user. Nothing was changed. */
    data class Refused(val reason: String) : ReleaseInstructions
}

/**
 * Reads a release's `install.txt` ([text]) as the instructions of [packageName].
 *
 * Recognised: `adb push <file> /sdcard/Android/obb/<package>[/<name>]`, `adb install [-flags]
 * <file.apk>`, and the housekeeping lines that ask for nothing here (`wait-for-device`, `shell mkdir`,
 * `shell rm`). Turned down: a game-data path for another package, save data under `Android/data`
 * (QuestShelf cannot place it), a second app to install, a command it does not know, and a sheet with
 * no commands in it at all. Quoted paths with spaces are handled, because release folders are named
 * after the game.
 */
fun releaseInstructions(text: String, packageName: String): ReleaseInstructions {
    if (!PackageNames.isValid(packageName)) {
        return ReleaseInstructions.Refused("The catalog's package name for this release cannot be used.")
    }
    val lines = text.replace('\t', ' ').lines().map { it.trim() }.filter { it.isNotEmpty() }
    if (lines.none { it.startsWith(ADB_PREFIX, ignoreCase = false) }) {
        return ReleaseInstructions.Refused(
            "The release's install list (install.txt) holds no commands QuestShelf can read. Nothing was changed.",
        )
    }

    // These two paths are text from the release's own sheet, matched as written - not a place this app
    // opens, which is why they are hardcoded and not asked of Environment (lint advises the latter,
    // and following it here would stop the comparison matching what the sheet actually says).
    val obbRoot = "/sdcard/Android/obb/$packageName"
    var apk: String? = null
    val data = linkedMapOf<String, String>()
    val ignored = mutableListOf<String>()

    for (line in lines) {
        if (!line.startsWith(ADB_PREFIX)) continue // the Windows client ignores these too
        val parts = line.removePrefix(ADB_PREFIX).trim().splitCommand()
        val command = parts.firstOrNull()?.lowercase()
            ?: return ReleaseInstructions.Refused("The release's install list has an empty line. Nothing was changed.")
        val arguments = parts.drop(1)
        when (command) {
            "wait-for-device", "start-server", "root", "unroot" -> ignored += command

            "shell" -> {
                // Making a folder, or clearing one, is something QuestShelf does by itself when it
                // places a file; the sheet does not have to ask, and asking changes nothing.
                val verb = arguments.firstOrNull()?.lowercase()
                if (verb == "mkdir" || verb == "rm") ignored += "shell $verb" else {
                    return ReleaseInstructions.Refused(doesNotKnow(command + " " + arguments.firstOrNull().orEmpty()))
                }
            }

            "push" -> {
                if (arguments.size != 2) {
                    return ReleaseInstructions.Refused(
                        "The release's install list asks to copy something in a way QuestShelf does not read. " +
                            "Nothing was changed.",
                    )
                }
                val local = arguments[0]
                val remote = arguments[1].trimEnd('/')
                when {
                    remote.lowercase().startsWith("/sdcard/android/data/") -> {
                        return ReleaseInstructions.Refused(
                            "This release brings its own save data in Android/data, which QuestShelf cannot put " +
                                "in place. Nothing was changed.",
                        )
                    }

                    !remote.startsWith(obbRoot, ignoreCase = true) -> {
                        return ReleaseInstructions.Refused(
                            "This release's install list wants files somewhere QuestShelf does not write " +
                                "($remote). Nothing was changed.",
                        )
                    }

                    else -> {
                        val name = remote.removePrefix(obbRoot).trimStart('/').ifBlank { local.substringAfterLast('/') }
                        if (!SafePaths.isSingleSegment(name)) {
                            return ReleaseInstructions.Refused(
                                "This release keeps game data in folders inside the game's own folder, which " +
                                    "QuestShelf cannot place. Nothing was changed.",
                            )
                        }
                        val previous = data.entries.firstOrNull { it.value == name }?.key
                        if (previous != null && previous != local) {
                            return ReleaseInstructions.Refused(
                                "This release has two game-data files with the same name ($name). Nothing was changed.",
                            )
                        }
                        data[local] = name
                    }
                }
            }

            "install" -> {
                val file = arguments.filterNot { it.startsWith("-") }
                if (file.size != 1 || !file.first().lowercase().endsWith(".apk")) {
                    return ReleaseInstructions.Refused(
                        "The release's install list asks to install something QuestShelf cannot read. " +
                            "Nothing was changed.",
                    )
                }
                if (apk != null) {
                    return ReleaseInstructions.Refused(
                        "This release's install list installs two apps, which QuestShelf cannot do in one job. " +
                            "Nothing was changed.",
                    )
                }
                apk = file.first()
            }

            else -> return ReleaseInstructions.Refused(doesNotKnow(command))
        }
    }
    return ReleaseInstructions.Planned(apk, data, ignored.distinct())
}

/**
 * The same [ReleaseLayout] the plain releases get, worked out from the release's install list instead
 * of from the usual names.
 *
 * This is where the two worlds meet: the sheet may name files with folders in front of them, and the
 * archive may hold them with a wrapper folder around everything, so a named file is matched by its
 * last part when it does not match as written. Anything the sheet asks for that the archive does not
 * hold is turned down — a half-understood release must not be half-installed.
 */
fun releaseLayoutFromInstructions(
    entries: List<String>,
    packageName: String,
    text: String,
): ReleaseLayout {
    val names = entries.map { it.replace('\\', '/').trimStart('/') }.filter { it.isNotBlank() }
    nestedArchive(names)?.let { return ReleaseLayout.Refused(it) }
    val folded = FoldedNames(names)
    return when (val instructions = releaseInstructions(text, packageName)) {
        is ReleaseInstructions.Refused -> ReleaseLayout.Refused(instructions.reason)
        is ReleaseInstructions.Planned -> {
            val apk = when {
                instructions.apk == null -> null
                else -> folded.find(instructions.apk) ?: return ReleaseLayout.Refused(
                    "The release's install list names an app that the archive does not hold, or holds more " +
                        "than once. Nothing was changed.",
                )
            }
            val data = mutableMapOf<String, String>()
            for ((local, name) in instructions.data) {
                val entry = folded.find(local) ?: return ReleaseLayout.Refused(
                    "The release's install list names a file that the archive does not hold, or holds more " +
                            "than once ($local). Nothing was changed.",
                )
                if (entry == apk) {
                    return ReleaseLayout.Refused(
                        "The release's install list wants one file as both the app and its data. Nothing was changed.",
                    )
                }
                val previous = data.entries.firstOrNull { it.value == name }?.key
                if (previous != null && previous != entry) {
                    return ReleaseLayout.Refused(
                        "This release has two game-data files with the same name ($name). Nothing was changed.",
                    )
                }
                data[entry] = name
            }
            // A sheet that installs no app is a data-only release: apk stays null, and the job says so.
            ReleaseLayout.Planned(apk = apk, obb = data, skipped = names.filter { it != apk && it !in data })
        }
    }
}

/** The reason text for a command QuestShelf has no answer for. The command word, never the whole line. */
private fun doesNotKnow(command: String): String =
    "This release's install list asks for something QuestShelf cannot do ($command). Nothing was changed."

/**
 * Entry names that can be looked up the way an install list writes them: as written, with any single
 * wrapper folder removed, or by their last part. The first that matches wins, and only when exactly
 * one entry would match by last part — a name found twice is not a name to guess at.
 */
private class FoldedNames(private val names: List<String>) {
    private val wrapper = names.map { it.substringBefore('/', "").ifBlank { null } }.distinct().singleOrNull()
        ?.takeIf { prefix -> names.all { it.contains('/') && it.startsWith("$prefix/") } }

    fun find(requested: String): String? {
        val wanted = requested.replace('\\', '/').trimStart('/').removePrefix("./")
        names.firstOrNull { it.equals(wanted, ignoreCase = true) }?.let { return it }
        // Then the same name without the release's own folder - but the answer is always the entry as
        // the archive really holds it, because that is the name the caller has to read it by.
        if (wrapper != null) {
            names.firstOrNull { it.removePrefix("$wrapper/").equals(wanted, ignoreCase = true) }?.let { return it }
        }
        val tail = wanted.substringAfterLast('/')
        val matches = names.filter { it.substringAfterLast('/').equals(tail, ignoreCase = true) }
        return matches.singleOrNull()
    }
}

private const val ADB_PREFIX = "adb"

/**
 * Splits one command line into words, honouring double quotes so a path with a space in it stays one
 * word. An unbalanced quote is not a command line: the caller's checks then refuse the sheet.
 */
internal fun String.splitCommand(): List<String> {
    val words = mutableListOf<String>()
    val current = StringBuilder()
    var quoted = false
    var any = false
    for (character in this) {
        when (character) {
            '"' -> {
                quoted = !quoted
                any = true
            }

            ' ' -> if (quoted) current.append(character) else if (any) {
                words += current.toString()
                current.setLength(0)
                any = false
            }

            else -> {
                current.append(character)
                any = true
            }
        }
    }
    if (quoted) return emptyList()
    if (any) words += current.toString()
    return words
}

/**
 * The layout of a release, from whichever rule applies: when the release carries an install list its
 * [instructions] are read, and otherwise the usual names are. A release whose sheet exists but was not
 * read is turned down by the name rule rather than guessed at, so a caller that has not opened the
 * sheet yet cannot install the release by accident.
 */
fun releaseLayout(entries: List<String>, packageName: String, instructions: String?): ReleaseLayout =
    if (instructions.isNullOrBlank()) releaseLayout(entries, packageName)
    else releaseLayoutFromInstructions(entries, packageName, instructions)
