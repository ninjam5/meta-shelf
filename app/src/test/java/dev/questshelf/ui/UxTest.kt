package dev.questshelf.ui

import android.app.Application
import android.content.ComponentName
import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.hasAnySibling
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasSetTextAction
import dev.questshelf.storage.DownloadFolder
import dev.questshelf.archive.ArchiveProgress
import dev.questshelf.archive.ArchiveWork
import dev.questshelf.archive.ArchivedApp
import dev.questshelf.archive.Check
import dev.questshelf.data.AssetCatalogSource
import dev.questshelf.data.Catalog
import dev.questshelf.data.CatalogState
import dev.questshelf.data.Game
import dev.questshelf.install.InstalledApp
import dev.questshelf.install.LedgerSource
import dev.questshelf.privileged.HelperState
import dev.questshelf.screenshots.FakeServices
import dev.questshelf.screenshots.UpdatesWorld
import dev.questshelf.storage.AppSize
import dev.questshelf.storage.StorageSnapshot
import dev.questshelf.tasks.FailureKind
import dev.questshelf.tasks.FinishStep
import dev.questshelf.tasks.GameTask
import dev.questshelf.tasks.TaskState
import dev.questshelf.update.UpdatesState
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.After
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

/**
 * The user always knows what is happening: confirmations, busy controls, the activity indicator,
 * honest loading and empty states, and the playful-lines switch. Real screens with [FakeServices].
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w1280dp-h800dp-land-hdpi", application = Application::class)
class UxTest {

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
    private var now = System.currentTimeMillis()

    @After
    fun tearDown() {
        services?.close()
    }

    private fun show(world: FakeServices, quips: QuipConfig? = null) {
        services = world
        composeRule.setContent {
            QuestShelfTheme {
                CompositionLocalProvider(
                    LocalContainer provides world,
                    LocalClock provides { now },
                    LocalStillMotion provides true,
                    LocalQuips provides (quips ?: QuipConfig()),
                ) { AppRoot() }
            }
        }
        composeRule.waitForIdle()
    }

    private fun openTab(label: String) {
        composeRule.onNodeWithTag("rail-$label").performClick()
        composeRule.waitForIdle()
    }

    private fun count(matcher: SemanticsMatcher) = composeRule.onAllNodes(matcher).fetchSemanticsNodes().size

    /** Playful lines on screen; counted in the unmerged tree, where a line inside a clickable card is its own node. */
    private fun quips() = composeRule.onAllNodes(hasTestTag(QUIP_TAG), useUnmergedTree = true).fetchSemanticsNodes().size
    private fun exists(text: String, substring: Boolean = true) = count(hasText(text, substring = substring)) > 0
    private fun inDialog(text: String) = count(hasText(text, substring = true) and hasAnyAncestor(isDialog())) > 0

    private fun demo(): CatalogState {
        val source = AssetCatalogSource(RuntimeEnvironment.getApplication(), "demo_catalog.json")
        return CatalogState(catalog = runBlocking { source.load() }, sourceLabel = source.label)
    }

    private fun game(catalog: CatalogState, id: String) = catalog.catalog!!.games.first { it.id == id }

    @Suppress("UNCHECKED_CAST")
    private fun FakeServices.setTasks(tasks: Map<String, GameTask>) {
        (this.tasks.tasks as MutableStateFlow<Map<String, GameTask>>).value = tasks
    }

    // ---- B7: deleting a download is deliberate ----

    @Test
    fun deleteDownloadAsksFirstSaysHowMuchAndOffersPause() {
        val catalog = demo()
        val gallery = game(catalog, "fossify-gallery")
        val world = FakeServices(
            catalog = catalog,
            tasks = mapOf(gallery.id to GameTask(gallery, TaskState.Downloading(15_400_000, gallery.totalBytes, 1_000))),
        )
        show(world)
        openTab("Downloads")
        assertEquals("no Cancel that deletes", 0, count(hasText("Cancel") and hasClickAction()))

        composeRule.onNode(hasText("Delete download") and hasClickAction()).performClick()
        composeRule.waitForIdle()
        assertTrue(inDialog("Delete the download of Fossify Gallery?"))
        assertTrue(inDialog("This deletes the 14.7 MB downloaded so far."))
        assertTrue(world.calls.none { it.startsWith("cancel(") })

        composeRule.onNode(hasText("Pause instead") and hasAnyAncestor(isDialog())).performClick()
        composeRule.waitForIdle()
        assertTrue(world.calls.contains("pause(fossify-gallery)"))
        assertTrue(world.calls.none { it.startsWith("cancel(") })

        composeRule.onNode(hasText("Delete download") and hasClickAction()).performClick()
        composeRule.waitForIdle()
        composeRule.onNode(hasText("Delete download") and hasAnyAncestor(isDialog()) and hasClickAction()).performClick()
        composeRule.waitForIdle()
        assertTrue(world.calls.contains("cancel(fossify-gallery)"))
    }

    @Test
    fun theDestructiveButtonIsSetApartFromTheSafeOne() {
        val catalog = demo()
        val gallery = game(catalog, "fossify-gallery")
        show(FakeServices(catalog = catalog, tasks = mapOf(gallery.id to GameTask(gallery, TaskState.Paused(1, gallery.totalBytes)))))
        openTab("Downloads")
        val resume = composeRule.onNode(hasText("Resume") and hasClickAction()).fetchSemanticsNode().boundsInRoot
        val delete = composeRule.onNode(hasText("Delete download") and hasClickAction()).fetchSemanticsNode().boundsInRoot
        val density = composeRule.density.density
        assertTrue("gap ${(delete.left - resume.right) / density} dp", (delete.left - resume.right) / density >= 23.5f)
        assertTrue("height ${resume.height / density} dp", resume.height / density >= 47.5f)
    }

    // ---- B5: during the install there is nothing that deletes ----

    @Test
    fun thePromptOffersStopNotDeleteAndFinishingOffersNothing() {
        val catalog = demo()
        val gallery = game(catalog, "fossify-gallery")
        val world = FakeServices(catalog = catalog, tasks = mapOf(gallery.id to GameTask(gallery, TaskState.Installing)))
        show(world)
        openTab("Downloads")
        assertTrue(exists("Confirm the install in the system prompt"))
        assertEquals(0, count(hasText("Delete download")))
        composeRule.onNode(hasText("Stop install") and hasClickAction()).performClick()
        composeRule.waitForIdle()
        assertTrue(world.calls.contains("pause(fossify-gallery)"))

        world.setTasks(mapOf(gallery.id to GameTask(gallery, TaskState.Finishing(FinishStep.ConfirmingInstall))))
        composeRule.waitForIdle()
        assertTrue(exists("Finishing: making sure Android lists the new version"))
        assertEquals(0, count(hasText("Delete download")))
        assertEquals(0, count(hasText("Stop install")))
    }

    @Test
    fun aStopThatIsUnderWayIsShownAtOnce() {
        val catalog = demo()
        val gallery = game(catalog, "fossify-gallery")
        show(FakeServices(catalog = catalog, tasks = mapOf(gallery.id to GameTask(gallery, TaskState.Downloading(1, 10, 0), stopping = true))))
        openTab("Downloads")
        assertTrue(exists("Pausing…"))
        assertTrue(exists("Pausing. What is downloaded is kept."))
        assertEquals(0, count(hasText("Pause") and hasClickAction()))
    }

    // ---- B8: uninstalling from a game's page asks first and names what is lost ----

    @Test
    fun uninstallOnAGamesPageAsksFirstAndOffersArchiveWithTheHelper() {
        val catalog = demo()
        val world = FakeServices(
            catalog = catalog,
            versions = mapOf("org.fossify.filemanager" to 17L),
            helperState = HelperState.Connected,
        )
        show(world)
        composeRule.onNodeWithText("Fossify File Manager").performClick()
        composeRule.waitForIdle()
        composeRule.onNode(hasText("Uninstall") and hasClickAction()).performClick()
        composeRule.waitForIdle()
        assertTrue(inDialog("Uninstall Fossify File Manager?"))
        assertTrue(inDialog("Saves stored on the headset are deleted with the app."))
        assertTrue(world.calls.none { it.startsWith("uninstall(") })

        composeRule.onNode(hasText("Archive instead") and hasAnyAncestor(isDialog())).performClick()
        composeRule.waitForIdle()
        assertTrue(inDialog("Archive Fossify File Manager?"))
        assertTrue(world.calls.none { it.startsWith("uninstall(") || it.startsWith("archive(") })
    }

    // ---- B9: a failure never looks like a completion ----

    @Test
    fun aFailureRaisesTheBadgeAndShowsInTheActivityIndicator() {
        val catalog = demo()
        val gallery = game(catalog, "fossify-gallery")
        show(FakeServices(catalog = catalog, tasks = mapOf(gallery.id to GameTask(gallery, TaskState.Failed("The download kept failing")))))
        openTab("Settings")
        composeRule.onNode(hasTestTag("rail-badge") and hasContentDescription("1, some failed"), useUnmergedTree = true).assertExists()
        val indicator = composeRule.onNodeWithTag("activity-indicator").fetchSemanticsNode()
        val description = indicator.config[androidx.compose.ui.semantics.SemanticsProperties.ContentDescription].joinToString()
        assertTrue(description, description.startsWith("1 failed, Fossify Gallery"))
    }

    @Test
    fun theActivityIndicatorShowsWorkFromAnyPageAndOpensDownloads() {
        val catalog = demo()
        val gallery = game(catalog, "fossify-gallery")
        show(FakeServices(catalog = catalog, tasks = mapOf(gallery.id to GameTask(gallery, TaskState.Downloading(50, 100, 5)))))
        openTab("Settings")
        composeRule.onNode(hasContentDescription("Working, Fossify Gallery, Downloading 50%")).performClick()
        composeRule.waitForIdle()
        assertTrue(exists("Downloading  ·  50 B of 100 B"))
    }

    @Test
    fun aJobThatEndsWhileTheUserIsElsewhereIsAnnounced() {
        val catalog = demo()
        val gallery = game(catalog, "fossify-gallery")
        val notes = game(catalog, "fossify-notes")
        val world = FakeServices(
            catalog = catalog,
            tasks = mapOf(
                gallery.id to GameTask(gallery, TaskState.Downloading(50, 100, 5)),
                notes.id to GameTask(notes, TaskState.HandingOver(1, 2)),
            ),
        )
        show(world)
        world.setTasks(
            mapOf(
                gallery.id to GameTask(gallery, TaskState.Done),
                notes.id to GameTask(notes, TaskState.Failed("Not enough storage to install")),
            ),
        )
        composeRule.waitForIdle()
        val messages = world.notices.pending.value.map { it.message to it.kind }
        assertTrue(messages.toString(), messages.contains("Fossify Gallery is installed." to dev.questshelf.NoticeKind.Success))
        assertTrue(messages.toString(), messages.any { it.first.startsWith("Fossify Notes did not finish") && it.second == dev.questshelf.NoticeKind.Problem })
    }

    // ---- B10: never "up to date" before it is known ----

    @Test
    fun updatesSaysCheckingWhileItChecks() {
        show(FakeServices(catalog = CatalogState(loading = true), updates = UpdatesState(checking = true)))
        openTab("Updates")
        assertTrue(exists("Checking for updates…"))
        assertFalse(exists("Everything is up to date"))
    }

    @Test
    fun updatesSaysItLooksAtWhatIsInstalledBeforeTheFirstScan() {
        show(FakeServices(catalog = demo(), updates = UpdatesState(lastCheckedAt = now), ledgerSource = LedgerSource.None, scannedAt = null))
        openTab("Updates")
        assertTrue(exists("Looking at what is installed…"))
        assertFalse(exists("Everything is up to date"))
    }

    @Test
    fun updatesSaysItCouldNotCheckWithoutACatalog() {
        show(FakeServices(catalog = CatalogState(error = "The headset is offline."), updates = UpdatesState(error = "The headset is offline.")))
        openTab("Updates")
        assertTrue(exists("Couldn't check for updates"))
        assertFalse(exists("Everything is up to date"))
    }

    // ---- B11: "last checked" moves on ----

    @Test
    fun lastCheckedMovesOnWhileThePageIsOpen() {
        show(FakeServices(catalog = demo(), updates = UpdatesState(lastCheckedAt = now)))
        openTab("Updates")
        assertTrue(exists("Last checked just now"))
        now += 5 * 60_000
        composeRule.mainClock.advanceTimeBy(31_000)
        composeRule.waitForIdle()
        assertTrue(exists("Last checked 5 min ago"))
    }

    // ---- B12, B13, B14: the Library's states ----

    @Test
    fun aFilterThatFindsNothingSaysSoAndOffersToClearIt() {
        show(FakeServices(catalog = demo()))
        composeRule.onNode(hasText("Installed") and hasClickAction()).performClick()
        composeRule.waitForIdle()
        assertTrue(exists("No titles are installed."))
        assertFalse(exists("search"))
        composeRule.onNode(hasText("Clear filters") and hasClickAction()).performClick()
        composeRule.waitForIdle()
        assertTrue(exists("Fossify Gallery"))
    }

    @Test
    fun aFailedFirstLoadSaysWhatWentWrongAndOffersTryAgainAndSettings() {
        val url = "http://192.168.1.20:8000/catalog.json"
        val world = FakeServices(
            catalog = CatalogState(error = "Can't reach 192.168.1.20. Is the PC server running, on the same Wi-Fi as the headset?", sourceLabel = url),
            catalogUrl = url,
        )
        show(world)
        assertTrue(exists("Couldn't load your library from 192.168.1.20"))
        assertTrue(exists("Is the PC server running"))
        assertFalse(exists("Set a catalog address"))
        composeRule.onNode(hasText("Try again") and hasClickAction()).performClick()
        composeRule.waitForIdle()
        assertTrue(world.calls.contains("catalog.refresh"))
        composeRule.onNode(hasText("Open Settings") and hasClickAction()).performClick()
        composeRule.waitForIdle()
        assertTrue(exists("Catalog address"))
    }

    @Test
    fun theFirstLoadSaysWhereItLoadsFrom() {
        val url = "http://192.168.1.20:8000/catalog.json"
        val world = FakeServices(catalog = CatalogState(loading = true, sourceLabel = url), catalogUrl = url)
        show(world)
        assertTrue(exists("Loading your library from 192.168.1.20…"))
        composeRule.onNode(hasText("Use the demo catalog instead") and hasClickAction()).performClick()
        composeRule.waitForIdle()
        // Replacing the user's address asks first.
        assertTrue(inDialog("Use the demo catalog?"))
        assertTrue(world.calls.none { it.startsWith("setCatalogUrl") })
    }

    @Test
    fun aReloadShowsThatItRuns() {
        val catalog = demo()
        show(FakeServices(catalog = catalog.copy(loading = true)))
        composeRule.onNodeWithTag("library-reloading").assertExists()
        assertEquals(0, count(hasContentDescription("Reload catalog")))
    }

    // ---- B15: no "frees about 0 B" ----

    @Test
    fun uninstallWithUnknownSizesClaimsNoAmount() {
        val apps = listOf(InstalledApp("com.example.alpha", "Alpha", "1.0", 1))
        val world = FakeServices(
            catalog = demo(),
            versions = mapOf("com.example.alpha" to 1L),
            apps = apps,
            snapshot = StorageSnapshot(100, 50, appSizes = emptyMap(), downloads = emptyList(), leftovers = emptyList(), exactSizes = false),
        )
        show(world)
        openTab("Storage")
        composeRule.onNode(hasScrollAction()).performScrollToNode(hasText("Alpha"))
        composeRule.onNode(hasText("Uninstall") and hasClickAction() and hasAnySibling(hasText("Archive"))).performClick()
        composeRule.waitForIdle()
        assertTrue(inDialog("Uninstall Alpha?"))
        assertFalse(inDialog("0 B"))
        assertFalse(inDialog("frees"))
    }

    // ---- B17: an archived game's restore keeps its buttons and its reason ----

    @Test
    fun aFailedRestoreShowsWhyAndCanBeTriedAgainFromTheArchivedRow() {
        val catalog = demo()
        val gallery = game(catalog, "fossify-gallery")
        val record = ArchivedApp(
            packageName = gallery.packageName, label = "Fossify Gallery", versionCode = 1, archivedAt = 0,
            finished = true, keptConfirmed = true, dataFolderBefore = Check.Yes, dataFolder = Check.Yes,
        )
        val world = FakeServices(
            catalog = catalog,
            archived = listOf(record),
            tasks = mapOf(gallery.id to GameTask(gallery, TaskState.Failed("Not enough storage to install"))),
            snapshot = StorageSnapshot(100, 50, emptyMap(), emptyList(), emptyList(), exactSizes = true),
        )
        show(world)
        openTab("Storage")
        composeRule.onNode(hasScrollAction()).performScrollToNode(hasText("Not enough storage to install"))
        composeRule.onNode(hasText("Try again") and hasClickAction()).performClick()
        composeRule.waitForIdle()
        assertTrue(world.calls.contains("start(fossify-gallery)"))
    }

    // ---- B18: a task whose game left the catalog still opens ----

    @Test
    fun aTaskForAGameNoLongerInTheLibraryOpensItsPage() {
        val gone = Game(id = "gone-game", title = "Gone Game", packageName = "com.example.gone")
        show(FakeServices(catalog = demo(), tasks = mapOf(gone.id to GameTask(gone, TaskState.Paused(1, 10)))))
        openTab("Downloads")
        composeRule.onNode(hasText("Gone Game") and hasClickAction()).performClick()
        composeRule.waitForIdle()
        assertTrue(exists("Back"))
        assertTrue(exists("Package: com.example.gone"))
    }

    // ---- B19: an archive in progress stays visible with its step ----

    @Test
    fun anArchiveWhoseAppLeftTheListStaysVisibleWithItsStep() {
        val world = FakeServices(
            catalog = demo(),
            snapshot = StorageSnapshot(100, 50, emptyMap(), emptyList(), emptyList(), exactSizes = true),
            archiveProgress = mapOf("com.deepwell.echo" to ArchiveProgress(ArchiveWork.Archiving, "Echo Caverns", 6, 8)),
        )
        show(world)
        openTab("Storage")
        composeRule.onNode(hasScrollAction()).performScrollToNode(hasTestTag("archiving-row"))
        assertTrue(exists("Archiving Echo Caverns: checking what Android kept (step 6 of 8)"))
    }

    @Test
    fun anArchiveFinishingOnItsNewRowIsNotCalledDeleting() {
        val record = ArchivedApp(
            packageName = "com.deepwell.echo", label = "Echo Caverns", versionCode = 1, archivedAt = 0,
            finished = true, keptConfirmed = true, dataFolderBefore = Check.Yes, dataFolder = Check.Yes,
        )
        val world = FakeServices(
            catalog = demo(),
            archived = listOf(record),
            snapshot = StorageSnapshot(100, 50, emptyMap(), emptyList(), emptyList(), exactSizes = true),
            archiveProgress = mapOf(record.packageName to ArchiveProgress(ArchiveWork.Archiving, "Echo Caverns", 8, 8)),
        )
        show(world)
        openTab("Storage")
        composeRule.onNode(hasScrollAction()).performScrollToNode(hasText("Echo Caverns"))
        assertFalse(exists("Deleting"))
        assertTrue(exists("Archiving Echo Caverns: writing down the result (step 8 of 8)"))
    }

    // ---- B26: a notice never covers a button ----

    @Test
    fun aNoticeDoesNotCoverTheSelectionBar() {
        val apps = listOf(InstalledApp("com.example.alpha", "Alpha", "1.0", 1))
        val world = FakeServices(
            catalog = demo(),
            versions = mapOf("com.example.alpha" to 1L),
            apps = apps,
            snapshot = StorageSnapshot(100, 50, mapOf("com.example.alpha" to AppSize(10, 0, 0, false)), emptyList(), emptyList(), false),
        )
        world.notices.show("Could not uninstall Bravo: The system blocked this uninstall")
        show(world)
        openTab("Storage")
        composeRule.onNode(hasScrollAction()).performScrollToNode(hasText("Alpha"))
        composeRule.onNode(isToggleable() and hasAnySibling(hasText("Alpha"))).performClick()
        composeRule.waitForIdle()
        val button: Rect = composeRule.onNode(hasText("Uninstall selected") and hasClickAction()).fetchSemanticsNode().boundsInRoot
        val bar: Rect = composeRule.onNodeWithTag("notice-bar").fetchSemanticsNode().boundsInRoot
        assertFalse("button $button under notice $bar", button.overlaps(bar))
    }

    // ---- NotEnoughSpace offers the Storage page ----

    @Test
    fun notEnoughSpaceOffersTheStoragePage() {
        val catalog = demo()
        val gallery = game(catalog, "fossify-gallery")
        show(
            FakeServices(
                catalog = catalog,
                tasks = mapOf(gallery.id to GameTask(gallery, TaskState.Failed("Not enough storage: 2 GB must be free, 1 GB is", kind = FailureKind.NotEnoughSpace))),
                snapshot = StorageSnapshot(100, 50, emptyMap(), emptyList(), emptyList(), exactSizes = true),
            ),
        )
        openTab("Downloads")
        composeRule.onNode(hasText("Open Storage") and hasClickAction()).performClick()
        composeRule.waitForIdle()
        assertTrue(exists("used of"))
    }

    // ---- first run ----

    @Test
    fun theFirstStartExplainsTheDemoWhereToSetALibraryAndThePermission() {
        val world = FakeServices(catalog = demo(), welcomeSeen = false, canInstall = false)
        show(world)
        assertTrue(exists("Welcome to QuestShelf"))
        assertTrue(exists("demo library of free, open-source apps"))
        assertTrue(exists("Install unknown apps"))
        composeRule.onNode(hasText("Got it") and hasClickAction()).performClick()
        composeRule.waitForIdle()
        assertTrue(world.calls.contains("setWelcomeSeen"))
        assertFalse(exists("Welcome to QuestShelf"))
    }

    // ---- the playful lines ----

    @Test
    fun playfulLinesFollowTheSwitchAndSitUnderThePlainLine() {
        val catalog = demo()
        val gallery = game(catalog, "fossify-gallery")
        val world = FakeServices(catalog = catalog, tasks = mapOf(gallery.id to GameTask(gallery, TaskState.Downloading(50, 100, 5_000_000))))
        show(world, QuipConfig(delayMs = 0, rotateMs = 0, seed = 1))
        openTab("Downloads")
        assertTrue(exists("Downloading  ·  50 B of 100 B"))
        assertEquals(1, quips())
        val quip = composeRule.onNodeWithTag(QUIP_TAG, useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        val plain = composeRule.onNode(hasText("Downloading  ·  50 B of 100 B", substring = true), useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        assertTrue("the playful line sits under the plain one", quip.top >= plain.bottom)

        openTab("Settings")
        composeRule.onNodeWithTag("playful-switch").performClick()
        composeRule.waitForIdle()
        assertTrue(world.calls.contains("setPlayfulMessages(false)"))
        openTab("Downloads")
        assertEquals(0, quips())
        assertTrue("the plain line stays", exists("Downloading  ·  50 B of 100 B"))
    }

    @Test
    fun playfulLinesWaitForTheWaitToLast() {
        val catalog = demo()
        val gallery = game(catalog, "fossify-gallery")
        show(FakeServices(catalog = catalog, tasks = mapOf(gallery.id to GameTask(gallery, TaskState.Downloading(50, 100, 5_000_000)))))
        openTab("Downloads")
        assertEquals(0, quips())
        composeRule.mainClock.advanceTimeBy(2_100)
        composeRule.waitForIdle()
        assertEquals(1, quips())
    }

    @Test
    fun forbiddenSurfacesShowNoPlayfulLineEvenWithTheSwitchOn() {
        val catalog = demo()
        val games = catalog.catalog!!.games
        val record = ArchivedApp(
            packageName = "com.lumen.puzzle", label = "Puzzle Rift", versionCode = 1, archivedAt = 0,
            finished = true, keptConfirmed = false, dataFolderBefore = Check.Yes, dataFolder = Check.Unknown,
        )
        val world = FakeServices(
            catalog = catalog,
            tasks = mapOf(
                games[0].id to GameTask(games[0], TaskState.Failed("signed by a different publisher", blocked = true)),
                games[1].id to GameTask(games[1], TaskState.Installing),
                games[2].id to GameTask(games[2], TaskState.ReadyToInstall(dev.questshelf.tasks.ReadyWhy.NoPermission)),
                games[3].id to GameTask(games[3], TaskState.Finishing(FinishStep.RemovingOldData)),
                games[4].id to GameTask(games[4], TaskState.Failed("The download kept failing")),
            ),
            archived = listOf(record),
            archiveProgress = mapOf("com.deepwell.echo" to ArchiveProgress(ArchiveWork.Archiving, "Echo Caverns", 5, 8)),
            // A download is listed, so the page is not "all tidy" (that one may be playful).
            snapshot = StorageSnapshot(100, 50, emptyMap(), listOf(DownloadFolder("old-game", 100)), emptyList(), exactSizes = true),
            helperState = HelperState.WaitingForApproval(now),
            canInstall = false,
        )
        world.notices.show("Could not uninstall Bravo: The system blocked this uninstall")
        show(world, QuipConfig(delayMs = 0, rotateMs = 0, seed = 1))
        for (tab in listOf("Downloads", "Storage", "Settings")) {
            openTab(tab)
            assertEquals("a playful line on $tab", 0, quips())
        }
    }

    @Test
    fun aSuccessNoticeLooksDifferentAndMayCarryAPlayfulLine() {
        val world = FakeServices(catalog = demo())
        world.notices.post("Echo Caverns is installed.", dev.questshelf.NoticeKind.Success, cheer = dev.questshelf.Cheer.Installed)
        show(world, QuipConfig(delayMs = 0, rotateMs = 0, seed = 1))
        assertTrue(exists("Echo Caverns is installed."))
        assertEquals(1, count(hasContentDescription("Success")))
        assertEquals(1, quips())
    }

    @Test
    fun severalNoticesCanBeDismissedAtOnce() {
        val world = FakeServices(catalog = demo())
        world.notices.show("First problem")
        world.notices.show("Second problem")
        show(world)
        assertTrue(exists("1 more"))
        composeRule.onNode(hasText("Dismiss all") and hasClickAction()).performClick()
        composeRule.waitForIdle()
        assertTrue(world.notices.pending.value.isEmpty())
    }

    // ---- refresh and measure show that they run ----

    @Test
    fun storageShowsThatItMeasures() {
        show(FakeServices(catalog = demo(), measuring = true, snapshot = StorageSnapshot(100, 50, emptyMap(), emptyList(), emptyList(), true)))
        openTab("Storage")
        composeRule.onNodeWithTag("storage-refreshing").assertExists()
        assertTrue(exists("Measuring storage…"))
    }

    @Test
    fun storageSaysItLooksForAppsInsteadOfNoApps() {
        show(
            FakeServices(
                catalog = demo(),
                ledgerSource = LedgerSource.None,
                scannedAt = null,
                snapshot = StorageSnapshot(100, 50, emptyMap(), emptyList(), emptyList(), true),
            ),
        )
        openTab("Storage")
        composeRule.onNode(hasScrollAction()).performScrollToNode(hasText("Find an installed app"))
        assertFalse(exists("No sideloaded or store apps found."))
    }

    // ---- Settings ----

    @Test
    fun aCatalogAddressThatIsNotAnAddressCannotBeSaved() {
        val world = FakeServices(catalog = demo())
        show(world)
        openTab("Settings")
        composeRule.onNode(hasSetTextAction()).performTextInput("192.168.1.20/catalog.json")
        composeRule.waitForIdle()
        assertTrue(exists("That isn't an http(s) address"))
        composeRule.onNode(hasText("Save and load") and hasClickAction()).assertIsNotEnabled()
    }

    @Test
    fun theDownloadsPageWhenEmptyLeadsToTheLibrary() {
        show(FakeServices(catalog = demo()))
        openTab("Downloads")
        assertTrue(exists("Nothing is downloading."))
        composeRule.onNode(hasText("Go to Library") and hasClickAction()).performClick()
        composeRule.waitForIdle()
        assertTrue(exists("Search 5 titles"))
    }

    @Test
    fun anUpdatesRowSumsThePlanUpAndKeepsTheDetailsOneClickAway() {
        show(UpdatesWorld.services())
        openTab("Updates")
        composeRule.onNode(hasScrollAction()).performScrollToNode(hasText("Starfall Racers"))
        assertTrue(exists("Downloads 1.1 GB  ·  skips 7.7 GB unchanged"))
        assertFalse(exists("Downloads 1.1 GB: the app (1.1 GB, always in full)"))
    }

    @Test
    fun theMirrorSwitchAsksForThatLibraryAtOnce() {
        val world = FakeServices(catalog = demo())
        show(world)
        openTab("Settings")
        composeRule.onNode(hasScrollAction()).performScrollToNode(hasText("Rookie mirror"))
        composeRule.onNodeWithTag("vrp-switch").performClick()
        composeRule.waitForIdle()
        assertTrue(world.calls.contains("setVrpMirrorEnabled(true)"))
        // Switching library sources is a request to load that source, not a note for the next reload.
        assertTrue(world.calls.contains("catalog.refresh"))
    }

    // ---- B24: no unverified behaviour stated as fact ----

    @Test
    fun settingsSayTheInstallWaitsForTheUserToComeBack() {
        show(FakeServices(catalog = demo()))
        openTab("Settings")
        composeRule.onNode(hasScrollAction()).performScrollToNode(hasText("How installing works"))
        assertTrue(exists("The install itself waits until you come back to QuestShelf"))
    }
}
