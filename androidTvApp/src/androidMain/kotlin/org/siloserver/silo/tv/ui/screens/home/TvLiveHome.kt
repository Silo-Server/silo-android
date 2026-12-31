package org.siloserver.silo.tv.ui.screens.home

import org.siloserver.silo.common.livetv.LiveTvFormat
import org.siloserver.silo.livetv.LiveTvHomeRow
import org.siloserver.silo.livetv.OnNowEntry
import org.siloserver.silo.model.section.ResolvedSection
import org.siloserver.silo.model.section.SectionItem

/** Stable keys for Skyline's focus restoration. A channel is never a catalog item. */
internal const val LIVE_HOME_PREFIX = "live-tv:"

internal fun List<ResolvedSection>.withLiveRows(
    placements: Map<String?, List<LiveTvHomeRow>>,
    fallbackTitle: String,
    offAir: String,
): List<ResolvedSection> {
    if (placements.isEmpty()) return this
    return buildList {
        fun insertAfter(id: String?) {
            placements[id].orEmpty().forEach { (row, onNow) ->
                if (onNow.items.isEmpty()) return@forEach
                add(ResolvedSection(
                    id = LIVE_HOME_PREFIX + row.id,
                    sectionType = "live_tv",
                    title = row.title.ifBlank { fallbackTitle },
                    items = onNow.items.map { it.marqueeItem(offAir) },
                ))
            }
        }
        insertAfter(null)
        for (section in this@withLiveRows) {
            add(section)
            insertAfter(section.id)
        }
    }
}

private fun OnNowEntry.marqueeItem(offAir: String): SectionItem {
    val summary = now?.summary
    val station = LiveTvFormat.channelName(channel)
    return SectionItem(
        contentId = LIVE_HOME_PREFIX + channel.id,
        type = "live_tv",
        title = now?.heading ?: offAir,
        networks = listOf(station),
        backdropUrl = summary?.backdropUrl ?: now?.program?.imageUrl,
        backdropThumbhash = summary?.backdropThumbhash,
        posterUrl = summary?.posterUrl ?: channel.logoUrl,
        overview = summary?.overview ?: now?.program?.description,
        year = summary?.year ?: now?.program?.year ?: 0,
        genres = summary?.genres?.takeIf { it.isNotEmpty() } ?: now?.program?.categories.orEmpty(),
        contentRating = now?.rating,
    )
}
