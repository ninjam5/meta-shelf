package dev.questshelf.ui

import android.app.Application
import android.content.ComponentName
import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import dev.questshelf.Cheer
import dev.questshelf.NoticeAction
import dev.questshelf.NoticeKind
import dev.questshelf.archive.ArchivedApp
import dev.questshelf.archive.Check
import dev.questshelf.data.AssetCatalogSource
import dev.questshelf.data.CatalogState
import dev.questshelf.install.InstallResult
import dev.questshelf.screenshots.FakeServices
import dev.questshelf.screenshots.UpdatesWorld
import dev.questshelf.storage.DownloadFolder
import dev.questshelf.storage.StorageSnapshot
import dev.questshelf.tasks.FailureKind
import dev.questshelf.tasks.GameTask
import dev.questshelf.tasks.JobKind
import dev.questshelf.tasks.TaskState
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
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

/**
 * The task widgets, the rail and the notices say only what is so, the same way everywhere, and
 * stay plain where humour is not allowed. Real screens with [FakeServices].
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w1280dp-h800dp-land-hdpi", application = Application::class)
class TaskUiTest {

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

    /** The clock the screens read; tests move it. */
    @Volatile
    private var now = 1_000_000_000L

    private val mb = 1024L * 1024

    @After
    fun tearDown() {
        services?.close()
    }

    private fun show(world: FakeServices, quips: QuipConfig = QuipConfig()) {
        services = world
        composeRule.setContent {
            QuestShelfTheme {
                CompositionLocalProvider(
                    LocalContainer provides world,
                    LocalClock provides { now },
                    LocalStillMotion provides true,
                    LocalQuips provides quips,
                ) { AppRoot() }
            }
        }
        composeRule.waitForIdle()
    }

    private fun openTab(label: String) {
        composeRule.onNodeWithTag("rail-$label").performClick()
        composeRule.waitForIdle()
    }

    private fun count(matcher: SemanticsMatcher, unmerged: Boolean = false) =
        composeRule.onAllNodes(matcher, useUnmergedTree = unmerged).fetchSemanticsNodes().size

    private fun exists(text: String) = count(hasText(text, substring = true)) > 0
    private fun inDialog(text: String) = count(hasText(text, substring = true) and hasAnyAncestor(isDialog())) > 0
    private fun quips() = count(hasTestTag(QUIP_TAG), unmerged = true)

    /** The playful line on screen now (there must be exactly one). */
    private fun quipText(): String =
        composeRule.onNodeWithTag(QUIP_TAG, useUnmergedTree = true).fetchSemanticsNode()
            .config[SemanticsProperties.Text].joinToString()

    private fun description(tag: String): String =
        composeRule.onNodeWithTag(tag, useUnmergedTree = true).fetchSemanticsNode()
            .config[SemanticsProperties.ContentDescription].joinToString()

    /** Text inside a task's status block, in the unmerged tree (rows are clickable cards). */
    private fun inTaskStatus(text: String) =
        count(hasText(text) and hasAnyAncestor(hasTestTag("task-progress")), unmerged = true)

    private fun demo(): CatalogState {
        val source = AssetCatalogSource(RuntimeEnvironment.getApplication(), "demo_catalog.json")
        return CatalogState(catalog = runBlocking { source.load() }, sourceLabel = source.label)
    }

    private fun game(catalog: CatalogState, id: String) = catalog.catalog!!.games.first { it.id == id }

    @Suppress("UNCHECKED_CAST")
    private fun FakeServices.setTasks(tasks: Map<String, GameTask>) {
        (this.tasks.tasks as MutableStateFlow<Map<String, GameTask>>).value = tasks
        composeRule.waitForIdle()
    }

    // ---- L1: a stop that waits for Android's answer reads the same on every page ----

    @Test
    fun aStopWaitingForAndroidIsNotConfirmOnTheLibraryCardNorSortedFirstOnDownloads() {
        val catalog = demo()
        val gallery = game(catalog, "fossify-gallery")
        val notes = game(catalog, "fossify-notes")
        val world = FakeServices(
            catalog = catalog,
            tasks = mapOf(
                gallery.id to GameTask(gallery, TaskState.Downloading(10, 100, 1)),
                // Stop was pressed while the system prompt was up: QuestShelf waits for Android's answer.
                notes.id to GameTask(notes, TaskState.Installing, stopping = true),
            ),
        )
        show(world)

        // The Library card says what the indicator says, not "Confirm install".
        val notesCard = hasText("Fossify Notes") and hasClickAction() and hasAnyAncestor(hasScrollAction())
        // The grid of titles (the filter row scrolls too, but holds no game).
        composeRule.onNode(hasScrollAction() and hasAnyDescendant(hasText("Fossify", substring = true))).performScrollToNode(notesCard)
        assertEquals(0, count(notesCard and hasText("Confirm install")))
        assertEquals(1, count(notesCard and hasText("Waiting for Android's answer")))

        // On Downloads it is not sorted first as if it needed the user: both are working, so by title.
        openTab("Downloads")
        fun top(title: String) = composeRule.onNode(hasText(title) and hasClickAction() and hasAnyAncestor(hasScrollAction()))
            .fetchSemanticsNode().boundsInRoot.top
        assertTrue("the stopping task was sorted first", top("Fossify Gallery") < top("Fossify Notes"))
    }

    // ---- F5: "Installed" only while the installed list shows it ----

    @Test
    fun aFinishedTaskDoesNotSayInstalledOrUpdatedOnceTheGameIsGone() {
        val catalog = demo()
        val clock = game(catalog, "fossify-clock")
        val notes = game(catalog, "fossify-notes")
        val world = FakeServices(
            catalog = catalog,
            // Notes is installed, but at an older build than the update that finished.
            versions = mapOf(notes.packageName to 12L),
            tasks = mapOf(
                clock.id to GameTask(clock, TaskState.Done),
                notes.id to GameTask(notes, TaskState.Done, job = JobKind.Update),
            ),
        )
        show(world)
        openTab("Downloads")
        assertEquals(2, count(hasTestTag("task-progress"), unmerged = true))
        assertEquals(0, inTaskStatus("Installed"))
        assertEquals(0, count(hasText("Updated to", substring = true), unmerged = true))
    }

    @Test
    fun aFinishedTaskSaysInstalledWhileTheListShowsThatVersion() {
        val catalog = demo()
        val clock = game(catalog, "fossify-clock")
        show(FakeServices(catalog = catalog, versions = mapOf(clock.packageName to clock.versionCode), tasks = mapOf(clock.id to GameTask(clock, TaskState.Done))))
        openTab("Downloads")
        assertEquals(1, inTaskStatus("Installed"))
    }

    // ---- F8: one count everywhere; time left only for what downloads ----

    @Test
    fun theBadgeTheIndicatorAndTheHeaderCountTheSameTasks() {
        val catalog = demo()
        fun task(id: String, state: TaskState) = game(catalog, id).let { it.id to GameTask(it, state) }
        val world = FakeServices(
            catalog = catalog,
            versions = mapOf("org.fossify.clock" to 10L),
            tasks = mapOf(
                task("fossify-gallery", TaskState.Downloading(100 * mb, 400 * mb, 10 * mb)),
                task("fossify-notes", TaskState.ReadyToInstall()),
                task("fossify-file-manager", TaskState.Failed("The download kept failing")),
                task("fossify-music-player", TaskState.Paused(0, 200 * mb)),
                task("fossify-clock", TaskState.Done),
            ),
        )
        show(world)
        openTab("Settings")
        assertEquals("4, some failed", description("rail-badge"))
        val indicator = description("activity-indicator")
        assertTrue(indicator, indicator.contains("4 jobs"))
        openTab("Downloads")
        for (part in listOf("1 downloading", "1 ready to install", "1 failed", "1 paused")) assertTrue(part, exists(part))
        // The paused download is not counted in the time left.
        assertTrue(exists("300 MB left"))
        assertFalse(exists("500 MB left"))
    }

    // ---- F17: a delete dialog does not outlive the moment it could be confirmed ----

    @Test
    fun aDeleteDialogClosesWhenTheTaskMovesIntoTheInstall() {
        val catalog = demo()
        val gallery = game(catalog, "fossify-gallery")
        val world = FakeServices(catalog = catalog, tasks = mapOf(gallery.id to GameTask(gallery, TaskState.Downloading(10, 100, 5))))
        show(world)
        openTab("Downloads")
        composeRule.onNode(hasText("Delete download") and hasClickAction()).performClick()
        composeRule.waitForIdle()
        assertTrue(inDialog("Delete the download of Fossify Gallery?"))

        world.setTasks(mapOf(gallery.id to GameTask(gallery, TaskState.Installing)))
        assertFalse("the dialog stayed open", inDialog("Delete the download of Fossify Gallery?"))
        assertTrue(world.calls.none { it.startsWith("cancel(") })
    }

    // ---- F19: the archived row, a restore and a delete notice stay plain ----

    @Test
    fun aRestoreShowsNoPlayfulLineOnTheArchivedRowTheDownloadsPageOrTheGamePage() {
        val catalog = demo()
        val gallery = game(catalog, "fossify-gallery")
        val record = ArchivedApp(
            packageName = gallery.packageName, label = "Fossify Gallery", versionCode = 1, archivedAt = 0,
            finished = true, keptConfirmed = true, dataFolderBefore = Check.Yes, dataFolder = Check.Yes,
        )
        // Before the job has scanned, its kind is not known yet: it still says Install.
        val world = FakeServices(
            catalog = catalog,
            archived = listOf(record),
            tasks = mapOf(gallery.id to GameTask(gallery, TaskState.Downloading(10 * mb, 40 * mb, 5 * mb))),
            // The restore's download folder is listed, so the page is not "all tidy" (that one may be playful).
            snapshot = StorageSnapshot(100, 50, emptyMap(), listOf(DownloadFolder(gallery.safeId, 10 * mb)), emptyList(), exactSizes = true),
        )
        show(world, QuipConfig(delayMs = 0, rotateMs = 0, seed = 1))
        openTab("Storage")
        composeRule.onNode(hasScrollAction()).performScrollToNode(hasTestTag("task-progress"))
        assertTrue("the restore's progress is on the archived row", count(hasTestTag("task-progress"), unmerged = true) > 0)
        assertEquals("a playful line on the Storage page: ${if (quips() == 1) quipText() else ""}", 0, quips())
        openTab("Downloads")
        assertEquals("a playful line on Downloads", 0, quips())
        composeRule.onNode(hasText("Fossify Gallery") and hasClickAction()).performClick()
        composeRule.waitForIdle()
        assertEquals("a playful line on the game page", 0, quips())
    }

    @Test
    fun aRestoreJobIsPlainEvenWhenTheRecordIsGone() {
        val catalog = demo()
        val gallery = game(catalog, "fossify-gallery")
        val world = FakeServices(
            catalog = catalog,
            tasks = mapOf(gallery.id to GameTask(gallery, TaskState.Downloading(10 * mb, 40 * mb, 5 * mb), job = JobKind.Restore)),
        )
        show(world, QuipConfig(delayMs = 0, rotateMs = 0, seed = 1))
        openTab("Downloads")
        assertEquals(0, quips())
    }

    @Test
    fun aDeleteNoticeShowsNoPlayfulLine() {
        val world = FakeServices(catalog = demo())
        world.notices.post("Deleted the download of Echo Caverns: 1.2 GB freed.", NoticeKind.Success, cheer = Cheer.Freed)
        show(world, QuipConfig(delayMs = 0, rotateMs = 0, seed = 1))
        assertTrue(exists("Deleted the download of Echo Caverns"))
        assertEquals(0, quips())
    }

    // ---- F24: a finished update is announced on the Updates page ----

    @Test
    fun anUpdateThatFinishesWhileTheUpdatesPageIsOpenIsAnnounced() {
        val echo = UpdatesWorld.echo
        val world = UpdatesWorld.services(tasks = mapOf(echo.id to GameTask(echo, TaskState.Finishing(dev.questshelf.tasks.FinishStep.ConfirmingInstall), job = JobKind.Update)))
        show(world)
        openTab("Updates")
        // The list still has the update for a moment: it is worked out again in the background.
        world.setTasks(mapOf(echo.id to GameTask(echo, TaskState.Done, job = JobKind.Update)))
        val messages = world.notices.pending.value.map { it.message }
        assertTrue(messages.toString(), messages.contains("Echo Caverns is updated to 2.1."))
    }

    // ---- F25: "Keep" says what it keeps doing ----

    @Test
    fun theDeleteDialogOfARunningDownloadOffersKeepDownloading() {
        val catalog = demo()
        val gallery = game(catalog, "fossify-gallery")
        val world = FakeServices(catalog = catalog, tasks = mapOf(gallery.id to GameTask(gallery, TaskState.Downloading(10, 100, 5))))
        show(world)
        openTab("Downloads")
        composeRule.onNode(hasText("Delete download") and hasClickAction()).performClick()
        composeRule.waitForIdle()
        assertTrue(inDialog("Keep downloading"))
    }

    @Test
    fun theDeleteDialogOfAPausedDownloadOffersKeep() {
        val catalog = demo()
        val gallery = game(catalog, "fossify-gallery")
        show(FakeServices(catalog = catalog, tasks = mapOf(gallery.id to GameTask(gallery, TaskState.Paused(10, 100)))))
        openTab("Downloads")
        composeRule.onNode(hasText("Delete download") and hasClickAction()).performClick()
        composeRule.waitForIdle()
        assertTrue(count(hasText("Keep") and hasAnyAncestor(isDialog()) and hasClickAction()) == 1)
        assertFalse(inDialog("Keep downloading"))
    }

    // ---- F29: not enough space leads to Storage ----

    @Test
    fun aFailureForLackOfSpaceIsAnnouncedWithAStorageButton() {
        val catalog = demo()
        val gallery = game(catalog, "fossify-gallery")
        val world = FakeServices(catalog = catalog, tasks = mapOf(gallery.id to GameTask(gallery, TaskState.Downloading(10, 100, 5))))
        show(world)
        openTab("Settings")
        world.setTasks(
            mapOf(gallery.id to GameTask(gallery, TaskState.Failed("Not enough space. 2.4 GB must be free, 1.1 GB is.", kind = FailureKind.NotEnoughSpace))),
        )
        val notice = world.notices.pending.value.single()
        assertEquals(NoticeKind.Problem, notice.kind)
        assertEquals(NoticeAction.OpenStorage, notice.action)
    }

    // ---- F30: an uninstall from a game's page shows on the page and is confirmed ----

    @Test
    fun anUninstallFromAGamesPageShowsThatItRunsAndIsConfirmed() {
        val catalog = demo()
        val world = FakeServices(
            catalog = catalog,
            versions = mapOf("org.fossify.filemanager" to 17L),
            uninstallResult = { InstallResult.Success },
        )
        show(world)
        composeRule.onNode(hasText("Fossify File Manager") and hasClickAction()).performClick()
        composeRule.waitForIdle()
        composeRule.onNode(hasText("Uninstall") and hasClickAction()).performClick()
        composeRule.waitForIdle()
        composeRule.onNode(hasText("Uninstall") and hasAnyAncestor(isDialog()) and hasClickAction()).performClick()
        composeRule.waitUntil(5_000) { world.notices.pending.value.isNotEmpty() }
        composeRule.waitForIdle()
        val notice = world.notices.pending.value.single()
        assertEquals("Fossify File Manager is uninstalled.", notice.message)
        assertEquals(NoticeKind.Info, notice.kind)
        // The list on screen still shows it until the next scan: the page says it is going, without live buttons.
        assertTrue(exists("Uninstalling…"))
        assertEquals(0, count(hasText("Open") and hasClickAction()))
        assertTrue(world.calls.contains("installedApps.refresh"))
    }

    // ---- F28: playful lines neither restart nor jump ----

    @Test
    fun aPlayfulLineDoesNotStartOverWhenThePageIsOpenedAgain() {
        val catalog = demo()
        val gallery = game(catalog, "fossify-gallery")
        show(
            FakeServices(catalog = catalog, tasks = mapOf(gallery.id to GameTask(gallery, TaskState.Downloading(10 * mb, 40 * mb, 5 * mb)))),
            QuipConfig(delayMs = 0, rotateMs = 8_000, seed = 1),
        )
        openTab("Downloads")
        val first = quipText()
        openTab("Settings")
        now += 8_000
        openTab("Downloads")
        assertNotEquals("the same line again after coming back", first, quipText())
    }

    @Test
    fun aPlayfulLineDoesNotJumpAgainAfterTheSituationChanges() {
        val catalog = demo()
        val gallery = game(catalog, "fossify-gallery")
        val world = FakeServices(catalog = catalog, tasks = mapOf(gallery.id to GameTask(gallery, TaskState.Downloading(10 * mb, 40 * mb, 5 * mb))))
        show(world, QuipConfig(delayMs = 2_000, rotateMs = 8_000, seed = 1))
        openTab("Downloads")
        composeRule.mainClock.advanceTimeBy(10_100)
        composeRule.waitForIdle()
        assertEquals(1, quips())
        world.setTasks(mapOf(gallery.id to GameTask(gallery, TaskState.Verifying(10 * mb, 40 * mb, "a.apk"))))
        assertEquals("the line vanished when the situation changed", 1, quips())
        val afterChange = quipText()
        composeRule.mainClock.advanceTimeBy(2_500)
        composeRule.waitForIdle()
        assertEquals("the line changed again without a rotation", afterChange, quipText())
    }

    // ---- the prompt's hint does not start over when the page is opened again ----

    @Test
    fun thePromptHintTimerKeepsRunningAcrossPages() {
        val catalog = demo()
        val gallery = game(catalog, "fossify-gallery")
        show(FakeServices(catalog = catalog, tasks = mapOf(gallery.id to GameTask(gallery, TaskState.Installing))))
        openTab("Downloads")
        assertFalse(exists("behind this window"))
        openTab("Settings")
        now += PROMPT_HINT_AFTER_MS + 1_000
        openTab("Downloads")
        assertTrue("the hint timer started over", exists("behind this window"))
    }

    // ---- polish: a finished row's list button says what it does ----

    @Test
    fun aFinishedRowOffersRemoveFromListNotClear() {
        val catalog = demo()
        val clock = game(catalog, "fossify-clock")
        show(FakeServices(catalog = catalog, versions = mapOf(clock.packageName to 10L), tasks = mapOf(clock.id to GameTask(clock, TaskState.Done))))
        openTab("Downloads")
        assertTrue(exists("Remove from list"))
        assertEquals(0, count(hasText("Clear") and hasClickAction()))
    }

    // ---- F22: the indicator says "Needs you" without a spinner ----

    @Test
    fun theIndicatorSaysNeedsYouForThePrompt() {
        val catalog = demo()
        val gallery = game(catalog, "fossify-gallery")
        show(FakeServices(catalog = catalog, tasks = mapOf(gallery.id to GameTask(gallery, TaskState.Installing))))
        openTab("Settings")
        val indicator = description("activity-indicator")
        assertTrue(indicator, indicator.startsWith("Needs you, Fossify Gallery"))
        assertEquals(0, count(hasContentDescription("Working", substring = true)))
    }
}
