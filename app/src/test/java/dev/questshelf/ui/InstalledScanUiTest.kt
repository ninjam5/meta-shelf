package dev.questshelf.ui

import android.app.Application
import android.content.ComponentName
import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.performClick
import dev.questshelf.install.LedgerSource
import dev.questshelf.screenshots.FakeServices
import dev.questshelf.screenshots.UpdatesWorld
import org.junit.After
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

/** The "installed apps scanned ..." line on the Storage and Updates pages, and the actions that scan again. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w1280dp-h1540dp-port-hdpi", application = Application::class)
class InstalledScanUiTest {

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

    private fun world(source: LedgerSource, scannedAt: Long? = System.currentTimeMillis() - 5 * 60_000, error: String? = null) =
        FakeServices(
            catalog = UpdatesWorld.services().catalog.state.value,
            versions = UpdatesWorld.versions,
            apps = UpdatesWorld.apps,
            ledgerSource = source,
            scannedAt = scannedAt,
            scanError = error,
        )

    private fun show(world: FakeServices, tab: String) {
        services = world
        composeRule.setContent {
            QuestShelfTheme {
                CompositionLocalProvider(LocalContainer provides world) { AppRoot() }
            }
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("rail-$tab").performClick()
        composeRule.waitForIdle()
    }

    private fun line() = composeRule.onNodeWithTag("installed-scan-line")

    @Test
    fun storageSaysWhenTheAppsWereScanned() {
        show(world(LedgerSource.Fresh), "Storage")
        line().assertTextContains("Installed apps scanned 5 min ago")
    }

    @Test
    fun storageSaysWhenTheListIsTheSavedOne() {
        show(world(LedgerSource.Saved), "Storage")
        line().assertTextContains("the saved list from", substring = true)
        // The saved list is on screen at once.
        assertTrue(composeRule.onAllNodes(hasText("Orbit Golf")).fetchSemanticsNodes().isNotEmpty())
    }

    @Test
    fun storageSaysWhenTheScanFailed() {
        show(world(LedgerSource.ScanFailed, error = "package service not answering"), "Storage")
        line().assertTextContains("Could not scan the installed apps", substring = true)
        line().assertTextContains("nothing is deleted or installed based on it", substring = true)
    }

    @Test
    fun theStorageRefreshButtonScansAndMeasuresAgain() {
        val world = world(LedgerSource.Fresh)
        show(world, "Storage")
        world.calls.clear()
        composeRule.onNode(hasContentDescription("Scan and measure again") and hasClickAction()).performClick()
        composeRule.waitForIdle()
        assertTrue(world.calls.toString(), world.calls.contains("installedApps.refresh"))
        assertTrue(world.calls.toString(), world.calls.contains("storage.refresh"))
    }

    @Test
    fun theUpdatesPageShowsTheScanLineToo() {
        show(world(LedgerSource.Saved), "Updates")
        line().assertTextContains("the saved list from", substring = true)
    }

    // ---- the Library before any list of installed apps is known ----

    /** No saved list, and the first scan failed: nothing is known about what is installed. */
    private fun unknownWorld() = FakeServices(
        catalog = UpdatesWorld.services().catalog.state.value,
        ledgerSource = LedgerSource.ScanFailed,
        scannedAt = null,
        scanError = "package service not answering",
    )

    private fun count(text: String) = composeRule.onAllNodes(hasText(text, substring = true)).fetchSemanticsNodes().size

    @Test
    fun libraryCardsDoNotSayNotInstalledWhenTheFirstScanFailed() {
        show(unknownWorld(), "Library")
        assertTrue(count("Orbit Golf") > 0)
        // The card is one merged node holding all its texts.
        val notInstalledCards = composeRule.onAllNodes(hasText("Orbit Golf") and hasText("Not installed")).fetchSemanticsNodes().size
        assertTrue("a card says Not installed", notInstalledCards == 0)
    }

    @Test
    fun aStatusFilterDoesNotAnswerWhenTheFirstScanFailed() {
        show(unknownWorld(), "Library")
        composeRule.onNode(hasText("Installed") and hasClickAction()).performClick()
        composeRule.waitForIdle()
        assertTrue("claimed no titles are installed", count("No titles are installed.") == 0)
        assertTrue(count("could not check which apps are installed") > 0)
    }
}
