package dev.questshelf.privileged

import dev.questshelf.data.PackageNames

/**
 * A command for the archive helper's shell. It runs with ADB-shell rights on the headset, so
 * the only way to make one is the factory functions below: each fills a fixed template with
 * arguments that were checked first. Package names must pass [PackageNames.isValid] (the same
 * rule as catalog entries), the user id must be a plain number, and the only paths ever
 * built are `/sdcard/Android/obb/<package>` and `/sdcard/Android/data/<package>`.
 *
 * Nothing typed by the user and nothing from a catalog can reach the shell any other way: the
 * constructor is private, and there is no factory that takes free text.
 */
class ShellCommand private constructor(
    /** The exact text sent to the shell. */
    val text: String,
) {
    override fun equals(other: Any?): Boolean = other is ShellCommand && other.text == text

    override fun hashCode(): Int = text.hashCode()

    override fun toString(): String = text

    /** The two shared-storage folders an app owns. */
    enum class SharedFolder(val parent: String) {
        Obb("/sdcard/Android/obb"),
        Data("/sdcard/Android/data"),
    }

    companion object {
        /**
         * Uninstalls [packageName] for user [userId] but keeps its data (`pm uninstall -k`), so a
         * later install of the same package finds its saves again.
         */
        fun uninstallKeepingData(packageName: String, userId: Int): ShellCommand =
            ShellCommand("pm uninstall -k --user ${user(userId)} ${pkg(packageName)}")

        /** Uninstalls [packageName] for user [userId] and deletes its data. */
        fun uninstallFully(packageName: String, userId: Int): ShellCommand =
            ShellCommand("pm uninstall --user ${user(userId)} ${pkg(packageName)}")

        /**
         * Lists packages of user [userId] whose name contains [packageName]; with
         * [includeUninstalled] also packages that were uninstalled with their data kept
         * (`pm list packages -u`). The filter is a substring match: read the answer with
         * [ShellAnswers.listsPackage].
         */
        fun listPackages(packageName: String, userId: Int, includeUninstalled: Boolean): ShellCommand {
            val flag = if (includeUninstalled) " -u" else ""
            return ShellCommand("pm list packages$flag --user ${user(userId)} ${pkg(packageName)}")
        }

        /** Asks whether the folder exists. Read the answer with [ShellAnswers.folderExists]. */
        fun folderExists(folder: SharedFolder, packageName: String): ShellCommand =
            ShellCommand("ls -d ${path(folder, packageName)}")

        /** Deletes the folder and everything in it. Succeeds (exit 0) also when it was not there. */
        fun removeFolder(folder: SharedFolder, packageName: String): ShellCommand =
            ShellCommand("rm -rf ${path(folder, packageName)}")

        /** Reports which user the shell runs as. Read the answer with [ShellAnswers.uid]. */
        fun identity(): ShellCommand = ShellCommand("id")

        /** `<parent>/<package>`, for [folder]. Only valid package names. */
        fun path(folder: SharedFolder, packageName: String): String = "${folder.parent}/${pkg(packageName)}"

        private fun pkg(packageName: String): String {
            require(PackageNames.isValid(packageName)) { "Not a valid package name" }
            return packageName
        }

        private fun user(userId: Int): String {
            require(userId >= 0) { "Not a valid user" }
            return userId.toString()
        }
    }
}

/** What a shell command printed (standard output and error together) and its exit status. */
data class ShellResult(val exitCode: Int, val output: String)

/**
 * Reading the answers of [ShellCommand]s. Every function is strict: output that does not look
 * like what the command prints when it works gives "no" or "unknown", never a guess that would
 * let an archive go further than it should.
 */
object ShellAnswers {

    /** The shell user's id on Android. Root would be 0; QuestShelf only accepts the shell. */
    const val SHELL_UID = 2000

    /** True only if the command finished with status 0 and printed a line that is exactly "Success". */
    fun succeeded(result: ShellResult): Boolean =
        result.exitCode == 0 && result.output.lines().any { it.trim() == "Success" }

    /**
     * Whether a [ShellCommand.listPackages] answer names exactly [packageName] (the filter
     * also matches longer names that contain it). Null (unknown) if the command failed or printed
     * anything that is not a `package:<name>` line.
     */
    fun listsPackage(result: ShellResult, packageName: String): Boolean? {
        if (result.exitCode != 0) return null
        val lines = result.output.lines().map { it.trim() }.filter { it.isNotEmpty() }
        if (lines.any { !it.startsWith("package:") }) return null
        return lines.any { it == "package:$packageName" }
    }

    /**
     * Whether a [ShellCommand.folderExists] answer says the folder is there: true if `ls`
     * succeeded and printed exactly [path]; false if it failed saying "No such file or
     * directory"; null (unknown) for anything else, for example "Permission denied".
     */
    fun folderExists(result: ShellResult, path: String): Boolean? {
        val lines = result.output.lines().map { it.trim() }.filter { it.isNotEmpty() }
        return when {
            result.exitCode == 0 && lines == listOf(path) -> true
            result.exitCode != 0 && lines.size == 1 && lines[0].endsWith("No such file or directory") -> false
            else -> null
        }
    }

    /** The uid in an `id` answer ("uid=2000(shell) gid=..."), or null if there is none. */
    fun uid(result: ShellResult): Int? {
        if (result.exitCode != 0) return null
        return UID.find(result.output.trim())?.groupValues?.get(1)?.toIntOrNull()
    }

    private val UID = Regex("^uid=(\\d+)\\b")
}
