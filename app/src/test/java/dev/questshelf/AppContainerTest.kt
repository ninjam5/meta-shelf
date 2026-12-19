package dev.questshelf

import android.app.Application
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class AppContainerTest {

    @Test
    fun anUncaughtFailureInTheAppScopeBecomesANotice() {
        val container = AppContainer(RuntimeEnvironment.getApplication())
        try {
            container.scope.launch { throw IllegalStateException("The disk went away") }
            val deadline = System.currentTimeMillis() + 5_000
            while (container.notices.pending.value.none { "The disk went away" in it.message } &&
                System.currentTimeMillis() < deadline
            ) {
                Thread.sleep(20)
            }
            val messages = container.notices.pending.value.map { it.message }
            assertTrue("notices: $messages", messages.any { "The disk went away" in it })
            // The scope keeps working after a failure.
            assertTrue(container.scope.launch { }.let { it.isActive || it.isCompleted })
        } finally {
            container.scope.cancel()
        }
    }
}
