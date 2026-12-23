package org.siloserver.silo.android.ui.metadata

import kotlin.test.*
import kotlinx.serialization.json.*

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
        assertEquals(
            Json.parseToJsonElement("""{"title":"B","year":0,"release_date":null,"lock_fields":[0,13],"unlock_fields":[2]}"""),
            draft.patch(null),
        )
    }

    @Test fun undoingAnEditAlsoDropsItsUnlock() {
        val draft = MetadataDraft(item(), true)
        draft.edit(Field.Title, "B")
        draft.setLock(0, false)
        draft.edit(Field.Title, "A")
        draft.edit(Field.Year, "2002")
        assertEquals(Json.parseToJsonElement("""{"year":2002,"lock_fields":[13]}"""), draft.patch(null))
    }
}
