package org.siloserver.silo.android.ui.screens.player

import android.content.pm.ActivityInfo
import android.provider.Settings
import android.view.OrientationEventListener
import android.view.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.platform.LocalView

private const val ANDROID_16_API_LEVEL = 36
private const val LARGE_SCREEN_SMALLEST_WIDTH_DP = 600

/**
 * Android 16 ignores requested orientation on displays whose smallest width is
 * at least 600dp for apps targeting API 36. Keep the lock available everywhere
 * the platform can honor it, and let large screens remain adaptive.
 */
internal fun supportsPlayerOrientationLock(
    sdkInt: Int,
    smallestScreenWidthDp: Int,
): Boolean =
    sdkInt < ANDROID_16_API_LEVEL || smallestScreenWidthDp < LARGE_SCREEN_SMALLEST_WIDTH_DP

/**
 * A manual rotation belongs to the current player. The persisted setting
 * only knows landscape lock or free rotation, not a portrait preference.
 */
internal data class PlayerRotation(
    val locked: Boolean,
    val request: Int,
) {
    fun rotate(landscape: Boolean): PlayerRotation = copy(
        request = when {
            landscape -> ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
            locked -> ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            else -> ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
        },
    )

    fun toggleLock(): PlayerRotation = if (locked) {
        fromPreference(false)
    } else {
        PlayerRotation(true, ActivityInfo.SCREEN_ORIENTATION_LOCKED)
    }

    companion object {
        fun fromPreference(locked: Boolean): PlayerRotation = PlayerRotation(
            locked = locked,
            request = if (locked) ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE else ActivityInfo.SCREEN_ORIENTATION_USER,
        )
    }
}

/**
 * On an unlocked player, hold a manual turn until the viewer turns the
 * device with it. Returning to USER straight away would undo the button tap.
 * If the OS has disabled auto-rotate, the manual turn remains in effect.
 */
@Composable
internal fun FollowManualRotation(
    rotation: PlayerRotation,
    landscape: Boolean,
    onAligned: () -> Unit,
) {
    if (rotation.locked || rotation.request == ActivityInfo.SCREEN_ORIENTATION_USER) return
    val targetLandscape = rotation.request == ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
    if (landscape != targetLandscape) return
    val view = LocalView.current
    val aligned by rememberUpdatedState(onAligned)
    DisposableEffect(view, targetLandscape) {
        val context = view.context
        val displayRotation = view.display?.rotation
        val sideways = displayRotation == Surface.ROTATION_90 || displayRotation == Surface.ROTATION_270
        val listener = object : OrientationEventListener(context) {
            override fun onOrientationChanged(orientation: Int) {
                if (orientation == ORIENTATION_UNKNOWN) return
                val nearAxis = if (sideways) {
                    orientation in 70..110 || orientation in 250..290
                } else {
                    orientation in 160..200 || orientation <= 20 || orientation >= 340
                }
                if (nearAxis && Settings.System.getInt(context.contentResolver, Settings.System.ACCELEROMETER_ROTATION, 0) == 1) {
                    aligned()
                }
            }
        }
        listener.enable()
        onDispose { listener.disable() }
    }
}
