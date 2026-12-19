package dev.questshelf

import dev.questshelf.install.InstallResult
import dev.questshelf.tasks.installFailureMessage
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

    @Test
    fun aConflictOnAnArchivedGamePointsToTheKeptDataNotToUninstalling() {
        val text = installFailureMessage(conflict, "Echo Caverns", archived = true)
        // The archived game is not installed, so "uninstall that one first" cannot be done.
        assertFalse(text, text.contains("Uninstall that one first", ignoreCase = true))
        assertTrue(text, text.contains("Delete kept data"))
        assertTrue(text, text.contains("Echo Caverns"))
        // The system's own reason is kept for the curious.
        assertTrue(text, text.contains("INSTALL_FAILED_VERSION_DOWNGRADE"))
    }

    @Test
    fun aConflictOnAGameThatIsNotArchivedIsUnchanged() {
        assertEquals(conflict.message, installFailureMessage(conflict, "Echo Caverns", archived = false))
    }

    @Test
    fun otherFailuresOfAnArchivedGameAreUnchanged() {
        val storage = InstallResult.Failure("Not enough storage to install")
        assertEquals(storage.message, installFailureMessage(storage, "Echo Caverns", archived = true))
    }
}
