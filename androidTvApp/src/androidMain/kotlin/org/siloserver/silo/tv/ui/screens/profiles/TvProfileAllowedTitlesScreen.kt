package org.siloserver.silo.tv.ui.screens.profiles

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.RemoveCircleOutline
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.Border
import androidx.tv.material3.ClickableSurfaceDefaults
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.Icon
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Surface
import androidx.tv.material3.Text
import kotlinx.coroutines.flow.first
import org.siloserver.silo.common.R as CommonR
import org.siloserver.silo.common.i18n.stringResourceWithNames
import org.siloserver.silo.common.i18n.text
import org.siloserver.silo.common.ui.allowedCollectionDetail
import org.siloserver.silo.common.ui.allowedTitleDetail
import org.siloserver.silo.model.profile.AllowanceKind
import org.siloserver.silo.model.profile.AllowedCollection
import org.siloserver.silo.tv.ui.components.TvAuroraBackdrop
import org.siloserver.silo.tv.ui.components.TvAuroraVariant
import org.siloserver.silo.tv.ui.components.TvTextInputDialog
import org.siloserver.silo.tv.ui.focus.claimFocusOrReport
import org.siloserver.silo.viewmodel.ProfileAllowancesUiState
import org.siloserver.silo.viewmodel.ProfileAllowancesViewModel

private const val SEARCH_KEY = "search"
private const val RETRY_KEY = "retry"
private const val MORE_KEY = "more"

/** The key of each row focus can land on, top to bottom. */
private fun ProfileAllowancesUiState.rowKeys(): List<String> = buildList {
    add(SEARCH_KEY)
    matches.orEmpty().forEach { add("match/${it.id}") }
    if (error != null) add(RETRY_KEY)
    titles.orEmpty().forEach { add("title/${it.id}") }
    if (hasMoreTitles) add(MORE_KEY)
    personalCollections.forEach { add(collectionKey(AllowanceKind.PersonalCollection, it)) }
    serverCollections.forEach { add(collectionKey(AllowanceKind.ServerCollection, it)) }
}

private fun collectionKey(kind: AllowanceKind, collection: AllowedCollection) = "${kind.name}/${collection.id}"

/**
 * The titles and collections a limited profile may watch above its limit, over
 * the Edit Profile form so its unsaved changes stay. Each change here saves at
 * once. Back returns to the form, except while a change is being saved.
 */
@Composable
internal fun TvProfileAllowedTitlesScreen(
    state: ProfileAllowancesUiState,
    viewModel: ProfileAllowancesViewModel,
) {
    val requesters = remember { mutableMapOf<String, FocusRequester>() }
    fun row(key: String): Modifier = Modifier.focusRequester(requesters.getOrPut(key) { FocusRequester() })
    var typing by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        withFrameNanos { }
        requesters[SEARCH_KEY]?.claimFocusOrReport(target = "allowed_titles", action = "open")
    }
    BackHandler(onBack = viewModel::close)

    // A row that goes away takes the focus with it: name the row to land on when
    // its action starts, and go there once it has gone. If the action ends and the
    // row is still there, it keeps the focus.
    val current by rememberUpdatedState(state)
    var leaving by remember { mutableStateOf<Pair<String, String>?>(null) }
    fun focusNeighborWhenGone(key: String) {
        val keys = state.rowKeys()
        val index = keys.indexOf(key)
        val neighbor = keys.getOrNull(index + 1) ?: keys.getOrNull(index - 1) ?: SEARCH_KEY
        leaving = key to neighbor
    }
    LaunchedEffect(leaving) {
        val (row, neighbor) = leaving ?: return@LaunchedEffect
        val states = snapshotFlow { current }
        states.first { it.isBusy }
        val after = states.first { row !in it.rowKeys() || !it.isBusy }
        if (row !in after.rowKeys()) {
            withFrameNanos { }
            requesters[neighbor]?.claimFocusOrReport(target = "allowed_titles", action = "row_removed")
        }
        // Last, because it restarts this effect and cancels whatever is still waiting.
        leaving = null
    }

    Box(modifier = Modifier.fillMaxSize()) {
        TvAuroraBackdrop(variant = TvAuroraVariant.Profile)
        Column(modifier = Modifier.fillMaxSize().padding(top = 60.dp, start = 80.dp, end = 80.dp)) {
            Text(
                text = stringResource(CommonR.string.web_profiles_allowedTitles_heading),
                fontSize = 36.sp,
                lineHeight = 40.sp,
                fontWeight = FontWeight.SemiBold,
                color = Color.White,
            )
            Secondary(stringResource(CommonR.string.web_profiles_allowedTitles_hint), Modifier.padding(top = 4.dp))

            LazyColumn(
                modifier = Modifier.width(720.dp).weight(1f).align(Alignment.CenterHorizontally),
                contentPadding = PaddingValues(top = 20.dp, bottom = 48.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                item(key = SEARCH_KEY) {
                    TvProfileTextEntryField(
                        value = state.query,
                        placeholder = stringResource(CommonR.string.web_profiles_allowedTitles_searchLabel),
                        onClick = { typing = true },
                        modifier = row(SEARCH_KEY).fillMaxWidth(),
                    )
                    val note = when {
                        state.isSearching -> stringResource(CommonR.string.status_loading)
                        state.searchError != null -> state.searchError!!.text()
                        state.matches?.isEmpty() == true -> stringResource(CommonR.string.web_profiles_allowedTitles_noMatch)
                        else -> null
                    }
                    if (note != null) Secondary(note, Modifier.padding(top = 10.dp))
                }
                items(state.matches.orEmpty(), key = { "match/${it.id}" }) { title ->
                    // Stays focusable once allowed, so focus doesn't jump off it.
                    val allowed = state.isAllowed(title)
                    AllowanceRow(
                        name = title.title,
                        detail = allowedTitleDetail(title, throughCollection = title.id in state.throughCollection),
                        onClick = { viewModel.allow(title) },
                        modifier = row("match/${title.id}"),
                    ) {
                        Text(
                            text = stringResource(
                                if (allowed) CommonR.string.web_profiles_allowedTitles_allowed else CommonR.string.web_profiles_allowedTitles_allow,
                            ),
                            fontSize = 16.sp,
                            color = Color.White.copy(alpha = if (allowed) 0.55f else 1f),
                        )
                    }
                }

                item(key = "titles") {
                    Heading(stringResource(CommonR.string.web_profiles_allowedTitles_heading))
                    if (state.isLoading && state.titles == null) Secondary(stringResource(CommonR.string.status_loading))
                    if (state.hasNoTitles) {
                        Secondary(stringResource(CommonR.string.web_profiles_allowedTitles_none))
                    }
                    listOfNotNull(state.saveError, state.error).forEach {
                        Text(text = it.text(), fontSize = 16.sp, color = MaterialTheme.colorScheme.error)
                    }
                }
                if (state.error != null) {
                    item(key = RETRY_KEY) {
                        AllowanceRow(
                            name = stringResource(CommonR.string.common_retry),
                            onClick = {
                                focusNeighborWhenGone(RETRY_KEY)
                                viewModel.load()
                            },
                            modifier = row(RETRY_KEY),
                        )
                    }
                }
                items(state.titles.orEmpty(), key = { "title/${it.id}" }) { title ->
                    val key = "title/${title.id}"
                    val throughCollection = title.id in state.throughCollection
                    AllowanceRow(
                        name = title.title,
                        detail = allowedTitleDetail(title, throughCollection),
                        onClick = {
                            if (!throughCollection) {
                                focusNeighborWhenGone(key)
                                viewModel.removeTitle(title.id)
                            }
                        },
                        modifier = row(key),
                    ) { if (!throughCollection) RemoveIcon(title.title) }
                }
                if (state.hasMoreTitles) {
                    item(key = MORE_KEY) {
                        AllowanceRow(
                            name = stringResource(
                                if (state.isLoading) CommonR.string.status_loading else CommonR.string.web_profiles_allowedTitles_showMore,
                            ),
                            onClick = {
                                focusNeighborWhenGone(MORE_KEY)
                                viewModel.loadMoreTitles()
                            },
                            modifier = row(MORE_KEY),
                        )
                    }
                }

                if (state.personalCollections.isNotEmpty() || state.serverCollections.isNotEmpty()) {
                    item(key = "collections") { Heading(stringResource(CommonR.string.web_profiles_allowedTitles_collectionsHeading)) }
                }
                fun collectionRows(kind: AllowanceKind, collections: List<AllowedCollection>) =
                    items(collections, key = { collectionKey(kind, it) }) { collection ->
                        val key = collectionKey(kind, collection)
                        AllowanceRow(
                            name = collection.name,
                            detail = allowedCollectionDetail(kind, collection),
                            onClick = {
                                focusNeighborWhenGone(key)
                                viewModel.removeCollection(kind, collection.id)
                            },
                            modifier = row(key),
                        ) { RemoveIcon(collection.name) }
                    }
                collectionRows(AllowanceKind.PersonalCollection, state.personalCollections)
                collectionRows(AllowanceKind.ServerCollection, state.serverCollections)
            }
        }
    }

    if (typing) {
        TvTextInputDialog(
            title = stringResource(CommonR.string.web_profiles_allowedTitles_heading),
            label = stringResource(CommonR.string.web_profiles_allowedTitles_searchLabel),
            confirmLabel = stringResource(CommonR.string.common_done),
            initialValue = state.query,
            allowBlank = true,
            onConfirm = { query ->
                typing = false
                viewModel.onQueryChanged(query)
            },
            onDismiss = { typing = false },
        )
    }
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun AllowanceRow(
    name: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    detail: String? = null,
    trailing: @Composable () -> Unit = {},
) {
    val shape = RoundedCornerShape(12.dp)
    Surface(
        onClick = onClick,
        shape = ClickableSurfaceDefaults.shape(shape = shape),
        colors = ClickableSurfaceDefaults.colors(
            containerColor = Color.White.copy(alpha = 0.04f),
            contentColor = Color.White,
            focusedContainerColor = Color.White.copy(alpha = 0.14f),
            focusedContentColor = Color.White,
            pressedContainerColor = Color.White.copy(alpha = 0.18f),
            pressedContentColor = Color.White,
        ),
        scale = ClickableSurfaceDefaults.scale(focusedScale = 1.02f),
        border = ClickableSurfaceDefaults.border(
            focusedBorder = Border(border = BorderStroke(2.dp, Color.White.copy(alpha = 0.9f)), shape = shape),
        ),
        modifier = modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(text = name, fontSize = 18.sp, lineHeight = 22.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
                if (detail != null) Secondary(detail)
            }
            trailing()
        }
    }
}

@Composable
private fun RemoveIcon(name: String) {
    Icon(
        imageVector = Icons.Filled.RemoveCircleOutline,
        contentDescription = stringResourceWithNames(CommonR.string.web_profiles_allowedTitles_stopAllowing, name),
        tint = MaterialTheme.colorScheme.error,
        modifier = Modifier.size(26.dp),
    )
}

@Composable
private fun Heading(text: String) {
    Text(
        text = text,
        fontSize = 20.sp,
        lineHeight = 24.sp,
        fontWeight = FontWeight.SemiBold,
        color = Color.White,
        modifier = Modifier.padding(top = 18.dp, bottom = 6.dp),
    )
}

@Composable
private fun Secondary(text: String, modifier: Modifier = Modifier) {
    Text(text = text, fontSize = 16.sp, lineHeight = 20.sp, color = Color.White.copy(alpha = 0.55f), modifier = modifier)
}
