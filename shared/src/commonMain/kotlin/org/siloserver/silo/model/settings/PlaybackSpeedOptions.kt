package org.siloserver.silo.model.settings

import kotlin.math.abs

/** The playback speeds the phone and TV video players offer. */
object PlaybackSpeedOptions {
    val presets: List<Double> = listOf(0.5, 0.75, 1.0, 1.25, 1.5, 1.75, 2.0, 2.5, 3.0)

    /** [presets], with [current] in its place when a saved speed lies between two of them. */
    fun choices(current: Double): List<Double> =
        if (presets.any { abs(it - current) < 0.001 }) presets else (presets + current).sorted()
}
