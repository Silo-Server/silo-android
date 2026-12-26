package org.siloserver.silo.android.ui.screens.player

import android.app.Application
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.TrackGroup
import androidx.media3.common.Tracks
import androidx.media3.common.util.UnstableApi
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.siloserver.silo.common.player.video.AudioReconcileAction
import org.siloserver.silo.common.player.video.DesiredAudio
import org.siloserver.silo.common.player.video.reconcileDesiredAudioAction
import org.siloserver.silo.model.catalog.AudioTrack
import kotlin.test.Test
import kotlin.test.assertEquals

@androidx.annotation.OptIn(UnstableApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ChannelAudioSnapshotTest {
    private fun tracks(selected: String) = Tracks(listOf("en", "es").mapIndexed { index, language ->
        val format = Format.Builder().setId((index + 2).toString()).setLanguage(language)
            .setSampleMimeType(MimeTypes.AUDIO_AAC).setChannelCount(2).build()
        Tracks.Group(TrackGroup(format), false, intArrayOf(C.FORMAT_HANDLED), booleanArrayOf(language == selected))
    })

    @Test
    fun onlyThisChannelMountCanConfirmOrRetryTheSpanishSwitch() {
        val catalog = listOf("eng", "spa").map { AudioTrack(language = it, codec = "aac", channels = 2) }
        val actions = mutableListOf<AudioReconcileAction>()
        fun report(language: String, mount: Long?) {
            publishMobileAudioSnapshot(tracks(language), channelMount = 8L, rendererMount = mount) { mounted, selected ->
                actions += reconcileDesiredAudioAction(
                    desired = DesiredAudio(1L, catalogOrdinal = 1, explicit = true, fileId = 9),
                    activeFileId = 9,
                    catalog = catalog,
                    mounted = mounted,
                    selectedOrdinal = selected,
                    planAudioOrdinal = 0,
                    requiresMountedIdentity = true,
                )
            }
        }
        report("en", 8L)
        report("es", 8L)
        report("en", null) // Late MediaController snapshot.
        report("en", 7L) // Prior program.
        assertEquals(listOf(AudioReconcileAction.Apply(1), AudioReconcileAction.Confirm), actions)
    }
}
