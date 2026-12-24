package org.siloserver.silo.common.player

import android.content.Context
import android.hardware.display.DisplayManager
import android.os.Build

/** What the viewer chose under the TV's own "Match content frame rate" setting. */
object SystemFrameRatePreference {
    /** The setting arrived in Android 12. */
    val isAvailable: Boolean get() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S

    /**
     * True when the TV may switch modes with a short black screen, as Silo's
     * switch does. "Seamless only" rules that out, and Media3 already makes the
     * seamless switches. Android announces no change, so read it when needed.
     */
    fun alwaysMatches(context: Context): Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            context.getSystemService(DisplayManager::class.java)?.matchContentFrameRateUserPreference ==
            DisplayManager.MATCH_CONTENT_FRAMERATE_ALWAYS
}
