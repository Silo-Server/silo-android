package org.siloserver.silo.tv.ui.screens.player

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import coil3.imageLoader
import coil3.request.ImageRequest
import coil3.size.Scale
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import org.siloserver.silo.model.catalog.VersionChapter

/** The chapters a row opened now would show, with the current one in the middle. */
internal fun chaptersOnScreen(current: Int, count: Int): IntRange {
    val first = (current - CHAPTERS_READY / 2).coerceIn(0, (count - CHAPTERS_READY).coerceAtLeast(0))
    return first until minOf(count, first + CHAPTERS_READY)
}

/**
 * Has the pictures of the chapters around the playhead ready, so the row does
 * not fill in before the viewer's eyes. It waits until the title plays and
 * skips are over, and loads one picture at a time.
 */
@Composable
internal fun TvReadyChapterPictures(chapters: List<VersionChapter>, clock: StateFlow<PlaybackClock>, started: Boolean) {
    val context = LocalContext.current
    val density = LocalDensity.current
    LaunchedEffect(chapters, started) {
        if (!started || chapters.none { it.thumbnailUrl != null }) return@LaunchedEffect
        val (width, height) = with(density) { ChapterPictureSize.width.roundToPx() to ChapterPictureSize.height.roundToPx() }
        clock.map { chapterIndexAt(chapters, it.position) }.distinctUntilChanged().collectLatest { current ->
            delay(CHAPTERS_READY_AFTER_MS)
            chaptersOnScreen(current, chapters.size).mapNotNull { chapters[it].thumbnailUrl }.forEach { ready(context, it, width, height) }
        }
    }
}

/** At the card's own size, or the card would load it again. */
private suspend fun ready(context: Context, url: String, width: Int, height: Int) {
    context.imageLoader.execute(ImageRequest.Builder(context).data(url).size(width, height).scale(Scale.FILL).build())
}

private const val CHAPTERS_READY = 7
private const val CHAPTERS_READY_AFTER_MS = 3_000L
