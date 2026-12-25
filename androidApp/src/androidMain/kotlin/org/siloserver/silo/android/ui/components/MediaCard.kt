package org.siloserver.silo.android.ui.components

import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.Row
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.material.icons.automirrored.outlined.MenuBook
import androidx.compose.material.icons.outlined.Headphones
import androidx.compose.material.icons.Icons
import androidx.compose.material3.Icon
import org.siloserver.silo.common.i18n.localizedResources
import org.siloserver.silo.common.ui.components.BookCoverImage
import org.siloserver.silo.common.book.BookText
import org.siloserver.silo.model.catalog.BrowseItem
import org.siloserver.silo.model.section.SectionItem
import org.siloserver.silo.model.book.bookCard
import org.siloserver.silo.model.book.BookCard
import org.siloserver.silo.android.ui.metadata.MetadataTarget
import org.siloserver.silo.common.i18n.displayUppercase
import org.siloserver.silo.common.ui.components.SpoilerImage
import org.siloserver.silo.common.ui.components.DefaultArtworkKind
import org.siloserver.silo.common.ui.components.ThumbhashImage
import org.siloserver.silo.common.ui.components.BoxSetSleeveColors
import org.siloserver.silo.common.ui.components.boxSetSleeves
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.isSpecified
import androidx.compose.ui.unit.sp
import org.siloserver.silo.android.ui.navigation.LocalHeroSourceHandoff
import org.siloserver.silo.android.ui.navigation.heroSharedKeyPrefix
import org.siloserver.silo.android.ui.navigation.heroSource
import java.util.UUID
import org.siloserver.silo.common.overlays.CardOverlayVariant
import org.siloserver.silo.common.overlays.CardOverlays
import org.siloserver.silo.common.overlays.LocalCardOverlayUiState
import org.siloserver.silo.model.catalog.MediaItemUserState
import org.siloserver.silo.model.catalog.isAudiobookItemType
import org.siloserver.silo.overlays.CardWatchStatus
import org.siloserver.silo.overlays.OverlayData
import org.siloserver.silo.common.i18n.LocaleFormat
import org.siloserver.silo.common.i18n.currentNumberLocale
import org.siloserver.silo.common.ui.components.WatchProgressBar

object MediaGridDefaults {
    val PosterGridHorizontalSpacing = 12.dp
    val PosterGridVerticalSpacing = 16.dp

    /**
     * The narrowest poster in a grid: the same as the Library grid's Normal
     * density (CatalogViewDensity), so collections and saved lists break into
     * the same column count as Library on every screen width. The card-size
     * preference scales this minimum, so it shifts the column count rather
     * than the card width (a smaller minimum fits more columns).
     */
    val scaledPosterGridMinWidth: Dp
        @Composable get() = posterGridMinWidth()
}

/** Poster artwork is 2:3, so a card this shape shows all of it (iOS `posterCardWidth` 140 x 210). */
const val PosterArtworkAspectRatio = 2f / 3f

/** The artwork shape of a card for an item of [type]: audiobook covers are square everywhere, as on iOS and tvOS. */
fun cardArtworkAspectRatio(type: String?): Float =
    if (isAudiobookItemType(type)) 1f else PosterArtworkAspectRatio

/** Every item is an audiobook, so a row or grid of them shows square covers (iOS `isAudiobookRow`). */
fun areAllAudiobooks(types: List<String?>): Boolean =
    types.isNotEmpty() && types.all(::isAudiobookItemType)

/**
 * The type that gives a card its shape. Books have upright covers, and so has
 * an edition in a Continue row, which shows its book's.
 */
val SectionItem.artworkType: String get() = if (bookCard != null) "book" else type
val BrowseItem.artworkType: String get() = if (bookCard != null) "book" else type

/** One artwork shape for a whole row or grid of [types], so its cards keep one height. */
fun sharedArtworkAspectRatio(types: List<String?>): Float =
    if (areAllAudiobooks(types)) 1f else PosterArtworkAspectRatio

/**
 * The core media poster card used throughout the app.
 *
 * 140dp × 210dp poster (2:3, matching server poster artwork) with the watch
 * status (a check, or the episodes left) in the top-right and a thin progress
 * bar at the bottom of the artwork.
 */
@Composable
fun MediaCard(
    title: String,
    hideArtwork: Boolean = false,
    posterUrl: String?,
    posterThumbhash: String?,
    year: Int? = null,
    /** Replaces the year caption when set (e.g. the active sort's date). */
    subtitle: String? = null,
    /** Line cap for [subtitle]; a fixed-height card ([reserveTextLines]) always takes one. */
    subtitleMaxLines: Int = Int.MAX_VALUE,
    type: String? = null,
    userState: MediaItemUserState? = null,
    progress: Float? = null,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    width: Dp = posterRowCardWidth(),
    /** The book this card stands for: gives it an upright cover, its progress and the line under its title. */
    book: BookCard? = null,
    artworkAspectRatio: Float = if (book != null) PosterArtworkAspectRatio else cardArtworkAspectRatio(type),
    overlay: OverlayData? = null,
    actions: MediaCardActions = MediaCardActions(),
    /**
     * Content id to enroll this poster as the source of a shared-element hero
     * morph into the item-detail backdrop. Null (the default) leaves the card
     * a plain tap target — used where there is no matching hero to morph into.
     */
    sharedContentId: String? = null,
    detailBackdropUrl: String? = null,
    detailBackdropThumbhash: String? = null,
    hideDetailArtwork: Boolean = hideArtwork,
    /** A pill in the artwork's top-start corner, such as a box set's "Box set". */
    badge: String? = null,
    /** A tag in the artwork's bottom-end corner, such as a box set's film count. */
    cornerLabel: String? = null,
    /** Draws a box set's sleeves above the artwork; see [boxSetSleeves]. */
    sleeves: BoxSetSleeveColors? = null,
    /** Outlines the artwork, such as the movie being viewed in its box set row. */
    highlighted: Boolean = false,
    /**
     * Set by hosts whose layout always gives the card exactly [width], such
     * as a lazy row (unbounded width). A grid cell or a fill modifier
     * overrides [width], so those hosts leave it false.
     */
    widthIsExact: Boolean = false,
    /**
     * Always takes two title lines and a caption line, so every card in a grid
     * is one height and a [MediaCardPlaceholder] beside it matches.
     */
    reserveTextLines: Boolean = false,
    /** The item whose download marks the card, when it is not the card's own: the edition a book opens. */
    downloadedId: String? = null,
) {
    val menuActions = if (actions.metadata == null && sharedContentId != null) {
        actions.copy(metadata = MetadataTarget(sharedContentId, type.orEmpty(), title, card = true))
    } else actions
    // Marked finished here: the server's next answer has no progress either.
    val shownBook = if (userState?.played == true) book?.copy(progressRatio = null) else book
    val shownProgress = progress ?: shownBook?.progressRatio?.toFloat()
    val overlayState = LocalCardOverlayUiState.current
    val menu = remember { CardMenuState() }
    // Unique per-placement hero key. Two placements of the same content id (e.g.
    // Continue Watching + a genre row) get distinct keys, so they never collide
    // in the shared-transition layout (the old flicker). Recomputed when this
    // slot is recycled for a different item. Null when the card isn't a hero.
    val heroHandoff = LocalHeroSourceHandoff.current
    val heroKey = remember(sharedContentId) {
        sharedContentId?.let { "${heroSharedKeyPrefix(it)}-${UUID.randomUUID()}" }
    }
    // iOS MediaCard.swift: VStack(alignment: .leading, spacing: 4).
    Column(
        modifier = modifier
            .width(width)
            .cardMenuClickable(
                menu = menu,
                hasMenu = menuActions.hasMenu(),
                onClick = {
                    // Record which exact placement was tapped so the detail hero
                    // pairs with this card, not a duplicate elsewhere on screen.
                    if (heroKey != null) heroHandoff?.pendingKey = heroKey
                    // Match the detail hero from its first loading frame.
                    heroHandoff?.pendingArtworkUrl = (detailBackdropUrl ?: posterUrl).takeUnless { hideDetailArtwork }
                    heroHandoff?.pendingArtworkThumbhash = if (hideDetailArtwork) null else if (detailBackdropUrl != null) {
                        detailBackdropThumbhash
                    } else {
                        posterThumbhash
                    }
                    onClick()
                },
            ),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .aspectRatio(artworkAspectRatio)
                // Outside the clip below, so they show above the artwork.
                .then(if (sleeves != null) Modifier.boxSetSleeves(sleeves) else Modifier)
                // Hero morph source. Must precede .clip() — sharedBounds renders
                // into the transition overlay and clipping is applied to its child.
                .heroSource(heroKey)
                .clip(MaterialTheme.shapes.small)
                .then(
                    if (highlighted) {
                        Modifier.border(2.dp, Color.White.copy(alpha = 0.70f), MaterialTheme.shapes.small)
                    } else {
                        Modifier
                    },
                ),
        ) {
            if (book != null) {
                BookCoverImage(
                    url = posterUrl,
                    thumbhash = posterThumbhash,
                    contentDescription = title,
                    modifier = Modifier.fillMaxSize(),
                )
            } else {
                SpoilerImage(
                    hidden = hideArtwork,
                    url = posterUrl,
                    thumbhash = posterThumbhash,
                    contentDescription = title,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize(),
                    defaultArtwork = DefaultArtworkKind.forItemType(type),
                )
            }

            val hasProgressBar = shownProgress != null && shownProgress > 0f
            CardOverlays(
                data = overlay.takeIf { overlayState.enabled },
                prefs = overlayState.prefs,
                variant = if (artworkAspectRatio > 1f) CardOverlayVariant.Wide else CardOverlayVariant.Poster,
                watchStatus = CardWatchStatus.of(userState),
                hasProgressBar = hasProgressBar && artworkAspectRatio <= 1f,
                cardWidth = width.takeIf { widthIsExact && it.isSpecified },
            )

            if (badge != null) {
                Text(
                    text = badge.displayUppercase(),
                    style = MaterialTheme.typography.labelSmall,
                    fontWeight = FontWeight.SemiBold,
                    letterSpacing = 1.2.sp,
                    color = Color.White,
                    maxLines = 1,
                    modifier = Modifier
                        .align(Alignment.TopStart)
                        .padding(6.dp)
                        .background(Color.Black.copy(alpha = 0.55f), CircleShape)
                        .border(1.dp, Color.White.copy(alpha = 0.15f), CircleShape)
                        .padding(horizontal = 8.dp, vertical = 3.dp),
                )
            }
            if (cornerLabel != null) {
                Text(
                    text = cornerLabel,
                    style = MaterialTheme.typography.labelSmall,
                    fontWeight = FontWeight.Bold,
                    color = Color.White,
                    maxLines = 1,
                    modifier = Modifier
                        .align(Alignment.BottomEnd)
                        .padding(start = 6.dp, end = 6.dp, bottom = 8.dp)
                        .background(Color.Black.copy(alpha = 0.6f), RoundedCornerShape(4.dp))
                        .padding(horizontal = 6.dp, vertical = 2.dp),
                )
            }

            // Progress bar at bottom of artwork.
            if (hasProgressBar) {
                WatchProgressBar(
                    shownProgress,
                    belowCornerLabel = cornerLabel != null,
                )
            }
            DownloadedMark(downloadedId ?: menuActions.metadata?.id, clearsProgressBar = hasProgressBar)

            // In the artwork box: an open menu adds an empty child, which the spaced Column would add a gap for.
            MediaCardContextMenu(
                menu = menu,
                actions = menuActions,
                isPlayed = userState?.played == true,
                isFavorite = userState?.isFavorite == true,
                isNotInterested = userState?.notInterested,
                isInWatchlist = userState?.inWatchlist == true,
            )
        }

        val caption = subtitle ?: year?.takeIf { it > 0 }?.let { LocaleFormat.integer(it, currentNumberLocale()) }
        if (reserveTextLines) {
            // Always as tall as two title lines and a caption, so rows keep one
            // height; a short title keeps its caption under it and the spare
            // room goes below.
            Box {
                MediaCardTextLinesTemplate()
                MediaCardTitleAndCaption(title, caption, captionMaxLines = 1, book = shownBook.takeIf { subtitle == null })
            }
        } else {
            MediaCardTitleAndCaption(
                title,
                caption,
                captionMaxLines = if (subtitle != null) subtitleMaxLines else Int.MAX_VALUE,
                book = shownBook.takeIf { subtitle == null },
            )
        }
    }
}

@Composable
private fun MediaCardTitleAndCaption(title: String, caption: String?, captionMaxLines: Int = Int.MAX_VALUE, book: BookCard? = null) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        // iOS titleText: .siloSubheadline (14sp), 2 lines.
        Text(
            text = title,
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.onSurface,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.fillMaxWidth(),
        )
        if (book != null) {
            BookCardLine(book, year = caption)
        } else if (caption != null) {
            // iOS yearText: .siloCaption (12sp) at secondary text.
            Text(
                text = caption,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = captionMaxLines,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

/**
 * The line under a book's title: its formats as small icons, then what is left
 * of it or how much is read, else its length or pages, else its [year].
 */
@Composable
internal fun BookCardLine(book: BookCard, year: String?, modifier: Modifier = Modifier) {
    val resources = localizedResources()
    val color = MaterialTheme.colorScheme.onSurfaceVariant
    Row(
        modifier = modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        BookText.formats(resources, book.formats)?.let { formats ->
            Row(
                modifier = Modifier.clearAndSetSemantics { contentDescription = formats },
                horizontalArrangement = Arrangement.spacedBy(3.dp),
            ) {
                if (book.hasAudiobook) Icon(Icons.Outlined.Headphones, contentDescription = null, tint = color, modifier = Modifier.size(12.dp))
                if (book.hasEbook) Icon(Icons.AutoMirrored.Outlined.MenuBook, contentDescription = null, tint = color, modifier = Modifier.size(12.dp))
            }
        }
        Text(
            text = BookText.cardStatus(resources, book) ?: year.orEmpty(),
            style = MaterialTheme.typography.bodySmall,
            color = color,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
    }
}

/** Invisible lines the height of two title lines and a caption, for fixed-height cards. */
@Composable
private fun MediaCardTextLinesTemplate() {
    Column(
        modifier = Modifier
            .graphicsLayer { alpha = 0f }
            .clearAndSetSemantics {},
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Text(text = " ", style = MaterialTheme.typography.titleSmall, minLines = 2, maxLines = 2) // i18n-ignore
        Text(text = " ", style = MaterialTheme.typography.bodySmall, maxLines = 1) // i18n-ignore
    }
}

/**
 * A card-shaped stand-in for a title that has not arrived yet, the height of a
 * [MediaCard] with `reserveTextLines`, so rows keep their size when it fills in.
 */
@Composable
fun MediaCardPlaceholder(
    modifier: Modifier = Modifier,
    width: Dp = posterRowCardWidth(),
    artworkAspectRatio: Float = PosterArtworkAspectRatio,
) {
    Column(
        modifier = modifier.width(width),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .aspectRatio(artworkAspectRatio)
                .clip(MaterialTheme.shapes.small)
                .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f)),
        )
        MediaCardTextLinesTemplate()
    }
}
