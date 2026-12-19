package dev.questshelf.ui

import dev.questshelf.NoticeKind
import dev.questshelf.archive.ArchiveResult
import dev.questshelf.install.LedgerSource
import dev.questshelf.tasks.DeleteRefusal
import dev.questshelf.tasks.GameTask
import dev.questshelf.tasks.JobKind
import dev.questshelf.tasks.TaskState
import dev.questshelf.tasks.deleteRefusal
import dev.questshelf.tasks.deleteRefusedText

/*
 * What the Storage page decides and says about its rows and outcomes. Pure, so each rule is tested
 * (StorageTextTest), and so the page never offers a delete it should not, or says something it does
 * not know. A task's own state is worded by ui/TaskText.kt; an archived game's record by
 * archive/ArchiveText.kt.
 */

/**
 * The kind of notice for how an archive or "Delete kept data" ended: a success looks like one,
 * anything that did not go as asked is a problem. Never a playful line either way (rule 18), so no
 * cheer goes with it.
 */
internal fun archiveNoticeKind(result: ArchiveResult): NoticeKind = when (result) {
    is ArchiveResult.Archived, is ArchiveResult.KeptDataDeleted -> NoticeKind.Success
    // Removed but not checked, removed with its data folder gone, removed without its data, deleted only
    // in part, or failed: the user has to know.
    is ArchiveResult.Unverified, is ArchiveResult.ArchivedDataFolderGone, is ArchiveResult.NotKept,
    is ArchiveResult.KeptDataPartlyDeleted, is ArchiveResult.Failed -> NoticeKind.Problem
    // Nothing was done although the user asked for it; the message says why and, mostly, what to do.
    is ArchiveResult.Refused -> NoticeKind.Problem
}

/**
 * What the Storage page offers for one download folder, decided from the task that downloads into
 * it (if any). The same rule as a game's own buttons and the task manager ([deleteRefusal]): no
 * Delete while the install is under way; also none while the task is stopping; "Pause instead"
 * while it can be paused. The task manager still decides when Delete is confirmed: if it refuses,
 * the page says so with its reason, and that nothing was deleted.
 */
internal data class FolderOffer(
    /** A few words on what the folder's task is doing (from `shortTaskLabel`); null when there is nothing to add. */
    val status: String?,
    /** The task is working on the folder right now: the row is marked busy. */
    val busy: Boolean,
    /** Delete is offered. */
    val canDelete: Boolean,
    /** Why Delete is not offered now, when it is not: a sentence for under the row's title. */
    val whyNoDelete: String?,
    /** The install is using the folder: an open delete confirmation is closed, it can no longer apply. */
    val inUseByInstall: Boolean,
    /** The confirmation offers "Pause instead" (the task's download can be paused). */
    val canPause: Boolean,
    /** The folder is an unfinished update's: the confirmation says the game data placed for it goes too. */
    val isUpdate: Boolean,
    /** Why the task manager would refuse a delete now ([deleteRefusal]); set exactly when [inUseByInstall]. */
    val refusal: DeleteRefusal? = null,
)

/** What the Storage page offers for a download folder whose task is [task] (null: no task). */
internal fun folderOffer(task: GameTask?): FolderOffer {
    val state = task?.state
    // No task, or one that finished (its own clean-up deletes the folder): a plain delete.
    if (task == null || state == null || state == TaskState.Done) {
        return FolderOffer(null, busy = false, canDelete = true, whyNoDelete = null, inUseByInstall = false, canPause = false, isUpdate = false)
    }
    // A failure is told on the Downloads page and the game's page, with its reason.
    val status = if (state is TaskState.Failed) null else shortTaskLabel(state)
    val isUpdate = task.job == JobKind.Update
    // The system prompt or the steps around it: deleting now could leave a game without its data.
    val refusal = deleteRefusal(state, committed = false)
    return when {
        refusal != null ->
            FolderOffer(status, busy = true, canDelete = false, whyNoDelete = FOLDER_IN_USE_BY_INSTALL, inUseByInstall = true, canPause = false, isUpdate = isUpdate, refusal = refusal)
        task.stopping ->
            FolderOffer(status, busy = true, canDelete = false, whyNoDelete = FOLDER_STOPPING, inUseByInstall = false, canPause = false, isUpdate = isUpdate)
        state.isBusy ->
            FolderOffer(status, busy = true, canDelete = true, whyNoDelete = null, inUseByInstall = false, canPause = true, isUpdate = isUpdate)
        else ->
            FolderOffer(status, busy = false, canDelete = true, whyNoDelete = null, inUseByInstall = false, canPause = false, isUpdate = isUpdate)
    }
}

/** Shown under a download folder that the install is using, instead of a Delete button. */
internal const val FOLDER_IN_USE_BY_INSTALL = "In use by the install, so it cannot be deleted now."

/** Shown under a download folder whose task is stopping. */
internal const val FOLDER_STOPPING = "Stopping. It can be deleted once it has stopped."

/**
 * Why the download of [title] was not deleted after all: [offer] no longer allows it. A refusal is
 * worded exactly as the task manager words its own ([deleteRefusedText]), so the page says the same
 * whichever of the two refused.
 */
internal fun folderNotDeletedText(title: String, offer: FolderOffer): String =
    offer.refusal?.let { deleteRefusedText(title, it) }
        ?: "Could not delete the download of $title: it is still stopping. Nothing was deleted. Try again in a moment."

/**
 * What an installed app's row says when its size is missing. Only says a size is coming when
 * something that brings it is running or about to run.
 */
internal fun missingSizeText(measuring: Boolean, scanning: Boolean, source: LedgerSource): String = when {
    // Sizes are measured for the apps of a scan of this run; a failed scan gives none.
    source == LedgerSource.ScanFailed && !scanning ->
        "Size not known: the list of installed apps could not be checked"
    scanning || source == LedgerSource.None || source == LedgerSource.Saved ->
        "Size not known yet: it is measured once the scan finishes"
    measuring -> "Size not known yet: measuring now"
    else -> "Size could not be measured"
}

/**
 * The line shown when the page lists no download and no leftover game data. Leftovers are only
 * looked for by a measurement made while the installed apps of this run's scan are known, so the
 * page says there are none only when [source] is fresh, no measurement is running ([measuring]),
 * and the one shown looked for leftovers with that list ([leftoversLookedFor]: the snapshot's own
 * `StorageSnapshot.leftoversLookedFor`, not inferred from its app sizes, which a scan listing only
 * system apps leaves empty). [mayJoke]: the playful line may follow (only when all is known).
 */
internal data class CleanupEmpty(val text: String, val mayJoke: Boolean)

internal fun cleanupEmpty(source: LedgerSource, measuring: Boolean, leftoversLookedFor: Boolean): CleanupEmpty = when (source) {
    LedgerSource.Fresh -> when {
        measuring -> CleanupEmpty("No unfinished downloads. Leftover game data is being looked for now.", mayJoke = false)
        leftoversLookedFor -> CleanupEmpty("No unfinished downloads or leftover game data to clean up.", mayJoke = true)
        else -> CleanupEmpty(
            "No unfinished downloads. Leftover game data is not listed yet: storage has not been measured with the " +
                "latest check of installed apps.",
            mayJoke = false,
        )
    }
    LedgerSource.None, LedgerSource.Saved -> CleanupEmpty(
        "No unfinished downloads. Leftover game data is looked for once the check of installed apps finishes.",
        mayJoke = false,
    )
    LedgerSource.ScanFailed -> CleanupEmpty(
        "No unfinished downloads. Leftover game data is not listed: the installed apps could not be checked " +
            "(the line at the top says why).",
        mayJoke = false,
    )
}

/** What an installed app's row shows instead of its buttons while it is uninstalled, and after. */
internal enum class UninstallMark(val label: String, val detail: String) {
    /** The system was asked; its prompt is up (or about to be). */
    Uninstalling("Uninstalling", "Confirm the uninstall in the system prompt"),

    /** Android said it is uninstalled; the list has not been scanned again yet. */
    Uninstalled("Uninstalled", "Updating the list of installed apps"),
}

/**
 * The notice after uninstalling [labels] worked (Android said so), on the Storage page and on a
 * game's page (one label). Plain: an uninstall is never joked about.
 */
internal fun uninstalledText(labels: List<String>): String = when (labels.size) {
    0 -> ""
    1 -> "${labels.single()} is uninstalled."
    else -> "${labels.size} apps are uninstalled: ${labels.dropLast(1).joinToString(", ")} and ${labels.last()}."
}
