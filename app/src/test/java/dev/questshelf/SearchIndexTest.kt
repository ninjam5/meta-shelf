package dev.questshelf

import dev.questshelf.data.Game
import dev.questshelf.search.SearchIndex
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SearchIndexTest {

    private fun game(
        id: String,
        title: String,
        developer: String = "",
        description: String = "",
        genres: List<String> = emptyList(),
        tags: List<String> = emptyList(),
    ) = Game(
        id = id,
        title = title,
        packageName = "com.example.$id",
        developer = developer,
        description = description,
        genres = genres,
        tags = tags,
    )

    private val games = listOf(
        game("gallery", "Photo Gallery", developer = "Fossify", genres = listOf("Media"), tags = listOf("photos")),
        game("files", "File Manager", developer = "Fossify", genres = listOf("Utilities")),
        game("rhythm", "Beat Blaster", developer = "Studio Nine", genres = listOf("Rhythm"), description = "Slash blocks to the beat."),
        game("notes", "Pokémon Notes", description = "Keep a gallery of ideas and beat writer's block."),
        game("space", "Space Pirate Trainer"),
    )
    private val index = SearchIndex(games)

    private fun ids(query: String) = index.search(query).map { it.id }

    @Test
    fun blankQueryReturnsEverythingInCatalogOrder() {
        assertEquals(games.map { it.id }, ids("   "))
    }

    @Test
    fun matchesStartOfAWord() {
        assertEquals("rhythm", ids("bea").first())
    }

    @Test
    fun titleMatchRanksAboveDescriptionMatch() {
        // "gallery" is in one title and in another entry's description.
        assertEquals(listOf("gallery", "notes"), ids("gallery"))
        assertEquals(listOf("rhythm", "notes"), ids("beat"))
    }

    @Test
    fun everyWordMustMatch() {
        assertEquals(listOf("files"), ids("file man"))
        assertTrue(ids("file blaster").isEmpty())
    }

    @Test
    fun toleratesATypo() {
        assertEquals("gallery", ids("galery").first())
        assertEquals("files", ids("manger").first())
    }

    @Test
    fun ignoresCaseAndAccents() {
        assertEquals("notes", ids("POKEMON").first())
    }

    @Test
    fun findsTitleTypedWithoutSpaces() {
        assertEquals("rhythm", ids("beatblaster").first())
    }

    @Test
    fun searchesDeveloperGenreAndTags() {
        assertEquals(setOf("gallery", "files"), ids("fossify").toSet())
        assertEquals(listOf("files"), ids("utilities"))
        assertEquals(listOf("gallery"), ids("photos fossify"))
    }

    @Test
    fun unrelatedQueryFindsNothing() {
        assertTrue(ids("zzzzqq").isEmpty())
    }

    @Test
    fun exactTitleComesFirst() {
        val extra = SearchIndex(games + game("space2", "Space"))
        assertEquals("space2", extra.search("space").first().id)
    }
}
