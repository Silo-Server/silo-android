package org.siloserver.silo.tv.ui.screens.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import org.siloserver.silo.tv.ui.theme.Spacing
import org.siloserver.silo.tv.ui.theme.inLayout

internal val LocalTvSettingsPaneFocus = staticCompositionLocalOf { TvSettingsPaneFocus() }

/**
 * Where focus was in the open pane, so the category list can send the viewer
 * back to that row. Each pane's list starts with nothing remembered, so
 * another category opens at its first row.
 */
@OptIn(ExperimentalComposeUiApi::class)
internal class TvSettingsPaneFocus {
    val list = FocusRequester()
    var listState: LazyListState? = null

    /** Call before focus leaves the pane. */
    fun save() {
        runCatching { list.saveFocusedChild() }
    }

    /** False when no row is remembered, or it is gone. */
    fun restore(): Boolean = runCatching { list.restoreFocusedChild() }.getOrDefault(false)
}

/** The scrolling list of rows every settings pane is made of. */
@Composable
internal fun TvSettingsPaneList(
    modifier: Modifier = Modifier.fillMaxSize(),
    state: LazyListState = rememberLazyListState(),
    bottomPadding: Dp = Spacing.xl,
    content: LazyListScope.() -> Unit,
) {
    val pane = LocalTvSettingsPaneFocus.current
    SideEffect { pane.listState = state }
    LazyColumn(
        state = state,
        modifier = modifier.focusRequester(pane.list),
        verticalArrangement = Arrangement.spacedBy(10.dp),
        contentPadding = PaddingValues(bottom = bottomPadding),
        content = content,
    )
}

/**
 * Makes Right on a category (Left in a mirrored layout) do what Select does. A
 * plain focus move can't: its target may have scrolled out of the pane's list.
 */
@Composable
internal fun Modifier.entersSettingsPane(onEnter: () -> Unit): Modifier {
    val layoutDirection = LocalLayoutDirection.current
    return onPreviewKeyEvent { event ->
        val enters = event.key.inLayout(layoutDirection) == Key.DirectionRight && event.type == KeyEventType.KeyDown
        if (enters) onEnter()
        enters
    }
}
