package dev.questshelf.ui

import android.app.Application
import android.content.ComponentName
import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.isDialog
import dev.questshelf.data.Catalog
import dev.questshelf.data.CatalogState
import dev.questshelf.install.LedgerSource
import dev.questshelf.screenshots.FakeServices
import dev.questshelf.screenshots.UpdatesWorld
import dev.questshelf.tasks.GameTask
import dev.questshelf.tasks.TaskState
import dev.questshelf.update.INSTALLED_ELSEWHERE_NOTE
import dev.questshelf.update.UPDATES_EXPLANATION
import dev.questshelf.update.UpdatesState
import dev.questshelf.update.dataOnlyRefusedText
import dev.questshelf.update.differentPublisherText
import org.junit.After
import androidx.compose.ui.geometry.Rect
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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

/** The Updates page and its rail item, rendered with [FakeServices]. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w1280dp-h1540dp-port-hdpi", application = Application::class)
class UpdatesUiTest {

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

    private fun show(world: FakeServices) {
        services = world
        composeRule.setContent {
            QuestShelfTheme {
                CompositionLocalProvider(LocalContainer provides world) { AppRoot() }
            }
        }
        composeRule.waitForIdle()
    }

    private fun openUpdates() {
        composeRule.onNodeWithTag("rail-Updates").performClick()
        composeRule.waitForIdle()
    }

    /**
     * The row (card) of [title] on the Updates page. The card is clickable, so its texts are merged
     * into it; its buttons stay nodes of their own inside it.
     */
    private fun row(title: String): SemanticsMatcher =
        hasText(title) and hasClickAction() and hasText("New ", substring = true)

    private fun count(matcher: SemanticsMatcher) = composeRule.onAllNodes(matcher).fetchSemanticsNodes().size

    @Test
    fun theRailCountsTheUpdates() {
        show(UpdatesWorld.services())
        composeRule.onNode(hasText("4") and hasAnyAncestor(hasTestTag("rail-badge-Updates")), useUnmergedTree = true)
            .assertExists()
        assertEquals("Update", Tab.Updates.icon.name)
    }

    @Test
    fun theBadgeLeavesTheUpdatesIconVisible() {
        show(UpdatesWorld.services())
        val icon = composeRule.onNodeWithTag("rail-icon-Updates", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        val badge = composeRule.onNodeWithTag("rail-badge-Updates", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        // The drawn circle and arrow fill units 3 to 21 of the 24 x 24 icon box.
        val scale = icon.width / 24f
        val glyph = Rect(icon.left + 3 * scale, icon.top + 3 * scale, icon.left + 21 * scale, icon.top + 21 * scale)
        assertFalse("badge $badge covers the icon $glyph", glyph.overlaps(badge))
    }

    @Test
    fun noBadgeWithoutUpdates() {
        show(UpdatesWorld.services(only = emptyList(), tasks = emptyMap()))
        assertEquals(0, composeRule.onAllNodes(hasTestTag("rail-badge-Updates"), useUnmergedTree = true).fetchSemanticsNodes().size)
    }

    @Test
    fun thePageSaysWhatAnUpdateDoesAndWhenItLastChecked() {
        show(UpdatesWorld.services())
        openUpdates()
        composeRule.onNodeWithText(UPDATES_EXPLANATION).assertExists()
        composeRule.onNodeWithText("Last checked 20 min ago").assertExists()
    }

    @Test
    fun checkForUpdatesLoadsTheCatalogAgain() {
        val world = UpdatesWorld.services()
        show(world)
        openUpdates()
        composeRule.onNode(hasText("Check for updates") and hasClickAction()).performClick()
        composeRule.waitForIdle()
        assertTrue(world.calls.toString(), world.calls.contains("updates.checkNow"))
    }

    @Test
    fun whileCheckingTheButtonSaysSoAndWaits() {
        show(UpdatesWorld.services(checking = true))
        openUpdates()
        composeRule.onNode(hasText("Checking") and hasClickAction()).assertIsNotEnabled()
    }

    @Test
    fun eachRowSaysWhatIsDownloadedAndWhatIsSkipped() {
        show(UpdatesWorld.services())
        openUpdates()
        composeRule.onNodeWithText("Installed 1.4 (build 140)  →  New 1.5.1 (build 151)").assertExists()
        // Each row sums the plan up in one line; "Details" spells it out.
        composeRule.onNodeWithText("Downloads 1.1 GB  ·  skips 7.7 GB unchanged", substring = true).assertExists()
        while (composeRule.onAllNodes(hasText("Details") and hasClickAction()).fetchSemanticsNodes().isNotEmpty()) {
            composeRule.onAllNodes(hasText("Details") and hasClickAction())[0].performClick()
            composeRule.waitForIdle()
        }
        composeRule.onNodeWithText("Downloads 1.1 GB: the app (1.1 GB, always in full)").assertExists()
        composeRule.onNodeWithText("Skips 7.7 GB of unchanged game data: main.140.com.nebulaforge.starfall.obb").assertExists()
        composeRule.onNodeWithText(
            "Removes old game data the new version no longer uses: main.200.com.deepwell.echocaverns.obb",
        ).assertExists()
    }

    @Test
    fun theNoteAboutAnotherInstallerIsShownOnlyWhereItApplies() {
        show(UpdatesWorld.services(tasks = emptyMap()))
        openUpdates()
        assertEquals(2, count(hasText(INSTALLED_ELSEWHERE_NOTE)))
        assertEquals(1, count(row("Orbit Golf") and hasText(INSTALLED_ELSEWHERE_NOTE)))
        assertEquals(1, count(row("Rhythm Forge") and hasText(INSTALLED_ELSEWHERE_NOTE)))
        assertEquals(0, count(row("Starfall Racers") and hasText(INSTALLED_ELSEWHERE_NOTE)))
    }

    @Test
    fun aRefusedUpdateKeepsTheInstallerNoteBehindDetails() {
        // Rhythm Forge was refused (another publisher): the refusal already says why, so the general
        // note about another installer waits behind Details instead of adding a fourth paragraph.
        show(UpdatesWorld.services())
        openUpdates()
        val rhythm = row("Rhythm Forge")
        composeRule.onNode(hasScrollAction()).performScrollToNode(rhythm)
        composeRule.onNode(rhythm and hasText(differentPublisherText("Rhythm Forge"))).assertExists()
        assertEquals(0, count(rhythm and hasText(INSTALLED_ELSEWHERE_NOTE)))
        // Orbit Golf has no refusal: its note stays in view.
        assertEquals(1, count(row("Orbit Golf") and hasText(INSTALLED_ELSEWHERE_NOTE)))

        composeRule.onNode(hasText("Details") and hasClickAction() and hasAnyAncestor(rhythm)).performClick()
        composeRule.waitForIdle()
        assertEquals(1, count(rhythm and hasText(INSTALLED_ELSEWHERE_NOTE)))
    }

    @Test
    fun updateRunsTheNormalJob() {
        val world = UpdatesWorld.services()
        show(world)
        openUpdates()
        composeRule.onNode(hasText("Update") and hasClickAction() and hasAnyAncestor(row("Orbit Golf"))).performClick()
        composeRule.waitForIdle()
        assertEquals(listOf("start(orbit-golf)"), world.calls.filter { it.startsWith("start(") })
    }

    @Test
    fun updateAllQueuesEveryUpdateThatIsNotRunningOrBlocked() {
        val world = UpdatesWorld.services()
        show(world)
        openUpdates()
        composeRule.onNode(hasText("Update all") and hasClickAction()).performClick()
        composeRule.waitForIdle()
        // Echo Caverns is already downloading; Rhythm Forge was blocked for this very version and would fail again.
        assertEquals(
            setOf("start(starfall-racers)", "start(orbit-golf)"),
            world.calls.filter { it.startsWith("start(") }.toSet(),
        )
        // The user is told how many were left out, which, and why.
        val messages = world.notices.pending.value.map { it.message }
        assertEquals(messages.toString(), 1, messages.size)
        assertTrue(messages.single(), messages.single().contains("1 update was left out"))
        assertTrue(messages.single(), messages.single().contains("Rhythm Forge"))
        assertTrue(messages.single(), messages.single().contains("already refused"))
        assertFalse(messages.single(), messages.single().contains("uninstall", ignoreCase = true))
    }

    @Test
    fun updateAllStillRetriesAnUpdateThatFailedForAnotherReason() {
        val failed = UpdatesWorld.tasks + (UpdatesWorld.rhythm.id to GameTask(UpdatesWorld.rhythm, TaskState.Failed("The download kept failing")))
        val world = UpdatesWorld.services(tasks = failed)
        show(world)
        openUpdates()
        composeRule.onNode(hasText("Update all") and hasClickAction()).performClick()
        composeRule.waitForIdle()
        assertTrue(world.calls.toString(), world.calls.contains("start(rhythm-forge)"))
        assertTrue(world.notices.pending.value.isEmpty())
    }

    @Test
    fun updateAllRetriesABlockedUpdateOnceTheCatalogHasAnotherEntry() {
        // The task was blocked for an older entry of the game; the catalog now lists another one.
        val oldEntry = UpdatesWorld.rhythm.copy(versionCode = 32, apks = listOf(UpdatesWorld.rhythm.apks.single().copy(size = 1)))
        val tasks = UpdatesWorld.tasks + (UpdatesWorld.rhythm.id to GameTask(oldEntry, TaskState.Failed("blocked", blocked = true)))
        val world = UpdatesWorld.services(tasks = tasks)
        show(world)
        openUpdates()
        composeRule.onNode(hasText("Update all") and hasClickAction()).performClick()
        composeRule.waitForIdle()
        assertTrue(world.calls.toString(), world.calls.contains("start(rhythm-forge)"))
    }

    @Test
    fun updateAllIsOnlyOfferedForMoreThanOne() {
        show(UpdatesWorld.services(only = listOf(UpdatesWorld.orbit), tasks = emptyMap()))
        openUpdates()
        assertEquals(0, count(hasText("Update all")))
        composeRule.onNode(hasText("Update") and hasClickAction()).assertExists()
    }

    @Test
    fun aBlockedUpdateShowsWhyWithTryAgainAndDeleteDownload() {
        val world = UpdatesWorld.services()
        show(world)
        openUpdates()
        val rhythm = row("Rhythm Forge")
        composeRule.onNode(hasScrollAction()).performScrollToNode(rhythm)
        composeRule.onNode(rhythm and hasText(differentPublisherText("Rhythm Forge"))).assertExists()
        // The same file meets the same refusal: no "Try again", only a check against what is installed now.
        assertEquals(0, count(hasText("Try again") and hasAnyAncestor(rhythm)))
        composeRule.onNode(hasText("Check again") and hasAnyAncestor(rhythm)).assertExists()
        composeRule.onNode(hasText("Delete download") and hasAnyAncestor(rhythm)).performClick()
        composeRule.waitForIdle()
        // Deleting asks first.
        assertTrue(world.calls.none { it.startsWith("cancel(") })
        composeRule.onNode(hasText("Delete download") and hasAnyAncestor(isDialog()) and hasClickAction()).performClick()
        composeRule.waitForIdle()
        assertTrue(world.calls.contains("cancel(rhythm-forge)"))
        // No way to uninstall is offered for a blocked update.
        assertEquals(0, count(hasText("Uninstall") and hasAnyAncestor(rhythm)))
    }

    @Test
    fun aRunningUpdateShowsItsProgressAndCanBePaused() {
        val world = UpdatesWorld.services()
        show(world)
        openUpdates()
        val echo = row("Echo Caverns")
        composeRule.onNode(echo and hasText("1.6 GB of 4.1 GB", substring = true)).assertExists()
        composeRule.onNode(hasText("Pause") and hasAnyAncestor(echo)).performClick()
        composeRule.waitForIdle()
        assertTrue(world.calls.contains("pause(echo-caverns)"))
    }

    @Test
    fun withNothingToUpdateThePageIsCalm() {
        val world = FakeServices(
            catalog = CatalogState(catalog = Catalog(games = UpdatesWorld.games)),
            versions = UpdatesWorld.games.associate { it.packageName to it.versionCode },
            updates = UpdatesState(lastCheckedAt = UpdatesWorld.checkedAt()),
        )
        show(world)
        openUpdates()
        composeRule.onNodeWithText("Everything is up to date").assertExists()
        assertEquals(0, count(hasText("Update all")))
        assertEquals(1, count(hasText("Check for updates") and hasClickAction()))
        assertEquals(0, count(hasText("New ", substring = true)))
    }

    @Test
    fun aFailedFirstScanIsNotCalledUpToDate() {
        val world = FakeServices(
            catalog = CatalogState(catalog = Catalog(games = UpdatesWorld.games)),
            updates = UpdatesState(lastCheckedAt = UpdatesWorld.checkedAt()),
            ledgerSource = LedgerSource.ScanFailed,
            scannedAt = null,
            scanError = "the package manager did not answer",
        )
        show(world)
        openUpdates()
        assertEquals(0, count(hasText("Everything is up to date")))
        composeRule.onNodeWithText("Couldn't check for updates").assertExists()
        composeRule.onNodeWithText(COULD_NOT_SCAN_TEXT).assertExists()
    }

    @Test
    fun aFailedScanWithASavedListIsNotCalledUpToDateAndHasNoPlayfulLine() {
        // The first scan of this run failed; the ledger shows the list an earlier run saved.
        val world = FakeServices(
            catalog = CatalogState(catalog = Catalog(games = UpdatesWorld.games)),
            versions = UpdatesWorld.games.associate { it.packageName to it.versionCode },
            updates = UpdatesState(lastCheckedAt = UpdatesWorld.checkedAt()),
            ledgerSource = LedgerSource.ScanFailed,
            scannedAt = UpdatesWorld.checkedAt(),
            scanError = "the package manager did not answer",
        )
        show(world)
        openUpdates()
        assertEquals(0, count(hasText("up to date", substring = true, ignoreCase = true)))
        // It says what the page rests on and offers to check again.
        assertEquals(1, count(hasText("could not be checked just now", substring = true)))
        assertEquals(1, count(hasText("Check for updates") and hasClickAction()))
        // A playful line would come after its wait.
        composeRule.mainClock.advanceTimeBy(5_000)
        composeRule.waitForIdle()
        assertEquals(0, composeRule.onAllNodes(hasTestTag(QUIP_TAG), useUnmergedTree = true).fetchSemanticsNodes().size)
    }

    // ---- a newer entry the job would refuse (game data without an app file) ----

    @Test
    fun aRefusedDataOnlyEntryIsListedWithItsReasonAndNoUpdateButton() {
        val world = UpdatesWorld.notOfferedServices()
        show(world)
        // The rail counts only what can be updated.
        composeRule.onNode(hasText("1") and hasAnyAncestor(hasTestTag("rail-badge-Updates")), useUnmergedTree = true).assertExists()
        openUpdates()
        val moon = hasText("Moon Atlas") and hasText(dataOnlyRefusedText("Moon Atlas", installed = true))
        composeRule.onNode(hasScrollAction()).performScrollToNode(moon)
        composeRule.onNode(moon).assertExists()
        assertEquals(0, count(hasText("Update") and hasClickAction() and hasAnyAncestor(moon)))
        assertEquals(0, count(hasText("Update") and hasClickAction() and hasText("Moon Atlas")))
        // Orbit Golf's update is still offered.
        assertEquals(1, count(hasText("Update") and hasClickAction() and hasAnyAncestor(row("Orbit Golf"))))
    }

    @Test
    fun theLibraryDoesNotCallARefusedDataOnlyEntryAnUpdate() {
        val world = UpdatesWorld.notOfferedServices()
        show(world)
        composeRule.onNodeWithTag("rail-Library").performClick()
        composeRule.waitForIdle()
        assertEquals(0, count(hasText("Moon Atlas") and hasText("Update available")))
        assertEquals(1, count(hasText("Moon Atlas") and hasText("Installed")))
        assertEquals(1, count(hasText("Orbit Golf") and hasText("Update available")))
        // The Updates filter leaves it out.
        composeRule.onNode(hasText("Updates") and hasClickAction() and !hasTestTag("rail-Updates")).performClick()
        composeRule.waitForIdle()
        assertEquals(0, count(hasText("Moon Atlas")))
        assertEquals(1, count(hasText("Orbit Golf") and hasClickAction()))
        // Its page offers no Update and says why.
        composeRule.onNode(hasText("Updates") and hasClickAction() and !hasTestTag("rail-Updates")).performClick()
        composeRule.waitForIdle()
        composeRule.onNode(hasText("Moon Atlas") and hasClickAction()).performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Back").assertExists()
        assertEquals(0, count(hasText("Update") and hasClickAction()))
        composeRule.onNodeWithText(dataOnlyRefusedText("Moon Atlas", installed = true)).assertExists()
    }

    @Test
    fun aRowOpensTheGamesPage() {
        show(UpdatesWorld.services())
        openUpdates()
        composeRule.onNode(row("Orbit Golf")).performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Back").assertExists()
    }
}
