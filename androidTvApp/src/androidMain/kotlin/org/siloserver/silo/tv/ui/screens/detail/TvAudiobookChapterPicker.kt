package org.siloserver.silo.tv.ui.screens.detail

import android.content.res.Resources
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.tv.material3.ClickableSurfaceDefaults
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.Icon
import androidx.tv.material3.Surface
import androidx.tv.material3.Text
import org.siloserver.silo.common.R as CommonR
import org.siloserver.silo.common.audiobook.AudiobookText
import org.siloserver.silo.common.i18n.LocaleFormat
import org.siloserver.silo.common.i18n.localizedResources
import org.siloserver.silo.common.ui.components.DefaultArtworkKind
import org.siloserver.silo.common.ui.components.ThumbhashImage
import org.siloserver.silo.common.ui.eligibleResumePosition
import org.siloserver.silo.model.catalog.ItemDetail
import org.siloserver.silo.tv.ui.focus.TvContentInitialFocusMaxAttempts
import org.siloserver.silo.tv.ui.focus.requestFocusUntilObserved
import org.siloserver.silo.tv.ui.focus.tvModalFocusBoundary
import org.siloserver.silo.tv.ui.theme.Spacing

/** One place to jump to: a chapter, or a part of a book without chapters. */
internal data class TvAudiobookPickerEntry(
    val title: String,
    /** Whole-book start; choosing the row plays from here. */
    val startSeconds: Double,
    /** Where it ends, when known: the next row can start later than that. */
    val endSeconds: Double? = null,
)

internal data class PickerRow(
    val entry: TvAudiobookPickerEntry,
    val durationSeconds: Double,
    val isDone: Boolean,
    /** How far the listener is through it, on the row they are in; null on the others, and on every row in a gap. */
    val progress: Float?,
)

/**
 * The full-screen chapter list of an audiobook page (tvOS
 * `TVAudiobookChaptersView`): it opens on the chapter the listener is in,
 * marks the finished ones and gives each one's length. A book without
 * chapters lists its parts.
 *
 * The header stays put, where tvOS scrolls it off with the list, so the
 * progress is on screen when the list opens far down.
 */
@Composable
internal fun TvAudiobookChapterPicker(
    detail: ItemDetail,
    entries: List<TvAudiobookPickerEntry>,
    /** False when [entries] are the book's parts. */
    areChapters: Boolean,
    totalSeconds: Double,
    isWatched: Boolean,
    onSelect: (startSeconds: Double) -> Unit,
    onDismiss: () -> Unit,
) {
    val resources = localizedResources()
    val position = detail.userData?.positionSeconds
    val resumePosition = eligibleResumePosition(position, totalSeconds)
    // The last chapter the listener reached; in a gap it is already over.
    val reachedIndex = resumePosition?.takeIf { areChapters }
        ?.let { place -> entries.indexOfLast { it.startSeconds <= place }.coerceAtLeast(0) }
    val rows = remember(entries, areChapters, totalSeconds, position, isWatched) {
        // Parts carry no marks, as on tvOS.
        pickerRows(entries, totalSeconds, position?.takeIf { areChapters }, isWatched = isWatched && areChapters)
    }
    val focusIndex = reachedIndex ?: 0
    val initialFocus = remember { FocusRequester() }
    var initialRowFocused by remember { mutableStateOf(false) }
    // A few rows of context above the current one, so it opens mid-screen.
    // Not saved: a restored scroll could leave that row off screen, where it can't take focus.
    val listState = remember { LazyListState(firstVisibleItemIndex = (focusIndex - 3).coerceAtLeast(0)) }

    BackHandler(onBack = onDismiss)
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        // The window focuses some visible row by itself, so ask until it is this one.
        LaunchedEffect(Unit) {
            requestFocusUntilObserved(
                maxAttempts = TvContentInitialFocusMaxAttempts,
                awaitAttempt = { withFrameNanos { } },
                requestFocus = initialFocus::requestFocus,
                isFocused = { initialRowFocused },
            )
        }
        Column(
            modifier = Modifier
                .fillMaxSize()
                .background(Brush.verticalGradient(listOf(Color(0.031f, 0.071f, 0.063f), Color.Black)))
                .tvModalFocusBoundary()
                .padding(start = Spacing.safeArea, end = Spacing.safeArea, top = Spacing.xxxl),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(21.dp)) {
                ThumbhashImage(
                    url = detail.posterUrl,
                    thumbhash = detail.posterThumbhash,
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    defaultArtwork = DefaultArtworkKind.Audiobook,
                    modifier = Modifier.size(73.dp).clip(RoundedCornerShape(8.dp)),
                )
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(
                        text = stringResource(CommonR.string.detail_audiobook_chapters),
                        fontSize = 24.sp,
                        fontWeight = FontWeight.Bold,
                        color = Color.White,
                    )
                    Text(
                        text = headerLine(resources, entries.size, areChapters, reachedIndex, resumePosition, totalSeconds),
                        fontSize = 14.sp,
                        color = Color.White.copy(alpha = 0.55f),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            LazyColumn(
                state = listState,
                modifier = Modifier.padding(top = 11.dp).widthIn(max = 690.dp).fillMaxWidth(),
                contentPadding = PaddingValues(vertical = Spacing.md),
                verticalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                itemsIndexed(rows) { index, row ->
                    PickerRowButton(
                        number = index + 1,
                        row = row,
                        onClick = { onSelect(row.entry.startSeconds) },
                        modifier = if (index == focusIndex) {
                            Modifier.focusRequester(initialFocus).onFocusChanged { initialRowFocused = it.isFocused }
                        } else {
                            Modifier
                        },
                    )
                }
            }
        }
    }
}

internal fun pickerRows(
    entries: List<TvAudiobookPickerEntry>,
    totalSeconds: Double,
    position: Double?,
    isWatched: Boolean,
): List<PickerRow> {
    val place = eligibleResumePosition(position, totalSeconds)
    val isFinished = isWatched || isAtAudiobookEnd(position, totalSeconds)
    return entries.mapIndexed { index, entry ->
        val nextStart = entries.getOrNull(index + 1)?.startSeconds ?: totalSeconds
        val end = entry.endSeconds?.takeIf { it > entry.startSeconds && it < nextStart } ?: nextStart
        val duration = (end - entry.startSeconds).coerceAtLeast(0.0)
        PickerRow(
            entry = entry,
            durationSeconds = duration,
            // A second listen of a finished book counts from its own place.
            isDone = if (place != null) end <= place else isFinished,
            progress = place
                ?.takeIf { duration > 0 && it >= entry.startSeconds && it < end }
                ?.let { ((it - entry.startSeconds) / duration).toFloat() },
        )
    }
}

/** "62% · Chapter 24 of 38 · 5h 28m left" while listening, else "38 chapters · 14h 22m". */
private fun headerLine(
    resources: Resources,
    count: Int,
    areChapters: Boolean,
    reachedIndex: Int?,
    resumePosition: Double?,
    totalSeconds: Double,
): String = buildList {
    if (resumePosition != null && totalSeconds > 0) {
        add(LocaleFormat.percent((resumePosition / totalSeconds * 100 + 0.5).toInt()))
        reachedIndex?.let {
            add(resources.getString(CommonR.string.detail_audiobook_chapterOf, LocaleFormat.integer(it + 1), LocaleFormat.integer(count)))
        }
        val left = AudiobookText.runtime(resources, totalSeconds - resumePosition)
        if (left.isNotEmpty()) add(resources.getString(CommonR.string.detail_audiobook_timeLeft, left))
    } else {
        val countText = if (areChapters) CommonR.plurals.detail_audiobook_chapterCount else CommonR.plurals.detail_audiobook_partCount
        add(resources.getQuantityString(countText, count, count, LocaleFormat.integer(count)))
        AudiobookText.runtime(resources, totalSeconds).takeIf { it.isNotEmpty() }?.let(::add)
    }
}.joinToString(" · ")

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun PickerRowButton(
    number: Int,
    row: PickerRow,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val resources = localizedResources()
    val isCurrent = row.progress != null
    val interactionSource = remember { MutableInteractionSource() }
    val isFocused by interactionSource.collectIsFocusedAsState()
    val content = if (isFocused) Color.Black else Color.White
    val quiet = content.copy(alpha = if (isFocused) 0.6f else 0.55f)
    Surface(
        onClick = onClick,
        interactionSource = interactionSource,
        shape = ClickableSurfaceDefaults.shape(RoundedCornerShape(8.dp)),
        colors = ClickableSurfaceDefaults.colors(
            containerColor = Color.White.copy(alpha = if (isCurrent) 0.14f else 0.06f),
            focusedContainerColor = Color.White,
            pressedContainerColor = Color.White,
        ),
        scale = ClickableSurfaceDefaults.scale(focusedScale = 1f),
        modifier = modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                // Progress through the chapter fills left to right in every language.
                .drawWithContent {
                    drawContent()
                    if (!isFocused && row.progress != null) {
                        val line = 2.5.dp.toPx()
                        drawRect(Color.White, Offset(0f, size.height - line), Size(size.width * row.progress, line))
                    }
                }
                .padding(horizontal = 15.dp, vertical = 11.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(
                text = LocaleFormat.integer(number),
                fontSize = 14.sp,
                fontWeight = FontWeight.Bold,
                color = quiet,
                modifier = Modifier.widthIn(min = 28.dp),
            )
            Row(
                modifier = Modifier.weight(1f),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    text = row.entry.title,
                    fontSize = 16.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = content.copy(alpha = if (row.isDone && !isFocused) 0.72f else 1f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                if (row.isDone) {
                    Icon(
                        imageVector = Icons.Rounded.Check,
                        contentDescription = stringResource(CommonR.string.detail_audiobook_finished),
                        tint = quiet,
                        modifier = Modifier.size(16.dp),
                    )
                }
                if (isCurrent) {
                    Text(
                        text = stringResource(CommonR.string.detail_audiobook_nowBadge),
                        fontSize = 14.sp,
                        lineHeight = 16.sp,
                        fontWeight = FontWeight.Bold,
                        color = if (isFocused) Color.White else Color.Black,
                        maxLines = 1,
                        modifier = Modifier
                            .background(content, RoundedCornerShape(3.dp))
                            .padding(horizontal = 6.dp, vertical = 1.dp),
                    )
                }
            }
            Text(
                text = AudiobookText.runtime(resources, row.durationSeconds),
                fontSize = 14.sp,
                color = quiet,
                maxLines = 1,
            )
        }
    }
}
