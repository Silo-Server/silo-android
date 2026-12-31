package org.siloserver.silo.model.playback

import org.siloserver.silo.model.catalog.SubtitleTrack
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * The single auto-subtitle resolver, pinned to the TV detail row's semantics —
 * the behaviour the viewer sees and that QA signed off, plus the Shield
 * regression that motivated the extraction.
 */
class AutoSubtitleResolverTest {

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
    fun aHindiCodeInTheTitleIsNotHearingImpaired() {
        val ordinal = autoOrdinal(
            tracks = listOf(track(lang = "eng", title = "EN - HI"), track(lang = "eng")),
            context = AutoSubtitleContext(preferredLanguage = "en", mode = "auto", audioLanguage = "jpn"),
        )
        assertEquals(0, ordinal)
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
    fun noForcedTrackStartsWhenTheAudioLanguageIsUnknown() {
        for (audioLanguage in listOf(null, "und")) {
            assertNull(
                resolveAutoSubtitle(
                    catalogAutoSubtitleCandidates(listOf(track(lang = "eng").copy(forced = true), track(lang = "und").copy(forced = true))),
                    AutoSubtitleContext(preferredLanguage = "es", mode = "auto", showForced = true, audioLanguage = audioLanguage),
                ).selectedCandidate(),
            )
        }
    }

    @Test
    fun withoutAPreferredLanguageOnlyTheForcedTrackForTheAudioStarts() {
        val tracks = listOf(
            track(lang = "por", title = "Default").copy(isDefault = true),
            track(lang = "eng", title = "English"),
            track(lang = "eng", title = "English forced").copy(forced = true),
            track(lang = "kor", title = "Korean forced").copy(forced = true),
        )
        // Never set, and set to none.
        val withoutLanguage = listOf("auto", "always").flatMap { listOf(it to null, it to "") }
        for ((mode, language) in withoutLanguage) {
            fun resolve(audio: String?, showForced: Boolean = true, signature: SubtitleTrackSignature? = null) = resolveAutoSubtitle(
                catalogAutoSubtitleCandidates(tracks),
                AutoSubtitleContext(preferredLanguage = language, mode = mode, showForced = showForced, audioLanguage = audio, trackSignature = signature),
            )

            assertEquals("Korean forced", resolve(audio = "ko").selectedCandidate()?.title, "$mode, $language")
            // Disable, not NoChange: a track that is already on has to go off.
            assertEquals(AutoSubtitleResolution.Disable, resolve(audio = "ko", showForced = false), "$mode, $language")
            assertEquals(AutoSubtitleResolution.Disable, resolve(audio = "ja"), "$mode, $language")
            assertEquals(AutoSubtitleResolution.Disable, resolve(audio = "und"), "$mode, $language")
            assertEquals(AutoSubtitleResolution.Disable, resolve(audio = null), "$mode, $language")
            // A track picked for the series still wins.
            assertEquals("English", resolve(audio = "ko", signature = tracks[1].subtitleTrackSignature()).selectedCandidate()?.title, "$mode, $language")
        }
    }

    /** Catalog ordinal of the resolved track — no externals, so ordinal == combined. */
    private fun autoOrdinal(
        tracks: List<SubtitleTrack>,
        context: AutoSubtitleContext,
    ): Int? = resolveAutoSubtitle(catalogAutoSubtitleCandidates(tracks), context)
        .selectedCandidate()
        ?.selectionIndex

    private fun track(lang: String, title: String? = null) = SubtitleTrack(
        index = 0,
        // A text codec: an embedded track without one is unplayable.
        codec = "subrip",
        language = lang,
        title = title,
    )

    @Test
    fun theWantedRegionalVariantWinsWithinItsTrackClass() {
        fun pick(wanted: String, vararg tracks: SubtitleTrack): String? = resolveAutoSubtitle(
            catalogAutoSubtitleCandidates(tracks.toList()),
            AutoSubtitleContext(preferredLanguage = wanted, mode = "always"),
        ).selectedCandidate()?.let { "${it.language}${if (it.forced) " forced" else ""}" }

        val european = SubtitleTrack(index = 2, codec = "subrip", language = "pt-PT")
        val brazilian = SubtitleTrack(index = 0, codec = "srt", language = "por-BR", external = true)
        // Listed first and embedded, the other variant still loses.
        assertEquals("por-BR", pick("pt-BR", european, brazilian))
        assertEquals("pt-PT", pick("pt-PT", european, brazilian))
        // Any variant beats no subtitles, and full dialogue beats the right variant's forced track.
        assertEquals("pt-PT", pick("pt-BR", european))
        assertEquals("pt-PT", pick("pt-BR", european, brazilian.copy(forced = true)))
        // Files name Chinese by region, the pickers by script.
        val simplified = SubtitleTrack(index = 2, codec = "subrip", language = "zh-CN")
        val traditional = SubtitleTrack(index = 3, codec = "subrip", language = "zh-TW")
        assertEquals("zh-TW", pick("zh-Hant", simplified, traditional))
        assertEquals("zh-CN", pick("zh-Hans", traditional, simplified))
    }
}
