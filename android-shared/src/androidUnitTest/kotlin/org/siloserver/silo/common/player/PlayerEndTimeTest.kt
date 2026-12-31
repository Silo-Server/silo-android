package org.siloserver.silo.common.player

import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class PlayerEndTimeTest {
    // 2026-01-02T18:04:05Z, and a device set to UTC.
    private val now = 1767377045000L
    private val deviceFormat = SimpleDateFormat("HH:mm", Locale.ROOT).apply { timeZone = TimeZone.getTimeZone("UTC") }

    @Test
    fun endTimeUsesTheOffsetAfterATransition() {
        val label = playerFinishTime(now, 1200.0, 2.0, deviceFormat) { instant ->
            if (instant >= now + 600_000) "+02:00" else "+01:00"
        }
        assertEquals("20:14", label)
    }

    @Test
    fun theEndTimeReadsInTheNamedZoneAndInTheDevicesWithoutOne() {
        // Twenty minutes left: 18:24 on the device, 19:24 in Berlin in winter.
        assertEquals("18:24", playerFinishTime(now, 1200.0, 1.0, deviceFormat))
        assertEquals("19:24", playerFinishTime(now, 1200.0, 1.0, deviceFormat) { "Europe/Berlin" })
        // The device's own format is left as it was.
        assertEquals("18:24", playerFinishTime(now, 1200.0, 1.0, deviceFormat))
    }

    @Test
    fun aZoneThisDeviceDoesNotKnowFallsBackToTheDevicesInsteadOfGmt() {
        assertNull(playerTimeZone(null))
        assertNull(playerTimeZone(""))
        assertNull(playerTimeZone("Mars/Olympus_Mons"))
        assertEquals("Europe/Berlin", playerTimeZone("Europe/Berlin")?.id)
    }
}
