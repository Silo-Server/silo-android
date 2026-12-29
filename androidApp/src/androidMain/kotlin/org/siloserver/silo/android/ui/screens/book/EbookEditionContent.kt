package org.siloserver.silo.android.ui.screens.book

import android.content.res.Resources
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.MenuBook
import androidx.compose.material.icons.outlined.Description
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import org.siloserver.silo.android.ui.components.SiloMenuItem
import org.siloserver.silo.android.ui.screens.audiobook.CoverRail
import org.siloserver.silo.android.ui.screens.audiobook.creditMembers
import org.siloserver.silo.android.ui.screens.audiobook.creditsTitle
import org.siloserver.silo.android.ui.screens.audiobook.moreByAuthorTitle
import org.siloserver.silo.android.ui.screens.detail.AdaptiveDetailHero
import org.siloserver.silo.android.ui.screens.detail.CastCrewSection
import org.siloserver.silo.android.ui.screens.detail.DetailDownloadActions
import org.siloserver.silo.android.ui.screens.detail.DetailDownloadOffer
import org.siloserver.silo.android.ui.screens.detail.DetailDownloadState
import org.siloserver.silo.android.ui.screens.detail.DetailFactsList
import org.siloserver.silo.android.ui.screens.detail.DetailPageSurface
import org.siloserver.silo.android.ui.screens.detail.DownloadButton
import org.siloserver.silo.android.ui.screens.detail.DownloadUnavailableButton
import org.siloserver.silo.android.ui.screens.detail.FeedDetailHeader
import org.siloserver.silo.android.ui.screens.detail.HeroActionStack
import org.siloserver.silo.android.ui.screens.detail.HeroToggleLabels
import org.siloserver.silo.android.ui.screens.detail.LocalDetailActionsReady
import org.siloserver.silo.android.ui.screens.detail.PlaybackSelectorCard
import org.siloserver.silo.android.ui.screens.detail.PlaybackSelectorDivider
import org.siloserver.silo.android.ui.screens.detail.SectionHeader
import org.siloserver.silo.android.ui.screens.detail.TrackSelectorRow
import org.siloserver.silo.android.ui.theme.SiloBackground
import org.siloserver.silo.android.ui.util.rememberDominantColor
import org.siloserver.silo.common.R as CommonR
import org.siloserver.silo.common.audiobook.AudiobookText
import org.siloserver.silo.common.book.BookText
import org.siloserver.silo.common.i18n.LocaleFormat
import org.siloserver.silo.common.i18n.currentNumberLocale
import org.siloserver.silo.common.i18n.getStringWithNames
import org.siloserver.silo.common.i18n.localizedResources
import org.siloserver.silo.common.ui.components.DeferImagePresentationWhileScrolling
import org.siloserver.silo.model.book.edition
import org.siloserver.silo.model.catalog.ItemDetail
import org.siloserver.silo.model.ebook.ebookFormatDisplayName
import org.siloserver.silo.model.ebook.isSupportedEbookVersion

/**
 * The page of a book while one of its ebooks is selected, drawn on the hero and
 * rails its audiobooks have, so switching editions keeps the page in place. An
 * older server's ebook, which is no book, keeps [BookDetailContent].
 */
@Composable
internal fun EbookEditionContent(
    detail: ItemDetail,
    book: BookPageEditions,
    listState: LazyListState,
    isFavorite: Boolean,
    isInWatchlist: Boolean,
    selectedVersionIndex: Int,
    onVersionSelected: (Int) -> Unit,
    canReadSelectedVersion: Boolean,
    downloadState: DetailDownloadState,
    downloadActions: DetailDownloadActions?,
    downloadOffer: DetailDownloadOffer,
    onDownloadClick: (() -> Unit)?,
    onReadClick: (fileId: Int?) -> Unit,
    onOpenExternalClick: (() -> Unit)?,
    onFavoriteClick: () -> Unit,
    onWatchlistClick: () -> Unit,
    onToggleFinished: () -> Unit,
    onPersonClick: (String) -> Unit,
    onItemClick: (String) -> Unit,
    translation: (@Composable () -> Unit)?,
    modifier: Modifier = Modifier,
) {
    val resources = localizedResources()
    val edition = detail.edition(detail.contentId)
    val authors = detail.ebook?.authors.orEmpty()
    val selectedVersion = detail.versions.getOrNull(selectedVersionIndex)
    val primaryAction = bookDetailPrimaryAction(
        selectedVersion = selectedVersion,
        canReadSelectedVersion = canReadSelectedVersion,
        isDownloaded = downloadState.isDownloaded,
        canOpenExternal = onOpenExternalClick != null,
    )
    // A card seed has no facts to list yet.
    val actionsReady = LocalDetailActionsReady.current
    val credits = remember(detail, resources) { creditMembers(resources, authors, narrators = emptyList()) }
    val dominantColor by rememberDominantColor(
        imageUrl = detail.posterUrl,
        fallback = SiloBackground,
        thumbhash = detail.posterThumbhash,
    )
    val downloadSlot: (@Composable () -> Unit)? = when {
        downloadOffer == DetailDownloadOffer.Restricted -> {
            { DownloadUnavailableButton() }
        }
        onDownloadClick != null -> {
            {
                DownloadButton(
                    downloadState, downloadActions, onStart = onDownloadClick,
                    enabled = downloadOffer != DetailDownloadOffer.Loading,
                )
            }
        }
        else -> null
    }
    FeedDetailHeader(listState)

    DetailPageSurface(backdropUrl = detail.posterUrl, backdropThumbhash = detail.posterThumbhash, tint = dominantColor) {
    DeferImagePresentationWhileScrolling(listState) {
    LazyColumn(
        state = listState,
        modifier = modifier.fillMaxSize(),
        verticalArrangement = Arrangement.spacedBy(36.dp),
    ) {
        item(contentType = "book-hero") {
            AdaptiveDetailHero(
                detail = detail,
                eyebrow = stringResource(CommonR.string.detail_type_ebook),
                sourceTokens = listOfNotNull(
                    AudiobookText.seriesLine(resources, detail)
                        ?: detail.genres.firstOrNull()?.trim()?.takeIf { it.isNotEmpty() },
                ),
                factsLine = listOfNotNull(
                    detail.year.takeIf { it > 0 }?.let { LocaleFormat.integer(it, currentNumberLocale()) },
                    BookText.pages(resources, edition?.pageCount),
                ),
                dominantColor = dominantColor,
                directorText = AudiobookText.people(resources, authors.map { it.name }, visible = 3)
                    ?.let { resources.getStringWithNames(CommonR.string.detail_audiobook_byAuthors, it) },
                overviewText = detail.overview,
                translation = translation,
                displayTitle = AudiobookText.title(detail),
                coverAspectRatio = book.coverAspectRatio,
                belowOverview = {
                    val hasFormatChoice = detail.versions.size > 1
                    if (book.hasChoice || hasFormatChoice) {
                        PlaybackSelectorCard(minHeight = null) {
                            if (book.hasChoice) BookEditionSelectorRow(book)
                            if (book.hasChoice && hasFormatChoice) PlaybackSelectorDivider()
                            if (hasFormatChoice) FormatSelectorRow(detail, selectedVersionIndex, onVersionSelected)
                        }
                    }
                    if (selectedVersion?.isSupportedEbookVersion() == true && !canReadSelectedVersion) {
                        Text(
                            text = stringResource(CommonR.string.reader_book_downloadOnlyNote),
                            style = MaterialTheme.typography.bodySmall,
                            color = Color.White.copy(alpha = 0.62f),
                        )
                    }
                },
            ) {
                HeroActionStack(
                    primaryLabel = bookDetailPrimaryActionLabel(
                        selectedVersion = selectedVersion,
                        canReadSelectedVersion = canReadSelectedVersion,
                        isDownloaded = downloadState.isDownloaded,
                        canOpenExternal = onOpenExternalClick != null,
                        progressRatio = edition?.progressRatio,
                    ),
                    primaryIcon = Icons.AutoMirrored.Outlined.MenuBook,
                    onPlay = {
                        when (primaryAction) {
                            BookDetailPrimaryAction.ReadInApp -> onReadClick(selectedVersion?.fileId)
                            BookDetailPrimaryAction.OpenExternally -> onOpenExternalClick?.invoke()
                            BookDetailPrimaryAction.None -> Unit
                        }
                    },
                    playEnabled = primaryAction != BookDetailPrimaryAction.None,
                    primaryProgress = edition?.progressRatio?.toFloat()?.takeIf { it > 0f },
                    playsOnConnectedTv = false,
                    secondary = book.otherFormat?.let { { OtherFormatButton(book) } },
                    isFavorite = isFavorite,
                    isInWatchlist = isInWatchlist,
                    isWatched = detail.userData?.played == true,
                    onToggleFavorite = onFavoriteClick,
                    onToggleWatchlist = onWatchlistClick,
                    onToggleWatched = onToggleFinished,
                    watchedLabels = HeroToggleLabels(
                        caption = stringResource(CommonR.string.detail_audiobook_finished),
                        turnOn = stringResource(CommonR.string.detail_audiobook_markFinished),
                        turnOff = stringResource(CommonR.string.detail_audiobook_markNotFinished),
                    ),
                    downloadSlot = downloadSlot,
                    downloadPhase = downloadState.phase,
                )
            }
        }

        if (credits.isNotEmpty()) {
            item(contentType = "book-credits") {
                Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
                    SectionHeader(title = creditsTitle(authors, narrators = emptyList()))
                    CastCrewSection(cast = credits, onPersonClick = onPersonClick)
                }
            }
        }
        detail.ebook?.series?.takeIf { it.entries.isNotEmpty() }?.let { series ->
            item(contentType = "book-series") {
                CoverRail(
                    title = series.name.takeIf { it.isNotBlank() } ?: stringResource(CommonR.string.detail_audiobook_series),
                    items = series.entries,
                    onSelect = onItemClick,
                )
            }
        }
        detail.ebook?.related?.alsoByAuthor?.takeIf { it.isNotEmpty() }?.let { items ->
            item(contentType = "book-more-by-author") {
                CoverRail(title = moreByAuthorTitle(authors), items = items, onSelect = onItemClick)
            }
        }
        if (actionsReady) {
            item(contentType = "book-facts") {
                DetailFactsList(detail = detail, facts = ebookFacts(resources, detail))
            }
        }
        detail.ebook?.related?.similar?.takeIf { it.isNotEmpty() }?.let { items ->
            item(contentType = "book-similar") {
                CoverRail(title = stringResource(CommonR.string.detail_moreLikeThis), items = items, onSelect = onItemClick)
            }
        }
        item(contentType = "book-spacer") { Spacer(modifier = Modifier.height(40.dp)) }
    }
    }
    }
}

/** The file to read, where one ebook comes in several formats. */
@Composable
private fun FormatSelectorRow(detail: ItemDetail, selectedVersionIndex: Int, onVersionSelected: (Int) -> Unit) {
    TrackSelectorRow(
        icon = Icons.Outlined.Description,
        label = stringResource(CommonR.string.detail_version),
        value = detail.versions.getOrNull(selectedVersionIndex)?.ebookFormatDisplayName().orEmpty(),
    ) { close ->
        detail.versions.forEachIndexed { index, version ->
            SiloMenuItem(
                label = version.ebookFormatDisplayName(),
                detail = version.fileName?.takeIf { it.isNotBlank() },
                checked = index == selectedVersionIndex,
                onClick = {
                    close()
                    onVersionSelected(index)
                },
            )
        }
    }
}

private fun ebookFacts(resources: Resources, detail: ItemDetail): List<Pair<String, String>> = buildList {
    val edition = detail.edition(detail.contentId)
    val authors = detail.ebook?.authors.orEmpty().map { it.name }.filter { it.isNotBlank() }
    AudiobookText.people(resources, authors, visible = 3)?.let {
        add(resources.getQuantityString(CommonR.plurals.detail_facts_author, authors.size) to it)
    }
    edition?.publisher?.takeIf { it.isNotBlank() }?.let { add(resources.getString(CommonR.string.detail_facts_publisher) to it) }
    detail.year.takeIf { it > 0 }?.let { add(resources.getString(CommonR.string.detail_released) to LocaleFormat.integer(it)) }
    BookText.pages(resources, edition?.pageCount)?.let { add(resources.getString(CommonR.string.detail_facts_length) to it) }
    edition?.let(BookText::fileFormats)?.takeIf { it.isNotEmpty() }?.let {
        add(resources.getString(CommonR.string.detail_facts_format) to it)
    }
}
