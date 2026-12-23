package org.siloserver.silo.tv.ui.screens.detail

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.siloserver.silo.model.catalog.FileVersion
import org.siloserver.silo.model.catalog.SubtitleTrack
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class TvPlaybackFormattingTest {

    private val text = TvPlaybackText(ApplicationProvider.getApplicationContext<Application>().resources)

    @Test
    fun subtitleOptions_embeddedFirstCatalogStillEmitsCombinedIndexes() {
        // Catalog order is embedded-first (the server lists embedded tracks
        // before external sidecars), but the selection space is externals-first.
        // A Bluray with embedded da/en plus da/sv sidecars: picking the
        // embedded English row must target combined index 3, not position 1 —
        // position 1 is the Swedish sidecar and selecting it used to start
        // playback with the wrong track entirely.
        val v = FileVersion(
            fileId = 1,
            subtitleTracks = listOf(
                subtitleTrack(index = 2, lang = "dan"),
                subtitleTrack(index = 3, lang = "eng"),
                subtitleTrack(index = 0, lang = "dan", external = true),
                subtitleTrack(index = 0, lang = "swe", external = true),
            ),
        )
        val opts = TvPlaybackFormatting.subtitleOptions(v, selectedSubtitleTrackIndex = 3, text = text)
        assertEquals(listOf(2, 0, 3, 1), opts.map { it.selectionIndex })
        assertTrue(opts[2].isSelected) // embedded English row carries combined 3
        assertEquals(
            "English",
            TvPlaybackFormatting.subtitleValueLabel(v, selectedSubtitleTrackIndex = 3, text = text),
        )
    }

    private fun subtitleTrack(index: Int, lang: String, external: Boolean = false): SubtitleTrack =
        SubtitleTrack(index = index, language = lang, external = external)
}
