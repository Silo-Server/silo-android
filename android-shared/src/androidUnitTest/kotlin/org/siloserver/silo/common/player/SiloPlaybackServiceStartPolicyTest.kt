package org.siloserver.silo.common.player

import android.content.Intent
import android.os.Bundle
import androidx.media3.session.MediaSessionService
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Guards the decisions that keep [SiloPlaybackService] from being cold-started
 * and then killed by the platform's 10-second start-foreground watchdog.
 *
 * A media key on a TV remote is delivered to this service through a
 * `PendingIntent.getForegroundService()` that Media3 mints for the session, so
 * a stray key press with nothing playing used to start the service, produce no
 * notification, and take the whole app down with a RemoteServiceException.
 */
@RunWith(RobolectricTestRunner::class)
class SiloPlaybackServiceStartPolicyTest {

    @Test
    fun mediaButtonFallbackCallerIsRecognisedFromConnectionHints() {
        val hints = Bundle().apply {
            putString(
                MediaSessionService.CONNECTION_HINT_KEY_CONTROLLER_INFO_TYPE,
                Intent.ACTION_MEDIA_BUTTON,
            )
        }

        assertTrue(SiloPlaybackService.isMediaButtonFallbackCaller(hints))
    }

    @Test
    fun onlyAColdStartWithNothingQueuedAndNoControllerHasNothingToServe() {
        assertTrue(
            SiloPlaybackService.hasNothingToServe(
                queuedMediaItemCount = 0,
                isPlaybackOngoing = false,
                connectedControllerCount = 0,
            ),
            "an idle player, no foreground playback and no controller is the crash state",
        )
        for ((queued, ongoing, controllers) in listOf(Triple(1, false, 0), Triple(0, true, 0), Triple(0, false, 1))) {
            assertFalse(
                SiloPlaybackService.hasNothingToServe(queued, ongoing, controllers),
                "queued=$queued ongoing=$ongoing controllers=$controllers must keep the service alive",
            )
        }
    }
}
