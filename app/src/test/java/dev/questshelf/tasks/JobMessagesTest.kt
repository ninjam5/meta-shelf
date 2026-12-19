package dev.questshelf.tasks

import dev.questshelf.download.FatalDownloadException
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
    fun aDeleteThatMustWaitSaysWhyThatNothingWasDeletedAndWhatToDo() {
        // Written to follow the Storage page's "Could not delete the download of X: ".
        val withAndroid = deleteRefusedReason(withAndroid = true)
        assertTrue(withAndroid, withAndroid.startsWith("Android has the install now"))
        assertTrue(withAndroid, withAndroid.contains("Nothing was deleted."))
        assertTrue(withAndroid, withAndroid.contains("system install prompt"))
        val installing = deleteRefusedReason(withAndroid = false)
        assertTrue(installing, installing.startsWith("it is being installed right now"))
        assertTrue(installing, installing.contains("Nothing was deleted."))
        assertTrue(installing, installing.contains("deletes it when the install has finished"))
        assertEquals(
            "Could not delete the download of Beat Game: " + deleteRefusedReason(withAndroid = false),
            deleteRefusedText("Beat Game", withAndroid = false),
        )
    }

    @Test
    fun theFirstSentenceOfEveryFailureSaysTheCauseOnItsOwn() {
        // A notice quotes a failure only up to its first ". ": that part must name the game or file.
        val texts = listOf(
            ConnectException("Failed to connect to /10.0.0.2:80. Retry."), UnknownHostException("x"), SocketTimeoutException("x"),
            SocketException("x"), SSLHandshakeException("x"), IOException("The server answered 503 for beat.apk"),
            IOException("The server keeps rejecting the download of beat.apk"), IOException("Disk said no. Really."),
            IOException("write failed: ENOSPC (No space left on device)"),
        ).map { text(it) } + notEnoughSpaceText("Beat Game", 3L shl 30, 1L shl 30)
        for (text in texts) {
            val first = text.substringBefore(". ")
            assertTrue(text, first.contains("Beat Game") || first.contains("beat.apk"))
            assertFalse(text, first.contains("Disk said no"))
        }
    }
}
