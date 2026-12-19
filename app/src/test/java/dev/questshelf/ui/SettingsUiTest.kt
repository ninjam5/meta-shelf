package dev.questshelf.ui

import android.app.Application
import android.content.ComponentName
import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import dev.questshelf.data.AssetCatalogSource
import dev.questshelf.data.CatalogState
import dev.questshelf.privileged.HelperState
import dev.questshelf.screenshots.FakeServices
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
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

/** The Settings page with [FakeServices] and a clock the test moves. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w1280dp-h800dp-land-hdpi", application = Application::class)
class SettingsUiTest {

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

    /** The clock the screens read; the test moves it. */
    @Volatile
    private var now = 1_766_102_400_000L

    @After
    fun tearDown() {
        services?.close()
    }

    @Test
    fun theApprovalCountdownDoesNotStartAgainWhenSettingsIsOpenedAgain() {
        val began = now
        val world = FakeServices(catalog = demo(), helperState = HelperState.WaitingForApproval(sinceMs = began))
        show(world)
        openTab("Settings")
        assertEquals(1, countdown("About 2 min 0 s left"))

        // A minute later, after a look at another page.
        openTab("Library")
        now = began + 60_000
        openTab("Settings")
        assertEquals("the countdown started again", 0, countdown("About 2 min 0 s left"))
        assertEquals(1, countdown("About 1 min 0 s left"))
    }

    private fun countdown(text: String): Int {
        composeRule.onNode(hasScrollAction()).performScrollToNode(hasText("left to answer the prompt", substring = true))
        return composeRule.onAllNodes(hasText(text, substring = true)).fetchSemanticsNodes().size
    }

    private fun show(world: FakeServices) {
        services = world
        composeRule.setContent {
            QuestShelfTheme {
                CompositionLocalProvider(
                    LocalContainer provides world,
                    LocalClock provides { now },
                    LocalStillMotion provides true,
                ) { AppRoot() }
            }
        }
        composeRule.waitForIdle()
    }

    private fun openTab(label: String) {
        composeRule.onNodeWithTag("rail-$label").performClick()
        composeRule.waitForIdle()
    }

    private fun demo(): CatalogState {
        val source = AssetCatalogSource(RuntimeEnvironment.getApplication(), "demo_catalog.json")
        return CatalogState(catalog = runBlocking { source.load() }, sourceLabel = source.label)
    }
}
