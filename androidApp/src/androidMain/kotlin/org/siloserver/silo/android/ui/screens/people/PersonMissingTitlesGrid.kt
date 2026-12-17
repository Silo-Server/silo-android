package org.siloserver.silo.android.ui.screens.people

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyGridScope
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.LinkOff
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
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
import org.siloserver.silo.model.request.PersonMissingTitle
import org.siloserver.silo.model.request.RequestDisplayState
import org.siloserver.silo.model.request.RequestProgress
import org.siloserver.silo.viewmodel.PersonFilmographyView
import org.siloserver.silo.viewmodel.PersonMissingTitlesState
import org.siloserver.silo.common.R as CommonR

/**
 * In library / Not in library: a two-segment pill above the media filters,
 * so it reads as a different choice from them.
 */
@Composable
internal fun FilmographyViewToggle(
    selected: PersonFilmographyView,
    onSelect: (PersonFilmographyView) -> Unit,
) {
    Row(
        modifier = Modifier
            .clip(PillShape)
            .background(SiloSurfaceElevated.copy(alpha = 0.55f))
            .border(1.dp, Color.White.copy(alpha = 0.08f), PillShape)
            .padding(3.dp),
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
                    .semantics {
                        role = Role.Tab
                        this.selected = isSelected
                    }
                    .clickable { onSelect(view) }
                    .padding(horizontal = 14.dp, vertical = 7.dp),
            )
        }
    }
}

/**
 * The Not in library grid: request cards with the person's roles, or the
 * state that replaces them. Later pages load as the grid nears its end, with
 * the In library grid's footer.
 */
internal fun LazyGridScope.personMissingTitles(
    state: PersonMissingTitlesState,
    onRetry: () -> Unit,
    onRetryRequests: () -> Unit,
    onLoadMore: () -> Unit,
    onRequest: (PersonMissingTitle) -> Unit,
    onOpen: (PersonMissingTitle) -> Unit,
) {
    val linked = state.tmdbLinked
    when {
        state.isLoading || (linked == null && !state.failed) -> fullSpan {
            Box(modifier = Modifier.fillMaxWidth().height(180.dp), contentAlignment = Alignment.Center) {
                CircularProgressIndicator(color = SiloOnSurface)
            }
        }
        state.failed -> fullSpan {
            Box(modifier = Modifier.fillMaxWidth().height(260.dp)) {
                ErrorView(message = stringResource(CommonR.string.person_missing_error), onRetry = onRetry)
            }
        }
        linked == false || state.items.isEmpty() -> fullSpan {
            Box(modifier = Modifier.fillMaxWidth().height(260.dp), contentAlignment = Alignment.Center) {
                EmptyStateView(
                    title = stringResource(if (linked == false) CommonR.string.person_missing_unlinked else CommonR.string.person_missing_empty),
                    icon = if (linked == false) Icons.Outlined.LinkOff else Icons.Outlined.CheckCircle,
                )
            }
        }
        else -> {
            // The requests status couldn't be read: the cards stay inert,
            // and the retry sits above them rather than at the list's end.
            // It stands in for the requests-off note, which may be stale.
            if (state.requestsCheckFailed) {
                fullSpan {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Box(modifier = Modifier.weight(1f)) { MissingNote(stringResource(CommonR.string.requests_error_loadHub)) }
                        TextButton(onClick = onRetryRequests) { Text(stringResource(CommonR.string.common_retry)) }
                    }
                }
            } else if (state.requestsOff) {
                fullSpan { MissingNote(stringResource(CommonR.string.person_missing_requestsOff)) }
            }
            items(state.items, key = { PersonMissingTitlesState.key(it) }) { item ->
                val isRequesting = state.isRequesting(item)
                MissingTitleCard(
                    item = item,
                    isRequesting = isRequesting,
                    // The request page answers 409 while requests are off, so a
                    // card opens it, or offers Request, only once they are known on.
                    // While a send is out or held the page would offer Request
                    // again, so the poster waits too.
                    onOpen = if (state.requestsOn && !isRequesting) ({ onOpen(item) }) else null,
                    onRequest = if (state.requestsOn) ({ onRequest(item) }) else null,
                )
            }
            if (state.hasMore || state.isLoadingMore || state.pagingFailed) {
                fullSpan {
                    // Keyed on pages read too: a page of titles already shown
                    // leaves the count alone but still moves the cursor on.
                    LaunchedEffect(state.items.size, state.hasMore, state.pagesRead) {
                        if (state.hasMore && !state.isLoadingMore) onLoadMore()
                    }
                    PagingFooter(
                        isLoading = state.isLoadingMore,
                        error = UiText.Res(CommonR.string.person_missing_error).takeIf { state.pagingFailed },
                        onRetry = onRetry,
                    )
                }
            }
        }
    }
}

private fun LazyGridScope.fullSpan(content: @Composable () -> Unit) {
    item(span = { GridItemSpan(maxLineSpan) }) { content() }
}

@Composable
private fun MissingNote(text: String) {
    Text(
        text = text,
        fontSize = 13.sp,
        color = SiloSecondaryText,
        modifier = Modifier.fillMaxWidth(),
    )
}

@Composable
private fun MissingTitleCard(
    item: PersonMissingTitle,
    isRequesting: Boolean,
    onOpen: (() -> Unit)?,
    onRequest: (() -> Unit)?,
) {
    val result = item.result
    val progress = RequestProgress.of(result.availability, result.request)
    BoxWithConstraints(modifier = Modifier.fillMaxWidth()) {
        val cardWidth = maxWidth
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            RequestMediaCard(
                item = result,
                onClick = onOpen,
                width = cardWidth,
                detail = item.rolesLine,
            )
            when {
                onRequest != null && result.request.requestable -> RequestPill(isRequesting = isRequesting, onClick = onRequest)
                progress != null && progress.display !is RequestDisplayState.Unavailable -> RequestStatusLabel(progress = progress)
            }
        }
    }
}

/** The request page's white Request pill, card-sized. */
@Composable
private fun RequestPill(isRequesting: Boolean, onClick: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 32.dp)
            .clip(CircleShape)
            .background(Color.White)
            .clickable(enabled = !isRequesting, onClick = onClick)
            .padding(horizontal = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(5.dp, Alignment.CenterHorizontally),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (isRequesting) {
            CircularProgressIndicator(color = Color.Black, strokeWidth = 2.dp, modifier = Modifier.size(12.dp))
        } else {
            Icon(Icons.Filled.Add, contentDescription = null, tint = Color.Black, modifier = Modifier.size(15.dp))
        }
        Text(
            text = stringResource(if (isRequesting) CommonR.string.requests_action_requesting else CommonR.string.requests_action_request),
            fontSize = 13.sp,
            fontWeight = FontWeight.SemiBold,
            color = Color.Black,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            textAlign = TextAlign.Center,
        )
    }
}
