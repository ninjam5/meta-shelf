package dev.questshelf.search

import dev.questshelf.data.Game
import java.text.Normalizer
import kotlin.math.abs

/**
 * In-memory search over a catalog.
 *
 * Every word of the query has to match somewhere in an entry. A word can match exactly,
 * as the start of a word, inside a word, or with a small typo. Matches in the title count
 * most, then genres and tags, developer, package name and finally the description.
 */
class SearchIndex(games: List<Game>) {

    private class Field(val weight: Double, val tokens: List<String>)

    private class Entry(val game: Game, val titleNorm: String, val fields: List<Field>)

    private val entries: List<Entry> = games.map { game ->
        val titleNorm = normalize(game.title)
        val titleTokens = tokenize(titleNorm)
        // "beatsaber" should find "Beat Saber": index the title with the spaces removed too.
        val joined = if (titleTokens.size > 1) listOf(titleTokens.joinToString("")) else emptyList()
        Entry(
            game = game,
            titleNorm = titleNorm,
            fields = listOf(
                Field(10.0, titleTokens + joined),
                Field(5.0, (game.genres + game.tags).flatMap { tokenize(normalize(it)) }),
                Field(4.0, tokenize(normalize(game.developer))),
                Field(3.0, tokenize(normalize(game.packageName))),
                Field(1.0, tokenize(normalize(game.description)).distinct()),
            ),
        )
    }

    /** Games matching [query], best match first. A blank query returns everything in catalog order. */
    fun search(query: String): List<Game> {
        val queryNorm = normalize(query)
        val queryTokens = tokenize(queryNorm)
        if (queryTokens.isEmpty()) return entries.map { it.game }

        return entries
            .mapNotNull { entry -> score(entry, queryTokens, queryNorm)?.let { entry.game to it } }
            .sortedWith(
                compareByDescending<Pair<Game, Double>> { it.second }
                    .thenBy { it.first.title.lowercase() },
            )
            .map { it.first }
    }

    private fun score(entry: Entry, queryTokens: List<String>, queryNorm: String): Double? {
        var total = 0.0
        for (token in queryTokens) {
            val best = entry.fields.maxOf { field -> field.weight * matchQuality(token, field.tokens) }
            if (best <= 0.0) return null
            total += best
        }
        if (entry.titleNorm == queryNorm) total += 50.0
        else if (entry.titleNorm.startsWith(queryNorm)) total += 20.0
        return total
    }

    private fun matchQuality(query: String, tokens: List<String>): Double {
        var best = 0.0
        for (token in tokens) {
            val quality = when {
                token == query -> 1.0
                token.startsWith(query) -> 0.8
                query.length >= 3 && token.contains(query) -> 0.5
                isTypoOf(query, token) -> 0.4
                // A typo in a word that is still being typed: "galer" -> "gallery".
                query.length >= 4 && token.length > query.length &&
                    levenshtein(query, token.take(query.length), 1) <= 1 -> 0.3
                else -> 0.0
            }
            if (quality > best) best = quality
            if (best == 1.0) break
        }
        return best
    }

    private fun isTypoOf(query: String, token: String): Boolean {
        if (query.length < 4) return false
        val allowed = if (query.length >= 8) 2 else 1
        if (abs(query.length - token.length) > allowed) return false
        return levenshtein(query, token, allowed) <= allowed
    }

    companion object {
        private val MARKS = Regex("\\p{M}+")
        private val SEPARATORS = Regex("[^\\p{L}\\p{N}]+")

        /** Lower-case, accents removed, punctuation turned into spaces. */
        fun normalize(text: String): String =
            Normalizer.normalize(text, Normalizer.Form.NFD)
                .replace(MARKS, "")
                .lowercase()
                .replace(SEPARATORS, " ")
                .trim()

        fun tokenize(normalized: String): List<String> =
            if (normalized.isEmpty()) emptyList() else normalized.split(' ')

        /** Edit distance between [a] and [b], giving up early once it is sure to exceed [limit]. */
        fun levenshtein(a: String, b: String, limit: Int): Int {
            if (a == b) return 0
            if (abs(a.length - b.length) > limit) return limit + 1
            var previous = IntArray(b.length + 1) { it }
            var current = IntArray(b.length + 1)
            for (i in 1..a.length) {
                current[0] = i
                var rowMin = current[0]
                for (j in 1..b.length) {
                    val cost = if (a[i - 1] == b[j - 1]) 0 else 1
                    current[j] = minOf(previous[j] + 1, current[j - 1] + 1, previous[j - 1] + cost)
                    if (current[j] < rowMin) rowMin = current[j]
                }
                if (rowMin > limit) return limit + 1
                val swap = previous
                previous = current
                current = swap
            }
            return previous[b.length]
        }
    }
}
