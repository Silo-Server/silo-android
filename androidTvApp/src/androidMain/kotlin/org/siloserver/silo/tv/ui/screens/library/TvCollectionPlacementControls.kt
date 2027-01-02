package org.siloserver.silo.tv.ui.screens.library

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.PushPin
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.outlined.PushPin
import androidx.compose.material.icons.outlined.Visibility
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.Icon
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import org.koin.compose.viewmodel.koinViewModel
import org.koin.core.parameter.parametersOf
import org.siloserver.silo.common.i18n.text
import org.siloserver.silo.common.ui.marquee.MarqueeColors
import org.siloserver.silo.tv.ui.components.TvAnchoredSelectorMenu
import org.siloserver.silo.tv.ui.components.TvSelectorOption
import org.siloserver.silo.tv.ui.focus.TvContentInitialFocusMaxAttempts
import org.siloserver.silo.tv.ui.focus.claimFocusOrReport
import org.siloserver.silo.tv.ui.focus.requestFocusUntilObserved
import org.siloserver.silo.viewmodel.CollectionPlacementArgs
import org.siloserver.silo.viewmodel.CollectionPlacementViewModel
import org.siloserver.silo.viewmodel.CollectionPlace
import org.siloserver.silo.common.R as CommonR

/**
 * A collection page's title with Pin to Home and Where It Shows at the end of
 * the row, after [actions]. The pills are never disabled, since that would drop
 * the remote's focus; a press while a change is saving does nothing.
 */
@Composable
internal fun TvCollectionTitleRow(
    title: String,
    args: CollectionPlacementArgs,
    modifier: Modifier = Modifier,
    /** Focus the pin pill once: an empty collection has no card to take focus. */
    focusPin: Boolean = false,
    actions: @Composable () -> Unit = {},
    viewModel: CollectionPlacementViewModel = koinViewModel(
        key = "collection-placement-$args",
        parameters = { parametersOf(args) },
    ),
) {
    val state by viewModel.uiState.collectAsState()
    val pinFocus = remember { FocusRequester() }
    var pinFocused by remember { mutableStateOf(false) }
    LaunchedEffect(focusPin) {
        if (!focusPin) return@LaunchedEffect
        requestFocusUntilObserved(
            maxAttempts = TvContentInitialFocusMaxAttempts,
            awaitAttempt = { withFrameNanos { } },
            requestFocus = pinFocus::requestFocus,
            isFocused = { pinFocused },
        )
    }

    Column(modifier.fillMaxWidth()) {
        Row(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.displaySmall,
                color = MaterialTheme.colorScheme.onBackground,
                modifier = Modifier.weight(1f),
            )
            actions()
            val onHome = state.home.shown == true
            BrowseControlPill(
                onClick = { viewModel.toggle(state.home, title) },
                active = onHome,
                modifier = Modifier.focusRequester(pinFocus).onFocusChanged { pinFocused = it.isFocused },
            ) { foreground ->
                PillLabel(
                    icon = if (onHome) Icons.Filled.PushPin else Icons.Outlined.PushPin,
                    text = stringResource(if (onHome) CommonR.string.collections_pin_onHome else CommonR.string.collections_pin_pinToHome),
                    color = foreground,
                )
            }
            // The menu keys its focus on the list, so the list may only change with the state.
            val home = stringResource(CommonR.string.tab_home)
            val pinnedOnHome = stringResource(CommonR.string.collections_pin_pinnedOnHome)
            val notOnHome = stringResource(CommonR.string.collections_pin_notOnHome)
            val pinnedOnLibrary = stringResource(CommonR.string.collections_pin_pinnedOnLibrary)
            val options = remember(state.home, state.libraries, title, home, pinnedOnHome, notOnHome, pinnedOnLibrary) {
                fun option(place: CollectionPlace, name: String, detail: String) = TvSelectorOption(
                    key = place.libraryId?.toString() ?: "home",
                    title = name,
                    detail = detail,
                    selected = place.shown == true,
                    enabled = place.canChange,
                    onSelect = { viewModel.toggle(place, title) },
                )
                val homeDetail = when (state.home.shown) {
                    true -> pinnedOnHome
                    false -> notOnHome
                    null -> ""
                }
                listOf(option(state.home, home, homeDetail)) +
                    state.libraries.map { option(it, it.name, if (it.shown == true) pinnedOnLibrary else "") }
            }
            val whereItShows = stringResource(CommonR.string.collections_pin_whereItShows)
            TvAnchoredSelectorMenu(
                icon = Icons.Outlined.Visibility,
                label = whereItShows,
                value = "",
                options = options,
                interactive = options.any { it.enabled },
                // Read the library pages on the way to the menu, so it opens complete.
                modifier = Modifier.onFocusChanged { if (it.hasFocus) viewModel.onMenuOpened() },
                trigger = { focusRequester, onClick ->
                    BrowseControlPill(onClick = onClick, modifier = Modifier.focusRequester(focusRequester)) { foreground ->
                        PillLabel(Icons.Outlined.Visibility, whereItShows, foreground)
                        Icon(Icons.Filled.KeyboardArrowDown, contentDescription = null, tint = foreground, modifier = Modifier.size(16.dp))
                    }
                },
            )
        }
        val message = state.error?.text()
            ?: stringResource(CommonR.string.collections_pin_loadFailed).takeIf { state.loadFailed }
        if (message != null) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(12.dp, Alignment.End),
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(message, style = MaterialTheme.typography.bodyMedium, color = MarqueeColors.Error)
                if (state.loadFailed) {
                    BrowseControlPill(
                        onClick = {
                            // Retry leaves the page, so focus moves off it first.
                            pinFocus.claimFocusOrReport(target = "collection_pin_pill", action = "retry_placement")
                            viewModel.retry()
                        },
                    ) { foreground ->
                        PillLabel(Icons.Filled.Refresh, stringResource(CommonR.string.common_retry), foreground)
                    }
                }
            }
        }
    }
}

@Composable
private fun PillLabel(icon: ImageVector, text: String, color: Color) {
    Icon(icon, contentDescription = null, tint = color, modifier = Modifier.size(16.dp))
    Text(
        text = text,
        style = MaterialTheme.typography.labelLarge.copy(fontSize = 14.sp, lineHeight = 18.sp),
        color = color,
        fontWeight = FontWeight.Medium,
        maxLines = 1,
    )
}
