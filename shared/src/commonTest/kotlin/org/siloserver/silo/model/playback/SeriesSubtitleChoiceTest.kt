package org.siloserver.silo.model.playback

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.siloserver.silo.model.catalog.SubtitleTrack
import org.siloserver.silo.model.catalog.WatchDetail
import org.siloserver.silo.network.SiloJson
import org.siloserver.silo.playback.SUBTITLE_OFF_FINGERPRINT
import org.siloserver.silo.playback.encodeSubtitleIdentityPreference
import org.siloserver.silo.playback.subtitleTrackFingerprint
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull

class SeriesSubtitleChoiceTest {

    private val englishSdh = PlayerSubtitleInfo(
        index = 3, language = "en", codec = "subrip", label = "English (SDH)", source = "external",
        url = "/s/3.srt",
    )

    @Test
    fun `off is spelled as on web and Apple and never pins forced subtitles`() {
        val body = SiloJson.encodeToJsonElement(SeriesSubtitleChoice.serializer(), SeriesSubtitleChoice.Off).jsonObject
        assertEquals(
            JsonObject(
                mapOf(
                    "subtitle_language" to JsonPrimitive(""),
                    "subtitle_track_index" to JsonPrimitive(-1),
                    "subtitle_mode" to JsonPrimitive("off"),
                ),
            ),
            body,
        )
    }

    @Test
    fun `a track pick carries the server signature and no forced override`() {
        val choice = SeriesSubtitleChoice.of(englishSdh)
        assertEquals("en", choice.subtitleLanguage)
        assertEquals(3, choice.subtitleTrackIndex)
        assertEquals("always", choice.subtitleMode)
        assertEquals(
            SubtitleTrackSignature(
                source = "external", language = "en", codec = "subrip", label = "English (SDH)",
                forced = false, hearingImpaired = true,
            ),
            choice.trackSignature,
        )
        val body = SiloJson.encodeToJsonElement(SeriesSubtitleChoice.serializer(), choice).jsonObject
        assertFalse("show_forced_subtitles" in body)
        assertEquals(JsonPrimitive(true), body["track_signature"]!!.jsonObject["hearing_impaired"])
    }

    @Test
    fun `a pending choice overlays the server's effective fields`() {
        val served = WatchDetail(
            contentId = "e2", type = "episode", title = "E2", seriesId = "s",
            effectiveSubtitleLanguage = "en", effectiveSubtitleMode = "always",
            effectiveSubtitleTrackSignature = SubtitleTrackSignature(language = "en"),
        )
        val track = served.withPendingSeriesSubtitleChoice(PendingSeriesSubtitleChoice(SeriesSubtitleChoice.of(englishSdh)))
        assertEquals("always", track.effectiveSubtitleMode)
        assertEquals(SeriesSubtitleChoice.of(englishSdh).trackSignature, track.effectiveSubtitleTrackSignature)

        val off = served.withPendingSeriesSubtitleChoice(PendingSeriesSubtitleChoice(SeriesSubtitleChoice.Off))
        assertEquals("off", off.effectiveSubtitleMode)
        assertNull(off.effectiveSubtitleTrackSignature)

        val automatic = served.withPendingSeriesSubtitleChoice(PendingSeriesSubtitleChoice(null))
        assertNull(automatic.effectiveSubtitleTrackSignature)
        assertNull(automatic.effectiveSubtitleLanguage, "the starters fall back to the profile's")
        assertNull(automatic.effectiveSubtitleMode)

        // The served Off is the series choice being deleted: it must not keep
        // subtitles off while the reset waits to land.
        val servedOff = served.copy(effectiveSubtitleMode = "off", effectiveSubtitleLanguage = "")
        assertNull(servedOff.withPendingSeriesSubtitleChoice(PendingSeriesSubtitleChoice(null)).effectiveSubtitleMode)

        assertEquals(served, served.withPendingSeriesSubtitleChoice(null))
    }

    private val tracks = listOf(
        AutoSubtitleCandidate(selectionIndex = 0, language = "es", codec = "ass", title = "Castellano", source = AutoSubtitleSource.EMBEDDED),
        AutoSubtitleCandidate(selectionIndex = 1, language = "es", codec = "ass", title = "Latino", source = AutoSubtitleSource.EMBEDDED),
        AutoSubtitleCandidate(selectionIndex = 2, language = "en", codec = "srt", title = "English", source = AutoSubtitleSource.EXTERNAL),
        AutoSubtitleCandidate(selectionIndex = 3, language = "en", codec = "srt", title = "Signs", forced = true, source = AutoSubtitleSource.EXTERNAL),
    )

    private fun resolve(context: AutoSubtitleContext) =
        resolveAutoSubtitle(tracks, context).selectedCandidate()?.selectionIndex

    @Test
    fun `off for the series with forced subtitles on starts the forced track for the audio, not the signature`() {
        val latino = SubtitleTrackSignature(source = "embedded", language = "es", codec = "ass", label = "Latino")
        assertEquals(
            3,
            resolve(AutoSubtitleContext("es", "off", showForced = true, audioLanguage = "en", trackSignature = latino)),
        )
    }

    @Test
    fun `a signature with no exact match breaks ties within the language`() {
        // Another episode: same "Latino" track but a different codec. The
        // label still steers the pick away from the first Spanish track.
        val latinoSrt = SubtitleTrackSignature(source = "embedded", language = "es", codec = "srt", label = "Latino")
        assertEquals(1, resolve(AutoSubtitleContext("es", "always", trackSignature = latinoSrt)))
    }

    @Test
    fun `online without a series track choice the local memory restores unless the series is off`() {
        // A pick whose write never landed is still remembered on this device.
        val local = encodeSubtitleIdentityPreference(SubtitleIdentity.ServerSidecar(3, SubtitleMediaIdentity(language = "en")))
        assertEquals(local, localSubtitleMemoryForSeriesChoice(local, serverChoiceKnown = true, signature = null))
        assertEquals(local, localSubtitleMemoryForSeriesChoice(local, true, null, effectiveMode = "always"))
        assertEquals(
            SUBTITLE_OFF_FINGERPRINT,
            localSubtitleMemoryForSeriesChoice(SUBTITLE_OFF_FINGERPRINT, serverChoiceKnown = true, signature = null),
        )
        // Auto set on this device since the pick: the profile's defaults, not the memory.
        assertNull(localSubtitleMemoryForSeriesChoice(local, true, null, resetToAuto = true))
        // Off for the series: Auto decides (it may show the forced track), so
        // neither a track nor an Off memory restores.
        assertNull(localSubtitleMemoryForSeriesChoice(local, true, null, effectiveMode = "off"))
        assertNull(localSubtitleMemoryForSeriesChoice(SUBTITLE_OFF_FINGERPRINT, true, null, effectiveMode = "off"))
    }

    @Test
    fun `a pick's language is sent the way the server accepts it`() {
        assertEquals("eng", SeriesSubtitleChoice.of(SubtitleTrack(language = "eng"), 0).subtitleLanguage)
        assertEquals("en", SeriesSubtitleChoice.of(SubtitleTrack(language = "English"), 0).subtitleLanguage)
        assertEquals("", SeriesSubtitleChoice.of(SubtitleTrack(language = "Português"), 0).subtitleLanguage)
        assertEquals("", SeriesSubtitleChoice.of(englishSdh.copy(language = "und")).subtitleLanguage)
    }

    @Test
    fun `online the local memory only restores the series choice itself`() {
        val signature = SubtitleTrackSignature(language = "eng", label = "English")
        val sameChoice = encodeSubtitleIdentityPreference(
            SubtitleIdentity.Downloaded(downloadId = 7, media = SubtitleMediaIdentity(language = "en", forced = false)),
        )
        val otherChoice = encodeSubtitleIdentityPreference(
            SubtitleIdentity.ServerSidecar(3, SubtitleMediaIdentity(language = "fr")),
        )
        assertEquals(sameChoice, localSubtitleMemoryForSeriesChoice(sameChoice, true, signature))
        assertNull(localSubtitleMemoryForSeriesChoice(otherChoice, true, signature))
        assertNull(localSubtitleMemoryForSeriesChoice(SUBTITLE_OFF_FINGERPRINT, true, signature))
        val legacy = subtitleTrackFingerprint(SubtitleTrack(index = 1, language = "en", codec = "srt", title = "English"))
        assertEquals(legacy, localSubtitleMemoryForSeriesChoice(legacy, true, signature))
    }

    @Test
    fun `online the local memory yields to a series choice the file holds`() {
        // The series choice is the external English SRT; an older local pick
        // of another English track agrees on language, forced and SDH, but the
        // signature finds the chosen track itself, so the memory must not win.
        val signature = SubtitleTrackSignature(source = "external", language = "eng", codec = "srt", label = "English")
        val olderPick = encodeSubtitleIdentityPreference(
            SubtitleIdentity.ServerSidecar(5, SubtitleMediaIdentity(language = "en", codecFamily = "pgs", forced = false)),
        )
        assertNull(localSubtitleMemoryForSeriesChoice(olderPick, true, signature, candidates = tracks))
        // Where the file does not hold it (a downloaded or AI track), the
        // memory still restores the same choice.
        assertEquals(olderPick, localSubtitleMemoryForSeriesChoice(olderPick, true, signature, candidates = tracks.take(2)))
    }
}
