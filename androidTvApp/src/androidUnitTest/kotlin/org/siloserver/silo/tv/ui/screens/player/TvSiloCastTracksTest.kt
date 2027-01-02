package org.siloserver.silo.tv.ui.screens.player

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.siloserver.silo.model.catalog.AudioTrack
import org.siloserver.silo.model.catalog.FileVersion
import org.siloserver.silo.model.playback.PlayerSubtitleInfo
import org.siloserver.silo.model.playback.SUBTITLE_DELIVERY_SIDECAR
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class TvSiloCastTracksTest {
    private val resources
        get() = ApplicationProvider.getApplicationContext<Application>().resources

    private fun episode(fileId: Int, language: String) = TvPlayerViewModel.UiState(
        mediaFileId = fileId,
        fileVersions = listOf(FileVersion(fileId = fileId, audioTracks = listOf(AudioTrack(language = language)))),
        subtitleUrls = listOf(
            PlayerSubtitleInfo(
                index = 4, language = language, codec = "subrip",
                url = "/s/4.vtt", serverTrackId = "file:$fileId:subtitle:4",
                serverDelivery = SUBTITLE_DELIVERY_SIDECAR,
            ),
        ),
    )

    /** Applied to the next episode, the pick would be saved as the viewer's choice for it. */
    @Test
    fun `a pick made in an earlier menu plays nothing`() {
        val spanish = episode(1, "spa")
        val french = episode(2, "fre")
        val screen = TvSiloCastTracks()
        val audioId = screen.audio(spanish).single().trackId
        val subtitleId = screen.subtitles(spanish, resources).single().trackId
        assertEquals(0, screen.pickedAudio(spanish, audioId))
        assertEquals(
            tvSubtitleIdentity(spanish.subtitleUrls.single()),
            screen.pickedSubtitle(spanish, subtitleId, resources),
        )

        for (next in listOf(screen, TvSiloCastTracks())) {
            assertNull(next.pickedAudio(french, audioId))
            assertNull(next.pickedSubtitle(french, subtitleId, resources))
        }
    }
}
