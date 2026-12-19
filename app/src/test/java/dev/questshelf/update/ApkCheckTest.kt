package dev.questshelf.update

import dev.questshelf.data.Game
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ApkCheckTest {

    private val game = Game(id = "beat", title = "Beat Game", packageName = "com.beat.game", versionCode = 11)

    private fun signed(vararg current: String, history: Set<String> = current.toSet()) = SigningFacts(current.toSet(), history + current)

    private val publisher = signed("aaaa")
    private val stranger = signed("ffff")

    private fun apk(version: Long = 11, pkg: String = "com.beat.game", signing: SigningFacts? = publisher) =
        ApkFacts(pkg, version, signing)

    private fun installed(version: Long = 10, signing: SigningFacts? = publisher) = InstalledFacts(version, signing)

    private fun blocked(verdict: ApkVerdict): BlockReason? = (verdict as? ApkVerdict.Blocked)?.reason

    @Test
    fun aNewerVersionFromTheSamePublisherGoesAhead() {
        assertEquals(ApkVerdict.Proceed(11), checkDownloadedApk(game, apk(), installed()))
    }

    @Test
    fun theSameVersionAgainGoesAhead() {
        assertEquals(ApkVerdict.Proceed(10), checkDownloadedApk(game, apk(version = 10), installed(version = 10)))
    }

    @Test
    fun aFirstInstallOnlyNeedsTheRightPackage() {
        assertEquals(ApkVerdict.Proceed(3), checkDownloadedApk(game, apk(version = 3, signing = stranger), null))
    }

    @Test
    fun anUnreadableApkIsNotBlocked() {
        assertEquals(ApkVerdict.Proceed(null), checkDownloadedApk(game, null, installed()))
        assertEquals(ApkVerdict.Proceed(null), checkDownloadedApk(game, null, null))
    }

    @Test
    fun theWrongPackageIsBlockedAsAWrongCatalogEntry() {
        val verdict = checkDownloadedApk(game, apk(pkg = "com.other.app"), installed())
        assertEquals(BlockReason.WrongPackage, blocked(verdict))
        val text = (verdict as ApkVerdict.Blocked).message
        assertTrue(text, text.contains("com.other.app"))
        assertTrue(text, text.contains("library entry"))
        // Also for a first install.
        assertEquals(BlockReason.WrongPackage, blocked(checkDownloadedApk(game, apk(pkg = "com.other.app"), null)))
    }

    @Test
    fun anOlderVersionIsBlockedAndTheSavesAreSaidToBeUntouched() {
        val verdict = checkDownloadedApk(game, apk(version = 9), installed(version = 10))
        assertEquals(BlockReason.OlderVersion, blocked(verdict))
        val text = (verdict as ApkVerdict.Blocked).message
        assertTrue(text, text.contains("older"))
        assertTrue(text, text.contains("saves are untouched"))
        assertFalse(text, text.contains("uninstall", ignoreCase = true))
    }

    @Test
    fun anotherPublisherIsBlockedWithTheCostOfRemovingTheGameSpelledOut() {
        val verdict = checkDownloadedApk(game, apk(signing = stranger), installed())
        assertEquals(BlockReason.DifferentPublisher, blocked(verdict))
        val text = (verdict as ApkVerdict.Blocked).message
        assertTrue(text, text.contains("different publisher"))
        assertTrue(text, text.contains("saves are untouched"))
        assertTrue(text, text.contains("which deletes its saves"))
        assertFalse(text, text.contains("uninstall", ignoreCase = true))
    }

    @Test
    fun anotherPublisherWithAnOlderVersionIsExplainedAsAnotherPublisher() {
        assertEquals(BlockReason.DifferentPublisher, blocked(checkDownloadedApk(game, apk(version = 1, signing = stranger), installed())))
    }

    @Test
    fun aKeyRotatedForwardIsLeftToAndroid() {
        // The new APK is signed with a new key whose lineage includes the installed one.
        val rotated = signed("bbbb", history = setOf("aaaa"))
        assertEquals(ApkVerdict.Proceed(11), checkDownloadedApk(game, apk(signing = rotated), installed()))
    }

    @Test
    fun aFileSignedWithAnOlderKeyOfTheInstalledLineageIsLeftToAndroid() {
        val installedRotated = signed("bbbb", history = setOf("aaaa"))
        assertEquals(ApkVerdict.Proceed(11), checkDownloadedApk(game, apk(signing = publisher), installed(signing = installedRotated)))
    }

    @Test
    fun aLineageThatDoesNotContainTheInstalledKeyIsStillAnotherPublisher() {
        val otherLineage = signed("bbbb", history = setOf("cccc"))
        assertEquals(BlockReason.DifferentPublisher, blocked(checkDownloadedApk(game, apk(signing = otherLineage), installed())))
    }

    @Test
    fun severalSignersAreComparedAsASet() {
        val two = signed("aaaa", "dddd")
        assertEquals(ApkVerdict.Proceed(11), checkDownloadedApk(game, apk(signing = signed("dddd", "aaaa")), installed(signing = two)))
        assertEquals(BlockReason.DifferentPublisher, blocked(checkDownloadedApk(game, apk(signing = signed("aaaa")), installed(signing = two))))
    }

    @Test
    fun unreadableCertificatesAreLeftToAndroid() {
        assertEquals(ApkVerdict.Proceed(11), checkDownloadedApk(game, apk(signing = null), installed()))
        assertEquals(ApkVerdict.Proceed(11), checkDownloadedApk(game, apk(), installed(signing = null)))
        assertEquals(ApkVerdict.Proceed(11), checkDownloadedApk(game, apk(signing = SigningFacts(emptySet(), emptySet())), installed()))
        assertNull(samePublisher(null, publisher))
        // An older version is still caught when the certificates cannot be compared.
        assertEquals(BlockReason.OlderVersion, blocked(checkDownloadedApk(game, apk(version = 9, signing = null), installed())))
    }
}
