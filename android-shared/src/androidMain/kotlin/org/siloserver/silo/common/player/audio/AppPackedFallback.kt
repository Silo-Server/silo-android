package org.siloserver.silo.common.player.audio

import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import java.util.concurrent.ConcurrentHashMap

/**
 * Remembers which kinds of stream a device would not open an IEC 61937 track
 * for, so they are decoded in the app instead of failing playback again.
 *
 * Process-wide: a device that refuses the carrier once will refuse it again,
 * so the verdict holds until the app restarts or the setting is switched off
 * and on. Only a Fire TV Cube has been tested, and it never refuses; this is
 * for the devices nobody has tried.
 */
@OptIn(UnstableApi::class)
internal object AppPackedFallback {
    private val decodedInstead: MutableSet<AppPackedStreams.Kind> = ConcurrentHashMap.newKeySet()

    /**
     * Debug builds only, set over adb: makes the next IEC 61937 open fail as
     * if the platform had refused it, so the fallback can be seen working on
     * a device that never refuses.
     */
    @Volatile
    var forceOpenFailure: Boolean = false

    fun isDecodedInstead(kind: AppPackedStreams.Kind): Boolean = kind in decodedInstead

    /** Returns true the first time [kind] falls back. */
    fun decodeInstead(kind: AppPackedStreams.Kind): Boolean = decodedInstead.add(kind)

    fun clear() = decodedInstead.clear()
}
