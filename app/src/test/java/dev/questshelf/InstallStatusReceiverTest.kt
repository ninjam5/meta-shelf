package dev.questshelf

import android.app.Application
import android.content.Intent
import android.content.pm.PackageInstaller
import dev.questshelf.install.InstallResult
import dev.questshelf.install.InstallStatusReceiver
import kotlinx.coroutines.ExperimentalCoroutinesApi
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** What the user reads when the system itself refuses an install, and which request an answer belongs to. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class InstallStatusReceiverTest {

    private val app = RuntimeEnvironment.getApplication()

    private fun intent(requestId: Int, status: Int, sessionId: Int? = null, packageName: String? = null, detail: String? = null): Intent =
        Intent()
            .putExtra("requestId", requestId)
            .putExtra(PackageInstaller.EXTRA_STATUS, status)
            .apply {
                if (sessionId != null) putExtra(PackageInstaller.EXTRA_SESSION_ID, sessionId)
                if (packageName != null) putExtra(PackageInstaller.EXTRA_PACKAGE_NAME, packageName)
                if (detail != null) putExtra(PackageInstaller.EXTRA_STATUS_MESSAGE, detail)
            }

    @OptIn(ExperimentalCoroutinesApi::class)
    private fun answer(status: Int, detail: String?): InstallResult.Failure {
        val (id, result) = InstallStatusReceiver.newRequest("com.example.game")
        InstallStatusReceiver.bindSession(id, 4242)
        InstallStatusReceiver().onReceive(app, intent(id, status, sessionId = 4242, detail = detail))
        return result.getCompleted() as InstallResult.Failure
    }

    // ---- M3: an answer is taken only by the request whose session it is for ----

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun anAnswerForAnotherSessionIsIgnoredAndTheJobKeepsWaitingForItsOwn() {
        // Game B's request; an earlier run of QuestShelf gave Android the same request id for game A's session.
        val (id, result) = InstallStatusReceiver.newRequest("com.example.b")
        InstallStatusReceiver.bindSession(id, 2002)

        InstallStatusReceiver().onReceive(app, intent(id, PackageInstaller.STATUS_SUCCESS, sessionId = 1001, packageName = "com.example.a"))
        assertFalse("another session's Success completed this request", result.isCompleted)
        // Nor does another session's refusal, even one that names this request's package.
        InstallStatusReceiver().onReceive(app, intent(id, PackageInstaller.STATUS_FAILURE_ABORTED, sessionId = 1001, packageName = "com.example.b"))
        assertFalse(result.isCompleted)

        // Its own answer completes it.
        InstallStatusReceiver().onReceive(app, intent(id, PackageInstaller.STATUS_SUCCESS, sessionId = 2002))
        assertEquals(InstallResult.Success, result.getCompleted())
    }

    // ---- R2: an answer without a session id still reaches its job, or nothing could end it ----

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun anInstallAnswerWithoutASessionIdIsTakenForItsOwnPackage() {
        // Before this fix such an answer was ignored, and the job waited for good.
        val (id, result) = InstallStatusReceiver.newRequest("com.example.b")
        InstallStatusReceiver.bindSession(id, 2002)
        InstallStatusReceiver().onReceive(app, intent(id, PackageInstaller.STATUS_SUCCESS, packageName = "com.example.b"))
        assertEquals(InstallResult.Success, result.getCompleted())
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun anInstallAnswerWithoutASessionIdOrAPackageIsTaken() {
        val (id, result) = InstallStatusReceiver.newRequest("com.example.b")
        InstallStatusReceiver.bindSession(id, 2002)
        InstallStatusReceiver().onReceive(app, intent(id, PackageInstaller.STATUS_FAILURE_ABORTED))
        assertEquals(InstallResult.Cancelled, result.getCompleted())
    }

    @Test
    fun anInstallAnswerWithoutASessionIdForAnotherPackageIsIgnored() {
        val (id, result) = InstallStatusReceiver.newRequest("com.example.b")
        InstallStatusReceiver.bindSession(id, 2002)
        InstallStatusReceiver().onReceive(app, intent(id, PackageInstaller.STATUS_SUCCESS, packageName = "com.example.a"))
        assertFalse(result.isCompleted)
        InstallStatusReceiver.forget(id)
    }

    @Test
    fun anInstallRequestTakesNoAnswerOfAnotherSessionBeforeItsOwnIsKnown() {
        val (id, result) = InstallStatusReceiver.newRequest("com.example.b")
        InstallStatusReceiver().onReceive(app, intent(id, PackageInstaller.STATUS_SUCCESS, sessionId = 1001))
        assertFalse(result.isCompleted)
        InstallStatusReceiver.forget(id)
    }

    @Test
    fun aPromptForAnotherSessionDoesNotSayThisJobsPromptIsShown() {
        var shown = 0
        val (id, result) = InstallStatusReceiver.newRequest("com.example.b", onPrompt = { shown++ })
        InstallStatusReceiver.bindSession(id, 2002)
        // Another session's prompt, which could not even be opened: neither "shown" nor a failure for this job.
        InstallStatusReceiver().onReceive(app, intent(id, PackageInstaller.STATUS_PENDING_USER_ACTION, sessionId = 1001))
        assertEquals(0, shown)
        assertFalse(result.isCompleted)
        InstallStatusReceiver.forget(id)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun anUninstallTakesOnlyAnAnswerWithoutASessionForItsOwnPackage() {
        val (id, result) = InstallStatusReceiver.newUninstallRequest("com.example.b")
        // An install session's answer, or another package's, is not this uninstall's.
        InstallStatusReceiver().onReceive(app, intent(id, PackageInstaller.STATUS_SUCCESS, sessionId = 1001))
        InstallStatusReceiver().onReceive(app, intent(id, PackageInstaller.STATUS_SUCCESS, packageName = "com.example.a"))
        assertFalse(result.isCompleted)
        InstallStatusReceiver().onReceive(app, intent(id, PackageInstaller.STATUS_SUCCESS, packageName = "com.example.b"))
        assertEquals(InstallResult.Success, result.getCompleted())
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun requestIdsOfOneRunAreUnique() {
        val ids = (1..50).map { InstallStatusReceiver.newRequest("com.example.b").first }
        ids.forEach(InstallStatusReceiver::forget)
        assertEquals(ids.size, ids.toSet().size)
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
