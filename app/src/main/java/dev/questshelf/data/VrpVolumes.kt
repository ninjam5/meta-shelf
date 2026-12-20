package dev.questshelf.data

/**
 * The volumes one mirror release is split into.
 *
 * A mirror release is a single `7z` archive cut into `<archive>.7z.001`, `.7z.002`, …, and the
 * mirror's list describes only the archive as a whole: nothing on the server states how many parts
 * exist, or how big each one is. The one way to learn both is to ask for them in order and stop at
 * the first part that is not there, which is what the Windows client does too
 * (`docs/research/vrp-catalog.md`).
 *
 * [probe] is the only contact with the mirror, so the rule itself needs no network to test. It answers
 * a file's length, `0` when the mirror gives no length, or null when the mirror says the file is not
 * there. **Anything the mirror cannot be asked about must throw, not answer null**: a refusal or a
 * server fault in the middle of a release would otherwise look like its last part, and the app would
 * download half a game and call it finished.
 */
object VrpVolumes {

    /** One part of a split release: where it is, and its size (`0` when the mirror did not say). */
    data class Volume(val url: String, val size: Long)

    /**
     * The parts of the release whose first volume is [firstUrl], in order.
     *
     * Empty when [firstUrl] is not a first volume — the caller keeps the address it has rather than
     * inventing a file list. At most [maxVolumes] parts: a mirror that answers for everything is
     * stopped, not probed forever. A part after a gap is never reached, because 7z writes the parts in
     * order and a gap means the release ends there.
     */
    fun find(
        firstUrl: String,
        maxVolumes: Int = VrpMirror.MAX_VOLUMES,
        probe: (String) -> Long?,
    ): List<Volume> {
        val first = siblingUrl(firstUrl, 1) ?: return emptyList()
        val firstSize = probe(first) ?: return emptyList()
        val found = mutableListOf(Volume(first, firstSize))
        var index = 2
        while (index <= maxVolumes) {
            val url = siblingUrl(firstUrl, index) ?: break
            val size = probe(url) ?: break
            found += Volume(url, size)
            index++
        }
        return found
    }

    /**
     * Volume [index] of the same release as [firstUrl], or null when [firstUrl] is not a first volume.
     *
     * Only a name ending `.001` counts, and something must stand before it: the part number is three
     * digits, and 7z writes no more than 999 parts. A name that merely ends in digits (`game.7z`,
     * `movie.007`, a plain `.apk`) has no siblings, so a stray address from someone's own catalog can
     * never turn into a probe of files that belong to a different release. A query or a fragment means
     * the same refusal — the address is not a plain part name.
     */
    fun siblingUrl(firstUrl: String, index: Int): String? {
        val name = firstUrl.substringAfterLast('/', "")
        if (index < 1 || name.length <= 4 || !name.endsWith(".001")) return null
        if (index > MAX_PART) return null
        return firstUrl.dropLast(name.length) + name.dropLast(4) + ".%03d".format(index)
    }

    /** The highest part number 7z itself writes: three digits. */
    const val MAX_PART: Int = 999
}
