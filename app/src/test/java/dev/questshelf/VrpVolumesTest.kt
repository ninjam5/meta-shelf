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
        val volumes = VrpVolumes.find(first) { url ->
            asked += url
            url.endsWith(".001") || url.endsWith(".002") || url.endsWith(".003")
        }
        assertEquals(
            listOf(first, sibling(2), sibling(3)),
            volumes,
        )
        assertEquals("the probe asks once per part and once more for the gap", 4, asked.size)
        assertEquals(sibling(4), asked.last())
    }

    @Test
    fun `a single part release is one address and no further asking`() {
        val asked = mutableListOf<String>()
        val volumes = VrpVolumes.find(first) { url ->
            asked += url
            url.endsWith(".001")
        }
        assertEquals(listOf(first), volumes)
        assertEquals(2, asked.size)
    }

    @Test
    fun `a release the mirror does not have is no addresses at all`() {
        val asked = mutableListOf<String>()
        assertEquals(emptyList<String>(), VrpVolumes.find(first) { url -> asked += url; false })
        assertEquals("it does not probe past a missing first part", listOf(first), asked)
    }

    @Test
    fun `a mirror that says yes to everything is stopped, not probed forever`() {
        val volumes = VrpVolumes.find(first, exists = { true }, maxVolumes = 5)
        assertEquals(5, volumes.size)
        assertEquals(sibling(5), volumes.last())
    }

    @Test
    fun `parts are named in the folder they live in, not rebuilt from a name`() {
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
