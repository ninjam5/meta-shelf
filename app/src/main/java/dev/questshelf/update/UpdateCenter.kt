package dev.questshelf.update

import dev.questshelf.AppInventory
import dev.questshelf.CatalogStore
import dev.questshelf.UpdateController
import dev.questshelf.data.CatalogState
import dev.questshelf.install.InstalledLedger
import dev.questshelf.install.ObbInstaller
import dev.questshelf.install.refreshDue
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.withContext
import java.io.IOException

/**
 * Notices updates: every installed game whose catalog entry has a higher version code, with the
 * plan of what updating it takes. "What version is out there" is only ever the catalog: a check
 * is a catalog load, done at start-up, on request ([checkNow], which also scans the installed apps
 * again), and when the last successful one is older than the refresh interval ([refreshIfDue]).
 * No background work.
 *
 * The list is for display, so it is built from the installed-apps ledger (which may be the saved
 * list from an earlier run); the update itself decides from a fresh scan.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class UpdateCenter(
    scope: CoroutineScope,
    private val catalog: CatalogStore,
    private val inventory: AppInventory,
    private val records: InstallRecordStore,
    private val obbInstaller: ObbInstaller,
    private val packageFacts: PackageFacts,
    private val ownPackage: String,
    private val clock: () -> Long = System::currentTimeMillis,
    private val io: CoroutineDispatcher = Dispatchers.IO,
) : UpdateController {

    override val state: StateFlow<UpdatesState> =
        combine(catalog.state, inventory.ledger, records.records) { catalog, ledger, _ -> catalog to ledger }
            .mapLatest { (catalog, ledger) -> withContext(io) { compute(catalog, ledger) } }
            .stateIn(scope, SharingStarted.Eagerly, UpdatesState())

    /** Checks for updates now: loads the catalog and scans the installed apps again. */
    override fun checkNow() {
        catalog.refresh()
        inventory.refresh()
    }

    /** Loads the catalog again if its last successful load is older than the refresh interval. */
    fun refreshIfDue() {
        val current = catalog.state.value
        if (refreshDue(current.checkedAt, clock(), current.loading)) catalog.refresh()
    }

    private fun compute(catalog: CatalogState, ledger: InstalledLedger): UpdatesState {
        val installed = ledger.entries.associateBy { it.packageName }
        val items = mutableListOf<AvailableUpdate>()
        val notOffered = mutableListOf<NotOfferedUpdate>()
        for (game in availableUpdates(catalog.catalog?.games.orEmpty(), ledger.versions)) {
            val entry = installed.getValue(game.packageName)
            val record = records.find(game.packageName)
            val installer = packageFacts.installerOf(game.packageName)
            val otherInstaller = installedByAnother(installer, ownPackage)
            // When Android last installed it, if that is the version the list shows.
            val updatedAt = packageFacts.installed(game.packageName)?.takeIf { it.versionCode == entry.versionCode }?.updatedAt
            // Game data the job would refuse to put on the headset: the same rule the job uses.
            gameDataRefusal(game, entry.versionCode, needsApkStep(game, entry.versionCode), record, otherInstaller, updatedAt)?.let { reason ->
                notOffered += NotOfferedUpdate(game, reason)
                continue
            }
            val folder = try {
                obbInstaller.listFiles(game.packageName)
            } catch (e: IOException) {
                // Only an estimate for the page: an unreadable folder counts as empty (everything downloaded).
                emptyList()
            }
            items += AvailableUpdate(
                game = game,
                installedVersionCode = entry.versionCode,
                installedVersionName = entry.versionName,
                plan = planUpdate(game, entry.versionCode, record, folder, otherInstaller = otherInstaller, installedUpdatedAt = updatedAt),
                installedByAnotherApp = installer != ownPackage,
            )
        }
        return UpdatesState(
            items = items,
            checking = catalog.loading,
            lastCheckedAt = catalog.checkedAt,
            error = catalog.error,
            notOffered = notOffered,
        )
    }
}
