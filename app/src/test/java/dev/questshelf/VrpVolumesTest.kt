package dev.questshelf

import dev.questshelf.data.VrpVolumes
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * The volume rule, against a fake mirror: nothing here touches the network. The hostile addresses
 * matter as much as the counts, because a wrong sibling is a request for someone else's file.
 */
class VrpVolumesTest {

    private val first = "https://mirror.test/fde5c156e1c0923a6d6aa230c7d82b26/fde5c156e1c0923a6d6aa230c7d82b26.7z.001"

    @Test
    fun `a release of three parts stops at the first part that is not there`() {
        val asked = mutableListOf<String>()
        val parts = VrpVolumes.find(first) { url ->
            asked += url
            when {
                url.endsWith(".001") -> 1_000L
                url.endsWith(".002") -> 2_000L
                url.endsWith(".003") -> 3_000L
                else -> null
            }
        }
        assertEquals(listOf(first, sibling(2), sibling(3)).mapIndexed { i, url -> VrpVolumes.Volume(url, (i + 1) * 1_000L) }, parts)
        assertEquals("the probe asks once per part and once more for the gap", 4, asked.size)
        assertEquals(sibling(4), asked.last())
    }

    @Test
    fun `a single part release is one part and no further asking`() {
        val asked = mutableListOf<String>()
        assertEquals(
            listOf(VrpVolumes.Volume(first, 500L)),
            VrpVolumes.find(first) { url -> asked += url; if (url.endsWith(".001")) 500L else null },
        )
        assertEquals(2, asked.size)
    }

    @Test
    fun `a part the mirror gives no length for is still a part, sized zero`() {
        val parts = VrpVolumes.find(first) { url -> if (url.endsWith(".001")) 0L else null }
        assertEquals(listOf(VrpVolumes.Volume(first, 0L)), parts)
    }

    @Test
    fun `a release the mirror has no first part for is no parts at all`() {
        val asked = mutableListOf<String>()
        assertEquals(emptyList<VrpVolumes.Volume>(), VrpVolumes.find(first) { url -> asked += url; null })
        assertEquals("it does not probe past a missing first part", listOf(first), asked)
    }

    @Test
    fun `a mirror that answers for everything is stopped, not probed forever`() {
        val parts = VrpVolumes.find(first, maxVolumes = 5) { 1L }
        assertEquals(5, parts.size)
        assertEquals(sibling(5), parts.last().url)
    }

    @Test
    fun `parts keep the folder they live in instead of being rebuilt from a name`() {
        assertEquals(
            "https://mirror.test/abc/abc.7z.002",
            VrpVolumes.siblingUrl("https://mirror.test/abc/abc.7z.001", 2),
        )
        assertEquals(
            "https://mirror.test/abc/abc.7z.010",
            VrpVolumes.siblingUrl("https://mirror.test/abc/abc.7z.001", 10),
        )
        assertEquals(
            "https://mirror.test/abc/abc.7z.001",
            VrpVolumes.siblingUrl("https://mirror.test/abc/abc.7z.001", 1),
        )
    }

    @Test
    fun `an address that is not a first volume has no siblings`() {
        for (other in listOf(
            "https://mirror.test/abc/abc.7z",
            "https://mirror.test/abc/movie.007",
            "https://mirror.test/abc/game.apk",
            "https://mirror.test/abc/.001",
            "/sdcard/a.7z",
            "",
        )) {
            assertNull("not a part: $other", VrpVolumes.siblingUrl(other, 2))
        }
    }

    @Test
    fun `a query or a fragment is not a plain part name`() {
        assertNull(VrpVolumes.siblingUrl("https://mirror.test/a/a.7z.001?token=1", 2))
        assertNull(VrpVolumes.siblingUrl("https://mirror.test/a/a.7z.001#p", 2))
    }

    @Test
    fun `a part number outside what seven-z writes has no address`() {
        assertNull(VrpVolumes.siblingUrl(first, 0))
        assertNull(VrpVolumes.siblingUrl(first, -1))
        assertNull(VrpVolumes.siblingUrl(first, 1000))
    }

    private fun sibling(index: Int) =
        "https://mirror.test/fde5c156e1c0923a6d6aa230c7d82b26/fde5c156e1c0923a6d6aa230c7d82b26.7z.%03d".format(index)
}
