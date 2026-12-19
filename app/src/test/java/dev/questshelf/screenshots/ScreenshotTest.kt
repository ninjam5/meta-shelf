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
import dev.questshelf.archive.ArchiveProgress
import dev.questshelf.archive.ArchiveWork
import dev.questshelf.data.Game
import dev.questshelf.data.RemoteFile
import dev.questshelf.tasks.CheckKind
import dev.questshelf.tasks.FailureKind
import dev.questshelf.tasks.FinishStep
import dev.questshelf.tasks.JobKind
import dev.questshelf.tasks.JobStep
import dev.questshelf.tasks.PrepStep
import dev.questshelf.tasks.Retry
import dev.questshelf.tasks.jobSteps
import dev.questshelf.ui.AppRoot
import dev.questshelf.ui.LocalClock
import dev.questshelf.ui.LocalContainer
import dev.questshelf.ui.LocalQuips
import dev.questshelf.ui.LocalStillMotion
import dev.questshelf.ui.QuestShelfTheme
import dev.questshelf.ui.QuipConfig
import dev.questshelf.Cheer
import dev.questshelf.NoticeKind
import dev.questshelf.data.Catalog
import dev.questshelf.install.installStatusMessage
import dev.questshelf.update.AvailableUpdate
import dev.questshelf.update.UpdatesState
import dev.questshelf.update.availableUpdates
import dev.questshelf.update.planUpdate
import android.content.pm.PackageInstaller
import androidx.compose.ui.test.onNodeWithTag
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
    @Config(qualifiers = TALL_PANEL)
    fun updates() {
        show(UpdatesWorld.services())
        composeRule.onNodeWithTag("rail-Updates").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Rhythm Forge").assertExists()
        composeRule.onNodeWithText("Update all").assertExists()
        capture("15-updates.png")
    }

    @Test
    fun updatesNotOffered() {
        show(UpdatesWorld.notOfferedServices())
        openTab("Updates")
        composeRule.onNodeWithText("Not offered as updates").assertExists()
        composeRule.onNodeWithText(dev.questshelf.update.dataOnlyRefusedText("Moon Atlas", installed = true)).assertExists()
        capture("34-updates-not-offered.png")
    }

    @Test
    fun updatesEmpty() {
        val catalog = demoCatalog()
        val games = catalog.catalog!!.games
        show(
            FakeServices(
                catalog = catalog,
                versions = games.take(3).associate { it.packageName to it.versionCode },
                updates = UpdatesState(lastCheckedAt = UpdatesWorld.checkedAt()),
            ),
        )
        composeRule.onNodeWithTag("rail-Updates").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Everything is up to date").assertExists()
        capture("16-updates-empty.png")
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

    @Test
    fun firstRun() {
        show(FakeServices(catalog = demoCatalog(), welcomeSeen = false, canInstall = false))
        composeRule.onNodeWithText("Welcome to QuestShelf").assertExists()
        capture("17-first-run.png")
    }

    @Test
    fun libraryLoading() {
        show(FakeServices(catalog = CatalogState(loading = true, sourceLabel = PC_CATALOG), catalogUrl = PC_CATALOG))
        composeRule.onNodeWithText("Loading your library from 192.168.1.20…").assertExists()
        capture("18-library-loading.png")
    }

    @Test
    fun libraryLoadFailed() {
        show(
            FakeServices(
                catalog = CatalogState(
                    error = "Can't reach 192.168.1.20. Is the PC server running, on the same Wi-Fi as the headset?",
                    sourceLabel = PC_CATALOG,
                ),
                catalogUrl = PC_CATALOG,
            ),
        )
        composeRule.onNodeWithText("Couldn't load your library from 192.168.1.20").assertExists()
        capture("19-library-load-failed.png")
    }

    @Test
    fun librarySavedCopy() {
        val demo = demoCatalog()
        show(
            FakeServices(
                catalog = demo.copy(
                    error = "192.168.1.20 did not answer in time. Is the PC server running, on the same Wi-Fi as the headset?",
                    sourceLabel = PC_CATALOG,
                    fromSavedCopy = true,
                    checkedAt = System.currentTimeMillis() - 26 * 60 * 60_000,
                ),
                catalogUrl = PC_CATALOG,
            ),
        )
        composeRule.onNodeWithText("Showing the copy saved", substring = true).assertExists()
        capture("20-library-saved-copy.png")
    }

    @Test
    fun updatesChecking() {
        show(FakeServices(catalog = CatalogState(loading = true, sourceLabel = PC_CATALOG), updates = UpdatesState(checking = true)))
        composeRule.onNodeWithTag("rail-Updates").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Checking for updates…").assertExists()
        capture("21-updates-checking.png")
    }

    @Test
    @Config(qualifiers = TALL_PANEL)
    fun downloadPhases() {
        val now = System.currentTimeMillis()
        val steps = jobSteps(checksData = true, downloads = true, checksApp = true)
        val tasks = listOf(
            phaseTask("Starfall Racers", TaskState.Preparing(PrepStep.ClearingOldDownload)),
            phaseTask("Echo Caverns", TaskState.Checking(1_200 * MB.toLong(), 3_700 * MB.toLong(), CheckKind.GameData), steps),
            phaseTask("Orbit Golf", TaskState.Downloading(1_650 * MB.toLong(), 4_100 * MB.toLong(), 38 * MB.toLong()), steps),
            phaseTask(
                "Rhythm Forge",
                TaskState.Downloading(900 * MB.toLong(), 1_229 * MB.toLong(), 0, retry = Retry(2, 5, now + 3_000)),
                steps,
            ),
            phaseTask("Lumen Sketch", TaskState.Downloading(120 * MB.toLong(), 230 * MB.toLong(), 0, stalled = true), steps),
            phaseTask("Puzzle Rift", TaskState.Verifying(2_100 * MB.toLong(), 3_700 * MB.toLong(), "main.31.com.lumenstudio.puzzlerift.obb"), steps),
            phaseTask("Skyline Drift", TaskState.WaitingForDownload("Orbit Golf", 2)),
        )
        show(FakeServices(catalog = demoCatalog(), tasks = tasks.associateBy { it.game.id }))
        openTab("Downloads")
        composeRule.onNodeWithText("Connection dropped. Trying again in 3 s (retry 2 of 5)").assertExists()
        capture("22-downloads-phases-download.png")
    }

    @Test
    @Config(qualifiers = TALL_PANEL)
    fun installPhases() {
        val steps = jobSteps(checksData = false, downloads = true, checksApp = true)
        val tasks = listOf(
            phaseTask("Echo Caverns", TaskState.Installing, steps),
            phaseTask("Orbit Golf", TaskState.HandingOver(300 * MB.toLong(), 1_200 * MB.toLong()), steps),
            phaseTask("Starfall Racers", TaskState.WaitingForInstall("Echo Caverns"), steps),
            phaseTask("Puzzle Rift", TaskState.PlacingData(1, 2, 1_100 * MB.toLong(), 3_700 * MB.toLong()), steps),
            phaseTask("Lumen Sketch", TaskState.Finishing(FinishStep.ConfirmingInstall), steps),
            phaseTask("Skyline Drift", TaskState.Paused(400 * MB.toLong(), 2_300 * MB.toLong(), byUser = false)),
            phaseTask(
                "Rhythm Forge",
                TaskState.Failed("Not enough storage: 2.4 GB must be free, 1.1 GB is", kind = FailureKind.NotEnoughSpace),
            ),
        )
        show(FakeServices(catalog = demoCatalog(), tasks = tasks.associateBy { it.game.id }))
        openTab("Downloads")
        composeRule.onNodeWithText("Confirm the install in the system prompt").assertExists()
        capture("23-downloads-phases-install.png")
    }

    @Test
    fun downloadsEmpty() {
        show(FakeServices(catalog = demoCatalog()))
        openTab("Downloads")
        composeRule.onNodeWithText("Go to Library").assertExists()
        capture("24-downloads-empty.png")
    }

    @Test
    fun deleteDownloadDialog() {
        show(downloadsWorld())
        openTab("Downloads")
        composeRule.onAllNodes(hasText("Delete download") and hasClickAction())[0].performClick()
        composeRule.waitForIdle()
        composeRule.onNode(hasText("Pause instead") and hasAnyAncestor(isDialog())).assertExists()
        capture("25-delete-download-dialog.png")
        assertTrue(services!!.calls.none { it.startsWith("cancel(") })
    }

    @Test
    fun uninstallDialogOnAGamesPage() {
        val world = FakeServices(
            catalog = demoCatalog(),
            versions = mapOf("org.fossify.filemanager" to 17L),
            helperState = HelperState.Connected,
            snapshot = StorageSnapshot(
                totalBytes = (119.2 * GB).toLong(),
                freeBytes = (78.5 * GB).toLong(),
                appSizes = mapOf("org.fossify.filemanager" to AppSize((12 * MB).toLong(), 0, 0, exact = false)),
                downloads = emptyList(),
                leftovers = emptyList(),
                exactSizes = false,
                leftoversLookedFor = true,
            ),
        )
        show(world)
        composeRule.onNodeWithText("Fossify File Manager").performClick()
        composeRule.waitForIdle()
        composeRule.onNode(hasText("Uninstall") and hasClickAction()).performClick()
        composeRule.waitForIdle()
        composeRule.onNode(hasText("Archive instead") and hasAnyAncestor(isDialog())).assertExists()
        capture("26-uninstall-dialog-game-page.png")
        assertTrue(world.calls.none { it.startsWith("uninstall(") })
    }

    @Test
    fun activityWorking() {
        val catalog = demoCatalog()
        val gallery = game(catalog, "fossify-gallery")
        show(
            FakeServices(
                catalog = catalog,
                tasks = mapOf(
                    gallery.id to GameTask(
                        gallery,
                        TaskState.Downloading(doneBytes = 15_400_000, totalBytes = gallery.totalBytes, bytesPerSecond = 2_350_000),
                    ),
                ),
            ),
        )
        openTab("Settings")
        composeRule.onNodeWithTag("activity-indicator").assertExists()
        capture("27-activity-working.png")
    }

    @Test
    fun activityFailed() {
        val catalog = demoCatalog()
        val gallery = game(catalog, "fossify-gallery")
        val notes = game(catalog, "fossify-notes")
        // As the app words it: the task manager's failure after the retries ran out on a 503, and the
        // notice AppRoot posts for it (outcomeNotice) when the job ends off screen.
        val failed = dev.questshelf.tasks.downloadFailure(
            notes.title,
            notes.apks.first().fileName,
            java.io.IOException("The server answered 503 for ${notes.apks.first().fileName}"),
        )
        val failedTask = GameTask(notes, failed)
        val world = FakeServices(
            catalog = catalog,
            tasks = mapOf(
                gallery.id to GameTask(gallery, TaskState.Downloading(15_400_000, gallery.totalBytes, 2_350_000)),
                notes.id to failedTask,
            ),
            updates = UpdatesState(lastCheckedAt = UpdatesWorld.checkedAt()),
        )
        val notice = dev.questshelf.ui.outcomeNotice(failedTask, TaskState.Downloading(1, 2, 0), onScreen = false)!!
        world.notices.post(notice.message, NoticeKind.Problem, action = notice.action)
        // No wrapper colon in front of the reason (the old fixture had "did not finish: The download ...").
        assertTrue(notice.message, !notice.message.contains(':'))
        show(world)
        openTab("Updates")
        composeRule.onNodeWithTag("activity-indicator").assertExists()
        capture("28-activity-failed.png")
    }

    @Test
    fun noticeSuccess() {
        val world = libraryWorld()
        world.notices.post("Echo Caverns is updated to 2.1.", NoticeKind.Success, cheer = Cheer.Updated)
        show(world)
        composeRule.onNodeWithText("Echo Caverns is updated to 2.1.").assertExists()
        capture("29-notice-success.png")
    }

    @Test
    @Config(qualifiers = TALL_PANEL)
    fun settingsDisplay() {
        show(libraryWorld())
        openTab("Settings")
        composeRule.onNodeWithText("Playful messages").assertExists()
        capture("30-settings-display.png")
    }

    @Test
    @Config(qualifiers = TALL_PANEL)
    fun storageBusy() {
        val base = archiveWorld(HelperState.Connected)
        val catalog = demoCatalog()
        val gallery = game(catalog, "fossify-gallery")
        val world = FakeServices(
            catalog = catalog,
            versions = base.installedApps.versions.value,
            apps = base.installedApps.apps.value,
            snapshot = base.storage.snapshot.value,
            archived = base.archive.archived.value,
            helperState = HelperState.Connected,
            measuring = true,
            tasks = mapOf(gallery.id to GameTask(gallery, TaskState.Failed("Not enough storage to install"), job = JobKind.Restore)),
            archiveProgress = mapOf("com.tinyplanet.orbitgolf" to ArchiveProgress(ArchiveWork.Archiving, "Orbit Golf", 6, 8)),
        ).also { base.close() }
        show(world)
        openTab("Storage")
        composeRule.onNodeWithText("Measuring storage…", substring = true).assertExists()
        capture("31-storage-busy.png")
    }

    @Test
    fun storageDownloadInUse() {
        // A download folder whose task is moving game data: marked busy, no Delete.
        val base = storageWorld()
        val catalog = demoCatalog()
        val gallery = game(catalog, "fossify-gallery")
        val world = FakeServices(
            catalog = catalog,
            versions = base.installedApps.versions.value,
            apps = base.installedApps.apps.value,
            snapshot = base.storage.snapshot.value,
            tasks = mapOf(gallery.id to GameTask(gallery, TaskState.PlacingData(1, 1, 6_000_000, 15_400_000))),
        ).also { base.close() }
        show(world)
        openTab("Storage")
        composeRule.onNodeWithText("In use by the install", substring = true).assertExists()
        capture("33-storage-download-in-use.png")
    }

    @Test
    fun gameDetailUpdate() {
        show(UpdatesWorld.services(tasks = emptyMap()))
        composeRule.onNodeWithTag("rail-Updates").performClick()
        composeRule.waitForIdle()
        composeRule.onNode(hasText("Starfall Racers") and hasClickAction()).performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Skips 7.7 GB of unchanged game data", substring = true).assertExists()
        capture("32-game-detail-update.png")
    }

    // ---- helpers ----

    /** A task in [state] for a made-up game called [title] (art is the letter tile). */
    private fun phaseTask(title: String, state: TaskState, steps: List<JobStep> = emptyList()): GameTask {
        val id = title.lowercase().replace(' ', '-')
        val game = Game(
            id = id,
            title = title,
            packageName = "com.example.${id.replace("-", "")}",
            apks = listOf(RemoteFile(url = "http://192.168.1.20:8080/$id.apk", name = "$id.apk", size = 1)),
        )
        return GameTask(game, state, steps = if (state.isBusy) steps else emptyList())
    }

    /**
     * Shows [world] inside [AppRoot]. For the same picture on every run, the clock is frozen when
     * the screen is shown, busy indicators are drawn still, and playful lines appear at once from a
     * fixed seed (they would otherwise wait 2 s and rotate).
     */
    private fun show(world: FakeServices) {
        services = world
        val frozen = System.currentTimeMillis()
        composeRule.setContent {
            QuestShelfTheme {
                CompositionLocalProvider(
                    LocalContainer provides world,
                    LocalClock provides { frozen },
                    LocalStillMotion provides true,
                    LocalQuips provides QuipConfig(delayMs = 0, rotateMs = 0, seed = 7),
                ) {
                    AppRoot()
                }
            }
        }
        composeRule.waitForIdle()
    }

    private fun openTab(label: String) {
        composeRule.onNodeWithTag("rail-$label").performClick()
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
        val versions = mapOf(
            "org.fossify.filemanager" to 17L,
            "org.fossify.musicplayer" to 18L,
            "org.fossify.clock" to 10L,
        )
        // The Updates rail item counts the same update the Library shows.
        val updates = availableUpdates(catalog.catalog!!.games, versions).map { game ->
            val installed = versions.getValue(game.packageName)
            AvailableUpdate(game, installed, "", planUpdate(game, installed, null, emptyList()), installedByAnotherApp = false)
        }
        return FakeServices(
            catalog = catalog,
            versions = versions,
            updates = UpdatesState(items = updates, lastCheckedAt = UpdatesWorld.checkedAt()),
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
                task("fossify-music-player", TaskState.ReadyToInstall()),
                task(
                    "fossify-notes",
                    TaskState.Failed(installStatusMessage(PackageInstaller.STATUS_FAILURE_CONFLICT, null)),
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
                leftoversLookedFor = true,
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
        fun record(
            pkg: String,
            label: String,
            version: Long,
            freed: Double,
            daysAgo: Int,
            confirmed: Boolean = true,
            dataFolderAfter: Check = Check.Yes,
        ) = ArchivedApp(
            packageName = pkg,
            label = label,
            versionCode = version,
            archivedAt = 1_766_102_400_000 - daysAgo * 86_400_000L,
            freedBytes = freed.toLong(),
            hasIcon = pkg == "com.lumenstudio.puzzlerift",
            finished = true,
            keptConfirmed = confirmed,
            dataFolderBefore = Check.Yes,
            dataFolder = dataFolderAfter,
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
                // Android listed its data as kept, but its Android/data folder went (archiveStanding: FolderLost).
                record("com.skylinestudio.drift", "Skyline Drift", 12, 2.1 * GB, daysAgo = 2, dataFolderAfter = Check.No),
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

/** A catalog served from a PC on the home network. */
private const val PC_CATALOG = "http://192.168.1.20:8000/catalog.json"

/** A Quest 3 panel: 1280 x 800 dp, rendered at 1.5x (hdpi). */
private const val PANEL = "w1280dp-h800dp-land-hdpi"

/** Same width, tall enough to show the whole Storage page in one picture. */
private const val TALL_PANEL = "w1280dp-h1540dp-port-hdpi"
