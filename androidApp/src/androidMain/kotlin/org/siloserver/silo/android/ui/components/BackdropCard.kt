package org.siloserver.silo.android.ui.components

import org.siloserver.silo.common.R as CommonR
import androidx.compose.ui.res.stringResource
import org.siloserver.silo.common.i18n.LocaleFormat
import org.siloserver.silo.common.ui.components.SpoilerImage
import org.siloserver.silo.common.ui.components.DefaultArtworkKind
import org.siloserver.silo.common.ui.components.ThumbhashImage
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import org.siloserver.silo.common.cards.LocalCardPresentation
import org.siloserver.silo.common.overlays.CardOverlayVariant
import org.siloserver.silo.common.overlays.CardOverlays
import org.siloserver.silo.common.overlays.LocalCardOverlayUiState
import org.siloserver.silo.model.catalog.MediaItemUserState
import org.siloserver.silo.overlays.CardWatchStatus
import org.siloserver.silo.overlays.OverlayData
import org.siloserver.silo.common.ui.components.WatchProgressBar
import org.siloserver.silo.model.catalog.BrowseItem
import org.siloserver.silo.model.catalog.EpisodeLabel
import org.siloserver.silo.model.catalog.cardYears
import org.siloserver.silo.model.section.episodeCardLabel
import org.siloserver.silo.common.i18n.text

/**
 * Reserved height for the text block under a backdrop card: title (bodySmall)
 * plus up to two label lines (episode subtitle + "Xm left"). Computed from the ACTUAL line heights at the
 * current density & font scale — a fixed dp constant doesn't grow with
 * fontScale, so accessibility text sizes (>=~1.25) sheared the last line.
 * Every card in a row resolves the identical value (theme-driven, not
 * content-driven), so mixed rows still align. Reserves the tallest stack (an
 * episode card with a remaining-time line) so shorter movie cards fit too.
 */
@Composable
private fun backdropInfoBlockHeight(): Dp =
    with(LocalDensity.current) {
        val typography = MaterialTheme.typography
        typography.bodySmall.lineHeight.toDp() + typography.labelSmall.lineHeight.toDp() * 2
    }

/**
 * Landscape card for "Continue Watching" / "Next Up" sections.
 * Shows a 16:9 backdrop with a play button overlay, progress bar, and title.
 */
@Composable
fun BackdropCard(
    title: String,
    backdropUrl: String?,
    backdropThumbhash: String?,
    /** Spoiler protection: blur the artwork (an unstarted episode's still). */
    hideArtwork: Boolean = false,
    seriesTitle: String? = null,
    seasonNumber: Int? = null,
    episodeNumber: Int? = null,
    /** The series' `episode_labels`; "air_date" (sports) shows [airDate] in place of the numbers: "Nov 15, 2026 • Title". */
    episodeLabels: String? = null,
    airDate: String? = null,
    progress: Float? = null,
    remainingMinutes: Int? = null,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    width: Dp = 280.dp * LocalCardPresentation.current.posterSize.posterScale,
    userState: MediaItemUserState? = null,
    overlay: OverlayData? = null,
    actions: MediaCardActions = MediaCardActions(),
    // Center overlay glyph — play for watch/listen, a book for reading.
    overlayIcon: ImageVector = Icons.Default.PlayArrow,
    overlayContentDescription: String = stringResource(CommonR.string.common_play),
    /** Non-null makes the center glyph a direct action (resume playback);
     *  null keeps it decorative and the whole card opens the item page. */
    onOverlayClick: (() -> Unit)? = null,
) {
    val overlayState = LocalCardOverlayUiState.current
    val menu = remember { CardMenuState() }
    Column(
        modifier = modifier
            .width(width)
            .cardMenuClickable(
                menu = menu,
                hasMenu = actions.hasMenu(),
                onClick = onClick,
            ),
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .aspectRatio(16f / 9f)
                .clip(RoundedCornerShape(10.dp))
                .border(
                    width = 1.dp,
                    color = Color.White.copy(alpha = 0.06f),
                    shape = RoundedCornerShape(10.dp),
                ),
        ) {
            SpoilerImage(
                url = backdropUrl,
                thumbhash = backdropThumbhash,
                hidden = hideArtwork,
                contentDescription = title,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
                // The centre glyph below always covers where the mark would sit.
                defaultArtwork = DefaultArtworkKind.GlowOnly,
            )

            // Bottom scrim gradient
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(48.dp)
                    .align(Alignment.BottomCenter)
                    .background(
                        Brush.verticalGradient(
                            listOf(Color.Transparent, Color(0xAA000000)),
                        ),
                    ),
            )

            CardOverlays(
                data = overlay.takeIf { overlayState.enabled },
                prefs = overlayState.prefs,
                variant = CardOverlayVariant.Wide,
                watchStatus = CardWatchStatus.of(userState),
            )

            // Play button circle
            Box(
                modifier = Modifier
                    .size(40.dp)
                    .align(Alignment.Center)
                    .clip(CircleShape)
                    .background(Color.Black.copy(alpha = 0.5f))
                    .then(
                        if (onOverlayClick != null) {
                            Modifier.clickable(onClick = onOverlayClick)
                        } else {
                            Modifier
                        },
                    ),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = overlayIcon,
                    contentDescription = overlayContentDescription,
                    tint = Color.White,
                    modifier = Modifier.size(24.dp),
                )
            }

            if (progress != null) WatchProgressBar(progress)
            DownloadedMark(actions.metadata?.id, clearsProgressBar = progress != null && progress > 0f)
        }

        Spacer(modifier = Modifier.height(6.dp))

        // Fixed-height info block: episode cards draw up to three text lines,
        // movie cards as few as one. In a mixed row (Continue Watching) the
        // LazyRow's height would otherwise change with whichever items are
        // visible, bouncing every row below it during horizontal scrolls.
        Column(modifier = Modifier.height(backdropInfoBlockHeight())) {
            if (seriesTitle != null) {
                // Episode card: show series title, then episode tag + episode title
                Text(
                    text = seriesTitle,
                    style = MaterialTheme.typography.bodySmall,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.fillMaxWidth(),
                )
                Text(
                    text = episodeCaption(seasonNumber, episodeNumber, title, episodeLabels, airDate).orEmpty(),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.fillMaxWidth(),
                )
            } else {
                // Movie card: just show the title
                Text(
                    text = title,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.fillMaxWidth(),
                )
            }

            // Remaining time
            if (remainingMinutes != null && remainingMinutes > 0) {
                Text(
                    text = stringResource(CommonR.string.shell_card_minutesLeft, remainingMinutes),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        MediaCardContextMenu(
            menu = menu,
            actions = actions,
            isPlayed = userState?.played == true,
            isFavorite = userState?.isFavorite == true,
            isNotInterested = userState?.notInterested,
            isInWatchlist = userState?.inWatchlist == true,
        )
    }
}

/**
 * "S01E02 \u2022 Title", an episode card's line under its series title;
 * whichever part exists when the other is missing.
 */
@Composable
internal fun episodeCaption(
    season: Int?,
    episode: Int?,
    title: String?,
    episodeLabels: String? = null,
    airDate: String? = null,
): String? {
    val episodeTag = formatEpisodeTag(season, episode, episodeLabels, airDate)
    return when {
        episodeTag == null -> title
        title == null -> episodeTag
        // Isolate (FSI…PDI) the server title so a right-to-left title keeps its
        // punctuation at its own end after the left-to-right tag. A lone title
        // stays bare so its own script still sets the paragraph direction.
        else -> "$episodeTag \u2022 \u2068$title\u2069"
    }
}

/** A grid card's title and years, and the episode line that takes their place. */
internal class CardCaption(val title: String, val episode: String?, val years: String?)

/** An episode leads with its series, then "S01E02 \u2022 Title", as in a Home row. */
@Composable
internal fun BrowseItem.cardCaption(): CardCaption {
    val label = episodeCardLabel() ?: return CardCaption(title, episode = null, years = cardYears()?.text())
    return CardCaption(
        title = label.seriesTitle,
        episode = episodeCaption(seasonNumber, episodeNumber, label.episodeTitle, episodeLabels, airDate),
        years = null,
    )
}

/**
 * "S01E02" (or the air date for a date-labeled series), "S01" or "E02" (each
 * number at least two digits); null without either.
 */
@Composable
private fun formatEpisodeTag(season: Int?, episode: Int?, episodeLabels: String?, airDate: String?): String? {
    val s = season?.let { LocaleFormat.codeNumber(it, minDigits = 2) }
    val e = episode?.let { LocaleFormat.codeNumber(it, minDigits = 2) }
    return when {
        season != null && episode != null -> EpisodeLabel.text(season, episode, episodeLabels, airDate).text()
        s != null -> stringResource(CommonR.string.calendar_seasonShort, s)
        e != null -> stringResource(CommonR.string.calendar_episodeShort, e)
        else -> null
    }
}
