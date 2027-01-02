package org.siloserver.silo.common.player

import android.os.Bundle
import androidx.media3.common.MediaItem

private const val EXTRA_TIMELINE_OFFSET_MS = "org.siloserver.silo.timeline_offset_ms"

/**
 * Metadata extras for a stream that starts [offsetMs] into its title, as a
 * server remux or a still-growing transcode does; null for one that starts at
 * the beginning. The offset travels with the item, so the media session never
 * pairs one stream's position with another's offset.
 */
internal fun timelineOffsetExtras(offsetMs: Long): Bundle? =
    offsetMs.takeIf { it > 0L }?.let { Bundle().apply { putLong(EXTRA_TIMELINE_OFFSET_MS, it) } }

/** How far into its title this item's stream starts, in ms. */
val MediaItem.timelineOffsetMs: Long
    get() = mediaMetadata.extras?.getLong(EXTRA_TIMELINE_OFFSET_MS, 0L)?.coerceAtLeast(0L) ?: 0L
