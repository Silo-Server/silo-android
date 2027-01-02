package org.siloserver.silo.android.ui.screens.audiobook

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/** How the audiobook player arranges itself, from the size of its window. */
internal enum class AudiobookPlayerLayout {
    /** The phone's single column. */
    Portrait,

    /** A window lying down with little height, such as a phone on its side. Apple's tent layout. */
    Short,

    /** A tablet or open foldable standing up: large art, with the inspector opening in place. */
    Stage,

    /** A tablet or open foldable lying down, or a fold held like a book: the player beside the inspector. */
    Split,
}

/**
 * Apple's `AudioFullPlayerLayout.mode` thresholds, in dp. A fold [heldLikeABook]
 * takes the two panes in either orientation, so nothing lies across the hinge.
 */
internal fun audiobookPlayerLayout(widthDp: Float, heightDp: Float, heldLikeABook: Boolean): AudiobookPlayerLayout = when {
    widthDp > heightDp && widthDp >= 480f && heightDp <= 520f -> AudiobookPlayerLayout.Short
    heldLikeABook && widthDp >= 580f -> AudiobookPlayerLayout.Split
    widthDp > heightDp && widthDp >= 760f -> AudiobookPlayerLayout.Split
    heightDp >= widthDp && widthDp >= 580f -> AudiobookPlayerLayout.Stage
    else -> AudiobookPlayerLayout.Portrait
}

/** The pieces every layout arranges. */
internal class AudiobookPlayerParts(
    val topBar: @Composable () -> Unit,
    val cover: @Composable (Modifier) -> Unit,
    val title: @Composable (TextAlign) -> Unit,
    /** The timeline and transport, or the spinner while the book starts. */
    val controls: @Composable () -> Unit,
    /** Speed, skip, sleep and chapters. */
    val chips: @Composable () -> Unit,
    val about: @Composable () -> Unit,
    val inspector: @Composable (Modifier) -> Unit,
    /** The compact line above an inspector that takes the player's place. */
    val inspectorHeader: @Composable () -> Unit,
)

/**
 * The phone's column. Apple caps it at 560pt, centered, so a window that is
 * wide but too low for another layout keeps the phone's proportions.
 */
@Composable
internal fun PortraitAudiobookPlayer(parts: AudiobookPlayerParts) {
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
        Column(
            modifier = Modifier
                .widthIn(max = 560.dp)
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            parts.topBar()
            Spacer(Modifier.height(16.dp))
            parts.cover(Modifier.padding(horizontal = 36.dp).widthIn(max = 420.dp).fillMaxWidth())
            Spacer(Modifier.height(28.dp))
            parts.title(TextAlign.Center)
            Spacer(Modifier.height(24.dp))
            parts.controls()
            Spacer(Modifier.height(26.dp))
            parts.chips()
            parts.about()
        }
    }
}

/** Cover beside the controls. Play stays on screen at a phone's height; the rest scrolls if text is large. */
@Composable
internal fun ShortAudiobookPlayer(parts: AudiobookPlayerParts) {
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val coverSide = minOf(maxHeight * 0.72f, maxWidth * 0.36f).coerceIn(120.dp, 296.dp)
        Row(
            modifier = Modifier.fillMaxSize().padding(horizontal = 24.dp),
            horizontalArrangement = Arrangement.spacedBy(24.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            parts.cover(Modifier.size(coverSide))
            Column(
                modifier = Modifier.weight(1f).fillMaxHeight().verticalScroll(rememberScrollState()),
            ) {
                parts.topBar()
                parts.title(TextAlign.Start)
                Spacer(Modifier.height(4.dp))
                parts.controls()
                Spacer(Modifier.height(12.dp))
                parts.chips()
                Box(Modifier.padding(horizontal = 8.dp)) { parts.about() }
                Spacer(Modifier.height(16.dp))
            }
        }
    }
}

/** Apple's `ExpandedPortraitAudioPlayerLayout`: large art, or the inspector in its place. */
@Composable
internal fun StageAudiobookPlayer(parts: AudiobookPlayerParts, inspectorOpen: Boolean) {
    if (inspectorOpen) {
        Column(
            modifier = Modifier.fillMaxSize().padding(horizontal = 24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Box(Modifier.widthIn(max = 640.dp).padding(vertical = 12.dp)) { parts.inspectorHeader() }
            parts.inspector(Modifier.widthIn(max = 640.dp).fillMaxWidth().weight(1f).padding(bottom = 20.dp))
        }
        return
    }
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val coverSide = minOf(maxWidth * 0.48f, maxHeight * 0.35f).coerceIn(240.dp, 372.dp)
        val height = maxHeight
        Column(
            modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()).heightIn(min = height).padding(horizontal = 24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.SpaceBetween,
        ) {
            parts.topBar()
            Column(
                modifier = Modifier.widthIn(max = 540.dp).padding(vertical = 24.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(28.dp),
            ) {
                parts.cover(Modifier.size(coverSide))
                parts.title(TextAlign.Center)
                parts.controls()
                parts.chips()
            }
            Box(Modifier.widthIn(max = 540.dp).padding(bottom = 24.dp)) { parts.about() }
        }
    }
}

/**
 * Apple's `SplitAudioPlayerLayout`: the player beside the inspector, or the cover
 * beside the controls without it. A fold held like a book lies in the middle of
 * the window, so its [hingeWidth] makes both sides equal, with the hinge between them.
 */
@Composable
internal fun SplitAudiobookPlayer(parts: AudiobookPlayerParts, inspectorOpen: Boolean, hingeWidth: Dp?) {
    Column(Modifier.fillMaxSize().padding(horizontal = 24.dp)) {
        parts.topBar()
        BoxWithConstraints(Modifier.fillMaxWidth().weight(1f).padding(top = 8.dp, bottom = 16.dp)) {
            val paneHeight = maxHeight
            val gap = when {
                hingeWidth != null -> hingeWidth + 24.dp
                inspectorOpen -> 24.dp
                else -> 48.dp
            }
            val half = (maxWidth - gap) / 2
            if (inspectorOpen) {
                val inspectorWidth = if (hingeWidth != null) half else ((maxWidth - gap) * 0.44f).coerceIn(332.dp, 396.dp)
                // The title, controls and chips need about 330dp; the cover takes what they leave.
                val coverSide = minOf(paneHeight - 330.dp, (maxWidth - inspectorWidth) * 0.56f).coerceIn(120.dp, 276.dp)
                Row(Modifier.fillMaxSize(), horizontalArrangement = Arrangement.spacedBy(gap)) {
                    Pane(Modifier.weight(1f), paneHeight) {
                        Column(
                            modifier = Modifier.widthIn(max = 460.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(20.dp),
                        ) {
                            parts.cover(Modifier.size(coverSide))
                            parts.title(TextAlign.Center)
                            parts.controls()
                            parts.chips()
                        }
                    }
                    parts.inspector(Modifier.width(inspectorWidth).fillMaxHeight())
                }
            } else {
                val coverWidth = if (hingeWidth != null) half else (maxWidth * 0.36f).coerceIn(220.dp, 368.dp)
                val coverSide = minOf(paneHeight * 0.6f, coverWidth).coerceIn(220.dp, 368.dp)
                Row(
                    modifier = Modifier.fillMaxSize(),
                    horizontalArrangement = Arrangement.spacedBy(gap, Alignment.CenterHorizontally),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Box(if (hingeWidth != null) Modifier.width(half) else Modifier, contentAlignment = Alignment.Center) {
                        parts.cover(Modifier.size(coverSide))
                    }
                    Pane(Modifier.widthIn(max = 520.dp).weight(1f, fill = false), paneHeight) {
                        Column(verticalArrangement = Arrangement.spacedBy(24.dp)) {
                            parts.title(TextAlign.Start)
                            parts.controls()
                            parts.chips()
                            Box(Modifier.padding(horizontal = 8.dp)) { parts.about() }
                        }
                    }
                }
            }
        }
    }
}

/** Centers its content, and scrolls it when large text makes it taller than the pane. */
@Composable
private fun Pane(modifier: Modifier, height: Dp, content: @Composable () -> Unit) {
    Box(
        modifier = modifier.fillMaxHeight().verticalScroll(rememberScrollState()).heightIn(min = height),
        contentAlignment = Alignment.Center,
    ) { content() }
}
