package org.siloserver.silo.model.playback

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import org.siloserver.silo.network.SiloJson
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Replays the server's `contracts/playback/subtitle-selection-conformance.json`,
 * vendored unchanged, against [resolveAutoSubtitle]. Web, Apple and Roku run the
 * same cases. Fix the resolver, or the cases on the server and re-vendor; never
 * edit the vendored copy.
 */
class SubtitleSelectionConformanceTest {
    @Serializable
    private data class Suite(val cases: List<Case>)

    @Serializable
    private data class Case(
        val name: String,
        val mode: String,
        @SerialName("preferred_language") val preferredLanguage: String? = null,
        @SerialName("fallback_language") val fallbackLanguage: String? = null,
        @SerialName("show_forced") val showForced: Boolean = false,
        @SerialName("audio_language") val audioLanguage: String? = null,
        @SerialName("track_signature") val trackSignature: SubtitleTrackSignature? = null,
        val tracks: List<Track>,
        @SerialName("expected_index") val expectedIndex: Int? = null,
    )

    @Serializable
    private data class Track(
        val index: Int,
        val language: String? = null,
        val codec: String? = null,
        val source: String,
        val title: String? = null,
        val forced: Boolean = false,
        @SerialName("hearing_impaired") val hearingImpaired: Boolean = false,
        @SerialName("burn_in") val burnIn: Boolean = false,
        val unplayable: Boolean = false,
    )

    @Test
    fun everySharedCasePicksTheSameTrack() {
        val raw = checkNotNull(javaClass.classLoader?.getResource(RESOURCE)) { "Missing test resource $RESOURCE" }.readText()
        val cases = SiloJson.decodeFromString<Suite>(raw).cases
        assertTrue(cases.any { it.fallbackLanguage != null })
        assertTrue(cases.map(Case::name).containsAll(ANDROID_RESULTS.keys))

        val expected = cases.associate { it.name to if (it.name in ANDROID_RESULTS) ANDROID_RESULTS[it.name] else it.expectedIndex }
        assertEquals(expected, cases.associate { it.name to it.resolve() })
    }

    private fun Case.resolve(): Int? = resolveAutoSubtitle(
        candidates = tracks.map {
            AutoSubtitleCandidate(
                selectionIndex = it.index,
                language = it.language,
                codec = it.codec,
                title = it.title,
                forced = it.forced,
                hearingImpaired = it.hearingImpaired,
                source = AutoSubtitleSource.valueOf(it.source.uppercase()),
                needsBurnIn = it.burnIn,
                unplayable = it.unplayable,
            )
        },
        context = AutoSubtitleContext(
            preferredLanguage = preferredLanguage,
            mode = mode,
            showForced = showForced,
            audioLanguage = audioLanguage,
            trackSignature = trackSignature,
            fallbackLanguage = fallbackLanguage,
        ),
    ).selectedCandidate()?.selectionIndex

    private companion object {
        const val RESOURCE = "playback/subtitle-selection-conformance.json"

        /**
         * Where Android already differed from the shared result, whatever the
         * fallback language. Changing these changes subtitles for profiles
         * without one, so they are recorded here rather than fixed in passing.
         */
        val ANDROID_RESULTS: Map<String, Int?> = mapOf(
            // With no match, any forced track is the last resort; the web wants the audio's language.
            "auto_no_preferred_match_ignores_unrelated_forced_track" to 0,
            "auto_no_preferred_match_keeps_audio_language_forced_track" to 0,
        )
    }
}
