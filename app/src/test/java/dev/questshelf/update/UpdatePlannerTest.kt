package dev.questshelf.update

import dev.questshelf.data.Game
import dev.questshelf.data.RemoteFile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UpdatePlannerTest {

    private val pkg = "com.beat.game"
    private val apk = RemoteFile(url = "http://pc/beat.apk", name = "beat.apk", size = 100)

    private fun obb(name: String, size: Long = 5000, sha: String? = "aa") =
        RemoteFile(url = "http://pc/$name", name = name, size = size, sha256 = sha)

    private fun game(vararg obbs: RemoteFile, version: Long = 11) =
        Game(id = "beat", title = "Beat", packageName = pkg, versionCode = version, apks = listOf(apk), obbs = obbs.toList())

    private fun disk(name: String, size: Long = 5000, modified: Long = 7) = DiskFile(name, size, modified)

    private fun recorded(name: String, size: Long = 5000, sha: String? = "aa", modified: Long = 7) =
        RecordedFile(name, size, sha, modified)

    private val main10 = "main.10.$pkg.obb"
    private val main11 = "main.11.$pkg.obb"
    private val patch10 = "patch.10.$pkg.obb"

    // ---- first install ----

    @Test
    fun aFirstInstallDownloadsEverythingAndPlacesGameDataAfterTheApp() {
        val g = game(obb(main11))
        val plan = planUpdate(g, installedVersion = null, record = null, obbFolder = emptyList())
        assertFalse(plan.isUpdate)
        assertEquals(listOf(apk, obb(main11)), plan.download)
        assertEquals(emptyList<RemoteFile>(), plan.placeBeforeApk)
        assertEquals(listOf(obb(main11)), plan.placeAfterApk)
        assertEquals(emptyList<String>(), plan.superfluous)
    }

    @Test
    fun aFirstInstallNeverRemovesAnything() {
        val g = game(obb(main11))
        val record = InstallRecord(pkg, 10, placed = listOf(recorded(main10), recorded("old.obb")))
        val plan = planUpdate(g, installedVersion = null, record = record, obbFolder = listOf(disk(main10), disk("old.obb")))
        assertEquals(emptyList<String>(), plan.superfluous)
    }

    // ---- the installed version known only from asking Android about the one package ----

    @Test
    fun anUnconfirmedInstalledVersionKeepsTheUpdateOrderButRemovesNothing() {
        val g = game(obb(main11))
        val record = InstallRecord(pkg, 10, placed = listOf(recorded(main10), recorded("old.pak")))
        val folder = listOf(disk(main10), disk("old.pak"))
        val confirmed = planUpdate(g, 10, record, folder)
        assertEquals(listOf(main10, "old.pak"), confirmed.superfluous)

        val unconfirmed = planUpdate(g, 10, record, folder, installedVersionConfirmed = false)
        assertTrue(unconfirmed.isUpdate)
        assertEquals("new-named data still goes in before the app", listOf(obb(main11)), unconfirmed.placeBeforeApk)
        assertEquals(emptyList<String>(), unconfirmed.superfluous)
    }

    // ---- game data placed for an unfinished update ----

    private fun pendingFor(vararg files: RecordedFile) =
        PendingUpdate(DownloadFolderRecord.recordFor(game(obb(main11))), "beat", installedVersion = 10, files = files.toList())

    @Test
    fun gameDataPlacedForAnUnfinishedUpdateIsReusedOnARetry() {
        val record = InstallRecord(pkg, 10, placed = listOf(recorded(main10)), pending = listOf(pendingFor(recorded(main11))))
        val plan = planUpdate(game(obb(main11)), 10, record, listOf(disk(main10), disk(main11)))
        assertEquals(listOf(obb(main11)), plan.skipped)
        assertEquals(listOf(apk), plan.download)
        assertEquals(emptyList<RemoteFile>(), plan.toCheck)
    }

    @Test
    fun gameDataPlacedForAnUnfinishedUpdateIsNeverTakenForTheInstalledVersionsOwn() {
        // A newer entry no longer lists main.11: as pending data it is not "placed", so not superfluous by that rule.
        val g = game(obb("levels.pak"), version = 12)
        val record = InstallRecord(pkg, 10, pending = listOf(pendingFor(recorded("extra.pak"))))
        val plan = planUpdate(g, 10, record, listOf(disk("extra.pak")))
        assertEquals(emptyList<String>(), plan.superfluous)
    }

    // ---- unchanged game data ----

    @Test
    fun unchangedGameDataWithAKnownMatchingChecksumIsSkipped() {
        val g = game(obb(main10))
        val record = InstallRecord(pkg, 10, placed = listOf(recorded(main10)))
        val plan = planUpdate(g, 10, record, listOf(disk(main10)))
        assertEquals(listOf(obb(main10)), plan.skipped)
        assertEquals(listOf(apk), plan.download)
        assertTrue(plan.toCheck.isEmpty())
    }

    @Test
    fun aChecksumFoundByAnEarlierCheckCountsToo() {
        val g = game(obb(main10))
        val record = InstallRecord(pkg, 0, checked = listOf(recorded(main10)))
        assertEquals(listOf(obb(main10)), planUpdate(g, 10, record, listOf(disk(main10))).skipped)
    }

    @Test
    fun nameAndSizeAloneAreNotEnoughWhenTheCatalogGivesAChecksum() {
        val g = game(obb(main10))
        val plan = planUpdate(g, 10, null, listOf(disk(main10)))
        assertEquals(listOf(obb(main10)), plan.toCheck)
        assertTrue(plan.skipped.isEmpty())
        assertEquals(listOf(apk), plan.download)
    }

    @Test
    fun aRecordedChecksumForAnotherFileUnderThatNameIsNotTrusted() {
        val g = game(obb(main10))
        // Modified since it was recorded, or a different size: not the file that was checked.
        for (record in listOf(
            InstallRecord(pkg, 10, placed = listOf(recorded(main10, modified = 6))),
            InstallRecord(pkg, 10, placed = listOf(recorded(main10, size = 4999))),
            InstallRecord(pkg, 10, placed = listOf(recorded(main10, sha = null))),
        )) {
            assertEquals("$record", listOf(obb(main10)), planUpdate(g, 10, record, listOf(disk(main10))).toCheck)
        }
    }

    @Test
    fun aRecordedTimeOfZeroMeansUnknownAndDoesNotBlockTheMatch() {
        val g = game(obb(main10))
        val record = InstallRecord(pkg, 10, placed = listOf(recorded(main10, modified = 0)))
        assertEquals(listOf(obb(main10)), planUpdate(g, 10, record, listOf(disk(main10))).skipped)
    }

    @Test
    fun checksumsAreComparedWithoutCaseOrSpaces() {
        val g = game(obb(main10, sha = " AA "))
        val record = InstallRecord(pkg, 10, placed = listOf(recorded(main10, sha = "aa")))
        assertEquals(listOf(obb(main10, sha = " AA ")), planUpdate(g, 10, record, listOf(disk(main10))).skipped)
    }

    @Test
    fun fileNamesAreComparedWithoutCaseLikeTheHeadsetsStorage() {
        val g = game(obb(main10))
        val record = InstallRecord(pkg, 10, placed = listOf(recorded(main10.uppercase())))
        assertEquals(listOf(obb(main10)), planUpdate(g, 10, record, listOf(disk(main10.uppercase()))).skipped)
    }

    @Test
    fun withoutAChecksumNameAndSizeDecide() {
        val g = game(obb(main10, sha = null))
        assertEquals(listOf(obb(main10, sha = null)), planUpdate(g, 10, null, listOf(disk(main10))).skipped)
    }

    @Test
    fun withoutAChecksumOrASizeTheFileIsDownloadedAgain() {
        val g = game(obb(main10, size = 0, sha = null))
        val plan = planUpdate(g, 10, InstallRecord(pkg, 10, placed = listOf(recorded(main10, sha = null))), listOf(disk(main10)))
        assertTrue(plan.skipped.isEmpty())
        assertEquals(listOf(obb(main10, size = 0, sha = null)), plan.placeAfterApk)
    }

    @Test
    fun withAChecksumButNoSizeTheRecordedChecksumDecides() {
        val g = game(obb(main10, size = 0))
        assertEquals(listOf(obb(main10, size = 0)), planUpdate(g, 10, null, listOf(disk(main10))).toCheck)
        val record = InstallRecord(pkg, 10, placed = listOf(recorded(main10)))
        assertEquals(listOf(obb(main10, size = 0)), planUpdate(g, 10, record, listOf(disk(main10))).skipped)
    }

    // ---- changed game data ----

    @Test
    fun changedContentUnderTheSameNameIsDownloadedAndSwappedAfterTheApp() {
        val g = game(obb(main10, sha = "bb"))
        val record = InstallRecord(pkg, 10, placed = listOf(recorded(main10, sha = "aa")))
        val plan = planUpdate(g, 10, record, listOf(disk(main10)))
        assertEquals(listOf(apk, obb(main10, sha = "bb")), plan.download)
        assertEquals(listOf(obb(main10, sha = "bb")), plan.placeAfterApk)
        assertTrue(plan.placeBeforeApk.isEmpty())
        assertTrue("never remove a file being replaced", plan.superfluous.isEmpty())
    }

    @Test
    fun aDifferentSizeUnderTheSameNameIsDownloadedWithoutChecking() {
        val g = game(obb(main10, size = 6000))
        val plan = planUpdate(g, 10, null, listOf(disk(main10, size = 5000)))
        assertTrue(plan.toCheck.isEmpty())
        assertEquals(listOf(obb(main10, size = 6000)), plan.placeAfterApk)
    }

    @Test
    fun aRenamedExpansionFileIsPlacedBeforeTheAppAndTheOldOneRemovedAtTheEnd() {
        // Version 11 renames main.10 to main.11; QuestShelf did not record placing main.10.
        val g = game(obb(main11, sha = "bb"))
        val plan = planUpdate(g, 10, null, listOf(disk(main10)))
        assertEquals(listOf(obb(main11, sha = "bb")), plan.placeBeforeApk)
        assertTrue(plan.placeAfterApk.isEmpty())
        assertEquals(listOf(main10), plan.superfluous)
    }

    @Test
    fun anAddedFileIsPlacedBeforeTheAppAndNothingIsRemoved() {
        val g = game(obb(main10), obb(patch10, size = 300, sha = "cc"))
        val record = InstallRecord(pkg, 10, placed = listOf(recorded(main10)))
        val plan = planUpdate(g, 10, record, listOf(disk(main10)))
        assertEquals(listOf(obb(main10)), plan.skipped)
        assertEquals(listOf(obb(patch10, size = 300, sha = "cc")), plan.placeBeforeApk)
        assertTrue(plan.superfluous.isEmpty())
    }

    @Test
    fun aRemovedFileThatQuestShelfPlacedIsRemoved() {
        val g = game(obb(main11))
        val record = InstallRecord(pkg, 10, placed = listOf(recorded(main10), recorded("levels.pak", size = 10)))
        val plan = planUpdate(g, 10, record, listOf(disk(main10), disk("levels.pak", size = 10), disk("saves.dat", size = 3)))
        assertEquals(listOf("levels.pak", main10), plan.superfluous)
    }

    @Test
    fun aRemovedFileThatQuestShelfDidNotPlaceStays() {
        val g = game(obb(main11))
        val plan = planUpdate(g, 10, InstallRecord(pkg, 10), listOf(disk("levels.pak", size = 10)))
        assertTrue(plan.superfluous.isEmpty())
    }

    @Test
    fun aRecordedFileThatIsNoLongerOnDiskIsNotChosen() {
        val g = game(obb(main11))
        val plan = planUpdate(g, 10, InstallRecord(pkg, 10, placed = listOf(recorded("levels.pak"))), emptyList())
        assertTrue(plan.superfluous.isEmpty())
    }

    @Test
    fun anEntryWithoutGameDataRemovesNothingItPlacedBefore() {
        // An entry listing no game data at all may just be incomplete.
        val g = game()
        val record = InstallRecord(pkg, 10, placed = listOf(recorded(main10), recorded("levels.pak")))
        val plan = planUpdate(g, 10, record, listOf(disk(main10), disk("levels.pak")))
        assertTrue(plan.superfluous.isEmpty())
    }

    @Test
    fun anotherKindOfExpansionFileIsNotReplaced() {
        // The entry brings a new main file; the old patch file is a different kind and was not placed by QuestShelf.
        val g = game(obb(main11))
        val plan = planUpdate(g, 10, null, listOf(disk(main10), disk(patch10)))
        assertEquals(listOf(main10), plan.superfluous)
    }

    @Test
    fun theSameNumberWrittenDifferentlyIsNotAnotherNumber() {
        val g = game(obb("main.010.$pkg.obb"))
        val plan = planUpdate(g, 10, null, listOf(disk(main10)))
        assertTrue(plan.superfluous.isEmpty())
    }

    @Test
    fun aListedNameIsNeverRemovedEvenInAnotherCase() {
        val g = game(obb(main11))
        val record = InstallRecord(pkg, 10, placed = listOf(recorded(main11.uppercase())))
        val plan = planUpdate(g, 10, record, listOf(disk(main11.uppercase())))
        assertTrue(plan.superfluous.isEmpty())
    }

    // ---- an entry with game data and no app file ----

    private fun dataOnly(vararg obbs: RemoteFile) =
        Game(id = "beat", title = "Beat", packageName = pkg, versionCode = 11, obbs = obbs.toList())

    @Test
    fun anEntryWithoutAnAppFileRemovesNothingFromAGameQuestShelfDidNotInstall() {
        // Nothing would check that the entry belongs to the installed game: no APK, so no signature check.
        val plan = planUpdate(dataOnly(obb(main11)), 10, null, listOf(disk(main10)))
        assertTrue(plan.superfluous.isEmpty())
        // A record of files only (QuestShelf checked them, never installed the app) is not enough either.
        val checkedOnly = InstallRecord(pkg, 0, checked = listOf(recorded(main10)))
        assertTrue(planUpdate(dataOnly(obb(main11)), 10, checkedOnly, listOf(disk(main10))).superfluous.isEmpty())
        // Nor is a record of another version than the one installed now.
        val olderInstall = InstallRecord(pkg, 9, placed = listOf(recorded(main10)))
        assertTrue(planUpdate(dataOnly(obb(main11)), 10, olderInstall, listOf(disk(main10))).superfluous.isEmpty())
    }

    @Test
    fun anEntryWithoutAnAppFileMayReplaceDataOfTheVersionQuestShelfInstalled() {
        val record = InstallRecord(pkg, 10, placed = listOf(recorded(main10)))
        assertEquals(listOf(main10), planUpdate(dataOnly(obb(main11)), 10, record, listOf(disk(main10))).superfluous)
    }

    @Test
    fun theAppStepIsNeededUnlessThisVersionIsInstalled() {
        assertTrue(needsApkStep(game(), installedVersion = null))
        assertTrue(needsApkStep(game(), installedVersion = 10))
        assertFalse(needsApkStep(game(), installedVersion = 11))
        // Without a catalog version it cannot be told, so the app is installed.
        assertTrue(needsApkStep(game(version = 0), installedVersion = 0))
        assertFalse(needsApkStep(dataOnly(obb(main11)), installedVersion = 10))
    }

    /** [gameDataRefusal] as the job and the Updates list ask it: does the job install the APK, as [needsApkStep] says. */
    private fun refusal(entry: Game, installedVersion: Long?, record: InstallRecord?, otherInstaller: Boolean = false, installedUpdatedAt: Long? = null) =
        gameDataRefusal(entry, installedVersion, needsApkStep(entry, installedVersion), record, otherInstaller, installedUpdatedAt)

    @Test
    fun gameDataWithoutAnAppFileIsRefusedUnlessQuestShelfInstalledTheGame() {
        val entry = dataOnly(obb(main11))
        assertTrue(refusal(entry, installedVersion = 10, record = null)!!.contains("has no record that it installed the Beat that is on the headset now"))
        assertTrue(refusal(entry, installedVersion = null, record = null) != null)
        assertTrue(refusal(entry, installedVersion = 10, record = InstallRecord(pkg, 9)) != null)
        assertTrue(refusal(entry, installedVersion = 10, record = InstallRecord(pkg, 0)) != null)
        assertNull(refusal(entry, installedVersion = 10, record = InstallRecord(pkg, 10)))
        // An entry with an app file is checked by the pre-install check and by Android instead.
        assertNull(refusal(game(obb(main11)), installedVersion = 10, record = null))
        // Rule 13: the reason never suggests uninstalling.
        val text = refusal(entry, 10, null)!!
        assertFalse(text, text.contains("uninstall", ignoreCase = true))
        assertTrue(text, text.contains("nothing was changed"))
        assertTrue(text, text.contains("saves are untouched"))
        // Not installed at all: there is no installed game to speak of.
        val notInstalled = refusal(entry, null, null)!!
        assertFalse(notInstalled, notInstalled.contains("installed game"))
    }

    // ---- M2: an entry with an app file whose APK step is skipped ----

    @Test
    fun gameDataOfAnEntryWhoseAppStepIsSkippedIsRefusedUnlessQuestShelfInstalledTheGame() {
        // Build 10 is installed (by the store, say); the entry's APK is build 10 too, so it is not installed again.
        val entry = game(obb(main10), version = 10)
        val text = refusal(entry, installedVersion = 10, record = null)!!
        assertTrue(text, text.startsWith("Beat build 10 is already installed, and QuestShelf has no record that it installed that build, so nothing was changed."))
        assertTrue(text, text.contains("saves are untouched"))
        assertFalse(text, text.contains("uninstall", ignoreCase = true))
        assertFalse(text, text.contains("remov", ignoreCase = true))
        // A record of another version, or of checked files only, does not count.
        assertTrue(refusal(entry, 10, InstallRecord(pkg, 9)) != null)
        assertTrue(refusal(entry, 10, InstallRecord(pkg, 0, checked = listOf(recorded(main10)))) != null)
        // QuestShelf installed build 10 itself (a retry after its game data failed to go in): allowed.
        assertNull(refusal(entry, 10, InstallRecord(pkg, 10)))
        // An entry without game data has nothing to put there.
        assertNull(refusal(game(version = 10), 10, null))
        // The job decides with what it does, not with a value worked out again: one that installs the APK passes.
        assertNull(gameDataRefusal(entry, 10, installsApk = true, record = null, otherInstaller = false, installedUpdatedAt = null))
    }

    @Test
    fun aRefusalSaysOnlyWhatIsKnownAboutWhoInstalledTheGame() {
        // The same refusal follows when QuestShelf did install the game but could not save its record,
        // or when Android names another installer for a later reinstall: "did not install" may be false.
        val texts = listOf(dataOnlyRefusedText("Beat", installed = true), dataOnlyRefusedText("Beat", installed = false), sameVersionDataRefusedText("Beat", 10))
        for (text in texts) {
            assertFalse(text, text.contains("did not install"))
            assertTrue(text, text.contains("nothing was changed"))
            assertFalse(text, text.contains("uninstall", ignoreCase = true))
        }
        assertTrue(texts[1], texts[1].startsWith("The library entry for Beat has game data but no app file, and Beat is not installed, so nothing was changed."))
        assertFalse(texts[1], texts[1].contains("saves"))
    }

    // ---- S4: a record does not count for a copy Android says someone else installed ----

    @Test
    fun aRecordDoesNotCountWhenAndroidNamesAnotherInstaller() {
        val record = InstallRecord(pkg, 10, placed = listOf(recorded(main10)))
        assertTrue(installedByQuestShelf(record, 10, otherInstaller = false, installedUpdatedAt = null))
        assertFalse(installedByQuestShelf(record, 10, otherInstaller = true, installedUpdatedAt = null))
        assertTrue(refusal(dataOnly(obb(main11)), 10, record, otherInstaller = true) != null)
        assertTrue(refusal(game(obb(main10), version = 10), 10, record, otherInstaller = true) != null)
        assertTrue(planUpdate(dataOnly(obb(main11)), 10, record, listOf(disk(main10)), otherInstaller = true).superfluous.isEmpty())
    }

    // ---- R3: a reinstall of the same version through adb or SideQuest names no installer ----

    @Test
    fun aRecordDoesNotCountWhenAndroidSaysThePackageWasInstalledAgainAfterQuestShelfsInstall() {
        val record = InstallRecord(pkg, 10, installedAt = 1_000)
        // Installed again later, and Android names no installer (adb, SideQuest).
        assertFalse(installedByQuestShelf(record, 10, otherInstaller = false, installedUpdatedAt = 5_000))
        assertTrue(refusal(dataOnly(obb(main11)), 10, record, installedUpdatedAt = 5_000) != null)
        assertTrue(planUpdate(dataOnly(obb(main11)), 10, record.copy(placed = listOf(recorded(main10))), listOf(disk(main10)), installedUpdatedAt = 5_000).superfluous.isEmpty())
        // QuestShelf's own install: Android's time is the one recorded (or earlier).
        assertTrue(installedByQuestShelf(record, 10, otherInstaller = false, installedUpdatedAt = 1_000))
        assertTrue(installedByQuestShelf(record, 10, otherInstaller = false, installedUpdatedAt = 900))
        assertNull(refusal(dataOnly(obb(main11)), 10, record, installedUpdatedAt = 1_000))
    }

    @Test
    fun withoutATimeOnEitherSideTheOtherChecksDecide() {
        // An older record, written before the time was kept.
        assertTrue(installedByQuestShelf(InstallRecord(pkg, 10), 10, otherInstaller = false, installedUpdatedAt = 5_000))
        // Android did not say when.
        assertTrue(installedByQuestShelf(InstallRecord(pkg, 10, installedAt = 1_000), 10, otherInstaller = false, installedUpdatedAt = null))
        // The other checks still apply.
        assertFalse(installedByQuestShelf(InstallRecord(pkg, 9, installedAt = 1_000), 10, otherInstaller = false, installedUpdatedAt = 1_000))
    }

    @Test
    fun anInstallerIsAnotherOnlyWhenAndroidNamesOneThatIsNotQuestShelf() {
        assertTrue(installedByAnother("com.oculus.store", "dev.questshelf"))
        assertTrue(installedByAnother("com.android.shell", "dev.questshelf"))
        assertFalse(installedByAnother("dev.questshelf", "dev.questshelf"))
        // Not named, or not readable: the record alone decides (not checked on a headset).
        assertFalse(installedByAnother(null, "dev.questshelf"))
        assertFalse(installedByAnother(" ", "dev.questshelf"))
    }

    // ---- M1: removal follows what the job does ----

    @Test
    fun nothingIsChosenForRemovalForAJobThatInstallsNoApkOnAGameQuestShelfDidNotInstall() {
        // The entry is build 10; the store installed build 11 with its own main.11. needsApkStep(10, 11)
        // would say "install the APK", but this job decided it installs none.
        val g = game(obb(main10), version = 10)
        val folder = listOf(disk(main10), disk(main11))
        assertTrue(planUpdate(g, 11, null, folder, installsApk = false).superfluous.isEmpty())
        // The same plan for a job that really installs the APK may choose it.
        assertEquals(listOf(main11), planUpdate(g, 11, null, folder, installsApk = true).superfluous)
    }

    // ---- the deletion rule against hostile and look-alike names ----

    @Test
    fun nothingOutsideTheTwoAllowedKindsIsEverChosen() {
        val g = game(obb(main11), obb("patch.11.$pkg.obb", size = 10))
        val lookAlikes = listOf(
            "main.10.$pkg.obb.tmp",
            "main.10.$pkg.obb.part",
            "main.10.$pkg.obb.bak",
            "main.10.${pkg}r.obb",
            "main.10.com.beat.obb",
            "main.10.com.beat.game.extra.obb",
            "Main.10.$pkg.obb",
            "MAIN.10.$pkg.obb",
            "main.10.$pkg.OBB",
            "main.ten.$pkg.obb",
            "main..$pkg.obb",
            "main.-1.$pkg.obb",
            "main.1e3.$pkg.obb",
            "main.10.$pkg.obb ",
            " main.10.$pkg.obb",
            "mainx.10.$pkg.obb",
            "patchy.10.$pkg.obb",
            "data.10.$pkg.obb",
            "main.99999999999999999999.$pkg.obb",
            "saves.dat",
            "unity.build-id",
            "..",
            ".",
            "../main.10.$pkg.obb",
            "sub/main.10.$pkg.obb",
            "sub\\main.10.$pkg.obb",
            "main.10.$pkg.obb\u0000",
            "",
        )
        // The record names hostile things too: nothing may come from a name that is not on disk.
        val record = InstallRecord(
            pkg,
            10,
            placed = listOf(recorded("../../data/data/x"), recorded("/sdcard/DCIM"), recorded(""), recorded("..")),
        )
        val allowedOld = listOf(main10, "patch.9.$pkg.obb")
        val plan = planUpdate(g, 10, record, (lookAlikes + allowedOld).map { disk(it) })
        assertEquals(allowedOld.sorted(), plan.superfluous)
    }

    @Test
    fun hostileNamesInTheRecordAreRemovedOnlyIfTheyAreRealFilesInTheFolder() {
        val g = game(obb(main11))
        val record = InstallRecord(pkg, 10, placed = listOf(recorded("../outside"), recorded("inside.pak")))
        val plan = planUpdate(g, 10, record, listOf(disk("inside.pak"), disk("../outside")))
        // "../outside" can never be a name in a folder listing; even if handed in, it is not a single segment.
        assertEquals(listOf("inside.pak"), plan.superfluous)
    }

    @Test
    fun expansionNamesAreParsedStrictly() {
        assertEquals(ExpansionName("main", 10.toBigInteger()), ExpansionName.parse(main10, pkg))
        assertEquals(ExpansionName("patch", 7.toBigInteger()), ExpansionName.parse("patch.7.$pkg.obb", pkg))
        assertNull(ExpansionName.parse("main.10.$pkg.obb", "com.beat"))
        assertNull(ExpansionName.parse("main.10.com.beat.game.obb.tmp", pkg))
        assertNull(ExpansionName.parse("Main.10.$pkg.obb", pkg))
        assertNull(ExpansionName.parse("main.1234567890123456789.$pkg.obb", pkg))
    }

    // ---- sizes and free space ----

    @Test
    fun theByteFiguresAddUp() {
        val g = game(obb(main10, size = 5000), obb(patch10, size = 300, sha = "cc"))
        val record = InstallRecord(pkg, 10, placed = listOf(recorded(main10)))
        val plan = planUpdate(g, 10, record, listOf(disk(main10)))
        assertEquals(100L, plan.apkBytes)
        assertEquals(300L, plan.dataDownloadBytes)
        assertEquals(400L, plan.downloadBytes)
        assertEquals(5000L, plan.skippedBytes)
        assertEquals(0L, plan.toCheckBytes)
    }

    @Test
    fun freeSpaceCoversTheDownloadAnInstallCopyAndTheLargestWorkingCopy() {
        val g = game(obb(main11, size = 5000), obb("patch.11.$pkg.obb", size = 300))
        val plan = planUpdate(g, 10, null, listOf(disk(main10)))
        val reserve = UpdatePlan.STORAGE_RESERVE
        // Download 100 + 5000 + 300; the APK again while it installs; 5000 for the working copy of the largest file.
        assertEquals(5400L + 100 + 5000 + reserve, plan.freeSpaceNeeded(0))
        // What is already downloaded needs no more space.
        assertEquals(5400L - 1000 + 100 + 5000 + reserve, plan.freeSpaceNeeded(1000))
    }

    @Test
    fun freeSpaceCountsFilesStillToCheckAsDownloads() {
        val g = game(obb(main10, size = 5000))
        val plan = planUpdate(g, 10, null, listOf(disk(main10)))
        assertEquals(listOf(obb(main10)), plan.toCheck)
        assertEquals(100L + 5000 + 100 + 5000 + UpdatePlan.STORAGE_RESERVE, plan.freeSpaceNeeded(0))
    }

    @Test
    fun unknownSizesMakeTheFiguresUnknown() {
        val g = game(obb(main11, size = 0))
        val plan = planUpdate(g, 10, null, emptyList())
        assertEquals(-1L, plan.downloadBytes)
        assertEquals(-1L, plan.dataDownloadBytes)
        assertNull(plan.freeSpaceNeeded(0))
    }

    @Test
    fun anAppOnlyUpdateNeedsNoWorkingCopy() {
        val plan = planUpdate(game(), 10, null, emptyList())
        assertEquals(100L + 100 + UpdatePlan.STORAGE_RESERVE, plan.freeSpaceNeeded(0))
    }
}
