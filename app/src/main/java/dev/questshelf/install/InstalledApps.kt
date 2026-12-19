package dev.questshelf.install

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ApplicationInfo
import androidx.core.content.ContextCompat
import androidx.core.content.pm.PackageInfoCompat
import dev.questshelf.AppInventory
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

data class InstalledApp(
    val packageName: String,
    val label: String,
    val versionName: String,
    val versionCode: Long,
)

/** Keeps track of what is installed on the headset, and refreshes when that changes. */
class InstalledApps(
    private val context: Context,
    private val scope: CoroutineScope,
) : AppInventory {
    private val _versions = MutableStateFlow<Map<String, Long>>(emptyMap())

    /** Version code of every installed package, by package name. */
    override val versions: StateFlow<Map<String, Long>> = _versions.asStateFlow()

    private val _apps = MutableStateFlow<List<InstalledApp>>(emptyList())

    /** Apps the user installed (system apps and this app left out), sorted by name. */
    override val apps: StateFlow<List<InstalledApp>> = _apps.asStateFlow()

    init {
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_PACKAGE_ADDED)
            addAction(Intent.ACTION_PACKAGE_REMOVED)
            addAction(Intent.ACTION_PACKAGE_REPLACED)
            addDataScheme("package")
        }
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) = refresh()
        }
        ContextCompat.registerReceiver(context, receiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
        refresh()
    }

    fun refresh() {
        scope.launch(Dispatchers.IO) {
            val pm = context.packageManager
            val packages = runCatching { pm.getInstalledPackages(0) }.getOrDefault(emptyList())
            _versions.value = packages.associate { it.packageName to PackageInfoCompat.getLongVersionCode(it) }
            _apps.value = packages
                .mapNotNull { info ->
                    val app = info.applicationInfo ?: return@mapNotNull null
                    if (app.flags and ApplicationInfo.FLAG_SYSTEM != 0) return@mapNotNull null
                    if (info.packageName == context.packageName) return@mapNotNull null
                    InstalledApp(
                        packageName = info.packageName,
                        label = app.loadLabel(pm).toString(),
                        versionName = info.versionName.orEmpty(),
                        versionCode = PackageInfoCompat.getLongVersionCode(info),
                    )
                }
                .sortedBy { it.label.lowercase() }
        }
    }

    /** Starts the app. Returns false if it has nothing that can be launched. */
    override fun launch(packageName: String): Boolean {
        val intent = context.packageManager.getLaunchIntentForPackage(packageName) ?: return false
        return runCatching { context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }.isSuccess
    }
}
