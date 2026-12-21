package org.siloserver.silo.common.player.audio

import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi

/**
 * Remembers which kinds of stream a device would not open an IEC 61937 track
 * for, so they are decoded in the app instead of failing playback again.
 *
 * Keep the refusal across player remounts on the same HDMI route. Leaving
 * HDMI, toggling the setting or restarting the app gives the carrier a new try.
 */
@OptIn(UnstableApi::class)
internal object AppPackedFallback {
    private val decodedInstead = mutableSetOf<AppPackedStreams.Kind>()

    @Volatile
    var generation = 0L
        private set

    /**
     * Debug builds only, set over adb: makes the next IEC 61937 open fail as
     * if the platform had refused it, so the fallback can be seen working on
     * a device that never refuses.
     */
    @Volatile
    var forceOpenFailure: Boolean = false

    @Synchronized
    fun isDecodedInstead(kind: AppPackedStreams.Kind): Boolean = kind in decodedInstead

    @Synchronized
    fun hasRefusals(): Boolean = decodedInstead.isNotEmpty()

    /** An open started on an old route must never disable its replacement. */
    @Synchronized
    fun decodeInstead(kind: AppPackedStreams.Kind, openedOn: Long = generation): Boolean =
        openedOn == generation && decodedInstead.add(kind)

    @Synchronized
    fun clear() {
        generation++
        decodedInstead.clear()
    }
}
