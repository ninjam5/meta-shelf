package dev.questshelf.screenshots

import android.app.Application
import android.content.ComponentName
import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasAnySibling
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import com.github.takahirom.roborazzi.ExperimentalRoborazziApi
import com.github.takahirom.roborazzi.RoborazziOptions
import com.github.takahirom.roborazzi.RoborazziTaskType
import com.github.takahirom.roborazzi.captureScreenRoboImage
import dev.questshelf.archive.ArchivedApp
import dev.questshelf.archive.Check
import dev.questshelf.data.AssetCatalogSource
import dev.questshelf.data.CatalogState
import dev.questshelf.install.InstalledApp
import dev.questshelf.privileged.AdbShellHelper
import dev.questshelf.privileged.HelperState
import dev.questshelf.storage.AppSize
import dev.questshelf.storage.DownloadFolder
import dev.questshelf.storage.LeftoverData
import dev.questshelf.storage.StorageSnapshot
import dev.questshelf.tasks.GameTask
import dev.questshelf.tasks.TaskState
import dev.questshelf.ui.AppRoot
import dev.questshelf.ui.LocalContainer
import dev.questshelf.ui.QuestShelfTheme
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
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
import java.awt.Color
import java.awt.GradientPaint
import java.awt.image.BufferedImage
import java.io.File
import javax.imageio.ImageIO

/**
 * Renders the real screens (inside [AppRoot]) to PNG files in docs/screenshots.
 *
 * The window is a Quest panel: 1280 x 800 dp at 1.5x density (1920 x 1200 px). State comes
 * from [FakeServices]; navigation, typing and ticking are done the way a user would, by
 * clicking and typing into the UI.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = PANEL, application = Application::class)
class ScreenshotTest {

    private val composeRule = createAndroidComposeRule<ComponentActivity>()

    // The app does not declare a plain ComponentActivity, so tell Robolectric about one
    // before the compose rule starts it. Nothing is added to the app's own manifest.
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

    @Test
    fun library() {
        show(libraryWorld())
        composeRule.onNodeWithText("Fossify Music Player").assertExists()
        capture("01-library.png")
    }

    @Test
    fun librarySearch() {
        show(libraryWorld())
        composeRule.onNode(hasSetTextAction()).performTextInput("media")
        composeRule.waitForIdle()
        assertEquals(0, composeRule.onAllNodes(hasText("Fossify Notes")).fetchSemanticsNodes().size)
        capture("02-library-search.png")
    }

    @Test
    fun gameDetailDownloading() {
        show(libraryWorld())
        composeRule.onNodeWithText("Fossify Gallery").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Back").assertExists()
        capture("03-game-detail-downloading.png")
    }

    @Test
    fun downloads() {
        show(downloadsWorld())
        openTab("Downloads")
        capture("04-downloads.png")
    }

    @Test
    @Config(qualifiers = TALL_PANEL)
    fun storage() {
        show(storageWorld())
        openTab("Storage")
        tickApp("Echo Caverns")
        tickApp("Orbit Golf")
        composeRule.onNodeWithText("Uninstall selected").assertExists()
        capture("05-storage.png")
    }

    @Test
    fun storageUninstallDialog() {
        show(storageWorld())
        openTab("Storage")
        tickApp("Echo Caverns")
        tickApp("Orbit Golf")
        composeRule.onNodeWithText("Uninstall selected").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Uninstall 2 apps?").assertExists()
        capture("06-storage-uninstall-dialog.png")
        // Opening the dialog must not uninstall anything by itself.
        assertTrue(services!!.calls.none { it.startsWith("uninstall") })
    }

    @Test
    @Config(qualifiers = TALL_PANEL)
    fun storageArchived() {
        show(archiveWorld(HelperState.Connected))
        openTab("Storage")
        composeRule.onNode(hasScrollAction()).performScrollToNode(hasText("Archived, saves kept"))
        composeRule.onNodeWithText("Archived, saves kept").assertExists()
        composeRule.onNodeWithText("Puzzle Rift").assertExists()
        capture("09-storage-archived.png")
    }

    @Test
    fun storageArchiveDialog() {
        val world = archiveWorld(HelperState.Connected)
        show(world)
        openTab("Storage")
        composeRule.onNode(hasScrollAction()).performScrollToNode(hasText("Echo Caverns"))
        composeRule.onNode(
            hasText("Archive") and hasClickAction() and hasAnySibling(hasText("Echo Caverns")),
        ).performClick()
        composeRule.waitForIdle()
        composeRule.onNode(hasText("Archive Echo Caverns?") and hasAnyAncestor(isDialog())).assertExists()
        capture("10-storage-archive-dialog.png")
        assertTrue(world.calls.none { it.startsWith("archive(") })
    }

    @Test
    @Config(qualifiers = TALL_PANEL)
    fun settingsHelperConnected() {
        show(archiveWorld(HelperState.Connected))
        openTab("Settings")
        composeRule.onNodeWithText("Disconnect").assertExists()
        capture("11-settings-helper-connected.png")
    }

    @Test
    @Config(qualifiers = TALL_PANEL)
    fun settingsHelperNotConnected() {
        show(archiveWorld(HelperState.NotConnected))
        openTab("Settings")
        composeRule.onNodeWithText("Connect").assertExists()
        capture("12-settings-helper-not-connected.png")
    }

    @Test
    @Config(qualifiers = TALL_PANEL)
    fun settingsHelperNotListening() {
        show(archiveWorld(HelperState.Failed(AdbShellHelper.NOT_LISTENING)))
        openTab("Settings")
        composeRule.onNodeWithText("The headset is not listening for the helper", substring = true).assertExists()
        capture("13-settings-helper-not-listening.png")
    }

    @Test
    @Config(qualifiers = TALL_PANEL)
    fun settingsHelperNotConnectedAtStart() {
        show(archiveWorld(HelperState.NotConnectedAtStart(AdbShellHelper.START_NOT_LISTENING)))
        openTab("Settings")
        composeRule.onNodeWithText("This is normal after a headset restart", substring = true).assertExists()
        capture("14-settings-helper-not-connected-at-start.png")
    }

    @Test
    fun settings() {
        show(libraryWorld())
        openTab("Settings")
        capture("07-settings.png")
    }

    @Test
    fun notice() {
        val world = libraryWorld()
        world.notices.show("Could not uninstall Fossify Clock: The system blocked this uninstall")
        show(world)
        composeRule.onNodeWithText("Could not uninstall Fossify Clock", substring = true).assertExists()
        capture("08-notice.png")
    }

    // ---- helpers ----

    private fun show(world: FakeServices) {
        services = world
        composeRule.setContent {
            QuestShelfTheme {
                CompositionLocalProvider(LocalContainer provides world) {
                    AppRoot()
                }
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

    // RoborazziOptions(taskType = ...) is marked experimental; it lets the tests always record
    // without Roborazzi's Gradle plugin.
    @OptIn(ExperimentalRoborazziApi::class)
    private fun capture(name: String) {
        composeRule.waitForIdle()
        val dir = File(
            requireNotNull(System.getProperty("questshelf.screenshotDir")) {
                "Run through Gradle: it sets questshelf.screenshotDir"
            },
        )
        dir.mkdirs()
        captureScreenRoboImage(File(dir, name), RoborazziOptions(taskType = RoborazziTaskType.Record))
    }

    // ---- prepared state ----

    /** The bundled demo catalog, loaded by the app's own loader. */
    private fun demoCatalog(): CatalogState {
        val source = AssetCatalogSource(RuntimeEnvironment.getApplication(), "demo_catalog.json")
        return CatalogState(catalog = runBlocking { source.load() }, sourceLabel = source.label)
    }

    private fun game(catalog: CatalogState, id: String) = catalog.catalog!!.games.first { it.id == id }

    /** Library: one download running, two installed, one with an update, one not installed. */
    private fun libraryWorld(): FakeServices {
        val catalog = demoCatalog()
        val gallery = game(catalog, "fossify-gallery")
        return FakeServices(
            catalog = catalog,
            versions = mapOf(
                "org.fossify.filemanager" to 17L,
                "org.fossify.musicplayer" to 18L,
                "org.fossify.clock" to 10L,
            ),
            tasks = mapOf(
                gallery.id to GameTask(
                    gallery,
                    TaskState.Downloading(doneBytes = 15_400_000, totalBytes = gallery.totalBytes, bytesPerSecond = 270_000),
                ),
            ),
        )
    }

    /** Downloads: one task in each state worth seeing. */
    private fun downloadsWorld(): FakeServices {
        val catalog = demoCatalog()
        fun task(id: String, state: TaskState) = game(catalog, id).let { it.id to GameTask(it, state) }
        val gallery = game(catalog, "fossify-gallery")
        val files = game(catalog, "fossify-file-manager")
        return FakeServices(
            catalog = catalog,
            versions = mapOf("org.fossify.clock" to 10L),
            tasks = mapOf(
                task(
                    "fossify-gallery",
                    TaskState.Downloading(doneBytes = 15_400_000, totalBytes = gallery.totalBytes, bytesPerSecond = 2_350_000),
                ),
                task("fossify-file-manager", TaskState.Paused(doneBytes = 4_200_000, totalBytes = files.totalBytes)),
                task("fossify-music-player", TaskState.ReadyToInstall),
                task(
                    "fossify-notes",
                    TaskState.Failed(
                        "It conflicts with the version already installed (different signature or a downgrade). " +
                            "Uninstall that one first",
                    ),
                ),
                task("fossify-clock", TaskState.Done),
            ),
        )
    }

    /** Storage: a well-used 128 GB headset without usage access, so sizes are estimates. */
    private fun storageWorld(): FakeServices {
        val catalog = demoCatalog()
        val gallery = game(catalog, "fossify-gallery")
        val apps = listOf(
            app("com.nebulaforge.starfall", "Starfall Racers", app = 1.1 * GB, obb = 7.3 * GB),
            app("com.deepwell.echocaverns", "Echo Caverns", app = 0.38 * GB, obb = 3.7 * GB),
            app("com.anvilbeat.rhythmforge", "Rhythm Forge", app = 1.2 * GB),
            app("com.tinyplanet.orbitgolf", "Orbit Golf", app = 640 * MB),
            app("com.lumen.sketch", "Lumen Sketch", app = 230 * MB),
            app("org.fossify.filemanager", "Fossify File Manager", app = 12 * MB),
            app("org.fossify.clock", "Fossify Clock", app = 9.6 * MB),
        )
        return FakeServices(
            catalog = catalog,
            versions = apps.associate { it.first.packageName to it.first.versionCode },
            apps = apps.map { it.first },
            tasks = mapOf(gallery.id to GameTask(gallery, TaskState.Paused(15_400_000, gallery.totalBytes))),
            snapshot = StorageSnapshot(
                totalBytes = (119.2 * GB).toLong(),
                freeBytes = (78.5 * GB).toLong(),
                appSizes = apps.associate { it.first.packageName to it.second },
                downloads = listOf(
                    DownloadFolder("skyline-drift", (2.3 * GB).toLong()),
                    DownloadFolder(gallery.safeId, 15_400_000),
                ),
                leftovers = listOf(LeftoverData("com.lumenstudio.puzzlerift", (1.6 * GB).toLong())),
                exactSizes = false,
            ),
        )
    }

    /**
     * Storage with archive mode in use: the storage world, plus three archived games (one restorable
     * from the catalog, one not in it, one whose catalog version is older) and the helper in [helper].
     */
    private fun archiveWorld(helper: HelperState): FakeServices {
        val base = storageWorld()
        val apps = base.installedApps.apps.value
        val icon = File(temp(), "puzzlerift.png").also { writeIcon(it) }
        fun record(pkg: String, label: String, version: Long, freed: Double, daysAgo: Int, confirmed: Boolean = true) = ArchivedApp(
            packageName = pkg,
            label = label,
            versionCode = version,
            archivedAt = 1_766_102_400_000 - daysAgo * 86_400_000L,
            freedBytes = freed.toLong(),
            hasIcon = pkg == "com.lumenstudio.puzzlerift",
            finished = true,
            keptConfirmed = confirmed,
            dataFolderBefore = Check.Yes,
            dataFolder = Check.Yes,
            obbRemoved = true,
        )
        return FakeServices(
            catalog = demoCatalog(),
            versions = base.installedApps.versions.value,
            apps = apps,
            snapshot = base.storage.snapshot.value?.copy(leftovers = emptyList(), downloads = emptyList()),
            archived = listOf(
                record("com.lumenstudio.puzzlerift", "Puzzle Rift", 31, 5.2 * GB, daysAgo = 12),
                record("org.fossify.gallery", "Fossify Gallery", 50, 38 * MB, daysAgo = 3),
                record("org.fossify.notes", "Fossify Notes", 20, 21 * MB, daysAgo = 1, confirmed = false),
            ),
            helperState = helper,
            archivedIcons = mapOf("com.lumenstudio.puzzlerift" to icon),
        ).also { base.close() }
    }

    private fun temp(): File = File(System.getProperty("java.io.tmpdir"), "questshelf-screenshots").apply { mkdirs() }

    /** A stand-in for an icon saved at archive time: a simple gradient tile. */
    private fun writeIcon(file: File) {
        val image = BufferedImage(144, 144, BufferedImage.TYPE_INT_ARGB)
        val g = image.createGraphics()
        g.paint = GradientPaint(0f, 0f, Color(0x8E5CF7), 144f, 144f, Color(0x2BC4B8))
        g.fillRect(0, 0, 144, 144)
        g.color = Color(255, 255, 255, 220)
        g.fillOval(42, 42, 60, 60)
        g.dispose()
        ImageIO.write(image, "png", file)
    }

    private fun app(packageName: String, label: String, app: Double, obb: Double = 0.0) =
        InstalledApp(packageName, label, versionName = "1.0", versionCode = 1) to
            AppSize(appBytes = app.toLong(), dataBytes = 0, obbBytes = obb.toLong(), exact = false)

    private companion object {
        const val MB = 1024.0 * 1024
        const val GB = 1024.0 * MB
    }
}

/** A Quest 3 panel: 1280 x 800 dp, rendered at 1.5x (hdpi). */
private const val PANEL = "w1280dp-h800dp-land-hdpi"

/** Same width, tall enough to show the whole Storage page in one picture. */
private const val TALL_PANEL = "w1280dp-h1540dp-port-hdpi"
