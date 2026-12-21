package dev.questshelf

import dev.questshelf.data.Game
import dev.questshelf.data.RemoteFile
import dev.questshelf.data.parseCatalog
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File
import java.io.IOException

class CatalogTest {

    private val base = "http://192.168.1.20:8000/library/catalog.json".toHttpUrl()

    @Test
    fun resolvesRelativeLinksAgainstTheCatalogAddress() {
        val catalog = parseCatalog(
            """
            {"name": "Mine", "games": [{
              "id": "g1", "title": "Game One", "packageName": "com.example.one",
              "iconUrl": "icons/one.png",
              "apks": [{"url": "files/one.apk", "size": 10}],
              "obbs": [{"url": "/obb/main.3.com.example.one.obb"}],
              "somethingNew": true
            }]}
            """.trimIndent(),
            base,
        )
        val game = catalog.games.single()
        assertEquals("http://192.168.1.20:8000/library/icons/one.png", game.iconUrl)
        assertEquals("http://192.168.1.20:8000/library/files/one.apk", game.apks.single().url)
        assertEquals("http://192.168.1.20:8000/obb/main.3.com.example.one.obb", game.obbs.single().url)
        assertEquals("main.3.com.example.one.obb", game.obbs.single().fileName)
        assertEquals(10L, game.totalBytes)
    }

    @Test
    fun picturesOnlyComeFromHttpAddresses() {
        val text = """
            {"games": [
              {"id": "g1", "title": "Game One", "packageName": "com.example.one",
               "iconUrl": "file:///sdcard/Android/data/secret.png",
               "bannerUrl": "content://com.android.providers.media/external/images/1",
               "screenshots": ["javascript:alert(1)", "https://pics.example.com/1.png", "shots/2.png", "ftp://pc/3.png", "data:image/png;base64,AAAA"]},
              {"id": "g2", "title": "Game Two", "packageName": "com.example.two",
               "iconUrl": "icons/two.png", "bannerUrl": "HTTPS://pics.example.com/banner.png"}
            ]}
        """.trimIndent()

        val withBase = parseCatalog(text, base).games
        // The games stay; they only lose the pictures that are not web addresses.
        assertEquals(listOf("g1", "g2"), withBase.map { it.id })
        assertEquals(null, withBase[0].iconUrl)
        assertEquals(null, withBase[0].bannerUrl)
        assertEquals(
            listOf("https://pics.example.com/1.png", "http://192.168.1.20:8000/library/shots/2.png"),
            withBase[0].screenshots,
        )
        assertEquals("http://192.168.1.20:8000/library/icons/two.png", withBase[1].iconUrl)
        assertEquals("https://pics.example.com/banner.png", withBase[1].bannerUrl)

        // Without an address to resolve against (the bundled catalog), a relative link cannot be loaded either.
        val noBase = parseCatalog(text).games
        assertEquals(null, noBase[0].iconUrl)
        assertEquals(null, noBase[0].bannerUrl)
        assertEquals(listOf("https://pics.example.com/1.png"), noBase[0].screenshots)
        assertEquals(null, noBase[1].iconUrl)
        assertEquals("https://pics.example.com/banner.png", noBase[1].bannerUrl)
    }

    @Test
    fun dropsEntriesThatAreUnsafeOrDuplicated() {
        val catalog = parseCatalog(
            """
            {"games": [
              {"id": "ok", "title": "Fine", "packageName": "com.example.fine"},
              {"id": "ok", "title": "Same id again", "packageName": "com.example.other"},
              {"id": "bad", "title": "Path trick", "packageName": "../../etc"},
              {"id": "noname", "title": "", "packageName": "com.example.blank"},
              {"id": "clash", "title": "Two files, one name", "packageName": "com.example.clash",
               "apks": [{"url": "http://a/x.apk"}, {"url": "http://b/x.apk"}]}
            ]}
            """.trimIndent(),
        )
        assertEquals(listOf("ok"), catalog.games.map { it.id })
        assertEquals("Fine", catalog.games.single().title)
    }

    /** One catalog entry with the given files (JSON arrays), valid in every other way. */
    private fun entry(id: String, apks: String = "[]", obbs: String = "[]", packageName: String = "com.example.game") =
        """{"id": "$id", "title": "Title $id", "packageName": "$packageName", "apks": $apks, "obbs": $obbs}"""

    private fun idsOf(vararg entries: String, baseUrl: okhttp3.HttpUrl? = null) =
        parseCatalog("""{"games": [${entries.joinToString(",")}]}""", baseUrl).games.map { it.id }

    @Test
    fun dropsFilesThatAreNotHttpOrHttps() {
        val ids = idsOf(
            entry("http", apks = """[{"url": "http://host/a.apk"}]"""),
            entry("https", apks = """[{"url": "https://host/a.apk"}]"""),
            entry("relative", apks = """[{"url": "files/a.apk"}]"""),
            entry("file", apks = """[{"url": "file:///sdcard/Download/a.apk"}]"""),
            entry("ftp", obbs = """[{"url": "ftp://host/main.1.com.example.game.obb"}]"""),
            entry("content", apks = """[{"url": "content://downloads/a.apk"}]"""),
            entry("script", apks = """[{"url": "javascript:alert(1)"}]"""),
            entry("blank", apks = """[{"url": ""}]"""),
            baseUrl = base,
        )
        // A relative link becomes http(s) once resolved against an http(s) catalog address.
        assertEquals(listOf("http", "https", "relative"), ids)
    }

    @Test
    fun aRelativeLinkWithoutACatalogAddressIsDropped() {
        // The built-in catalog has no address to resolve against, so a relative link stays relative.
        assertEquals(emptyList<String>(), idsOf(entry("relative", apks = """[{"url": "files/a.apk"}]""")))
    }

    @Test
    fun dropsNegativeSizes() {
        val ids = idsOf(
            entry("unknown", apks = """[{"url": "http://h/a.apk", "size": 0}]"""),
            entry("negative", apks = """[{"url": "http://h/a.apk", "size": -5}]"""),
            entry("negativeObb", apks = """[{"url": "http://h/a.apk"}]""", obbs = """[{"url": "http://h/b.obb", "size": -1}]"""),
        )
        assertEquals(listOf("unknown"), ids)
    }

    @Test
    fun dropsAFileNameThatClashesWithAnotherFilesWorkingName() {
        val ids = idsOf(
            // "a.apk" is downloaded into "a.apk.part", which is the other file's final name.
            entry("part", apks = """[{"url": "http://h/a.apk"}, {"url": "http://h/a.apk.part"}]"""),
            entry("partAcross", apks = """[{"url": "http://h/main.obb.part"}]""", obbs = """[{"url": "http://h/main.obb"}]"""),
            // Game data is copied through "<name>.tmp" inside Android/obb/<package>.
            entry("tmp", obbs = """[{"url": "http://h/main.obb"}, {"url": "http://h/main.obb.tmp"}]"""),
            // Shared storage on the headset does not tell upper and lower case apart.
            entry("case", apks = """[{"url": "http://h/Game.apk"}, {"url": "http://h/game.APK"}]"""),
            entry("fine", apks = """[{"url": "http://h/a.apk"}, {"url": "http://h/b.apk"}]"""),
        )
        assertEquals(listOf("fine"), ids)
    }

    @Test
    fun twoGamesNeverShareADownloadFolder() {
        val catalog = parseCatalog(
            """{"games": [
              ${entry("a b", apks = """[{"url": "http://h/1.apk"}]""", packageName = "com.example.one")},
              ${entry("a_b", apks = """[{"url": "http://h/2.apk"}]""", packageName = "com.example.two")},
              ${entry("A_B", apks = """[{"url": "http://h/3.apk"}]""", packageName = "com.example.three")},
              ${entry("other", apks = """[{"url": "http://h/4.apk"}]""", packageName = "com.example.four")}
            ]}""",
        )
        assertEquals(listOf("a b", "other"), catalog.games.map { it.id })
        val folders = catalog.games.map { it.safeId.lowercase() }
        assertEquals(folders.size, folders.toSet().size)
    }

    @Test
    fun theDownloadFolderNameIsAlwaysOnePlainSegment() {
        for (id in listOf("..", ".", "...", "../x", "a/../../b", " ", "\u0000", "..\\..", ".hidden")) {
            val safeId = Game(id = id, title = "t", packageName = "com.example.t").safeId
            assertTrue("'$id' became '$safeId'", safeId.isNotBlank() && safeId != "." && safeId != "..")
            assertTrue("'$id' became '$safeId'", !safeId.contains('/') && !safeId.contains('\\') && !safeId.startsWith("."))
        }
    }

    @Test
    fun aNameThatIsSafeIsKeptExactlyAsItCame() {
        // A game looks its own data up by name, so a name that is safe on the headset has to survive
        // unchanged. The first of these is measured, not invented: a release on the Rookie mirror keeps
        // its Unity localization bundles under names like it, and refusing the brackets refused the
        // whole release - a downloaded 7 GB and all - because renaming game data is not an option.
        val obb = "localizations-asset-tables-arabic(ar)_assets_all.obb"
        assertEquals(obb, RemoteFile(url = "http://host/x", name = obb).fileName)
        val accented = "Señores de la Guerra [Main].obb"
        assertEquals(accented, RemoteFile(url = "http://host/x", name = accented).fileName)

        // What still cannot be kept is what could mean a path, no character at all, or something some
        // filesystem reserves: separators, control characters, and : ? " < > | and a backslash.
        assertEquals("main_11_old.obb", RemoteFile(url = "http://host/x", name = "main:11?old.obb").fileName)
        assertEquals("dir_file.apk", RemoteFile(url = "http://host/x", name = "dir" + 92.toChar().toString() + "file.apk").fileName)
        assertEquals("a_b.apk", RemoteFile(url = "http://host/x", name = "a" + 1.toChar().toString() + "b.apk").fileName)
        assertEquals("a_b_1_.apk", RemoteFile(url = "http://host/x", name = "a|b<1>.apk").fileName)
    }

    @Test
    fun fileNamesCannotEscapeTheirFolder() {
        val name = RemoteFile(url = "http://host/a", name = "../../evil.apk").fileName
        assertTrue(name, !name.contains("/") && !name.startsWith("."))
        assertEquals(File(name).name, name)
        assertEquals("My Game.apk", RemoteFile(url = "http://host/dir/My%20Game.apk?token=1").fileName)
        assertEquals("file", RemoteFile(url = "http://host/").fileName)
    }

    @Test
    fun reportsBrokenJsonAsAReadableError() {
        try {
            parseCatalog("{ not json")
            fail("expected a failure")
        } catch (e: IOException) {
            assertTrue(e.message.orEmpty().startsWith("The catalog is not valid JSON"))
        }
    }

    @Test
    fun theBundledDemoCatalogIsValid() {
        val text = File("src/main/assets/demo_catalog.json").readText()
        val catalog = parseCatalog(text)
        assertEquals(5, catalog.games.size)
        assertTrue(catalog.games.all { it.apks.isNotEmpty() && it.totalBytes > 0 })
    }
}
