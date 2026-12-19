package dev.questshelf.update

import dev.questshelf.data.Game
import dev.questshelf.data.RemoteFile
import dev.questshelf.ui.InstallStatus
import dev.questshelf.ui.statusOf
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import dev.questshelf.install.REFRESH_INTERVAL_MS
import dev.questshelf.install.refreshDue
import java.time.LocalDateTime
import java.time.ZoneOffset

class UpdatesTest {

    private fun game(id: String, pkg: String, version: Long) = Game(id = id, title = id.replaceFirstChar { it.uppercase() }, packageName = pkg, versionCode = version)

    @Test
    fun onlyInstalledGamesWithAHigherCatalogVersionAreUpdates() {
        val games = listOf(
            game("newer", "com.a.newer", 11),
            game("same", "com.a.same", 10),
            game("older", "com.a.older", 9),
            game("absent", "com.a.absent", 50),
        )
        val installed = mapOf("com.a.newer" to 10L, "com.a.same" to 10L, "com.a.older" to 10L)
        assertEquals(listOf("newer"), availableUpdates(games, installed).map { it.id })
    }

    // ---- Update all ----

    private fun update(game: Game) = AvailableUpdate(game, 1, "", planUpdate(game, 1, null, emptyList()), false)

    @Test
    fun updateAllLeavesOutRunningAndBlockedUpdates() {
        val a = game("alpha", "com.a.alpha", 2)
        val b = game("bravo", "com.a.bravo", 2)
        val c = game("charlie", "com.a.charlie", 2)
        val d = game("delta", "com.a.delta", 2)
        val choice = updateAllChoice(
            listOf(update(a), update(b), update(c), update(d)),
            isBusy = { it == b },
            isBlocked = { it == c || it == b },
        )
        assertEquals(listOf(a, d), choice.start)
        assertEquals("a running one is neither started nor reported", listOf(c), choice.blocked)
    }

    @Test
    fun updateAllSaysHowManyWereLeftOutWhichAndWhy() {
        assertEquals(null, updateAllLeftOutText(emptyList()))
        val one = updateAllLeftOutText(listOf(game("rhythm", "com.a.r", 2)))!!
        assertTrue(one, one.startsWith("1 update was left out: Rhythm."))
        assertTrue(one, one.contains("already refused for this version"))
        assertTrue(one, one.contains("Check again"))
        val two = updateAllLeftOutText(listOf(game("rhythm", "com.a.r", 2), game("orbit", "com.a.o", 2)))!!
        assertTrue(two, two.startsWith("2 updates were left out: Rhythm, Orbit."))
        // Rule 13: never a hint to uninstall.
        listOf(one, two).forEach { assertFalse(it, it.contains("uninstall", ignoreCase = true) || it.contains("remov", ignoreCase = true)) }
    }

    @Test
    fun versionCodeZeroCannotBeComparedAndIsNeverAnUpdate() {
        assertFalse(updateAvailable(0, 5))
        assertFalse(updateAvailable(0, 0))
        assertTrue(availableUpdates(listOf(game("unknown", "com.a.unknown", 0)), mapOf("com.a.unknown" to 3L)).isEmpty())
        // The Library's status uses the same rule.
        assertEquals(InstallStatus.Installed, statusOf(game("unknown", "com.a.unknown", 0), mapOf("com.a.unknown" to 3L)))
    }

    @Test
    fun anArchivedGameIsRestoredNotUpdated() {
        // Archived means uninstalled with data kept: Android does not list it as installed.
        val games = listOf(game("puzzle", "com.a.puzzle", 40))
        assertTrue(availableUpdates(games, installed = mapOf("com.other" to 1L)).isEmpty())
        assertEquals(
            InstallStatus.Archived,
            statusOf(games[0], versions = mapOf("com.other" to 1L), archived = mapOf("com.a.puzzle" to 31L)),
        )
    }

    @Test
    fun theLibrarysUpdateStatusAgreesWithTheUpdatesList() {
        val games = (0L..12L).map { v -> game("g$v", "com.a.g$v", v) }
        val installed = games.associate { it.packageName to 6L }
        val listed = availableUpdates(games, installed).map { it.id }.toSet()
        for (g in games) {
            assertEquals(g.id, g.id in listed, statusOf(g, installed) == InstallStatus.UpdateAvailable)
        }
    }

    @Test
    fun severalEntriesForOnePackageCountOnceWithTheNewest() {
        val games = listOf(game("old-entry", "com.a.x", 11), game("new-entry", "com.a.x", 12))
        assertEquals(listOf("new-entry"), availableUpdates(games, mapOf("com.a.x" to 10L)).map { it.id })
    }

    @Test
    fun updatesAreSortedByTitle() {
        val games = listOf(game("zeta", "com.z", 2), game("alpha", "com.a", 2))
        assertEquals(listOf("alpha", "zeta"), availableUpdates(games, mapOf("com.z" to 1L, "com.a" to 1L)).map { it.id })
    }

    // ---- when to check ----

    private val hour = 60 * 60 * 1000L

    @Test
    fun aRefreshIsDueOnlyAfterTheIntervalAndNeverWhileOneRuns() {
        val now = 100 * hour
        assertEquals(3 * hour, REFRESH_INTERVAL_MS)
        assertFalse(refreshDue(now - 2 * hour, now, running = false))
        assertFalse(refreshDue(now - 3 * hour, now, running = false))
        assertTrue(refreshDue(now - 3 * hour - 1, now, running = false))
        assertTrue("never succeeded", refreshDue(null, now, running = false))
        assertFalse("one is running", refreshDue(null, now, running = true))
    }

    @Test
    fun theLastCheckIsSaidPlainly() {
        val zone = ZoneOffset.UTC
        val now = LocalDateTime.of(2026, 12, 19, 15, 30).toInstant(zone).toEpochMilli()
        assertEquals("Not checked yet", lastCheckedText(null, now, zone))
        assertEquals("Last checked just now", lastCheckedText(now - 20_000, now, zone))
        assertEquals("Last checked 20 min ago", lastCheckedText(now - 20 * 60_000, now, zone))
        assertEquals("Last checked today at 09:05", lastCheckedText(now - (6 * hour + 25 * 60_000), now, zone))
        assertEquals("Last checked 18 Dec 2026 at 22:00", lastCheckedText(now - (17 * hour + 30 * 60_000), now, zone))
    }

    // ---- what a row says ----

    private val pkg = "com.beat.game"
    private val apk = RemoteFile(url = "http://pc/beat.apk", name = "beat.apk", size = 400L * 1024 * 1024)
    private val main10 = RemoteFile(url = "http://pc/main.10.$pkg.obb", name = "main.10.$pkg.obb", size = 3L * 1024 * 1024 * 1024, sha256 = "aa")
    private val main11 = RemoteFile(url = "http://pc/main.11.$pkg.obb", name = "main.11.$pkg.obb", size = 2L * 1024 * 1024 * 1024, sha256 = "bb")

    private fun beat(vararg obbs: RemoteFile) =
        Game(id = "beat", title = "Beat", packageName = pkg, versionCode = 11, apks = listOf(apk), obbs = obbs.toList())

    @Test
    fun aRowSaysTheAppIsDownloadedInFullAndWhatIsSkipped() {
        val record = InstallRecord(pkg, 10, placed = listOf(RecordedFile(main10.name, main10.size, "aa", 7)))
        val plan = planUpdate(beat(main10), 10, record, listOf(DiskFile(main10.name, main10.size, 7)))
        val lines = updateSizeLines(plan)
        assertEquals("Downloads 400 MB: the app (400 MB, always in full)", lines[0])
        assertEquals("Skips 3.0 GB of unchanged game data: main.10.$pkg.obb", lines[1])
        assertTrue(lines.last(), lines.last().startsWith("Needs about"))
    }

    @Test
    fun aRowNamesNewGameDataFilesToCheckAndOldDataToRemove() {
        val other = RemoteFile(url = "http://pc/patch.11.$pkg.obb", name = "patch.11.$pkg.obb", size = 1024, sha256 = "cc")
        val plan = planUpdate(
            beat(main11, other),
            10,
            null,
            listOf(DiskFile(main10.name, main10.size, 7), DiskFile(other.name, other.size, 7)),
        )
        val lines = updateSizeLines(plan)
        assertTrue(lines[0], lines[0].contains("game data main.11.$pkg.obb (2.0 GB)"))
        assertTrue(lines.joinToString("\n"), lines.any { it.startsWith("Checks patch.11.$pkg.obb (1 KB) on the headset first") })
        assertTrue(lines.joinToString("\n"), lines.any { it == "Removes old game data the new version no longer uses: main.10.$pkg.obb" })
    }

    @Test
    fun unknownSizesAreSaidAsSuch() {
        val plan = planUpdate(beat().copy(apks = listOf(apk.copy(size = 0))), 10, null, emptyList())
        val lines = updateSizeLines(plan)
        assertEquals(listOf("Downloads size not given: the app (size not given, always in full)"), lines)
    }

    // ---- E4: an update without an app file does not describe one ----

    @Test
    fun anUpdateWithoutAnAppFileDoesNotMentionOne() {
        val dataOnly = beat(main11).copy(apks = emptyList())
        val record = InstallRecord(pkg, 10, placed = listOf(RecordedFile(main10.name, main10.size, "aa", 7)))
        val downloads = updateSizeLines(planUpdate(dataOnly, 10, record, listOf(DiskFile(main10.name, main10.size, 7))))
        assertEquals("Downloads 2.0 GB: game data main.11.$pkg.obb (this update has no app file)", downloads[0])
        assertTrue(downloads.joinToString("\n"), downloads.none { it.contains("the app (") || it.contains("0 B") })

        // Everything already in place: nothing to download, and no app either.
        val inPlace = beat(main10).copy(apks = emptyList())
        val nothing = updateSizeLines(planUpdate(inPlace, 10, record, listOf(DiskFile(main10.name, main10.size, 7))))
        assertEquals("Downloads nothing: this update has no app file, and its game data is already on the headset", nothing[0])
        assertTrue(nothing.joinToString("\n"), nothing.none { it.contains("the app (") || it.contains("0 B") })
    }

    // ---- E3: a file of another size on the server is left out of Update all ----

    @Test
    fun updateAllLeavesOutAnUpdateWhoseServerFileIsTheWrongSize() {
        val wrongSize = game("wrong", "com.a.wrong", 2)
        val fine = game("fine", "com.a.fine", 2)
        // What the task manager leaves after a FileSizeMismatchException (TaskPhasesTest checks that it does).
        val states = mapOf(wrongSize to dev.questshelf.tasks.TaskState.Failed("The file wrong.apk on the server does not match the catalog", blocked = true))
        val choice = updateAllChoice(
            listOf(update(wrongSize), update(fine)),
            isBusy = { false },
            isBlocked = { (states[it] as? dev.questshelf.tasks.TaskState.Failed)?.blocked == true },
        )
        assertEquals(listOf(fine), choice.start)
        assertEquals(listOf(wrongSize), choice.blocked)
    }

    @Test
    fun theVersionLineUsesNamesWhereKnown() {
        val plan = planUpdate(beat(), 10, null, emptyList())
        val update = AvailableUpdate(beat().copy(versionName = "1.1"), 10, "1.0", plan, installedByAnotherApp = false)
        assertEquals("Installed 1.0 (build 10)  →  New 1.1 (build 11)", versionLine(update))
        assertEquals("Installed build 10  →  New build 11", versionLine(update.copy(game = beat(), installedVersionName = "")))
    }

    @Test
    fun thePageSaysWhatAnUpdateDoesWithoutPromises() {
        val text = UPDATES_EXPLANATION
        for (part in listOf("in full", "skipped", "normally keeps", "does not make a copy", "closes the game", "different publisher", "older", "stays as it is")) {
            assertTrue(part, text.contains(part))
        }
        // What Android normally does is said as that, not promised (B24, F32).
        assertFalse(text.contains("Your saves are kept"))
        assertFalse(text, text.contains("Android keeps a game's saves when"))
        // Game data for the new version may already be in place when Android refuses the app.
        assertFalse(text, text.contains("nothing changes"))
        assertFalse(text.contains("uninstall", ignoreCase = true))
        assertTrue(INSTALLED_ELSEWHERE_NOTE.contains("same publisher signature"))
    }

    @Test
    fun theNoteForAGameInstalledElsewherePromisesTheCheckOnlyForAnAppFile() {
        // An entry with only game data has no file whose signature could be checked.
        assertTrue(INSTALLED_ELSEWHERE_NOTE, INSTALLED_ELSEWHERE_NOTE.contains("includes the app file"))
        assertFalse(INSTALLED_ELSEWHERE_NOTE, INSTALLED_ELSEWHERE_NOTE.contains("before anything is installed"))
    }
}
