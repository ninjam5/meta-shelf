package dev.questshelf.update

import dev.questshelf.data.Game
import java.io.File

/**
 * Who signed a package, as SHA-256 fingerprints of the certificates (lower-case hex).
 * [current] signs it now; [history] is every certificate it has proven it may use, [current]
 * included (key rotation, APK Signature Scheme v3). With several signers there is no rotation and
 * [history] equals [current].
 */
data class SigningFacts(val current: Set<String>, val history: Set<String>)

/** What the downloaded APK says about itself. */
data class ApkFacts(val packageName: String, val versionCode: Long, val signing: SigningFacts?)

/**
 * The installed copy of a package. [updatedAt] is when Android last installed or updated it
 * (`PackageInfo.lastUpdateTime`, wall-clock milliseconds); null if it did not say.
 */
data class InstalledFacts(val versionCode: Long, val signing: SigningFacts?, val updatedAt: Long? = null)

/** Reads package facts from Android. Blocking; call from an IO thread. */
interface PackageFacts {
    /** Facts of the downloaded base APK [apk]; null if it cannot be read (not an APK, damaged, refused by the parser). */
    fun readApk(apk: File): ApkFacts?

    /** Facts of the installed [packageName]; null if it is not installed or cannot be read. */
    fun installed(packageName: String): InstalledFacts?

    /** The package that installed [packageName] (its installer of record); null if none, unknown, or not installed. */
    fun installerOf(packageName: String): String?

    /** True if [packageName] is installed for this user, false if not, null if it could not be told. */
    fun isInstalled(packageName: String): Boolean?
}

/** Why a downloaded APK is not handed to the system. */
enum class BlockReason { WrongPackage, OlderVersion, DifferentPublisher }

sealed interface ApkVerdict {
    /** Go on to the system install. [apkVersion] is the APK's own version code, if it could be read. */
    data class Proceed(val apkVersion: Long?) : ApkVerdict

    /** Do not install; [message] says why, for the task. */
    data class Blocked(val reason: BlockReason, val message: String) : ApkVerdict
}

/**
 * Decides, before the system prompt, whether the downloaded APK can be installed over what is
 * there. Android remains the final judge: anything this cannot tell goes on to the system.
 *
 * - The APK could not be read: proceed (the system will say what is wrong, if anything).
 * - Its package name is not the catalog entry's: blocked, the entry is wrong.
 * - Not installed: proceed.
 * - Signed by a different publisher than the installed copy: blocked. A rotated key (the APK's
 *   history contains the installed signer, or the installed copy's history contains the APK's
 *   signer) is left for Android to decide; so is anything with unreadable certificates.
 * - Older than the installed version: blocked.
 */
fun checkDownloadedApk(game: Game, apk: ApkFacts?, installed: InstalledFacts?): ApkVerdict {
    if (apk == null) return ApkVerdict.Proceed(null)
    if (apk.packageName != game.packageName) {
        return ApkVerdict.Blocked(BlockReason.WrongPackage, wrongPackageText(game, apk.packageName))
    }
    if (installed == null) return ApkVerdict.Proceed(apk.versionCode)
    if (samePublisher(apk.signing, installed.signing) == false) {
        return ApkVerdict.Blocked(BlockReason.DifferentPublisher, differentPublisherText(game.title))
    }
    if (apk.versionCode < installed.versionCode) {
        return ApkVerdict.Blocked(BlockReason.OlderVersion, olderVersionText(game.title, apk.versionCode, installed.versionCode))
    }
    return ApkVerdict.Proceed(apk.versionCode)
}

/**
 * True if [apk] is signed like [installed] or by a key the lineage links to it (rotation either
 * way; Android supports rotation for a single signer only, so several signers must match exactly);
 * false otherwise; null if either is not known.
 */
fun samePublisher(apk: SigningFacts?, installed: SigningFacts?): Boolean? {
    if (apk == null || installed == null || apk.current.isEmpty() || installed.current.isEmpty()) return null
    if (apk.current == installed.current) return true
    // Key rotation exists only for a single signer; several signers must match exactly.
    if (apk.current.size != 1 || installed.current.size != 1) return false
    // Rotated forward: the new key's lineage includes the installed one.
    if (apk.history.containsAll(installed.current)) return true
    // The installed copy was rotated and this file is signed with an older key of its lineage.
    if (installed.history.containsAll(apk.current)) return true
    return false
}

fun wrongPackageText(game: Game, apkPackage: String): String =
    "The downloaded file is the app $apkPackage, not ${game.packageName}, so the library entry for ${game.title} " +
        "is wrong. Nothing was installed. Fix the entry in your catalog file, then try again."

fun olderVersionText(title: String, apkVersion: Long, installedVersion: Long): String =
    "The downloaded file is an older version of $title (build $apkVersion) than the one installed " +
        "(build $installedVersion). Android does not install an older version over a newer one, so nothing was " +
        "installed. The installed game and its saves are untouched."

fun differentPublisherText(title: String): String =
    "The downloaded file of $title is signed by a different publisher than the installed copy. Android will " +
        "refuse it, so nothing was installed. The installed game and its saves are untouched. The only way to " +
        "install this file would be to remove the installed game first, which deletes its saves."
