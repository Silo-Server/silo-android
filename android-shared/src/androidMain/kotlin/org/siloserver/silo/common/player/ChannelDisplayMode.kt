package org.siloserver.silo.common.player

import android.app.Activity
import androidx.annotation.MainThread

/**
 * The display mode of a Live TV channel screen. Each program of a scheduled channel gets a new player, and they
 * all share this one: a program with the rate of the one before keeps its mode, another changes it once.
 */
class ChannelDisplayMode(private val activity: Activity?) {
    private val controller = HdrDisplayController()
    private var held = false

    @MainThread
    fun applyForMedia(videoWidth: Int, videoHeight: Int, frameRateHz: Float) {
        val activity = activity ?: return
        // A program that doesn't name its rate would stay in the mode of the one before.
        if (!(frameRateHz > 0f)) return giveBack()
        if (!held) {
            // The TV can still be on its way back from an earlier film, so its mode of the moment may be that film's.
            // The window already asks for the TV's own mode then. It asks for none (0) when nothing changed it yet.
            controller.attach(activity, ownModeId = activity.window.attributes.preferredDisplayModeId.takeIf { it != 0 })
            held = true
        }
        controller.applyForMedia(videoWidth, videoHeight, frameRateHz, keepsResolution = true)
    }

    /** Back to the TV's own mode. */
    @MainThread
    fun giveBack() {
        if (!held) return
        held = false
        controller.restore()
    }
}
