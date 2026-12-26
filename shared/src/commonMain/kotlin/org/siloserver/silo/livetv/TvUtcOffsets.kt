package org.siloserver.silo.livetv

import org.siloserver.silo.model.livetv.TvUtcOffset
import org.siloserver.silo.util.parseRfc3339ToEpochMillis

/**
 * The profile's zone as the server worked it out: its offset from UTC over
 * the time the answers read so far name. With it a time is shown as the
 * server means it whatever this device knows of the zone: a zone name newer
 * than the device's zone database, or rules that changed since it was built.
 *
 * To render an instant, take the last entry not after it. An instant before
 * the first entry is outside what the server described: [offsetSecondsAt]
 * answers null and the caller falls back to its own zone database.
 */
class TvUtcOffsets private constructor(private val entries: List<Pair<Long, Int>>) {
    val isEmpty: Boolean get() = entries.isEmpty()

    fun offsetSecondsAt(ms: Long): Int? = entries.lastOrNull { it.first <= ms }?.second

    /** Both lists as one; where they name the same instant, [other] (the later read) wins. */
    fun plus(other: TvUtcOffsets): TvUtcOffsets {
        if (other.isEmpty) return this
        if (isEmpty) return other
        val merged = LinkedHashMap<Long, Int>()
        for ((from, offset) in entries) merged[from] = offset
        for ((from, offset) in other.entries) merged[from] = offset
        return TvUtcOffsets(merged.entries.map { it.key to it.value }.sortedBy { it.first })
    }

    override fun equals(other: Any?): Boolean = other is TvUtcOffsets && other.entries == entries
    override fun hashCode(): Int = entries.hashCode()

    companion object {
        val None = TvUtcOffsets(emptyList())

        fun of(wire: List<TvUtcOffset>): TvUtcOffsets = TvUtcOffsets(
            wire.mapNotNull { entry -> parseRfc3339ToEpochMillis(entry.from)?.let { it to entry.utcOffsetSeconds } }
                .sortedBy { it.first },
        )
    }
}
