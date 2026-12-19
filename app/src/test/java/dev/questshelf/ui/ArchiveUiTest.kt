package dev.questshelf.ui

import android.app.Application
import android.content.ComponentName
import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasAnySibling
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import dev.questshelf.NoticeKind
import dev.questshelf.archive.ArchiveResult
import dev.questshelf.archive.ArchivedApp
import dev.questshelf.archive.Check
import dev.questshelf.archive.NOT_IN_CATALOG_TEXT
import dev.questshelf.archive.notInCatalogText
import dev.questshelf.archive.olderCatalogText
import dev.questshelf.data.AssetCatalogSource
import dev.questshelf.data.CatalogState
import dev.questshelf.install.InstalledApp
import dev.questshelf.install.LedgerSource
import dev.questshelf.privileged.AdbShellHelper
import dev.questshelf.privileged.HelperState
import dev.questshelf.screenshots.FakeServices
import dev.questshelf.storage.AppSize
import dev.questshelf.storage.StorageSnapshot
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

/** Archive mode as the user meets it: Storage page, Library, detail page and Settings, with [FakeServices]. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w1280dp-h800dp-land-hdpi", application = Application::class)
class ArchiveUiTest {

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

    // ---- archiving from the Storage page ----

    @Test
    fun archiveAsksFirstAndSaysWhatGoesAndWhatStays() {
        val world = storageWorld(helper = HelperState.Connected)
        show(world)
        openTab("Storage")
        clickRowButton("Echo Caverns", "Archive")

        assertTrue(inDialog("Archive Echo Caverns?"))
        assertTrue(inDialog("Removed: the app and its large game files"))
        assertTrue(inDialog("This frees about 3.3 GB"))
        assertTrue(inDialog("Kept: its save data, on the headset"))
        assertTrue(inDialog("same or a newer version from the same publisher"))
        assertTrue(inDialog("Some games may ask you to sign in again"))
        assertTrue(inDialog("has not been tried on every headset software version"))
        assertTrue(inDialog("whose saves you could afford to lose"))
        // Saves are kept, never promised to be safe.
        assertFalse(inDialog("safe"))
        assertTrue("opening the dialog archived something", world.calls.none { it.startsWith("archive(") })

        composeRule.onNode(hasText("Cancel") and hasAnyAncestor(isDialog())).performClick()
        composeRule.waitForIdle()
        assertTrue(world.calls.none { it.startsWith("archive(") })
    }

    @Test
    fun archiveFromTheSavedListSaysTheCheckIsStillRunning() {
        val world = storageWorld(helper = HelperState.Connected, ledgerSource = LedgerSource.Saved)
        show(world)
        openTab("Storage")
        clickRowButton("Echo Caverns", "Archive")

        waitForText("still checking which apps are installed")
        assertFalse("the misleading refusal was shown", inDialog("Archive Echo Caverns?"))
        assertEquals(0, composeRule.onAllNodes(hasText("can only archive", substring = true)).fetchSemanticsNodes().size)
        assertTrue(world.calls.none { it.startsWith("archive(") })
    }

    @Test
    fun archiveAfterAFailedCheckSaysSoAndHowToCheckAgain() {
        val world = storageWorld(helper = HelperState.Connected, ledgerSource = LedgerSource.ScanFailed)
        show(world)
        openTab("Storage")
        clickRowButton("Echo Caverns", "Archive")

        waitForText("could not check which apps are installed")
        composeRule.onNodeWithText("refresh button", substring = true).assertExists()
        assertTrue(world.calls.none { it.startsWith("archive(") })
    }

    @Test
    fun confirmingArchivesAndTellsTheOutcome() {
        val world = storageWorld(
            helper = HelperState.Connected,
            archive = { pkg ->
                ArchiveResult.Archived(
                    ArchivedApp(packageName = pkg, label = "Echo Caverns", versionCode = 1, archivedAt = 0, finished = true),
                    "Echo Caverns is archived. Its saves are kept on the headset.",
                )
            },
        )
        show(world)
        openTab("Storage")
        clickRowButton("Echo Caverns", "Archive")
        composeRule.onNode(hasText("Archive") and hasAnyAncestor(isDialog()) and hasClickAction()).performClick()

        waitForText("Echo Caverns is archived. Its saves are kept on the headset.")
        assertTrue(world.calls.contains("archive(com.deepwell.echocaverns)"))
        // A success looks like one (not a warning), and is never joked about (rule 18).
        val notice = world.notices.pending.value.single()
        assertEquals(NoticeKind.Success, notice.kind)
        assertEquals(null, notice.cheer)
    }

    @Test
    fun anArchiveThatRemovedTheAppButCouldNotCheckIsAProblem() {
        val world = storageWorld(
            helper = HelperState.Connected,
            archive = { ArchiveResult.Unverified("Echo Caverns was removed, but QuestShelf could not confirm that its saves were kept.") },
        )
        show(world)
        openTab("Storage")
        clickRowButton("Echo Caverns", "Archive")
        composeRule.onNode(hasText("Archive") and hasAnyAncestor(isDialog()) and hasClickAction()).performClick()

        waitForText("could not confirm that its saves were kept")
        assertEquals(NoticeKind.Problem, world.notices.pending.value.single().kind)
    }

    @Test
    fun aFailedArchiveIsShown() {
        val world = storageWorld(
            helper = HelperState.Connected,
            archive = { ArchiveResult.Failed("Android did not archive Echo Caverns: Failure [DELETE_FAILED_INTERNAL_ERROR]. Nothing was changed.") },
        )
        show(world)
        openTab("Storage")
        clickRowButton("Echo Caverns", "Archive")
        composeRule.onNode(hasText("Archive") and hasAnyAncestor(isDialog()) and hasClickAction()).performClick()

        waitForText("Failure [DELETE_FAILED_INTERNAL_ERROR]")
    }

    @Test
    fun anArchiveThatThrowsIsShownInsteadOfCrashing() {
        val world = storageWorld(helper = HelperState.Connected, archive = { throw IllegalStateException("disk full") })
        show(world)
        openTab("Storage")
        clickRowButton("Echo Caverns", "Archive")
        composeRule.onNode(hasText("Archive") and hasAnyAncestor(isDialog()) and hasClickAction()).performClick()

        waitForText("Could not archive Echo Caverns: disk full")
    }

    @Test
    fun withoutTheHelperArchiveExplainsAndOffersTheSetup() {
        val world = storageWorld(helper = HelperState.NotConnected)
        show(world)
        openTab("Storage")
        clickRowButton("Echo Caverns", "Archive")

        assertTrue(inDialog("Archiving needs the archive helper"))
        assertTrue(inDialog("Without it you can still uninstall normally, but that deletes the saves"))
        composeRule.onNode(hasText("Set up the helper") and hasAnyAncestor(isDialog())).performClick()
        composeRule.waitForIdle()

        // Now on the Settings page, at the helper's card.
        composeRule.onNode(hasScrollAction()).performScrollToNode(hasText("Archive helper (advanced)"))
        composeRule.onNodeWithText("Archive helper (advanced)").assertExists()
        assertTrue(world.calls.none { it.startsWith("archive(") })
    }

    // ---- the archived list ----

    @Test
    fun archivedAppsAreListedWithWhatCanBeDone() {
        val world = storageWorld(helper = HelperState.Connected)
        show(world)
        openTab("Storage")
        scrollTo("Archived, saves kept")

        // In the catalog at the same version: Restore runs the normal install.
        scrollTo("Fossify Gallery")
        clickRowButton("Fossify Gallery", "Restore")
        assertTrue(world.calls.contains("start(fossify-gallery)"))

        // Not in the catalog (and its saves were not confirmed, so it is listed apart).
        scrollTo("Removed, saves not confirmed")
        scrollTo("Puzzle Rift")
        composeRule.onNodeWithText(notInCatalogText(unconfirmedRecord())).assertExists()
        assertEquals(0, composeRule.onAllNodes(hasText(NOT_IN_CATALOG_TEXT)).fetchSemanticsNodes().size)
        assertEquals(0, composeRule.onAllNodes(hasText("Restore") and hasClickAction() and rowOf("Puzzle Rift")).fetchSemanticsNodes().size)

        // The catalog only has an older version.
        scrollTo("Fossify Notes")
        composeRule.onNodeWithText(olderCatalogText(notesRecord(world), 13)).assertExists()
        assertEquals(0, composeRule.onAllNodes(hasText("Restore") and hasClickAction() and rowOf("Fossify Notes")).fetchSemanticsNodes().size)

        // A check that was not positive is noted.
        composeRule.onNodeWithText("QuestShelf could not confirm that its saves were kept.").assertExists()
    }

    @Test
    fun deleteKeptDataAsksFirstAndWarnsItIsForGood() {
        val world = storageWorld(
            helper = HelperState.Connected,
            deleteKept = { ArchiveResult.KeptDataDeleted("The kept data of Puzzle Rift is deleted.") },
        )
        show(world)
        openTab("Storage")
        scrollTo("Puzzle Rift")
        clickRowButton("Puzzle Rift", "Delete kept data")

        assertTrue(inDialog("Delete the kept data of Puzzle Rift?"))
        assertTrue(inDialog("gone for good"))
        assertTrue(world.calls.none { it.startsWith("deleteKeptData") })

        composeRule.onNode(hasText("Delete") and hasAnyAncestor(isDialog()) and hasClickAction()).performClick()
        waitForText("The kept data of Puzzle Rift is deleted.")
        assertTrue(world.calls.contains("deleteKeptData(com.lumenstudio.puzzlerift)"))
        val notice = world.notices.pending.value.single()
        assertEquals(NoticeKind.Success, notice.kind)
        assertEquals(null, notice.cheer)
    }

    @Test
    fun deleteKeptDataWithoutTheHelperExplains() {
        val world = storageWorld(helper = HelperState.Failed(AdbShellHelper.NOT_LISTENING))
        show(world)
        openTab("Storage")
        scrollTo("Puzzle Rift")
        clickRowButton("Puzzle Rift", "Delete kept data")

        assertTrue(inDialog("Deleting kept data needs the archive helper"))
        assertTrue(world.calls.none { it.startsWith("deleteKeptData") })
    }

    // ---- library and detail page ----

    @Test
    fun anArchivedTitleShowsAsArchivedAndCanBeRestored() {
        val world = storageWorld(helper = HelperState.NotConnected)
        show(world)
        // The card is one merged node holding all its texts.
        composeRule.onNode(hasText("Fossify Gallery") and hasText("Archived, saves kept")).assertExists()

        composeRule.onNodeWithText("Fossify Gallery").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Archived build 50, saves kept on the headset", substring = true).assertExists()
        // Restore needs no helper: it is the normal install.
        composeRule.onNode(hasText("Restore", substring = true) and hasClickAction()).performClick()
        assertTrue(world.calls.contains("start(fossify-gallery)"))
    }

    @Test
    fun anUnconfirmedArchiveIsNeverDescribedAsKept() {
        val world = storageWorld(helper = HelperState.Connected, galleryConfirmed = false)
        show(world)
        composeRule.onNode(hasText("Fossify Gallery") and hasText("Removed, saves not confirmed")).assertExists()
        // Fossify Notes is confirmed and still says so; Fossify Gallery must not.
        assertEquals(0, composeRule.onAllNodes(hasText("Fossify Gallery") and hasText("saves kept", substring = true)).fetchSemanticsNodes().size)

        composeRule.onNodeWithText("Fossify Gallery").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Build 50 was removed", substring = true).assertExists()
        composeRule.onNodeWithText("QuestShelf could not confirm that its saves were kept", substring = true).assertExists()
        // (The library underneath stays composed; its cards say "Archived, saves kept", never this.)
        assertEquals(0, composeRule.onAllNodes(hasText("saves kept on the headset", substring = true)).fetchSemanticsNodes().size)
        // Restoring is still offered: if the saves were kept, a reinstall brings them back.
        composeRule.onNode(hasText("Restore", substring = true) and hasClickAction()).assertExists()
    }

    @Test
    fun theStorageListHeadsUnconfirmedArchivesApart() {
        // Only Puzzle Rift is unconfirmed here.
        show(storageWorld(helper = HelperState.Connected))
        openTab("Storage")
        scrollTo("Archived, saves kept")
        scrollTo("Removed, saves not confirmed")
        composeRule.onNodeWithText("could not confirm that their saves were kept", substring = true).assertExists()
    }

    @Test
    fun anOlderCatalogVersionExplainsInsteadOfOfferingRestore() {
        val world = storageWorld(helper = HelperState.Connected)
        show(world)
        composeRule.onNodeWithText("Fossify Notes").performClick()
        composeRule.waitForIdle()

        composeRule.onNodeWithText(olderCatalogText(notesRecord(world), 13)).assertExists()
        assertEquals(0, composeRule.onAllNodes(hasText("Restore", substring = true) and hasClickAction()).fetchSemanticsNodes().size)
        // No Download button either (the rail's "Downloads" tab is not one).
        val download = hasText("Download") or hasText("Download  ·", substring = true)
        assertEquals(0, composeRule.onAllNodes(download and hasClickAction()).fetchSemanticsNodes().size)
    }

    // ---- settings ----

    @Test
    fun theHelperCardConnectsAndExplainsTheSetup() {
        val world = storageWorld(helper = HelperState.NotConnected)
        show(world)
        openTab("Settings")
        composeRule.onNode(hasScrollAction()).performScrollToNode(hasText("Connect"))

        composeRule.onNodeWithText("adb tcpip 5555").assertExists()
        composeRule.onNodeWithText("Do this again after every headset restart", substring = true).assertExists()
        composeRule.onNodeWithText("Allow USB debugging?", substring = true).assertExists()
        composeRule.onNodeWithText("QuestShelf works without it, with normal uninstall only", substring = true).assertExists()
        composeRule.onNodeWithText("Not connected.").assertExists()

        composeRule.onNode(hasText("Connect") and hasClickAction()).performClick()
        assertTrue(world.calls.contains("helper.connect"))
    }

    @Test
    fun aConnectedHelperCanBeDisconnected() {
        val world = storageWorld(helper = HelperState.Connected)
        show(world)
        openTab("Settings")
        composeRule.onNode(hasScrollAction()).performScrollToNode(hasText("Disconnect"))
        composeRule.onNodeWithText("Connected", substring = true).assertExists()
        composeRule.onNode(hasText("Disconnect") and hasClickAction()).performClick()
        assertTrue(world.calls.contains("helper.disconnect"))
    }

    @Test
    fun theHelperStateIsSpelledOut() {
        assertEquals("Not connected.", helperStatusText(HelperState.NotConnected))
        assertTrue(helperStatusText(HelperState.WaitingForApproval(0)).contains("Allow USB debugging?"))
        assertTrue(helperStatusText(HelperState.WaitingForApproval(0)).contains("Always allow"))
        assertEquals(
            "Not connected. ${AdbShellHelper.NOT_LISTENING}",
            helperStatusText(HelperState.Failed(AdbShellHelper.NOT_LISTENING)),
        )
        assertEquals(
            "Not connected. ${AdbShellHelper.START_NOT_LISTENING}",
            helperStatusText(HelperState.NotConnectedAtStart(AdbShellHelper.START_NOT_LISTENING)),
        )
    }

    @Test
    fun aQuietTryAtStartThatFoundNoHelperGivesCalmAdviceAndAConnectButton() {
        val world = storageWorld(helper = HelperState.NotConnectedAtStart(AdbShellHelper.START_NOT_LISTENING))
        show(world)
        openTab("Settings")
        composeRule.onNode(hasScrollAction()).performScrollToNode(hasText("Connect"))
        composeRule.onNodeWithText("This is normal after a headset restart", substring = true).assertExists()
        assertEquals(0, composeRule.onAllNodes(hasText("is not listening", substring = true)).fetchSemanticsNodes().size)
        composeRule.onNode(hasText("Connect") and hasClickAction()).performClick()
        assertTrue(world.calls.contains("helper.connect"))
    }

    // ---- helpers ----

    /** A row (a node with a click target) that also contains [label] somewhere. */
    private fun rowOf(label: String): SemanticsMatcher = hasAnySibling(hasText(label) or hasAnyDescendant(hasText(label)))

    private fun clickRowButton(label: String, button: String) {
        // Scrolled to the button itself, so it is fully on screen when it is pressed.
        composeRule.onNode(hasScrollAction()).performScrollToNode(hasText(button) and rowOf(label))
        composeRule.onNode(hasText(button) and hasClickAction() and rowOf(label)).performClick()
        composeRule.waitForIdle()
    }

    private fun scrollTo(text: String) {
        composeRule.onNode(hasScrollAction()).performScrollToNode(hasText(text))
        composeRule.waitForIdle()
    }

    private fun inDialog(text: String) =
        composeRule.onAllNodes(hasText(text, substring = true) and hasAnyAncestor(isDialog()))
            .fetchSemanticsNodes().isNotEmpty()

    private fun waitForText(text: String) {
        composeRule.waitUntil(5_000) {
            composeRule.onAllNodes(hasText(text, substring = true)).fetchSemanticsNodes().isNotEmpty()
        }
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

    private fun openTab(label: String) {
        composeRule.onNode(hasText(label) and hasClickAction()).performClick()
        composeRule.waitForIdle()
    }

    private fun demoCatalog(): CatalogState {
        val source = AssetCatalogSource(RuntimeEnvironment.getApplication(), "demo_catalog.json")
        return CatalogState(catalog = runBlocking { source.load() }, sourceLabel = source.label)
    }

    /** Any record whose saves were not confirmed; the wording depends on nothing else. */
    private fun unconfirmedRecord() =
        ArchivedApp(packageName = "com.lumenstudio.puzzlerift", label = "Puzzle Rift", versionCode = 7, archivedAt = 0, finished = true)

    /** Fossify Notes's archive record (confirmed, build 20; the catalog has build 13). */
    private fun notesRecord(world: FakeServices) = world.archive.archived.value.first { it.label == "Fossify Notes" }

    private fun storageWorld(
        helper: HelperState,
        archive: (String) -> ArchiveResult = { ArchiveResult.Refused("Not prepared") },
        deleteKept: (String) -> ArchiveResult = { ArchiveResult.Refused("Not prepared") },
        galleryConfirmed: Boolean = true,
        ledgerSource: LedgerSource = LedgerSource.Fresh,
    ): FakeServices {
        val mb = 1024L * 1024
        val apps = listOf(
            InstalledApp("com.deepwell.echocaverns", "Echo Caverns", "1.0", 1),
            InstalledApp("com.tinyplanet.orbitgolf", "Orbit Golf", "1.0", 1),
        )
        fun record(pkg: String, label: String, version: Long, confirmed: Boolean = true) = ArchivedApp(
            packageName = pkg,
            label = label,
            versionCode = version,
            archivedAt = 1_766_102_400_000,
            freedBytes = 2_000 * mb,
            finished = true,
            keptConfirmed = confirmed,
            dataFolderBefore = Check.Yes,
            dataFolder = Check.Yes,
            obbRemoved = true,
        )
        return FakeServices(
            catalog = demoCatalog(),
            versions = apps.associate { it.packageName to it.versionCode },
            apps = apps,
            snapshot = StorageSnapshot(
                totalBytes = 100_000 * mb,
                freeBytes = 60_000 * mb,
                appSizes = mapOf(
                    "com.deepwell.echocaverns" to AppSize(appBytes = 400 * mb, dataBytes = 0, obbBytes = 3_000 * mb, exact = false),
                    "com.tinyplanet.orbitgolf" to AppSize(appBytes = 640 * mb, dataBytes = 0, obbBytes = 0, exact = false),
                ),
                downloads = emptyList(),
                leftovers = emptyList(),
                exactSizes = false,
            ),
            archived = listOf(
                record("org.fossify.gallery", "Fossify Gallery", 50, confirmed = galleryConfirmed),
                record("com.lumenstudio.puzzlerift", "Puzzle Rift", 7, confirmed = false),
                record("org.fossify.notes", "Fossify Notes", 20),
            ),
            helperState = helper,
            archiveResult = archive,
            deleteKeptResult = deleteKept,
            ledgerSource = ledgerSource,
        )
    }
}
