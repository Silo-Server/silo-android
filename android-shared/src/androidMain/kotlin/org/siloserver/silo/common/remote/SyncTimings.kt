package org.siloserver.silo.common.remote

import android.content.SharedPreferences

/**
 * How long this device takes to open a title, to seek, and to start moving after Play, in seconds.
 * Learned while it plays in groups and kept between launches: most TVs open the app to join.
 */
class SyncTimings(private val saved: SharedPreferences? = null) {
    var start = read(START, 4.0)
        private set
    var seek = read(SEEK, 1.0)
        private set
    var release = read(RELEASE, 0.1)
        private set

    fun learnStart(seconds: Double) { start = learn(START, start, seconds, MAX_START_SECONDS) }
    fun learnSeek(seconds: Double) { seek = learn(SEEK, seek, seconds, MAX_SEEK_SECONDS) }
    fun learnRelease(seconds: Double) { release = learn(RELEASE, release, seconds, MAX_RELEASE_SECONDS) }

    private fun read(key: String, first: Double) = saved?.getFloat(key, first.toFloat())?.toDouble() ?: first

    /** Halfway to the newest measurement. One slow start should not make every later one wait. */
    private fun learn(key: String, before: Double, seconds: Double, limit: Double): Double {
        if (!seconds.isFinite()) return before
        val after = (before + seconds.coerceIn(0.0, limit)) / 2
        saved?.edit()?.putFloat(key, after.toFloat())?.apply()
        return after
    }

    private companion object {
        const val START = "start"
        const val SEEK = "seek"
        const val RELEASE = "release"
        const val MAX_START_SECONDS = 20.0
        const val MAX_SEEK_SECONDS = 10.0
        const val MAX_RELEASE_SECONDS = 1.0
    }
}
