package dev.questshelf.install

import android.content.Context
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.content.pm.Signature
import android.os.Build
import androidx.core.content.pm.PackageInfoCompat
import dev.questshelf.update.ApkFacts
import dev.questshelf.update.InstalledFacts
import dev.questshelf.update.PackageFacts
import dev.questshelf.update.SigningFacts
import java.io.File
import java.security.MessageDigest

/**
 * [PackageFacts] read from Android's package manager. Blocking; call from an IO thread.
 *
 * Reading an APK with [PackageManager.GET_SIGNING_CERTIFICATES] verifies its signature, which
 * reads the whole file once. A file the parser cannot read gives null, never an exception.
 */
class AndroidPackageFacts(private val context: Context) : PackageFacts {

    private val pm: PackageManager get() = context.packageManager

    override fun readApk(apk: File): ApkFacts? {
        val info = try {
            if (Build.VERSION.SDK_INT >= 33) {
                pm.getPackageArchiveInfo(apk.path, PackageManager.PackageInfoFlags.of(SIGNING_FLAG))
            } else {
                @Suppress("DEPRECATION")
                pm.getPackageArchiveInfo(apk.path, SIGNING_FLAG.toInt())
            }
        } catch (e: RuntimeException) {
            // The parser is the framework's; anything it throws means "could not read", which is not a reason to block.
            null
        } ?: return null
        return ApkFacts(info.packageName, PackageInfoCompat.getLongVersionCode(info), signingOf(info))
    }

    override fun installed(packageName: String): InstalledFacts? {
        val info = try {
            if (Build.VERSION.SDK_INT >= 33) {
                pm.getPackageInfo(packageName, PackageManager.PackageInfoFlags.of(SIGNING_FLAG))
            } else {
                @Suppress("DEPRECATION")
                pm.getPackageInfo(packageName, SIGNING_FLAG.toInt())
            }
        } catch (e: PackageManager.NameNotFoundException) {
            return null
        } catch (e: RuntimeException) {
            return null
        }
        return InstalledFacts(
            versionCode = PackageInfoCompat.getLongVersionCode(info),
            signing = signingOf(info),
            // 0 means the package manager did not say.
            updatedAt = info.lastUpdateTime.takeIf { it > 0 },
        )
    }

    override fun installerOf(packageName: String): String? = try {
        if (Build.VERSION.SDK_INT >= 30) {
            pm.getInstallSourceInfo(packageName).installingPackageName
        } else {
            @Suppress("DEPRECATION")
            pm.getInstallerPackageName(packageName)
        }
    } catch (e: PackageManager.NameNotFoundException) {
        null
    } catch (e: RuntimeException) {
        null
    }

    override fun isInstalled(packageName: String): Boolean? = try {
        pm.getPackageInfo(packageName, 0)
        true
    } catch (e: PackageManager.NameNotFoundException) {
        false
    } catch (e: RuntimeException) {
        null
    }

    /**
     * The certificates of [info]: the ones signing it now, and the lineage it proves (rotation).
     * Null if the package manager gave none.
     */
    private fun signingOf(info: PackageInfo): SigningFacts? {
        val signing = info.signingInfo ?: return null
        val current = signing.apkContentsSigners.orEmpty().map(::fingerprint).toSet()
        if (current.isEmpty()) return null
        val history = if (signing.hasMultipleSigners()) {
            current
        } else {
            current + signing.signingCertificateHistory.orEmpty().map(::fingerprint)
        }
        return SigningFacts(current, history)
    }

    private fun fingerprint(signature: Signature): String =
        MessageDigest.getInstance("SHA-256").digest(signature.toByteArray()).joinToString("") { "%02x".format(it) }

    private companion object {
        const val SIGNING_FLAG = PackageManager.GET_SIGNING_CERTIFICATES.toLong()
    }
}
