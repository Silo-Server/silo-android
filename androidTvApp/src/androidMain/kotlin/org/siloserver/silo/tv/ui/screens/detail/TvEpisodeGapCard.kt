package org.siloserver.silo.tv.ui.screens.detail

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.border
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.scale
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.toggleableState
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.Alignment
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalDensity
import androidx.tv.material3.Text
import org.siloserver.silo.common.cards.LocalGapSpoilerPrefs
import org.siloserver.silo.common.R as CommonR
import org.siloserver.silo.common.episodegaps.EpisodeGapFoldStill
import org.siloserver.silo.common.episodegaps.EpisodeGapRail
import org.siloserver.silo.common.episodegaps.EpisodeGapStackEdges
import org.siloserver.silo.common.episodegaps.EpisodeGapStackStill
import org.siloserver.silo.common.episodegaps.EpisodeGapStill
import org.siloserver.silo.common.episodegaps.EpisodeGapTag
import org.siloserver.silo.common.episodegaps.GapIcons
import org.siloserver.silo.common.episodegaps.GapRequestChip
import org.siloserver.silo.common.episodegaps.followToggleState
import org.siloserver.silo.common.episodegaps.gapChipHint
import org.siloserver.silo.common.episodegaps.gapAirDate
import org.siloserver.silo.common.episodegaps.gapAccessibilityLabel
import org.siloserver.silo.common.episodegaps.gapRelativeText
import org.siloserver.silo.common.episodegaps.gapTitle
import org.siloserver.silo.common.episodegaps.runCode
import org.siloserver.silo.common.episodegaps.stackAiredText
import org.siloserver.silo.common.episodegaps.stackCountText
import org.siloserver.silo.common.i18n.localizedResources
import org.siloserver.silo.common.i18n.text
import org.siloserver.silo.common.episodegaps.seasonPickerAccessibilityLabel
import org.siloserver.silo.common.episodegaps.seasonRunText
import org.siloserver.silo.model.catalog.EpisodeCodeStyle
import org.siloserver.silo.model.catalog.EpisodeGap
import org.siloserver.silo.model.catalog.EpisodeListItem
import org.siloserver.silo.model.catalog.SeasonPickerEntry
import org.siloserver.silo.model.catalog.EpisodeGapKind
import org.siloserver.silo.model.catalog.EpisodeLabel
import org.siloserver.silo.model.catalog.EpisodeRailEntry
import org.siloserver.silo.model.catalog.GapImage
import org.siloserver.silo.model.catalog.MissingRun
import org.siloserver.silo.tv.ui.components.TvHeroFactToken
import org.siloserver.silo.tv.ui.components.TvPrimaryPillButton
import org.siloserver.silo.tv.ui.components.tvEpisodeCardWidth
import org.siloserver.silo.tv.ui.theme.CardOutline
import org.siloserver.silo.tv.ui.theme.SiloOnSurface
import org.siloserver.silo.tv.ui.theme.cardFocusedScale
import org.siloserver.silo.viewmodel.GapHeaderButton
import org.siloserver.silo.viewmodel.GapRequestState

/**
 * The Series page's rail card for an episode the library has no file for,
 * at the episode cards' footprint. Select on a single missing card requests
 * its season, on a stack unfolds it, and on a Fold card folds the run back
 * ([onFoldedFromEnd] when that was the run's end card, whose slot goes away).
 * Long press on a missing card or a stack requests the season. Upcoming
 * cards, and missing ones that can't be requested now, offer no action and
 * are only focusable.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun TvEpisodeGapCard(
    entry: EpisodeRailEntry,
    rail: EpisodeGapRail,
    onFoldedFromEnd: (MissingRun) -> Unit,
    modifier: Modifier = Modifier,
) {
    val cardWidth = tvEpisodeCardWidth()
    val stillHeight = cardWidth * (9f / 16f)
    val shape = RoundedCornerShape(8.dp)
    val drawScale = cardWidth / 250.dp
    val resources = localizedResources()
    val interactionSource = remember { MutableInteractionSource() }
    val isFocused by interactionSource.collectIsFocusedAsState()
    val focusedScale = cardFocusedScale()
    val scale by animateFloatAsState(
        targetValue = if (isFocused) focusedScale else 1f,
        animationSpec = tween(durationMillis = 180),
        label = "gapCardScale",
    )
    val season = entry.seasonNumber
    val requestState = rail.requestState(season)
    // Request the season, or follow someone else's request for it. A follow
    // card keeps its press while the follow is in flight (the controller
    // ignores it then): dropping it would swap the card's focus target and
    // focus would fall to the hero.
    val request: (() -> Unit)? = rail.chipAction(season)
        ?: { rail.toggleFollow(season) }.takeIf { requestState.followToggleState() != null }
    // Only the actions a press really takes: an upcoming card, or a missing
    // one whose season can't be requested or followed now, offers none and
    // is only focusable, for the hero.
    val onClick: (() -> Unit)? = when (entry) {
        is EpisodeRailEntry.Gap -> request.takeIf { entry.gap.kind == EpisodeGapKind.Missing }
        is EpisodeRailEntry.Stack -> ({ rail.toggleRun(entry.run) })
        is EpisodeRailEntry.Fold -> ({
            rail.toggleRun(entry.run)
            if (entry.atEnd) onFoldedFromEnd(entry.run)
        })
        // The rail draws a season marker as its own card.
        is EpisodeRailEntry.Episode, is EpisodeRailEntry.SeasonGap -> null
    }
    // A follow in flight: the controller ignores another press, so TalkBack
    // isn't offered one. A single card keeps its press for focus but reads
    // as disabled; a stack still unfolds, so it only loses its long press.
    val followWaits = rail.followPending && requestState.followToggleState() != null
    val onLongClick: (() -> Unit)? = when (entry) {
        is EpisodeRailEntry.Stack -> request.takeUnless { followWaits }
        is EpisodeRailEntry.Gap -> request.takeIf { entry.gap.kind == EpisodeGapKind.Missing }
        else -> null
    }
    // TalkBack names the request or follow where a press makes it: select on
    // a single missing card, and long press on it or a stack (select unfolds
    // a stack).
    val requestHint = gapChipHint(requestState, season).takeIf { request != null }
    val isMissingCard = entry is EpisodeRailEntry.Gap && entry.gap.kind == EpisodeGapKind.Missing
    // A single missing card toggles the follow, so it reads as a switch.
    val followToggle = requestState.followToggleState().takeIf { isMissingCard }

    Column(
        modifier = modifier
            .width(cardWidth)
            .then(
                if (onClick == null && onLongClick == null) {
                    Modifier.focusable(interactionSource = interactionSource)
                } else {
                    Modifier.combinedClickable(
                        interactionSource = interactionSource,
                        indication = null,
                        onClickLabel = requestHint.takeIf { isMissingCard },
                        onClick = onClick ?: {},
                        onLongClickLabel = requestHint.takeIf { onLongClick != null },
                        onLongClick = onLongClick,
                    )
                },
            )
            .then(if (followToggle != null) Modifier.semantics { toggleableState = followToggle } else Modifier)
            .then(if (isMissingCard && followWaits) Modifier.semantics { disabled() } else Modifier),
        // A stack's edges fill the gap above its caption.
        verticalArrangement = Arrangement.spacedBy(if (entry is EpisodeRailEntry.Stack) 0.dp else SeriesStillToCaption),
    ) {
        // The episode cards' focus look: lift, shadow and outline.
        val focusLook = Modifier
            .shadow(if (isFocused) CardOutline.shadowElevation else 0.dp, shape, ambientColor = Color.Black, spotColor = Color.Black)
            .then(if (isFocused) Modifier.border(CardOutline.width, CardOutline.color, shape) else Modifier)
        val stillModifier = Modifier
            .width(cardWidth)
            .height(stillHeight)
            .scale(scale)
            .then(focusLook)
        when (entry) {
            is EpisodeRailEntry.Gap -> {
                val gap = entry.gap
                val label = gapAccessibilityLabel(resources, gap)
                EpisodeGapStill(
                    gap = gap,
                    art = rail.art(gap),
                    scale = drawScale,
                    modifier = stillModifier.semantics { contentDescription = label },
                    accessory = {
                        if (gap.kind == EpisodeGapKind.Missing) {
                            GapRequestChip(requestState, scale = drawScale, followPending = rail.followPending)
                        }
                    },
                )
                GapCaption(gapTitle(resources, gap), italic = gap.kind == EpisodeGapKind.Upcoming) {
                    EpisodeGapTag(gap.kind, drawScale)
                    gapRelativeText(gap)?.let { CaptionNote(it) }
                }
            }
            is EpisodeRailEntry.Stack -> {
                val run = entry.run
                val code = runCode(resources, run)
                val count = stackCountText(run)
                val aired = stackAiredText(run)
                // The front card takes the focus look; its edges lift with it
                // but never get the outline.
                Column(Modifier.width(cardWidth).scale(scale)) {
                    EpisodeGapStackStill(
                        run = run,
                        art = rail.art(run.first),
                        scale = drawScale,
                        outlined = !isFocused,
                        modifier = Modifier
                            .width(cardWidth)
                            .height(stillHeight)
                            .then(focusLook)
                            .semantics { contentDescription = "$code, $count, $aired" },
                        accessory = {
                            // Focused, the chip says a long press acts.
                            val holdLabel = when (requestState) {
                                GapRequestState.Requestable ->
                                    stringResource(CommonR.string.detail_missing_holdToRequest, run.seasonNumber)
                                GapRequestState.NotifyMe -> stringResource(CommonR.string.detail_missing_holdToNotify)
                                GapRequestState.Notifying -> stringResource(CommonR.string.detail_missing_holdToStopNotifying)
                                else -> null
                            }
                            GapRequestChip(
                                requestState,
                                scale = drawScale,
                                label = holdLabel.takeIf { isFocused && !rail.followPending },
                                followPending = rail.followPending,
                            )
                        },
                    )
                    EpisodeGapStackEdges(
                        edgeHeight = SeriesStillToCaption / 2,
                        scale = drawScale,
                        modifier = Modifier.width(cardWidth),
                    )
                }
                GapCaption(code, italic = false) {
                    EpisodeGapTag(EpisodeGapKind.Missing, drawScale)
                    CaptionNote(stringResource(CommonR.string.detail_missing_showAll))
                }
            }
            is EpisodeRailEntry.Fold -> {
                Box(stillModifier) {
                    EpisodeGapFoldStill(run = entry.run, scale = drawScale, focused = isFocused, modifier = Modifier.fillMaxSize())
                }
                GapCaption("", italic = false) {}
            }
            is EpisodeRailEntry.Episode, is EpisodeRailEntry.SeasonGap -> Unit
        }
    }
}

/**
 * The continuous rail's marker for the missing seasons it skips between two
 * library seasons: the missing stack's look, named as their season picker
 * entry is ("Seasons 2–37", or "Season 2" alone). Select does what that
 * entry does ([onClick]).
 */
@Composable
internal fun TvSeasonGapCard(
    entry: EpisodeRailEntry.SeasonGap,
    rail: EpisodeGapRail,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val cardWidth = tvEpisodeCardWidth()
    val stillHeight = cardWidth * (9f / 16f)
    val shape = RoundedCornerShape(8.dp)
    val drawScale = cardWidth / 250.dp
    val interactionSource = remember { MutableInteractionSource() }
    val isFocused by interactionSource.collectIsFocusedAsState()
    val focusedScale = cardFocusedScale()
    val scale by animateFloatAsState(
        targetValue = if (isFocused) focusedScale else 1f,
        animationSpec = tween(durationMillis = 180),
        label = "seasonGapCardScale",
    )
    val first = entry.seasons.first()
    // The picker entry it stands for names it and labels it for TalkBack.
    val pickerEntry = entry.run?.let { SeasonPickerEntry.Run(it) } ?: SeasonPickerEntry.Unavailable(first)
    val title = seasonRunText(pickerEntry) ?: tvSeasonPickerLabel(localizedResources(), first.toSeason())
    val label = seasonPickerAccessibilityLabel(pickerEntry, title) ?: title
    val markerArt = remember(rail, entry) { rail.markerArt(entry) }
    // Drawn as a missing card of the first season, so it keeps the gap cards' art, pill and outline.
    val gap = remember(first) {
        EpisodeGap(EpisodeListItem(contentId = first.contentId, seasonNumber = first.seasonNumber, episodeNumber = 0), EpisodeGapKind.Missing)
    }
    Column(
        modifier = modifier
            .width(cardWidth)
            .combinedClickable(interactionSource = interactionSource, indication = null, onClick = onClick)
            .semantics(mergeDescendants = true) { contentDescription = label },
    ) {
        val focusLook = Modifier
            .shadow(if (isFocused) CardOutline.shadowElevation else 0.dp, shape, ambientColor = Color.Black, spotColor = Color.Black)
            .then(if (isFocused) Modifier.border(CardOutline.width, CardOutline.color, shape) else Modifier)
        Column(Modifier.width(cardWidth).scale(scale)) {
            EpisodeGapStill(
                gap = gap,
                art = markerArt.firstOrNull(),
                artFallbacks = markerArt.drop(1),
                scale = drawScale,
                pillText = title,
                outlined = !isFocused,
                modifier = Modifier.width(cardWidth).height(stillHeight).then(focusLook),
            )
            EpisodeGapStackEdges(edgeHeight = SeriesStillToCaption / 2, scale = drawScale, modifier = Modifier.width(cardWidth))
        }
        GapCaption(title, italic = false) {
            EpisodeGapTag(EpisodeGapKind.Missing, drawScale)
        }
    }
}

/** The episode cards' two caption lines: muted title, then the tag row. */
@Composable
private fun GapCaption(title: String, italic: Boolean, tags: @Composable () -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(SeriesCaptionLineGap)) {
        Text(
            text = title,
            style = SeriesCaptionTitleStyle,
            fontStyle = if (italic) FontStyle.Italic else FontStyle.Normal,
            color = SiloOnSurface.copy(alpha = 0.6f),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Row(
            modifier = Modifier.height(LocalDensity.current.run { SeriesCaptionMetadataStyle.lineHeight.toDp() }),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            tags()
        }
    }
}

@Composable
private fun CaptionNote(text: String) {
    Text(
        text = text,
        style = SeriesCaptionMetadataStyle,
        color = SiloOnSurface.copy(alpha = 0.6f),
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
    )
}

/** What the Series hero shows while a gap card has focus. */
internal class TvGapHero(
    val title: String,
    val overview: String?,
    val sourceTokens: List<String>,
    val facts: List<TvHeroFactToken>,
    /**
     * The same art as the focused card: the episode's still, else the season
     * or series poster; null draws no artwork rather than another episode's.
     */
    val still: GapImage?,
    /** Null when the gap offers nothing: a missing episode whose season can't be requested, or a Fold card. */
    val button: TvGapHeroButton?,
)

/** The header's one button; [onClick] is null when it only shows a state and is drawn dimmed. */
internal class TvGapHeroButton(
    val label: String,
    val icon: ImageVector,
    val onClick: (() -> Unit)?,
    /** Off for Notify me, On for Notifying; null for the other buttons. */
    val toggle: ToggleableState? = null,
    /** A follow is in flight: the button waits, dimmed, and keeps its focus. */
    val pending: Boolean = false,
    /** The season's request is being sent; a held Requesting… without one doesn't spin. */
    val requesting: Boolean = false,
) {
    /** It offers a press the controller takes now. */
    val acting: Boolean get() = onClick != null && !pending && !requesting

    /**
     * The same button, showing what it shows but no longer acting: a held
     * Notify me or Notifying is no longer a switch TalkBack offers.
     */
    fun inert(): TvGapHeroButton = TvGapHeroButton(label, icon, onClick = null)
}

/**
 * The gap hero's one button. One that stops acting under focus (Request →
 * Requesting…) stays focusable but inert, as the request page's primary
 * action does, so focus stays in the hero. When the season's button goes
 * away under focus (the server refused its request), the last one that
 * acted stays, inert, until focus leaves it. [holdKey] names the focused gap.
 */
@Composable
internal fun TvGapHeroActionButton(
    button: TvGapHeroButton?,
    holdKey: Any?,
    modifier: Modifier = Modifier,
    focusRequester: FocusRequester? = null,
) {
    var focused by remember(holdKey) { mutableStateOf(false) }
    // The last button that acted, read only on a later composition once the
    // season has no button: a refusal after Requesting… shows the Request it
    // answered, not a frozen Requesting…. Only an applied composition sets it.
    val last = remember(holdKey) { arrayOfNulls<TvGapHeroButton>(1) }
    SideEffect { if (button?.acting == true) last[0] = button }
    val shown = button ?: last[0]?.takeIf { focused }?.inert() ?: return
    // Spins like the rail's follow chip while its follow or request is in flight.
    val busy = shown.pending || shown.requesting
    TvPrimaryPillButton(
        stableHero = true,
        icon = shown.icon,
        title = shown.label,
        busy = busy,
        // A state, not an action: no click to offer.
        onClick = shown.onClick,
        // Airs, Requesting and Requested only show a state: dimmed, and
        // focus skips them on the way in, but one already focused keeps it.
        // A follow in flight dims the toggle too.
        enabled = shown.onClick != null || focused,
        modifier = modifier
            .onFocusChanged { focused = it.isFocused }
            .widthIn(min = 170.dp)
            .alpha(if (shown.onClick != null && !shown.pending) 1f else 0.5f)
            .then(
                shown.toggle?.let { toggle -> Modifier.semantics { toggleableState = toggle } }
                    ?: Modifier,
            )
            // It keeps its press for focus, but TalkBack isn't offered one
            // the controller ignores.
            .then(if (shown.pending) Modifier.semantics { disabled() } else Modifier)
            .then(if (busy) Modifier.semantics { progressBarRangeInfo = ProgressBarRangeInfo.Indeterminate } else Modifier),
        focusRequester = focusRequester,
    )
}

/**
 * The hero for a focused gap card: the upcoming or missing episode's code,
 * title, air date and description with "Airs …" (disabled) or the season
 * request as the main button; for a run, "Missing · S60·E101–E200" with its
 * count and air dates. Nothing in it acts on another episode.
 */
@Composable
internal fun rememberTvGapHero(entry: EpisodeRailEntry, rail: EpisodeGapRail, episodeLabels: String?): TvGapHero {
    val resources = localizedResources()
    val gap = (entry as? EpisodeRailEntry.Gap)?.gap
    val run = (entry as? EpisodeRailEntry.Stack)?.run ?: (entry as? EpisodeRailEntry.Fold)?.run
    val season = gap?.episode?.seasonNumber ?: run?.seasonNumber ?: 0
    val requestState = rail.requestState(season)
    val missingTag = stringResource(CommonR.string.detail_missing_tag)
    val kind = gap?.kind ?: EpisodeGapKind.Missing
    // A Fold card only folds its run back: the stack carries the run's request or follow.
    val button = when (val shown = GapHeaderButton.of(kind, requestState).takeUnless { entry is EpisodeRailEntry.Fold }) {
        null -> null
        else -> TvGapHeroButton(
            label = when (shown) {
                GapHeaderButton.Request -> stringResource(CommonR.string.detail_missing_requestSeason, season)
                GapHeaderButton.Requesting -> stringResource(CommonR.string.detail_missing_requesting)
                GapHeaderButton.Requested -> stringResource(CommonR.string.detail_missing_requested)
                GapHeaderButton.NotifyMe -> stringResource(CommonR.string.detail_missing_notifyMe)
                GapHeaderButton.Notifying -> stringResource(CommonR.string.detail_missing_notifying)
                GapHeaderButton.Airs -> stringResource(
                    CommonR.string.detail_upcoming_airsButton,
                    gapAirDate(requireNotNull(gap)),
                )
            },
            icon = when (shown) {
                GapHeaderButton.Request -> GapIcons.Request
                GapHeaderButton.Requesting, GapHeaderButton.Requested -> GapIcons.Requested
                GapHeaderButton.NotifyMe -> GapIcons.NotifyMe
                GapHeaderButton.Notifying -> GapIcons.Notifying
                GapHeaderButton.Airs -> GapIcons.AirDate
            },
            // The follow toggle keeps its press while a follow is in flight
            // (the controller ignores it then), so it keeps focus; Request
            // gives way to the dimmed Requesting.
            onClick = when {
                shown.follows -> ({ rail.toggleFollow(season) })
                shown.acts -> ({ rail.request(season) })
                else -> null
            },
            toggle = requestState.followToggleState().takeIf { shown.follows },
            pending = shown.follows && rail.followPending,
            // Requesting… also holds a season whose re-read failed after its
            // request ended; only a request still being sent spins.
            requesting = shown == GapHeaderButton.Requesting && rail.requestingSeason == season,
        )
    }
    if (run != null) {
        return TvGapHero(
            title = runCode(resources, run),
            overview = stackCountText(run) + " · " + stackAiredText(run),
            sourceTokens = listOf(
                missingTag,
                EpisodeLabel.code(
                    run.seasonNumber,
                    run.first.episodeNumber,
                    EpisodeCodeStyle.Dotted,
                    run.last.episodeNumber,
                ).text(resources),
            ),
            facts = emptyList(),
            still = rail.art(run.first),
            button = button,
        )
    }
    val shown = requireNotNull(gap)
    val spoilers = LocalGapSpoilerPrefs.current
    val upcoming = shown.kind == EpisodeGapKind.Upcoming
    return TvGapHero(
        title = shown.episode.title?.trim()?.takeIf { it.isNotEmpty() } ?: gapTitle(resources, shown),
        // A gap is never watched, so the profile's spoiler settings always apply.
        overview = shown.episode.overview.takeUnless { spoilers.hidesOverview(unwatched = true) },
        sourceTokens = listOf(
            stringResource(if (upcoming) CommonR.string.detail_upcoming_tag else CommonR.string.detail_missing_tag),
        ) + TvDetailMetadata.seriesEpisodeSourceTokens(resources, shown.episode, episodeLabels),
        facts = listOfNotNull(
            TvDetailMetadata.abbreviatedDate(shown.episode.airDate)?.let { TvHeroFactToken.TextToken(it) },
        ),
        still = rail.art(shown),
        button = button,
    )
}
