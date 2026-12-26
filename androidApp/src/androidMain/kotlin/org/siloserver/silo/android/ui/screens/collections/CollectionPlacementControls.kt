package org.siloserver.silo.android.ui.screens.collections

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.PushPin
import androidx.compose.material.icons.outlined.PushPin
import androidx.compose.material.icons.outlined.Visibility
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import org.koin.compose.viewmodel.koinViewModel
import org.koin.core.parameter.parametersOf
import org.siloserver.silo.android.ui.components.ControlPill
import org.siloserver.silo.android.ui.components.SiloDropdownMenu
import org.siloserver.silo.android.ui.components.SiloMenuItem
import org.siloserver.silo.android.ui.theme.SiloAccent
import org.siloserver.silo.common.i18n.text
import org.siloserver.silo.viewmodel.CollectionPlacementArgs
import org.siloserver.silo.viewmodel.CollectionPlacementUiState
import org.siloserver.silo.viewmodel.CollectionPlacementViewModel
import org.siloserver.silo.viewmodel.CollectionPlace
import org.siloserver.silo.common.R as CommonR

/** Adding a row needs the collection's name; taking one away doesn't. */
private fun CollectionPlace.canToggle(title: String?) = canChange && (title != null || shown == true)

/** Pin to Home and Where It Shows, above a collection's titles. [title] is null until its name is read. */
@Composable
internal fun CollectionPlacementControls(
    args: CollectionPlacementArgs,
    title: String?,
    modifier: Modifier = Modifier,
    viewModel: CollectionPlacementViewModel = koinViewModel(
        key = "collection-placement-$args",
        parameters = { parametersOf(args) },
    ),
) {
    val state by viewModel.uiState.collectAsState()
    val onToggle: (CollectionPlace) -> Unit = { place -> viewModel.toggle(place, title.orEmpty()) }
    var menuOpen by remember { mutableStateOf(false) }

    Column(modifier.fillMaxWidth()) {
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            val onHome = state.home.shown == true
            ControlPill(
                icon = if (onHome) Icons.Filled.PushPin else Icons.Outlined.PushPin,
                label = stringResource(if (onHome) CommonR.string.collections_pin_onHome else CommonR.string.collections_pin_pinToHome),
                active = onHome,
                enabled = state.home.canToggle(title),
                onClick = { onToggle(state.home) },
            )
            Box {
                ControlPill(
                    icon = Icons.Outlined.Visibility,
                    label = stringResource(CommonR.string.collections_pin_whereItShows),
                    active = false,
                    trailingChevron = true,
                    onClick = {
                        viewModel.onMenuOpened()
                        menuOpen = true
                    },
                )
                SiloDropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                    PlacementMenu(
                        state = state,
                        title = title,
                        onToggle = {
                            onToggle(it)
                            menuOpen = false
                        },
                        onToggleShared = {
                            viewModel.toggleShared()
                            menuOpen = false
                        },
                    )
                }
            }
        }
        val message = state.error?.text()
            ?: stringResource(CommonR.string.collections_pin_loadFailed).takeIf { state.loadFailed }
        if (message != null) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = message,
                    style = MaterialTheme.typography.bodySmall,
                    color = SiloAccent.Red,
                    modifier = Modifier
                        .weight(1f, fill = false)
                        .padding(vertical = 8.dp)
                        .semantics { liveRegion = LiveRegionMode.Polite },
                )
                if (state.loadFailed) {
                    TextButton(onClick = viewModel::retry) { Text(stringResource(CommonR.string.common_retry)) }
                }
            }
        }
    }
}

@Composable
private fun PlacementMenu(
    state: CollectionPlacementUiState,
    title: String?,
    onToggle: (CollectionPlace) -> Unit,
    onToggleShared: () -> Unit,
) {
    SiloMenuItem(
        label = stringResource(CommonR.string.tab_home),
        detail = stringResource(
            if (state.home.shown == true) CommonR.string.collections_pin_pinnedOnHome else CommonR.string.collections_pin_notOnHome,
        ).takeIf { state.home.shown != null },
        checked = state.home.shown == true,
        enabled = state.home.canToggle(title),
        onClick = { onToggle(state.home) },
    )
    state.libraries.forEach { place ->
        SiloMenuItem(
            label = place.name,
            detail = stringResource(CommonR.string.collections_pin_pinnedOnLibrary).takeIf { place.shown == true },
            checked = place.shown == true,
            enabled = place.canToggle(title),
            onClick = { onToggle(place) },
        )
    }
    state.shared?.let { shared ->
        SiloMenuItem(
            label = stringResource(CommonR.string.collections_pin_shareWithHousehold),
            checked = shared,
            enabled = !state.isUpdatingShared,
            showDivider = true,
            onClick = onToggleShared,
        )
    }
    if (state.isLoading) {
        Box(Modifier.fillMaxWidth().padding(12.dp), contentAlignment = Alignment.Center) {
            CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
        }
    }
}
