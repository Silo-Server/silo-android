package org.siloserver.silo.android.ui.screens.detail

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.siloserver.silo.model.catalog.AudioTrack
import org.siloserver.silo.model.catalog.FileVersion
import org.siloserver.silo.model.catalog.ItemDetail
import org.siloserver.silo.model.catalog.SubtitleTrack
import org.siloserver.silo.model.catalog.VideoTrack
import org.siloserver.silo.model.catalog.selectedMediaRuntimeMinutes
import kotlin.test.Test
import kotlin.test.assertEquals

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class SelectedVersionMetadataTest {
    private val resources = ApplicationProvider.getApplicationContext<Context>().resources

    @Test
    fun phoneMetadataAndQualityLabelsFollowOnlySelectedVersion() {
        val theatrical = FileVersion(
            fileId = 1,
            duration = 13_740.0,
            resolution = "1080p",
            codecVideo = "h264",
            codecAudio = "aac",
            audioTracks = listOf(AudioTrack(codec = "aac", channels = 2, isDefault = true)),
        )
        val directorsCut = FileVersion(
            fileId = 2,
            duration = 15_060.0,
            resolution = "2160p",
            codecVideo = "hevc",
            codecAudio = "truehd",
            hdr = true,
            videoTracks = listOf(VideoTrack(codec = "hevc", dolbyVision = "Profile 8", hdr = true)),
            audioTracks = listOf(
                AudioTrack(codec = "truehd", channelLayout = "7.1", channels = 8, isDefault = true),
            ),
            subtitleTracks = listOf(SubtitleTrack(language = "en")),
        )
        val detail = ItemDetail(
            contentId = "movie",
            type = "movie",
            title = "Once Upon a Time in America",
            runtime = 229,
            versions = listOf(theatrical, directorsCut),
        )

        val theatricalRuntime = selectedMediaRuntimeMinutes(detail, theatrical)
        assertEquals(listOf("3h 49m"), HeroMetadata.movieFactsLine(resources, detail, theatricalRuntime))
        assertEquals("1080p · H.264 · AAC Stereo", formatVersionMenuLabel(resources, theatrical))
        assertEquals("Auto - 2ch", formatAudioValueLabel(resources, theatrical.audioTracks.orEmpty(), null))
        assertEquals("Auto", formatSubtitleValueLabel(resources, theatrical.subtitleTracks.orEmpty(), null))

        val directorsRuntime = selectedMediaRuntimeMinutes(detail, directorsCut)
        assertEquals(listOf("4h 11m"), HeroMetadata.movieFactsLine(resources, detail, directorsRuntime))
        assertEquals("4K · HDR · HEVC · TrueHD 7.1", formatVersionMenuLabel(resources, directorsCut))
        assertEquals("Auto - 7.1", formatAudioValueLabel(resources, directorsCut.audioTracks.orEmpty(), null))
        assertEquals("Auto - English", formatSubtitleValueLabel(resources, directorsCut.subtitleTracks.orEmpty(), null))
    }

    @Test
    fun audioLabelNeverUsesACodecDescriptionAsTheName() {
        fun label(title: String?, language: String? = "fr") =
            formatAudioLabel(resources, AudioTrack(language = language, title = title, channelLayout = "5.1"))

        assertEquals("French \u00B7 5.1", label("ATSC A/52B (AC-3, E-AC-3)"))
        assertEquals("French \u00B7 Atmos \u00B7 5.1", label("TrueHD Atmos 7.1"))
        assertEquals("5.1", label("DCA (DTS Coherent Acoustics)", language = null))
    }

    @Test
    fun trackHeadlineKeepsWhatTheTitleAddsAndDropsCodecNames() {
        val cases = listOf(
            Triple("eng", "AAC (Advanced Audio Coding)", "English"),
            Triple("eng", "SUBRIP", "English"),
            Triple("eng", "Director's Commentary (AC3)", "English \u00B7 Director's Commentary"),
            Triple("eng", "English SDH (SRT)", "English \u00B7 SDH"),
            Triple("eng", "Signs & Songs (ASS)", "English \u00B7 Signs & Songs"),
            Triple("jpn", "E-AC-3 5.1 / Stereo Mix", "Japanese \u00B7 5.1 / Stereo Mix"),
            Triple("spa", null, "Spanish"),
            Triple("und", "Commentary", "Commentary"),
        )
        cases.forEach { (language, title, expected) ->
            assertEquals(expected, trackHeadline(language, title), "language=$language title=$title")
        }
    }
}
