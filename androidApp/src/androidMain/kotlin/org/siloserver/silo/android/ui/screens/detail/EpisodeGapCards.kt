package org.siloserver.silo.android.ui.screens.detail

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.UnfoldMore
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.toggleableState
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.siloserver.silo.common.R as CommonR
import org.siloserver.silo.common.episodegaps.EpisodeGapFoldStill
import org.siloserver.silo.common.episodegaps.EpisodeGapRail
import org.siloserver.silo.common.episodegaps.EpisodeGapStackEdges
import org.siloserver.silo.common.episodegaps.EpisodeGapStackStill
import org.siloserver.silo.common.episodegaps.EpisodeGapStill
import org.siloserver.silo.common.episodegaps.EpisodeGapTag
import org.siloserver.silo.common.episodegaps.GapRequestChip
import org.siloserver.silo.common.episodegaps.followToggleState
import org.siloserver.silo.common.episodegaps.gapChipHint
import org.siloserver.silo.common.episodegaps.gapAccessibilityLabel
import org.siloserver.silo.common.episodegaps.gapRelativeText
import org.siloserver.silo.common.episodegaps.gapTitle
import org.siloserver.silo.common.episodegaps.runCode
import org.siloserver.silo.common.episodegaps.stackAiredText
import org.siloserver.silo.common.episodegaps.stackCountText
import org.siloserver.silo.model.catalog.EpisodeGapKind
import org.siloserver.silo.model.catalog.EpisodeRailEntry
import org.siloserver.silo.viewmodel.GapRequestState

/**
 * A phone season rail card for an episode the library has no file for:
 * upcoming, missing (with the season's Request chip), a folded run of missing
 * episodes (tap to unfold), or a Fold card at either end of an unfolded run.
 * Same footprint as [EpisodeRailCard]; none of them plays or selects.
 */
@Composable
internal fun EpisodeGapRailCard(
    entry: EpisodeRailEntry,
    rail: EpisodeGapRail,
    cardWidth: Dp,
    reservesNowViewing: Boolean,
) {
    val resources = LocalResources.current
    val stillModifier = Modifier.fillMaxWidth().aspectRatio(16f / 9f)
    Column(
        modifier = Modifier.width(cardWidth),
        // A stack's edges fill the gap above its caption.
        verticalArrangement = Arrangement.spacedBy(if (entry is EpisodeRailEntry.Stack) 0.dp else StillToCaption),
    ) {
        when (entry) {
            is EpisodeRailEntry.Gap -> {
                val gap = entry.gap
                val label = gapAccessibilityLabel(resources, gap)
                EpisodeGapStill(
                    gap = gap,
                    art = rail.art(gap),
                    modifier = stillModifier.semantics { contentDescription = label },
                    accessory = { if (gap.kind == EpisodeGapKind.Missing) RequestChip(rail, entry) },
                )
                GapCaption(reservesNowViewing, title = gapTitle(resources, gap), italic = gap.kind == EpisodeGapKind.Upcoming) {
                    EpisodeGapTag(gap.kind)
                    gapRelativeText(gap)?.let { CaptionNote(it) }
                }
            }
            is EpisodeRailEntry.Stack -> {
                val run = entry.run
                val count = stackCountText(run)
                val aired = stackAiredText(run)
                val code = runCode(resources, run)
                EpisodeGapStackStill(
                    run = run,
                    art = rail.art(run.first),
                    modifier = stillModifier
                        .clip(RoundedCornerShape(8.dp))
                        .semantics { contentDescription = "$code, $count, $aired" }
                        .clickable(role = Role.Button) { rail.toggleRun(run) },
                    accessory = { RequestChip(rail, entry) },
                )
                EpisodeGapStackEdges(edgeHeight = StillToCaption / 2, modifier = Modifier.fillMaxWidth())
                GapCaption(reservesNowViewing, title = code, italic = false) {
                    EpisodeGapTag(EpisodeGapKind.Missing)
                    Row(
                        modifier = Modifier.clickable { rail.toggleRun(run) },
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(3.dp),
                    ) {
                        Icon(Icons.Outlined.UnfoldMore, contentDescription = null, tint = DetailTertiaryText, modifier = Modifier.size(13.dp))
                        CaptionNote(stringResource(CommonR.string.detail_missing_showAll))
                    }
                }
            }
            is EpisodeRailEntry.Fold -> {
                EpisodeGapFoldStill(
                    run = entry.run,
                    modifier = stillModifier.clickable(role = Role.Button) { rail.toggleRun(entry.run) },
                )
            }
            // Only TV's continuous rail marks skipped seasons.
            is EpisodeRailEntry.Episode, is EpisodeRailEntry.SeasonGap -> Unit
        }
    }
}

private val StillToCaption = 8.dp

@Composable
private fun RequestChip(rail: EpisodeGapRail, entry: EpisodeRailEntry) {
    val seasonNumber = entry.seasonNumber
    val state = rail.requestState(seasonNumber)
    val hint = gapChipHint(state, seasonNumber)
    // Once the write and its reads settle, Pending means the read failed.
    // Refresh only the offer, even if the original request went through.
    val refreshStatus = state == GapRequestState.Pending && rail.requestingSeason == null
    val action: (() -> Unit)? = if (refreshStatus) ({ rail.revisit(entry) }) else rail.chipAction(seasonNumber)
    val toggle = state.followToggleState()
    GapRequestChip(
        state = state,
        followPending = rail.followPending,
        refreshStatus = refreshStatus,
        modifier = if (action != null || toggle != null) {
            Modifier
                .clip(RoundedCornerShape(50))
                .clickable(
                    enabled = action != null,
                    role = if (toggle != null) Role.Switch else Role.Button,
                    onClickLabel = hint,
                ) { action?.invoke() }
                .then(if (toggle != null) Modifier.semantics { toggleableState = toggle } else Modifier)
        } else {
            Modifier
        },
    )
}

/** Muted "code · title", then the tag row; keeps the NOW VIEWING row's room like the episode cards. */
@Composable
private fun GapCaption(
    reservesNowViewing: Boolean,
    title: String,
    italic: Boolean,
    tags: @Composable () -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        if (reservesNowViewing) {
            Text(
                text = stringResource(CommonR.string.detail_nowViewing),
                fontSize = 9.sp,
                fontWeight = FontWeight.Black,
                letterSpacing = 0.8.sp,
                // Same box as the episode card's badge, so the titles line up.
                modifier = Modifier.alpha(0f).clearAndSetSemantics {}.padding(horizontal = 5.dp, vertical = 2.dp),
            )
        }
        Text(
            text = title,
            style = MaterialTheme.typography.bodyMedium,
            fontWeight = FontWeight.SemiBold,
            fontStyle = if (italic) FontStyle.Italic else FontStyle.Normal,
            color = DetailTertiaryText,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            tags()
        }
    }
}

@Composable
private fun CaptionNote(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.labelSmall,
        color = DetailTertiaryText,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
    )
}
