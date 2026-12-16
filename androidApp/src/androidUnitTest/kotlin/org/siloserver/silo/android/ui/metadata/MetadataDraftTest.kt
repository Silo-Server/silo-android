package org.siloserver.silo.android.ui.metadata

import kotlin.test.*
import kotlinx.serialization.json.*
import org.siloserver.silo.network.apiv2.CurationImage

class MetadataDraftTest {
    private fun item(locks: String = "2,17,99") = Json.parseToJsonElement(
        """{"type":"movie","content_id":"a","title":"A","genres":["Drama"],"year":2001,
           "release_date":"2001-01-01","rating_imdb":7.5,"locked_fields":[$locks]}"""
    ).jsonObject

    @Test fun editMergesConcurrentAndUnknownLocksAndOnlySendsChanges() {
        val draft = MetadataDraft(item(), true)
        draft.edit(Field.Title, "B")
        draft.edit(Field.Imdb, "7,5")
        draft.edit(Field.Year, "")
        draft.edit(Field.Release, "")
        draft.edit(Field.Critic, "101")
        assertEquals(Field.Critic, draft.invalid)
        draft.edit(Field.Critic, "")
        draft.setLock(2, false)
        assertEquals(
            Json.parseToJsonElement("""{"title":"B","year":0,"release_date":null,"locked_fields":[0,13,14,17,100]}"""),
            draft.patch(item("2,14,17,100")),
        )
    }

    @Test fun revertingChangesDropsAutomaticLocksAndExplicitUnlockWins() {
        val draft = MetadataDraft(item(), true)
        draft.edit(Field.Studios, listOf("Example"))
        assertTrue(3 in draft.locks)
        draft.edit(Field.Studios, emptyList())
        assertFalse(draft.dirty)
        draft.edit(Field.Overview, "Description")
        draft.setLock(1, false)
        assertEquals(Json.parseToJsonElement("""{"overview":"Description"}"""), draft.patch(item()))
        draft.edit(Field.Overview, "")
        assertFalse(draft.dirty)
        assertFailsWith<IllegalArgumentException> { draft.setLock(17, false) }
    }

    @Test fun revertingANullListSendsNeitherTheListNorALock() {
        val original = JsonObject(item("") + ("genres" to JsonNull))
        val draft = MetadataDraft(original, true)
        draft.edit(Field.Genres, listOf("Drama"))
        assertTrue(2 in draft.locks)
        draft.edit(Field.Genres, emptyList())
        assertFalse(draft.dirty)
        assertTrue(draft.patch(original).isEmpty())
    }

    @Test fun matchRequestAndRouteRetainTheChosenLibrary() {
        val target = MetadataTarget("a", "movie", "Example", library = "7")
        val form = MatchForm(target)
        form.editQuery("https://www.themoviedb.org/movie/45-example")
        form.custom += "anilist" to "99"
        assertEquals(
            Json.parseToJsonElement("""{"tmdb_id":"45","provider_ids":{"anilist":"99"},"library_id":"7","limit":500}"""),
            form.request(),
        )
        assertEquals("imdb" to "tt1234567", detectId("TT1234567"))
        assertEquals("tvdb" to "91", detectId("thetvdb.com/?id=91"))
        assertNull(detectId("notimdb.com/title/tt1234567"))
        val change = MetadataChange(target, "b")
        assertNull(change.replacement("a", "8"))
        assertEquals("b", change.replacement("a", "7"))
        assertNull(change.replacement("a", null))
        assertEquals("b", MetadataChange(target.copy(library = null), "b").replacement("a", null))
    }

    @Test fun onlyCurrentSlotAndUploadedImageAreAlreadyApplied() {
        val image = CurationImage("poster", "preview", "raw", "example", "xx", 1, 2)
        assertTrue(image.textless)
        assertFalse(image.isCurrent(mapOf("backdrop_url" to "raw")))
        assertTrue(image.isCurrent(mapOf("poster_url" to "raw")))
        assertTrue(image.copy(original = "upload://hash").isCurrent(emptyMap()))
    }
}
