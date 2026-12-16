package org.siloserver.silo.common.player

import android.app.Application
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import androidx.test.core.app.ApplicationProvider
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.siloserver.silo.model.playback.AudioPassthroughCapabilities
import org.siloserver.silo.model.playback.HdrCapabilities
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Both presets copy the live player's parameters. With no language resolved,
 * the copy must not keep an earlier language, or Media3 would prefer it over
 * the default-flagged track.
 */
@UnstableApi
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class TrackSelectionPresetsAudioLanguageTest {
    private val context = ApplicationProvider.getApplicationContext<Application>()
    // What the player holds: the factory always builds a DefaultTrackSelector.
    private val withGerman = DefaultTrackSelector.Parameters.Builder(context)
        .setPreferredAudioLanguages("de")
        .build()

    @Test
    fun `tv preset clears a copied language when none resolves`() {
        fun tv(language: String?) = TrackSelectionPresets.buildTvParameters(
            context = context,
            base = withGerman,
            audioCaps = AudioPassthroughCapabilities(),
            displayHdr = HdrCapabilities(),
            preferredAudioLanguage = language,
            ffmpegAvailable = false,
        ).preferredAudioLanguages

        assertEquals(emptyList(), tv(null))
        assertEquals(emptyList(), tv("x-silo-original"))
        assertEquals(listOf("ko"), tv("ko"))
    }

    @Test
    fun `phone preset clears a copied language when none resolves`() {
        fun phone(language: String?) = TrackSelectionPresets.buildPhoneParameters(
            context = context,
            base = withGerman,
            audioCaps = AudioPassthroughCapabilities(),
            spatializerOn = false,
            preferredAudioLanguage = language,
            preferredTextLanguage = null,
            ffmpegAvailable = false,
        ).preferredAudioLanguages

        assertEquals(emptyList(), phone(null))
        assertEquals(listOf("ko"), phone("ko"))
    }
}
