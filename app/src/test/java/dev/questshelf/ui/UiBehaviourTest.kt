package dev.questshelf.ui

import android.app.Application
import android.content.ComponentName
import android.content.ContextWrapper
import android.content.Intent
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasAnySibling
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.unit.dp
import com.github.takahirom.roborazzi.ExperimentalRoborazziApi
import com.github.takahirom.roborazzi.RoborazziOptions
import com.github.takahirom.roborazzi.RoborazziTaskType
import com.github.takahirom.roborazzi.captureRoboImage
import dev.questshelf.data.AssetCatalogSource
import dev.questshelf.data.CatalogState
import dev.questshelf.install.InstallResult
import dev.questshelf.install.InstalledApp
import dev.questshelf.install.LedgerSource
import dev.questshelf.screenshots.FakeServices
import dev.questshelf.storage.AppSize
import dev.questshelf.storage.LeftoverData
import dev.questshelf.storage.StorageSnapshot
import dev.questshelf.tasks.GameTask
import dev.questshelf.tasks.TaskState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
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
import org.junit.rules.TemporaryFolder
import java.io.IOException
import javax.imageio.ImageIO
import kotlin.math.abs

/** What the user sees after an action, using the real screens with [FakeServices]. Nothing is saved as a picture. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w1280dp-h800dp-land-hdpi", application = Application::class)
class UiBehaviourTest {

    private val composeRule = createAndroidComposeRule<ComponentActivity>()

    private val registerHostActivity = object : TestWatcher() {
        override fun starting(description: Description) {
            val app = RuntimeEnvironment.getApplication()
            shadowOf(app.packageManager).addActivityIfNotPresent(ComponentName(app, ComponentActivity::class.java))
        }
    }

    @get:Rule
    val rules: RuleChain = RuleChain.outerRule(registerHostActivity).around(composeRule)

    @get:Rule
    val temp = TemporaryFolder()

    private var services: FakeServices? = null

    @After
    fun tearDown() {
        services?.close()
    }

    // ---- uninstall results reach the user ----

    @Test
    fun aFailedUninstallIsShown() {
        val world = installedWorld { InstallResult.Failure("The system blocked this uninstall") }
        uninstallFileManagerFromItsPage(world)

        waitForText("Could not uninstall Fossify File Manager")
        composeRule.onNodeWithText("The system blocked this uninstall", substring = true).assertExists()
    }

    @Test
    fun aCancelledUninstallStaysSilent() {
        val world = installedWorld { InstallResult.Cancelled }
        uninstallFileManagerFromItsPage(world)

        composeRule.waitUntil(5_000) { world.calls.contains("uninstall(org.fossify.filemanager)") }
        Thread.sleep(300)
        composeRule.waitForIdle()
        assertEquals(emptyList<Any>(), world.notices.pending.value)
    }

    @Test
    fun anUninstallThatThrowsIsShownInsteadOfCrashing() {
        val world = installedWorld { throw IllegalStateException("The package service is not answering") }
        uninstallFileManagerFromItsPage(world)

        waitForText("Could not uninstall Fossify File Manager")
    }

    @Test
    fun aNoticeGoesAwayWhenDismissed() {
        val world = installedWorld { InstallResult.Failure("No") }
        uninstallFileManagerFromItsPage(world)
        waitForText("Could not uninstall Fossify File Manager")

        composeRule.onNode(hasText("OK") and hasClickAction()).performClick()
        composeRule.waitForIdle()
        assertEquals(0, composeRule.onAllNodes(hasText("Could not uninstall", substring = true)).fetchSemanticsNodes().size)
        assertTrue(world.notices.pending.value.isEmpty())
    }

    @Test
    fun aFailedUninstallFromTheStoragePageIsShown() {
        val world = storageWorld(uninstall = { InstallResult.Failure("Blocked") })
        show(world)
        openTab("Storage")
        composeRule.onNode(hasScrollAction()).performScrollToNode(hasText("Alpha"))
        // The row's own Uninstall button (Alpha is the largest, so the first row).
        composeRule.onAllNodes(hasText("Uninstall") and hasClickAction())[0].performClick()
        composeRule.waitForIdle()
        composeRule.onNode(hasText("Uninstall") and hasAnyAncestor(isDialog()) and hasClickAction()).performClick()

        waitForText("Could not uninstall")
    }

    @Test
    fun aRefusedLeftoverDeleteIsExplained() {
        val world = storageWorld(
            deleteLeftoverFailure = IOException("the list of installed apps is not ready, so nothing was deleted"),
        )
        show(world)
        openTab("Storage")
        composeRule.onNode(hasText("Delete") and hasClickAction() and hasAnySibling(hasText("com.old.game"))).performClick()
        composeRule.waitForIdle()
        composeRule.onNode(hasText("Delete") and hasAnyAncestor(isDialog()) and hasClickAction()).performClick()

        waitForText("Could not delete the leftover data of com.old.game: the list of installed apps is not ready")
    }

    // ---- system screens the headset may not have ----

    /** From now on, starting an activity that nothing handles throws, as on a real device. */
    private fun withoutSystemScreens() {
        shadowOf(RuntimeEnvironment.getApplication()).checkActivities(true)
    }

    private val installScreenMissing = "The \"Install unknown apps\" screen could not be opened"
    private val usageScreenMissing = "The usage access screen could not be opened"

    @Test
    fun aMissingInstallPermissionScreenIsExplainedFromTheLibraryBanner() {
        withoutSystemScreens()
        show(installedWorld(canInstall = false) { InstallResult.Cancelled })
        composeRule.onNode(hasText("Open setting") and hasClickAction()).performClick()

        waitForText(installScreenMissing)
        composeRule.onNodeWithText("adb shell appops set dev.questshelf REQUEST_INSTALL_PACKAGES allow", substring = true)
            .assertExists()
    }

    @Test
    fun aMissingInstallPermissionScreenIsExplainedFromTheInstallButton() {
        withoutSystemScreens()
        val catalog = demoCatalog()
        val notes = catalog.catalog!!.games.first { it.id == "fossify-notes" }
        val world = FakeServices(
            catalog = catalog,
            tasks = mapOf(notes.id to GameTask(notes, TaskState.ReadyToInstall())),
            canInstall = false,
        )
        show(world)
        composeRule.onNodeWithText("Fossify Notes").performClick()
        composeRule.waitForIdle()
        composeRule.onNode(hasText("Install") and hasClickAction()).performClick()

        waitForText(installScreenMissing)
        assertTrue("nothing may be installed without the permission", world.calls.none { it.startsWith("start(") })
    }

    @Test
    fun aMissingInstallPermissionScreenIsExplainedOnTheSettingsPage() {
        withoutSystemScreens()
        show(installedWorld(canInstall = false, usageAccess = true) { InstallResult.Cancelled })
        openTab("Settings")
        composeRule.onNode(hasText("Allow") and hasClickAction()).performClick()

        waitForText(installScreenMissing)
    }

    @Test
    fun aMissingUsageAccessScreenIsExplainedOnTheSettingsPage() {
        withoutSystemScreens()
        show(installedWorld(canInstall = true, usageAccess = false) { InstallResult.Cancelled })
        openTab("Settings")
        composeRule.onNode(hasText("Allow") and hasClickAction()).performClick()

        waitForText(usageScreenMissing)
        composeRule.onNodeWithText("adb shell appops set dev.questshelf GET_USAGE_STATS allow", substring = true).assertExists()
    }

    @Test
    fun aMissingUsageAccessScreenIsExplainedOnTheStoragePage() {
        withoutSystemScreens()
        show(storageWorld())
        openTab("Storage")
        composeRule.onNode(hasText("Allow") and hasClickAction()).performClick()

        waitForText(usageScreenMissing)
    }

    @Test
    fun anyOtherFailureToOpenASystemScreenIsExplainedToo() {
        val world = FakeServices(catalog = demoCatalog())
        services = world
        val refusing = object : ContextWrapper(RuntimeEnvironment.getApplication()) {
            override fun startActivity(intent: Intent?) { throw IllegalArgumentException("Unknown URI") }
        }

        openSystemScreen(refusing, world, SystemScreen.UsageAccess)

        val messages = world.notices.pending.value.map { it.message }
        assertEquals(1, messages.size)
        assertTrue(messages.single(), messages.single().startsWith(usageScreenMissing))
    }

    @Test
    fun aCancellationWhileOpeningASystemScreenIsNotTurnedIntoANotice() {
        val world = FakeServices(catalog = demoCatalog())
        services = world
        val cancelled = object : ContextWrapper(RuntimeEnvironment.getApplication()) {
            override fun startActivity(intent: Intent?) { throw CancellationException("stopped") }
        }

        try {
            openSystemScreen(cancelled, world, SystemScreen.InstallUnknownApps)
            fail("the cancellation was swallowed")
        } catch (e: CancellationException) {
            // Expected.
        }
        assertTrue(world.notices.pending.value.isEmpty())
    }

    // ---- an app that cannot be started ----

    @Test
    fun anAppThatCannotBeStartedSaysSoOnItsPage() {
        val world = installedWorld(launchable = { false }) { InstallResult.Cancelled }
        show(world)
        composeRule.onNodeWithText("Fossify File Manager").performClick()
        composeRule.waitForIdle()
        composeRule.onNode(hasText("Open") and hasClickAction()).performClick()

        waitForText("Could not open Fossify File Manager")
        assertTrue(world.calls.contains("launch(org.fossify.filemanager)"))
    }

    @Test
    fun anAppThatCannotBeStartedSaysSoOnTheStoragePage() {
        val world = storageWorld(launchable = { false })
        show(world)
        openTab("Storage")
        composeRule.onNode(hasScrollAction()).performScrollToNode(hasText("Alpha"))
        composeRule.onNode(hasText("Open") and hasClickAction() and hasAnySibling(hasText("Alpha"))).performClick()

        waitForText("Could not open Alpha")
    }

    @Test
    fun anAppThatStartsSaysNothing() {
        val world = storageWorld()
        show(world)
        openTab("Storage")
        composeRule.onNode(hasScrollAction()).performScrollToNode(hasText("Alpha"))
        composeRule.onNode(hasText("Open") and hasClickAction() and hasAnySibling(hasText("Alpha"))).performClick()
        composeRule.waitForIdle()

        assertTrue(world.calls.contains("launch(com.example.alpha)"))
        assertTrue(world.notices.pending.value.isEmpty())
    }

    // ---- rows from a list that was not checked in this run ----

    @Test
    fun uninstallFromTheSavedListSaysTheCheckIsStillRunning() {
        val world = storageWorld(ledgerSource = LedgerSource.Saved)
        show(world)
        openTab("Storage")
        composeRule.onNode(hasScrollAction()).performScrollToNode(hasText("Alpha"))
        composeRule.onNode(hasText("Uninstall") and hasClickAction() and hasAnySibling(hasText("Alpha"))).performClick()
        composeRule.waitForIdle()

        waitForText("still checking which apps are installed")
        assertFalse("a dialog was opened", inDialog("Uninstall Alpha?"))
        assertTrue(world.calls.none { it.startsWith("uninstall(") })
    }

    @Test
    fun uninstallSelectedAfterAFailedCheckSaysHowToCheckAgain() {
        val world = storageWorld(ledgerSource = LedgerSource.ScanFailed, scanError = "package service not answering")
        show(world)
        openTab("Storage")
        tickApp("Echo Caverns")
        composeRule.onNodeWithText("Uninstall selected").performClick()
        composeRule.waitForIdle()

        waitForText("could not check which apps are installed")
        val notice = world.notices.pending.value.single().message
        assertTrue(notice, notice.contains("(package service not answering)"))
        assertTrue(notice, notice.contains("will not uninstall Echo Caverns"))
        assertTrue(notice, notice.contains("refresh button"))
        assertFalse(inDialog("Uninstall Echo Caverns?"))
        assertTrue(world.calls.none { it.startsWith("uninstall(") })
    }

    @Test
    fun uninstallOnAGamesPageFromTheSavedListSaysTheCheckIsStillRunning() {
        val world = installedWorld(ledgerSource = LedgerSource.Saved) { InstallResult.Cancelled }
        uninstallFileManagerFromItsPage(world)

        waitForText("still checking which apps are installed")
        assertTrue(world.calls.none { it.startsWith("uninstall(") })
    }

    @Test
    fun uninstallFromAFreshListStillAsksFirst() {
        show(storageWorld())
        openTab("Storage")
        composeRule.onNode(hasScrollAction()).performScrollToNode(hasText("Alpha"))
        composeRule.onNode(hasText("Uninstall") and hasClickAction() and hasAnySibling(hasText("Alpha"))).performClick()
        composeRule.waitForIdle()

        assertTrue(inDialog("Uninstall Alpha?"))
    }

    // ---- uninstall dialog names what goes ----

    @Test
    fun theUninstallDialogNamesTheApps() {
        show(storageWorld())
        openTab("Storage")
        tickApp("Echo Caverns")
        tickApp("Orbit Golf")
        composeRule.onNodeWithText("Uninstall selected").performClick()
        composeRule.waitForIdle()

        assertTrue(inDialog("Echo Caverns"))
        assertTrue(inDialog("Orbit Golf"))
    }

    @Test
    fun aLongUninstallListIsCut() {
        show(storageWorld())
        openTab("Storage")
        listOf("Alpha", "Bravo", "Charlie", "Delta", "Echo Caverns", "Foxtrot", "Orbit Golf").forEach { tickApp(it) }
        composeRule.onNodeWithText("Uninstall selected").performClick()
        composeRule.waitForIdle()

        assertTrue(inDialog("Alpha"))
        assertTrue(inDialog("and 2 more"))
        assertFalse(inDialog("Orbit Golf"))
    }

    // ---- small UI details ----

    @Test
    @Config(qualifiers = "w1280dp-h1540dp-port-hdpi") // Tall enough to show every app row.
    fun storageRowsLeaveOutEmptyParts() {
        show(storageWorld())
        openTab("Storage")
        composeRule.onNodeWithText("Orbit Golf").assertExists()
        assertEquals(0, composeRule.onAllNodes(hasText(" 0 B", substring = true)).fetchSemanticsNodes().size)
        composeRule.onNodeWithText("App 640 MB").assertExists()
        composeRule.onNodeWithText("App 400 MB  ·  Game data", substring = true).assertExists()
    }

    @Test
    fun tagsOnTheDetailPageAreNotButtons() {
        show(installedWorld { InstallResult.Cancelled })
        composeRule.onNodeWithText("Fossify Gallery").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("photos").assertExists()
        assertEquals(0, composeRule.onAllNodes(hasText("photos") and hasClickAction()).fetchSemanticsNodes().size)
    }

    @Test
    fun settingsNameTheDemoCatalogInASentence() {
        show(installedWorld { InstallResult.Cancelled })
        openTab("Settings")
        composeRule.onNodeWithText("5 titles from the built-in demo catalog").assertExists()
    }

    @Test
    fun theDownloadsRailItemHasARealIconThatTheBadgeLeavesVisible() {
        assertEquals("Download", Tab.Downloads.icon.name)
        assertEquals("Storage", Tab.Storage.icon.name)

        val world = installedWorld { InstallResult.Cancelled }
        show(world)
        val icon = composeRule.onNodeWithTag("rail-icon-Downloads", useUnmergedTree = true).bounds()
        val badge = composeRule.onNodeWithTag("rail-badge", useUnmergedTree = true).bounds()
        // The drawn arrow sits in the middle 14 x 17 of the 24 x 24 icon box.
        val scale = icon.width / 24f
        val glyph = Rect(icon.left + 5 * scale, icon.top + 3 * scale, icon.left + 19 * scale, icon.top + 20 * scale)
        assertFalse("badge $badge covers the icon $glyph", glyph.overlaps(badge))
    }

    // RoborazziOptions(taskType = ...) is experimental; it captures without Roborazzi's Gradle plugin.
    @OptIn(ExperimentalRoborazziApi::class)
    @Test
    fun progressBarsUseANeutralTrack() {
        // TaskProgress reads the installed list and the archive records from the services.
        val world = FakeServices(catalog = CatalogState())
        services = world
        composeRule.setContent {
            QuestShelfTheme {
                CompositionLocalProvider(LocalContainer provides world) {
                    Box(Modifier.width(400.dp).testTag("progress")) {
                        val game = dev.questshelf.data.Game(id = "g", title = "G", packageName = "com.example.g")
                        TaskProgress(GameTask(game, TaskState.Downloading(doneBytes = 25, totalBytes = 100, bytesPerSecond = 0)))
                    }
                }
            }
        }
        composeRule.waitForIdle()
        val file = temp.newFile("progress.png")
        composeRule.onNodeWithTag("progress")
            .captureRoboImage(file, RoborazziOptions(taskType = RoborazziTaskType.Record))
        val image = ImageIO.read(file)
        // The bar is the first 4 dp (6 px at this density); look at the unfilled part, three quarters along.
        val track = Color(image.getRGB((image.width * 0.75f).toInt(), 3))
        assertFalse("track is the theme's green ($track)", track.isNear(Color(0xFF214F41)))
        assertTrue("track is $track", track.isNear(Color(0xFF2A323C)))
    }

    // ---- helpers ----

    private fun Color.isNear(other: Color) =
        abs(red - other.red) < 0.03f && abs(green - other.green) < 0.03f && abs(blue - other.blue) < 0.03f

    private fun SemanticsNodeInteraction.bounds(): Rect = fetchSemanticsNode().boundsInRoot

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

    private fun tickApp(label: String) {
        composeRule.onNode(hasScrollAction()).performScrollToNode(hasText(label))
        composeRule.onNode(isToggleable() and hasAnySibling(hasText(label))).performClick()
        composeRule.waitForIdle()
    }

    private fun uninstallFileManagerFromItsPage(world: FakeServices) {
        show(world)
        composeRule.onNodeWithText("Fossify File Manager").performClick()
        composeRule.waitForIdle()
        composeRule.onNode(hasText("Uninstall") and hasClickAction()).performClick()
        composeRule.waitForIdle()
        // The game's page asks first, like the Storage page; confirm when it does.
        val dialog = hasText("Uninstall") and hasAnyAncestor(isDialog()) and hasClickAction()
        if (composeRule.onAllNodes(dialog).fetchSemanticsNodes().isNotEmpty()) {
            composeRule.onNode(dialog).performClick()
            composeRule.waitForIdle()
        }
    }

    private fun demoCatalog(): CatalogState {
        val source = AssetCatalogSource(RuntimeEnvironment.getApplication(), "demo_catalog.json")
        return CatalogState(catalog = runBlocking { source.load() }, sourceLabel = source.label)
    }

    /** The demo library with Fossify File Manager installed at the catalog's version, and one download running. */
    private fun installedWorld(
        canInstall: Boolean = true,
        usageAccess: Boolean = false,
        launchable: (String) -> Boolean = { true },
        ledgerSource: LedgerSource = LedgerSource.Fresh,
        uninstall: (String) -> InstallResult,
    ): FakeServices {
        val catalog = demoCatalog()
        val gallery = catalog.catalog!!.games.first { it.id == "fossify-gallery" }
        return FakeServices(
            catalog = catalog,
            versions = mapOf("org.fossify.filemanager" to 17L),
            tasks = mapOf(gallery.id to GameTask(gallery, TaskState.Downloading(1_000_000, gallery.totalBytes, 0))),
            canInstall = canInstall,
            usageAccess = usageAccess,
            uninstallResult = uninstall,
            launchable = launchable,
            ledgerSource = ledgerSource,
        )
    }

    private fun storageWorld(
        uninstall: (String) -> InstallResult = { InstallResult.Cancelled },
        deleteLeftoverFailure: Exception? = null,
        launchable: (String) -> Boolean = { true },
        ledgerSource: LedgerSource = LedgerSource.Fresh,
        scanError: String? = null,
    ): FakeServices {
        val mb = 1024L * 1024
        val apps = listOf(
            Triple("com.example.alpha", "Alpha", 900 * mb),
            Triple("com.example.bravo", "Bravo", 800 * mb),
            Triple("com.example.charlie", "Charlie", 700 * mb),
            Triple("com.example.delta", "Delta", 650 * mb),
            Triple("com.deepwell.echocaverns", "Echo Caverns", 400 * mb),
            Triple("com.example.foxtrot", "Foxtrot", 300 * mb),
            Triple("com.tinyplanet.orbitgolf", "Orbit Golf", 640 * mb),
        )
        val installed = apps.map { (pkg, label, _) -> InstalledApp(pkg, label, "1.0", 1) }
        return FakeServices(
            catalog = demoCatalog(),
            versions = installed.associate { it.packageName to it.versionCode },
            apps = installed,
            snapshot = StorageSnapshot(
                totalBytes = 100_000 * mb,
                freeBytes = 60_000 * mb,
                appSizes = apps.associate { (pkg, _, bytes) ->
                    // Echo Caverns has game data; the rest only the app.
                    val obb = if (pkg == "com.deepwell.echocaverns") 3_000 * mb else 0L
                    pkg to AppSize(appBytes = bytes, dataBytes = 0, obbBytes = obb, exact = false)
                },
                downloads = emptyList(),
                leftovers = listOf(LeftoverData("com.old.game", 500 * mb)),
                exactSizes = false,
            ),
            uninstallResult = uninstall,
            deleteLeftoverFailure = deleteLeftoverFailure,
            launchable = launchable,
            ledgerSource = ledgerSource,
            scanError = scanError,
        )
    }
}
