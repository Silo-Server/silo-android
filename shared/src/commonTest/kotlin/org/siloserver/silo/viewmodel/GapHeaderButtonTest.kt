package org.siloserver.silo.viewmodel

import kotlin.test.Test
import kotlin.test.assertEquals
import org.siloserver.silo.model.catalog.EpisodeGapKind

class GapHeaderButtonTest {
    @Test
    fun missingCardsShowTheRequestStateAndNoButtonWhenTheSeasonCannotBeRequested() {
        assertEquals(GapHeaderButton.Request, GapHeaderButton.of(EpisodeGapKind.Missing, GapRequestState.Requestable))
        assertEquals(GapHeaderButton.Requesting, GapHeaderButton.of(EpisodeGapKind.Missing, GapRequestState.Pending))
        assertEquals(GapHeaderButton.Requested, GapHeaderButton.of(EpisodeGapKind.Missing, GapRequestState.Requested))
        assertEquals(null, GapHeaderButton.of(EpisodeGapKind.Missing, GapRequestState.None))
    }

    @Test
    fun upcomingCardsAlwaysShowTheirAirDate() {
        GapRequestState.entries.forEach { state ->
            assertEquals(GapHeaderButton.Airs, GapHeaderButton.of(EpisodeGapKind.Upcoming, state))
        }
    }

    @Test
    fun someoneElsesRequestShowsTheFollowToggle() {
        assertEquals(GapHeaderButton.NotifyMe, GapHeaderButton.of(EpisodeGapKind.Missing, GapRequestState.NotifyMe))
        assertEquals(GapHeaderButton.Notifying, GapHeaderButton.of(EpisodeGapKind.Missing, GapRequestState.Notifying))
    }

    @Test
    fun onlyRequestAndTheFollowToggleAct() {
        assertEquals(
            listOf(GapHeaderButton.Request, GapHeaderButton.NotifyMe, GapHeaderButton.Notifying),
            GapHeaderButton.entries.filter { it.acts },
        )
    }
}
