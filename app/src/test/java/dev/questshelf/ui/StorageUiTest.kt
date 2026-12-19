package dev.questshelf.ui

import android.app.Application
import android.content.ComponentName
import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasAnySibling
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import dev.questshelf.NoticeKind
import dev.questshelf.archive.ArchiveProgress
import dev.questshelf.archive.ArchiveWork
import dev.questshelf.archive.ArchivedApp
import dev.questshelf.archive.Check
import dev.questshelf.data.AssetCatalogSource
import dev.questshelf.data.CatalogState
import dev.questshelf.data.Game
import dev.questshelf.install.InstallResult
import dev.questshelf.install.InstalledApp
import dev.questshelf.install.LedgerSource
import dev.questshelf.screenshots.FakeServices
import dev.questshelf.storage.AppSize
import dev.questshelf.storage.DownloadFolder
import dev.questshelf.storage.StorageSnapshot
import dev.questshelf.tasks.FinishStep
import dev.questshelf.tasks.GameTask
import dev.questshelf.tasks.JobKind
import dev.questshelf.tasks.TaskState
import dev.questshelf.tasks.DeleteRefusal
import dev.questshelf.tasks.deleteRefusedReason
import dev.questshelf.tasks.deleteRefusedText
import kotlinx.coroutines.flow.MutableStateFlow
import java.io.IOException
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.RuleChain
import org.junit.rules.TestWatcher
import org.junit.runner.Description
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * The Storage page as the user meets it, rendered with [FakeServices]: what a download folder whose
 * task is working offers, what its confirmation says, what the page claims before it knows, how an
 * uninstall and an archive's outcome are shown.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w1280dp-h800dp-land-hdpi", application = Application::class)
class StorageUiTest {

    private val composeRule = createAndroidComposeRule<ComponentActivity>()

    private val registerHostActivity = object : TestWatcher() {
        override fun starting(description: Description) {
            val app = RuntimeEnvironment.getApplication()
            shadowOf(app.packageManager).addActivityIfNotPresent(ComponentName(app, ComponentActivity::class.java))
        }
    }

    @get:Rule
    val rules: RuleChain = RuleChain.outerRule(registerHostActivity).around(composeRule)

    private var services: FakeServices? = null

    @After
    fun tearDown() {
        services?.close()
    }

    private val mb = 1024L * 1024

    // ---- a download folder whose task is working (F16) ----

    @Test
    fun aFolderWhoseTaskIsMovingGameDataOffersNoDeleteAndSaysItIsInUse() {
        val gallery = gallery()
        val world = world(tasks = mapOf(gallery.id to GameTask(gallery, TaskState.PlacingData(1, 1, 40 * mb, 100 * mb))))
        show(world)
        openStorage()
        scrollTo("Fossify Gallery")
        assertEquals("a Delete on a folder that is being installed", 0, count(deleteButtonOf("Fossify Gallery")))
        assertTrue(exists(IN_USE_BY_INSTALL))
    }

    @Test
    fun aFolderWhoseTaskWaitsInTheSystemPromptOffersNoDelete() {
        val gallery = gallery()
        val world = world(tasks = emptyMap())
        show(world)
        openStorage()
        for (state in listOf(TaskState.Installing, TaskState.HandingOver(1, 1), TaskState.Finishing(FinishStep.CleaningUp))) {
            world.setTasks(mapOf(gallery.id to GameTask(gallery, state)))
            composeRule.waitForIdle()
            scrollTo("Fossify Gallery")
            assertEquals("a Delete while $state", 0, count(deleteButtonOf("Fossify Gallery")))
            assertTrue("no busy mark while $state", exists(IN_USE_BY_INSTALL))
        }
    }

    @Test
    fun aFolderWhoseTaskIsPausingOffersNoDeleteUntilItHasStopped() {
        val gallery = gallery()
        val world = world(
            tasks = mapOf(gallery.id to GameTask(gallery, TaskState.Downloading(10 * mb, 100 * mb, mb), stopping = true)),
        )
        show(world)
        openStorage()
        scrollTo("Fossify Gallery")
        assertEquals(0, count(deleteButtonOf("Fossify Gallery")))
    }

    @Test
    fun deletingTheFolderOfARunningDownloadAsksLikeTheGamePageAndOffersPause() {
        val gallery = gallery()
        val state = TaskState.Downloading(15 * mb, 100 * mb, mb)
        val world = world(tasks = mapOf(gallery.id to GameTask(gallery, state)))
        show(world)
        openStorage()
        clickDelete("Fossify Gallery")

        assertTrue(inDialog("Delete the download of Fossify Gallery?"))
        assertTrue(inDialog(deleteDownloadText(downloadedBytes(state), canPause = true, isUpdate = false)))
        assertTrue(world.calls.none { it.startsWith("deleteDownloadFolder") || it.startsWith("cancel(") })

        composeRule.onNode(hasText("Pause instead") and hasAnyAncestor(isDialog())).performClick()
        composeRule.waitForIdle()
        assertTrue(world.calls.contains("pause(fossify-gallery)"))
        assertTrue(world.calls.none { it.startsWith("deleteDownloadFolder") || it.startsWith("cancel(") })

        clickDelete("Fossify Gallery")
        composeRule.onNode(hasText("Delete download") and hasAnyAncestor(isDialog()) and hasClickAction()).performClick()
        composeRule.waitUntil(5_000) { world.calls.contains("deleteDownloadFolder(fossify-gallery)") }
    }

    @Test
    fun deletingTheFolderOfAnUnfinishedUpdateSaysItsPlacedGameDataGoesToo() {
        val gallery = gallery()
        val state = TaskState.Paused(15 * mb, 100 * mb)
        val world = world(tasks = mapOf(gallery.id to GameTask(gallery, state, job = JobKind.Update)))
        show(world)
        openStorage()
        clickDelete("Fossify Gallery")
        assertTrue(inDialog(deleteDownloadText(downloadedBytes(state), canPause = false, isUpdate = true)))
        // Nothing to pause: it is paused already.
        assertEquals(0, count(hasText("Pause instead") and hasAnyAncestor(isDialog())))
    }

    @Test
    fun aDeleteDialogOpenedEarlierClosesWhenTheTaskCanNoLongerBeStopped() {
        val gallery = gallery()
        val world = world(tasks = mapOf(gallery.id to GameTask(gallery, TaskState.Downloading(15 * mb, 100 * mb, mb))))
        show(world)
        openStorage()
        clickDelete("Fossify Gallery")
        assertTrue(inDialog("Delete the download of Fossify Gallery?"))

        world.setTasks(mapOf(gallery.id to GameTask(gallery, TaskState.PlacingData(1, 1, 0, 100 * mb))))
        composeRule.waitForIdle()
        assertFalse("the dialog stayed open", inDialog("Delete the download of Fossify Gallery?"))
        assertTrue(world.calls.none { it.startsWith("deleteDownloadFolder") || it.startsWith("cancel(") })
        // The user is told why the dialog went away.
        val notice = world.notices.pending.value.single()
        assertTrue(notice.message, notice.message.contains("Fossify Gallery"))
        assertTrue(notice.message, notice.message.contains("Nothing was deleted"))
    }

    @Test
    fun aDeleteThePageOfferedButTheTaskManagerRefusedSaysNothingWasDeletedAndWhy() {
        // The page offers Delete for a running download; by the time it is confirmed the job is past its
        // point of no return (no APK to install, its game data is about to be placed), which only the task
        // manager knows. It refuses by throwing; the page must not say anything was deleted.
        val gallery = gallery()
        val reason = deleteRefusedReason(DeleteRefusal.Installing)
        val world = world(
            tasks = mapOf(gallery.id to GameTask(gallery, TaskState.Downloading(100 * mb, 100 * mb, 0))),
            deleteDownloadFailure = IOException(reason),
        )
        show(world)
        openStorage()
        clickDelete("Fossify Gallery")
        composeRule.onNode(hasText("Delete download") and hasAnyAncestor(isDialog()) and hasClickAction()).performClick()
        composeRule.waitUntil(5_000) { world.notices.pending.value.isNotEmpty() }
        composeRule.waitForIdle()

        assertTrue(world.calls.contains("deleteDownloadFolder(fossify-gallery)"))
        val notices = world.notices.pending.value
        assertEquals(notices.toString(), 1, notices.size)
        assertEquals(NoticeKind.Problem, notices.single().kind)
        // The same sentence the page uses when it refuses itself.
        assertEquals(deleteRefusedText("Fossify Gallery", DeleteRefusal.Installing), notices.single().message)
        assertTrue(notices.single().message.contains("Nothing was deleted."))
        assertFalse(notices.single().message, notices.single().message.contains("freed"))
        assertTrue(notices.none { it.kind == NoticeKind.Success })
    }

    @Test
    fun deletingAFolderWithoutATaskAsksAndThenSaysWhatWasFreedPlainly() {
        val world = world(tasks = emptyMap())
        show(world)
        openStorage()
        clickDelete("old-game")
        assertTrue(inDialog("Delete the download of old-game?"))
        composeRule.onNode(
            (hasText("Delete download") or hasText("Delete")) and hasAnyAncestor(isDialog()) and hasClickAction(),
        ).performClick()
        composeRule.waitUntil(5_000) { world.notices.pending.value.isNotEmpty() }

        assertTrue(world.calls.contains("deleteDownloadFolder(old-game)"))
        val notice = world.notices.pending.value.single()
        assertEquals(NoticeKind.Success, notice.kind)
        // A delete is never joked about (rule 18).
        assertNull(notice.cheer)
    }

    // ---- what the page claims before it knows ----

    @Test
    fun afterAFailedScanThePageDoesNotClaimThereIsNothingToCleanUp() {
        show(world(tasks = emptyMap(), downloads = emptyList(), ledgerSource = LedgerSource.ScanFailed))
        openStorage()
        assertFalse(exists("No unfinished downloads or leftover game data"))
    }

    @Test
    fun beforeTheFirstScanThePageDoesNotClaimThereIsNothingToCleanUp() {
        show(world(tasks = emptyMap(), downloads = emptyList(), ledgerSource = LedgerSource.Saved))
        openStorage()
        assertFalse(exists("No unfinished downloads or leftover game data"))
    }

    @Test
    fun whileStorageIsMeasuredThePageDoesNotClaimThereIsNothingToCleanUp() {
        // The installed list is fresh, but the measurement that looks for leftovers has not finished.
        show(world(tasks = emptyMap(), downloads = emptyList(), measuring = true))
        openStorage()
        assertFalse(exists("No unfinished downloads or leftover game data"))
        assertTrue(exists("No unfinished downloads."))
    }

    @Test
    fun aMeasurementMadeWithoutTheInstalledListDoesNotClaimThereIsNothingToCleanUp() {
        // The snapshot was measured before the installed list of this run was there, and leftovers
        // are only looked for with that list (the snapshot says so; its app sizes do not matter).
        show(world(tasks = emptyMap(), downloads = emptyList(), sized = false, lookedFor = false))
        openStorage()
        assertFalse(exists("No unfinished downloads or leftover game data"))
        assertTrue(exists("Leftover game data is not listed yet"))
    }

    @Test
    fun aMeasurementWithoutTheListDoesNotClaimItEvenWithAppSizes() {
        show(world(tasks = emptyMap(), downloads = emptyList(), sized = true, lookedFor = false))
        openStorage()
        assertFalse(exists("No unfinished downloads or leftover game data"))
    }

    @Test
    fun aMeasurementWithAListOfOnlySystemAppsSaysThereIsNothingToCleanUp() {
        // A fresh scan that lists only system apps: no app sizes at all, yet leftovers were looked for.
        show(world(tasks = emptyMap(), downloads = emptyList(), sized = false, systemAppsOnly = true))
        openStorage()
        assertTrue(exists("No unfinished downloads or leftover game data to clean up."))
    }

    @Test
    fun afterAMeasurementWithTheInstalledListThePageSaysThereIsNothingToCleanUp() {
        show(world(tasks = emptyMap(), downloads = emptyList()))
        openStorage()
        assertTrue(exists("No unfinished downloads or leftover game data to clean up."))
    }

    @Test
    fun afterAFailedScanASizeIsNotSaidToComeWhenTheScanFinishes() {
        val world = world(tasks = emptyMap(), ledgerSource = LedgerSource.ScanFailed, sized = false)
        show(world)
        openStorage()
        scrollTo("Echo Caverns")
        assertFalse(exists("measured once the scan finishes"))
    }

    // ---- uninstalling one app (F30, the Storage half) ----

    @Test
    fun uninstallingOneAppMarksItsRowAndConfirmsWithANotice() {
        val release = CountDownLatch(1)
        val world = world(
            tasks = emptyMap(),
            uninstall = {
                release.await(5, TimeUnit.SECONDS)
                InstallResult.Success
            },
        )
        show(world)
        openStorage()
        scrollTo("Echo Caverns")
        composeRule.onNode(hasText("Uninstall") and hasClickAction() and rowOf("Echo Caverns")).performClick()
        composeRule.waitForIdle()
        composeRule.onNode(hasText("Uninstall") and hasAnyAncestor(isDialog()) and hasClickAction()).performClick()
        composeRule.waitUntil(5_000) { world.calls.contains("uninstall(com.deepwell.echocaverns)") }
        composeRule.waitForIdle()

        // While the system prompt is up, the row says so and offers nothing more.
        assertTrue(exists("Uninstalling"))
        assertEquals(0, count(hasText("Uninstall") and hasClickAction() and rowOf("Echo Caverns")))
        assertEquals(0, count(hasText("Archive") and hasClickAction() and rowOf("Echo Caverns")))

        release.countDown()
        composeRule.waitUntil(5_000) { world.notices.pending.value.isNotEmpty() }
        val notice = world.notices.pending.value.single()
        assertEquals(NoticeKind.Info, notice.kind)
        assertNull(notice.cheer)
        assertTrue(notice.message, notice.message.contains("Echo Caverns"))
        assertTrue(notice.message, notice.message.contains("uninstalled"))
    }

    // ---- archive mode on the page ----

    @Test
    fun anArchiveStepsBarCountsOnlyTheStepsThatAreDone() {
        val record = ArchivedApp(
            packageName = "com.lumenstudio.puzzlerift", label = "Puzzle Rift", versionCode = 7, archivedAt = 0,
            finished = true, keptConfirmed = true, dataFolderBefore = Check.Yes, dataFolder = Check.Yes,
        )
        val world = world(
            tasks = emptyMap(),
            archived = listOf(record),
            archiveProgress = mapOf(record.packageName to ArchiveProgress(ArchiveWork.DeletingKept, "Puzzle Rift", 1, 4)),
        )
        show(world)
        openStorage()
        scrollTo("Puzzle Rift")
        // The page's own bar (the rail's activity indicator is not the Storage page's).
        val bars = composeRule.onAllNodes(
            SemanticsMatcher.keyIsDefined(SemanticsProperties.ProgressBarRangeInfo) and hasAnyAncestor(hasScrollAction()) and
                !hasAnyAncestor(hasTestTag("activity-indicator")),
            useUnmergedTree = true,
        ).fetchSemanticsNodes().filter { it.boundsInRoot.width > 10 * it.boundsInRoot.height } // a bar, not the row's spinner
        assertEquals(bars.map { it.config[SemanticsProperties.ProgressBarRangeInfo] }.toString(), 1, bars.size)
        // Step 1 of 4 has started, not finished.
        assertEquals(0f, bars.single().config[SemanticsProperties.ProgressBarRangeInfo].current, 0.001f)
    }

    @Test
    fun aFailedRestoresActionsSitUnderItsStatusNotWhereDeleteKeptDataSits() {
        val gallery = gallery()
        val record = ArchivedApp(
            packageName = gallery.packageName, label = "Fossify Gallery", versionCode = 1, archivedAt = 0,
            finished = true, keptConfirmed = true, dataFolderBefore = Check.Yes, dataFolder = Check.Yes,
        )
        val world = world(
            tasks = mapOf(gallery.id to GameTask(gallery, TaskState.Failed("The download kept failing"), job = JobKind.Restore)),
            archived = listOf(record),
            downloads = emptyList(),
        )
        show(world)
        openStorage()
        scrollTo("The download kept failing")
        val status = composeRule.onNode(hasTestTag("task-progress")).fetchSemanticsNode().boundsInRoot
        val delete = composeRule.onNode(hasText("Delete download") and hasClickAction()).fetchSemanticsNode().boundsInRoot
        assertTrue("Delete download $delete is not under the status $status", delete.top >= status.bottom)
    }

    // ---- helpers ----

    /** A row (a node next to the one holding [label]). */
    private fun rowOf(label: String): SemanticsMatcher = hasAnySibling(hasText(label) or hasAnyDescendant(hasText(label)))

    private fun deleteButtonOf(label: String) = hasText("Delete") and hasClickAction() and rowOf(label)

    private fun clickDelete(label: String) {
        composeRule.onNode(hasScrollAction()).performScrollToNode(deleteButtonOf(label))
        composeRule.onNode(deleteButtonOf(label)).performClick()
        composeRule.waitForIdle()
    }

    private fun scrollTo(text: String) {
        composeRule.onNode(hasScrollAction()).performScrollToNode(hasText(text, substring = true))
        composeRule.waitForIdle()
    }

    private fun count(matcher: SemanticsMatcher) = composeRule.onAllNodes(matcher).fetchSemanticsNodes().size
    private fun exists(text: String) = count(hasText(text, substring = true)) > 0
    private fun inDialog(text: String) = count(hasText(text, substring = true) and hasAnyAncestor(isDialog())) > 0

    private fun show(world: FakeServices) {
        services = world
        composeRule.setContent {
            QuestShelfTheme {
                CompositionLocalProvider(
                    LocalContainer provides world,
                    LocalStillMotion provides true,
                ) { AppRoot() }
            }
        }
        composeRule.waitForIdle()
    }

    private fun openStorage() {
        composeRule.onNodeWithTag("rail-Storage").performClick()
        composeRule.waitForIdle()
    }

    @Suppress("UNCHECKED_CAST")
    private fun FakeServices.setTasks(tasks: Map<String, GameTask>) {
        (this.tasks.tasks as MutableStateFlow<Map<String, GameTask>>).value = tasks
    }

    private val catalog: CatalogState by lazy {
        val source = AssetCatalogSource(RuntimeEnvironment.getApplication(), "demo_catalog.json")
        CatalogState(catalog = runBlocking { source.load() }, sourceLabel = source.label)
    }

    private fun gallery(): Game = catalog.catalog!!.games.first { it.id == "fossify-gallery" }

    private fun world(
        tasks: Map<String, GameTask>,
        downloads: List<DownloadFolder> = listOf(DownloadFolder("fossify-gallery", 40 * mb), DownloadFolder("old-game", 300 * mb)),
        ledgerSource: LedgerSource = LedgerSource.Fresh,
        sized: Boolean = true,
        /** The measurement shown looked for leftover game data with a fresh installed list. */
        lookedFor: Boolean = true,
        /** The fresh scan lists only system apps: no user app, so no app sizes. */
        systemAppsOnly: Boolean = false,
        uninstall: (String) -> InstallResult = { InstallResult.Cancelled },
        archived: List<ArchivedApp> = emptyList(),
        archiveProgress: Map<String, ArchiveProgress> = emptyMap(),
        deleteDownloadFailure: Exception? = null,
        measuring: Boolean = false,
    ): FakeServices {
        val apps = if (systemAppsOnly) {
            emptyList()
        } else {
            listOf(
                InstalledApp("com.deepwell.echocaverns", "Echo Caverns", "1.0", 1),
                InstalledApp("com.tinyplanet.orbitgolf", "Orbit Golf", "1.0", 1),
            )
        }
        return FakeServices(
            catalog = catalog,
            versions = if (systemAppsOnly) mapOf("android" to 34L) else apps.associate { it.packageName to it.versionCode },
            apps = apps,
            tasks = tasks,
            snapshot = StorageSnapshot(
                totalBytes = 100_000 * mb,
                freeBytes = 60_000 * mb,
                appSizes = if (sized) apps.associate { it.packageName to AppSize(400 * mb, 0, 0, exact = true) } else emptyMap(),
                downloads = downloads,
                leftovers = emptyList(),
                exactSizes = true,
                leftoversLookedFor = lookedFor,
            ),
            ledgerSource = ledgerSource,
            uninstallResult = uninstall,
            archived = archived,
            archiveProgress = archiveProgress,
            deleteDownloadFailure = deleteDownloadFailure,
            measuring = measuring,
        )
    }

    private companion object {
        /** What a folder whose task is installing says instead of offering Delete. */
        const val IN_USE_BY_INSTALL = "In use by the install"
    }
}
