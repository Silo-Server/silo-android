package org.siloserver.silo.tv.ui.screens.calendar

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import org.siloserver.silo.model.calendar.CalendarFilter
import org.siloserver.silo.viewmodel.CalendarFilterStore

class TvCalendarFilterStoreTest {
    @Test
    fun aSavedFilterIsAlwaysOneTheTvShows() {
        fun read(saved: String?) = TvCalendarFilterStore(CalendarFilterStore.InMemory(saved)).read()

        assertEquals(CalendarFilter.All, read("everything"))
        for (filter in listOf("following", "trending", "all")) assertEquals(filter, read(filter))
        for (unknown in listOf("popular", "from-a-newer-version", "", null)) assertNull(read(unknown))
    }
}
