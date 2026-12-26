package org.siloserver.silo.android.ui.screens.livetv

import kotlin.test.Test
import kotlin.test.assertEquals

class LiveTvCardLayoutTest {
    @Test
    fun ordinaryPhonesKeepTwoCardsAndTabletsAvoidSevenTinyColumns() {
        assertEquals(1, liveCardColumns(320f, 1f))
        assertEquals(2, liveCardColumns(360f, 1f))
        assertEquals(2, liveCardColumns(390f, 1f))
        assertEquals(5, liveCardColumns(1280f, 1f))
    }

    @Test
    fun enlargedTextHasRoomForAFullStationLabel() {
        assertEquals(1, liveCardColumns(390f, 1.5f))
        assertEquals(2, liveCardColumns(834f, 1.5f))
    }
}
