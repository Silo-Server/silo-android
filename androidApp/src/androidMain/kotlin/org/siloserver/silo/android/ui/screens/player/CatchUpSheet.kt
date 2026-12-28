package org.siloserver.silo.android.ui.screens.player

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.HourglassEmpty
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.KeyboardArrowUp
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.siloserver.silo.android.ui.screens.detail.RetryButton
import org.siloserver.silo.common.companion.CompanionNotice
import org.siloserver.silo.common.companion.RECAP_PLACEHOLDERS
import org.siloserver.silo.common.companion.RecapArrival
import org.siloserver.silo.common.companion.RecapPlaceholder
import org.siloserver.silo.common.companion.RecapPlaceholderBar
import org.siloserver.silo.common.companion.bulletPlace
import org.siloserver.silo.common.companion.citedLineCaption
import org.siloserver.silo.common.companion.companionClock
import org.siloserver.silo.common.companion.companionScope
import org.siloserver.silo.common.companion.earlierNotice
import org.siloserver.silo.common.companion.justSaidNotice
import org.siloserver.silo.common.companion.labelRes
import org.siloserver.silo.common.companion.lastSeasonMeta
import org.siloserver.silo.common.companion.lastSeasonTitle
import org.siloserver.silo.common.companion.recapNotice
import org.siloserver.silo.common.companion.soFarNotice
import org.siloserver.silo.common.companion.translationNote
import org.siloserver.silo.common.companion.waitSweep
import org.siloserver.silo.companion.CompanionSection
import org.siloserver.silo.companion.PlayerCompanionController
import org.siloserver.silo.companion.PlayerCompanionState
import org.siloserver.silo.companion.RecapTranslationView
import org.siloserver.silo.companion.replayPosition
import org.siloserver.silo.model.companion.RecapBullet
import org.siloserver.silo.model.companion.RecapKind
import org.siloserver.silo.common.R as CommonR

/**
 * The Watch Companion beside the picture: the shipped drawer in landscape, a
 * sheet in portrait. The film plays on. The tabs share the top bar with Close.
 *
 * Tapping a recap row shows the subtitle line it rests on, in place. Tapping a
 * line of Just said replays it, and tapping the picture only closes the drawer.
 */
@Composable
internal fun CatchUpSheet(
    state: PlayerCompanionState,
    companion: PlayerCompanionController,
    /** A Watch Party guest reads only: nothing to open, replay or jump to. */
    canSeek: Boolean,
    onPlayFrom: (Double) -> Unit,
    tabletopPaneHeight: Dp?,
) {
    val controller = rememberPlayerMenuController(onDismiss = companion::close)
    // Other text in an open row's place is another row.
    var openRow by remember(
        state.section, state.lastSeasonOpen, state.earlier,
        state.previously.bullets, state.lastSeason.bullets, state.soFar.bullets,
    ) { mutableStateOf<String?>(null) }
    val toggle: (String) -> Unit = { id -> openRow = id.takeIf { openRow != id } }
    val scroll = rememberScrollState()
    LaunchedEffect(state.section, state.earlier) { scroll.scrollTo(0) }
    // Text the viewer has opened, or scrolled into, waits to be replaced until they are done with it.
    val reading = openRow != null || scroll.value > 0
    LaunchedEffect(reading) { companion.setReaderBusy(reading) }
    val playFrom: (Double) -> Unit = { seconds ->
        onPlayFrom(seconds)
        controller.dismiss()
    }

    PlayerMenu(controller = controller, tabletopPaneHeight = tabletopPaneHeight) {
        SectionBar(state, onSelect = companion::select, onClose = { controller.dismiss() })
        companionScope(state)?.let {
            Text(text = it, style = PlayerType.RowDetail, modifier = Modifier.padding(start = 18.dp, end = 18.dp, top = 4.dp, bottom = 4.dp))
        }
        Column(
            modifier = Modifier
                .weight(1f, fill = controller.presentation == PlayerMenuPresentation.Docked)
                .fillMaxWidth()
                .playerFadingEdges(scroll)
                .verticalScroll(scroll)
                .padding(horizontal = 8.dp),
        ) {
            val earlier = state.earlier
            when {
                state.section == CompanionSection.JustSaid -> {
                    justSaidNotice(state.justSaid)?.let { CompanionNoticeBlock(it, NoticeSpace) }
                    state.justSaid.lines.forEachIndexed { index, line ->
                        val time = companionClock(line.startSeconds)
                        val replay = stringResource(CommonR.string.watchCompanion_justSaid_replayAria, time, line.text)
                        CompanionRow(
                            place = time,
                            text = "“${line.text}”",
                            divided = index > 0,
                            icon = if (canSeek) CompanionRowIcon.Play else null,
                            spoken = replay.takeIf { canSeek },
                            onClick = if (canSeek) ({ playFrom(replayPosition(line.startSeconds)) }) else null,
                        )
                    }
                }
                earlier != null -> {
                    earlierNotice(earlier)?.let { CompanionNoticeBlock(it, NoticeSpace) }
                    Bullets("earlier", earlier.items.flatMap { it.sentences }, showSeason = false, canSeek, openRow.takeIf { canSeek }, toggle)
                    if (earlier.failed) RetryButton(companion::showEarlier, Modifier.padding(horizontal = 10.dp))
                    if (earlier.hasMore) LinkRow(stringResource(CommonR.string.watchCompanion_previously_earlierButton), onClick = companion::showEarlier)
                    LinkRow(stringResource(CommonR.string.watchCompanion_previously_backToRecap), onClick = companion::hideEarlier)
                }
                state.section == CompanionSection.SoFar -> SoFar(state, companion, canSeek, openRow.takeIf { canSeek }, toggle, playFrom)
                else -> Previously(state, companion, canSeek, openRow.takeIf { canSeek }, toggle)
            }
        }
        catchUpFooter(state, canSeek)?.let {
            PlayerSheetDivider(Modifier.padding(horizontal = 18.dp))
            Text(text = it, style = PlayerType.Footnote, modifier = Modifier.padding(start = 18.dp, end = 18.dp, top = 9.dp, bottom = 8.dp))
        }
    }
}

/** Recaps and subtitle lines follow their own direction: they can be in another language than the app. */
private val SpokenType = PlayerType.RowTitle.copy(textDirection = TextDirection.Content)

private val NoticeSpace = Modifier.fillMaxWidth().padding(vertical = 40.dp)
private val WaitSpace = Modifier.padding(horizontal = 10.dp, vertical = 8.dp)

/**
 * The tabs and Close in one bar. Where the names of a language need more than
 * the bar has, the long ones take two lines. The tabs scroll only when a text
 * size needs more than that, with the selected one in view.
 */
@Composable
private fun SectionBar(state: PlayerCompanionState, onSelect: (CompanionSection) -> Unit, onClose: () -> Unit) {
    val label = stringResource(CommonR.string.watchCompanion_tabs_label)
    Row(
        modifier = Modifier.fillMaxWidth().padding(start = 10.dp, end = 6.dp, top = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        BoxWithConstraints(modifier = Modifier.weight(1f)) {
            val names = state.sections.map { stringResource(it.labelRes) }
            val nameWidths = rememberTabNameWidths(names, room = maxWidth - TabBarPadding * 2 - TabPadding * 2 * names.size)
            Row(
                modifier = Modifier
                    .clip(RoundedCornerShape(percent = 50))
                    .background(PlayerChrome.Raised)
                    .horizontalScroll(rememberScrollState())
                    .semantics { contentDescription = label }
                    .padding(TabBarPadding),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                state.sections.forEachIndexed { index, section ->
                    val selected = section == state.section
                    val view = remember { BringIntoViewRequester() }
                    LaunchedEffect(selected, nameWidths) { if (selected) view.bringIntoView() }
                    Box(
                        modifier = Modifier
                            .bringIntoViewRequester(view)
                            .clip(RoundedCornerShape(percent = 50))
                            .background(if (selected) PlayerChrome.Paper else Color.Transparent)
                            .selectable(selected = selected, role = Role.Tab, onClick = { onSelect(section) })
                            .heightIn(min = 38.dp)
                            .padding(horizontal = TabPadding, vertical = 3.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = names[index],
                            style = TabType,
                            color = if (selected) PlayerChrome.Ink else PlayerChrome.Paper,
                            maxLines = 2,
                            modifier = Modifier.widthIn(max = nameWidths[index]),
                        )
                    }
                }
            }
        }
        PlayerDisc(
            contentDescription = stringResource(CommonR.string.player_menu_close),
            onClick = onClose,
            size = 32.dp,
            fill = Color.White.copy(alpha = 0.08f),
        ) {
            Icon(Icons.Rounded.Close, contentDescription = null, tint = PlayerChrome.Paper, modifier = Modifier.size(20.dp))
        }
    }
}

private val TabBarPadding = 3.dp
private val TabPadding = 11.dp
private val TabType = PlayerType.SmallButton.copy(textAlign = TextAlign.Center)

/** The widest each tab's name may be, for all of them to fit [room]. */
@Composable
private fun rememberTabNameWidths(names: List<String>, room: Dp): List<Dp> {
    val measurer = rememberTextMeasurer()
    val density = LocalDensity.current
    return remember(names, room, density, measurer) {
        with(density) {
            tabNameWidths(names, room.roundToPx()) { measurer.measure(it, TabType, softWrap = false).size.width }
                .map { it.toDp() }
        }
    }
}

/**
 * Names keep one line while [room] allows. Then the widest give way first, each
 * down to what it needs when it wraps once between words. Less than that would
 * break a word, so the sum is more than [room] if it must be.
 */
internal fun tabNameWidths(names: List<String>, room: Int, width: (String) -> Int): List<Int> {
    val oneLine = names.map(width)
    val twoLines = names.map { name ->
        val words = name.split(' ')
        (1 until words.size).minOfOrNull { at ->
            maxOf(width(words.take(at).joinToString(" ")), width(words.drop(at).joinToString(" ")))
        } ?: width(name)
    }
    fun widths(limit: Int) = names.indices.map { limit.coerceIn(twoLines[it], maxOf(twoLines[it], oneLine[it])) }
    val limit = (oneLine.max() downTo 0).firstOrNull { widths(it).sum() <= room } ?: 0
    return widths(limit)
}

@Composable
private fun SoFar(
    state: PlayerCompanionState,
    companion: PlayerCompanionController,
    canSeek: Boolean,
    openRow: String?,
    onToggle: (String) -> Unit,
    onPlayFrom: (Double) -> Unit,
) {
    val view = state.soFar
    val notice = soFarNotice(state)
    val status = notice.takeIf { view.bullets.isEmpty() }
    RecapArrival(
        notice = status,
        arrived = companionScope(state),
        version = view.upToSeconds,
        wait = { CompanionWait(it, WaitSpace) },
    ) {
        if (status != null) {
            if (!status.waiting) CompanionNoticeBlock(status, NoticeSpace.arrives(), said = false)
        } else {
            val writing = state.soFarWritingUpTo?.let {
                stringResource(CommonR.string.watchCompanion_soFar_writingUpTo, companionClock(it.toDouble()))
            }
            (writing ?: notice?.takeIf { !it.waiting }?.text)?.let { StatusLine(it, waiting = writing != null) }
            view.translation?.let { CompanionTranslationRow(it, companion::showOriginal, Modifier.arrives().padding(horizontal = 10.dp)) }
        }
        if (view.canRetry && !state.soFarTooEarly) RetryButton({ companion.retry(RecapKind.SoFar) }, Modifier.arrives().padding(horizontal = 10.dp))
        view.bullets.forEachIndexed { index, bullet ->
            val id = "soFar/$index"
            val line = bullet.line
            val open = openRow == id && line != null
            CompanionRow(
                modifier = Modifier.arrives(index),
                place = bulletPlace(bullet, showSeason = false),
                text = bullet.text,
                divided = index > 0,
                open = open,
                icon = if (canSeek && line != null) CompanionRowIcon.Quote else null,
                onClick = if (canSeek && line != null) ({ onToggle(id) }) else null,
            ) {
                if (line != null) {
                    CompanionQuote(caption = null, text = line.text, modifier = Modifier.padding(top = 8.dp))
                    JumpButton(line.startSeconds, onPlayFrom)
                }
            }
        }
    }
}

@Composable
private fun JumpButton(seconds: Double, onPlayFrom: (Double) -> Unit) {
    Row(
        modifier = Modifier
            .padding(top = 10.dp)
            .clip(RoundedCornerShape(percent = 50))
            .background(PlayerChrome.Paper)
            .clickable(role = Role.Button) { onPlayFrom(seconds) }
            .heightIn(min = 40.dp)
            .padding(horizontal = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Icon(Icons.Rounded.PlayArrow, contentDescription = null, tint = PlayerChrome.Ink, modifier = Modifier.size(18.dp))
        Text(
            text = stringResource(CommonR.string.watchCompanion_soFar_jump, companionClock(seconds)),
            style = PlayerType.PillLabel,
            color = PlayerChrome.Ink,
        )
    }
}

@Composable
private fun Previously(
    state: PlayerCompanionState,
    companion: PlayerCompanionController,
    canSeek: Boolean,
    openRow: String?,
    onToggle: (String) -> Unit,
) {
    val view = state.previously
    val notice = recapNotice(view, RecapKind.Previously).takeIf { view.bullets.isEmpty() }
    RecapArrival(notice, arrived = companionScope(state), wait = { CompanionWait(it, WaitSpace) }) {
        notice?.takeIf { !it.waiting }?.let {
            CompanionNoticeBlock(it, (if (state.hasLastSeason) Modifier.fillMaxWidth().padding(vertical = 14.dp) else NoticeSpace).arrives(), said = false)
        }
        view.translation?.takeIf { !state.lastSeasonOpen }
            ?.let { CompanionTranslationRow(it, companion::showOriginal, Modifier.arrives().padding(horizontal = 10.dp)) }
        if (view.canRetry) RetryButton({ companion.retry(RecapKind.Previously) }, Modifier.arrives().padding(horizontal = 10.dp))
        Bullets("previously", view.bullets, showSeason = false, canSeek, openRow, onToggle) { Modifier.arrives(it) }
    }
    if (state.earlierAvailable) {
        LinkRow(stringResource(CommonR.string.watchCompanion_previously_earlierButton), onClick = companion::showEarlier)
    }
    if (!state.hasLastSeason) return
    val group = state.lastSeason
    LinkRow(
        text = lastSeasonTitle(group.range),
        detail = lastSeasonMeta(group.range, state.lastSeasonOpen),
        onClick = { companion.setLastSeasonOpen(!state.lastSeasonOpen) },
    )
    if (!state.lastSeasonOpen) return
    val groupNotice = recapNotice(group, RecapKind.LastSeason).takeIf { group.bullets.isEmpty() }
    RecapArrival(groupNotice, arrived = lastSeasonTitle(group.range), wait = { CompanionWait(it, WaitSpace) }) {
        groupNotice?.takeIf { !it.waiting }?.let { CompanionNoticeBlock(it, Modifier.arrives().fillMaxWidth().padding(vertical = 14.dp), said = false) }
        group.translation?.let { CompanionTranslationRow(it, companion::showOriginal, Modifier.arrives().padding(horizontal = 10.dp)) }
        if (group.canRetry) RetryButton({ companion.retry(RecapKind.LastSeason) }, Modifier.arrives().padding(horizontal = 10.dp))
        Bullets("lastSeason", group.bullets, showSeason = true, canSeek, openRow, onToggle) { Modifier.arrives(it) }
    }
}

@Composable
private fun Bullets(
    group: String,
    bullets: List<RecapBullet>,
    showSeason: Boolean,
    canSeek: Boolean,
    openRow: String?,
    onToggle: (String) -> Unit,
    row: @Composable (Int) -> Modifier = { Modifier },
) {
    bullets.forEachIndexed { index, bullet ->
        val id = "$group/$index"
        val line = bullet.line
        CompanionRow(
            modifier = row(index),
            place = bulletPlace(bullet, showSeason),
            text = bullet.text,
            note = stringResource(CommonR.string.watchCompanion_bullet_episodeDescription).takeIf { line == null },
            divided = index > 0,
            open = openRow == id && line != null,
            icon = if (canSeek && line != null) CompanionRowIcon.Quote else null,
            onClick = if (canSeek && line != null) ({ onToggle(id) }) else null,
        ) {
            if (line != null) CompanionQuote(citedLineCaption(bullet, showSeason), line.text, Modifier.padding(top = 8.dp))
        }
    }
}

private enum class CompanionRowIcon { Quote, Play }

@Composable
private fun CompanionRow(
    place: String?,
    text: String,
    divided: Boolean,
    onClick: (() -> Unit)?,
    modifier: Modifier = Modifier,
    note: String? = null,
    open: Boolean = false,
    icon: CompanionRowIcon? = null,
    spoken: String? = null,
    opened: @Composable () -> Unit = {},
) {
    if (divided) PlayerSheetDivider(modifier.padding(horizontal = 10.dp))
    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(if (open) PlayerChrome.Raised else Color.Transparent)
            .then(if (onClick != null) Modifier.clickable(role = Role.Button, onClick = onClick) else Modifier)
            .then(if (spoken != null) Modifier.semantics { contentDescription = spoken } else Modifier)
            .heightIn(min = 48.dp)
            .padding(horizontal = 10.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.Center,
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(modifier = Modifier.weight(1f)) {
                place?.let { Text(text = it, style = PlayerType.RowDetail.copy(fontFeatureSettings = "tnum")) }
                Text(text = text, style = SpokenType, modifier = Modifier.padding(top = 2.dp))
                note?.let { Text(text = it, style = PlayerType.RowDetail, modifier = Modifier.padding(top = 2.dp)) }
            }
            icon?.let {
                Icon(
                    imageVector = when {
                        it == CompanionRowIcon.Play -> Icons.Rounded.PlayArrow
                        open -> Icons.Rounded.KeyboardArrowUp
                        else -> Icons.Rounded.KeyboardArrowDown
                    },
                    contentDescription = null,
                    tint = PlayerChrome.Graphite,
                    modifier = Modifier.padding(start = 10.dp).size(20.dp),
                )
            }
        }
        if (open) opened()
    }
}

/** A row that leads somewhere: earlier episodes, last season, back. */
@Composable
private fun LinkRow(text: String, detail: String? = null, onClick: () -> Unit) {
    Row(
        modifier = Modifier
            .padding(top = 6.dp)
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(PlayerChrome.Raised)
            .clickable(role = Role.Button, onClick = onClick)
            .heightIn(min = 46.dp)
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(text = text, style = PlayerType.RowTitle)
        Text(
            text = detail.orEmpty(),
            style = PlayerType.RowDetail,
            textAlign = TextAlign.End,
            modifier = Modifier.weight(1f).padding(start = 10.dp),
        )
    }
}

/** One line over text that stays readable: what is on its way, or what went wrong. */
@Composable
private fun StatusLine(text: String, waiting: Boolean) = Text(
    text = text,
    style = PlayerType.Footnote,
    modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp).semantics { liveRegion = LiveRegionMode.Polite }.waitSweep(waiting),
)

/** The wait for a recap: what is on its way, over bars that hold the place of its rows. */
@Composable
internal fun CompanionWait(
    notice: CompanionNotice,
    modifier: Modifier = Modifier,
    rows: Int = RECAP_PLACEHOLDERS,
    /** How wide the time or the heading over each sentence is; null where there is none. */
    heading: Dp? = 52.dp,
    style: TextStyle = PlayerType.RowTitle,
) {
    Column(modifier = modifier.fillMaxWidth()) {
        Text(text = notice.text, style = style, modifier = Modifier.waitSweep())
        notice.help?.let { Text(text = it, style = PlayerType.Footnote, modifier = Modifier.padding(top = 3.dp)) }
        repeat(rows) { row ->
            heading?.let { RecapPlaceholderBar(row, PlayerChrome.Paper, Modifier.padding(top = 18.dp).width(it), thickness = 8.dp) }
            RecapPlaceholder(row, PlayerChrome.Paper, Modifier.padding(top = if (heading != null) 9.dp else 14.dp))
        }
    }
}

/** A state in place of text, centred: a short wait, or why there is nothing to read. */
@Composable
internal fun CompanionNoticeBlock(
    notice: CompanionNotice,
    modifier: Modifier = Modifier,
    /** False inside a [RecapArrival], which says it. */
    said: Boolean = true,
) {
    Column(
        modifier = modifier
            .padding(horizontal = 16.dp)
            .then(
                if (said) Modifier.semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite } else Modifier.clearAndSetSemantics { },
            ),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        if (notice.waiting) {
            Icon(Icons.Rounded.HourglassEmpty, contentDescription = null, tint = PlayerChrome.Paper, modifier = Modifier.padding(bottom = 8.dp).size(20.dp))
        }
        Text(text = notice.text, style = PlayerType.RowTitle, textAlign = TextAlign.Center, modifier = Modifier.waitSweep(notice.waiting))
        notice.help?.let {
            Text(text = it, style = PlayerType.Footnote, textAlign = TextAlign.Center, modifier = Modifier.padding(top = 5.dp).widthIn(max = 260.dp))
        }
    }
}

/** A subtitle line quoted under the sentence that rests on it. */
@Composable
internal fun CompanionQuote(caption: String?, text: String, modifier: Modifier = Modifier) {
    Row(modifier = modifier.height(IntrinsicSize.Min)) {
        Box(Modifier.width(2.dp).fillMaxHeight().background(PlayerChrome.Faint))
        Column(modifier = Modifier.padding(start = 10.dp)) {
            caption?.let { Text(text = it, style = PlayerType.RowDetail) }
            Text(text = "“$text”", style = SpokenType.copy(fontSize = 14.sp), modifier = Modifier.padding(top = 1.dp))
        }
    }
}

/** What the text says about its language, with the switch to the original beside it. */
@Composable
internal fun CompanionTranslationRow(view: RecapTranslationView, onShowOriginal: (Boolean) -> Unit, modifier: Modifier = Modifier) {
    val note = translationNote(view)
    Row(modifier = modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(text = note.text.orEmpty(), style = PlayerType.Footnote, modifier = Modifier.weight(1f).waitSweep(note.waiting))
        note.switchRes?.let {
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(8.dp))
                    .clickable(role = Role.Button) { onShowOriginal(note.switchShowsOriginal) }
                    .heightIn(min = 40.dp)
                    .padding(horizontal = 8.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(text = stringResource(it), style = PlayerType.SmallButton)
            }
        }
    }
}

@Composable
private fun catchUpFooter(state: PlayerCompanionState, canSeek: Boolean): String? {
    val summary = stringResource(CommonR.string.watchCompanion_footer_plain)
    val guest = stringResource(CommonR.string.watchCompanion_justSaid_guestNote)
    return when (state.section) {
        CompanionSection.JustSaid -> when {
            state.justSaid.lines.isEmpty() -> null
            canSeek -> stringResource(CommonR.string.watchCompanion_justSaid_hint)
            else -> guest
        }
        CompanionSection.SoFar -> if (canSeek || state.soFar.bullets.isEmpty()) summary else "$summary $guest"
        CompanionSection.Previously -> summary
    }
}
