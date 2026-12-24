package org.siloserver.silo.android.ui.screens.downloads

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.Replay
import androidx.compose.material.icons.outlined.DownloadForOffline
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.navigation.NavController
import dev.chrisbanes.haze.hazeSource
import dev.chrisbanes.haze.rememberHazeState
import org.siloserver.silo.android.ui.components.EmptyStateView
import org.siloserver.silo.android.ui.components.SiloConfirmDialog
import org.siloserver.silo.android.ui.navigation.Route
import org.siloserver.silo.android.ui.navigation.rememberDetailListState
import org.siloserver.silo.android.ui.screens.audiobook.AudiobookPreview
import org.siloserver.silo.android.ui.screens.audiobook.AudiobookSessionViewModel
import org.siloserver.silo.android.ui.screens.audiobook.LocalAudiobookSession
import org.siloserver.silo.android.ui.screens.detail.AdaptiveDetailHero
import org.siloserver.silo.android.ui.screens.detail.CircleActionButton
import org.siloserver.silo.android.ui.screens.detail.DetailFactsList
import org.siloserver.silo.android.ui.screens.detail.DetailLoadingSkeleton
import org.siloserver.silo.android.ui.screens.detail.DetailPageSurface
import org.siloserver.silo.android.ui.screens.detail.DetailScrollState
import org.siloserver.silo.android.ui.screens.detail.DetailTopChrome
import org.siloserver.silo.android.ui.screens.detail.HeaderSettledDp
import org.siloserver.silo.android.ui.screens.detail.HeroMetadata
import org.siloserver.silo.android.ui.screens.detail.PrimaryPillButton
import org.siloserver.silo.android.ui.screens.detail.formatAudioCodecLabel
import org.siloserver.silo.android.ui.screens.detail.formatResolutionLabel
import org.siloserver.silo.android.ui.screens.detail.formatVideoCodecLabel
import org.siloserver.silo.android.ui.screens.watchparty.WatchPartySoloGuardDialog
import org.siloserver.silo.android.ui.screens.watchparty.rememberWatchPartySoloGuard
import org.siloserver.silo.android.ui.theme.SiloBackground
import org.siloserver.silo.android.ui.util.formatBytes
import org.siloserver.silo.android.ui.util.formatClockTime
import org.siloserver.silo.android.ui.util.rememberDominantColor
import org.siloserver.silo.common.R as CommonR
import org.siloserver.silo.common.audiobook.AudiobookText
import org.siloserver.silo.common.i18n.LocaleFormat
import org.siloserver.silo.common.i18n.UiText
import org.siloserver.silo.common.i18n.currentFormatLocale
import org.siloserver.silo.common.i18n.localizedResources
import org.siloserver.silo.common.i18n.text
import org.siloserver.silo.common.ui.components.DeferImagePresentationWhileScrolling
import org.siloserver.silo.common.ui.resumeFraction
import org.siloserver.silo.model.catalog.ItemDetail
import org.siloserver.silo.model.download.DownloadMediaType
import org.siloserver.silo.model.download.DownloadQuality
import java.time.OffsetDateTime
import java.time.ZoneId
import kotlin.math.roundToInt

/**
 * The page of one downloaded movie or audiobook. Everything on it comes from
 * the device, so it opens without a connection; a download made before the
 * backdrop, logo and genres were saved leaves those out.
 */
@Composable
fun OfflineTitleScreen(
    downloadId: String,
    viewModel: DownloadsViewModel,
    onPlay: (item: DownloadItem, startOver: Boolean) -> Unit,
    onBackClick: () -> Unit,
) {
    // Coming back from the player moves the resume point.
    FollowWatchState(viewModel)
    val state by viewModel.uiState.collectAsState()
    val current = state.sections.flatMap { it.entries }.flatMap { it.items() }.firstOrNull { it.id == downloadId }
    // The page keeps its content while it closes after a delete.
    var deleted by remember { mutableStateOf<DownloadItem?>(null) }
    val item = current ?: deleted
    val details by produceState<DownloadTitleDetails?>(null, item?.id, item?.posterUrl) {
        item?.let { value = viewModel.titleDetails(it) }
    }
    val soloGuard = rememberWatchPartySoloGuard()
    val audiobookSession = LocalAudiobookSession.current
    var confirmsDelete by remember { mutableStateOf(false) }
    val artwork = details?.saved
    OfflineDetailPage(
        title = item?.title.orEmpty(),
        artworkUrl = artwork?.backdropUrl ?: item?.posterUrl,
        artworkThumbhash = if (artwork?.backdropUrl != null) artwork.info.backdropThumbhash else item?.posterThumbhash,
        isLoading = if (item == null) state.isLoading else details == null,
        missingText = stringResource(CommonR.string.downloads_offlineDetail_removed).takeIf { item == null },
        onBackClick = onBackClick,
    ) { tint ->
        val shownItem = item ?: return@OfflineDetailPage
        val shownDetails = details ?: return@OfflineDetailPage
        item(contentType = "detail-hero") {
            OfflineTitleHero(
                item = shownItem,
                details = shownDetails,
                tint = tint,
                onPlay = { startOver -> soloGuard.run { onPlay(shownItem, startOver) } },
                onDelete = { confirmsDelete = true },
            )
        }
        item(contentType = "download-facts") {
            Column(modifier = Modifier.padding(top = 32.dp)) {
                DetailFactsList(
                    title = stringResource(CommonR.string.downloads_offlineDetail_section),
                    facts = downloadFacts(shownItem, shownDetails),
                )
            }
        }
    }
    WatchPartySoloGuardDialog(soloGuard)
    if (confirmsDelete && item != null) {
        DeleteDownloadDialog(
            item = item,
            onConfirm = {
                confirmsDelete = false
                deleted = item
                // A book can go on playing under this page; end it at its place before its file goes.
                if (audiobookSession?.active?.value?.request?.contentId == item.contentId) audiobookSession.stop()
                viewModel.removeDownload(item.id)
                onBackClick()
            },
            onDismiss = { confirmsDelete = false },
        )
    }
}

@Composable
private fun OfflineTitleHero(
    item: DownloadItem,
    details: DownloadTitleDetails,
    tint: Color,
    onPlay: (startOver: Boolean) -> Unit,
    onDelete: () -> Unit,
) {
    val sidecar = details.sidecar
    val info = details.saved?.info
    val isBook = item.mediaType == DownloadMediaType.Audiobook
    val durationSeconds = item.durationSeconds ?: 0.0
    // The hero reads an item detail; the download fills the fields it draws.
    val detail = remember(item, details) {
        ItemDetail(
            contentId = item.contentId,
            type = if (isBook) "audiobook" else "movie",
            title = item.title,
            year = sidecar?.year ?: 0,
            overview = sidecar?.overview,
            genres = info?.genres.orEmpty(),
            contentRating = info?.contentRating,
            posterUrl = item.posterUrl,
            posterThumbhash = item.posterThumbhash,
            backdropUrl = details.saved?.backdropUrl,
            backdropThumbhash = info?.backdropThumbhash,
            logoUrl = details.saved?.logoUrl,
        )
    }
    val runtime = if (isBook) {
        HeroMetadata.movieFactsLine(detail, 0) + AudiobookText.runtime(localizedResources(), durationSeconds)
    } else {
        HeroMetadata.movieFactsLine(detail, (durationSeconds / 60).roundToInt())
    }
    val credits = listOfNotNull(
        sidecar?.author?.takeIf { isBook && it.isNotBlank() }?.let { stringResource(CommonR.string.detail_audiobook_byAuthors, it) },
        sidecar?.narrator?.takeIf { isBook && it.isNotBlank() }?.let { stringResource(CommonR.string.detail_narratedBy, it) },
    )
    AdaptiveDetailHero(
        detail = detail,
        eyebrow = if (isBook) stringResource(CommonR.string.detail_type_audiobook) else null,
        sourceTokens = HeroMetadata.movieSourceTokens(detail),
        factsLine = runtime.filter { it.isNotEmpty() } + listOfNotNull(formatResolutionLabel(info?.resolution)?.ifEmpty { null }),
        dominantColor = tint,
        directorText = credits.joinToString(" · ").ifEmpty { null },
        coverAspectRatio = if (isBook) 1f else null,
    ) {
        val resumeSeconds = item.resumeSeconds
        OfflineActions(
            playLabel = resumeSeconds?.let { stringResource(CommonR.string.detail_resumeAt, formatClockTime(it)) }
                ?: stringResource(CommonR.string.common_play),
            progress = resumeFraction(resumeSeconds, item.durationSeconds),
            onPlay = { onPlay(false) },
            onStartOver = { onPlay(true) }.takeIf { resumeSeconds != null },
            deleteDescription = stringResource(CommonR.string.downloads_entry_remove),
            onDelete = onDelete,
        )
    }
}

/** What this copy holds: size, audio, subtitles, quality and the day it was downloaded. */
@Composable
private fun downloadFacts(item: DownloadItem, details: DownloadTitleDetails): List<Pair<String, String>> {
    val info = details.saved?.info
    val record = details.sidecar?.record
    val preset = (item.effectiveQuality ?: item.quality)?.let(DownloadQuality::fromWire)
    val subtitles = details.sidecar?.offlineTracks?.subtitles.orEmpty()
    val languages = subtitles.mapNotNull { it.language }.distinct().map { UiText.LanguageName(it).text() }
    val quality = listOfNotNull(
        formatResolutionLabel(info?.resolution),
        formatVideoCodecLabel(info?.codecVideo),
        "HDR".takeIf { info?.hdr == true },
        if (preset == DownloadQuality.Original) {
            stringResource(CommonR.string.settingsManifest_downloads_default_quality_option_original)
        } else {
            preset?.label
        },
        when (info?.deliveryFormat) {
            "remux" -> stringResource(CommonR.string.downloads_offlineDetail_deliveryRemux)
            "transcode" -> stringResource(CommonR.string.downloads_offlineDetail_deliveryTranscode)
            else -> null
        },
    ).filter { it.isNotEmpty() }
    val subtitleText = when {
        subtitles.isEmpty() -> null
        languages.isNotEmpty() -> languages.joinToString(", ")
        else -> pluralStringResource(
            CommonR.plurals.downloads_offlineDetail_subtitleTracks, subtitles.size, subtitles.size, LocaleFormat.integer(subtitles.size),
        )
    }
    return listOf(
        CommonR.string.downloads_offlineDetail_factSize to formatBytes(item.fileSizeBytes, currentFormatLocale()),
        CommonR.string.downloads_offlineDetail_factAudio to formatAudioCodecLabel(info?.codecAudio),
        CommonR.string.downloads_offlineDetail_factSubtitles to subtitleText,
        CommonR.string.settings_downloads_quality to quality.joinToString(" · "),
        CommonR.string.downloads_offlineDetail_factDownloaded to (record?.completedAt ?: record?.createdAt)?.let(::localDate),
    ).mapNotNull { (label, value) -> value?.takeIf { it.isNotEmpty() }?.let { stringResource(label) to it } }
}

/** The day of a server timestamp where the viewer is, such as "Jul 8, 2026". */
private fun localDate(timestamp: String): String? = runCatching {
    OffsetDateTime.parse(timestamp).atZoneSameInstant(ZoneId.systemDefault())
        .format(LocaleFormat.dateFormatter("yMMMd", "MMM d, yyyy"))
}.getOrNull()

/**
 * The player for a download. It opens the saved file, also while a TV is
 * connected. Without a start position the player finds the saved place itself:
 * a video may know a newer one than Downloads, and a number would restart a
 * book that is already playing.
 */
private fun downloadPlayerRoute(item: DownloadItem, startOver: Boolean = false): Route {
    val fromBeginning = 0.0.takeIf { startOver || item.isAtEnd }
    return if (item.mediaType == DownloadMediaType.Audiobook) {
        Route.AudiobookPlayer(item.contentId, item.fileId, startPosition = fromBeginning)
    } else {
        Route.Player(contentId = item.contentId, fileId = item.fileId, resumePositionSeconds = fromBeginning ?: item.resumeSeconds)
    }
}

/** Opens [item]'s player. A book shows its saved cover and title while it loads. */
internal fun NavController.playDownload(item: DownloadItem, audiobookSession: AudiobookSessionViewModel?, startOver: Boolean = false) {
    if (item.mediaType == DownloadMediaType.Audiobook) {
        audiobookSession?.preview = AudiobookPreview(
            contentId = item.contentId,
            title = item.title,
            author = null,
            coverUrl = item.posterUrl,
            coverThumbhash = item.posterThumbhash,
        )
    }
    navigate(downloadPlayerRoute(item, startOver).route)
}

/** The frame both offline pages share: the artwork behind, the pinned header, and the way back. */
@Composable
internal fun OfflineDetailPage(
    title: String,
    artworkUrl: String?,
    artworkThumbhash: String?,
    isLoading: Boolean,
    /** Shown in place of the content once the download is gone. */
    missingText: String?,
    onBackClick: () -> Unit,
    content: LazyListScope.(tint: Color) -> Unit,
) {
    val detailScroll = remember { DetailScrollState() }
    val listState = rememberDetailListState()
    val density = LocalDensity.current
    // What the header's glass buttons show: the page without that header.
    val chromeGlass = rememberHazeState()
    LaunchedEffect(listState, detailScroll, density) {
        snapshotFlow {
            if (listState.firstVisibleItemIndex > 0) {
                HeaderSettledDp
            } else {
                with(density) { listState.firstVisibleItemScrollOffset.toDp().value }
            }
        }.collect { detailScroll.update(it) }
    }
    Box(modifier = Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
        Box(modifier = Modifier.fillMaxSize().hazeSource(chromeGlass)) {
            when {
                isLoading -> DetailLoadingSkeleton(modifier = Modifier.fillMaxSize())
                missingText != null -> EmptyStateView(title = missingText, icon = Icons.Outlined.DownloadForOffline)
                else -> {
                    val tint by rememberDominantColor(imageUrl = artworkUrl, fallback = SiloBackground, thumbhash = artworkThumbhash)
                    DetailPageSurface(backdropUrl = artworkUrl, backdropThumbhash = artworkThumbhash, tint = tint) {
                        DeferImagePresentationWhileScrolling(listState) {
                            LazyColumn(state = listState, modifier = Modifier.fillMaxSize()) {
                                content(tint)
                                item(contentType = "detail-spacer") { Spacer(modifier = Modifier.height(40.dp)) }
                            }
                        }
                    }
                }
            }
        }
        DetailTopChrome(glass = chromeGlass, title = title, scroll = detailScroll, onBackClick = onBackClick)
    }
}

/** Play, then Start Over while there is a place to resume, and Delete. */
@Composable
internal fun OfflineActions(
    playLabel: String,
    progress: Float?,
    onPlay: () -> Unit,
    onStartOver: (() -> Unit)?,
    deleteDescription: String,
    onDelete: () -> Unit,
) {
    Column(modifier = Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        // A download always plays on this device.
        PrimaryPillButton(label = playLabel, onClick = onPlay, progress = progress, playsOnConnectedTv = false)
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
            onStartOver?.let {
                val startOver = stringResource(CommonR.string.detail_startOver)
                CircleActionButton(
                    icon = Icons.Filled.Replay,
                    activeIcon = Icons.Filled.Replay,
                    isActive = false,
                    contentDescription = startOver,
                    onClick = it,
                    label = startOver,
                    modifier = Modifier.weight(1f),
                )
            }
            CircleActionButton(
                icon = Icons.Filled.DeleteOutline,
                activeIcon = Icons.Filled.DeleteOutline,
                isActive = false,
                contentDescription = deleteDescription,
                onClick = onDelete,
                label = stringResource(CommonR.string.downloads_offlineDetail_delete),
                modifier = Modifier.weight(1f),
            )
        }
    }
}

@Composable
internal fun DeleteDownloadDialog(
    item: DownloadItem,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
    /** Which one it is, where the page holds several. */
    name: String? = null,
) = SiloConfirmDialog(
    title = stringResource(CommonR.string.downloads_offlineDetail_deleteTitle),
    body = listOfNotNull(
        name,
        stringResource(CommonR.string.downloads_offlineDetail_deleteMessage, formatBytes(item.fileSizeBytes, currentFormatLocale())),
    ).joinToString("\n"),
    confirmLabel = stringResource(CommonR.string.downloads_offlineDetail_delete),
    onConfirm = onConfirm,
    onDismiss = onDismiss,
)
