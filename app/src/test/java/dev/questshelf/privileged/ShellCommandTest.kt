package dev.questshelf.privileged

import dev.questshelf.data.PackageNames
import dev.questshelf.privileged.ShellCommand.SharedFolder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class ShellCommandTest {

    private val pkg = "com.deepwell.echocaverns"

    // ---- exact command text ----

    @Test
    fun eachCommandIsItsFixedTemplate() {
        assertEquals("pm uninstall -k --user 0 $pkg", ShellCommand.uninstallKeepingData(pkg, 0).text)
        assertEquals("pm uninstall --user 0 $pkg", ShellCommand.uninstallFully(pkg, 0).text)
        assertEquals("pm list packages --user 0 $pkg", ShellCommand.listPackages(pkg, 0, includeUninstalled = false).text)
        assertEquals("pm list packages -u --user 0 $pkg", ShellCommand.listPackages(pkg, 0, includeUninstalled = true).text)
        assertEquals("ls -d /sdcard/Android/data/$pkg", ShellCommand.folderExists(SharedFolder.Data, pkg).text)
        assertEquals("ls -d /sdcard/Android/obb/$pkg", ShellCommand.folderExists(SharedFolder.Obb, pkg).text)
        assertEquals("rm -rf /sdcard/Android/obb/$pkg", ShellCommand.removeFolder(SharedFolder.Obb, pkg).text)
        assertEquals("rm -rf /sdcard/Android/data/$pkg", ShellCommand.removeFolder(SharedFolder.Data, pkg).text)
        assertEquals("id", ShellCommand.identity().text)
    }

    @Test
    fun theUserIdIsUsedAsANumber() {
        assertEquals("pm uninstall -k --user 10 $pkg", ShellCommand.uninstallKeepingData(pkg, 10).text)
        assertRefused { ShellCommand.uninstallKeepingData(pkg, -1) }
        assertRefused { ShellCommand.listPackages(pkg, -5, includeUninstalled = true) }
    }

    @Test
    fun theOnlyPathsAreTheTwoSharedFolders() {
        assertEquals(
            setOf("/sdcard/Android/obb", "/sdcard/Android/data"),
            SharedFolder.entries.map { it.parent }.toSet(),
        )
        assertEquals("/sdcard/Android/obb/$pkg", ShellCommand.path(SharedFolder.Obb, pkg))
    }

    // ---- hostile package names ----

    private val hostile = listOf(
        "com.example.game; rm -rf /sdcard",
        "com.example.game;reboot",
        "com.example.\$(reboot)",
        "\$(reboot).com.example",
        "com.example.`reboot`",
        "com.example.game rm",
        " com.example.game",
        "com.example.game ",
        "com.example.'game'",
        "com.example.\"game\"",
        "com.example.game\nreboot",
        "com.example.game\n",
        "com.example.game\r",
        "com.example.game\u0000",
        "com.example.game\tx",
        "..",
        "../..",
        "com..example",
        "com.example/../../data",
        "com.example.game/..",
        "-rf",
        "-k.com.example",
        "--user.com",
        "com.-example",
        "com.example.game|sh",
        "com.example.game&&reboot",
        "com.example.game>x",
        "com.example.game*",
        "com.example.gäme",
        "",
        " ",
        "single",
        ".com.example",
        "com.example.",
    )

    @Test
    fun hostilePackageNamesAreRefusedByEveryFactory() {
        for (name in hostile) {
            assertFalse("'$name' passed the package-name rule", PackageNames.isValid(name))
            assertRefused(name) { ShellCommand.uninstallKeepingData(name, 0) }
            assertRefused(name) { ShellCommand.uninstallFully(name, 0) }
            assertRefused(name) { ShellCommand.listPackages(name, 0, includeUninstalled = false) }
            assertRefused(name) { ShellCommand.listPackages(name, 0, includeUninstalled = true) }
            for (folder in SharedFolder.entries) {
                assertRefused(name) { ShellCommand.folderExists(folder, name) }
                assertRefused(name) { ShellCommand.removeFolder(folder, name) }
                assertRefused(name) { ShellCommand.path(folder, name) }
            }
        }
    }

    @Test
    fun realPackageNamesAreAccepted() {
        for (name in listOf("com.example.game", "org.fossify.clock", "com.Studio_X.Game2", "a.b")) {
            assertTrue(name, PackageNames.isValid(name))
            assertEquals("pm uninstall -k --user 0 $name", ShellCommand.uninstallKeepingData(name, 0).text)
        }
    }

    // ---- reading the answers ----

    @Test
    fun onlyAClearSuccessIsASuccess() {
        assertTrue(ShellAnswers.succeeded(ShellResult(0, "Success\n")))
        assertTrue(ShellAnswers.succeeded(ShellResult(0, "Success")))
        assertFalse(ShellAnswers.succeeded(ShellResult(1, "Failure [DELETE_FAILED_INTERNAL_ERROR]\n")))
        assertFalse(ShellAnswers.succeeded(ShellResult(0, "Failure [DELETE_FAILED_INTERNAL_ERROR]\n")))
        // Exit status 0 is not enough on its own.
        assertFalse(ShellAnswers.succeeded(ShellResult(0, "")))
        assertFalse(ShellAnswers.succeeded(ShellResult(0, "Unsuccessful\n")))
        // "Success" with a failing status is not trusted either.
        assertFalse(ShellAnswers.succeeded(ShellResult(1, "Success\n")))
        assertFalse(ShellAnswers.succeeded(ShellResult(255, "Error: java.lang.SecurityException\n")))
    }

    @Test
    fun aPackageListMatchesTheExactNameOnly() {
        val list = "package:$pkg\npackage:${pkg}2\n"
        assertEquals(true, ShellAnswers.listsPackage(ShellResult(0, list), pkg))
        // The filter is a substring match: a longer name is not the package.
        assertEquals(false, ShellAnswers.listsPackage(ShellResult(0, "package:${pkg}2\n"), pkg))
        assertEquals(false, ShellAnswers.listsPackage(ShellResult(0, "package:com.deepwell\n"), pkg))
        assertEquals(false, ShellAnswers.listsPackage(ShellResult(0, ""), pkg))
        assertEquals(true, ShellAnswers.listsPackage(ShellResult(0, "package:$pkg\r\n"), pkg))
    }

    @Test
    fun anUnexpectedPackageListIsUnknown() {
        assertNull(ShellAnswers.listsPackage(ShellResult(1, ""), pkg))
        assertNull(ShellAnswers.listsPackage(ShellResult(255, "package:$pkg\n"), pkg))
        assertNull(ShellAnswers.listsPackage(ShellResult(0, "Error: unknown option --user\n"), pkg))
        assertNull(ShellAnswers.listsPackage(ShellResult(0, "package:$pkg\nWARNING: something\n"), pkg))
    }

    @Test
    fun aFolderCheckIsYesNoOrUnknown() {
        val path = ShellCommand.path(SharedFolder.Data, pkg)
        assertEquals(true, ShellAnswers.folderExists(ShellResult(0, "$path\n"), path))
        assertEquals(false, ShellAnswers.folderExists(ShellResult(1, "ls: $path: No such file or directory\n"), path))
        assertNull(ShellAnswers.folderExists(ShellResult(1, "ls: $path: Permission denied\n"), path))
        assertNull(ShellAnswers.folderExists(ShellResult(0, ""), path))
        assertNull(ShellAnswers.folderExists(ShellResult(0, "/sdcard/Android/data/other\n"), path))
        assertNull(ShellAnswers.folderExists(ShellResult(1, ""), path))
        // "No such file" with a successful status does not add up.
        assertNull(ShellAnswers.folderExists(ShellResult(0, "ls: $path: No such file or directory\n"), path))
    }

    @Test
    fun theIdentityIsTheUidAtTheStart() {
        assertEquals(2000, ShellAnswers.uid(ShellResult(0, "uid=2000(shell) gid=2000(shell) groups=2000(shell),1004(input) context=u:r:shell:s0\n")))
        assertEquals(0, ShellAnswers.uid(ShellResult(0, "uid=0(root) gid=0(root)\n")))
        assertEquals(10123, ShellAnswers.uid(ShellResult(0, "uid=10123(u0_a123) gid=10123\n")))
        assertNull(ShellAnswers.uid(ShellResult(0, "")))
        assertNull(ShellAnswers.uid(ShellResult(1, "uid=2000(shell)\n")))
        assertNull(ShellAnswers.uid(ShellResult(0, "gid=2000 uid=2000\n")))
        assertNull(ShellAnswers.uid(ShellResult(0, "/system/bin/sh: id: not found\n")))
    }

    @Test
    fun commandsCompareByText() {
        assertEquals(ShellCommand.identity(), ShellCommand.identity())
        assertEquals(ShellCommand.identity().hashCode(), ShellCommand.identity().hashCode())
        assertFalse(ShellCommand.identity() == ShellCommand.uninstallFully(pkg, 0))
    }

    private fun assertRefused(name: String = "", block: () -> Any) {
        try {
            val made = block()
            fail("'$name' was accepted: $made")
        } catch (e: IllegalArgumentException) {
            // Expected.
        }
    }
}
