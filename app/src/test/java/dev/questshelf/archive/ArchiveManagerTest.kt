package dev.questshelf.archive

import dev.questshelf.install.InstalledLedger
import dev.questshelf.install.LedgerEntry
import dev.questshelf.install.LedgerSource
import dev.questshelf.AppInventory
import dev.questshelf.NoticeBoard
import dev.questshelf.NoticeKind
import dev.questshelf.install.InstalledApp
import dev.questshelf.ui.archiveNoticeKind
import dev.questshelf.privileged.AdbShellHelper
import dev.questshelf.privileged.HelperNotConnectedException
import dev.questshelf.privileged.HelperState
import dev.questshelf.privileged.PrivilegedShell
import dev.questshelf.privileged.ShellCommand
import dev.questshelf.privileged.ShellResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.Collections

class ArchiveManagerTest {

    @get:Rule
    val temp = TemporaryFolder()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @After
    fun tearDown() = scope.cancel()

    private val pkg = "com.deepwell.echocaverns"
    private val gb = 1024L * 1024 * 1024

    // ---- fakes ----

    /** Every shell command run, in order. */
    private val events: MutableList<String> = Collections.synchronizedList(mutableListOf())

    private inner class FakeShell : PrivilegedShell {
        override val state = MutableStateFlow<HelperState>(HelperState.Connected)

        /** Answers by command text; anything not listed gets [defaultAnswer]. */
        val answers = mutableMapOf<String, ShellResult>()

        /** A command whose text is here breaks the connection instead of answering. */
        val breakOn = mutableSetOf<String>()

        /** Runs just before a command answers. */
        var onRun: (String) -> Unit = {}

        override fun connect() = Unit
        override fun disconnect() = Unit

        override suspend fun run(command: ShellCommand): ShellResult {
            events += command.text
            onRun(command.text)
            if (command.text in breakOn) throw HelperNotConnectedException(AdbShellHelper.CONNECTION_LOST)
            return answers[command.text] ?: defaultAnswer(command.text)
        }
    }

    /** How a headset that archives correctly answers. */
    private fun defaultAnswer(text: String): ShellResult = when {
        text.startsWith("pm uninstall") -> ShellResult(0, "Success\n")
        text.startsWith("pm list packages -u") -> ShellResult(0, "package:$pkg\n")
        text.startsWith("pm list packages") -> ShellResult(0, "")
        text.startsWith("ls -d ") -> ShellResult(0, text.removePrefix("ls -d ") + "\n")
        text.startsWith("rm -rf ") -> ShellResult(0, "")
        else -> ShellResult(127, "unexpected command")
    }

    private inner class FakeFacts : AppFacts {
        val installed = mutableMapOf<String, Boolean?>()
        val details = mutableMapOf<String, AppDetails>()
        var iconFails = false

        /** When set, saving the icon throws this instead. */
        var iconThrows: Exception? = null
        var iconCalls = 0

        /** How often Android was asked whether an app is installed. */
        val asks = java.util.concurrent.atomic.AtomicInteger(0)

        override fun isInstalled(packageName: String): Boolean? {
            asks.incrementAndGet()
            return installed[packageName]
        }
        override fun details(packageName: String): AppDetails? = details[packageName]
        override fun saveIcon(packageName: String, target: File): Boolean {
            iconCalls++
            iconThrows?.let { throw it }
            if (iconFails) throw IllegalStateException("no icon")
            target.writeText("png")
            return true
        }
    }

    private val shell = FakeShell()
    private val facts = FakeFacts().apply {
        installed[pkg] = true
        details[pkg] = AppDetails("Echo Caverns", versionCode = 42, versionName = "1.4.2", appBytes = 1 * gb, obbBytes = 3 * gb)
    }
    private val apps = MutableStateFlow(
        listOf(
            InstalledApp(pkg, "Echo Caverns", "1.4.2", 42),
            InstalledApp("dev.questshelf", "QuestShelf", "0.1.0", 1),
        ),
    )
    private val versions = MutableStateFlow<Map<String, Long>>(emptyMap())
    private val inventory = object : AppInventory {
        override val versions: StateFlow<Map<String, Long>> = this@ArchiveManagerTest.versions
        override val apps: StateFlow<List<InstalledApp>> = this@ArchiveManagerTest.apps
        override val ledger: StateFlow<InstalledLedger> = MutableStateFlow(InstalledLedger())
        override fun refresh() = Unit
        override fun launch(packageName: String) = false
    }
    private val notices = NoticeBoard()
    private var refreshes = 0
    private var storeFileOverride: File? = null
    private val storeFile: File get() = storeFileOverride ?: File(temp.root, "archive/archived.json")

    private val store by lazy { ArchiveStore(storeFile) }

    private val manager by lazy {
        ArchiveManager(
            scope = scope,
            shell = shell,
            store = store,
            inventory = inventory,
            facts = facts,
            notices = notices,
            ownPackage = "dev.questshelf",
            userId = 0,
            refresh = { refreshes++ },
            clock = { 1_766_000_000_000 },
        )
    }

    private fun archive(packageName: String = pkg) = runBlocking { manager.archive(packageName) }
    private fun deleteKept(packageName: String = pkg) = runBlocking { manager.deleteKeptData(packageName) }

    private val uninstallK = "pm uninstall -k --user 0 $pkg"
    private val listInstalled = "pm list packages --user 0 $pkg"
    private val listKept = "pm list packages -u --user 0 $pkg"
    private val lsData = "ls -d /sdcard/Android/data/$pkg"
    private val rmObb = "rm -rf /sdcard/Android/obb/$pkg"
    private val rmData = "rm -rf /sdcard/Android/data/$pkg"
    private val uninstallFull = "pm uninstall --user 0 $pkg"

    private fun commands() = events.toList()

    // ---- archiving: the whole way ----

    @Test
    fun archivingRunsEveryStepInOrder() {
        val result = archive()

        assertTrue("$result", result is ArchiveResult.Archived)
        assertEquals(listOf(lsData, uninstallK, listInstalled, listKept, lsData, rmObb), commands())
        val record = store.find(pkg)!!
        assertEquals(
            ArchivedApp(
                packageName = pkg,
                label = "Echo Caverns",
                versionCode = 42,
                versionName = "1.4.2",
                archivedAt = 1_766_000_000_000,
                freedBytes = 4 * gb,
                hasIcon = true,
                finished = true,
                keptConfirmed = true,
                dataFolderBefore = Check.Yes,
                dataFolder = Check.Yes,
                obbRemoved = true,
            ),
            record,
        )
        assertTrue(store.iconFile(pkg)!!.isFile)
        assertTrue(refreshes > 0)
        assertTrue(result.message, result.message.contains("Echo Caverns is archived"))
        assertTrue(result.message, result.message.contains("kept on the headset"))
        assertTrue(result.message, result.message.contains("About 4.0 GB freed"))
    }

    @Test
    fun theRecordIsSavedAsUnfinishedBeforeTheAppIsTouched() {
        var recordWhenUninstalling: ArchivedApp? = null
        var busyWhenUninstalling: Set<String> = emptySet()
        shell.onRun = { text ->
            if (text == uninstallK) {
                // Read from the file, as a crash at this moment would leave it.
                recordWhenUninstalling = ArchiveStore(storeFile).also { it.load() }.find(pkg)
                busyWhenUninstalling = manager.busy.value
            }
        }
        archive()

        assertEquals(false, recordWhenUninstalling?.finished)
        assertEquals(setOf(pkg), busyWhenUninstalling)
        assertEquals(emptySet<String>(), manager.busy.value)
    }

    @Test
    fun theUnfinishedRecordIsNotShownAsArchived() {
        var shownWhileRunning: List<ArchivedApp>? = null
        shell.onRun = { text -> if (text == uninstallK) shownWhileRunning = manager.archived.value }
        archive()
        assertEquals(emptyList<ArchivedApp>(), shownWhileRunning)
    }

    // ---- step 1 and 2: refusals before anything runs ----

    @Test
    fun onlyUserInstalledAppsCanBeArchived() {
        for (name in listOf("com.android.systemui", "dev.questshelf", "com.other.notlisted")) {
            val result = archive(name)
            assertTrue("$name: $result", result is ArchiveResult.Refused)
        }
        assertEquals(emptyList<String>(), events.toList())
        assertEquals(emptyList<ArchivedApp>(), store.records.value)
        assertEquals(0, facts.iconCalls)
    }

    @Test
    fun aSavedLedgerIsNotEnoughToArchive() {
        // Before a scan of this run (or after a failed one) the decision list is empty, while the
        // saved ledger on screen still lists the app. Archive must go by the decision list.
        apps.value = emptyList()
        val shown = (inventory.ledger as MutableStateFlow<InstalledLedger>)
        shown.value = InstalledLedger(
            entries = listOf(LedgerEntry(pkg, "Echo Caverns", 42, "1.4.2", null, 1, 1)),
            scannedAt = 1,
            source = LedgerSource.Saved,
        )
        val result = archive()
        assertTrue("$result", result is ArchiveResult.Refused)
        assertEquals(emptyList<String>(), events.toList())
        assertEquals(emptyList<ArchivedApp>(), store.records.value)
    }

    @Test
    fun anInvalidPackageNameIsRefusedEvenIfListed() {
        val hostile = "com.bad;reboot"
        apps.value = apps.value + InstalledApp(hostile, "Bad", "1", 1)
        val result = archive(hostile)
        assertTrue("$result", result is ArchiveResult.Refused)
        assertEquals(emptyList<String>(), events.toList())
        assertEquals(emptyList<ArchivedApp>(), store.records.value)
    }

    @Test
    fun withoutTheHelperNothingRuns() {
        for (state in listOf(HelperState.NotConnected, HelperState.Connecting, HelperState.WaitingForApproval(0), HelperState.Failed("x"))) {
            shell.state.value = state
            val result = archive()
            assertEquals(ArchiveResult.Refused(ArchiveManager.NEEDS_HELPER), result)
        }
        assertEquals(emptyList<String>(), events.toList())
        assertEquals(emptyList<ArchivedApp>(), store.records.value)
        assertEquals(0, facts.iconCalls)
    }

    @Test
    fun anAppThatIsNoLongerInstalledIsRefused() {
        facts.details.clear()
        val result = archive()
        assertTrue("$result", result is ArchiveResult.Refused)
        assertEquals(emptyList<String>(), events.toList())
    }

    // ---- step 3: the icon is optional ----

    @Test
    fun aFailedIconCaptureDoesNotStopTheArchive() {
        facts.iconFails = true
        val result = archive()
        assertTrue("$result", result is ArchiveResult.Archived)
        assertEquals(false, store.find(pkg)!!.hasIcon)
    }

    @Test
    fun aCancelledArchiveStopsAtTheIconCapture() {
        facts.iconThrows = CancellationException("the user left")
        try {
            archive()
            fail("the cancellation was swallowed and the archive carried on")
        } catch (e: CancellationException) {
            // Expected: cancellation is not an icon failure.
        }
        assertEquals("nothing may run after a cancellation", emptyList<String>(), commands())
        assertNull(store.find(pkg))
        assertEquals(emptySet<String>(), manager.busy.value)
    }

    @Test
    fun aRecordThatCannotBeSavedStopsBeforeTheUninstall() {
        // The records' folder cannot be created: a plain file is in the way.
        val blocker = temp.newFile("blocker")
        storeFileOverride = File(blocker, "archived.json")
        val result = archive()

        assertTrue("$result", result is ArchiveResult.Failed)
        assertTrue(result.message, result.message.contains("Nothing was changed"))
        assertFalse("the app was touched", events.any { it.startsWith("pm uninstall") })
    }

    // ---- step 5: the uninstall ----

    @Test
    fun aRefusedUninstallChangesNothingAndReportsTheSystemsWords() {
        shell.answers[uninstallK] = ShellResult(1, "Failure [DELETE_FAILED_INTERNAL_ERROR]\n")
        val result = archive()

        assertTrue("$result", result is ArchiveResult.Failed)
        assertTrue(result.message, result.message.contains("Failure [DELETE_FAILED_INTERNAL_ERROR]"))
        assertTrue(result.message, result.message.contains("Nothing was changed"))
        assertEquals(listOf(lsData, uninstallK), commands())
        assertNull(store.find(pkg))
    }

    @Test
    fun anUnclearUninstallAnswerCountsAsAFailure() {
        shell.answers[uninstallK] = ShellResult(0, "")
        val result = archive()
        assertTrue("$result", result is ArchiveResult.Failed)
        assertTrue(result.message, result.message.contains("it gave no reason (exit status 0)"))
        assertFalse(events.any { it.startsWith("rm") })
        assertNull(store.find(pkg))
    }

    // ---- step 6: the checks ----

    @Test
    fun ifTheHeadsetDidNotKeepTheDataNothingElseIsDeletedAndNoRecordPromisesSaves() {
        shell.answers[listKept] = ShellResult(0, "")
        val result = archive()

        assertTrue("$result", result is ArchiveResult.NotKept)
        assertTrue(result.message, result.message.contains("did not keep its data"))
        assertFalse("something was deleted", events.any { it.startsWith("rm") })
        assertNull(store.find(pkg))
    }

    @Test
    fun anAppStillInstalledAfterTheUninstallIsNotArchived() {
        shell.answers[listInstalled] = ShellResult(0, "package:$pkg\n")
        val result = archive()

        assertTrue("$result", result is ArchiveResult.Failed)
        assertTrue(result.message, result.message.contains("still installed"))
        assertFalse(events.any { it.startsWith("rm") })
        assertNull(store.find(pkg))
    }

    @Test
    fun checksThatCannotBeReadLeaveTheGameFilesAlone() {
        shell.answers[listKept] = ShellResult(255, "Error: Can't talk to the package manager\n")
        val result = archive()

        assertTrue("$result", result is ArchiveResult.Unverified)
        assertTrue(result.message, result.message.contains(removedUnconfirmedText("Echo Caverns")))
        assertFalse(events.any { it.startsWith("rm") })
        val record = store.find(pkg)!!
        assertTrue(record.finished)
        assertFalse(record.keptConfirmed)
        assertFalse(record.obbRemoved)
    }

    @Test
    fun theDataFolderIsCheckedBeforeAndAfter() {
        val answers = ArrayDeque(
            listOf(
                ShellResult(0, "/sdcard/Android/data/$pkg\n"),
                ShellResult(1, "ls: /sdcard/Android/data/$pkg: No such file or directory\n"),
            ),
        )
        shell.onRun = { text -> if (text == lsData) shell.answers[lsData] = answers.removeFirst() }
        archive()
        val record = store.find(pkg)!!
        assertEquals(Check.Yes, record.dataFolderBefore)
        assertEquals(Check.No, record.dataFolder)

        shell.onRun = {}
        shell.answers[lsData] = ShellResult(1, "ls: /sdcard/Android/data/$pkg: Permission denied\n")
        store.remove(pkg)
        archive()
        assertEquals(Check.Unknown, store.find(pkg)!!.dataFolder)
    }

    /**
     * Rule 10 (review probe aGoneDataFolderIsNotReportedAsSavesKept): the archive's own check found
     * Android/data/<pkg> there before and gone after. The result must say what was checked and found,
     * never "saves are kept", and never be shown as a success.
     */
    @Test
    fun aGoneDataFolderIsNotReportedAsSavesKept() {
        val answers = ArrayDeque(
            listOf(
                ShellResult(0, "/sdcard/Android/data/$pkg\n"),
                ShellResult(1, "ls: /sdcard/Android/data/$pkg: No such file or directory\n"),
            ),
        )
        shell.onRun = { text -> if (text == lsData) shell.answers[lsData] = answers.removeFirst() }
        val result = archive()

        val record = store.find(pkg)!!
        assertEquals(Check.No, record.dataFolder)
        // What the procedure does is unchanged: the same steps, in the same order.
        assertEquals(listOf(lsData, uninstallK, listInstalled, listKept, lsData, rmObb), commands())
        val says = "${archiveNoticeKind(result)}: ${result.message}"
        assertFalse(says, archiveNoticeKind(result) == NoticeKind.Success && result.message.contains("saves are kept"))
        assertFalse(says, archiveNoticeKind(result) == NoticeKind.Success)
        assertFalse(says, result.message.contains("saves are kept", ignoreCase = true))
        assertTrue("$result", result is ArchiveResult.ArchivedDataFolderGone)
        assertEquals(record, (result as ArchiveResult.ArchivedDataFolderGone).record)
        assertEquals(archivedResultText(record, gameFilesLeft = false), result.message)
        assertTrue(result.message, result.message.contains("Android lists its data as kept"))
        assertTrue(result.message, result.message.contains("Android/data/$pkg"))
        assertTrue(result.message, result.message.contains("may be lost"))
    }

    // ---- step 7: the game files ----

    @Test
    fun gameFilesThatCannotBeDeletedAreNotFatal() {
        shell.answers[rmObb] = ShellResult(1, "rm: Permission denied\n")
        val result = archive()

        assertTrue("$result", result is ArchiveResult.Archived)
        assertTrue(result.message, result.message.contains("Leftover game data"))
        val record = store.find(pkg)!!
        assertFalse(record.obbRemoved)
        assertEquals("only the app's own size was freed", 1 * gb, record.freedBytes)
    }

    @Test
    fun aConnectionLostWhileDeletingGameFilesIsNotFatalEither() {
        shell.breakOn += rmObb
        val result = archive()
        assertTrue("$result", result is ArchiveResult.Archived)
        assertFalse(store.find(pkg)!!.obbRemoved)
    }

    // ---- connection lost part way ----

    @Test
    fun aConnectionLostDuringTheUninstallIsSettledByWhatAndroidSays() {
        shell.breakOn += uninstallK
        facts.installed[pkg] = true
        val result = archive()

        assertTrue("$result", result is ArchiveResult.Failed)
        assertTrue(result.message, result.message.contains("still installed; nothing was archived"))
        assertNull(store.find(pkg))
        assertFalse(events.any { it.startsWith("rm") })
    }

    @Test
    fun aConnectionLostAfterTheUninstallKeepsAnUncheckedRecord() {
        shell.breakOn += listInstalled
        shell.onRun = { text -> if (text == uninstallK) facts.installed[pkg] = false }
        val result = archive()

        assertTrue("$result", result is ArchiveResult.Failed)
        assertTrue(result.message, result.message.contains(removedUnconfirmedText("Echo Caverns")))
        val record = store.find(pkg)!!
        assertTrue(record.finished)
        assertFalse(record.keptConfirmed)
        assertFalse(events.any { it.startsWith("rm") })
    }

    // ---- after a restart ----

    private fun saved(vararg records: ArchivedApp) {
        val writer = ArchiveStore(storeFile)
        records.forEach { writer.put(it) }
    }

    private fun recordOf(name: String, finished: Boolean) =
        ArchivedApp(packageName = name, label = name, versionCode = 1, archivedAt = 1, finished = finished, keptConfirmed = finished)

    @Test
    fun unfinishedArchivesAreSettledAtStart() {
        saved(
            recordOf("com.a.neverhappened", finished = false),
            recordOf("com.b.happened", finished = false),
            recordOf("com.c.reinstalled", finished = true),
            recordOf("com.d.archived", finished = true),
            recordOf("com.e.cannottell", finished = false),
        )
        facts.installed["com.a.neverhappened"] = true
        facts.installed["com.b.happened"] = false
        facts.installed["com.c.reinstalled"] = true
        facts.installed["com.d.archived"] = false
        facts.installed["com.e.cannottell"] = null

        runBlocking {
            store.load()
            manager.reconcile()
        }
        val byName = store.records.value.associateBy { it.packageName }
        assertEquals(setOf("com.b.happened", "com.d.archived", "com.e.cannottell"), byName.keys)
        assertTrue(byName.getValue("com.b.happened").finished)
        assertFalse("an archive that was never checked is not marked as checked", byName.getValue("com.b.happened").keptConfirmed)
        assertTrue(byName.getValue("com.d.archived").keptConfirmed)
        assertFalse("unknown is left for next time", byName.getValue("com.e.cannottell").finished)
    }

    @Test
    fun anUnreadableRecordFileIsReportedAtStart() {
        storeFile.parentFile!!.mkdirs()
        storeFile.writeText("not json")
        val job = scope.launch { manager.start() }
        val deadline = System.currentTimeMillis() + 5_000
        while (notices.pending.value.isEmpty() && System.currentTimeMillis() < deadline) Thread.sleep(10)
        job.cancel()
        assertTrue(notices.pending.value.single().message.contains("could not be read"))
    }

    @Test
    fun aRecordThatCouldNotBeReadIsReportedAtStart() {
        storeFile.parentFile!!.mkdirs()
        storeFile.writeText("""{"version":1,"apps":[{"packageName":"com.bad;reboot","label":"Bad","versionCode":1,"archivedAt":1,"finished":true}]}""")
        val job = scope.launch { manager.start() }
        val deadline = System.currentTimeMillis() + 5_000
        while (notices.pending.value.isEmpty() && System.currentTimeMillis() < deadline) Thread.sleep(10)
        job.cancel()
        assertTrue(notices.pending.value.single().message.contains("One archived game could not be read"))
        assertEquals(emptyList<ArchivedApp>(), store.records.value)
    }

    // ---- reinstalling by any route ----

    @Test
    fun aReinstalledAppLosesItsRecord() {
        saved(recordOf(pkg, finished = true), recordOf("com.still.archived", finished = true), recordOf("com.in.progress", finished = false))
        facts.installed[pkg] = false
        facts.installed["com.still.archived"] = false
        facts.installed["com.in.progress"] = true
        val job = scope.launch { manager.start() }
        waitUntil { store.records.value.size == 2 } // the in-progress one is settled first: still installed, so dropped

        // The list says installed, but Android does not (yet): the record stays.
        versions.value = mapOf(pkg to 42L, "com.still.archived" to 1L)
        Thread.sleep(200)
        assertTrue(store.find(pkg) != null)
        assertTrue(store.find("com.still.archived") != null)

        // Installed again for real.
        facts.installed[pkg] = true
        versions.value = mapOf(pkg to 43L, "com.still.archived" to 1L)
        waitUntil { store.find(pkg) == null }
        assertTrue(store.find("com.still.archived") != null)
        job.cancel()
    }

    /**
     * K3: while the list of archived games cannot be saved, a reinstalled game's record cannot be
     * dropped on any scan. The user is told once per streak of such failures, and again after a
     * success: fail, repeat, repeat, success, fail gives two notices.
     */
    @Test
    fun aRecordThatCannotBeDroppedIsToldOncePerFailureStreak() {
        val b = "com.example.second"
        saved(recordOf(pkg, finished = true), recordOf(b, finished = true))
        // Not installed at start, so settling the records at start changes nothing.
        facts.installed[pkg] = false
        facts.installed[b] = false
        // The temporary file a save writes first is taken by a folder: every save fails.
        val blocker = File(storeFile.parentFile, storeFile.name + ".tmp")
        blocker.mkdirs()
        val job = scope.launch { manager.start() }
        waitUntil { facts.asks.get() >= 2 } // reconcile at start asked about both
        Thread.sleep(100)
        assertEquals(0, notices.pending.value.size)
        // Then the first game is installed again.
        facts.installed[pkg] = true

        fun scan(versions: Map<String, Long>, asksBefore: Int) {
            this.versions.value = versions
            waitUntil { facts.asks.get() > asksBefore }
            Thread.sleep(100) // the failed save and its notice come right after the ask
        }
        fun told() = notices.pending.value.count { it.message.startsWith("Could not update the list of archived games") }

        scan(mapOf(pkg to 43L), facts.asks.get())
        assertEquals(1, told())
        scan(mapOf(pkg to 44L), facts.asks.get())
        scan(mapOf(pkg to 45L), facts.asks.get())
        assertEquals("the same failure was told again", 1, told())
        assertTrue(store.find(pkg) != null)

        // The file can be saved again: the record goes, and the streak ends.
        assertTrue(blocker.delete())
        this.versions.value = mapOf(pkg to 46L)
        waitUntil { store.find(pkg) == null }
        assertEquals(1, told())

        // A new failure after the success is told again.
        blocker.mkdirs()
        facts.installed[b] = true
        scan(mapOf(b to 2L), facts.asks.get())
        assertEquals(2, told())
        assertTrue(store.find(b) != null)
        job.cancel()
    }

    private fun waitUntil(condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 5_000
        while (!condition() && System.currentTimeMillis() < deadline) Thread.sleep(10)
        assertTrue("timed out", condition())
    }

    // ---- delete kept data ----

    private fun archivedRecord() = recordOf(pkg, finished = true).copy(label = "Echo Caverns")

    private fun prepareArchived() {
        saved(archivedRecord())
        store.load()
        facts.installed[pkg] = false
    }

    @Test
    fun deletingKeptDataThatAndroidForgetsDropsTheRecord() {
        prepareArchived()
        shell.answers[listKept] = ShellResult(0, "")
        val result = deleteKept()

        assertTrue("$result", result is ArchiveResult.KeptDataDeleted)
        assertEquals(listOf(uninstallFull, rmObb, rmData, listKept), commands())
        assertNull(store.find(pkg))
    }

    @Test
    fun deletingKeptDataThatAndroidStillListsSaysSoAndKeepsTheRecord() {
        prepareArchived()
        shell.answers[uninstallFull] = ShellResult(1, "Failure [DELETE_FAILED_INTERNAL_ERROR]\n")
        shell.answers[listKept] = ShellResult(0, "package:$pkg\n")
        val result = deleteKept()

        assertTrue("$result", result is ArchiveResult.KeptDataPartlyDeleted)
        assertTrue(result.message, result.message.contains("Android still holds some of its data"))
        assertTrue(result.message, result.message.contains("reinstall Echo Caverns and then uninstall it normally"))
        val record = store.find(pkg)!!
        assertTrue(record.internalDataRemains)
    }

    @Test
    fun keptFilesThatCannotBeDeletedAreReportedAndTheRecordStays() {
        prepareArchived()
        shell.answers[rmData] = ShellResult(1, "rm: /sdcard/Android/data/$pkg/files: Permission denied\n")
        val result = deleteKept()

        assertTrue("$result", result is ArchiveResult.Failed)
        assertTrue(result.message, result.message.contains("Permission denied"))
        assertEquals(archivedRecord(), store.find(pkg))
    }

    @Test
    fun aKeptCheckThatCannotBeReadKeepsTheRecord() {
        prepareArchived()
        shell.answers[listKept] = ShellResult(1, "")
        val result = deleteKept()
        assertTrue("$result", result is ArchiveResult.Failed)
        assertEquals(archivedRecord(), store.find(pkg))
    }

    @Test
    fun deletingKeptDataNeedsTheHelper() {
        prepareArchived()
        shell.state.value = HelperState.NotConnected
        assertEquals(ArchiveResult.Refused(ArchiveManager.NEEDS_HELPER), deleteKept())
        assertEquals(emptyList<String>(), commands())
    }

    @Test
    fun anAppThatIsInstalledAgainIsNeverFullyUninstalled() {
        prepareArchived()
        facts.installed[pkg] = true
        val result = deleteKept()

        assertTrue("$result", result is ArchiveResult.Refused)
        assertEquals("a full uninstall would have deleted the reinstalled game", emptyList<String>(), commands())
        assertNull(store.find(pkg))
    }

    @Test
    fun whenItCannotBeToldIfTheAppIsInstalledNothingIsDeleted() {
        prepareArchived()
        facts.installed[pkg] = null
        val result = deleteKept()
        assertTrue("$result", result is ArchiveResult.Refused)
        assertEquals(emptyList<String>(), commands())
        assertEquals(archivedRecord(), store.find(pkg))
    }

    @Test
    fun onlyArchivedAppsHaveKeptDataToDelete() {
        val result = deleteKept("com.not.archived")
        assertTrue("$result", result is ArchiveResult.Refused)
        assertEquals(emptyList<String>(), commands())
    }
}
