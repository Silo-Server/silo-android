package org.siloserver.silo.common.player

import android.app.Activity
import android.os.Build
import android.util.Log
import android.view.Display
import android.view.Window
import android.view.WindowManager
import androidx.annotation.MainThread

/**
 * Android analogue of the tvOS `HDRDisplayController` in the iOS app. Negotiates
 * the HDMI output mode (resolution + refresh rate) to match the content we're
 * about to render, so the sink stays in a consistent mode instead of whatever
 * the home screen set.
 *
 * Done via [android.view.WindowManager.LayoutParams.preferredDisplayModeId].
 * The display driver picks among [Display.getSupportedModes], and we feed it
 * the mode whose resolution & refresh rate best match the content. On most
 * Android TV devices this triggers an HDMI handshake (1–2 s black screen) —
 * hence the coalescing that suppresses redundant applies.
 *
 * Mode selection ignores HDR support; the platform negotiates HDR from the
 * decoder's `Format.colorInfo`.
 *
 * Lifecycle:
 *   - [attach] once per player mount (records original mode for restore).
 *   - [applyForMedia] on every video-size or frame-rate change.
 *   - [restore] on player dismissal.
 *
 * TV-only: phones / tablets typically don't expose multiple display modes and
 * calling this has no effect.
 */
class HdrDisplayController {

    companion object {
        private const val TAG = "HdrDisplayController"
    }

    private var window: Window? = null
    private var originalModeId: Int = 0
    private var lastAppliedSignature: String? = null

    @MainThread
    fun attach(activity: Activity) {
        window = activity.window
        // activity.display requires API 30+; fall back to the deprecated
        // getter below API 30.
        val display = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            activity.display
        } else {
            @Suppress("DEPRECATION")
            activity.windowManager.defaultDisplay
        }
        originalModeId = display?.mode?.modeId ?: 0
    }

    /**
     * Picks the display mode that best matches the content and applies it.
     *
     * Priority order:
     * 1. Same width/height as the mode's resolution (avoids upscaling by the
     *    HDMI link when content is 1080p on a 4K TV that would otherwise stay
     *    at the home-screen 4K mode). Failing that, a mode at least as large
     *    as the video, so cropped 3840x1600 never drops to 1080p output; if
     *    none is, the largest modes.
     * 2. Closest refresh rate to `frameRateHz` (matches 23.976/24/25/29.97/30/50/59.94/60).
     * 3. Among equally good refresh rates, a 16:9 mode (never DCI 4096x2160),
     *    then the largest, so SD or cropped HD content keeps a 4K TV at
     *    3840x2160 instead of dropping to 480p.
     *
     * With [keepResolution] only the refresh rate may change: the mode keeps the
     * size the screen had at [attach], and nothing happens unless a rate there
     * suits the content better than the current one.
     *
     * No-op if no window is attached, the display doesn't enumerate modes, or
     * the computed signature matches the last apply.
     */
    @MainThread
    fun applyForMedia(
        videoWidth: Int,
        videoHeight: Int,
        frameRateHz: Float,
        keepResolution: Boolean = false,
    ) {
        val w = window ?: return
        val display = defaultDisplay(w) ?: return
        val supported = display.supportedModes
        if (supported.isEmpty()) return

        val signature = "${videoWidth}x${videoHeight}@${(frameRateHz * 1000).toInt()}" +
            if (keepResolution) " at the same resolution" else ""
        if (signature == lastAppliedSignature) return

        val params = w.attributes
        val best = if (keepResolution) {
            // The requested mode, as the display may still be switching to it.
            val current = supported.firstOrNull { it.modeId == params.preferredDisplayModeId } ?: display.mode
            pickBetterRate(supported, current, frameRateHz)
        } else {
            pickBestMode(supported, videoWidth, videoHeight, frameRateHz)
        } ?: return
        if (params.preferredDisplayModeId == best.modeId) {
            lastAppliedSignature = signature
            return
        }
        // Read before the request: a mode that is already active needs no
        // HDMI re-handshake, so the pause guard stays off.
        val switchesMode = display.mode.modeId != best.modeId
        params.preferredDisplayModeId = best.modeId
        w.attributes = params
        lastAppliedSignature = signature
        if (switchesMode) DisplayModeSwitchGuard.markSwitched()
        Log.i(
            TAG,
            "Applied display mode ${best.modeId}: ${best.physicalWidth}x${best.physicalHeight}@${best.refreshRate} for content $signature",
        )
    }

    @MainThread
    fun restore() {
        val w = window ?: return
        val params = w.attributes
        if (params.preferredDisplayModeId == 0 && lastAppliedSignature == null) return
        params.preferredDisplayModeId = originalModeId
        w.attributes = params
        lastAppliedSignature = null
        Log.i(TAG, "Restored display mode $originalModeId")
    }

    /** The best refresh rate at the original resolution, or null when [current] is as good. */
    private fun pickBetterRate(
        modes: Array<Display.Mode>,
        current: Display.Mode,
        frameRateHz: Float,
    ): Display.Mode? {
        // The original size, not the current one: an earlier apply may have changed it.
        val original = modes.firstOrNull { it.modeId == originalModeId } ?: current
        return RefreshRateSelector.pickByRefreshRateAmong(
            modes.filter {
                it.physicalWidth == original.physicalWidth && it.physicalHeight == original.physicalHeight
            },
            frameRateHz,
            tieBreak = compareByDescending { it.modeId == current.modeId },
        )?.takeIf {
            it.modeId != current.modeId && RefreshRateSelector.isIntegerMultiple(it, frameRateHz)
        }
    }

    private fun pickBestMode(
        modes: Array<Display.Mode>,
        videoWidth: Int,
        videoHeight: Int,
        frameRateHz: Float,
    ): Display.Mode? {
        // Prefer modes whose resolution matches the content or holds it.
        // Content upscaling by the panel is near-lossless; HDMI link
        // resampling is what we want to avoid.
        val sameRes = modes.filter { it.physicalWidth == videoWidth && it.physicalHeight == videoHeight }
        val holding = modes.filter { it.physicalWidth >= videoWidth && it.physicalHeight >= videoHeight }
        val candidates = when {
            sameRes.isNotEmpty() -> sameRes
            holding.isNotEmpty() -> holding
            else -> {
                val largest = modes.maxOf { it.pixelArea() }
                modes.filter { it.pixelArea() == largest }
            }
        }

        // Shared refresh-rate scoring lives in RefreshRateSelector; the phone
        // RefreshRateMatcher uses the same helper without the resolution
        // pre-filter (phone panels have a fixed native resolution).
        return RefreshRateSelector.pickByRefreshRateAmong(
            candidates,
            frameRateHz,
            tieBreak = compareByDescending<Display.Mode> { it.isSixteenByNine() }
                .thenByDescending { it.pixelArea() },
        )
    }

    private fun Display.Mode.pixelArea(): Long = physicalWidth.toLong() * physicalHeight

    private fun Display.Mode.isSixteenByNine(): Boolean = physicalWidth * 9 == physicalHeight * 16

    private fun defaultDisplay(window: Window): Display? {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            window.context.display
        } else {
            @Suppress("DEPRECATION")
            (window.context.getSystemService(WindowManager::class.java))?.defaultDisplay
        }
    }
}
