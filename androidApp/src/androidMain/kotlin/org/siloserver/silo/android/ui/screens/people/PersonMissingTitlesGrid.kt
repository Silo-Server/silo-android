package org.siloserver.silo.android.ui.screens.people

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyGridScope
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.siloserver.silo.android.ui.components.EmptyStateView
import org.siloserver.silo.android.ui.components.ErrorView
import org.siloserver.silo.android.ui.screens.requests.RequestMediaCard
import org.siloserver.silo.android.ui.screens.requests.RequestStatusLabel
import org.siloserver.silo.android.ui.theme.PillShape
import org.siloserver.silo.android.ui.theme.SiloOnSurface
import org.siloserver.silo.android.ui.theme.SiloSecondaryText
import org.siloserver.silo.android.ui.theme.SiloSurfaceElevated
import org.siloserver.silo.android.ui.theme.SiloSurfaceVariant
import org.siloserver.silo.common.i18n.UiText
import org.siloserver.silo.common.i18n.text
import org.siloserver.silo.model.request.RequestDisplayState
import org.siloserver.silo.model.request.RequestMediaResult
import org.siloserver.silo.model.request.RequestProgress
import org.siloserver.silo.viewmodel.PersonFilmographyView
import org.siloserver.silo.viewmodel.PersonMissingTitlesState
import org.siloserver.silo.common.R as CommonR

/** In library / Not in library: one joined pill, so it reads as a different choice from the filter chips below it. */
@Composable
internal fun FilmographyViewSwitch(selected: PersonFilmographyView, onSelect: (PersonFilmographyView) -> Unit) {
    Row(
        modifier = Modifier
            .clip(PillShape)
            .background(SiloSurfaceElevated.copy(alpha = 0.55f))
            .border(1.dp, Color.White.copy(alpha = 0.08f), PillShape)
            .padding(3.dp)
            .selectableGroup(),
        horizontalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        PersonFilmographyView.entries.forEach { view ->
            val isSelected = view == selected
            Text(
                text = stringResource(
                    when (view) {
                        PersonFilmographyView.InLibrary -> CommonR.string.person_view_inLibrary
                        PersonFilmographyView.Missing -> CommonR.string.person_view_missing
                    },
                ),
                fontSize = 13.sp,
                fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Normal,
                color = if (isSelected) SiloOnSurface else SiloSecondaryText,
                maxLines = 1,
                modifier = Modifier
                    .clip(PillShape)
                    .background(if (isSelected) SiloSurfaceVariant else Color.Transparent)
                    .selectable(selected = isSelected, role = Role.Tab) { onSelect(view) }
                    .padding(horizontal = 14.dp, vertical = 7.dp),
            )
        }
    }
}

/** The person's titles outside the library, as request cards, or what stands in for them. */
internal fun LazyGridScope.personMissingTitles(
    state: PersonMissingTitlesState,
    onLoadMore: () -> Unit,
    onRequest: (RequestMediaResult) -> Unit,
    onOpen: (RequestMediaResult) -> Unit,
) {
    if (state.items.isEmpty()) {
        item(span = { GridItemSpan(maxLineSpan) }) {
            Box(modifier = Modifier.fillMaxWidth().height(260.dp), contentAlignment = Alignment.Center) {
                when {
                    state.failed -> ErrorView(message = stringResource(CommonR.string.person_missing_error), onRetry = onLoadMore)
                    state.isLoading -> CircularProgressIndicator(color = SiloOnSurface)
                    else -> EmptyStateView(
                        title = stringResource(CommonR.string.person_missing_empty),
                        icon = Icons.Outlined.CheckCircle,
                    )
                }
            }
        }
        return
    }
    items(state.items, key = { it.key }) { item ->
        MissingTitleCard(
            item = item,
            isRequesting = item.key in state.requesting,
            onRequest = { onRequest(item) },
            onOpen = { onOpen(item) },
        )
    }
    if (state.hasMore || state.failed) {
        item(span = { GridItemSpan(maxLineSpan) }) {
            // Composed once scrolled into view: read the next page. A failed one waits for a tap.
            LaunchedEffect(state.items.size) { if (!state.failed) onLoadMore() }
            PagingFooter(
                isLoading = state.isLoading,
                error = UiText.Res(CommonR.string.person_missing_error).takeIf { state.failed },
                onRetry = onLoadMore,
            )
        }
    }
}

@Composable
private fun MissingTitleCard(
    item: RequestMediaResult,
    isRequesting: Boolean,
    onRequest: () -> Unit,
    onOpen: () -> Unit,
) {
    BoxWithConstraints(modifier = Modifier.fillMaxWidth()) {
        val cardWidth = maxWidth
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            // While a Request is out or unconfirmed, the title's page would offer it again.
            RequestMediaCard(item = item, onClick = { if (!isRequesting || !item.request.requestable) onOpen() }, width = cardWidth)
            if (item.request.requestable) {
                RequestButton(title = item.title, isRequesting = isRequesting, onClick = onRequest)
            } else {
                RequestProgress.of(item.availability, item.request)?.let { progress ->
                    // "Unavailable" alone doesn't say why, such as a used-up quota.
                    val text = if (progress.display is RequestDisplayState.Unavailable) progress.longText else progress.shortText
                    RequestStatusLabel(progress = progress, text = text.text(), maxLines = 2)
                }
            }
        }
    }
}

/** The request page's white Request pill, card-sized. */
@Composable
private fun RequestButton(title: String, isRequesting: Boolean, onClick: () -> Unit) {
    val label = stringResource(if (isRequesting) CommonR.string.requests_action_requesting else CommonR.string.requests_action_request)
    Button(
        onClick = onClick,
        enabled = !isRequesting,
        shape = PillShape,
        colors = ButtonDefaults.buttonColors(
            containerColor = Color.White,
            contentColor = Color.Black,
            disabledContainerColor = Color.White,
            disabledContentColor = Color.Black,
        ),
        contentPadding = PaddingValues(horizontal = 8.dp),
        modifier = Modifier.fillMaxWidth().height(32.dp).semantics { contentDescription = "$label, $title" },
    ) {
        if (isRequesting) {
            CircularProgressIndicator(color = Color.Black, strokeWidth = 2.dp, modifier = Modifier.size(12.dp))
        } else {
            Icon(Icons.Filled.Add, contentDescription = null, modifier = Modifier.size(15.dp))
        }
        Text(
            text = label,
            fontSize = 13.sp,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(start = 5.dp),
        )
    }
}
