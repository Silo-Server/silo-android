package org.siloserver.silo.common.livetv

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.FastForward
import androidx.compose.material.icons.rounded.FastRewind
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import org.siloserver.silo.common.R

data class LiveTrack(val name: String, val selected: Boolean, val select: () -> Unit)

@Composable
internal fun LiveTrackMenu(
    viewer: LiveViewer,
    tv: Boolean,
    captions: List<LiveTrack>?,
    transport: (android.view.KeyEvent) -> Boolean,
    close: () -> Unit,
) {
    val subtitles = captions ?: viewer.subtitles
    Dialog(onDismissRequest = close, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        val first = remember { FocusRequester() }
        // A dialog owns a separate window and bypasses the activity remote bridge.
        Box(Modifier.fillMaxSize().onPreviewKeyEvent { transport(it.nativeKeyEvent) }.background(Color(0x99000000)).safeDrawingPadding(),
            contentAlignment = androidx.compose.ui.Alignment.Center) {
            LazyColumn(
                Modifier.widthIn(max = 420.dp).padding(16.dp)
                    .background(Color(0xFF18191F), androidx.compose.foundation.shape.RoundedCornerShape(20.dp))
                    .padding(20.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                item {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (captions == null) {
                            val back = pluralStringResource(R.plurals.player_skip_back, 10, 10)
                            val forward = pluralStringResource(R.plurals.player_skip_forward, 10, 10)
                            val interval = stringResource(R.string.audiobook_skip_secondsShort, 10)
                            LiveAction(
                                interval, Modifier.weight(1f).focusRequester(first).semantics { contentDescription = back },
                                Icons.Rounded.FastRewind, tv, showLabel = true,
                            ) { viewer.seek?.invoke(-10.0) }
                            LiveAction(
                                interval, Modifier.weight(1f).semantics { contentDescription = forward },
                                Icons.Rounded.FastForward, tv, showLabel = true,
                            ) { viewer.seek?.invoke(10.0) }
                        }
                        LiveAction(stringResource(R.string.common_done),
                            if (captions != null) Modifier.focusRequester(first) else Modifier.widthIn(max = 116.dp), tv = tv, onClick = close)
                    }
                }
                fun androidx.compose.foundation.lazy.LazyListScope.options(choices: List<LiveTrack>) {
                    items(choices) { track ->
                        LiveAction(
                            track.name, Modifier.fillMaxWidth(),
                            icon = if (track.selected) Icons.Rounded.Check else null,
                            tv = tv, selected = track.selected, showLabel = true,
                        ) { track.select(); close() }
                    }
                }
                if (captions == null && viewer.audio.isNotEmpty()) {
                    item { LiveText(stringResource(R.string.player_tracks_audio), bold = true) }
                    options(viewer.audio)
                }
                if (subtitles.isNotEmpty()) {
                    item { LiveText(stringResource(R.string.player_tracks_subtitles), bold = true) }
                    options(subtitles)
                }
            }
        }
        if (tv) LaunchedEffect(Unit) { withFrameNanos { }; first.requestFocus() }
    }
}
