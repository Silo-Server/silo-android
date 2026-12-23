package org.siloserver.silo.model.settings

import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals

class CardPresentationTest {

    @Test
    fun storedCaptionIsIgnored_andWrittenAsTitleMetadata() {
        // The caption choice is retired: a stored value from an older client
        // must not hide titles, and the contract still requires the field.
        val decoded = CardPresentation.decodeOrNull(
            """{"caption":"artwork","poster_size":"large"}""",
        )
        assertEquals(CardPresentation(CardPosterSize.Large), decoded)
        assertEquals(
            Json.parseToJsonElement("""{"poster_size":"large","caption":"title_metadata"}"""),
            decoded?.toJsonElement(),
        )
        assertEquals(decoded, CardPresentation.decodeOrNull(decoded?.serialize()))
    }
}
