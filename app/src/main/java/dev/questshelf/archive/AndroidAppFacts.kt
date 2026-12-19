package dev.questshelf.archive

import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import androidx.core.content.pm.PackageInfoCompat
import androidx.core.graphics.drawable.toBitmap
import dev.questshelf.install.ObbInstaller
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/** [AppFacts] read from Android's package manager. Blocking; call from an IO thread. */
class AndroidAppFacts(
    private val context: Context,
    private val obbInstaller: ObbInstaller,
) : AppFacts {

    private val pm: PackageManager get() = context.packageManager

    /**
     * Without MATCH_UNINSTALLED_PACKAGES the package manager does not see a package that was
     * uninstalled with its data kept, so this is "installed for this user".
     */
    override fun isInstalled(packageName: String): Boolean? = try {
        pm.getPackageInfo(packageName, 0)
        true
    } catch (e: PackageManager.NameNotFoundException) {
        false
    } catch (e: Exception) {
        null
    }

    override fun details(packageName: String): AppDetails? {
        val info = try {
            pm.getPackageInfo(packageName, 0)
        } catch (e: PackageManager.NameNotFoundException) {
            return null
        }
        val app = info.applicationInfo ?: return null
        val apkBytes = File(app.sourceDir).length() + app.splitSourceDirs.orEmpty().sumOf { File(it).length() }
        // A size estimate for the record only: an unreadable folder counts as 0.
        val obbBytes = runCatching {
            obbInstaller.dirFor(packageName).walkBottomUp().filter { it.isFile }.sumOf { it.length() }
        }.getOrDefault(0L)
        return AppDetails(
            label = app.loadLabel(pm).toString(),
            versionCode = PackageInfoCompat.getLongVersionCode(info),
            versionName = info.versionName.orEmpty(),
            appBytes = apkBytes,
            obbBytes = obbBytes,
        )
    }

    /** Draws the launcher icon at 144 x 144 and writes it as PNG, first under a temporary name. */
    override fun saveIcon(packageName: String, target: File): Boolean {
        val bitmap = pm.getApplicationIcon(packageName).toBitmap(ICON_SIZE, ICON_SIZE, Bitmap.Config.ARGB_8888)
        val temp = File(target.parentFile, target.name + ".tmp")
        val written = temp.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        if (!written) {
            temp.delete()
            return false
        }
        Files.move(temp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        return true
    }

    private companion object {
        const val ICON_SIZE = 144
    }
}
