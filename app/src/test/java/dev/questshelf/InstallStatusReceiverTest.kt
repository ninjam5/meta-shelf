package dev.questshelf

import android.app.Application
import android.content.Intent
import android.content.pm.PackageInstaller
import dev.questshelf.install.InstallResult
import dev.questshelf.install.InstallStatusReceiver
import kotlinx.coroutines.ExperimentalCoroutinesApi
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** What the user reads when the system itself refuses an install. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class InstallStatusReceiverTest {

    private val app = RuntimeEnvironment.getApplication()

    @OptIn(ExperimentalCoroutinesApi::class)
    private fun answer(status: Int, detail: String?): InstallResult.Failure {
        val (id, result) = InstallStatusReceiver.newRequest()
        val intent = Intent()
            .putExtra("requestId", id)
            .putExtra(PackageInstaller.EXTRA_STATUS, status)
            .putExtra(PackageInstaller.EXTRA_STATUS_MESSAGE, detail)
        InstallStatusReceiver().onReceive(app, intent)
        return result.getCompleted() as InstallResult.Failure
    }

    @Test
    fun aConflictNeverAdvisesUninstalling() {
        val failure = answer(
            PackageInstaller.STATUS_FAILURE_CONFLICT,
            "INSTALL_FAILED_UPDATE_INCOMPATIBLE: New package has a different signature: com.example.game",
        )
        assertFalse(failure.message, failure.message.contains("uninstall", ignoreCase = true))
        assertTrue(failure.isConflict)
    }

    @Test
    fun aDowngradeReportedAsInvalidIsExplainedAsADowngrade() {
        val failure = answer(
            PackageInstaller.STATUS_FAILURE_INVALID,
            "INSTALL_FAILED_VERSION_DOWNGRADE: Downgrade detected: Update version code 10 is older than current 11",
        )
        assertTrue(failure.message, failure.message.contains("older version"))
        assertFalse(failure.message, failure.message.contains("damaged"))
        assertFalse(failure.message, failure.message.contains("uninstall", ignoreCase = true))
    }
}
