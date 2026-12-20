package org.siloserver.silo.model.playback

import org.siloserver.silo.model.catalog.SubtitleTrack
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * The single auto-subtitle resolver, pinned to the TV detail row's semantics —
 * the behaviour the viewer sees and that QA signed off. These cases are ported
 * from `TvPlaybackFormattingTest`'s Auto-preview suite with identical
 * expectations, plus the Shield regression that motivated the extraction.
 */
class AutoSubtitleResolverTest {

    // --- the regression -------------------------------------------------

    @Test
    fun aPlainExternalTextTrackBeatsAnSdhEmbeddedBitmapOne() {
        // Shield, direct-play MKV: embedded PGS "English (SDH)" + an external
        // English SRT, preference English/Always. The detail row previewed the
        // SRT; the player, ranking only Media3's mounted tracks, started the
        // PGS. Over the full catalog the SRT wins — and its combined index is
        // what the start request can carry. It wins because the PGS track is
        // SDH, not because it is a bitmap: Android renders embedded PGS itself.
        val tracks = listOf(
            SubtitleTrack(index = 2, codec = "hdmv_pgs_subtitle", language = "eng", title = "English (SDH)"),
            SubtitleTrack(index = 0, codec = "srt", language = "eng", external = true),
        )

        val selected = resolveAutoSubtitle(
            candidates = catalogAutoSubtitleCandidates(tracks),
            context = AutoSubtitleContext(preferredLanguage = "en", mode = "always", showForced = true),
        ).selectedCandidate()

        // Externals occupy 0..n-1: the sidecar is combined index 0.
        assertEquals(0, selected?.selectionIndex)
        assertEquals("srt", selected?.codec)
    }

    @Test
    fun aCommentaryTrackLosesToTheSdhTrackInTheSameLanguage() {
        // A Blu-ray rip, English/Always: English PGS "SDH" plus English and French
        // director commentaries. Auto ranked SDH below the untagged-looking
        // commentary and started the film on the commentary.
        val tracks = listOf(
            SubtitleTrack(index = 4, codec = "hdmv_pgs_subtitle", language = "eng", title = "SDH"),
            SubtitleTrack(index = 20, codec = "hdmv_pgs_subtitle", language = "eng", title = "Commentary with the director"),
            SubtitleTrack(index = 24, codec = "hdmv_pgs_subtitle", language = "fre", title = "Commentary with the director"),
        )
        val context = AutoSubtitleContext(preferredLanguage = "en", mode = "always")

        val selected = resolveAutoSubtitle(catalogAutoSubtitleCandidates(tracks), context).selectedCandidate()
        assertEquals("SDH", selected?.title)

        // With nothing else in English the commentary still beats no subtitles.
        val commentaryOnly = resolveAutoSubtitle(catalogAutoSubtitleCandidates(tracks.drop(1)), context).selectedCandidate()
        assertEquals("Commentary with the director", commentaryOnly?.title)
        assertEquals("eng", commentaryOnly?.language)
    }

    @Test
    fun aSeriesWatchedWithTheFilmsSubtitlesNeverMovesToACommentary() {
        // The viewer picked the plain English track earlier; this episode has
        // only SDH and a commentary. The commentary shares more flags with the
        // plain pick, but transcribes something else.
        val tracks = listOf(
            SubtitleTrack(index = 4, codec = "hdmv_pgs_subtitle", language = "eng", title = "SDH", hearingImpaired = true),
            SubtitleTrack(index = 20, codec = "hdmv_pgs_subtitle", language = "eng", title = "Commentary with the director"),
        )
        fun pick(label: String) = resolveAutoSubtitle(
            catalogAutoSubtitleCandidates(tracks),
            AutoSubtitleContext(
                preferredLanguage = "en",
                mode = "always",
                trackSignature = SubtitleTrackSignature(source = "embedded", language = "en", codec = "hdmv_pgs_subtitle", label = label),
            ),
        ).selectedCandidate()?.title

        assertEquals("SDH", pick("English"))
        assertEquals("Commentary with the director", pick("Director commentary"))
    }

    @Test
    fun aSidecarNamedWithTheFrenchWordCommentIsNotACommentary() {
        // A sidecar's title is often its file name, and the French "comment"
        // ("how") starts many titles. Only the real commentary loses.
        val tracks = listOf(
            SubtitleTrack(index = 0, codec = "srt", language = "fre", title = "Comment tuer son boss.fr", external = true),
            SubtitleTrack(index = 3, codec = "srt", language = "fre", title = "Forced", forced = true),
            SubtitleTrack(index = 4, codec = "srt", language = "fre", title = "Commentaire du réalisateur"),
        )
        val selected = resolveAutoSubtitle(
            catalogAutoSubtitleCandidates(tracks),
            AutoSubtitleContext(preferredLanguage = "fr", mode = "always"),
        ).selectedCandidate()

        assertEquals("Comment tuer son boss.fr", selected?.title)
    }

    @Test
    fun alwaysWithForcedEnabledStillPrefersTheFullDialogueTrack() {
        // Shield (Supergirl): three English SubRip streams — Forced, plain
        // (untitled), SDH — profile English/Always with "show forced" ON.
        // Forced is a separate setting for the subtitles-otherwise-off case;
        // it must not outrank the viewer's full-subtitle preference.
        val tracks = listOf(
            SubtitleTrack(index = 0, codec = "srt", language = "eng", title = "Forced", forced = true),
            SubtitleTrack(index = 1, codec = "srt", language = "eng"),
            SubtitleTrack(index = 2, codec = "srt", language = "eng", title = "SDH"),
        )

        for (mode in listOf("always", "auto")) {
            val selected = resolveAutoSubtitle(
                candidates = catalogAutoSubtitleCandidates(tracks),
                context = AutoSubtitleContext(
                    preferredLanguage = "en",
                    mode = mode,
                    showForced = true,
                    audioLanguage = "ja",
                ),
            ).selectedCandidate()
            assertEquals(1, selected?.selectionIndex, "mode=$mode")
        }
    }

    @Test
    fun forcedIsStillTheLastResortWhenTheLanguageHasNothingElse() {
        val tracks = listOf(
            SubtitleTrack(index = 0, codec = "srt", language = "eng", title = "Forced", forced = true),
        )
        val selected = resolveAutoSubtitle(
            candidates = catalogAutoSubtitleCandidates(tracks),
            context = AutoSubtitleContext(preferredLanguage = "en", mode = "always", showForced = true),
        ).selectedCandidate()
        assertEquals(0, selected?.selectionIndex)
    }

    @Test
    fun aBitmapTrackStillWinsWhenItIsTheOnlyCandidate() {
        // Bitmap stays deprioritised, never excluded.
        val rows = listOf(
            PlayerSubtitleInfo(index = 0, language = "eng", codec = "pgs", url = ""),
        )

        val selected = resolveAutoSubtitle(
            candidates = inventoryAutoSubtitleCandidates(rows),
            context = AutoSubtitleContext(preferredLanguage = "en", mode = "always", showForced = true),
        ).selectedCandidate()

        assertEquals(0, selected?.selectionIndex)
    }

    @Test
    fun theServerInventoryResolvesInCombinedSpace() {
        val rows = listOf(
            PlayerSubtitleInfo(index = 0, language = "fre", codec = "webvtt", url = "", catalogLabel = "French"),
            PlayerSubtitleInfo(index = 1, language = "eng", codec = "webvtt", url = "", catalogLabel = "English"),
        )

        val selected = resolveAutoSubtitle(
            candidates = inventoryAutoSubtitleCandidates(rows),
            context = AutoSubtitleContext(preferredLanguage = "en", mode = "always"),
        ).selectedCandidate()

        assertEquals(1, selected?.selectionIndex)
    }

    // --- embedded over external (silo-server #1849 parity) -------------

    @Test
    fun anEmbeddedTextTrackBeatsAnExternalOneInTheSameLanguage() {
        // External sidecars are the ones that drift out of sync. The catalog
        // lists the sidecar first here, so caller order alone would pick it.
        val tracks = listOf(
            SubtitleTrack(index = 0, codec = "srt", language = "eng", title = "English", external = true),
            SubtitleTrack(index = 3, codec = "subrip", language = "eng", title = "English"),
        )

        val selected = resolveAutoSubtitle(
            candidates = catalogAutoSubtitleCandidates(tracks),
            context = AutoSubtitleContext(preferredLanguage = "en", mode = "always"),
        ).selectedCandidate()

        // Embedded tracks follow every external in combined space.
        assertEquals(1, selected?.selectionIndex)
    }

    @Test
    fun autoNeverPicksAnEmbeddedTrackTheServerCannotShow() {
        // An MKV's S_TEXT/WEBVTT track that FFmpeg did not recognize is
        // stored with no codec. It used to rank as embedded text, above the
        // external SRT, and the server refused the start that carried it.
        val catalog = listOf(
            SubtitleTrack(index = 2, codec = "", language = "eng", title = "English"),
            SubtitleTrack(index = 0, codec = "srt", language = "eng", external = true),
        )
        val inventory = listOf(
            PlayerSubtitleInfo(index = 0, language = "eng", codec = "srt", url = "/s/0.vtt", source = "external", serverDelivery = SUBTITLE_DELIVERY_SIDECAR),
            PlayerSubtitleInfo(index = 1, language = "eng", url = "", source = "embedded", serverDelivery = SUBTITLE_DELIVERY_BURN_IN_ONLY, unplayable = true),
        )
        val context = AutoSubtitleContext(preferredLanguage = "en", mode = "always")

        assertEquals(0, resolveAutoSubtitle(catalogAutoSubtitleCandidates(catalog), context).selectedCandidate()?.selectionIndex)
        assertEquals(0, resolveAutoSubtitle(inventoryAutoSubtitleCandidates(inventory), context).selectedCandidate()?.selectionIndex)

        // Not even as the only track in the language.
        assertNull(resolveAutoSubtitle(catalogAutoSubtitleCandidates(catalog.take(1)), context).selectedCandidate())
        assertNull(resolveAutoSubtitle(inventoryAutoSubtitleCandidates(inventory.drop(1)), context).selectedCandidate())
    }

    @Test
    fun theDetailPreviewAndThePlayerInventoryPickTheSameEmbeddedTrack() {
        // The detail page ranks the catalog (embedded first); the player
        // fallback ranks the session inventory (externals first). Source now
        // decides the tie, so the two agree.
        val catalog = listOf(
            SubtitleTrack(index = 3, codec = "subrip", language = "eng", title = "English"),
            SubtitleTrack(index = 0, codec = "srt", language = "eng", title = "English", external = true),
        )
        val inventory = listOf(
            PlayerSubtitleInfo(index = 0, language = "eng", codec = "srt", url = "/s/0.vtt", catalogLabel = "English", catalogSource = "external", serverDelivery = SUBTITLE_DELIVERY_SIDECAR),
            PlayerSubtitleInfo(index = 1, language = "eng", codec = "subrip", url = "/s/1.vtt", catalogLabel = "English", catalogSource = "embedded", serverDelivery = SUBTITLE_DELIVERY_SIDECAR),
        )
        val context = AutoSubtitleContext(preferredLanguage = "en", mode = "always")

        val fromCatalog = resolveAutoSubtitle(catalogAutoSubtitleCandidates(catalog), context).selectedCandidate()
        val fromInventory = resolveAutoSubtitle(inventoryAutoSubtitleCandidates(inventory), context).selectedCandidate()

        assertEquals(1, fromCatalog?.selectionIndex)
        assertEquals(1, fromInventory?.selectionIndex)
    }

    @Test
    fun anEmbeddedPgsTrackTheDeviceRendersBeatsAnExternalTextTrack() {
        // Android plays embedded PGS without a transcode (in-stream on direct
        // play, a raw .sup sidecar over HLS), so being a bitmap is no reason to
        // fall back to the sidecar.
        val tracks = listOf(
            SubtitleTrack(index = 0, codec = "srt", language = "eng", external = true),
            SubtitleTrack(index = 2, codec = "hdmv_pgs_subtitle", language = "eng", title = "English"),
        )

        val selected = resolveAutoSubtitle(
            candidates = catalogAutoSubtitleCandidates(tracks),
            context = AutoSubtitleContext(preferredLanguage = "en", mode = "always"),
        ).selectedCandidate()

        assertEquals(1, selected?.selectionIndex)
    }

    @Test
    fun anEmbeddedBitmapTrackThatNeedsABurnInLosesToAnExternalTextTrack() {
        // VobSub has no client route, so the server would transcode to show it.
        val tracks = listOf(
            SubtitleTrack(index = 0, codec = "srt", language = "eng", external = true),
            SubtitleTrack(index = 2, codec = "dvd_subtitle", language = "eng", title = "English"),
        )

        val selected = resolveAutoSubtitle(
            candidates = catalogAutoSubtitleCandidates(tracks),
            context = AutoSubtitleContext(preferredLanguage = "en", mode = "always"),
        ).selectedCandidate()

        assertEquals(0, selected?.selectionIndex)
    }

    @Test
    fun aServerBurnInOnlyEmbeddedPgsRowLosesToAnExternalTextRow() {
        // The inventory's own delivery wins over the codec rule.
        val rows = listOf(
            PlayerSubtitleInfo(index = 0, language = "eng", codec = "srt", url = "/s/0.vtt", catalogSource = "external", serverDelivery = SUBTITLE_DELIVERY_SIDECAR),
            PlayerSubtitleInfo(index = 1, language = "eng", codec = "pgs", url = "", catalogSource = "embedded", serverDelivery = SUBTITLE_DELIVERY_BURN_IN_ONLY),
        )

        val selected = resolveAutoSubtitle(
            candidates = inventoryAutoSubtitleCandidates(rows),
            context = AutoSubtitleContext(preferredLanguage = "en", mode = "always"),
        ).selectedCandidate()

        assertEquals(0, selected?.selectionIndex)
    }

    @Test
    fun aFullExternalTrackBeatsAForcedEmbeddedOne() {
        val tracks = listOf(
            SubtitleTrack(index = 0, codec = "srt", language = "eng", external = true),
            SubtitleTrack(index = 2, codec = "subrip", language = "eng", title = "Forced", forced = true),
        )

        val selected = resolveAutoSubtitle(
            candidates = catalogAutoSubtitleCandidates(tracks),
            context = AutoSubtitleContext(preferredLanguage = "en", mode = "always", showForced = true),
        ).selectedCandidate()

        assertEquals(0, selected?.selectionIndex)
    }

    @Test
    fun anExternalTrackBeatsADownloadedOne() {
        val rows = listOf(
            PlayerSubtitleInfo(index = 1, language = "eng", codec = "srt", url = "/s/1.vtt", catalogSource = "downloaded", serverDelivery = SUBTITLE_DELIVERY_SIDECAR),
            PlayerSubtitleInfo(index = 0, language = "eng", codec = "srt", url = "/s/0.vtt", catalogSource = "external", serverDelivery = SUBTITLE_DELIVERY_SIDECAR),
        )

        val selected = resolveAutoSubtitle(
            candidates = inventoryAutoSubtitleCandidates(rows),
            context = AutoSubtitleContext(preferredLanguage = "en", mode = "always"),
        ).selectedCandidate()

        assertEquals(0, selected?.selectionIndex)
    }

    @Test
    fun aBurnInTrackStillWinsWhenItIsTheOnlyMatch() {
        val tracks = listOf(
            SubtitleTrack(index = 0, codec = "srt", language = "fre", external = true),
            SubtitleTrack(index = 2, codec = "dvd_subtitle", language = "eng"),
        )

        val selected = resolveAutoSubtitle(
            candidates = catalogAutoSubtitleCandidates(tracks),
            context = AutoSubtitleContext(preferredLanguage = "en", mode = "always"),
        ).selectedCandidate()

        assertEquals(1, selected?.selectionIndex)
    }

    @Test
    fun theForcedTrackForMatchingAudioPrefersTheEmbeddedOne() {
        val tracks = listOf(
            SubtitleTrack(index = 0, codec = "srt", language = "eng", title = "Forced", forced = true, external = true),
            SubtitleTrack(index = 2, codec = "subrip", language = "eng", title = "Forced", forced = true),
        )

        val selected = resolveAutoSubtitle(
            candidates = catalogAutoSubtitleCandidates(tracks),
            context = AutoSubtitleContext(preferredLanguage = "en", mode = "auto", showForced = true, audioLanguage = "eng"),
        ).selectedCandidate()

        assertEquals(1, selected?.selectionIndex)
    }

    // --- ported detail-preview cases -------------------------------------

    @Test
    fun resolvesThePreferredLanguageWhenAudioIsAnother() {
        val ordinal = autoOrdinal(
            tracks = listOf(track(lang = "eng"), track(lang = "fre")),
            context = AutoSubtitleContext(preferredLanguage = "fr", mode = "auto", audioLanguage = "eng"),
        )
        assertEquals(1, ordinal)
    }

    @Test
    fun resolvesToNothingWhenAudioAlreadyMatchesThePreferredLanguage() {
        assertNull(
            autoOrdinal(
                tracks = listOf(track(lang = "eng")),
                context = AutoSubtitleContext(preferredLanguage = "en", mode = "auto", audioLanguage = "eng"),
            ),
        )
    }

    @Test
    fun resolvesTheForcedTrackWhenAudioMatchesAndForcedSubsAreOn() {
        val ordinal = autoOrdinal(
            tracks = listOf(track(lang = "eng"), track(lang = "eng", forced = true)),
            context = AutoSubtitleContext(
                preferredLanguage = "en",
                mode = "auto",
                showForced = true,
                audioLanguage = "eng",
            ),
        )
        assertEquals(1, ordinal)
    }

    @Test
    fun modeOffResolvesToNothing() {
        assertNull(
            autoOrdinal(
                tracks = listOf(track(lang = "eng")),
                context = AutoSubtitleContext(preferredLanguage = "en", mode = "off"),
            ),
        )
    }

    @Test
    fun modeOffWithForcedOnShowsTheForcedTrackInTheAudioLanguage() {
        val tracks = listOf(
            AutoSubtitleCandidate(selectionIndex = 0, language = "eng", title = "English"),
            AutoSubtitleCandidate(selectionIndex = 1, language = "eng", title = "English Forced", forced = true),
            AutoSubtitleCandidate(selectionIndex = 2, language = "ger", title = "Deutsch (erzwungen)", forced = true),
        )
        fun resolve(audio: String?, forced: Boolean) = resolveAutoSubtitle(
            tracks,
            AutoSubtitleContext(preferredLanguage = "en", mode = "off", showForced = forced, audioLanguage = audio),
        )
        assertEquals(1, resolve("en", forced = true).selectedCandidate()?.selectionIndex)
        assertEquals(2, resolve("de", forced = true).selectedCandidate()?.selectionIndex)
        // No forced track in the audio's language, forced off, or unknown audio: nothing.
        assertEquals(AutoSubtitleResolution.Disable, resolve("fr", forced = true))
        assertEquals(AutoSubtitleResolution.Disable, resolve("en", forced = false))
        assertEquals(AutoSubtitleResolution.Disable, resolve(null, forced = true))
    }

    @Test
    fun anEmptyPreferredLanguageMeansNoSubtitles() {
        assertNull(
            autoOrdinal(
                tracks = listOf(track(lang = "eng")),
                context = AutoSubtitleContext(preferredLanguage = "", mode = "auto"),
            ),
        )
    }

    @Test
    fun noPreferenceUnderPlainAutoResolvesToNothing() {
        assertNull(
            autoOrdinal(
                tracks = listOf(track(lang = "eng")),
                context = AutoSubtitleContext(preferredLanguage = null, mode = "auto"),
            ),
        )
    }

    @Test
    fun alwaysWithNoPreferencePrefersFullDialogueOverForced() {
        val ordinal = autoOrdinal(
            tracks = listOf(track(lang = "fre", forced = true), track(lang = "fre")),
            context = AutoSubtitleContext(preferredLanguage = null, mode = "always"),
        )
        assertEquals(1, ordinal)
    }

    @Test
    fun fullDialogueBeatsSdh() {
        val ordinal = autoOrdinal(
            tracks = listOf(track(lang = "eng", title = "English SDH"), track(lang = "eng")),
            context = AutoSubtitleContext(preferredLanguage = "en", mode = "auto", audioLanguage = "jpn"),
        )
        assertEquals(1, ordinal)
    }

    @Test
    fun dvbBitmapIsSkippedForATextTrack() {
        val ordinal = autoOrdinal(
            tracks = listOf(
                track(lang = "fre", codec = "dvb_subtitle"),
                track(lang = "fre", codec = "subrip"),
            ),
            context = AutoSubtitleContext(preferredLanguage = "fr", mode = "auto", audioLanguage = "eng"),
        )
        assertEquals(1, ordinal)
    }

    @Test
    fun vobsubBitmapIsSkippedForATextTrack() {
        val ordinal = autoOrdinal(
            tracks = listOf(
                track(lang = "eng", codec = "vobsub"),
                track(lang = "eng", codec = "srt"),
            ),
            context = AutoSubtitleContext(preferredLanguage = "en", mode = "auto", audioLanguage = "jpn"),
        )
        assertEquals(1, ordinal)
    }

    @Test
    fun aHindiCodeInTheTitleIsNotHearingImpaired() {
        val ordinal = autoOrdinal(
            tracks = listOf(track(lang = "eng", title = "EN - HI"), track(lang = "eng")),
            context = AutoSubtitleContext(preferredLanguage = "en", mode = "auto", audioLanguage = "jpn"),
        )
        assertEquals(0, ordinal)
    }

    @Test
    fun anEmptyInventoryResolvesToNothing() {
        assertEquals(
            AutoSubtitleResolution.NoChange,
            resolveAutoSubtitle(
                candidates = emptyList(),
                context = AutoSubtitleContext(preferredLanguage = "en", mode = "always"),
            ),
        )
    }

    @Test
    fun theLanguageTableFoldsIso639BibliographicCodes() {
        assertEquals("en", autoSubtitleLanguageKey("eng"))
        assertEquals("fr", autoSubtitleLanguageKey("fra"))
        assertEquals("fr", autoSubtitleLanguageKey("fre"))
        assertEquals("pt", autoSubtitleLanguageKey("pt-BR"))
        assertEquals("it", autoSubtitleLanguageKey("ita"))
        assertEquals("pt", autoSubtitleLanguageKey("por"))
        assertEquals("ru", autoSubtitleLanguageKey("rus"))
        assertNull(autoSubtitleLanguageKey("und"))
        assertNull(autoSubtitleLanguageKey(" "))
    }

    @Test
    fun sharedCrossClientSubtitleConformanceSuite() {
        // Mirrors contracts/playback/subtitle-selection-conformance.json in silo-server.
        fun candidate(
            index: Int,
            language: String,
            codec: String = "srt",
            source: AutoSubtitleSource = AutoSubtitleSource.EMBEDDED,
            title: String? = null,
            forced: Boolean = false,
            hearingImpaired: Boolean = false,
            burnIn: Boolean? = false,
            unplayable: Boolean = false,
        ) = AutoSubtitleCandidate(
            selectionIndex = index,
            language = language,
            codec = codec,
            title = title,
            forced = forced,
            hearingImpaired = hearingImpaired,
            source = source,
            needsBurnIn = burnIn,
            label = title,
            unplayable = unplayable,
        )

        val sdhSignature = SubtitleTrackSignature(
            source = "embedded",
            language = "en",
            codec = "srt",
            label = "English (SDH)",
            forced = false,
            hearingImpaired = true,
        )

        // 1. off_without_forced_disables
        assertNull(
            resolveAutoSubtitle(
                listOf(
                    candidate(0, "en", forced = true),
                    candidate(1, "en"),
                ),
                AutoSubtitleContext(preferredLanguage = "en", mode = "off", showForced = false, audioLanguage = "en"),
            ).selectedCandidate()?.selectionIndex,
        )
        // 2. off_with_show_forced_selects_forced_matching_audio
        assertEquals(
            2,
            resolveAutoSubtitle(
                listOf(
                    candidate(0, "fr", forced = true),
                    candidate(1, "en"),
                    candidate(2, "en", forced = true),
                ),
                AutoSubtitleContext(preferredLanguage = "fr", mode = "off", showForced = true, audioLanguage = "en"),
            ).selectedCandidate()?.selectionIndex,
        )
        // 3. off_with_show_forced_and_unknown_audio_disables
        assertNull(
            resolveAutoSubtitle(
                listOf(candidate(0, "en", forced = true)),
                AutoSubtitleContext(preferredLanguage = "en", mode = "off", showForced = true, audioLanguage = "und"),
            ).selectedCandidate()?.selectionIndex,
        )
        // 4. auto_same_language_without_forced_disables
        assertNull(
            resolveAutoSubtitle(
                listOf(candidate(0, "en"), candidate(1, "en", forced = true)),
                AutoSubtitleContext(preferredLanguage = "en", mode = "auto", showForced = false, audioLanguage = "en"),
            ).selectedCandidate()?.selectionIndex,
        )
        // 5. auto_same_language_with_show_forced_selects_forced_not_full
        assertEquals(
            1,
            resolveAutoSubtitle(
                listOf(candidate(0, "en"), candidate(1, "en", forced = true)),
                AutoSubtitleContext(preferredLanguage = "en", mode = "auto", showForced = true, audioLanguage = "en"),
            ).selectedCandidate()?.selectionIndex,
        )
        // 6. auto_foreign_audio_selects_full_over_forced_and_sdh
        assertEquals(
            3,
            resolveAutoSubtitle(
                listOf(
                    candidate(0, "en", forced = true),
                    candidate(1, "en", hearingImpaired = true),
                    candidate(2, "en", source = AutoSubtitleSource.EXTERNAL),
                    candidate(3, "en", source = AutoSubtitleSource.EMBEDDED),
                ),
                AutoSubtitleContext(preferredLanguage = "en", mode = "auto", showForced = true, audioLanguage = "ja"),
            ).selectedCandidate()?.selectionIndex,
        )
        // 7. auto_prefers_non_burn_in_over_burn_in
        assertEquals(
            1,
            resolveAutoSubtitle(
                listOf(
                    candidate(0, "en", codec = "dvd_subtitle", source = AutoSubtitleSource.EMBEDDED, burnIn = true),
                    candidate(1, "en", codec = "srt", source = AutoSubtitleSource.EXTERNAL, burnIn = false),
                ),
                AutoSubtitleContext(preferredLanguage = "en", mode = "auto", showForced = false, audioLanguage = "ja"),
            ).selectedCandidate()?.selectionIndex,
        )
        // 8. auto_empty_preferred_language_disables
        assertNull(
            resolveAutoSubtitle(
                listOf(candidate(0, "en", forced = true), candidate(1, "en")),
                AutoSubtitleContext(preferredLanguage = "", mode = "auto", showForced = true, audioLanguage = "ja"),
            ).selectedCandidate()?.selectionIndex,
        )
        // 9. always_with_show_forced_still_selects_full_dialogue
        assertEquals(
            1,
            resolveAutoSubtitle(
                listOf(candidate(0, "en", forced = true), candidate(1, "en")),
                AutoSubtitleContext(preferredLanguage = "en", mode = "always", showForced = true, audioLanguage = "en"),
            ).selectedCandidate()?.selectionIndex,
        )
        // 10. always_exact_track_signature_wins_even_for_forced_or_sdh
        assertEquals(
            1,
            resolveAutoSubtitle(
                listOf(
                    candidate(0, "en", title = "English"),
                    candidate(1, "en", title = "English (SDH)", hearingImpaired = true),
                ),
                AutoSubtitleContext(
                    preferredLanguage = "en",
                    mode = "always",
                    showForced = false,
                    audioLanguage = "en",
                    trackSignature = sdhSignature,
                ),
            ).selectedCandidate()?.selectionIndex,
        )
        // 11. auto_exact_track_signature_wins_over_same_language_suppression
        assertEquals(
            1,
            resolveAutoSubtitle(
                listOf(
                    candidate(0, "en", title = "English"),
                    candidate(1, "en", title = "English (SDH)", hearingImpaired = true),
                ),
                AutoSubtitleContext(
                    preferredLanguage = "en",
                    mode = "auto",
                    showForced = false,
                    audioLanguage = "en",
                    trackSignature = sdhSignature,
                ),
            ).selectedCandidate()?.selectionIndex,
        )
        // 12. source_priority_embedded_beats_external_beats_downloaded
        assertEquals(
            2,
            resolveAutoSubtitle(
                listOf(
                    candidate(0, "en", source = AutoSubtitleSource.DOWNLOADED),
                    candidate(1, "en", source = AutoSubtitleSource.EXTERNAL),
                    candidate(2, "en", source = AutoSubtitleSource.EMBEDDED),
                ),
                AutoSubtitleContext(preferredLanguage = "en", mode = "always", showForced = false, audioLanguage = "ja"),
            ).selectedCandidate()?.selectionIndex,
        )
        // 13. unplayable_tracks_are_never_selected
        assertEquals(
            1,
            resolveAutoSubtitle(
                listOf(
                    candidate(0, "en", codec = "arib_caption", source = AutoSubtitleSource.EMBEDDED, unplayable = true),
                    candidate(1, "en", codec = "srt", source = AutoSubtitleSource.EXTERNAL),
                ),
                AutoSubtitleContext(preferredLanguage = "en", mode = "always", showForced = false, audioLanguage = "ja"),
            ).selectedCandidate()?.selectionIndex,
        )
    }

    // ------------------------------------------------------------------

    /** Catalog ordinal of the resolved track — no externals, so ordinal == combined. */
    private fun autoOrdinal(
        tracks: List<SubtitleTrack>,
        context: AutoSubtitleContext,
    ): Int? = resolveAutoSubtitle(catalogAutoSubtitleCandidates(tracks), context)
        .selectedCandidate()
        ?.selectionIndex

    private fun track(
        lang: String? = null,
        // A text codec: an embedded track without one is unplayable.
        codec: String? = "subrip",
        title: String? = null,
        forced: Boolean = false,
        external: Boolean = false,
    ) = SubtitleTrack(
        index = 0,
        codec = codec,
        language = lang,
        title = title,
        forced = forced,
        external = external,
    )
}
