package dev.questshelf.tasks

import dev.questshelf.install.InstallResult

/**
 * What a task says when installing [title] failed.
 *
 * Normally the system's own message. One case needs different words: the package is archived
 * (uninstalled with its data kept), so Android checks the new APK against the kept data and
 * refuses another signing key or an older version. The usual advice, "uninstall that one
 * first", cannot be followed because nothing is installed; deleting the kept data is what
 * clears the way, at the cost of the saves.
 */
fun installFailureMessage(failure: InstallResult.Failure, title: String, archived: Boolean): String {
    if (!archived || !failure.isConflict) return failure.message
    val because = failure.detail?.takeIf { it.isNotBlank() }?.let { " (the system said: $it)" }.orEmpty()
    return "This version of $title does not fit the saves kept from the archived one$because. Android only " +
        "brings kept saves back for the same or a newer version from the same publisher. To install this " +
        "version anyway, use Delete kept data on the Storage page first; that deletes the saves for good."
}
