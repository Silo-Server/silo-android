package org.siloserver.silo.network.apiv2

import org.siloserver.silo.model.request.SeasonRequestOffer
import org.siloserver.silo.network.SiloJson
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** A season's request state offers Request only with a body that asks for exactly that season. */
class CatalogItemRequestStateV2Test {
    private fun offer(request: String) = SiloJson.decodeFromString<CatalogItemRequestStateV2>(
        """{"state":"requestable","season_number":3,"request":$request}""",
    ).toDomain()

    private fun body(mediaType: String = "series", seasons: String? = "[3]") =
        """{"media_type":"$mediaType","tmdb_id":1,"title":"Show"""" + (seasons?.let { ""","seasons":$it""" } ?: "") + "}"

    @Test
    fun aBodyForExactlyThatSeasonIsRequestable() {
        val offer = offer(body())
        assertEquals(SeasonRequestOffer.State.Requestable, offer.state)
        assertEquals(listOf(3), offer.request?.seasons)
    }

    @Test
    fun aBodyThatWouldAskForMoreOrOtherSeasonsOffersNothing() {
        for (request in listOf(
            body(seasons = null),
            body(seasons = "[]"),
            body(seasons = "[3,4]"),
            body(seasons = "[4]"),
            body(seasons = "[3,3]"),
            body(mediaType = "movie"),
        )) {
            val offer = offer(request)
            assertEquals(SeasonRequestOffer.State.None, offer.state, request)
            assertNull(offer.request, request)
        }
    }
}
