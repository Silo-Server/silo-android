package org.siloserver.silo.android.ui.screens.cast

import androidx.activity.compose.LocalActivity
import androidx.annotation.StringRes
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.EaseOut
import androidx.compose.animation.core.FiniteAnimationSpec
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsDraggedAsState
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.absolutePadding
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.outlined.Movie
import androidx.compose.material.icons.outlined.Smartphone
import androidx.compose.material.icons.outlined.Tv
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.SheetState
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedback
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.expand
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.toggleableState
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.window.layout.FoldingFeature
import androidx.window.layout.WindowInfoTracker
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.koin.compose.koinInject
import org.siloserver.silo.android.cast.SiloCastArtwork
import org.siloserver.silo.android.cast.SiloCastController
import org.siloserver.silo.android.ui.components.LeftToRight
import org.siloserver.silo.android.ui.components.SeekIntervalIcon
import org.siloserver.silo.android.ui.components.SiloDropdownMenu
import org.siloserver.silo.android.ui.components.SiloMenuItem
import org.siloserver.silo.android.ui.components.rememberVideoSeekIntervals
import org.siloserver.silo.android.ui.screens.player.KeepPlayerSheetImmersive
import org.siloserver.silo.android.ui.screens.player.PlayerChrome
import org.siloserver.silo.android.ui.theme.SiloSurfaceElevated
import org.siloserver.silo.android.ui.util.averageTintFromThumbhash
import org.siloserver.silo.android.ui.util.formatClockTime
import org.siloserver.silo.common.R as CommonR
import org.siloserver.silo.common.i18n.text
import org.siloserver.silo.common.livetv.LiveTvChannelTile
import org.siloserver.silo.common.remote.RemoteDevices
import org.siloserver.silo.common.remote.Room
import org.siloserver.silo.common.remote.RoomsChannel
import org.siloserver.silo.common.remote.RoomsPicker
import org.siloserver.silo.common.remote.name
import org.siloserver.silo.common.remote.onlyText
import org.siloserver.silo.common.remote.rememberPosition
import org.siloserver.silo.common.remote.rememberRoomsPicker
import org.siloserver.silo.common.remote.statusText
import org.siloserver.silo.common.remote.stopText
import org.siloserver.silo.common.remote.text
import org.siloserver.silo.common.ui.components.RoomsIcon
import org.siloserver.silo.common.ui.components.ThumbhashImage
import org.siloserver.silo.common.ui.marquee.rememberReduceMotion
import org.siloserver.silo.livetv.LiveTvStore
import org.siloserver.silo.model.settings.SeekIntervalPair
import org.siloserver.silo.network.apiv2.RemoteGroup

private val Paper = PlayerChrome.Paper
private val Quiet = Paper.copy(alpha = 0.60f)
private val Problem = Color(0xFFFF6961)
internal val RoomsSurface = Color(0xFF101115)
private val Margin = 20.dp
private val Glyph = 42.dp
private val GlyphGap = 14.dp
/** Kept free on either side of a fold. */
private val Clearance = 12.dp

/** What plays, small, in full, or as the larger half of a wide picker. */
internal sealed interface RoomsHeader {
    data object Compact : RoomsHeader
    data object Regular : RoomsHeader
    data class Stage(val artwork: Dp) : RoomsHeader
}

/** How the header and the rooms share the window. Neither ever lies across a hinge. */
internal sealed interface RoomsLayout {
    /** One column. [left] and [right] keep it on one side of a fold that leaves no room for two. */
    data class Stacked(val left: Dp = 0.dp, val right: Dp = 0.dp) : RoomsLayout
    /** Side by side. [folded] when the window folds in [gap]. */
    data class Beside(val leading: Dp, val gap: Dp, val folded: Boolean, val header: RoomsHeader) : RoomsLayout
    /** Half open like a laptop: the header above the hinge, the rooms below it. */
    data class Above(val top: Dp, val gap: Dp, val header: RoomsHeader) : RoomsLayout
}

/** The fold of the window in dp from its left or top edge. */
internal data class WindowFold(val vertical: Boolean, val from: Dp, val size: Dp)

/** The same rules as the Apple picker, so both put the same things in the same places. */
internal fun roomsLayout(width: Dp, height: Dp, fold: WindowFold?, largeText: Boolean, rtl: Boolean): RoomsLayout {
    val inside = fold?.takeIf { it.from > 0.dp && it.from + it.size < if (it.vertical) width else height }
    val gap = (inside?.size ?: 0.dp) + Clearance * 2
    if (inside != null && !inside.vertical) {
        val top = inside.from - Clearance
        return RoomsLayout.Above(top, gap, if (largeText) RoomsHeader.Compact else RoomsHeader.Stage(maxOf(80.dp, top - 250.dp)))
    }
    val folded = inside != null && minOf(inside.from, width - inside.from - inside.size) >= 260.dp
    if (inside != null && !folded) {
        val before = inside.from - Clearance
        val after = width - inside.from - inside.size - Clearance
        return if (before > after) RoomsLayout.Stacked(right = width - before) else RoomsLayout.Stacked(left = width - after)
    }
    if (!folded && width < 600.dp && (width < 540.dp || width < height)) return RoomsLayout.Stacked()
    val leading = when {
        inside == null || !folded -> minOf(400.dp, minOf(width, SheetWidth) * 0.46f)
        rtl -> width - inside.from - inside.size - Clearance
        else -> inside.from - Clearance
    }
    // As tall as the column is wide enough for.
    val artwork = minOf((leading - Margin * 2) * 1.4f, 380.dp, maxOf(72.dp, height - 290.dp))
    return RoomsLayout.Beside(
        leading, if (folded) gap else 28.dp, folded, if (largeText) RoomsHeader.Compact else RoomsHeader.Stage(artwork),
    )
}

private val SheetWidth = 860.dp

/** The volume the Remote already controls, for the TV that plays [session]. */
internal class RoomVolume(val session: String, val controls: @Composable () -> Unit)

/** The rooms picker, above every screen of the app. */
@Composable
fun RoomsPickerHost(devices: RemoteDevices, cast: SiloCastController, immersive: Boolean) {
    val picker = rememberRoomsPicker(devices) ?: return
    val channel = picker.channel
    val tuning = stringResource(CommonR.string.tv_player_tuning)
    val artwork = channel?.let { rememberChannelArtwork(it.id) }
        ?.let { it.copy(heading = channel.name, episodeTitle = if (channel.tuning) tuning else it.episodeTitle) }
        ?: rememberSiloCastArtwork(picker.source.contentId)
    val intervals = rememberVideoSeekIntervals(SeekIntervalPair(10, 30))
    RoomsPickerSheet(picker, artwork, devices, rememberWindowFold(), intervals, roomVolume(cast), immersive)
}

@Composable
private fun roomVolume(cast: SiloCastController): RoomVolume? {
    val state by cast.state.collectAsState()
    val playback = state.playbackState?.takeIf { state.isConnected && state.launch == null && !state.volumeMuteOnly }
    val session = playback?.sessionId ?: return null
    return RoomVolume(session) { RemoteVolumeRow(playback, split = true, state.connectedTarget?.deviceId, cast) }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun RoomsPickerSheet(
    picker: RoomsPicker,
    artwork: SiloCastArtwork,
    devices: RemoteDevices,
    fold: WindowFold?,
    intervals: SeekIntervalPair,
    volume: RoomVolume?,
    immersive: Boolean,
) {
    // The whole window, as the fold is measured in it. The configuration leaves out system bars on older versions.
    val window = LocalWindowInfo.current.containerSize
    val density = LocalDensity.current
    val (width, height) = with(density) { window.width.toDp() to window.height.toDp() }
    val largeText = density.fontScale >= 1.5f
    val layout = roomsLayout(width, height, fold, largeText, rtl = LocalLayoutDirection.current == LayoutDirection.Rtl)
    // Folding only changes the layout. Scroll and wishes stay where they are.
    val scroll = rememberScrollState()
    val sheet = rememberModalBottomSheetState(skipPartiallyExpanded = layout !is RoomsLayout.Stacked)
    val scope = rememberCoroutineScope()
    /** Null while no set of rooms is being named, empty for a new one. */
    var saving by rememberSaveable { mutableStateOf<String?>(null) }
    val close: () -> Unit = { scope.launch { sheet.hide() }.invokeOnCompletion { devices.closePicker() } }
    ModalBottomSheet(
        onDismissRequest = devices::closePicker,
        sheetState = sheet,
        // A sheet that stops short of the window could not keep its panes off the hinge.
        sheetMaxWidth = if (layout is RoomsLayout.Beside && !layout.folded) SheetWidth else Dp.Unspecified,
        containerColor = RoomsSurface,
        contentColor = Paper,
        dragHandle = null,
        contentWindowInsets = { WindowInsets(0) },
    ) {
        if (immersive) KeepPlayerSheetImmersive()
        val playing = NowPlaying(picker, artwork, devices, intervals)
        val list = RoomListActions(
            onClose = close.takeIf { layout is RoomsLayout.Beside }, onSave = { saving = it },
            onStop = { devices.stopEverywhere(); close() },
        )
        Box(Modifier.fillMaxWidth().background(rememberBackdrop(artwork))) {
            when (layout) {
                // A fixed height. Material drops an open sheet back to half whenever its content resizes,
                // which the header does as the sheet opens.
                is RoomsLayout.Stacked -> Column(
                    Modifier.fillMaxWidth().height(height * 0.92f).absolutePadding(left = layout.left, right = layout.right),
                ) {
                    val full = sheet.targetValue == SheetValue.Expanded && height > 700.dp && !largeText
                    Handle(sheet, close)
                    Header(if (full) RoomsHeader.Regular else RoomsHeader.Compact, playing, Modifier.padding(horizontal = Margin))
                    RoomList(playing, volume, list, scroll, Margin, Modifier.weight(1f))
                }
                is RoomsLayout.Beside -> Column(Modifier.fillMaxWidth().height(minOf(height * 0.94f, 720.dp))) {
                    Handle(sheet, close, Modifier.width(layout.leading).takeIf { layout.folded } ?: Modifier.fillMaxWidth())
                    Row(Modifier.fillMaxWidth().weight(1f)) {
                        Pane(Modifier.width(layout.leading).padding(start = Margin)) { Header(layout.header, playing, Modifier) }
                        Spacer(Modifier.width(layout.gap))
                        RoomList(playing, volume, list, scroll, 0.dp, Modifier.weight(1f).fillMaxHeight())
                    }
                }
                is RoomsLayout.Above -> Column(Modifier.fillMaxWidth().height(height)) {
                    Pane(Modifier.fillMaxWidth().height(layout.top).statusBarsPadding().padding(horizontal = Margin)) {
                        Handle(sheet, close)
                        Header(layout.header, playing, Modifier)
                    }
                    Spacer(Modifier.height(layout.gap))
                    RoomList(playing, volume, list, scroll, Margin, Modifier.weight(1f))
                }
            }
        }
    }
    saving?.let { group ->
        SavedRoomsSheet(picker, devices, initial = group.takeIf { it.isNotEmpty() }, immersive) { saving = null }
    }
}

/** What the header shows and controls. */
private class NowPlaying(
    val picker: RoomsPicker,
    val artwork: SiloCastArtwork,
    val devices: RemoteDevices,
    val intervals: SeekIntervalPair,
) {
    val source get() = picker.source
    val duration get() = devices.durationHere(source) ?: artwork.durations[source.fileId] ?: 0.0
}

private class RoomListActions(val onClose: (() -> Unit)?, val onSave: (groupId: String) -> Unit, val onStop: () -> Unit)

@Composable
private fun Pane(modifier: Modifier, content: @Composable () -> Unit) {
    Column(modifier.verticalScroll(rememberScrollState()).padding(bottom = 16.dp)) { content() }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun Handle(sheet: SheetState, onClose: () -> Unit, modifier: Modifier = Modifier.fillMaxWidth()) {
    val scope = rememberCoroutineScope()
    val close = stringResource(CommonR.string.cast_picker_close)
    Box(
        modifier.height(24.dp).clearAndSetSemantics {
            contentDescription = close
            role = Role.Button
            onClick { onClose(); true }
            if (sheet.currentValue == SheetValue.PartiallyExpanded) expand { scope.launch { sheet.expand() }; true }
        },
        contentAlignment = Alignment.Center,
    ) {
        Box(Modifier.size(32.dp, 4.dp).background(Color.White.copy(alpha = 0.3f), CircleShape))
    }
}

/** The poster's own color behind the header, fading into the one surface. */
@Composable
private fun rememberBackdrop(artwork: SiloCastArtwork): Brush {
    val hash = artwork.posterThumbhash ?: artwork.backdropThumbhash
    val sampled = remember(hash) { averageTintFromThumbhash(hash) } ?: SiloSurfaceElevated
    val tint by animateColorAsState(sampled, motion(400), label = "roomsBackdrop")
    return Brush.verticalGradient(0f to tint.copy(alpha = 0.85f), 0.62f to Color.Transparent)
}

/** Rows go out softly under the header instead of at a hard edge. */
private fun Modifier.fadeUnderHeader() = graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }.drawWithContent {
    drawContent()
    val edge = 14.dp.toPx()
    drawRect(Brush.verticalGradient(listOf(Color.Transparent, Color.Black), endY = edge), size = size.copy(height = edge), blendMode = BlendMode.DstIn)
}

@Composable
private fun Header(style: RoomsHeader, playing: NowPlaying, modifier: Modifier) {
    val artwork = playing.artwork
    val channel = playing.picker.channel
    Column(modifier.fillMaxWidth().animateContentSize(motion()), horizontalAlignment = Alignment.CenterHorizontally) {
        when (style) {
            RoomsHeader.Compact -> {
                Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(14.dp), Alignment.CenterVertically) {
                    if (LocalDensity.current.fontScale < 1.5f) Poster(artwork, 60.dp)
                    Titles(artwork, large = false, centered = false, Modifier.weight(1f))
                    if (channel == null) PlayButton(playing, 48.dp)
                }
                if (channel != null) ChannelTransport(playing, channel, 48.dp) else LeftToRight {
                    Row(Modifier.fillMaxWidth().padding(top = 6.dp), Arrangement.spacedBy(4.dp)) {
                        SkipButton(playing, forward = false)
                        Scrubber(playing, Modifier.weight(1f))
                        SkipButton(playing, forward = true)
                    }
                }
            }
            RoomsHeader.Regular -> {
                Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(16.dp), Alignment.CenterVertically) {
                    Poster(artwork, 104.dp)
                    Titles(artwork, large = true, centered = false, Modifier.weight(1f))
                }
                if (channel == null) Scrubber(playing, Modifier.fillMaxWidth().padding(top = 12.dp))
                Transport(playing)
                Spacer(Modifier.height(14.dp))
            }
            is RoomsHeader.Stage -> {
                // Level with the first room.
                Spacer(Modifier.height(8.dp))
                Poster(artwork, style.artwork)
                Titles(artwork, large = true, centered = true, Modifier.fillMaxWidth().padding(top = 16.dp))
                if (channel == null) Scrubber(playing, Modifier.fillMaxWidth().padding(top = 8.dp))
                Transport(playing)
            }
        }
    }
}

@Composable
private fun Transport(playing: NowPlaying) {
    val channel = playing.picker.channel
    if (channel != null) ChannelTransport(playing, channel, 62.dp) else LeftToRight {
        Row(horizontalArrangement = Arrangement.spacedBy(30.dp), verticalAlignment = Alignment.CenterVertically) {
            SkipButton(playing, forward = false)
            PlayButton(playing, 62.dp)
            SkipButton(playing, forward = true)
        }
    }
}

/** A channel stays at live in every room, so its buttons change channel instead of skipping. */
@Composable
private fun ChannelTransport(playing: NowPlaying, channel: RoomsChannel, size: Dp) {
    val store: LiveTvStore = koinInject()
    val scope = rememberCoroutineScope()
    val now by rememberUpdatedState(channel.id)
    val source by rememberUpdatedState(playing.source)
    val devices = playing.devices
    val steps = remember(scope, store, devices) {
        // It is for this playback. Another channel there is somebody else's pick.
        fun playback() = source.id to now
        RemoteChannelSteps(
            scope, store::channelBeside, ::playback, stands = { it == playback() },
            current = { now }, tune = { next, _ -> devices.tune(source, next) },
        )
    }
    LeftToRight {
        Row(Modifier.padding(top = 10.dp), Arrangement.spacedBy(30.dp), Alignment.CenterVertically) {
            ChannelButton(Icons.Filled.KeyboardArrowDown, CommonR.string.tv_player_channelDown) { steps.step(-1) }
            PlayButton(playing, size)
            ChannelButton(Icons.Filled.KeyboardArrowUp, CommonR.string.tv_player_channelUp) { steps.step(1) }
        }
    }
}

@Composable
private fun ChannelButton(icon: ImageVector, @StringRes label: Int, onClick: () -> Unit) {
    IconButton(onClick, Modifier.size(48.dp)) { Icon(icon, stringResource(label), Modifier.size(32.dp), tint = Paper) }
}

/** The series poster for an episode, so its still cannot spoil it. */
@Composable
private fun Poster(artwork: SiloCastArtwork, height: Dp) {
    val shape = RoundedCornerShape(minOf(14.dp, height * 0.1f))
    Box(
        Modifier.height(height).aspectRatio(2f / 3f, matchHeightConstraintsFirst = true).clip(shape)
            .background(Color.White.copy(alpha = 0.06f)).border(0.5.dp, Color.White.copy(alpha = 0.1f), shape),
        contentAlignment = Alignment.Center,
    ) {
        if (artwork.posterUrl == null && artwork.posterThumbhash == null) {
            if (artwork.channel != null) LiveTvChannelTile(artwork.channel, height * 0.5f)
            else Icon(if (artwork.isChannel) Icons.Outlined.Tv else Icons.Outlined.Movie, null, tint = Quiet)
        } else ThumbhashImage(artwork.posterUrl, artwork.posterThumbhash, contentDescription = null, Modifier.fillMaxSize(), ContentScale.Crop)
    }
}

@Composable
private fun Titles(artwork: SiloCastArtwork, large: Boolean, centered: Boolean, modifier: Modifier) {
    val lines = if (LocalDensity.current.fontScale >= 1.5f) 4 else 2
    Column(modifier.semantics(mergeDescendants = true) {}, Arrangement.spacedBy(3.dp)) {
        val align = if (centered) TextAlign.Center else TextAlign.Start
        val type = MaterialTheme.typography
        Text(
            artwork.heading.orEmpty(), Modifier.fillMaxWidth(), Paper, fontWeight = FontWeight.SemiBold, textAlign = align,
            maxLines = lines, overflow = TextOverflow.Ellipsis, style = if (large) type.titleLarge else type.titleMedium,
        )
        listOfNotNull(artwork.episodeCode?.text(), artwork.episodeTitle).joinToString(" · ").takeIf { it.isNotEmpty() }?.let {
            Text(
                it, Modifier.fillMaxWidth(), Quiet, textAlign = align, maxLines = lines, overflow = TextOverflow.Ellipsis,
                style = type.bodyMedium,
            )
        }
    }
}

/** A new title must never inherit a scrub of the last one. */
@Composable
private fun Scrubber(playing: NowPlaying, modifier: Modifier) {
    key(playing.source.contentId, playing.source.fileId) { TitleScrubber(playing, modifier) }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun TitleScrubber(playing: NowPlaying, modifier: Modifier) {
    val duration = playing.duration
    val position = playing.devices.rememberPosition(playing.source)
    val interactions = remember { MutableInteractionSource() }
    val dragging by interactions.collectIsDraggedAsState()
    var preview by remember { mutableStateOf<Float?>(null) }
    fun commit() {
        preview?.let { playing.devices.seek(playing.source, it.toDouble()) }
        preview = null
    }
    // An interrupted drag can lose its finish callback.
    LaunchedEffect(preview, dragging) {
        if (!dragging && preview != null) {
            delay(250)
            commit()
        }
    }
    val live = (preview?.toDouble() ?: position()).let { if (duration > 0) it.coerceIn(0.0, duration) else it.coerceAtLeast(0.0) }
    val label = stringResource(CommonR.string.player_progress_position)
    val state = stringResource(CommonR.string.player_progress_positionState, formatClockTime(live), formatClockTime(duration))
    val bar by animateDpAsState(if (dragging) 10.dp else 6.dp, motion(), label = "scrubber")
    val end = duration.coerceAtLeast(1.0).toFloat()
    val slider = remember(end) { SliderState(trackRange = 0f..end) }
    slider.value = if (duration > 0) live.toFloat() else 0f
    LeftToRight {
        Column(modifier) {
            // A bar without a thumb. It grows under the finger instead.
            Slider(
                state = slider, onValueChange = { preview = it }, onValueChangeFinished = ::commit,
                interactionSource = interactions, enabled = duration > 0,
                thumb = { Spacer(Modifier.size(1.dp, 24.dp)) },
                track = {
                    val played = (it.value / end).coerceIn(0f, 1f)
                    Box(Modifier.fillMaxWidth().height(bar).background(Color.White.copy(alpha = 0.14f), CircleShape)) {
                        Box(Modifier.fillMaxWidth(played).fillMaxHeight().background(Paper, CircleShape))
                    }
                },
                modifier = Modifier.fillMaxWidth().height(48.dp).semantics {
                    contentDescription = label
                    stateDescription = state
                },
            )
            Row(Modifier.fillMaxWidth().offset(y = (-10).dp).clearAndSetSemantics {}, Arrangement.SpaceBetween) {
                val time = MaterialTheme.typography.labelMedium.copy(fontFeatureSettings = "tnum")
                Text(formatClockTime(live), style = time, color = Quiet)
                if (duration > 0) Text("-" + formatClockTime(duration - live), style = time, color = Quiet)
            }
        }
    }
}

@Composable
private fun SkipButton(playing: NowPlaying, forward: Boolean) {
    val seconds = if (forward) playing.intervals.forwardSeconds else playing.intervals.backSeconds
    val label = if (forward) CommonR.plurals.player_skip_forward else CommonR.plurals.player_skip_back
    IconButton({ playing.devices.jump(playing.source, if (forward) seconds else -seconds) }, Modifier.size(48.dp)) {
        SeekIntervalIcon(forward, seconds, pluralStringResource(label, seconds, seconds), Modifier.size(28.dp), Paper)
    }
}

@Composable
private fun PlayButton(playing: NowPlaying, size: Dp) {
    val paused = playing.picker.paused
    Surface({ playing.devices.toggle(playing.source) }, Modifier.size(size), shape = CircleShape, color = Paper) {
        Box(contentAlignment = Alignment.Center) {
            Icon(
                if (paused) Icons.Filled.PlayArrow else Icons.Filled.Pause,
                stringResource(if (paused) CommonR.string.common_play else CommonR.string.player_controls_pause),
                Modifier.size(size * 0.5f), tint = PlayerChrome.Ink,
            )
        }
    }
}

@Composable
private fun RoomList(
    playing: NowPlaying,
    volume: RoomVolume?,
    actions: RoomListActions,
    scroll: ScrollState,
    start: Dp,
    modifier: Modifier,
) {
    val picker = playing.picker
    val devices = playing.devices
    val touch = rememberRoomTouch()
    /** Counts taps on the last room that is on. Each one points at Stop. */
    var refusals by remember { mutableIntStateOf(0) }
    val state by devices.state.collectAsState()
    val failure = state.failure
    LaunchedEffect(failure) { if (failure != null) scroll.animateScrollTo(0) }
    Column(
        modifier.fadeUnderHeader().verticalScroll(scroll).navigationBarsPadding()
            .padding(start = start, end = Margin, bottom = 12.dp),
    ) {
        Title(actions.onClose, failure?.text())
        picker.everywhere?.let { on ->
            RoomRow(RoomsIcon, stringResource(CommonR.string.remote_devices_all), on = on) {
                touch.switched(!on)
                devices.playEverywhere(!on)
            }
        }
        SavedGroups(picker, onEdit = { actions.onSave(it.id) }) {
            touch.switched(true)
            devices.playGroup(it)
        }
        picker.rooms.sortedBy { it.status == Room.Status.Elsewhere }.forEach { room ->
            key(room.device.id) {
                SwitchedRoom(room, playing, touch) { refusals++ }
                if (room.status == Room.Status.Playing && volume != null && volume.session == room.device.sessionId) {
                    Box(Modifier.padding(start = Glyph + GlyphGap, bottom = 8.dp)) { volume.controls() }
                }
            }
        }
        Footer(picker, refusals, actions)
    }
}

/** Light feedback for a switch, and a firmer one for a tap that changed nothing. */
private class RoomTouch(private val haptics: HapticFeedback) {
    fun switched(on: Boolean) = haptics.performHapticFeedback(if (on) HapticFeedbackType.ToggleOn else HapticFeedbackType.ToggleOff)
    fun refused() = haptics.performHapticFeedback(HapticFeedbackType.Reject)
}

@Composable
private fun rememberRoomTouch(): RoomTouch {
    val haptics = LocalHapticFeedback.current
    return remember(haptics) { RoomTouch(haptics) }
}

@Composable
private fun SwitchedRoom(room: Room, playing: NowPlaying, touch: RoomTouch, onRefused: () -> Unit) {
    val picker = playing.picker
    val devices = playing.devices
    val symbol = if (room.device.isTv) Icons.Outlined.Tv else Icons.Outlined.Smartphone
    if (room.status == Room.Status.Elsewhere) {
        RoomRow(symbol, room.name(), room.suffix, room.statusText(picker), on = null) { devices.control(room.device) }
        return
    }
    fun switch() {
        if (devices.turn(room.device.id, !room.on)) {
            touch.switched(!room.on)
        } else {
            touch.refused()
            onRefused()
        }
    }
    fun playOnly() {
        touch.switched(true)
        devices.playOnly(room.device.id)
    }
    val only = picker.onlyText(room)
    val change = stringResource(if (room.on) CommonR.string.remote_devices_remove else CommonR.string.remote_devices_add)
    val menu = when {
        room.on && picker.on.size == 1 -> emptyList()
        picker.canGroup -> listOf(only to ::playOnly, change to ::switch)
        else -> listOf(only to ::playOnly)
    }
    RoomRow(
        symbol, room.name(), room.suffix, room.statusText(picker), failed = room.failure != null,
        on = room.on, joining = room.status == Room.Status.Joining, actions = menu, onClick = ::switch,
    )
}

/** A sheet that rises from the bottom closes with a pull. A wide one also has a button for it. */
@Composable
private fun Title(onClose: (() -> Unit)?, failure: String?) {
    Row(Modifier.fillMaxWidth().heightIn(min = if (onClose == null) 32.dp else 48.dp), verticalAlignment = Alignment.CenterVertically) {
        if (failure != null) {
            // What went wrong with anything but a room, which says it on its own row.
            Text(
                failure, Modifier.weight(1f).padding(vertical = 6.dp).semantics { liveRegion = LiveRegionMode.Polite }, Problem,
                fontWeight = FontWeight.SemiBold, style = MaterialTheme.typography.labelLarge,
            )
        } else Text(
            stringResource(CommonR.string.remote_devices_title), Modifier.weight(1f).semantics { heading() },
            color = if (onClose == null) Quiet else Paper, fontWeight = FontWeight.SemiBold,
            style = if (onClose == null) MaterialTheme.typography.labelLarge else MaterialTheme.typography.titleLarge,
        )
        if (onClose != null) {
            IconButton(onClose, Modifier.offset(x = 8.dp)) {
                Box(Modifier.size(32.dp).background(Color.White.copy(alpha = 0.08f), CircleShape), contentAlignment = Alignment.Center) {
                    Icon(Icons.Filled.Close, stringResource(CommonR.string.common_done), Modifier.size(18.dp), tint = Quiet)
                }
            }
        }
    }
}

/** One room, or every TV. All of it is the switch. The rest is in its menu. */
@Composable
private fun RoomRow(
    symbol: ImageVector,
    name: String,
    suffix: String? = null,
    status: String? = null,
    failed: Boolean = false,
    /** Null for a screen that plays another title. */
    on: Boolean?,
    joining: Boolean = false,
    actions: List<Pair<String, () -> Unit>> = emptyList(),
    onClick: () -> Unit,
) {
    var menu by remember { mutableStateOf(false) }
    val press = remember { MutableInteractionSource() }
    val pressed by press.collectIsPressedAsState()
    Box {
        Row(
            Modifier.fillMaxWidth()
                .combinedClickable(press, indication = null, onClick = onClick, onLongClick = { menu = actions.isNotEmpty() })
                .clearAndSetSemantics {
                    contentDescription = listOfNotNull(name, suffix, status).joinToString(", ")
                    if (status != null) liveRegion = LiveRegionMode.Polite
                    role = if (on == null) Role.Button else Role.Switch
                    if (on != null) toggleableState = ToggleableState(on)
                    onClick { onClick(); true }
                    customActions = actions.map { (label, act) -> CustomAccessibilityAction(label) { act(); true } }
                }
                .graphicsLayer { alpha = if (pressed) 0.6f else 1f }
                .heightIn(min = 64.dp).padding(vertical = 8.dp),
            Arrangement.spacedBy(GlyphGap), Alignment.CenterVertically,
        ) {
            val lit by animateFloatAsState(if (on == true) 0.16f else 0.07f, motion(), label = "roomGlyph")
            Box(
                Modifier.size(Glyph).background(Color.White.copy(alpha = lit), RoundedCornerShape(12.dp)),
                contentAlignment = Alignment.Center,
            ) { Icon(symbol, null, Modifier.size(22.dp), tint = if (on == true) Paper else Quiet) }
            Column(Modifier.weight(1f), Arrangement.spacedBy(2.dp)) {
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(name, Modifier.weight(1f, fill = false).alignByBaseline(), Paper, fontWeight = FontWeight.Medium,
                        style = MaterialTheme.typography.bodyLarge)
                    if (suffix != null) Text(suffix, Modifier.alignByBaseline(), Quiet, style = MaterialTheme.typography.bodySmall)
                }
                if (status != null) Text(status, color = if (failed) Problem else Quiet, style = MaterialTheme.typography.bodySmall)
            }
            if (on != null) RoomCheck(on, joining)
            else Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null, Modifier.padding(6.dp).size(24.dp), tint = Quiet)
        }
        SiloDropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
            actions.forEach { (label, act) -> SiloMenuItem(label = label, onClick = { menu = false; act() }) }
        }
    }
}

@Composable
private fun RoomCheck(on: Boolean, joining: Boolean) {
    val still = rememberReduceMotion()
    val filled by animateFloatAsState(if (on) 1f else 0f, motion(), label = "roomCheck")
    val ring by animateFloatAsState(if (joining) 1f else 0f, motion(), label = "roomRing")
    Box(Modifier.size(36.dp), contentAlignment = Alignment.Center) {
        if (ring > 0f) {
            val modifier = Modifier.fillMaxSize().graphicsLayer { alpha = ring }
            val track = Color.White.copy(alpha = 0.18f)
            if (still) CircularProgressIndicator({ 0.75f }, modifier, Paper, 2.dp, track, gapSize = 0.dp)
            else CircularProgressIndicator(modifier, Paper, 2.dp, track)
        }
        Box(Modifier.size(26.dp).border(1.5.dp, Color.White.copy(alpha = 0.32f * (1 - filled)), CircleShape))
        Box(
            Modifier.size(26.dp).graphicsLayer {
                alpha = filled
                scaleX = 0.5f + filled / 2
                scaleY = scaleX
            }.background(Paper, CircleShape),
            contentAlignment = Alignment.Center,
        ) { Icon(Icons.Filled.Check, null, Modifier.size(18.dp), tint = PlayerChrome.Ink) }
    }
}

@Composable
private fun SavedGroups(picker: RoomsPicker, onEdit: (RemoteGroup) -> Unit, onPlay: (RemoteGroup) -> Unit) {
    if (picker.saved.isEmpty()) return
    val edit = stringResource(CommonR.string.remote_devices_save)
    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), Arrangement.spacedBy(8.dp)) {
        picker.saved.forEach { saved ->
            val fill by animateColorAsState(if (saved.on) Paper else PlayerChrome.Chip, motion(), label = "savedRooms")
            // Small to look at, full height to touch.
            Box(
                Modifier.heightIn(min = 48.dp).combinedClickable(
                    interactionSource = null, indication = null, role = Role.Button,
                    onLongClickLabel = edit, onLongClick = { onEdit(saved.group) }, onClick = { onPlay(saved.group) },
                ).semantics { selected = saved.on },
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    saved.group.name, Modifier.background(fill, CircleShape).padding(horizontal = 14.dp, vertical = 7.dp),
                    color = if (saved.on) PlayerChrome.Ink else Paper, maxLines = 1, style = MaterialTheme.typography.labelLarge,
                )
            }
        }
    }
}

/** Naming these rooms, and ending playback, away from the switches. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Footer(picker: RoomsPicker, refusals: Int, actions: RoomListActions) {
    val view = remember { BringIntoViewRequester() }
    var pointed by remember { mutableStateOf(false) }
    LaunchedEffect(refusals) {
        if (refusals == 0) return@LaunchedEffect
        pointed = true
        view.bringIntoView()
        delay(POINT_MS)
        pointed = false
    }
    val glow by animateFloatAsState(if (pointed) 1f else 0f, motion(), label = "stop")
    FlowRow(Modifier.fillMaxWidth().padding(top = 10.dp), Arrangement.SpaceEvenly) {
        if (picker.canGroup && picker.rooms.size > 1) {
            FooterButton(stringResource(CommonR.string.remote_devices_save), Quiet, Modifier) { actions.onSave("") }
        }
        FooterButton(
            picker.stopText(), lerp(Quiet, Paper, glow),
            Modifier.bringIntoViewRequester(view).background(Color.White.copy(alpha = 0.16f * glow), CircleShape), actions.onStop,
        )
    }
}

@Composable
private fun FooterButton(label: String, color: Color, modifier: Modifier, onClick: () -> Unit) {
    TextButton(onClick, modifier.heightIn(min = 48.dp)) {
        Text(label, color = color, style = MaterialTheme.typography.labelLarge)
    }
}

/** 200 ms, or nothing at all for people who asked for less motion. */
@Composable
internal fun <T> motion(millis: Int = 200): FiniteAnimationSpec<T> =
    if (rememberReduceMotion()) snap() else tween(millis, easing = EaseOut)

@Composable
private fun rememberWindowFold(): WindowFold? {
    val activity = LocalActivity.current ?: return null
    val density = LocalDensity.current
    val fold by produceState<WindowFold?>(null, activity, density) {
        WindowInfoTracker.getOrCreate(activity).windowLayoutInfo(activity).collect { info ->
            value = info.displayFeatures.filterIsInstance<FoldingFeature>().firstNotNullOfOrNull { feature ->
                val vertical = feature.orientation == FoldingFeature.Orientation.VERTICAL
                // Lying flat, a horizontal crease is only a line under a scrolling list.
                if (!vertical && feature.state != FoldingFeature.State.HALF_OPENED) return@firstNotNullOfOrNull null
                with(density) {
                    if (vertical) WindowFold(true, feature.bounds.left.toDp(), feature.bounds.width().toDp())
                    else WindowFold(false, feature.bounds.top.toDp(), feature.bounds.height().toDp())
                }
            }
        }
    }
    return fold
}

private const val POINT_MS = 700L
