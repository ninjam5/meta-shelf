package dev.questshelf

import android.content.pm.PackageInstaller
import dev.questshelf.install.InstallResult
import dev.questshelf.install.installStatusMessage
import dev.questshelf.tasks.InstallFacts
import dev.questshelf.tasks.installFailureMessage
import dev.questshelf.tasks.isRefusedForGood
import dev.questshelf.update.differentPublisherText
import dev.questshelf.update.olderVersionText
import dev.questshelf.update.wrongPackageText
import dev.questshelf.data.Game
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class InstallMessagesTest {

    private val conflict = InstallResult.Failure(
        message = "It conflicts with the version already installed (different signature or a downgrade). " +
            "Uninstall that one first (INSTALL_FAILED_VERSION_DOWNGRADE)",
        isConflict = true,
        detail = "INSTALL_FAILED_VERSION_DOWNGRADE",
    )

    private val archived = InstallFacts(archivedVersion = 5)

    @Test
    fun onlyRefusalsThatTheSameFileMeetsAgainCountAsBlocked() {
        val installed = InstallFacts(installedVersion = 10, newVersion = 11)
        assertTrue("another publisher", isRefusedForGood(InstallResult.Failure("x", isConflict = true), installed))
        assertTrue(
            "a downgrade Android names",
            isRefusedForGood(InstallResult.Failure("x", isInvalid = true, detail = "INSTALL_FAILED_VERSION_DOWNGRADE"), installed),
        )
        assertTrue(
            "older than installed",
            isRefusedForGood(InstallResult.Failure("x", isInvalid = true), InstallFacts(installedVersion = 10, newVersion = 9)),
        )
        assertFalse("not enough storage", isRefusedForGood(InstallResult.Failure("Not enough storage to install"), installed))
        assertFalse("a damaged file", isRefusedForGood(InstallResult.Failure("x", isInvalid = true), installed))
        assertFalse("blocked by the system for now", isRefusedForGood(InstallResult.Failure("The system blocked this install"), installed))
    }

    @Test
    fun aConflictOnAnArchivedGamePointsToTheKeptDataNotToUninstalling() {
        val text = installFailureMessage(conflict, "Echo Caverns", archived)
        // The archived game is not installed, so "uninstall that one first" cannot be done.
        assertFalse(text, text.contains("Uninstall that one first", ignoreCase = true))
        assertTrue(text, text.contains("Delete kept data"))
        assertTrue(text, text.contains("Echo Caverns"))
        // The system's own reason is kept for the curious.
        assertTrue(text, text.contains("INSTALL_FAILED_VERSION_DOWNGRADE"))
    }

    @Test
    fun aConflictOnAGameThatIsNeitherInstalledNorArchivedIsUnchanged() {
        assertEquals(conflict.message, installFailureMessage(conflict, "Echo Caverns", InstallFacts()))
    }

    @Test
    fun aDowngradeOnAnArchivedGameGetsTheArchiveWordingToo() {
        // Android reports a downgrade as "invalid", not as a conflict.
        val downgrade = InstallResult.Failure(
            message = "The APK is damaged or does not match the catalog entry",
            detail = "INSTALL_FAILED_VERSION_DOWNGRADE: Downgrade detected: Update version code 4 is older than current 5",
            isInvalid = true,
        )
        val text = installFailureMessage(downgrade, "Echo Caverns", archived)
        assertTrue(text, text.contains("Delete kept data"))
    }

    @Test
    fun otherFailuresOfAnArchivedGameAreUnchanged() {
        val storage = InstallResult.Failure("Not enough storage to install")
        assertEquals(storage.message, installFailureMessage(storage, "Echo Caverns", archived))
    }

    // ---- updates of an installed game ----

    private val installed = InstallFacts(installedVersion = 11, newVersion = 12)

    @Test
    fun aConflictOnAnInstalledGameSaysTheSavesAreUntouchedAndNeverAdvisesUninstalling() {
        val signer = InstallResult.Failure(
            message = installStatusMessage(PackageInstaller.STATUS_FAILURE_CONFLICT, "INSTALL_FAILED_UPDATE_INCOMPATIBLE"),
            isConflict = true,
            detail = "INSTALL_FAILED_UPDATE_INCOMPATIBLE: New package has a different signature: com.example",
        )
        val text = installFailureMessage(signer, "Echo Caverns", installed)
        assertTrue(text, text.contains("different publisher"))
        assertTrue(text, text.contains("saves are untouched"))
        assertTrue(text, text.contains("deletes its saves"))
        assertFalse(text, text.contains("uninstall", ignoreCase = true))
    }

    @Test
    fun aRefusalNeverClaimsNothingChangedOnTheHeadset() {
        // Game data with new names may already have been placed for the update when Android refuses the app.
        val texts = listOf(
            installStatusMessage(PackageInstaller.STATUS_FAILURE_CONFLICT, null),
            installStatusMessage(PackageInstaller.STATUS_FAILURE_INVALID, "INSTALL_FAILED_VERSION_DOWNGRADE"),
            installFailureMessage(InstallResult.Failure("x", isConflict = true), "Echo Caverns", installed),
        )
        for (text in texts) {
            assertFalse(text, text.contains("nothing was changed", ignoreCase = true))
            assertTrue(text, text.contains("not changed") || text.contains("untouched"))
        }
    }

    @Test
    fun aDowngradeReportedAsInvalidIsExplainedAsADowngradeWhenTheFactsSaySo() {
        val invalid = InstallResult.Failure(
            message = installStatusMessage(PackageInstaller.STATUS_FAILURE_INVALID, null),
            isInvalid = true,
        )
        val text = installFailureMessage(invalid, "Echo Caverns", InstallFacts(installedVersion = 12, newVersion = 10))
        assertEquals(olderVersionText("Echo Caverns", 10, 12), text)
        assertFalse(text, text.contains("damaged"))
    }

    @Test
    fun aDowngradeNamedOnlyByTheSystemIsStillExplainedAsOne() {
        val invalid = InstallResult.Failure(
            message = "The APK is damaged or does not match the catalog entry",
            isInvalid = true,
            detail = "INSTALL_FAILED_VERSION_DOWNGRADE",
        )
        val text = installFailureMessage(invalid, "Echo Caverns", InstallFacts(installedVersion = 12))
        assertTrue(text, text.contains("older than the one installed"))
        assertTrue(text, text.contains("saves are untouched"))
    }

    @Test
    fun anInvalidApkThatIsNotOlderKeepsTheSystemsWords() {
        val invalid = InstallResult.Failure(message = "The APK is damaged or does not match the catalog entry", isInvalid = true)
        assertEquals(invalid.message, installFailureMessage(invalid, "Echo Caverns", installed))
    }

    @Test
    fun noRefusalMessageSuggestsUninstalling() {
        val statuses = listOf(
            PackageInstaller.STATUS_FAILURE,
            PackageInstaller.STATUS_FAILURE_BLOCKED,
            PackageInstaller.STATUS_FAILURE_CONFLICT,
            PackageInstaller.STATUS_FAILURE_INCOMPATIBLE,
            PackageInstaller.STATUS_FAILURE_INVALID,
            PackageInstaller.STATUS_FAILURE_STORAGE,
        )
        val details = listOf(null, "INSTALL_FAILED_VERSION_DOWNGRADE", "INSTALL_FAILED_UPDATE_INCOMPATIBLE")
        val factsList = listOf(InstallFacts(), installed, InstallFacts(installedVersion = 12, newVersion = 3), archived)
        val texts = mutableListOf<String>()
        for (status in statuses) for (detail in details) {
            val failure = InstallResult.Failure(
                message = installStatusMessage(status, detail),
                isConflict = status == PackageInstaller.STATUS_FAILURE_CONFLICT,
                detail = detail,
                isInvalid = status == PackageInstaller.STATUS_FAILURE_INVALID,
            )
            texts += failure.message
            for (facts in factsList) texts += installFailureMessage(failure, "Echo Caverns", facts)
        }
        val game = Game(id = "echo", title = "Echo Caverns", packageName = "com.deepwell.echocaverns")
        texts += listOf(
            differentPublisherText("Echo Caverns"),
            olderVersionText("Echo Caverns", 3, 4),
            wrongPackageText(game, "com.other.app"),
        )
        for (text in texts) {
            assertFalse(text, text.contains("uninstall", ignoreCase = true))
            assertFalse(text, text.trimEnd('.', ' ').endsWith("first", ignoreCase = true))
        }
    }
}
