package dev.questshelf.tasks

import dev.questshelf.install.InstallResult
import dev.questshelf.update.InstalledNow
import dev.questshelf.update.olderVersionText

/**
 * What the task knew when the system refused an install: the installed version (null if not
 * installed), the version being installed (the APK's own if it was read, else the catalog's; null
 * if neither is known), and the version an archive record kept saves for (null if not archived).
 */
data class InstallFacts(
    val installedVersion: Long? = null,
    val newVersion: Long? = null,
    val archivedVersion: Long? = null,
)

/**
 * What a task says when installing [title] failed.
 *
 * Normally the system's own message (`installStatusMessage`). Three cases get their own words,
 * and none of them suggests uninstalling, because for an installed or archived game that is the
 * one action that deletes the saves:
 * - The package is archived (uninstalled with its data kept) and the system refused a conflict or a
 *   downgrade: Android only brings kept saves back for the same or a newer version from the same
 *   publisher; deleting the kept data is what clears the way, at the cost of the saves.
 * - It is installed and the refusal is a downgrade (which Android reports as "invalid", not as a
 *   conflict): said as a downgrade.
 * - It is installed and the system reported a conflict: a different publisher's signature.
 */
fun installFailureMessage(failure: InstallResult.Failure, title: String, facts: InstallFacts = InstallFacts()): String {
    val because = failure.detail?.takeIf { it.isNotBlank() }?.let { " (the system said: $it)" }.orEmpty()
    val refusal = failure.isConflict || failure.isInvalid
    val saysDowngrade = refusal && failure.detail.orEmpty().contains("VERSION_DOWNGRADE", ignoreCase = true)

    val archived = facts.archivedVersion
    if (archived != null && (failure.isConflict || saysDowngrade || (refusal && isOlder(facts.newVersion, archived)))) {
        return "This version of $title does not fit the saves kept from the archived one$because. Android only " +
            "brings kept saves back for the same or a newer version from the same publisher. To install this " +
            "version anyway, use Delete kept data on the Storage page first; that deletes the saves for good."
    }
    val installed = facts.installedVersion ?: return failure.message
    val newVersion = facts.newVersion
    if (refusal && newVersion != null && isOlder(newVersion, installed)) {
        return olderVersionText(title, newVersion, installed) + because
    }
    if (saysDowngrade) {
        return "Android did not install this version of $title because it is older than the one installed, and " +
            "Android does not install an older version over a newer one. The installed game and its saves are " +
            "untouched.$because"
    }
    if (failure.isConflict) {
        // Not "nothing was changed": game data for the update may already be in place next to the old.
        return "Android refused this version of $title because it does not fit the installed copy, most likely " +
            "because it is signed by a different publisher$because. The installed game and its saves are untouched. " +
            "The only way to install this file would be to remove the installed game first, which deletes its saves."
    }
    return failure.message
}

/**
 * True if Android refused the file for a reason that the same file meets again: it does not fit
 * the installed copy (a conflict, which is how a different publisher's signature is reported) or
 * it is older than what is installed (a downgrade). Other failures (storage, a damaged session,
 * the system blocking installs for a while) may go away on a retry.
 */
fun isRefusedForGood(failure: InstallResult.Failure, facts: InstallFacts = InstallFacts()): Boolean {
    val refusal = failure.isConflict || failure.isInvalid
    val downgrade = refusal && (
        failure.detail.orEmpty().contains("VERSION_DOWNGRADE", ignoreCase = true) ||
            (facts.installedVersion != null && isOlder(facts.newVersion, facts.installedVersion))
        )
    return failure.isConflict || downgrade
}

private fun isOlder(newVersion: Long?, than: Long): Boolean = newVersion != null && newVersion in 1 until than

/**
 * What a job says when what is installed of [title] changed between deciding what to do
 * ([before]) and installing ([now]), for example while it waited for another game's install: it
 * stopped before placing, installing or removing anything. Never suggests uninstalling.
 */
fun installedChangedText(title: String, before: InstalledNow, now: InstalledNow): String {
    fun what(state: InstalledNow) = when (state) {
        is InstalledNow.Version -> "build ${state.code}"
        InstalledNow.NotInstalled -> "not installed"
        InstalledNow.Unknown -> "not known"
    }
    val untouched = if (before is InstalledNow.Version || now is InstalledNow.Version) {
        " The installed game and its saves are untouched."
    } else {
        ""
    }
    return "$title changed on the headset while QuestShelf waited to install it, so nothing was installed or changed. " +
        "It was ${what(before)} when QuestShelf decided what to do, and it is ${what(now)} now.$untouched Press Try " +
        "again to start from what is installed now."
}
