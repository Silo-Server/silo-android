package org.siloserver.silo.tv.ui.screens.calendar

import org.siloserver.silo.model.calendar.CalendarFilter
import org.siloserver.silo.viewmodel.CalendarFilterStore

/**
 * The [saved] filter, read as one of the TV's three. The phone also spells All
 * as "everything". Any other value, such as one from a newer version, reads as
 * nothing saved, which starts on Following: the server refuses a filter it
 * doesn't know, so sending it would fail the calendar on every launch.
 */
internal class TvCalendarFilterStore(private val saved: CalendarFilterStore) : CalendarFilterStore by saved {
    override fun read(): String? = when (val filter = saved.read()) {
        CalendarFilter.Everything -> CalendarFilter.All
        CalendarFilter.Following, CalendarFilter.Trending, CalendarFilter.All -> filter
        else -> null
    }
}
