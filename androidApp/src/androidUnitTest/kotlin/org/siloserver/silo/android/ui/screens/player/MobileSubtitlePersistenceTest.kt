package org.siloserver.silo.android.ui.screens.player

import org.siloserver.silo.model.playback.SubtitleIdentity
import org.siloserver.silo.model.playback.SubtitleMediaIdentity
import org.siloserver.silo.playback.encodeSubtitleIdentityPreference
import org.siloserver.silo.repository.port.TrackSelectionFingerprintUpdate
import kotlin.test.Test
import kotlin.test.assertEquals

class MobileSubtitlePersistenceTest {
    private val english = SubtitleMediaIdentity(language = "en")
    private val sidecar = SubtitleIdentity.ServerSidecar(2, english)

    private fun update(committed: SubtitleIdentity, chosen: SubtitleIdentity?, chosenOnFile: Int = 1) =
        mobileSubtitlePersistenceUpdate(committed, fileId = 1, chosen?.let { ChosenSubtitle(chosenOnFile, it) })

    private fun saved(identity: SubtitleIdentity) =
        TrackSelectionFingerprintUpdate.Set(encodeSubtitleIdentityPreference(identity))

    @Test
    fun `an automatic subtitle leaves the file's memory alone`() {
        assertEquals(TrackSelectionFingerprintUpdate.Preserve, update(SubtitleIdentity.Off, chosen = null))
        assertEquals(TrackSelectionFingerprintUpdate.Preserve, update(sidecar, chosen = null))
        // The pick never took: Off is what was left playing, not what was asked for.
        assertEquals(TrackSelectionFingerprintUpdate.Preserve, update(SubtitleIdentity.Off, chosen = sidecar))
        val local = SubtitleIdentity.LocalMedia3(english)
        assertEquals(TrackSelectionFingerprintUpdate.Preserve, update(SubtitleIdentity.Off, chosen = local))
        // The same position in another version is another track.
        assertEquals(TrackSelectionFingerprintUpdate.Preserve, update(sidecar, chosen = sidecar, chosenOnFile = 9))
    }

    @Test
    fun `a pick is saved in the form it plays`() {
        assertEquals(saved(SubtitleIdentity.Off), update(SubtitleIdentity.Off, chosen = SubtitleIdentity.Off))
        assertEquals(saved(sidecar), update(sidecar, chosen = sidecar))
        val burnedIn = SubtitleIdentity.ServerBurnIn(2, english)
        assertEquals(saved(burnedIn), update(burnedIn, chosen = sidecar))
        assertEquals(saved(sidecar), update(sidecar, chosen = burnedIn))
    }
}
