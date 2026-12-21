package dev.questshelf.tasks

import dev.questshelf.download.FatalDownloadException
import dev.questshelf.update.InstalledNow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.EOFException
import java.io.IOException
import java.net.ConnectException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.net.ssl.SSLHandshakeException

/** What a job says when a download ends, when there is no room, and when a delete must wait. Pure. */
class JobMessagesTest {

    private fun text(error: Throwable) = downloadFailure("Beat Game", "beat.apk", error).message

    @Test
    fun aServerThatCannotBeReachedSaysToCheckThePcServerAndTheWiFi() {
        val text = text(ConnectException("Failed to connect to /192.168.1.20:8000"))
        assertTrue(text, text.contains("could not reach the server for Beat Game"))
        assertTrue(text, text.contains("same Wi-Fi"))
        assertTrue(text, text.contains("Try again"))
        assertFalse("the raw address is not shown", text.contains("192.168"))
    }

    @Test
    fun anAddressThatDoesNotResolveSaysToCheckTheWiFiAndTheCatalog() {
        val text = text(UnknownHostException("Unable to resolve host \"pc.local\": No address associated with hostname"))
        assertTrue(text, text.contains("could not find the server"))
        assertTrue(text, text.contains("address in the catalog"))
        assertFalse(text, text.contains("Unable to resolve"))
    }

    @Test
    fun aServerThatStoppedAnsweringSaysSoAndThatTheDownloadIsKept() {
        val text = text(SocketTimeoutException("timeout"))
        assertTrue(text, text.contains("stopped answering"))
        assertTrue(text, text.contains("What was downloaded is kept"))
        assertFalse(text, text.contains("timeout"))
    }

    @Test
    fun aConnectionThatKeepsBreakingOffSaysSo() {
        for (error in listOf(SocketException("Connection reset"), EOFException(), IOException("unexpected end of stream on http://pc"))) {
            val text = text(error)
            assertTrue(text, text.contains("kept breaking off"))
        }
    }

    @Test
    fun aRetriedServerErrorSaysTheServerIsHavingTroubleAndToTryLater() {
        for (code in listOf(500, 503, 408, 429)) {
            val text = text(IOException("The server answered $code for beat.apk"))
            assertTrue(text, text.contains("having trouble sending beat.apk"))
            assertTrue(text, text.contains("Try again later"))
            assertFalse(text, text.contains("answered $code for"))
        }
    }

    @Test
    fun aRefusalTheDownloaderWordsIsShownExactlyAsItIs() {
        // The downloader words these for the user (a file that does not match the catalog, a checksum, a missing file).
        for (message in listOf(
            "The file beat.apk on the server does not match the catalog: it is 12 bytes, the catalog says 10.",
            "beat.apk does not match its checksum, so it was discarded",
        )) {
            val failed = downloadFailure("Beat Game", "beat.apk", FatalDownloadException(message))
            assertEquals(message, failed.message)
            assertEquals(FailureKind.Other, failed.kind)
        }
    }

    @Test
    fun aRefusalWithAnHttpStatusIsAPlainSentenceWithANextStepNotTheRawStatus() {
        // The downloader gives up at once on these (FatalDownloadException) with its raw wording.
        for (code in listOf(400, 401, 403, 404, 405, 410, 416, 451)) {
            val raw = "The server answered $code for beat.apk"
            val failed = downloadFailure("Beat Game", "beat.apk", FatalDownloadException(raw))
            val text = failed.message
            assertFalse("the raw status line is the whole message: $text", text == raw)
            assertFalse(text, text.contains("answered $code for"))
            assertTrue(text, text.contains("beat.apk"))
            assertTrue(text, text.contains("(it answered $code)"))
            assertTrue(text, text.contains("catalog entry for Beat Game"))
            assertTrue(text, text.endsWith("then press Try again."))
            assertFalse(text, text.contains("uninstall", ignoreCase = true))
            assertEquals(FailureKind.Other, failed.kind)
            // The cause is the first sentence on its own: a notice quotes only that.
            assertTrue(text, text.substringBefore(". ").contains("beat.apk"))
        }
        // A file the server does not have says so.
        for (code in listOf(404, 410)) {
            val text = downloadFailure("Beat Game", "beat.apk", FatalDownloadException("The server answered $code for beat.apk")).message
            assertTrue(text, text.startsWith("The server does not have beat.apk (it answered $code)."))
        }
        for (code in listOf(401, 403)) {
            val text = downloadFailure("Beat Game", "beat.apk", FatalDownloadException("The server answered $code for beat.apk")).message
            assertTrue(text, text.startsWith("The server would not send beat.apk (it answered $code)."))
        }
        // A message the downloader worded itself keeps its words, even when a file name looks like a status.
        val odd = "The file answered 404 for x.apk on the server does not match the catalog: it is 12 bytes, the catalog says 10."
        assertEquals(odd, downloadFailure("Beat Game", "answered 404 for x.apk", FatalDownloadException(odd)).message)
        // 408 and 429 stay retryable: the downloader throws a plain IOException for them, worded as trouble.
        for (code in listOf(408, 429)) {
            val text = text(IOException("The server answered $code for beat.apk"))
            assertTrue(text, text.contains("having trouble sending beat.apk"))
        }
    }

    /**
     * Review probe aDiscardedPartIsNotDescribedAsKept: without a catalog size, a server that sends more
     * than it announced has its part discarded (FileDownloader.receive) with a retryable IOException;
     * after the retries the failure must not say that what was downloaded is kept.
     */
    @Test
    fun aDiscardedPartIsNotDescribedAsKept() {
        val failed = downloadFailure("Echo Caverns", "game.apk", IOException("The server sent more of game.apk than it said it would"))
        assertFalse(failed.message, failed.message.contains("what was downloaded is kept", ignoreCase = true))
        // An unknown cause, with or without words of its own, claims nothing about what is on disk.
        for (error in listOf(IOException("Could not save beat.apk"), IOException())) {
            val text = text(error)
            assertFalse(text, text.contains("kept", ignoreCase = true))
        }
    }

    @Test
    fun aSecureConnectionProblemIsSaidPlainly() {
        val text = text(SSLHandshakeException("PKIX path building failed"))
        assertTrue(text, text.contains("secure connection"))
        assertFalse(text, text.contains("PKIX"))
    }

    @Test
    fun runningOutOfStorageWhileDownloadingOffersTheStoragePage() {
        val failed = downloadFailure("Beat Game", "beat.apk", IOException("write failed: ENOSPC (No space left on device)"))
        assertEquals(FailureKind.NotEnoughSpace, failed.kind)
        assertTrue(failed.message, failed.message.contains("Storage page"))
    }

    @Test
    fun anUnknownCauseKeepsItsWordsAfterAPlainLead() {
        val text = text(IOException("Could not save beat.apk"))
        assertTrue(text, text.startsWith("The download of Beat Game did not finish"))
        assertTrue(text, text.contains("Could not save beat.apk"))
        assertTrue(text, text.contains("Try again"))
        assertTrue(text(IOException()).startsWith("The download of Beat Game did not finish."))
    }

    @Test
    fun noDownloadFailureNamesAClassOrSuggestsUninstalling() {
        val errors = listOf(
            ConnectException("x"), UnknownHostException("x"), SocketTimeoutException("x"), SocketException("x"),
            EOFException(), SSLHandshakeException("x"), IOException("The server answered 503 for beat.apk"),
            IOException("The server keeps rejecting the download of beat.apk"), IOException(),
        )
        for (error in errors) {
            val text = text(error)
            assertFalse(text, text.contains("Exception"))
            assertFalse(text, text.contains("uninstall", ignoreCase = true))
        }
    }

    @Test
    fun notEnoughSpaceSaysWhatIsNeededWhatIsFreeAndHowMuchToFree() {
        val gb = 1024L * 1024 * 1024
        val text = notEnoughSpaceText("Beat Game", neededBytes = 3 * gb, freeBytes = 1 * gb)
        assertTrue(text, text.contains("needs about 3.0 GB free"))
        assertTrue(text, text.contains("1.0 GB is free"))
        assertTrue(text, text.contains("Free up at least 2.0 GB on the Storage page"))
    }

    /**
     * The other half of the room problem: an archive that arrived but whose contents will not fit next
     * to it. Said apart from [notEnoughSpaceText] because nothing needs fetching again, and because
     * "nothing was installed" is the sentence that matters here (rule 13: removing the installed game is
     * never offered as the way out of full storage).
     */
    @Test
    fun noRoomToUnpackSaysWhatWasNotDoneAndThatTheArchiveIsKept() {
        val gb = 1024L * 1024 * 1024
        val text = notEnoughSpaceToUnpackText("Beat Game", neededBytes = 9 * gb, freeBytes = 2 * gb)
        assertTrue(text, text.contains("to unpack Beat Game"))
        assertTrue(text, text.contains("need about 9.0 GB free"))
        assertTrue(text, text.contains("2.0 GB is free"))
        assertTrue(text, text.contains("Nothing was installed and nothing was deleted"))
        assertTrue(text, text.contains("is kept, so it is not fetched again"))
        assertFalse(text, text.contains("uninstall", ignoreCase = true))
        assertFalse(text, text.contains("remove", ignoreCase = true))
    }

    @Test
    fun downloadsCutOffWhenQuestShelfClosedAreNamedInOneSentence() {
        assertNull(interruptedDownloadsText(emptyList()))
        assertEquals(
            "The download of Beat Game stopped when QuestShelf closed. Resume it on the Downloads page.",
            interruptedDownloadsText(listOf("Beat Game")),
        )
        val two = interruptedDownloadsText(listOf("Beat Game", "Echo Caverns"))!!
        assertTrue(two, two.startsWith("2 downloads stopped when QuestShelf closed: Beat Game, Echo Caverns."))
    }

    @Test
    fun aRecheckThatCannotTellWhatIsInstalledDoesNotSayItChanged() {
        val unknown = installedNotAsDecidedText("Beat Game", InstalledNow.Version(10), InstalledNow.Unknown)
        assertEquals(
            "QuestShelf could not check which version of Beat Game is installed just now, so nothing was installed or " +
                "changed. Press Try again.",
            unknown,
        )
        assertFalse(unknown, unknown.contains("changed on the headset"))
        val changed = installedNotAsDecidedText("Beat Game", InstalledNow.Version(10), InstalledNow.Version(12))
        assertEquals(installedChangedText("Beat Game", InstalledNow.Version(10), InstalledNow.Version(12)), changed)
        assertTrue(changed, changed.contains("changed on the headset"))
    }

    @Test
    fun aServerThatStartsEveryTryOverIsSaidPlainly() {
        val failed = startedOverFailure("Beat Game", "beat.apk")
        assertFalse(failed.blocked)
        assertTrue(failed.message, failed.message.contains("kept breaking off"))
        assertTrue(failed.message, failed.message.contains("sent beat.apk from the beginning again"))
        assertTrue(failed.message, failed.message.contains("press Try again"))
        // Nothing is kept from a try that started over: it does not say so.
        assertFalse(failed.message, failed.message.contains("is kept"))
    }

    @Test
    fun aDeleteThatMustWaitSaysWhyThatNothingWasDeletedAndWhatToDo() {
        // Written to follow the Storage page's "Could not delete the download of X: ".
        val withAndroid = deleteRefusedReason(DeleteRefusal.WithAndroid)
        assertTrue(withAndroid, withAndroid.startsWith("Android has the install now"))
        assertTrue(withAndroid, withAndroid.contains("Nothing was deleted."))
        assertTrue(withAndroid, withAndroid.contains("system install prompt"))
        val installing = deleteRefusedReason(DeleteRefusal.Installing)
        assertTrue(installing, installing.startsWith("it is being installed right now"))
        assertTrue(installing, installing.contains("Nothing was deleted."))
        assertTrue(installing, installing.contains("deletes it when the install has finished"))
        val inLine = deleteRefusedReason(DeleteRefusal.InLineToInstall)
        assertTrue(inLine, inLine.contains("Nothing was deleted."))
        assertTrue(inLine, inLine.contains("Press Stop install first"))
        assertEquals(
            "Could not delete the download of Beat Game: " + deleteRefusedReason(DeleteRefusal.Installing),
            deleteRefusedText("Beat Game", DeleteRefusal.Installing),
        )
        // The task manager uses these same functions (PipelineSafetyTest checks each refusal there).
        for (refusal in DeleteRefusal.entries) {
            val text = deleteRefusedReason(refusal)
            assertFalse(text, text.contains("uninstall", ignoreCase = true))
        }
    }

    @Test
    fun oneRuleSaysWhenADownloadMayBeDeleted() {
        val mayDelete = listOf(
            TaskState.Preparing(PrepStep.Planning), TaskState.WaitingForDownload("x", 1), TaskState.Downloading(1, 2, 3),
            TaskState.Verifying(1, 2, "a"), TaskState.Checking(0, -1, CheckKind.App), TaskState.Checking(1, 2, CheckKind.GameData),
            TaskState.Paused(1, 2), TaskState.ReadyToInstall(), TaskState.Failed("x"), TaskState.Done,
        )
        for (state in mayDelete) assertNull("$state", deleteRefusal(state, committed = false))
        // From the moment the install starts, whatever the job's gate says.
        assertEquals(DeleteRefusal.InLineToInstall, deleteRefusal(TaskState.WaitingForInstall("x"), committed = false))
        for (state in listOf(TaskState.HandingOver(1, 2), TaskState.HandingOver(2, 2), TaskState.Installing)) {
            assertEquals("$state", DeleteRefusal.WithAndroid, deleteRefusal(state, committed = false))
            assertEquals("$state", DeleteRefusal.WithAndroid, deleteRefusal(state, committed = true))
        }
        for (state in listOf(TaskState.PlacingData(1, 1, 1, 2), TaskState.Finishing(FinishStep.CleaningUp))) {
            assertEquals("$state", DeleteRefusal.Installing, deleteRefusal(state, committed = false))
        }
        // Past the point of no return while the state still shows the download (no APK to install, the
        // game data is about to be placed): only the task manager knows, and it refuses.
        for (state in listOf(TaskState.Downloading(2, 2, 0), TaskState.Checking(1, 2, CheckKind.GameData), TaskState.WaitingForInstall("x"))) {
            assertEquals("$state", DeleteRefusal.Installing, deleteRefusal(state, committed = true))
        }
    }

    @Test
    fun theFirstSentenceOfEveryFailureSaysTheCauseOnItsOwn() {
        // A notice quotes a failure only up to its first ". ": that part must name the game or file.
        val texts = listOf(
            ConnectException("Failed to connect to /10.0.0.2:80. Retry."), UnknownHostException("x"), SocketTimeoutException("x"),
            SocketException("x"), SSLHandshakeException("x"), IOException("The server answered 503 for beat.apk"),
            IOException("The server keeps rejecting the download of beat.apk"), IOException("Disk said no. Really."),
            IOException("write failed: ENOSPC (No space left on device)"),
        ).map { text(it) } + notEnoughSpaceText("Beat Game", 3L shl 30, 1L shl 30) +
            notEnoughSpaceToUnpackText("Beat Game", 9L shl 30, 2L shl 30)
        for (text in texts) {
            val first = text.substringBefore(". ")
            assertTrue(text, first.contains("Beat Game") || first.contains("beat.apk"))
            assertFalse(text, first.contains("Disk said no"))
        }
    }
}
