package org.siloserver.silo.tv.ui.components

import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.ui.graphics.graphicsLayer
import org.siloserver.silo.common.i18n.displayUppercase
import org.siloserver.silo.common.ui.components.BoxSetSleeveColors
import org.siloserver.silo.common.ui.components.boxSetSleeves
import org.siloserver.silo.common.ui.components.SpoilerImage
import org.siloserver.silo.common.ui.components.DefaultArtworkKind
import org.siloserver.silo.common.ui.components.ThumbhashImage
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.Card
import androidx.tv.material3.CardDefaults
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import org.siloserver.silo.common.overlays.CardOverlayVariant
import org.siloserver.silo.common.overlays.CardOverlays
import org.siloserver.silo.common.overlays.LocalCardOverlayUiState
import org.siloserver.silo.model.catalog.MediaItemUserState
import org.siloserver.silo.overlays.CardWatchStatus
import org.siloserver.silo.overlays.OverlayData
import org.siloserver.silo.tv.ui.theme.RowDimens
import org.siloserver.silo.tv.ui.theme.cardScaled
import org.siloserver.silo.tv.ui.theme.siloCardDefaults
import org.siloserver.silo.tv.ui.util.tvArtworkAspectRatioForMediaType
import org.siloserver.silo.common.i18n.LocaleFormat
import org.siloserver.silo.common.i18n.currentNumberLocale
import org.siloserver.silo.common.ui.components.WatchProgressBar
import org.siloserver.silo.common.ui.components.WatchProgressBarDefaults

/**
 * The core focusable media card used throughout the TV app.
 *
 * Displays a 2:3 poster with progress bar overlay, watch status, favorite
 * indicator, and a title/year caption below. Uses Compose for TV's [Card]
 * with [siloCardDefaults], so a focused card lifts slightly and gains a
 * white outline, as on tvOS.
 *
 * This is the TV counterpart to the phone app's `MediaCard`. Deliberately
 * doesn't call into the phone class — keeping the two apps' UI layers
 * isolated so we can iterate on TV sizing/focus without breaking mobile.
 */
@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
fun TvMediaCard(
    title: String,
    hideArtwork: Boolean = false,
    posterUrl: String?,
    posterThumbhash: String?,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    year: Int? = null,
    userState: MediaItemUserState? = null,
    progress: Float? = null,
    mediaType: String? = null,
    width: Dp = tvCardWidth(),
    fillWidth: Boolean = false,
    artworkAspectRatio: Float? = null,
    focusRequester: FocusRequester? = null,
    cardModifier: Modifier = Modifier,
    overlay: OverlayData? = null,
    actions: TvMediaCardActions = TvMediaCardActions(),
    /**
     * The item the card shows. A row can keep a card while its item changes;
     * a new item closes the menu, whose actions belong to the old one.
     */
    contentKey: Any? = null,
    onLongClick: (() -> Unit)? = null,
    /** A pill in the artwork's top-start corner, such as a box set's "Box set". */
    badge: String? = null,
    /** A tag in the artwork's bottom-end corner, such as a box set's film count. */
    cornerLabel: String? = null,
    /** Replaces the year line under the title. */
    caption: String? = null,
    /** Line cap for [caption]. */
    captionMaxLines: Int = Int.MAX_VALUE,
    /** Draws a box set's sleeves above the artwork; see [boxSetSleeves]. */
    sleeves: BoxSetSleeveColors? = null,
    /** Outlines the artwork at rest, such as the movie being viewed in its box set row. */
    highlighted: Boolean = false,
) {
    val effectiveAspectRatio = artworkAspectRatio
        ?: tvArtworkAspectRatioForMediaType(mediaType)
        ?: (2f / 3f)
    val height = width / effectiveAspectRatio
    val interactionSource = remember { MutableInteractionSource() }
    val isFocused by interactionSource.collectIsFocusedAsState()

    val cardShape = TvMediaCardShape
    val cardFocus = siloCardDefaults(shape = cardShape, outlined = highlighted)

    var menuExpanded by remember(contentKey) { mutableStateOf(false) }
    val metadata = caption ?: year?.takeIf { it > 0 }?.let { LocaleFormat.integer(it, currentNumberLocale()) }

    Column(
        modifier = if (fillWidth) {
            modifier
        } else {
            modifier.width(width)
        },
    ) {
        TvMediaCardContextMenu(
            expanded = menuExpanded,
            onDismiss = { menuExpanded = false },
            actions = actions,
            isPlayed = userState?.played == true,
            isFavorite = userState?.isFavorite == true,
            isInWatchlist = userState?.inWatchlist == true,
        )

        Box {
            if (sleeves != null) {
                // The card scales inside its own layer, out of reach of anything
                // passed in, so the sleeves sit on a layer behind it that scales
                // the same way (tv-material SurfaceScaleTokens) and grows with it.
                val isPressed by interactionSource.collectIsPressedAsState()
                val targetScale = if (isFocused && !isPressed) cardFocus.focusedScale else 1f
                val sleeveScale by animateFloatAsState(
                    targetValue = targetScale,
                    animationSpec = tween(
                        durationMillis = when {
                            isPressed -> 120
                            isFocused -> 300
                            else -> 500
                        },
                        easing = SleeveScaleEasing,
                    ),
                    label = "box-set-sleeves",
                )
                Box(
                    Modifier
                        .matchParentSize()
                        .graphicsLayer {
                            scaleX = sleeveScale
                            scaleY = sleeveScale
                        }
                        .boxSetSleeves(sleeves),
                )
            }
            Card(
                onClick = onClick,
                onLongClick = onLongClick ?: if (actions.isEmpty) null else { { menuExpanded = true } },
                interactionSource = interactionSource,
                shape = CardDefaults.shape(shape = cardShape),
                scale = cardFocus.scale,
                border = cardFocus.border,
                glow = cardFocus.glow,
                modifier = if (fillWidth) {
                    cardModifier
                        .then(if (focusRequester != null) Modifier.focusRequester(focusRequester) else Modifier)
                        .fillMaxWidth()
                        .aspectRatio(effectiveAspectRatio)
                } else {
                    cardModifier
                        .then(if (focusRequester != null) Modifier.focusRequester(focusRequester) else Modifier)
                        .size(width, height)
                },
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        // The caption sits outside the focusable card, so name it here
                        // too: two episodes of one series share a title.
                        .describesCard(
                            title = metadata?.let { "$title, $it" } ?: title,
                            overlay = overlay,
                            userState = userState,
                            wide = effectiveAspectRatio > 1f,
                            progress = progress,
                            badge,
                            cornerLabel,
                        ),
                ) {
                    SpoilerImage(
                        hidden = hideArtwork,
                        url = posterUrl,
                        thumbhash = posterThumbhash,
                        contentDescription = null,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize(),
                        defaultArtwork = DefaultArtworkKind.forItemType(mediaType),
                    )

                    val hasProgressBar = progress != null && progress > 0f
                    TvCardOverlays(
                        overlay = overlay,
                        userState = userState,
                        wide = effectiveAspectRatio > 1f,
                        hasProgressBar = hasProgressBar,
                        // A grid cell sets the final width. A poster row already knows it.
                        cardWidth = if (fillWidth) null else width,
                    )

                    if (badge != null) {
                        Text(
                            text = badge.displayUppercase(),
                            fontSize = 14.sp,
                            lineHeight = 16.sp,
                            fontWeight = FontWeight.SemiBold,
                            letterSpacing = 0.8.sp,
                            color = Color.White,
                            maxLines = 1,
                            modifier = Modifier
                                .align(Alignment.TopStart)
                                .padding(6.dp)
                                .background(Color.Black.copy(alpha = 0.55f), CircleShape)
                                .border(1.dp, Color.White.copy(alpha = 0.15f), CircleShape)
                                .padding(horizontal = 7.dp, vertical = 2.dp),
                        )
                    }
                    if (cornerLabel != null) {
                        Text(
                            text = cornerLabel,
                            fontSize = 14.sp,
                            lineHeight = 16.sp,
                            fontWeight = FontWeight.Bold,
                            color = Color.White,
                            maxLines = 1,
                            modifier = Modifier
                                .align(Alignment.BottomEnd)
                                .padding(start = 6.dp, end = 6.dp, bottom = 8.dp)
                                .background(Color.Black.copy(alpha = 0.6f), RoundedCornerShape(4.dp))
                                .padding(horizontal = 5.dp, vertical = 1.dp),
                        )
                    }

                    if (hasProgressBar) {
                        WatchProgressBar(
                            progress,
                            height = WatchProgressBarDefaults.TvHeight,
                            belowCornerLabel = cornerLabel != null,
                        )
                    }
                }
            }
        }

        Spacer(modifier = Modifier.height(11.dp))

        // The card above already says both lines.
        Column(modifier = Modifier.clearAndSetSemantics {}) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleSmall.copy(
                    fontSize = 15.5.sp,
                    lineHeight = 18.5.sp,
                ),
                color = if (isFocused) {
                    Color.White
                } else {
                    Color.White.copy(alpha = 0.78f)
                },
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.fillMaxWidth(),
            )

            if (metadata != null) {
                Text(
                    text = metadata,
                    style = MaterialTheme.typography.bodySmall.copy(
                        fontSize = 14.sp,
                        lineHeight = 18.sp,
                    ),
                    color = Color.White.copy(alpha = 0.70f),
                    maxLines = if (caption != null) captionMaxLines else Int.MAX_VALUE,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
    }
}

/**
 * Default width used by the TV media card. tvOS uses 260×390pt; Skyline maps
 * that to Android TV as 130×195dp.
 */
val TvCardWidth: Dp = RowDimens.PosterWidth

/** [TvCardWidth] scaled by the active poster-size preference. */
@Composable
fun tvCardWidth(): Dp = TvCardWidth.cardScaled()

/** Wide stills on Home and On Deck share the same metadata scale and progress clearance. */
private const val WideOverlayScale = 0.7f

@Composable
internal fun TvCardOverlays(
    overlay: OverlayData?,
    userState: MediaItemUserState?,
    wide: Boolean,
    hasProgressBar: Boolean,
    cardWidth: Dp? = null,
) {
    val state = LocalCardOverlayUiState.current
    CardOverlays(
        data = overlay.takeIf { state.enabled },
        prefs = state.prefs,
        watchStatus = CardWatchStatus.of(userState),
        isTv = true,
        variant = if (wide) CardOverlayVariant.Wide else CardOverlayVariant.Poster,
        cardWidth = cardWidth,
        scale = if (wide) WideOverlayScale else 1f,
        // Wide cards reserve the bar's fixed height here, before the metadata scales.
        // Posters use the renderer's built-in progress clearance.
        bottomInset = when {
            !wide -> null
            hasProgressBar -> WatchProgressBarDefaults.BadgeClearance / WideOverlayScale
            else -> 12.dp
        },
        hasProgressBar = !wide && hasProgressBar,
    )
}

/** tv-material's focus scale easing (SurfaceScaleTokens.enterEasing). */
private val SleeveScaleEasing = CubicBezierEasing(0f, 0f, 0.2f, 1f)

/** Hoisted so every card shares one instance instead of allocating a shape per composition. */
private val TvMediaCardShape = RoundedCornerShape(8.dp)
