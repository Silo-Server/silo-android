package org.siloserver.silo.android.ui.screens.detail

import org.siloserver.silo.model.book.stateId
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import org.siloserver.silo.model.book.BookFormats
import org.siloserver.silo.domain.MediaActionsCoordinator
import org.siloserver.silo.viewmodel.WatchedChanges
import org.siloserver.silo.model.book.withFinished
import org.siloserver.silo.model.book.withUserData
import org.siloserver.silo.model.book.withReadProgress
import org.siloserver.silo.model.book.withEdition
import org.siloserver.silo.model.book.isBook
import org.siloserver.silo.model.book.edition
import org.siloserver.silo.model.book.asEdition
import org.siloserver.silo.model.book.BookEdition
import android.util.Log
import org.siloserver.silo.repository.port.EbookPlace
import org.siloserver.silo.repository.port.MembershipPort
import org.siloserver.silo.repository.withMembership
import org.siloserver.silo.model.catalog.withoutNotInterested
import org.siloserver.silo.playback.hasResumePoint
import org.siloserver.silo.playback.selectDetailPlaybackVersion
import org.siloserver.silo.common.R as CommonR
import org.siloserver.silo.common.i18n.UiText
import org.siloserver.silo.common.i18n.uiText
import org.siloserver.silo.common.i18n.errorText
import kotlinx.coroutines.flow.stateIn

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import org.siloserver.silo.android.ui.screens.downloads.downloadItemDisplayStatus
import org.siloserver.silo.common.downloads.DownloadEnqueuer
import org.siloserver.silo.common.downloads.DownloadMetadataStore
import org.siloserver.silo.model.catalog.withEpisodeDescription
import org.siloserver.silo.model.catalog.withTranslatedDescription
import org.siloserver.silo.model.catalog.EpisodeListItem
import org.siloserver.silo.model.catalog.EpisodeRange
import org.siloserver.silo.model.catalog.FileVersion
import org.siloserver.silo.model.catalog.ItemDetail
import org.siloserver.silo.model.catalog.LeafItemUserData
import org.siloserver.silo.model.catalog.Season
import org.siloserver.silo.model.catalog.SeasonPicker
import org.siloserver.silo.model.catalog.SeasonUserData
import org.siloserver.silo.model.catalog.initialSeasonDisplayPlan
import org.siloserver.silo.model.catalog.sortedForDisplay
import org.siloserver.silo.model.download.DownloadCapability
import org.siloserver.silo.model.download.DownloadRecord
import org.siloserver.silo.model.download.DownloadStatus
import org.siloserver.silo.model.download.statusEnum
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.network.isAccessRefusal
import org.siloserver.silo.model.catalog.isAudiobookItemType
import org.siloserver.silo.model.catalog.isBookLikeItemType
import org.siloserver.silo.metadata.DescriptionTranslationController
import org.siloserver.silo.metadata.DescriptionTranslationPhase
import org.siloserver.silo.model.catalog.pendingEpisodeTranslationLanguage
import org.siloserver.silo.repository.CatalogRepository
import org.siloserver.silo.repository.MetadataAiRepository
import org.siloserver.silo.repository.DownloadsRepository
import org.siloserver.silo.repository.EbookReaderRepository
import org.siloserver.silo.repository.PersonalDataRepository
import org.siloserver.silo.repository.RecommendationRepository
import org.siloserver.silo.repository.TitleRatings
import org.siloserver.silo.viewmodel.applyLocalPlaybackProgress
import org.siloserver.silo.model.download.DownloadQuality
import org.siloserver.silo.model.playback.withPendingSeriesSubtitleChoice
import org.siloserver.silo.model.playback.withPendingSeriesAudioChoice
import org.siloserver.silo.model.profile.Profile
import org.siloserver.silo.playback.SUBTITLE_OFF_FINGERPRINT
import org.siloserver.silo.playback.audioTrackFingerprint
import org.siloserver.silo.playback.resolveAudioTrackOrdinal
import org.siloserver.silo.playback.resolveCatalogSubtitlePreferenceOrdinal
import org.siloserver.silo.playback.resolveSubtitleTrackOrdinal
import org.siloserver.silo.playback.subtitleTrackFingerprint
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.siloserver.silo.viewmodel.DetailSeeds

private const val MISSING_SERIES_ERROR = "missing_series"
private const val EDITION_GONE_ERROR = "edition_gone"

/** The route argument that names a book's edition, and where the picked one survives the process. */
private const val BOOK_EDITION_KEY = "edition"
private const val TAG = "ItemDetailViewModel"

/** Waits between attempts to learn what the viewer may download, about two minutes in all. */
private val DOWNLOAD_RIGHTS_RETRY_MS = longArrayOf(2_000, 5_000, 15_000, 30_000, 60_000)

/**
 * UI state for the item detail screen.
 */
data class ItemDetailUiState(
    val isLoading: Boolean = true,
    val detail: ItemDetail? = null,
    /**
     * [detail] is the card the page was opened from ([DetailSeeds]), not a
     * fetched detail. The page draws it, but actions that need the full
     * detail (play, download, watched, remote playback) wait for the fetch.
     */
    val isProvisional: Boolean = false,
    val trailerFetch: TrailerFetchState = TrailerFetchState.Hidden,
    val similarItems: List<org.siloserver.silo.model.catalog.BrowseItem> = emptyList(),
    /** The box set this movie belongs to, for the box set row after the extras; null for none. */
    val boxSet: org.siloserver.silo.model.catalog.CatalogBoxSetDetail? = null,
    /** The collections row of a movie or series page; null for none. */
    val collectionsRow: org.siloserver.silo.viewmodel.ItemCollectionsRow? = null,
    val seasons: List<Season> = emptyList(),
    val selectedSeasonNumber: Int = 1,
    val episodes: List<EpisodeListItem> = emptyList(),
    /** Episode selected inside a series page. Its full detail powers the hero play target and selectors. */
    val selectedEpisodeContentId: String? = null,
    /**
     * Set when a series opened for one of its episodes cannot load (refused,
     * missing, or offline with nothing cached). The page shows that episode's
     * own detail instead, as the episode-to-series redirect keeps the episode
     * when its parent cannot open.
     */
    val episodeFallbackContentId: String? = null,
    val selectedEpisodeDetail: ItemDetail? = null,
    /**
     * Series choices picked on this page, by series key. The selectors'
     * Auto previews lay them over the server's effective fields, which keep
     * describing the older choice until the page reloads.
     */
    val pickedSeriesSubtitleChoices: Map<String, org.siloserver.silo.model.playback.PendingSeriesSubtitleChoice> = emptyMap(),
    val pickedSeriesAudioChoices: Map<String, org.siloserver.silo.model.playback.PendingSeriesAudioChoice> = emptyMap(),
    /**
     * The effective fields each pick was laid over: a pick stops applying
     * once a refreshed detail answers differently (the server then holds it,
     * or a newer choice made elsewhere).
     */
    val pickedSubtitleBaselines: Map<String, org.siloserver.silo.model.playback.PickedSubtitleBaseline> = emptyMap(),
    val pickedAudioBaselines: Map<String, org.siloserver.silo.model.playback.PickedAudioBaseline> = emptyMap(),
    val isLoadingSelectedEpisodeDetail: Boolean = false,
    /** Parent-series portrait art used when an episode's own artwork is a wide still. */
    val episodeSeriesPosterUrl: String? = null,
    /** Parent series title on a standalone episode page, for download grouping. */
    val episodeSeriesTitle: String? = null,
    val episodeSeriesPosterThumbhash: String? = null,
    /** The parent-series poster lookup has finished, with or without a poster. */
    val episodeSeriesPosterResolved: Boolean = false,
    /**
     * Route-scoped episode lists keyed by season. Unlike the repository's
     * durable network-fallback cache, this map is UI-first: once a season has
     * loaded, chip taps and pager swipes can reuse it without another request.
     */
    val episodesBySeason: Map<Int, List<EpisodeListItem>> = emptyMap(),
    val isLoadingEpisodes: Boolean = false,
    /** The season list has no answer yet, so the page can't say it has no episodes. */
    val isLoadingSeasons: Boolean = false,
    val seasonsLoadFailed: Boolean = false,
    /** The season whose last episode read failed; a failed switch has already returned to the one before. */
    val failedEpisodeSeasonNumber: Int? = null,
    /** First-file ids of EVERY episode across ALL seasons (loaded once for the
     *  series-level downloaded roll-up — the per-season `episodes` only covers
     *  the selected season). Empty until the background load completes. */
    val allEpisodeFileIds: List<Int> = emptyList(),
    /** True only when EVERY season's episodes loaded successfully — the series
     *  hero may show ✓ only then (a failed season would shrink the denominator
     *  and falsely complete the roll-up). */
    val allEpisodeIdsComplete: Boolean = false,
    val isFavorite: Boolean = false,
    val isInWatchlist: Boolean = false,
    /** The profile's own rating, 1 to 10; null when unrated. */
    val userRating: Int? = null,
    /** The server hasn't accepted [userRating] yet. */
    val isSavingRating: Boolean = false,
    /** Why the last rating change was not saved, until the page has shown it. */
    val ratingFailure: TitleRatings.Failure? = null,
    val error: UiText? = null,
    val selectedVersionIndex: Int = 0,
    val selectedAudioIndex: Int = 0,
    val selectedSubtitleIndex: Int = -1,
    val hasExplicitVersionSelection: Boolean = false,
    /** The edition the viewer picked (a `PlaybackEdition.id`); null opens on the last-played one. */
    val selectedEditionId: String? = null,
    val hasExplicitAudioSelection: Boolean = false,
    val hasExplicitSubtitleSelection: Boolean = false,
    val subtitleSource: DetailSubtitleSource = DetailSubtitleSource.Picked,
    /** The profile's subtitle language, listed first in the Subtitles picker; null when it has none. */
    val preferredSubtitleLanguage: String? = null,
    /** Server converts Kindle (mobi/azw/azw3) to EPUB, so they read in-app. */
    val kindleConversionAvailable: Boolean = false,
    /** On a book's page, the edition someone picked or the page was opened for; null shows the one its button opens. */
    val selectedBookEditionId: String? = null,
) {
    /**
     * The subtitle picked on this page (-1 is Off), which is all Play sends on
     * this phone. A restored one is only shown: the player reads the same
     * memory itself, checked against the server's newest answer.
     */
    val pickedSubtitleIndex: Int?
        get() = selectedSubtitleIndex.takeIf {
            hasExplicitSubtitleSelection && subtitleSource == DetailSubtitleSource.Picked
        }

    /**
     * The subtitle a cast sends, which also pins the file. An earlier pick goes
     * along, because a TV can't read this phone's memory. One the player saved
     * is only shown.
     */
    val castSubtitleIndex: Int?
        get() = selectedSubtitleIndex.takeIf {
            hasExplicitSubtitleSelection && subtitleSource != DetailSubtitleSource.SavedByPlayer
        }

    /** What to say above the episode rail when its seasons or episodes could not be read. */
    val seriesLoadError: UiText?
        get() = when {
            seasonsLoadFailed -> UiText.Res(CommonR.string.detail_error_loadSeasons)
            failedEpisodeSeasonNumber != null -> UiText.Res(CommonR.string.detail_error_loadEpisodes)
            else -> null
        }

    // A season refresh can replace progress without replacing the loaded detail.
    // Episodes sharing a file also share the first episode's watch state.
    internal fun displayUserData(item: ItemDetail): LeafItemUserData? {
        if (item.contentId == selectedEpisodeContentId) {
            EpisodeRange.rowFor(episodes, item.contentId)?.let { return it.userData }
        }
        return item.userData
    }
}

/** Where the subtitle a title page shows as chosen came from. */
enum class DetailSubtitleSource {
    /** Picked on this page since it opened. */
    Picked,

    /** Picked on a title page earlier and restored from this phone's memory. */
    PickedEarlier,

    /** Saved by this phone's player and restored from its memory. */
    SavedByPlayer,
}

internal class EpisodeRollupAccumulator(
    val seriesId: String,
    private val seasonNumbers: Set<Int>,
) {
    private val completedSeasonNumbers = linkedSetOf<Int>()
    private val accumulatedFileIds = linkedSetOf<Int>()

    val fileIds: List<Int>
        get() = accumulatedFileIds.toList()

    val isComplete: Boolean
        get() = completedSeasonNumbers.containsAll(seasonNumbers)

    fun matches(seriesId: String, seasonNumbers: Set<Int>): Boolean =
        this.seriesId == seriesId && this.seasonNumbers == seasonNumbers

    fun recordSeason(seasonNumber: Int, episodes: List<EpisodeListItem>) {
        episodes.forEach { episode ->
            episode.files.firstOrNull()?.fileId?.let(accumulatedFileIds::add)
        }
        completedSeasonNumbers += seasonNumber
    }

    fun remainingSeasons(seasons: List<Season>): List<Season> =
        seasons.filterNot { it.seasonNumber in completedSeasonNumbers }
}

/**
 * ViewModel for the item detail screen.
 *
 * Fetches item metadata, user state (favorite/watchlist), and for series,
 * also fetches seasons and episodes. Supports toggling favorite and watchlist.
 */
class ItemDetailViewModel(
    private val catalogRepository: CatalogRepository,
    private val personalDataRepository: PersonalDataRepository,
    private val downloadsRepository: DownloadsRepository,
    private val downloadEnqueuer: DownloadEnqueuer,
    private val ebookReaderRepository: EbookReaderRepository,
    private val recommendationRepository: RecommendationRepository,
    private val metadataAiRepository: MetadataAiRepository,
    savedStateHandle: SavedStateHandle,
    private val userItemState: org.siloserver.silo.repository.port.UserItemStatePort =
        org.siloserver.silo.repository.port.NoOpUserItemStatePort,
    private val ratings: TitleRatings = TitleRatings(personalDataRepository, catalogRepository),
    /** Remembers a manual subtitle choice for the whole series on the server. */
    private val seriesTrackChoiceWriter: org.siloserver.silo.common.settings.SeriesTrackChoiceWriter? = null,
    private val profileSettings: org.siloserver.silo.domain.settings.ProfileSettingsController? = null,
    /** Where the player leaves the episode a series page lands on after playback. */
    private val seriesPlaybackReturns: SeriesPlaybackReturns? = null,
    /** Waits for a closing player's last write to reach the server; false when none was closing. */
    private val awaitPlayerExit: suspend () -> Boolean = { false },
    /** What this device has saved, readable without the server. */
    private val savedDownloads: DownloadMetadataStore? = null,
    private val ebookPlaces: org.siloserver.silo.repository.EbookPlaces =
        org.siloserver.silo.repository.EbookPlaces(userItemState, ebookReaderRepository),
) : ViewModel() {
    /** Access changes this ViewModel has applied, kept while its screen is away. */
    val accessChanges = org.siloserver.silo.network.AccessChangeCursor()

    private var similarGeneration = 0L
    private var similarJob: kotlinx.coroutines.Job? = null
    private var boxSetGeneration = 0L
    private var boxSetJob: Job? = null
    private var collectionsGeneration = 0L
    private var collectionsJob: Job? = null
    private var detailLoadJob: Job? = null
    private var quietDetailJob: Job? = null
    private var notInterestedJob: Job? = null
    private var ebookPlacesJob: Job? = null
    private var subtitleLanguageJob: Job? = null
    /** Whether [quietDetailJob] clears the page on a refusal (an access-change refresh). */
    private var quietDetailShowsRefusal = false
    private val libraryId: Int? = savedStateHandle.get<String>("libraryId")?.toIntOrNull()
    private val contentId: String = savedStateHandle.get<String>("contentId") ?: ""
    private val initialSeasonNumber: Int? =
        savedStateHandle.get<String>("seasonNumber")?.toIntOrNull()
    private val initialEpisodeContentId: String? =
        savedStateHandle.get<String>("episodeContentId")?.takeIf { it.isNotBlank() }
    private val bookEdition = savedStateHandle.getStateFlow<String?>(BOOK_EDITION_KEY, null)
    private val saveBookEdition = { id: String -> savedStateHandle[BOOK_EDITION_KEY] = id }
    private var pendingInitialEpisodeContentId: String? = initialEpisodeContentId
    /** A season to open on its first episode, whatever has been watched in it. */
    private var pendingFirstEpisodeOfSeason: Int? = null
    /** The episode just played, selected again when the season after it cannot load. */
    private var pendingPlayedEpisodeContentId: String? = null

    /** The format of the card a book was opened from; see [openedEdition]. */
    private var cardFormat: String? = null

    // A route that names its episode starts with it selected, so the series
    // hero opens on that episode instead of showing the series overview until
    // the season's episodes arrive. The tapped card ([DetailSeeds]) draws the
    // page on its first frame; the detail request replaces it.
    private val _uiState = MutableStateFlow(
        DetailSeeds.take(contentId).let { seed ->
            cardFormat = seed?.book?.format
            ItemDetailUiState(
                selectedEpisodeContentId = initialEpisodeContentId,
                detail = seed,
                isProvisional = seed != null,
                selectedBookEditionId = bookEdition.value?.takeIf { it.isNotBlank() },
            )
        },
    )

    /**
     * Finished marks on a book's editions that the server has not answered yet.
     * [_uiState] keeps the book as it is without them, so a mark that fails
     * takes back its own edition and nothing else.
     */
    private val editionMarks = WatchedChanges(
        scope = viewModelScope,
        mediaActions = MediaActionsCoordinator(personalDataRepository),
        // The mark also decides whether the book is finished.
        onSettled = { _uiState.value.detail?.let { refreshDetailQuietly(it, fresh = true) } },
        onSaved = { editionId, finished ->
            _uiState.update { it.copy(detail = it.detail?.withEdition(editionId) { edition -> edition.withFinished(finished) }) }
        },
    )

    private fun ItemDetail.withFinishedMarks(marks: Map<String, WatchedChanges.Change>): ItemDetail =
        marks.entries.fold(this) { book, (editionId, mark) ->
            if (!personalDataRepository.isCurrent(mark.intent)) book
            else book.withEdition(editionId) { it.withFinished(mark.watched) }
        }

    /**
     * What favorite, watchlist, rating and Not Interested are kept under: on the
     * page of a book's edition the book, which the edition's own answer names.
     */
    private val ItemDetail?.titleId: String get() = this?.stateId ?: contentId
    private val titleId: String get() = _uiState.value.detail.titleId

    val uiState: StateFlow<ItemDetailUiState> = kotlinx.coroutines.flow.combine(_uiState, personalDataRepository.memberships.actions, editionMarks.pending) { state, actions, marks ->
        var projected = if (marks.isEmpty()) state else state.copy(detail = state.detail?.withFinishedMarks(marks))
        actions.values.filter { it.baseline != null && it.intent.key.itemId == state.detail.titleId && personalDataRepository.memberships.current(it.intent) }.forEach {
            val present = it.baseline!!.present
            projected = when (val kind = it.intent.key.kind) {
                MembershipPort.Kind.FAVORITE -> projected.copy(isFavorite = present)
                MembershipPort.Kind.WATCHLIST -> projected.copy(isInWatchlist = present)
                MembershipPort.Kind.NOT_INTERESTED -> projected.copy(
                    detail = projected.detail?.let { detail ->
                        detail.copy(userState = detail.userState?.withMembership(kind, present))
                    },
                )
            }
        }
        projected
    }.stateIn(viewModelScope, kotlinx.coroutines.flow.SharingStarted.Eagerly, _uiState.value)
    /** A delayed track pick or trailer request must stay with the viewer who opened this detail. */
    private var detailOwner: org.siloserver.silo.network.AuthScopeSnapshot? = null
    private val trailers = TrailerFetchController(viewModelScope, catalogRepository, libraryId, _uiState)

    private var episodeLoadJob: Job? = null
    private var selectedEpisodeLoadJob: Job? = null
    private var allEpisodeFileIdsJob: Job? = null
    private data class EpisodeRollupRequest(
        val seriesId: String,
        val seasons: List<Season>,
        val seedEpisodes: List<EpisodeListItem>,
        val skipSeasonNumber: Int?,
    )
    private var routeActive = true
    private var pendingEpisodeRollup: EpisodeRollupRequest? = null
    private var episodeRollupAccumulator: EpisodeRollupAccumulator? = null
    // The season number the currently-shown episodes actually belong to. A
    // failed season switch reverts the optimistic selection to THIS season —
    // not merely the previously-selected one, which may itself have failed —
    // so the chips and the episode list stay in agreement (TV parity: T15).
    private var loadedSeasonNumber: Int? = null

    /**
     * The selected season is one the library has none of (see [selectSeason]):
     * it has no episodes to read. Decided from the loaded library seasons alone,
     * so every way back to such a season, a failed switch included, counts.
     */
    private fun showsUnavailableSeason(): Boolean = _uiState.value.selectsUnavailableSeason()

    // Also true for a selected season that has left the library (its files removed).
    private fun ItemDetailUiState.selectsUnavailableSeason(): Boolean =
        SeasonPicker.selectsUnavailableSeason(seasons, selectedSeasonNumber)

    // A read finishing for the selected season shows its rows, unless the
    // library no longer has that season: a background read (the download
    // roll-up, a translation) started before its files went must not bring
    // them back.
    private fun ItemDetailUiState.showsEpisodesOf(seasonNumber: Int): Boolean =
        selectedSeasonNumber == seasonNumber && !selectsUnavailableSeason()

    /** The shared records, with what only this device knows of a download: that it
     *  failed, or that the viewer paused it and how much of it is saved. The server
     *  still lists both as running. The screen reads this to derive the Download
     *  control's state. */
    val downloads: StateFlow<List<DownloadRecord>> =
        combine(
            downloadsRepository.records,
            savedDownloads?.failedRecordIdChanges() ?: flowOf(emptyList()),
            savedDownloads?.pausedRecords() ?: flowOf(emptyList()),
        ) { records, failed, paused ->
            records.map { record ->
                val pausedHere = paused.firstOrNull { it.id == record.id }
                when {
                    record.id in failed -> record.copy(status = DownloadStatus.Failed.wire)
                    pausedHere != null && downloadItemDisplayStatus(DownloadStatus.Paused, record.statusEnum()) == DownloadStatus.Paused ->
                        record.copy(status = pausedHere.status, bytesSent = pausedHere.bytesSent, fileSize = pausedHere.fileSize)
                    else -> record
                }
            }
        }.stateIn(viewModelScope, SharingStarted.Eagerly, downloadsRepository.records.value)

    /** Server download capability (issue #20 §3). The screen reads this to gate
     *  which quality presets the picker offers. Null until the first fetch. */
    val downloadCapability: StateFlow<DownloadCapability?> = downloadsRepository.capability

    private var watchedMutationGeneration = 0
    private val episodeWatchedMutationGenerations = mutableMapOf<String, Int>()
    private val seasonWatchedMutationGenerations = mutableMapOf<Int, Int>()
    private var seasonsRefreshGeneration = 0
    // Library season reads under way (see [refreshSeasonsQuietly]), and the
    // settled list of unavailable seasons waiting for them, or for the page's
    // return, to answer.
    private var seasonsRefreshesInFlight = 0
    private var seasonsRefreshJob: Job? = null
    private var pendingUnavailableSeasonNumbers: Set<Int>? = null
    private val failedEpisodeWatchedGenerations = mutableMapOf<String, Int>()
    private val succeededEpisodeWatchedGenerations = mutableMapOf<String, Int>()
    /** Episodes whose watched change has no answer yet. */
    private val pendingEpisodeWatched = mutableSetOf<String>()
    private var failedSeriesWatchedGeneration = -1

    private val descriptionTranslation = DescriptionTranslationController(
        repository = metadataAiRepository,
        delayMs = { kotlinx.coroutines.delay(it) },
    )
    val translationPhase: StateFlow<DescriptionTranslationPhase> = descriptionTranslation.phase

    // A season's translation job also fills its episodes' descriptions. Phone
    // has no season page — the series page lists the selected season's
    // episodes inline — so this page starts that job when an episode row
    // reports a missing description. Its own controller keeps the series
    // overview's single-flight latch independent.
    private val episodeTranslation = DescriptionTranslationController(
        repository = metadataAiRepository,
        delayMs = { kotlinx.coroutines.delay(it) },
    )
    val translatingSeasonContentId: StateFlow<String?> = episodeTranslation.translatingContentId

    /** The phase of the newest episode translation, and the season it is for. */
    val seasonTranslationPhase: StateFlow<org.siloserver.silo.metadata.DescriptionTranslationPhase> = episodeTranslation.phase
    val seasonTranslationContentId: StateFlow<String?> = episodeTranslation.runningContentId

    init {
        // A return from before this page opened is not its own playback.
        seriesPlaybackReturns?.take(contentId)
        viewModelScope.launch {
            _uiState.map { it.detail.titleId }.distinctUntilChanged().collectLatest { title ->
                // The page turned out to be an edition's: what was read by its own ID says nothing about its book.
                if (title != contentId) loadUserState()
                ratings.rating(title).collect { rating ->
                    _uiState.update { it.copy(userRating = rating.score, isSavingRating = rating.isSaving, ratingFailure = rating.failure) }
                }
            }
        }
        viewModelScope.launch {
            var previous = personalDataRepository.memberships.generation.value
            personalDataRepository.memberships.generation.collect { generation ->
                if (generation != previous) {
                    previous = generation
                    _uiState.update { it.copy(isFavorite = false, isInWatchlist = false, detail = it.detail?.withoutNotInterested()) }
                    loadUserState()
                }
            }
        }

        // Refresh once so server-side records are visible when the user
        // lands on the detail screen (e.g., to show 'Downloaded' on a file
        // that was downloaded in a previous app session).
        viewModelScope.launch {
            // What is saved here shows without the server, and stays when the
            // server has already forgotten it.
            val saved = savedDownloads?.let { store ->
                val scope = downloadEnqueuer.captureCancelScope()
                downloadsRepository.seedSaved(scope.serverId, scope.accountId, scope.profileId) {
                    store.listSidecars(scope.serverId, scope.accountId, scope.profileId).map { it.record }
                }
            }.orEmpty()
            downloadsRepository.refresh(keepIdsAbsentFromServer = saved)
        }
    }

    private var downloadRightsJob: Job? = null

    /**
     * Asks what this viewer may download. Until the first answer the page
     * offers no download, so a failed read is asked again a few times: someone
     * who may download would otherwise be left with a dead button.
     */
    private fun refreshDownloadRights(afterAccessChange: Boolean = false) {
        downloadRightsJob?.cancel()
        downloadRightsJob = viewModelScope.launch {
            var result = downloadsRepository.refreshCapability(afterAccessChange)
            for (wait in DOWNLOAD_RIGHTS_RETRY_MS) {
                if (result is ApiResult.Success || downloadCapability.value != null || !routeActive) return@launch
                delay(wait)
                result = downloadsRepository.refreshCapability()
            }
        }
    }

    /**
     * Returns the download record for the given [version]'s fileId, or
     * null when nothing has been requested for that version yet.
     */
    fun downloadRecordFor(version: FileVersion): DownloadRecord? =
        downloads.value.firstOrNull { it.mediaFileId == version.fileId }

    /**
     * Tap action for the download button. Branches on current record state:
     *  - None / failed / cancelled → start a new download
     *  - Queued / downloading → cancel via WorkManager + delete the record
     *  - Completed → no-op (user deletes from the Downloads tab)
     *  - Completed but local file missing → delete stale server row, then start again
     */
    fun onDownloadTapped(
        version: FileVersion,
        displayTitle: String,
        forceRedownloadMissingLocal: Boolean = false,
        downloadQuality: DownloadQuality? = null,
        episode: ItemDetail? = null,
        startOnly: Boolean = false,
    ) {
        val existing = downloadRecordFor(version)
        when (
            detailDownloadTapAction(
                status = existing?.statusEnum(),
                forceRedownloadMissingLocal = forceRedownloadMissingLocal,
            )
        ) {
            DetailDownloadTapAction.Cancel -> {
                // A download may have started while the options sheet or permission prompt was open.
                if (startOnly) return
                existing?.let { cancelDownload(it) }
            }
            DetailDownloadTapAction.Ignore -> Unit  // Manage via Downloads tab.
            DetailDownloadTapAction.ReplaceAndStart -> viewModelScope.launch {
                val staleRecord = existing
                if (staleRecord == null || downloadsRepository.delete(staleRecord.id) is ApiResult.Success) {
                    startDownload(version, displayTitle, downloadQuality, episode)
                }
            }
            DetailDownloadTapAction.Start -> viewModelScope.launch {
                startDownload(version, displayTitle, downloadQuality, episode)
            }
        }
    }

    /**
     * Stops [record]'s transfer and drops what it saved, offline too, unless it
     * finished while the viewer was asked.
     */
    fun cancelDownload(record: DownloadRecord) {
        val current = downloads.value.firstOrNull { it.id == record.id } ?: return
        if (detailDownloadTapAction(current.statusEnum(), forceRedownloadMissingLocal = false) != DetailDownloadTapAction.Cancel) return
        deleteDownload(record)
    }

    /** Stops [record]'s transfer and keeps what it saved. */
    fun pauseDownload(record: DownloadRecord) {
        val scope = downloadEnqueuer.captureCancelScope()
        viewModelScope.launch {
            val result = downloadEnqueuer.pause(record.id, record.mediaFileId, scope)
            if (result !is ApiResult.Success) reportDownloadStart(result)
        }
    }

    /** Continues a paused download from what it saved. */
    fun resumeDownload(record: DownloadRecord) {
        val scope = downloadEnqueuer.captureCancelScope()
        viewModelScope.launch { reportDownloadStart(downloadEnqueuer.resume(record.id, record.mediaFileId, scope)) }
    }

    /** Deletes a download in any state from this device. The title stays in the library. */
    fun deleteDownload(record: DownloadRecord) {
        val scope = downloadEnqueuer.captureCancelScope()
        viewModelScope.launch {
            val result = downloadEnqueuer.delete(record.id, record.mediaFileId, scope)
            if (result is ApiResult.Error) {
                _downloadFailureMessages.emit(uiText(CommonR.string.downloads_error_delete, result.code))
            }
        }
    }

    /**
     * Starts a failed download again: as it was without a [quality], or as
     * [version] in that quality. The same choice continues what it saved.
     * Another one takes its place, because a title has one download on this device.
     */
    fun retryDownload(
        record: DownloadRecord,
        version: FileVersion,
        displayTitle: String,
        quality: DownloadQuality?,
        episode: ItemDetail?,
    ) {
        // It may have started again elsewhere while the options sheet was open.
        if (downloads.value.none { it.id == record.id && it.statusEnum() == DownloadStatus.Failed }) return
        val scope = downloadEnqueuer.captureCancelScope()
        val savedQuality = DownloadQuality.fromWire(record.quality)
        val asItWas = quality == null || (version.fileId == record.mediaFileId && quality == savedQuality)
        viewModelScope.launch {
            suspend fun start() = startDownload(version, displayTitle, quality ?: savedQuality, episode)
            if (asItWas) {
                val saved = savedDownloads?.readSidecar(scope.serverId, scope.accountId, scope.profileId, record.mediaFileId)
                if (saved?.record?.id == record.id) {
                    reportDownloadStart(downloadEnqueuer.retry(record.id, record.mediaFileId, scope))
                } else {
                    // Only the server knows this one, so there is nothing here to continue.
                    start()
                }
                return@launch
            }
            // Leaving the page must not lose this download without starting the other one.
            withContext(NonCancellable) {
                val cleared = downloadEnqueuer.delete(record.id, record.mediaFileId, scope, serverFirst = true)
                if (cleared !is ApiResult.Success) {
                    reportDownloadStart(cleared)
                    return@withContext
                }
                // When the profile changed since the tap, the next one must not start this.
                if (downloadEnqueuer.captureCancelScope() != scope) return@withContext
                try {
                    start()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    // The profile changed while the server was asked.
                    Log.w(TAG, "retryDownload: not started", e)
                    reportDownloadStart(ApiResult.Error(0, "retry_not_started", ""))
                }
            }
        }
    }

    /** True = download started, false = registration failed. Drives the
     *  download-start haptic (the only haptic iOS mobile has). */
    private val _downloadStartEvents = kotlinx.coroutines.flow.MutableSharedFlow<Boolean>(extraBufferCapacity = 4)
    val downloadStartEvents: kotlinx.coroutines.flow.SharedFlow<Boolean> = _downloadStartEvents

    /** Why a download couldn't start, such as the server's "concurrent
     *  download limit reached". The screen shows it; without it a rejected
     *  request, and above all a rejected series batch, looked like nothing
     *  happened. */
    private val _downloadFailureMessages =
        kotlinx.coroutines.flow.MutableSharedFlow<UiText>(extraBufferCapacity = 4)
    val downloadFailureMessages: kotlinx.coroutines.flow.SharedFlow<UiText> = _downloadFailureMessages

    private suspend fun reportDownloadStart(result: ApiResult<*>) {
        _downloadStartEvents.emit(result is ApiResult.Success)
        if (result !is ApiResult.Success) {
            _downloadFailureMessages.emit(
                when ((result as? ApiResult.Error)?.error) {
                    MISSING_SERIES_ERROR -> UiText.Res(CommonR.string.detail_error_episodeMissingSeries)
                    EDITION_GONE_ERROR -> UiText.Res(CommonR.string.detail_books_editionGone)
                    else -> result.errorText(CommonR.string.detail_error_downloadStart)
                },
            )
        }
    }

    private suspend fun startDownload(
        version: FileVersion,
        displayTitle: String,
        downloadQuality: DownloadQuality?,
        episode: ItemDetail?,
    ) {
        // The series page names its selected episode, and a book's page its
        // selected edition, as [episode]; an episode page is itself the
        // episode. Episodes register under their series, which the server
        // requires, so they go through startEpisode.
        val pageDetail = _uiState.value.detail
        val item = episode ?: pageDetail
        val seriesPage = pageDetail?.takeIf { it.type == "series" }
        // On the series page the page itself is the parent when the episode
        // row omits its series id.
        val seriesId = item?.seriesId?.takeIf { it.isNotBlank() }
            ?: seriesPage?.takeIf { episode != null }?.contentId
        // wifiOnly read from per-profile PlayerSettingsStore inside
        // DownloadEnqueuer; default true.
        val result = when {
            // A book has no files: only an edition of it can be saved.
            item == null || item.isBook -> ApiResult.Error(0, EDITION_GONE_ERROR, "")
            pageDetail?.isBook == true && pageDetail.edition(item.contentId) == null -> ApiResult.Error(0, EDITION_GONE_ERROR, "")
            item.type == "episode" && seriesId != null -> {
                // Never the episode's own title or art: the Downloads tab
                // groups episodes under the series' name and poster.
                val knownTitle = item.seriesTitle?.takeIf { it.isNotBlank() }
                    ?: seriesPage?.title
                    ?: _uiState.value.episodeSeriesTitle?.takeIf { it.isNotBlank() }
                val knownPoster = seriesPage?.posterUrl ?: _uiState.value.episodeSeriesPosterUrl
                // On an episode page the parent load may not have finished (or
                // may not run at all); the title and poster are stored with the
                // download, so fetch the parent now when either is missing. A
                // series page already is the parent, so it never refetches.
                val parent = if (seriesPage == null && (knownTitle == null || knownPoster == null)) {
                    (catalogRepository.getItemDetailForPrefetch(seriesId, libraryId = libraryId) as? ApiResult.Success)?.data
                } else {
                    null
                }
                downloadEnqueuer.startEpisode(
                    seriesContentId = seriesId,
                    episodeContentId = item.contentId,
                    fileId = version.fileId,
                    seriesTitle = knownTitle ?: parent?.title?.takeIf { it.isNotBlank() } ?: DownloadEnqueuer.UNKNOWN_SERIES_TITLE,
                    seasonNumber = item.seasonNumber,
                    episodeNumber = item.episodeNumber,
                    episodeTitle = item.title,
                    posterUrl = knownPoster ?: parent?.posterUrl ?: pageDetail?.posterUrl,
                    posterIsEpisodeStill = if (knownPoster != null || parent?.posterUrl != null) false
                        else pageDetail?.posterIsEpisodeStill,
                    downloadQualityOverride = downloadQuality,
                )
            }
            // The server rejects an episode sent without its series.
            item.type == "episode" -> ApiResult.Error(0, MISSING_SERIES_ERROR, "")
            else -> downloadEnqueuer.start(
                contentId = item.contentId,
                fileId = version.fileId,
                displayTitle = displayTitle,
                downloadQualityOverride = downloadQuality,
            )
        }
        reportDownloadStart(result)
    }

    /** Series-level "Download series" — uses the server's batch endpoint
     *  (one POST → N records sharing a batchId). */
    fun onSeriesDownloadTapped() {
        val detail = _uiState.value.detail ?: return
        viewModelScope.launch { reportDownloadStart(downloadEnqueuer.startSeries(detail.contentId)) }
    }

    /** "Download Season N": the same batch endpoint, for one season (0 is Specials). */
    fun onSeasonDownloadTapped(seasonNumber: Int) {
        val detail = _uiState.value.detail ?: return
        viewModelScope.launch { reportDownloadStart(downloadEnqueuer.startSeason(detail.contentId, seasonNumber)) }
    }

    init {
        if (contentId.isNotBlank()) {
            loadDetail()
            loadUserState()
        }
    }

    suspend fun hasSeriesDetailForRedirect(seriesContentId: String): Boolean {
        fun ItemDetail?.matchesParent(): Boolean =
            this != null && contentId == seriesContentId && type.equals("series", ignoreCase = true)

        if (catalogRepository.getCachedItemDetail(seriesContentId, libraryId = libraryId).matchesParent()) return true
        return when (val result = catalogRepository.getItemDetail(seriesContentId, libraryId = libraryId)) {
            is ApiResult.Success -> result.data.matchesParent()
            else -> false
        }
    }

    /**
     * Whether the book [bookId] can replace the page of its edition [editionId]:
     * asked of the server first, so an address of a book that is gone, or no
     * longer has the edition, stays where it is instead of leading nowhere.
     */
    suspend fun hasBookForRedirect(bookId: String, editionId: String): Boolean =
        when (val result = catalogRepository.getItemDetail(bookId, libraryId = libraryId)) {
            is ApiResult.Success -> result.data.isBook && result.data.edition(editionId) != null
            else -> false
        }

    /** Shows another edition of the book. Its files are its own, so a picked one goes. */
    fun selectBookEdition(editionId: String) {
        saveBookEdition(editionId)
        _uiState.update {
            it.copy(selectedBookEditionId = editionId, selectedVersionIndex = 0, hasExplicitVersionSelection = false)
        }
    }

    /**
     * Whether what a tap named is still there. An edition can go while a
     * question is on screen; then the person is told, and no other one is used.
     */
    fun stillThere(contentId: String): Boolean {
        val detail = _uiState.value.detail ?: return false
        val there = !detail.isBook || detail.edition(contentId) != null
        if (!there) _downloadFailureMessages.tryEmit(UiText.Res(CommonR.string.detail_books_editionGone))
        return there
    }

    fun refreshCollections() {
        _uiState.value.detail?.let(::loadCollections)
    }

    fun findTrailers() = trailers.start(detailOwner)

    /** The first load, and the page's Retry. */
    fun loadDetail() {
        refreshDownloadRights()
        loadDetail(afterAccessChange = false)
    }

    /**
     * [afterAccessChange] skips joining a Home warm-up still in flight, whose
     * answer may predate the change.
     */
    private fun loadDetail(afterAccessChange: Boolean) {
        trailers.reset()
        val similarRun = ++similarGeneration
        similarJob?.cancel()
        // A newer load replaces an unfinished one, so a response the server
        // gave under an older access policy never lands after it.
        detailLoadJob?.cancel()
        quietDetailJob?.cancel()
        // A new load shows no box set or collections row until its own read answers.
        boxSetGeneration++
        boxSetJob?.cancel()
        collectionsGeneration++
        collectionsJob?.cancel()
        _uiState.update { it.copy(similarItems = emptyList(), boxSet = null, collectionsRow = null) }
        loadPreferredSubtitleLanguage()
        detailLoadJob = viewModelScope.launch {
            val similarOwner = recommendationRepository.captureSimilarAuthority()
            detailOwner = catalogRepository.captureWatchAuthority()
            _uiState.update { it.copy(isLoading = true, error = null) }
            // Start the live request immediately. The durable cache read can
            // still paint an instant first frame, but it no longer delays the
            // network request that supplies fresh movie/series metadata.
            val ratingStamp = ratings.beginRead()
            val liveDetail = async {
                catalogRepository.getItemDetail(contentId, libraryId = libraryId, joinWarmup = !afterAccessChange)
            }
            // A page that already knows it is a series, from its card or the
            // durable cache, loads seasons and first episodes alongside the
            // detail request rather than after it.
            var seasonsStarted = false
            fun startSeasonsIfSeries() {
                if (!seasonsStarted && _uiState.value.detail?.type == "series") {
                    seasonsStarted = true
                    loadSeasons(contentId)
                }
            }
            startSeasonsIfSeries()
            seedCachedDetail()
            startSeasonsIfSeries()

            when (val result = liveDetail.await()) {
                is ApiResult.Success -> {
                    val detail = withLocalProgress(result.data)
                    ratings.read(detail.titleId, ratingStamp, detail.userRating)
                    _uiState.update {
                        it.copy(
                            isLoading = false,
                            detail = detail,
                            selectedBookEditionId = it.selectedBookEditionId ?: openedEdition(detail),
                            isProvisional = false,
                            error = null,
                        )
                    }
                    loadEbookPlaces(detail)
                    trailers.checkAvailability(detail, detailOwner)
                    // Restore a persisted audio/subtitle override for this item.
                    seedPersistedTrackSelection()
                    // Lets Silo Direct get ready before a Play.
                    org.siloserver.silo.common.direct.SiloDirect.detailOpened(detail.type)
                    if (similarRun == similarGeneration) {
                        similarJob = viewModelScope.launch { loadSimilar(detail, similarOwner, similarRun) }
                    }
                    loadBoxSet(detail)
                    loadCollections(detail)
                    if (detail.type == "series" && !seasonsStarted) {
                        loadSeasons(detail.contentId)
                    }
                    // For episodes, load the parent series' seasons + this
                    // season's siblings so the page can offer the selector.
                    if (detail.type == "episode") {
                        val seriesId = detail.seriesId
                        val seasonNumber = detail.seasonNumber
                        if (seriesId != null && seasonNumber != null) {
                            loadEpisodeSiblings(seriesId, seasonNumber, detail)
                        } else {
                            // No parent to look up, so no series poster is coming.
                            _uiState.update { it.copy(episodeSeriesPosterResolved = true) }
                        }
                    }
                    // For books, learn whether the server converts Kindle formats to
                    // EPUB, so the "Read" affordance can offer mobi/azw/azw3 in-app.
                    if (isBookLikeItemType(detail.type) || detail.book?.editions.orEmpty().any { it.isEbook }) {
                        viewModelScope.launch {
                            if (ebookReaderRepository.isKindleConversionAvailable()) {
                                _uiState.update { it.copy(kindleConversionAvailable = true) }
                            }
                        }
                    }
                }
                is ApiResult.Error -> {
                    _uiState.update {
                        // The durable cache still holds a title the server
                        // now refuses; drop the copy seedCachedDetail painted
                        // so the screen shows the error, not stale actions.
                        // A card seed is never kept in place of the error.
                        val detail = if (it.isProvisional || dropsDetailOn(result)) null else it.detail
                        it.copy(
                            isLoading = false,
                            detail = detail,
                            isProvisional = false,
                            error = result.errorText(CommonR.string.detail_error_loadFailed),
                            episodeFallbackContentId = initialEpisodeContentId.takeIf { detail == null },
                        )
                    }
                }
                is ApiResult.NetworkError -> {
                    _uiState.update { state ->
                        val detail = state.detail.takeUnless { state.isProvisional }
                        state.copy(
                            isLoading = false,
                            detail = detail,
                            isProvisional = false,
                            error = UiText.Res(CommonR.string.catalog_error_network),
                            // Offline, the episode may still be cached when its series is not.
                            episodeFallbackContentId = initialEpisodeContentId.takeIf { detail == null },
                        )
                    }
                }
            }
        }
    }

    private suspend fun loadSimilar(detail: ItemDetail, owner: org.siloserver.silo.network.AuthScopeSnapshot?, run: Long) {
        // A book's page brings its similar books itself.
        if (owner == null || detail.type == "episode" || detail.isBook) return
        recommendationRepository.loadSimilarCards(detail.contentId, owner,
            stillCurrent = { run == similarGeneration && _uiState.value.detail?.contentId == detail.contentId },
            publish = { cards -> _uiState.update { it.copy(similarItems = cards) } })
    }

    /**
     * Reads the box set row for a movie. A failed read keeps the row on
     * screen, as a quiet refresh keeps the rest of the page.
     */
    private fun loadBoxSet(detail: ItemDetail) {
        val run = ++boxSetGeneration
        boxSetJob?.cancel()
        boxSetJob = viewModelScope.launch {
            val result = org.siloserver.silo.viewmodel.loadMovieBoxSet(catalogRepository, personalDataRepository, detail, libraryId)
            if (run != boxSetGeneration || _uiState.value.detail?.contentId != detail.contentId) return@launch
            if (result is ApiResult.Success) _uiState.update { it.copy(boxSet = result.data) }
        }
    }

    /**
     * Reads the collections row for a movie or series. A failed read keeps
     * the row on screen, as [loadBoxSet] does.
     */
    private fun loadCollections(detail: ItemDetail) {
        val run = ++collectionsGeneration
        collectionsJob?.cancel()
        collectionsJob = viewModelScope.launch {
            val result = org.siloserver.silo.viewmodel.loadItemCollectionsRow(catalogRepository, detail, libraryId)
            if (run != collectionsGeneration || _uiState.value.detail?.contentId != detail.contentId) return@launch
            if (result is ApiResult.Success) _uiState.update { it.copy(collectionsRow = result.data) }
        }
    }

    /**
     * Quiet refresh for returning to an already-loaded detail screen (e.g.
     * backing out of the player): re-reads userData so the Play button's
     * resume label and the episode list reflect the session that just ended.
     * Deliberately NOT [loadDetail] — no loading flashes, and the user's
     * season selection is preserved.
     */
    fun refreshOnReturn() {
        refreshNotInterested()
        loadPreferredSubtitleLanguage()
        quietRefresh()
    }

    /**
     * Reads the profile's own setting, as on TV and Apple. The item's
     * `effective_subtitle_language` also holds a remembered track choice, so
     * using it would move the last picked language to the top of the list. A
     * failed read keeps the last answer.
     */
    private fun loadPreferredSubtitleLanguage() {
        val settings = profileSettings ?: return
        subtitleLanguageJob?.cancel()
        subtitleLanguageJob = viewModelScope.launch {
            val language = settings.load().snapshot?.subtitleLanguage ?: return@launch
            _uiState.update { it.copy(preferredSubtitleLanguage = language.ifBlank { null }) }
        }
    }

    fun refreshAfterMetadataChange() {
        val state = _uiState.value
        if (state.isLoading || state.detail == null) {
            loadDetail(afterAccessChange = true)
            return
        }
        _uiState.update { it.copy(episodesBySeason = emptyMap()) }
        quietRefresh(showAccessRefusal = true, fresh = true)
        state.selectedEpisodeContentId?.let {
            selectedEpisodeLoadJob?.cancel()
            loadSelectedEpisodeDetail(it, fresh = true)
        }
    }

    /**
     * [refreshOnReturn] after the server reports an access change, except that
     * a refusal ([isAccessRefusal]) replaces the detail with the error the
     * initial load shows. Transient failures still keep the current detail.
     * With no detail on screen (an earlier change refused it, or the first
     * load failed), it runs the full load again, as Retry does, so a title the
     * viewer regains access to comes back. A load still in flight is replaced
     * the same way, because its answer may predate the change.
     */
    fun refreshAfterAccessChange() {
        trailers.reset()
        refreshDownloadRights(afterAccessChange = true)
        val state = _uiState.value
        // A load still in flight may have been answered under the old policy:
        // replace it rather than letting the change pass unapplied.
        if (state.isLoading || state.detail == null) {
            loadDetail(afterAccessChange = true)
        } else {
            quietRefresh(showAccessRefusal = true)
        }
    }

    /**
     * Whether a failed read should clear the page: an access refusal, unless
     * the title has a completed download. The page's local play and delete
     * actions stay usable for a file the server has since deleted or renamed.
     */
    private fun dropsDetailOn(result: ApiResult.Error): Boolean =
        result.isAccessRefusal() && downloads.value.none { record ->
            record.statusEnum() == DownloadStatus.Completed &&
                (record.contentId == contentId || record.episodeId == contentId || _uiState.value.detail?.edition(record.contentId) != null)
        }

    /**
     * [afterWatchedChange] reads the season list and episodes fresh from the
     * server: a coalesced request or cached fallback could still hold the
     * state from before the write.
     * [showAccessRefusal]: see [refreshAfterAccessChange].
     */
    private fun quietRefresh(afterWatchedChange: Boolean = false, showAccessRefusal: Boolean = false, fresh: Boolean = false) {
        // A card seed has nothing to refresh; its full load is still running.
        if (_uiState.value.isProvisional) return
        val current = _uiState.value.detail ?: return
        refreshDetailQuietly(current, showAccessRefusal, fresh)
        // Watched badges in the box set row follow the player too.
        loadBoxSet(current)
        // A collection edited elsewhere (or one the title joined) shows on return.
        loadCollections(current)
        if (current.type == "series" && _uiState.value.seasonsLoadFailed) {
            // The page never got its seasons, so it has no season to refresh.
            loadSeasons(current.contentId)
        } else if (current.type == "series") {
            refreshSeasonsQuietly(current.contentId, fresh = fresh || afterWatchedChange)
            if (!showsUnavailableSeason()) {
                loadEpisodes(
                    current.contentId,
                    _uiState.value.selectedSeasonNumber,
                    forceRefresh = true,
                    fresh = fresh || afterWatchedChange,
                )
            }
        } else if (current.type == "episode") {
            current.seriesId?.let {
                loadEpisodes(
                    it,
                    _uiState.value.selectedSeasonNumber,
                    forceRefresh = true,
                )
            }
        }
    }

    /** The detail read of [quietRefresh] alone; every quiet read of the detail goes through here, in order. */
    private fun refreshDetailQuietly(current: ItemDetail, showAccessRefusal: Boolean = false, fresh: Boolean = false) {
        // A newer detail read replaces an unfinished one, so an older answer
        // cannot land after it, for example restoring a title the newer read
        // found refused. The replacement inherits an access-change refresh's
        // refusal handling, so a return refresh cannot drop it.
        val showRefusal = showAccessRefusal || (quietDetailShowsRefusal && quietDetailJob?.isActive == true)
        quietDetailJob?.cancel()
        quietDetailShowsRefusal = showRefusal
        quietDetailJob = viewModelScope.launch {
            val railRevision = trailers.revision
            // Local overlay first: the player's final position write is already
            // on disk, so the label corrects before the server round-trip.
            val overlaid = withLocalProgress(current, live = false)
            if (overlaid != current) {
                _uiState.update { it.copy(detail = trailers.keepNewerRail(overlaid, railRevision)) }
            }
            val ratingStamp = ratings.beginRead()
            when (val result = catalogRepository.getItemDetail(
                contentId,
                libraryId = libraryId,
                // An access-change refresh must not reuse a pre-change warm-up.
                joinWarmup = !showRefusal,
                fresh = fresh,
            )) {
                is ApiResult.Success -> {
                    val detail = withLocalProgress(result.data)
                    ratings.read(detail.titleId, ratingStamp, detail.userRating)
                    _uiState.update { it.copy(detail = trailers.keepNewerRail(detail, railRevision)) }
                    loadEbookPlaces(detail)
                    trailers.checkAvailability(detail, detailOwner)
                }
                is ApiResult.Error -> if (showRefusal && dropsDetailOn(result)) {
                    trailers.reset()
                    _uiState.update {
                        it.copy(
                            isLoading = false,
                            detail = null,
                            error = result.errorText(CommonR.string.detail_error_loadFailed),
                        )
                    }
                }
                // Quiet refresh: on failure keep showing what we have.
                is ApiResult.NetworkError -> Unit
            }
        }
    }

    private suspend fun seedCachedDetail() {
        val cached = catalogRepository.getCachedItemDetail(contentId, libraryId = libraryId)?.let { withLocalProgress(it, live = false) } ?: return
        ratings.readCached(cached.titleId, cached.userRating)
        _uiState.update {
            it.copy(
                isLoading = true,
                detail = cached,
                selectedBookEditionId = it.selectedBookEditionId ?: openedEdition(cached),
                isProvisional = false,
                error = null,
            )
        }
    }

    /**
     * The edition a book's page opens on when it is not the one last used: a
     * list of audiobooks shows a book as its audiobook, also after its ebook.
     */
    private fun openedEdition(detail: ItemDetail): String? {
        val book = detail.book?.takeIf { it.format == BookFormats.EBOOK && cardFormat == BookFormats.AUDIOBOOK } ?: return null
        return book.playContentIds.audiobook
    }

    // A paused page may still have a read in flight. Only the latest read
    // should reconcile its retained mark against this profile's membership.
    private fun refreshNotInterested() {
        val previous = notInterestedJob
        previous?.cancel()
        notInterestedJob = viewModelScope.launch {
            previous?.join()
            personalDataRepository.refreshNotInterested(titleId)
        }
    }

    private fun loadUserState() {
        refreshNotInterested()
        val title = titleId
        viewModelScope.launch {
            val favResult = personalDataRepository.isFavorite(title)
            if (favResult is ApiResult.Success) {
                _uiState.update { if (it.detail.titleId == title) it.copy(isFavorite = favResult.data) else it }
            }
        }
        viewModelScope.launch {
            val wlResult = personalDataRepository.isInWatchlist(title)
            if (wlResult is ApiResult.Success) {
                _uiState.update { if (it.detail.titleId == title) it.copy(isInWatchlist = wlResult.data) else it }
            }
        }
    }

    private fun loadSeasons(seriesId: String) {
        _uiState.update { it.copy(isLoadingSeasons = true, seasonsLoadFailed = false) }
        viewModelScope.launch {
            // Continue Watching warms the parent series before navigation. Use
            // that fresh cache immediately only for that targeted route; direct
            // card opens retain their normal live season refresh.
            val result = if (initialEpisodeContentId != null) {
                catalogRepository.getSeasonsForPrefetch(seriesId, libraryId = libraryId)
            } else {
                catalogRepository.getSeasons(seriesId, libraryId = libraryId)
            }
            when (result) {
                is ApiResult.Success -> {
                    val plan = result.data.seasons.initialSeasonDisplayPlan(initialSeasonNumber)
                    _uiState.update {
                        it.copy(
                            isLoadingSeasons = false,
                            seasons = plan.seasons,
                            selectedSeasonNumber = plan.selectedSeasonNumber ?: 1,
                        )
                    }
                    plan.episodeRequestSeasonNumber?.let { seasonNumber ->
                        loadEpisodes(
                            seriesId = seriesId,
                            seasonNumber = seasonNumber,
                            seasonsForDownloadRollup = plan.seasons,
                            preferPrefetched = initialEpisodeContentId != null,
                        )
                    } ?: run {
                        loadAllEpisodeFileIds(seriesId, plan.seasons)
                    }
                }
                else -> _uiState.update { it.copy(isLoadingSeasons = false, seasonsLoadFailed = true) }
            }
        }
    }

    /** Loads every season's episodes once to compute the series-level downloaded
     *  roll-up (✓ only when ALL episodes are downloaded). Best-effort: a season
     *  that fails to load just contributes no ids. Episode reads are cache-backed. */
    private fun loadAllEpisodeFileIds(
        seriesId: String,
        seasons: List<Season>,
        seedEpisodes: List<EpisodeListItem> = emptyList(),
        skipSeasonNumber: Int? = null,
    ) {
        pendingEpisodeRollup = EpisodeRollupRequest(
            seriesId = seriesId,
            seasons = seasons,
            seedEpisodes = seedEpisodes,
            skipSeasonNumber = skipSeasonNumber,
        )
        allEpisodeFileIdsJob?.cancel()
        if (!routeActive) return
        allEpisodeFileIdsJob = viewModelScope.launch {
            val seasonNumbers = seasons.mapTo(linkedSetOf()) { it.seasonNumber }
            val accumulator = episodeRollupAccumulator
                ?.takeIf { it.matches(seriesId, seasonNumbers) }
                ?: EpisodeRollupAccumulator(seriesId, seasonNumbers).also {
                    episodeRollupAccumulator = it
                }
            val canSkipSeedSeason = skipSeasonNumber != null && seedEpisodes.isNotEmpty()
            if (canSkipSeedSeason) {
                accumulator.recordSeason(checkNotNull(skipSeasonNumber), seedEpisodes)
            }
            _uiState.update {
                it.copy(
                    allEpisodeFileIds = accumulator.fileIds,
                    allEpisodeIdsComplete = accumulator.isComplete,
                )
            }
            if (accumulator.isComplete) {
                pendingEpisodeRollup = null
                return@launch
            }

            // This roll-up is only for the detail download badge. Let the selected
            // season render and become interactive before crawling the rest.
            delay(350)
            if (!routeActive) return@launch

            for (season in accumulator.remainingSeasons(seasons)) {
                if (!routeActive) return@launch
                val descriptionRevision = episodeDescriptionRevisions[season.seasonNumber] ?: 0L
                when (val r = catalogRepository.getEpisodes(seriesId, season.seasonNumber, libraryId = libraryId)) {
                    is ApiResult.Success -> {
                        val episodes = withLocalProgress(r.data.episodes)
                        cacheEpisodes(season.seasonNumber, episodes, descriptionRevision)
                        accumulator.recordSeason(season.seasonNumber, episodes)
                        _uiState.update {
                            it.copy(
                                allEpisodeFileIds = accumulator.fileIds,
                                allEpisodeIdsComplete = accumulator.isComplete,
                            )
                        }
                    }
                    // Leave a failed season incomplete so a later route resume retries it.
                    else -> Unit
                }
            }
            if (!routeActive) return@launch
            _uiState.update {
                it.copy(
                    allEpisodeFileIds = accumulator.fileIds,
                    allEpisodeIdsComplete = accumulator.isComplete,
                )
            }
            if (accumulator.isComplete) pendingEpisodeRollup = null
        }
    }

    fun onRoutePaused() {
        trailers.pause()
        stopTranslations()
        routeActive = false
        allEpisodeFileIdsJob?.cancel()
        refreshAfterExitJob?.cancel()
    }

    fun onRouteResumed() {
        trailers.resume()
        val wasPaused = !routeActive
        routeActive = true
        if (wasPaused) {
            pickedSinceResume = false
            // Back from the player (or the background): picks made on this
            // page before are older than anything picked in the player, which
            // the server now holds. Drop the page's own overlays and explicit
            // track picks so the previews and Play follow the refreshed
            // answer; a newer choice can equal the answer a pick was laid
            // over, so comparing the two cannot tell. The page's picks were
            // saved as the series choice, so Auto still shows them when
            // nothing replaced them.
            _uiState.update {
                it.copy(
                    pickedSeriesAudioChoices = emptyMap(),
                    pickedAudioBaselines = emptyMap(),
                    pickedSeriesSubtitleChoices = emptyMap(),
                    pickedSubtitleBaselines = emptyMap(),
                    selectedAudioIndex = if (it.hasExplicitAudioSelection) 0 else it.selectedAudioIndex,
                    hasExplicitAudioSelection = false,
                    selectedSubtitleIndex = if (it.hasExplicitSubtitleSelection) -1 else it.selectedSubtitleIndex,
                    hasExplicitSubtitleSelection = false,
                )
            }
            takePlaybackReturn()
            // Whether this viewer may download can have changed, or never been answered.
            refreshDownloadRights()
        }
        // Asked before the reads below, so a stop landing during them still counts.
        if (wasPaused) refreshAfterPlayerExit()
        refreshOnReturn()
        resumeTranslations()
        settleReturnAfterRefresh()
        // A list that settled off screen waits for the season read just
        // started, or runs now when there is none.
        reconcilePendingUnavailableSelection()
        if (wasPaused && !_uiState.value.allEpisodeIdsComplete) {
            pendingEpisodeRollup?.let { request ->
                loadAllEpisodeFileIds(
                    seriesId = request.seriesId,
                    seasons = request.seasons,
                    seedEpisodes = request.seedEpisodes,
                    skipSeasonNumber = request.skipSeasonNumber,
                )
            }
        }
    }

    /**
     * Back from a video that played small while this page stayed in front.
     * Picks made on this page meanwhile are newer than the player's, so they
     * stay, and so does an episode or season the viewer opened.
     */
    fun onSmallVideoEnded() {
        takePlaybackReturn(select = !pickedSinceResume)
        refreshAfterPlayerExit()
        refreshOnReturn()
        settleReturnAfterRefresh()
    }

    /** The viewer opened an episode or season since the page last came to the front. */
    private var pickedSinceResume = false

    /** Takes the player's return, so it can't apply later, and follows it if [select]. */
    private fun takePlaybackReturn(select: Boolean = true) {
        if (_uiState.value.detail?.type == "series") {
            unsettledReturn = seriesPlaybackReturns?.take(contentId)?.takeIf { select }
            if (unsettledReturn != null) {
                settleSeriesPlaybackReturn()
                staleSeasonNumbers += _uiState.value.episodesBySeason.keys
            }
        }
        // The selected episode's effective fields predate the playback;
        // the parent refresh that follows does not re-read them.
        refreshSelectedEpisodeDetail()
    }

    /** Seasons whose rows playback may have changed since they were read; opening one reads it again. */
    private val staleSeasonNumbers = mutableSetOf<Int>()

    private var refreshAfterExitJob: Job? = null

    /**
     * The player's stop also writes watch history and marks the later episodes
     * of a multi-episode file, and it can land after the reads of
     * [refreshOnReturn]. Reads the page again, fresh, once it has.
     */
    private fun refreshAfterPlayerExit() {
        refreshAfterExitJob?.cancel()
        refreshAfterExitJob = viewModelScope.launch {
            if (!awaitPlayerExit()) return@launch
            // Loads under way finish first: a fresh read has no cache to fall
            // back on, and its failure would undo a season switch.
            returnSettleJob?.join()
            while (episodeLoadJob?.isActive == true) episodeLoadJob?.join()
            staleSeasonNumbers += _uiState.value.episodesBySeason.keys
            quietRefresh(fresh = true)
            // The refresh skips an episode that is still loading, and that load
            // may have read the position from before the stop.
            while (selectedEpisodeLoadJob?.isActive == true) selectedEpisodeLoadJob?.join()
            refreshSelectedEpisodeDetail(fresh = true)
        }
    }

    /** A return from the player whose episode is not on the page yet; the viewer's own pick drops it. */
    private var unsettledReturn: SeriesPlaybackReturn? = null
    private var returnSettleJob: Job? = null

    /**
     * Back from playing this series: selects the episode playback ended on, or
     * the one after a finished one, loading its season first when it is
     * another. An episode this page does not list yet stays in
     * [unsettledReturn] for [settleReturnAfterRefresh].
     */
    private fun settleSeriesPlaybackReturn() {
        val playback = unsettledReturn ?: return
        val state = _uiState.value
        val playedSeason = state.episodesBySeason[playback.episode.seasonNumber ?: state.selectedSeasonNumber].orEmpty()
        val target = playback.target(playedSeason, state.seasons)
        val season = target.seasonNumber ?: state.selectedSeasonNumber
        if (season != state.selectedSeasonNumber) {
            if (state.seasons.none { it.seasonNumber == season }) return
            val listed = state.episodesBySeason[season]
            // A list read before the episode existed: the refresh brings it.
            val listLacksTarget = listed != null && target.contentId != null &&
                EpisodeRange.rowFor(listed, target.contentId) == null
            if (playback.isSettledBy(playedSeason) && !listLacksTarget) unsettledReturn = null
            // Selected once the season's episodes are on the page. If they
            // cannot load, the page goes back to the episode just finished.
            pendingInitialEpisodeContentId = target.contentId
            pendingFirstEpisodeOfSeason = season.takeIf { target.contentId == null }
            pendingPlayedEpisodeContentId = playback.episode.contentId
            openSeason(season)
            return
        }
        val row = EpisodeRange.rowIdFor(state.episodes, target.contentId)
        if (row == null || state.episodes.none { it.contentId == row }) return
        unsettledReturn = null
        openSeriesEpisode(row)
    }

    /**
     * Tries [unsettledReturn] again once the return's refresh has landed. The
     * first try may only open the season that was played, whose list then says
     * what follows it.
     */
    private fun settleReturnAfterRefresh() {
        returnSettleJob?.cancel()
        if (unsettledReturn == null) return
        returnSettleJob = viewModelScope.launch {
            repeat(2) {
                seasonsRefreshJob?.join()
                while (episodeLoadJob?.isActive == true) episodeLoadJob?.join()
                settleSeriesPlaybackReturn()
            }
            unsettledReturn = null
        }
    }

    /** Episode pages: seasons + this season's siblings, mirroring iOS's
     *  episode detail (the episode's own season stays selected; no series
     *  download roll-up — that's a series-page concern). */
    private fun loadEpisodeSiblings(seriesId: String, seasonNumber: Int, episode: ItemDetail) {
        _uiState.update { it.copy(selectedSeasonNumber = seasonNumber, seasonsLoadFailed = false) }
        loadEpisodes(seriesId, seasonNumber)
        viewModelScope.launch {
            when (val result = catalogRepository.getSeasons(seriesId, libraryId = libraryId)) {
                is ApiResult.Success -> {
                    val seasons = result.data.seasons.sortedForDisplay()
                    _uiState.update { it.copy(seasons = seasons, seasonsLoadFailed = false) }
                }
                else -> _uiState.update { it.copy(seasonsLoadFailed = true) }
            }

            // An episode that carries its series poster and title needs no
            // parent fetch for them.
            val seriesPoster = episode.seriesPosterUrl?.takeIf { it.isNotBlank() }
            val seriesTitle = episode.seriesTitle?.takeIf { it.isNotBlank() }
            if (seriesPoster != null && seriesTitle != null) {
                _uiState.update {
                    it.copy(
                        episodeSeriesPosterUrl = seriesPoster,
                        episodeSeriesPosterThumbhash = episode.seriesPosterThumbhash,
                        episodeSeriesTitle = seriesTitle,
                        episodeSeriesPosterResolved = true,
                    )
                }
                return@launch
            }
            // Resolve seasons before the series fallback. Otherwise a cache-fast
            // series poster can paint for a frame and then be replaced by the
            // selected season poster when its request completes.
            when (val result = catalogRepository.getItemDetailForPrefetch(seriesId, libraryId = libraryId)) {
                is ApiResult.Success -> {
                    _uiState.update {
                        it.copy(
                            episodeSeriesPosterUrl = result.data.posterUrl,
                            episodeSeriesPosterThumbhash = result.data.posterThumbhash,
                            episodeSeriesTitle = result.data.title,
                            episodeSeriesPosterResolved = true,
                        )
                    }
                }
                // Series poster fallback is optional.
                else -> _uiState.update { it.copy(episodeSeriesPosterResolved = true) }
            }
        }
    }

    /**
     * Returns a selected season the library has none of to the season the page
     * opens on once the picker's settled list of such seasons
     * ([unavailableSeasonNumbers]) no longer has it: back from another page,
     * its new read failed or another library gained the season. Left selected,
     * it would show no rail and no picker entry.
     *
     * It also moves a selected library season that leaves the library while
     * the page is open (its files removed): the list, read once per page, does
     * not hold it, so the selection jumps to the opening season.
     *
     * Back on the page the library's seasons are read again too. Until that
     * read answers, a selected season that gained files would look like one
     * the list dropped, so the list waits for it. It also waits while the page
     * is off screen: the list is read again as the page comes back, which can
     * be before the return refresh starts.
     */
    fun reconcileUnavailableSelection(unavailableSeasonNumbers: Set<Int>) {
        if (!routeActive || seasonsRefreshesInFlight > 0) {
            pendingUnavailableSeasonNumbers = unavailableSeasonNumbers
            return
        }
        pendingUnavailableSeasonNumbers = null
        val state = _uiState.value
        if (!state.selectsUnavailableSeason() || state.selectedSeasonNumber in unavailableSeasonNumbers) return
        val preferred = initialSeasonNumber ?: state.detail?.seasonNumber
        val fallback = state.seasons.initialSeasonDisplayPlan(preferred).selectedSeasonNumber ?: return
        // Ruled out: a failed fallback read keeps the fallback selected rather
        // than returning here, which would reconcile and read again.
        loadedSeasonNumber = null
        dropPlaybackReturn()
        openSeason(fallback)
    }

    /**
     * Selects a season and loads its episodes. Works from both the series
     * page and an episode page (where the loaded detail is the episode and
     * the series id comes from its parent reference).
     *
     * An [unavailable] season (one the library has none of, from the season
     * picker) has no episodes to read: it is selected with none, and its gap
     * cards make up its rail. No read can then fail and undo the selection.
     */
    fun selectSeason(seasonNumber: Int, unavailable: Boolean = false) {
        pickedSinceResume = true
        dropPlaybackReturn()
        openSeason(seasonNumber, unavailable)
    }

    /** Drops what a return still waits to select. A route's own episode stays for its first load. */
    private fun dropPlaybackReturn() {
        unsettledReturn = null
        if (pendingPlayedEpisodeContentId != null) pendingInitialEpisodeContentId = null
        pendingPlayedEpisodeContentId = null
        pendingFirstEpisodeOfSeason = null
    }

    private fun openSeason(seasonNumber: Int, unavailable: Boolean = false) {
        if (unavailable && _uiState.value.seasons.none { it.seasonNumber == seasonNumber }) {
            showUnavailableSeason(seasonNumber)
            return
        }
        // Optimistic write; a failed load reverts to [loadedSeasonNumber] so
        // the new season header can't sit above the old season's still-loaded
        // episodes (see loadEpisodes' error branches).
        _uiState.update {
            val cachedEpisodes = it.episodesBySeason[seasonNumber]
            it.copy(
                selectedSeasonNumber = seasonNumber,
                episodes = cachedEpisodes.orEmpty(),
                isLoadingEpisodes = cachedEpisodes == null,
                selectedEpisodeContentId = null,
                selectedEpisodeDetail = null,
                isLoadingSelectedEpisodeDetail = false,
            )
        }
        val detail = _uiState.value.detail ?: return
        val seriesId = if (detail.type == "series") detail.contentId else detail.seriesId ?: return
        loadEpisodes(seriesId, seasonNumber)
    }

    /** Reads again whichever of the season list and a season's episodes failed. */
    fun retrySeriesHierarchy() {
        val state = _uiState.value
        val detail = state.detail ?: return
        if (state.seasonsLoadFailed) {
            if (detail.type == "series") {
                loadSeasons(detail.contentId)
            } else {
                detail.seriesId?.let { loadEpisodeSiblings(it, state.selectedSeasonNumber, detail) }
            }
            return
        }
        val seasonNumber = state.failedEpisodeSeasonNumber ?: return
        if (seasonNumber != state.selectedSeasonNumber) {
            selectSeason(seasonNumber)
            return
        }
        val seriesId = if (detail.type == "series") detail.contentId else detail.seriesId ?: return
        loadEpisodes(seriesId, seasonNumber, forceRefresh = true)
    }

    /** Shows [seasonNumber], which the library has none of, with no episodes and none selected. */
    private fun showUnavailableSeason(seasonNumber: Int) {
        episodeLoadJob?.cancel()
        // A failed switch to another season comes back here, with no episodes.
        loadedSeasonNumber = seasonNumber
        _uiState.update {
            it.copy(
                selectedSeasonNumber = seasonNumber,
                episodes = emptyList(),
                isLoadingEpisodes = false,
                failedEpisodeSeasonNumber = null,
                selectedEpisodeContentId = null,
                selectedEpisodeDetail = null,
                isLoadingSelectedEpisodeDetail = false,
            )
        }
    }

    /** Selects an episode in place instead of pushing a separate episode route. */
    fun selectSeriesEpisode(contentId: String) {
        pickedSinceResume = true
        unsettledReturn = null
        openSeriesEpisode(contentId)
    }

    private fun openSeriesEpisode(contentId: String) {
        if (_uiState.value.selectedEpisodeContentId == contentId &&
            _uiState.value.selectedEpisodeDetail != null
        ) return
        selectedEpisodeLoadJob?.cancel()
        _uiState.update {
            it.copy(
                selectedEpisodeContentId = contentId,
                selectedEpisodeDetail = null,
                isLoadingSelectedEpisodeDetail = true,
                selectedVersionIndex = 0,
                selectedAudioIndex = 0,
                selectedSubtitleIndex = -1,
                hasExplicitVersionSelection = false,
                selectedEditionId = null,
                hasExplicitAudioSelection = false,
                hasExplicitSubtitleSelection = false,
            )
        }
        loadSelectedEpisodeDetail(contentId)
    }

    fun ensureSelectedEpisodeDetailLoaded() {
        val state = _uiState.value
        val contentId = state.selectedEpisodeContentId ?: return
        if (state.selectedEpisodeDetail != null || state.isLoadingSelectedEpisodeDetail) return
        _uiState.update { it.copy(isLoadingSelectedEpisodeDetail = true) }
        loadSelectedEpisodeDetail(contentId)
    }

    /** Bumped by every load or refresh of the selected episode's detail. */
    private var selectedEpisodeLoadGeneration = 0L

    /**
     * Re-reads the shown episode's detail from the server, keeping it on
     * screen meanwhile. Published only while this refresh is still the newest
     * load of that episode and the viewer who asked still owns the page. A
     * refusal (404, 410, an access-denying 403) clears it, as the page does
     * for its own detail (a completed download keeps it); a transient failure
     * keeps it.
     */
    private fun refreshSelectedEpisodeDetail(fresh: Boolean = false) {
        val state = _uiState.value
        val contentId = state.selectedEpisodeContentId ?: return
        if (state.selectedEpisodeDetail == null || state.isLoadingSelectedEpisodeDetail) return
        selectedEpisodeLoadJob?.cancel()
        val generation = ++selectedEpisodeLoadGeneration
        selectedEpisodeLoadJob = viewModelScope.launch {
            val owner = catalogRepository.captureWatchAuthority() ?: return@launch
            val result = catalogRepository.getItemDetail(contentId, libraryId = libraryId, fresh = fresh)
            fun owns() = generation == selectedEpisodeLoadGeneration &&
                _uiState.value.selectedEpisodeContentId == contentId
            if (!owns() || !catalogRepository.isWatchAuthorityCurrent(owner) || !owns()) return@launch
            when {
                result is ApiResult.Success -> {
                    val refreshed = withLocalProgress(result.data)
                    _uiState.update { current ->
                        if (generation != selectedEpisodeLoadGeneration || current.selectedEpisodeContentId != contentId) {
                            current
                        } else {
                            current.copy(
                                selectedEpisodeDetail = current.episodes.firstOrNull { it.contentId == contentId }
                                    ?.let(refreshed::withEpisodeDescription) ?: refreshed,
                            )
                        }
                    }
                }
                result is ApiResult.Error && result.isAccessRefusal() &&
                    downloads.value.none { record ->
                        record.statusEnum() == DownloadStatus.Completed &&
                            (record.contentId == contentId || record.episodeId == contentId)
                    } -> _uiState.update { current ->
                    if (generation != selectedEpisodeLoadGeneration || current.selectedEpisodeContentId != contentId) {
                        current
                    } else {
                        current.copy(selectedEpisodeDetail = null, isLoadingSelectedEpisodeDetail = false)
                    }
                }
                // Transient: keep what is shown.
                else -> Unit
            }
        }
    }

    private fun loadSelectedEpisodeDetail(contentId: String, fresh: Boolean = false) {
        val generation = ++selectedEpisodeLoadGeneration
        selectedEpisodeLoadJob = viewModelScope.launch {
            val result = if (fresh) {
                catalogRepository.getItemDetail(contentId, libraryId = libraryId, fresh = true)
            } else if (contentId == initialEpisodeContentId) {
                catalogRepository.getItemDetailForPrefetch(contentId, libraryId = libraryId)
            } else {
                catalogRepository.getItemDetail(contentId, libraryId = libraryId)
            }
            if (generation != selectedEpisodeLoadGeneration) return@launch
            when (result) {
                is ApiResult.Success -> {
                    val refreshed = withLocalProgress(result.data)
                    if (generation != selectedEpisodeLoadGeneration) return@launch
                    _uiState.update { state ->
                        if (state.selectedEpisodeContentId != contentId) state else state.copy(
                            selectedEpisodeDetail = state.episodes.firstOrNull { it.contentId == contentId }
                                ?.let(refreshed::withEpisodeDescription) ?: refreshed,
                            isLoadingSelectedEpisodeDetail = false,
                        )
                    }
                }
                else -> _uiState.update { state ->
                    if (state.selectedEpisodeContentId != contentId) state else state.copy(
                        isLoadingSelectedEpisodeDetail = false,
                    )
                }
            }
        }
    }

    private fun ensureSeriesEpisodeSelection(episodes: List<EpisodeListItem>) {
        if (episodes.isEmpty()) return
        val current = _uiState.value.selectedEpisodeContentId
        // An episode folded into a row's video (opened from search or an old
        // link) stays selected though it is no row of its own.
        if (episodes.any { it.contentId == current } || EpisodeRange.anchorOf(episodes, current) != null) return
        val routedEpisode = listOfNotNull(pendingInitialEpisodeContentId, pendingPlayedEpisodeContentId)
            .firstNotNullOfOrNull { EpisodeRange.rowFor(episodes, it) }
        // The route's target applies only to its initial season load. If stale
        // metadata names an episode outside that season, fall back normally
        // instead of unexpectedly selecting it after a later manual chip tap.
        pendingInitialEpisodeContentId = null
        pendingPlayedEpisodeContentId = null
        val firstEpisode = episodes.first().takeIf { it.seasonNumber == pendingFirstEpisodeOfSeason }
        pendingFirstEpisodeOfSeason = null
        val preferred = routedEpisode ?: firstEpisode ?: episodes.firstOrNull {
            (it.userData?.positionSeconds ?: 0.0) > 0.0 && it.userData?.played != true
        } ?: episodes.firstOrNull { it.userData?.played != true }
            ?: episodes.first()
        _uiState.update {
            it.copy(
                selectedEpisodeContentId = preferred.contentId,
                selectedEpisodeDetail = null,
                isLoadingSelectedEpisodeDetail = false,
                selectedVersionIndex = 0,
                selectedAudioIndex = 0,
                selectedSubtitleIndex = -1,
                hasExplicitVersionSelection = false,
                selectedEditionId = null,
                hasExplicitAudioSelection = false,
                hasExplicitSubtitleSelection = false,
            )
        }
    }

    private fun loadEpisodes(
        seriesId: String,
        seasonNumber: Int,
        seasonsForDownloadRollup: List<Season>? = null,
        forceRefresh: Boolean = false,
        preferPrefetched: Boolean = false,
        fresh: Boolean = false,
    ) {
        episodeRebuildGenerations[seasonNumber] = (episodeRebuildGenerations[seasonNumber] ?: 0L) + 1
        episodeLoadJob?.cancel()
        val cachedEpisodes = _uiState.value.episodesBySeason[seasonNumber]
        if (!forceRefresh && cachedEpisodes != null) {
            loadedSeasonNumber = seasonNumber
            _uiState.update {
                it.copy(
                    selectedSeasonNumber = seasonNumber,
                    episodes = cachedEpisodes,
                    isLoadingEpisodes = false,
                    failedEpisodeSeasonNumber = null,
                )
            }
            ensureSeriesEpisodeSelection(cachedEpisodes)
            seasonsForDownloadRollup?.let { seasons ->
                loadAllEpisodeFileIds(
                    seriesId = seriesId,
                    seasons = seasons,
                    seedEpisodes = cachedEpisodes,
                    skipSeasonNumber = seasonNumber,
                )
            }
            if (seasonNumber in staleSeasonNumbers) {
                loadEpisodes(seriesId, seasonNumber, forceRefresh = true, fresh = true)
            }
            return
        }
        val descriptionRevision = episodeDescriptionRevisions[seasonNumber] ?: 0L
        episodeLoadJob = viewModelScope.launch {
            _uiState.update {
                it.copy(
                    isLoadingEpisodes = true,
                    failedEpisodeSeasonNumber = null,
                    episodes = if (it.selectedSeasonNumber == seasonNumber) {
                        cachedEpisodes.orEmpty()
                    } else {
                        it.episodes
                    },
                )
            }
            val result = if (!forceRefresh && preferPrefetched) {
                catalogRepository.getEpisodesForPrefetch(seriesId, seasonNumber, libraryId = libraryId)
            } else {
                catalogRepository.getEpisodes(seriesId, seasonNumber, libraryId = libraryId, fresh = fresh)
            }
            when (result) {
                is ApiResult.Success -> {
                    val episodes = withLocalProgress(result.data.episodes)
                    loadedSeasonNumber = seasonNumber
                    staleSeasonNumbers -= seasonNumber
                    episodeRebuildGenerations[seasonNumber] = (episodeRebuildGenerations[seasonNumber] ?: 0L) + 1
                    _uiState.update {
                        val current = it.episodesBySeason[seasonNumber].orEmpty().associateBy { row -> row.contentId }
                        val rows = if (descriptionRevision != (episodeDescriptionRevisions[seasonNumber] ?: 0L)) {
                            episodes.map { row -> current[row.contentId]?.let(row::withTranslatedDescription) ?: row }
                        } else episodes
                        val cache = it.episodesBySeason + (seasonNumber to rows)
                        // A route's episode is selected before its season loads, so
                        // its detail can arrive first. Give it the row's description,
                        // as a detail loaded after the rows gets.
                        val selectedRow = rows.firstOrNull { row -> row.contentId == it.selectedEpisodeContentId }
                        it.copy(
                            isLoadingEpisodes = false,
                            episodesBySeason = cache,
                            episodes = if (it.selectedSeasonNumber == seasonNumber) rows else it.episodes,
                            selectedEpisodeDetail = selectedRow?.let { row -> it.selectedEpisodeDetail?.withEpisodeDescription(row) }
                                ?: it.selectedEpisodeDetail,
                        )
                    }
                    ensureSeriesEpisodeSelection(episodes)
                    seasonsForDownloadRollup?.let { seasons ->
                        loadAllEpisodeFileIds(
                            seriesId = seriesId,
                            seasons = seasons,
                            seedEpisodes = episodes,
                            skipSeasonNumber = seasonNumber,
                        )
                    }
                }
                // Failed season switch: revert the optimistic selection to the
                // season whose episodes are actually on screen. A
                // successful-but-empty season keeps the new selection (empty state).
                is ApiResult.Error, is ApiResult.NetworkError -> {
                    _uiState.update {
                        val fallbackSeasonNumber = loadedSeasonNumber ?: it.selectedSeasonNumber
                        // A season that has left the library keeps its cached
                        // rows, but their files are gone: it shows only gap cards.
                        val fallbackEpisodes = if (SeasonPicker.selectsUnavailableSeason(it.seasons, fallbackSeasonNumber)) {
                            emptyList()
                        } else {
                            it.episodesBySeason[fallbackSeasonNumber].orEmpty()
                        }
                        it.copy(
                            isLoadingEpisodes = false,
                            failedEpisodeSeasonNumber = seasonNumber,
                            selectedSeasonNumber = fallbackSeasonNumber,
                            episodes = fallbackEpisodes,
                        )
                    }
                    // The switch cleared the selection; the season it returns to needs one.
                    ensureSeriesEpisodeSelection(_uiState.value.episodes)
                    seasonsForDownloadRollup?.let { loadAllEpisodeFileIds(seriesId, it) }
                }
            }
        }
    }

    private val episodeDescriptionRevisions = mutableMapOf<Int, Long>()
    private val episodeRebuildGenerations = mutableMapOf<Int, Long>()

    private fun cacheEpisodes(
        seasonNumber: Int,
        episodes: List<EpisodeListItem>,
        descriptionRevision: Long,
    ) {
        episodeRebuildGenerations[seasonNumber] = (episodeRebuildGenerations[seasonNumber] ?: 0L) + 1
        _uiState.update {
            val current = it.episodesBySeason[seasonNumber].orEmpty().associateBy { row -> row.contentId }
            val rows = if (descriptionRevision != (episodeDescriptionRevisions[seasonNumber] ?: 0L)) {
                episodes.map { row -> current[row.contentId]?.let(row::withTranslatedDescription) ?: row }
            } else episodes
            val cache = it.episodesBySeason + (seasonNumber to rows)
            it.copy(
                episodesBySeason = cache,
                episodes = if (it.showsEpisodesOf(seasonNumber)) rows else it.episodes,
            )
        }
    }

    private fun cacheTranslatedEpisodes(seasonNumber: Int, fresh: List<EpisodeListItem>) {
        episodeDescriptionRevisions[seasonNumber] = (episodeDescriptionRevisions[seasonNumber] ?: 0L) + 1
        _uiState.update { state ->
            val current = state.episodesBySeason[seasonNumber].orEmpty().associateBy { it.contentId }
            val merged = fresh.map { row -> current[row.contentId]?.withTranslatedDescription(row) ?: row }
            val selected = merged.firstOrNull { it.contentId == state.selectedEpisodeContentId }
            state.copy(
                episodesBySeason = state.episodesBySeason + (seasonNumber to merged),
                episodes = if (state.showsEpisodesOf(seasonNumber)) merged else state.episodes,
                selectedEpisodeDetail = selected?.let { state.selectedEpisodeDetail?.withEpisodeDescription(it) }
                    ?: state.selectedEpisodeDetail,
            )
        }
    }

    /** [live] false: [detail] is a stored copy or the one on screen, not an answer the server just gave. */
    private suspend fun withLocalProgress(detail: ItemDetail, live: Boolean = true): ItemDetail =
        if (detail.isBook) {
            withLocalEditionProgress(detail, live)
        } else if (isAudiobookItemType(detail.type)) {
            detail.copy(userData = personalDataRepository.audiobookUserData(detail.contentId, detail.userData, live))
        } else {
            applyLocalPlaybackProgress(detail, userItemState.localPlaybackProgress(detail.contentId))
        }

    /**
     * A book with each edition where this device last left it, when that is newer
     * than the server's answer: the player or the reader has just closed, or
     * the person listened or read offline.
     */
    private suspend fun withLocalEditionProgress(book: ItemDetail, live: Boolean): ItemDetail {
        val editions = book.book?.editions.orEmpty()
        return editions.fold(book) { page, edition ->
            if (edition.isAudiobook) {
                val shown = page.asEdition(edition).userData
                val newest = personalDataRepository.audiobookUserData(edition.contentId, shown, live)
                if (newest == shown) page else page.withEdition(edition.contentId) { it.withUserData(newest) }
            } else {
                val newest = withWaitingPage(edition)
                if (newest == edition) page else page.withEdition(edition.contentId) { newest }
            }
        }
    }

    /** An ebook with a page turned to here that still waits to be sent. Where any other opens, [loadEbookPlaces] asks. */
    private suspend fun withWaitingPage(ebook: BookEdition): BookEdition {
        val turn = userItemState.lastEbookTurn(ebook.contentId)?.takeIf { it.waits }
        if (turn != null) return ebook.openingAt(turn.place)
        // The server's answer doesn't name the file: the page keeps the one it shows until that is known again.
        val shownFileId = _uiState.value.detail?.edition(ebook.contentId)?.lastReadFileId
        return ebook.copy(lastReadFileId = ebook.lastReadFileId ?: shownFileId)
    }

    /**
     * Asks where the ebooks of this book open, all at once. The page is on
     * screen already: only what its Read button says waits for this.
     */
    private fun loadEbookPlaces(book: ItemDetail) {
        ebookPlacesJob?.cancel()
        ebookPlacesJob = viewModelScope.launch {
            for (ebook in book.book?.editions.orEmpty().filter { it.isEbook }) launch {
                val wasRead = ebook.lastUsedAt != null || userItemState.lastEbookTurn(ebook.contentId) != null
                if (!wasRead) return@launch
                val last = ebookPlaces.last(ebook.contentId) ?: return@launch
                _uiState.update { state ->
                    state.copy(detail = state.detail?.withEdition(ebook.contentId) { it.openingAt(last.place) })
                }
            }
        }
    }

    private fun BookEdition.openingAt(place: EbookPlace?): BookEdition =
        withReadProgress(place?.progress ?: 0.0).copy(lastReadFileId = place?.fileId)

    private suspend fun withLocalProgress(episodes: List<EpisodeListItem>): List<EpisodeListItem> {
        if (episodes.isEmpty()) return episodes
        val progress = userItemState.localPlaybackProgressForContent(episodes.map { it.contentId })
        if (progress.isEmpty()) return episodes
        return episodes.map { episode -> applyLocalPlaybackProgress(episode, progress[episode.contentId]) }
    }

    /**
     * Toggles the favorite state for this item.
     */
    fun toggleFavorite() {
        val intent = personalDataRepository.memberships.begin(titleId, org.siloserver.silo.repository.port.MembershipPort.Kind.FAVORITE, !uiState.value.isFavorite)
        viewModelScope.launch { personalDataRepository.memberships.perform(intent) }
    }

    /** Who is rating; take it when the viewer opens the stars. */
    fun ratingOwner(): TitleRatings.Owner = ratings.owner()

    /** Rates the title [score] (1 to 10) for [owner], or removes the rating with null. */
    fun rate(score: Int?, owner: TitleRatings.Owner) = ratings.rate(titleId, score, owner)

    /** The failure on show was shown. */
    fun dismissRatingFailure(failure: TitleRatings.Failure) = ratings.dismissFailure(titleId, failure)

    fun selectVersion(index: Int) {
        _uiState.update {
            it.copy(
                selectedVersionIndex = index,
                selectedAudioIndex = 0,
                selectedSubtitleIndex = -1,
                hasExplicitVersionSelection = true,
                hasExplicitAudioSelection = false,
                hasExplicitSubtitleSelection = false,
            )
        }
        // Restore any saved audio/subtitle override for the newly-selected file.
        seedPersistedTrackSelection()
    }

    /** Picks an edition: Version goes back to Auto within it, which clears the
     *  version pin and, like [selectVersion], the file-specific track picks. */
    fun selectEdition(editionId: String) {
        _uiState.update { it.copy(selectedEditionId = editionId) }
        selectAutoVersion()
    }

    /** Back to Auto — clears the version override and, like [selectVersion],
     *  the file-specific audio/subtitle overrides with it. */
    fun selectAutoVersion() {
        _uiState.update {
            it.copy(
                selectedVersionIndex = 0,
                selectedAudioIndex = 0,
                selectedSubtitleIndex = -1,
                hasExplicitVersionSelection = false,
                hasExplicitAudioSelection = false,
                hasExplicitSubtitleSelection = false,
            )
        }
        seedPersistedTrackSelection()
    }

    /**
     * [version] is the file the selector lists tracks for (the displayed
     * version; on a series page, the selected episode's), so a pick is
     * described from the track the viewer saw.
     */
    fun selectAudioTrack(index: Int, version: FileVersion? = null) {
        _uiState.update {
            it.copy(
                selectedAudioIndex = index,
                hasExplicitAudioSelection = true,
            )
        }
        persistAudioSelection()
        rememberSeriesAudioChoice(index, version)
    }

    /** Back to Auto — playback follows the profile's audio defaults again. */
    fun selectAutoAudioTrack() {
        _uiState.update {
            it.copy(
                selectedAudioIndex = 0,
                hasExplicitAudioSelection = false,
            )
        }
        persistAudioSelection()
        rememberSeriesAudioChoice(null, null)
    }

    fun selectSubtitle(index: Int, version: FileVersion? = null) {
        _uiState.update {
            it.copy(
                selectedSubtitleIndex = index,
                hasExplicitSubtitleSelection = true,
                subtitleSource = DetailSubtitleSource.Picked,
            )
        }
        persistSubtitleSelection()
        rememberSeriesSubtitleChoice(index, version)
    }

    /** Back to Auto — distinct from an explicit -1 ("Off") selection. */
    fun selectAutoSubtitle() {
        _uiState.update {
            it.copy(
                selectedSubtitleIndex = -1,
                hasExplicitSubtitleSelection = false,
            )
        }
        persistSubtitleSelection()
        rememberSeriesSubtitleChoice(null, null)
    }

    /**
     * The item a pick on this page belongs to: the selected episode on a
     * series page, else the page's own movie or episode. Null for anything
     * else (an extra, a book), whose picks are not remembered.
     */
    private fun trackChoiceTarget(state: ItemDetailUiState): Pair<ItemDetail, String>? {
        val detail = state.selectedEpisodeDetail ?: state.detail ?: return null
        if (detail.type != "movie" && detail.type != "episode" && detail.type != "series") return null
        val key = org.siloserver.silo.model.playback.seriesTrackChoiceKey(detail.seriesId, detail.contentId) ?: return null
        return detail to key
    }

    private fun trackChoiceVersion(state: ItemDetailUiState, detail: ItemDetail, version: FileVersion?): FileVersion? =
        version ?: displayedVersion(state, detail)

    /** The quality preference the page resolves Auto with; the screen reports it. */
    private var preferredQuality: String? = null

    fun onPreferredQualityChanged(quality: String?) {
        if (quality == preferredQuality) return
        val state = _uiState.value
        // On a series page the selectors show the selected episode's files.
        val target = state.selectedEpisodeDetail ?: state.detail
        val shownBefore = target?.let { displayedVersion(state, it)?.fileId }
        preferredQuality = quality
        val shownAfter = target?.let { displayedVersion(state, it)?.fileId }
        // Track picks belong to a file: when Auto now shows another file, start
        // that file's tracks over from what was saved for it.
        if (shownAfter != shownBefore) {
            _uiState.update {
                it.copy(
                    selectedAudioIndex = 0,
                    selectedSubtitleIndex = -1,
                    hasExplicitAudioSelection = false,
                    hasExplicitSubtitleSelection = false,
                )
            }
            seedPersistedTrackSelection()
        }
    }

    /**
     * The file the page shows for [detail]: the pinned one, else Auto within
     * the current edition, as the screen resolves it. Track picks are saved
     * and restored against this file.
     */
    private fun displayedVersion(state: ItemDetailUiState, detail: ItemDetail): FileVersion? =
        if (state.hasExplicitVersionSelection) {
            detail.versions.getOrNull(state.selectedVersionIndex)
        } else {
            val progress = state.displayUserData(detail)
            selectDetailPlaybackVersion(
                versions = detail.versions,
                variants = detail.playbackVariants,
                pinnedFileId = null,
                editionId = state.selectedEditionId,
                lastFileId = progress?.lastFileId,
                lastEditionKey = progress?.lastEditionKey,
                inProgress = progress.hasResumePoint,
                preferredQuality = preferredQuality,
            )
        }

    /**
     * A pick here applies to the whole series (or the movie) and the
     * profile's other devices, like a pick in the player: a track or Off
     * ([ordinal] -1) is saved on the server, and Auto (null) deletes it.
     */
    private fun rememberSeriesSubtitleChoice(ordinal: Int?, version: FileVersion?) {
        val writer = seriesTrackChoiceWriter ?: return
        val owner = detailOwner ?: return
        val state = _uiState.value
        val (detail, key) = trackChoiceTarget(state) ?: return
        val choice = when (ordinal) {
            null -> null
            -1 -> org.siloserver.silo.model.playback.SeriesSubtitleChoice.Off
            else -> {
                val tracks = trackChoiceVersion(state, detail, version)?.subtitleTracks.orEmpty()
                val track = tracks.getOrNull(ordinal) ?: return
                val selectionIndex = org.siloserver.silo.model.playback.combinedSubtitleSelectionIndexes(tracks)
                    .getOrNull(ordinal) ?: return
                org.siloserver.silo.model.playback.SeriesSubtitleChoice.of(track, selectionIndex)
            }
        }
        _uiState.update {
            it.copy(
                pickedSeriesSubtitleChoices = it.pickedSeriesSubtitleChoices +
                    (key to org.siloserver.silo.model.playback.PendingSeriesSubtitleChoice(choice)),
                pickedSubtitleBaselines = it.pickedSubtitleBaselines +
                    (key to org.siloserver.silo.model.playback.PickedSubtitleBaseline.of(detail)),
            )
        }
        viewModelScope.launch { writer.saveSubtitle(key, choice, owner) }
    }

    /** [rememberSeriesSubtitleChoice] for audio: a track is saved, Auto (null) deletes it. */
    private fun rememberSeriesAudioChoice(ordinal: Int?, version: FileVersion?) {
        val writer = seriesTrackChoiceWriter ?: return
        val owner = detailOwner ?: return
        val state = _uiState.value
        val (detail, key) = trackChoiceTarget(state) ?: return
        val choice = ordinal?.let {
            org.siloserver.silo.model.playback.SeriesAudioChoice.of(
                trackChoiceVersion(state, detail, version)?.audioTracks.orEmpty(),
                it,
            ) ?: return
        }
        _uiState.update {
            it.copy(
                pickedSeriesAudioChoices = it.pickedSeriesAudioChoices +
                    (key to org.siloserver.silo.model.playback.PendingSeriesAudioChoice(choice)),
                pickedAudioBaselines = it.pickedAudioBaselines +
                    (key to org.siloserver.silo.model.playback.PickedAudioBaseline.of(detail)),
            )
        }
        viewModelScope.launch { writer.saveAudio(key, choice, owner) }
    }

    /**
     * Persist the current subtitle override for the selected version's file,
     * so it survives leaving and re-opening the detail page (and lines up
     * with the player, which records the same fingerprints against the same
     * port). Auto (no explicit pick) writes null to clear any prior override;
     * an explicit "Off" writes the shared off sentinel; a concrete pick writes
     * the catalog track's fingerprint. Keyed on (contentId, fileId) — different
     * versions carry independent selections, matching [selectVersion]'s reset.
     *
     * Audio is saved apart ([persistAudioSelection]): the other row may show a
     * restored track, and the player may have saved a newer one since.
     */
    private fun persistSubtitleSelection() {
        val state = _uiState.value
        val detail = state.detail ?: return
        val version = displayedVersion(state, detail) ?: return
        val fingerprint = when {
            !state.hasExplicitSubtitleSelection -> null
            state.selectedSubtitleIndex == -1 -> SUBTITLE_OFF_FINGERPRINT
            else -> version.subtitleTracks.orEmpty()
                .getOrNull(state.selectedSubtitleIndex)
                ?.let(::subtitleTrackFingerprint)
        }
        viewModelScope.launch {
            userItemState.recordSubtitleTrackSelection(detail.contentId, version.fileId, fingerprint)
        }
    }

    /** [persistSubtitleSelection] for audio, which has no Off. */
    private fun persistAudioSelection() {
        val state = _uiState.value
        val detail = state.detail ?: return
        val version = displayedVersion(state, detail) ?: return
        val fingerprint = version.audioTracks.orEmpty()
            .getOrNull(state.selectedAudioIndex)
            ?.takeIf { state.hasExplicitAudioSelection }
            ?.let(::audioTrackFingerprint)
        viewModelScope.launch {
            userItemState.recordAudioTrackSelection(detail.contentId, version.fileId, fingerprint)
        }
    }

    /**
     * Seed the audio/subtitle selectors from a previously persisted override
     * for the selected version's file, so re-opening the detail page restores
     * what the user last chose. Fingerprints map back to the catalog list via
     * the shared resolvers (Off -> -1). Only applies a dimension when a saved
     * fingerprint actually matches a current track, leaving Auto otherwise.
     */
    private fun seedPersistedTrackSelection() {
        val state = _uiState.value
        val detail = state.detail ?: return
        val version = displayedVersion(state, detail) ?: return
        viewModelScope.launch {
            val saved = userItemState.localTrackSelection(detail.contentId, version.fileId) ?: return@launch
            // The series choice on the server outranks this device's per-file
            // memory; the player starts from it when nothing is picked here.
            // A choice still waiting to land outranks the server's older one.
            val key = org.siloserver.silo.model.playback.seriesTrackChoiceKey(detail.seriesId, detail.contentId)
            val pendingSubtitle = key?.let { seriesTrackChoiceWriter?.pendingSubtitle(it) }
            val pendingAudio = key?.let { seriesTrackChoiceWriter?.pendingAudio(it) }
            val subtitleTracks = version.subtitleTracks.orEmpty()
            val subtitleMemory = org.siloserver.silo.model.playback.localSubtitleMemoryForSeriesChoice(
                localPreference = saved.subtitleFingerprint,
                serverChoiceKnown = true,
                signature = detail.withPendingSeriesSubtitleChoice(pendingSubtitle).effectiveSubtitleTrackSignature,
                candidates = org.siloserver.silo.model.playback.catalogAutoSubtitleCandidates(subtitleTracks),
                effectiveMode = detail.withPendingSeriesSubtitleChoice(pendingSubtitle).effectiveSubtitleMode,
                resetToAuto = key?.let { seriesTrackChoiceWriter?.subtitleResetToAuto(it) } == true,
            )
            // This page saves a track's plain fingerprint, the player a typed identity.
            val earlierPick = resolveSubtitleTrackOrdinal(subtitleTracks, subtitleMemory)
            val subtitleOrdinal = earlierPick
                ?: resolveCatalogSubtitlePreferenceOrdinal(subtitleTracks, subtitleMemory)
            val restoredSource = if (earlierPick != null) DetailSubtitleSource.PickedEarlier
                else DetailSubtitleSource.SavedByPlayer
            // Likewise for audio: the memory only restores the track the
            // server's effective answer (the series choice) already names.
            val audioTracks = version.audioTracks.orEmpty()
            val audioOrdinal = resolveAudioTrackOrdinal(
                audioTracks,
                org.siloserver.silo.model.playback.localAudioMemoryForSeriesChoice(
                    localFingerprint = saved.audioFingerprint,
                    tracks = audioTracks,
                    serverOrdinal = version.withPendingSeriesAudioChoice(pendingAudio).effectiveAudioTrackIndex,
                    resetToAuto = pendingAudio != null && pendingAudio.choice == null,
                ),
            )
            if (subtitleOrdinal == null && audioOrdinal == null) return@launch
            _uiState.update {
                // The ordinals were resolved against `version`; if the user
                // switched versions while this suspended, they'd index into the
                // wrong track list — leave the new version untouched.
                if (it.detail?.let { current -> displayedVersion(it, current) }?.fileId != version.fileId) {
                    return@update it
                }
                // Don't clobber a pick the user already made this session.
                it.copy(
                    selectedSubtitleIndex = if (it.hasExplicitSubtitleSelection) it.selectedSubtitleIndex
                    else subtitleOrdinal ?: it.selectedSubtitleIndex,
                    hasExplicitSubtitleSelection = it.hasExplicitSubtitleSelection || subtitleOrdinal != null,
                    subtitleSource = if (it.hasExplicitSubtitleSelection) it.subtitleSource else restoredSource,
                    selectedAudioIndex = if (it.hasExplicitAudioSelection) it.selectedAudioIndex
                    else audioOrdinal ?: it.selectedAudioIndex,
                    hasExplicitAudioSelection = it.hasExplicitAudioSelection || audioOrdinal != null,
                )
            }
        }
    }

    /**
     * Fire (or auto-fire once, when [auto] is set) the description
     * translation for the loaded item, then poll detail until the server
     * clears `pending_translation_language` — the refetch delivers the
     * translated overview into uiState.
     */
    fun translateDescription(auto: Boolean = false) {
        val detail = _uiState.value.detail ?: return
        val target = detail.pendingTranslationLanguage ?: return
        if (auto && !descriptionTranslation.claimAutoFire(detail.contentId, target)) return
        descriptionTranslation.resetFailure()
        viewModelScope.launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
            descriptionTranslation.translate(
                contentId = detail.contentId,
                targetLanguage = target,
                refetchPendingLanguage = { owner ->
                    val railRevision = trailers.revision
                    when (val result = metadataAiRepository.refreshDetail(detail.contentId, owner)) {
                        is ApiResult.Success -> {
                            val refreshed = withLocalProgress(result.data)
                            val current = metadataAiRepository.isCurrent(owner)
                            kotlinx.coroutines.currentCoroutineContext().ensureActive()
                            if (current && _uiState.value.detail?.contentId == detail.contentId) {
                                _uiState.update { it.copy(detail = trailers.keepNewerRail(refreshed, railRevision)) }
                                refreshed.pendingTranslationLanguage
                            } else target
                        }
                        else -> target // transient refetch failure: keep polling
                    }
                },
                onTranslated = { },
                asked = !auto,
            )
        }
    }

    /**
     * Translates the shown season's episode descriptions when its rows report
     * one missing, then re-reads the episodes until none does. [auto], the
     * server's `auto` on-view mode, starts it once per (season, language).
     */
    fun translateShownSeasonEpisodes(auto: Boolean = true) {
        val state = _uiState.value
        val detail = state.detail ?: return
        val seriesId = if (detail.type == "series") detail.contentId else detail.seriesId ?: return
        val seasonNumber = state.selectedSeasonNumber
        val (season, target) = state.missingSeasonTranslation() ?: return
        // A season switched to while another season's job polls is retried
        // when that job ends (below), rather than latched as already fired.
        if (auto && !episodeTranslation.claimAutoFire(season.contentId, target)) return
        // A request made here beats the job of a season the viewer has left.
        if (!auto && episodeTranslation.translatingContentId.value != season.contentId) episodeTranslation.stop()
        episodeTranslation.resetFailure()
        viewModelScope.launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
            episodeTranslation.translate(
                contentId = season.contentId,
                targetLanguage = target,
                refetchPendingLanguage = { owner ->
                    val rebuildGeneration = episodeRebuildGenerations[seasonNumber] ?: 0L
                    when (
                        val result = catalogRepository.getEpisodes(
                            seriesId,
                            seasonNumber,
                            libraryId = libraryId,
                            fresh = true,
                        )
                    ) {
                        is ApiResult.Success -> if (metadataAiRepository.isCurrent(owner)) {
                            val episodes = withLocalProgress(result.data.episodes)
                            kotlinx.coroutines.currentCoroutineContext().ensureActive()
                            if (metadataAiRepository.isCurrent(owner) &&
                                rebuildGeneration == (episodeRebuildGenerations[seasonNumber] ?: 0L)
                            ) {
                                cacheTranslatedEpisodes(seasonNumber, episodes)
                                episodes.pendingEpisodeTranslationLanguage()
                            } else target
                        } else {
                            target
                        }
                        else -> target // transient refetch failure: keep polling
                    }
                },
                onTranslated = {},
                onQuiet = ::translateDeferredSeason,
                asked = !auto,
            )
            translateDeferredSeason()
        }
    }

    /** The shown season, and the language its rows still lack a description in. */
    private fun ItemDetailUiState.missingSeasonTranslation(): Pair<Season, String>? {
        val season = seasons.firstOrNull { it.seasonNumber == selectedSeasonNumber } ?: return null
        val language = episodes.filter { it.seasonNumber == selectedSeasonNumber }.pendingEpisodeTranslationLanguage()
        return language?.let { season to it }
    }

    /** The Translate action: the title's own description and the shown season's episodes, whichever is missing. */
    fun translateDescriptions() {
        translateDescription()
        if (_uiState.value.detail?.type == "series") translateShownSeasonEpisodes(auto = false)
    }

    /** The season switched to while another season's job still showed its status. */
    private fun translateDeferredSeason() {
        if (episodeTranslation.takeDeferredAuto()) translateShownSeasonEpisodes()
    }

    /**
     * The page is away: stop reading for translations. When it is back, the
     * page starts an automatic one again, and [resumeTranslations] one the
     * viewer asked for.
     */
    private fun stopTranslations() {
        descriptionTranslation.stop()
        episodeTranslation.stop()
    }

    private fun resumeTranslations() {
        val detail = _uiState.value.detail ?: return
        val season = _uiState.value.missingSeasonTranslation()
        viewModelScope.launch {
            if (descriptionTranslation.takeInterrupted(detail.contentId, detail.pendingTranslationLanguage)) translateDescription()
            if (season != null && episodeTranslation.takeInterrupted(season.first.contentId, season.second)) {
                translateShownSeasonEpisodes(auto = false)
            }
        }
    }

    /**
     * Toggles the watchlist state for this item.
     */
    fun toggleWatchlist() {
        val intent = personalDataRepository.memberships.begin(titleId, org.siloserver.silo.repository.port.MembershipPort.Kind.WATCHLIST, !uiState.value.isInWatchlist)
        viewModelScope.launch { personalDataRepository.memberships.perform(intent) }
    }

    /**
     * Marks one edition of the book finished, or not: the book's own ID would
     * mark the edition its button opens, and the one being listened to would
     * lose its place.
     */
    fun toggleEditionFinished(editionId: String) {
        if (!stillThere(editionId)) return
        val shown = _uiState.value.detail?.withFinishedMarks(editionMarks.pending.value)?.edition(editionId) ?: return
        editionMarks.set(editionId, watched = !shown.played)
    }

    fun toggleWatched() {
        val currentDetail = _uiState.value.detail ?: return
        val previous = currentDetail.userData
        val target = previous?.played != true
        val generation = ++watchedMutationGeneration
        val isSeries = currentDetail.type == "series"
        if (isSeries) seasonsRefreshGeneration++
        val episodeGenerationsAtStart = episodeWatchedMutationGenerations.toMap()
        val admittedAtMs = System.currentTimeMillis()
        updateOwnUserData { it.withPlayed(target) }
        val writeIntent = personalDataRepository.beginWatched(contentId, target)
        viewModelScope.launch {
            val writeResult = personalDataRepository.performPersonalWrite(writeIntent)
            if (!personalDataRepository.isCurrent(writeIntent)) return@launch
            when (writeResult) {
                // The server applied a series change to every episode; re-read
                // the seasons and episodes so their checkmarks follow.
                is ApiResult.Success -> if (isSeries) {
                    // Episodes written on their own since this began keep that state:
                    // any successful write since, or a newer write that has not failed.
                    val changedSince = episodeWatchedMutationGenerations
                        .filter { (id, generation) ->
                            (succeededEpisodeWatchedGenerations[id] ?: 0) > (episodeGenerationsAtStart[id] ?: 0) ||
                                (episodeGenerationsAtStart[id] != generation && failedEpisodeWatchedGenerations[id] != generation)
                        }
                        .keys
                    updateSeasonPlayedState(seasonNumber = null, played = target, skipEpisodeIds = changedSince)
                    val loaded = _uiState.value.episodesBySeason
                    userItemState.clearLocalPlaybackProgressBefore(
                        loaded.values.flatten().map { it.contentId },
                        admittedAtMs,
                        writeIntent.identityGeneration,
                    )
                    refreshAfterSeasonWatchedChange(currentDetail.contentId, changedSeasonNumber = null)
                    // Seasons not loaded yet are read after the visible refresh starts.
                    val unloaded = _uiState.value.seasons.map { it.seasonNumber }.filter { it !in loaded }
                    userItemState.clearLocalPlaybackProgressBefore(
                        unloaded.flatMap { seasonEpisodeIds(currentDetail.contentId, it) },
                        admittedAtMs,
                        writeIntent.identityGeneration,
                    )
                }
                else -> if (generation == watchedMutationGeneration) {
                    if (isSeries) failedSeriesWatchedGeneration = generation
                    updateOwnUserData { it.withoutPlayed(target, previous) }
                }
            }
            // The box set row's watched badges follow the write.
            if (writeResult is ApiResult.Success && !isSeries) loadBoxSet(currentDetail)
        }
    }

    /**
     * Marks every episode of [season] from its chip or the series overflow
     * menu. The server applies the change to the season's episodes.
     */
    fun setSeasonWatched(season: Season, watched: Boolean) {
        val state = _uiState.value
        val detail = state.detail ?: return
        if (detail.type != "series") return
        val seriesId = detail.contentId
        val seasonNumber = season.seasonNumber
        val previousSeason = state.seasons.firstOrNull { it.seasonNumber == seasonNumber } ?: return
        val previousEpisodes = state.episodesBySeason[seasonNumber]
        val episodeGenerationsAtStart = episodeWatchedMutationGenerations.toMap()
        val admittedAtMs = System.currentTimeMillis()

        val seriesGenerationAtStart = watchedMutationGeneration
        val generation = (seasonWatchedMutationGenerations[seasonNumber] ?: 0) + 1
        seasonWatchedMutationGenerations[seasonNumber] = generation
        // A season list read already in flight predates this change.
        seasonsRefreshGeneration++
        updateSeasonPlayedState(seasonNumber, watched)
        val writeIntent = personalDataRepository.beginWatched(season.contentId, watched)
        viewModelScope.launch {
            val writeResult = personalDataRepository.performPersonalWrite(writeIntent)
            if (!personalDataRepository.isCurrent(writeIntent)) return@launch
            if (seasonWatchedMutationGenerations[seasonNumber] != generation) return@launch
            when (writeResult) {
                is ApiResult.Success -> {
                    // Both lists in case the cached page changed while the write was pending.
                    val episodeIds = (_uiState.value.episodesBySeason[seasonNumber].orEmpty() + previousEpisodes.orEmpty())
                        .map { it.contentId }
                        .distinct()
                        .ifEmpty { seasonEpisodeIds(seriesId, seasonNumber) }
                    userItemState.clearLocalPlaybackProgressBefore(episodeIds, admittedAtMs, writeIntent.identityGeneration)
                    refreshAfterSeasonWatchedChange(seriesId, seasonNumber)
                }
                // A series write since this one began (and not failed) also
                // covers this season; the snapshot is stale, so re-read the server.
                else -> if (watchedMutationGeneration != seriesGenerationAtStart &&
                    failedSeriesWatchedGeneration != watchedMutationGeneration
                ) {
                    refreshAfterSeasonWatchedChange(seriesId, changedSeasonNumber = null)
                } else {
                    restoreSeasonPlayedState(
                        previousSeason,
                        previousEpisodes,
                        episodeGenerationsAtStart,
                    )
                }
            }
        }
    }

    /**
     * Applies a season ([seasonNumber]) or whole-series (null) watched change to
     * the loaded seasons and episodes. Like the server, both marking and
     * unmarking clear an episode's resume point, so a failed follow-up read
     * cannot leave Resume offering the old position.
     */
    private fun updateSeasonPlayedState(
        seasonNumber: Int?,
        played: Boolean,
        skipEpisodeIds: Set<String> = emptySet(),
    ) {
        fun EpisodeListItem.updated(): EpisodeListItem = if (contentId in skipEpisodeIds) this else copy(
            userData = (userData ?: LeafItemUserData()).copy(
                played = played,
                isInProgress = false,
                positionSeconds = null,
            ),
        )
        fun matches(number: Int) = seasonNumber == null || number == seasonNumber
        _uiState.update { state ->
            state.copy(
                seasons = state.seasons.map { season ->
                    if (!matches(season.seasonNumber)) season else season.copy(
                        userData = (season.userData ?: SeasonUserData()).copy(played = played),
                    )
                },
                episodes = if (matches(state.selectedSeasonNumber)) {
                    state.episodes.map { it.updated() }
                } else {
                    state.episodes
                },
                episodesBySeason = state.episodesBySeason.mapValues { (number, episodes) ->
                    if (matches(number)) episodes.map { it.updated() } else episodes
                },
            )
        }
    }

    private fun restoreSeasonPlayedState(
        previousSeason: Season,
        previousEpisodes: List<EpisodeListItem>?,
        episodeGenerationsAtStart: Map<String, Int>,
    ) {
        val seasonNumber = previousSeason.seasonNumber
        // An episode marked on its own while the season write was pending keeps
        // that newer state; only the season write's own change is undone.
        val previousById = previousEpisodes.orEmpty()
            .filter {
                val latest = episodeWatchedMutationGenerations[it.contentId]
                // No episode write admitted since the season write began: restore.
                // Otherwise restore only if none of those writes succeeded and the
                // latest failed, having rolled back to this season's optimistic state.
                val atStart = episodeGenerationsAtStart[it.contentId] ?: 0
                latest == episodeGenerationsAtStart[it.contentId] ||
                    ((succeededEpisodeWatchedGenerations[it.contentId] ?: 0) <= atStart &&
                        failedEpisodeWatchedGenerations[it.contentId] == latest)
            }
            .associateBy { it.contentId }
        fun List<EpisodeListItem>.restored() = map { previousById[it.contentId]?.withTranslatedDescription(it) ?: it }
        _uiState.update { state ->
            val episodesBySeason = if (previousEpisodes != null) {
                state.episodesBySeason.mapValues { (number, episodes) ->
                    if (number == seasonNumber) episodes.restored() else episodes
                }
            } else {
                state.episodesBySeason - seasonNumber
            }
            state.copy(
                seasons = state.seasons.map { if (it.seasonNumber == seasonNumber) previousSeason else it },
                episodes = if (state.selectedSeasonNumber == seasonNumber) state.episodes.restored() else state.episodes,
                episodesBySeason = episodesBySeason,
            )
        }
    }

    /** Episode ids of a season whose page is not loaded; empty if the read fails. */
    private suspend fun seasonEpisodeIds(seriesId: String, seasonNumber: Int): List<String> =
        when (val result = catalogRepository.getEpisodes(seriesId, seasonNumber, libraryId = libraryId, fresh = true)) {
            is ApiResult.Success -> result.data.episodes.map { it.contentId }
            is ApiResult.Error,
            is ApiResult.NetworkError -> emptyList()
        }

    /**
     * Re-reads what a season or series watched change affected: the season
     * list (season watched state), the series hero, and the visible season's
     * episodes. Other seasons' cached episodes are dropped when they may be
     * stale so selecting them later loads fresh checkmarks.
     */
    private fun refreshAfterSeasonWatchedChange(seriesId: String, changedSeasonNumber: Int?) {
        val state = _uiState.value
        val retained = state.episodesBySeason.filterKeys { number ->
            // The loaded page is the fallback if the selected season's reload fails.
            number == state.selectedSeasonNumber || number == loadedSeasonNumber ||
                (changedSeasonNumber != null && number != changedSeasonNumber)
        }
        (state.episodesBySeason.keys - retained.keys).forEach { number ->
            episodeRebuildGenerations[number] = (episodeRebuildGenerations[number] ?: 0L) + 1
        }
        _uiState.update { it.copy(episodesBySeason = retained) }
        // Re-reads the series hero, the season list, and the visible episodes.
        quietRefresh(afterWatchedChange = true)
    }

    /**
     * Replaces the season list (and its watched state) without touching the
     * selection. Only the latest request publishes, and a season watched
     * change bumps the generation so an older read cannot undo it. A selected
     * season the library had none of that the new list holds now has episodes
     * to show, so they load; a selected season the new list no longer holds
     * drops its episodes.
     */
    private fun refreshSeasonsQuietly(seriesId: String, fresh: Boolean = false) {
        val generation = ++seasonsRefreshGeneration
        seasonsRefreshesInFlight++
        seasonsRefreshJob = viewModelScope.launch {
            try {
                refreshSeasons(seriesId, generation, fresh)
            } finally {
                seasonsRefreshesInFlight--
                reconcilePendingUnavailableSelection()
            }
        }
    }

    private fun reconcilePendingUnavailableSelection() {
        if (routeActive && seasonsRefreshesInFlight == 0) {
            pendingUnavailableSeasonNumbers?.let(::reconcileUnavailableSelection)
        }
    }

    private suspend fun refreshSeasons(seriesId: String, generation: Int, fresh: Boolean) {
        when (val result = catalogRepository.getSeasons(seriesId, libraryId = libraryId, fresh = fresh)) {
            is ApiResult.Success -> {
                val seasons = result.data.seasons.sortedForDisplay()
                var gainedSeason: Int? = null
                var lostSeason: Int? = null
                _uiState.update { state ->
                    gainedSeason = null
                    lostSeason = null
                    if (generation != seasonsRefreshGeneration || state.detail?.contentId != seriesId ||
                        seasons.isEmpty()
                    ) {
                        state
                    } else {
                        val next = state.copy(seasons = seasons, seasonsLoadFailed = false)
                        if (state.selectsUnavailableSeason() && !next.selectsUnavailableSeason()) {
                            gainedSeason = state.selectedSeasonNumber
                        } else if (!state.selectsUnavailableSeason() && next.selectsUnavailableSeason()) {
                            lostSeason = state.selectedSeasonNumber
                        }
                        next
                    }
                }
                gainedSeason?.let { loadEpisodes(seriesId, it, forceRefresh = true, fresh = fresh) }
                // Its files are gone: its old episodes, the selected one
                // included, must not stay on screen or come back from a
                // read still under way.
                lostSeason?.let(::showUnavailableSeason)
            }
            // Quiet refresh: on failure keep the season state on screen.
            is ApiResult.Error,
            is ApiResult.NetworkError -> Unit
        }
    }

    /** Marks one episode from the in-page rail without navigating away. */
    fun setEpisodeWatched(episodeContentId: String, watched: Boolean) {
        val state = _uiState.value
        val previous = (state.episodes.firstOrNull { it.contentId == episodeContentId }
            ?: state.episodesBySeason.values.asSequence()
                .flatten()
                .firstOrNull { it.contentId == episodeContentId })
            ?.userData
        if ((previous?.played ?: false) == watched) return
        // One change at a time: a second would roll back to the first one's unconfirmed state.
        if (!pendingEpisodeWatched.add(episodeContentId)) return

        val generation = (episodeWatchedMutationGenerations[episodeContentId] ?: 0) + 1
        episodeWatchedMutationGenerations[episodeContentId] = generation
        updateEpisodeUserData(episodeContentId) { it.withPlayed(watched) }
        val writeIntent = personalDataRepository.beginWatched(episodeContentId, watched)
        viewModelScope.launch {
            val writeResult = try {
                personalDataRepository.performPersonalWrite(writeIntent)
            } finally {
                pendingEpisodeWatched -= episodeContentId
            }
            if (!personalDataRepository.isCurrent(writeIntent)) return@launch
            when (writeResult) {
                // The season's watched state may have flipped with this episode.
                is ApiResult.Success -> {
                    succeededEpisodeWatchedGenerations[episodeContentId] = generation
                    _uiState.value.detail
                        ?.takeIf { it.type == "series" }
                        ?.let { refreshSeasonsQuietly(it.contentId) }
                    // One episode can complete the series, or reopen it. A page
                    // still loading holds an answer from before this change.
                    detailLoadJob?.join()
                    _uiState.value.detail
                        ?.takeIf { it.type == "series" }
                        ?.let { refreshDetailQuietly(it, fresh = true) }
                }
                else -> if (episodeWatchedMutationGenerations[episodeContentId] == generation) {
                    failedEpisodeWatchedGenerations[episodeContentId] = generation
                    updateEpisodeUserData(episodeContentId) { it.withoutPlayed(watched, previous) }
                }
            }
        }
    }

    private fun updateEpisodeUserData(episodeContentId: String, transform: (LeafItemUserData?) -> LeafItemUserData?) {
        fun EpisodeListItem.updated(): EpisodeListItem =
            if (contentId != episodeContentId) this else copy(userData = transform(userData))

        _uiState.update { state ->
            val selectedDetail = state.selectedEpisodeDetail?.let { episodeDetail ->
                if (episodeDetail.contentId != episodeContentId) episodeDetail
                else episodeDetail.copy(userData = transform(episodeDetail.userData))
            }
            val ownDetail = state.detail?.let { itemDetail ->
                if (itemDetail.contentId != episodeContentId) itemDetail
                else itemDetail.copy(userData = transform(itemDetail.userData))
            }
            state.copy(
                detail = ownDetail,
                episodes = state.episodes.map { it.updated() },
                episodesBySeason = state.episodesBySeason.mapValues { (_, episodes) ->
                    episodes.map { it.updated() }
                },
                selectedEpisodeDetail = selectedDetail,
            )
        }
    }

    private fun updateOwnUserData(transform: (LeafItemUserData?) -> LeafItemUserData?) {
        _uiState.update { state ->
            val detail = state.detail ?: return@update state
            state.copy(detail = detail.copy(userData = transform(detail.userData)))
        }
    }
}

/**
 * Watched and unwatched both reset resume progress, as the server does, so
 * spoiler protection sees the reset episode as not started.
 */
internal fun LeafItemUserData?.withPlayed(played: Boolean): LeafItemUserData =
    (this ?: LeafItemUserData()).copy(played = played, isInProgress = false, positionSeconds = null)

/**
 * Undoes a failed [withPlayed] field by field, only where it still shows: a
 * reload's watched state, or progress recorded since the toggle, stays.
 */
internal fun LeafItemUserData?.withoutPlayed(played: Boolean, previous: LeafItemUserData?): LeafItemUserData? {
    if (this == null || this.played != played) return this
    val progressUntouched = isInProgress == false && positionSeconds == null
    return copy(
        played = previous?.played ?: false,
        isInProgress = if (progressUntouched) previous?.isInProgress else isInProgress,
        positionSeconds = if (progressUntouched) previous?.positionSeconds else positionSeconds,
    )
}

/**
 * [detail] as this page's selectors preview it: the series choices picked
 * here laid over the server's effective fields (see
 * [ItemDetailUiState.pickedSeriesSubtitleChoices]).
 */
internal fun ItemDetailUiState.withPickedSeriesChoices(detail: ItemDetail): ItemDetail {
    val key = org.siloserver.silo.model.playback.seriesTrackChoiceKey(detail.seriesId, detail.contentId) ?: return detail
    val subtitle = pickedSeriesSubtitleChoices[key]?.takeIf {
        pickedSubtitleBaselines[key]?.supersededBy(detail) != true
    }
    val audio = pickedSeriesAudioChoices[key]?.takeIf {
        pickedAudioBaselines[key]?.supersededBy(detail) != true
    }
    return detail
        .withPendingSeriesSubtitleChoice(subtitle)
        .withPendingSeriesAudioChoice(audio)
}

/**
 * [profile] as what Auto subtitles fall back to on [detail] (the server's own
 * answer), or null when that is unknown. Right after a pick here goes back to
 * Auto, playback returns to what the server resolves without the pick, which
 * can be a library's setting rather than the profile's. It is the profile's
 * only when the server already answered with the profile's language and mode.
 */
internal fun ItemDetailUiState.autoSubtitleProfile(detail: ItemDetail, profile: Profile?): Profile? {
    val key = org.siloserver.silo.model.playback.seriesTrackChoiceKey(detail.seriesId, detail.contentId) ?: return profile
    val picked = pickedSeriesSubtitleChoices[key] ?: return profile
    if (picked.choice != null || pickedSubtitleBaselines[key]?.supersededBy(detail) == true) return profile
    fun String?.answers(preference: String?) = isNullOrBlank() || equals(preference, ignoreCase = true)
    return profile?.takeIf {
        detail.effectiveSubtitleTrackSignature == null &&
            detail.effectiveSubtitleLanguage.answers(it.subtitleLanguage) &&
            detail.effectiveSubtitleMode.answers(it.subtitleMode)
    }
}
