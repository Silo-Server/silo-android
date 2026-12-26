package org.siloserver.silo.tv.ui.screens.settings

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyGridScope
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AddCircle
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Collections
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.tv.material3.ClickableSurfaceDefaults
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.Icon
import androidx.tv.material3.LocalContentColor
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Surface
import androidx.tv.material3.Text
import org.koin.compose.koinInject
import org.siloserver.silo.common.R as CommonR
import org.siloserver.silo.common.i18n.LocaleFormat
import org.siloserver.silo.common.i18n.UiText
import org.siloserver.silo.common.i18n.stringResourceWithNames
import org.siloserver.silo.common.i18n.text
import org.siloserver.silo.common.ui.components.ThumbhashImage
import org.siloserver.silo.common.ui.settings.name
import org.siloserver.silo.common.ui.settings.recipeEntries
import org.siloserver.silo.common.ui.settings.summary
import org.siloserver.silo.model.personal.UserLibrary
import org.siloserver.silo.model.section.NewRow
import org.siloserver.silo.model.section.ProfileSectionSetting
import org.siloserver.silo.model.section.RecipeDefinition
import org.siloserver.silo.model.section.RowCollection
import org.siloserver.silo.repository.RowSource
import org.siloserver.silo.repository.RowSources
import org.siloserver.silo.tv.ui.focus.TvContentInitialFocusMaxAttempts
import org.siloserver.silo.tv.ui.focus.requestFocusUntilObserved
import org.siloserver.silo.tv.ui.theme.FocusedContainer
import org.siloserver.silo.tv.ui.theme.FocusedContent

private enum class AddRowTab(val title: Int) {
    Rows(CommonR.string.home_addRow_sectionRows),
    Own(CommonR.string.home_addRow_sectionYourCollections),
    Server(CommonR.string.home_addRow_sectionServerCollections),
}

/**
 * Add Row on TV: choosing a card adds it at once under its own name, with the
 * recipe's usual options. The picker stays open for the next one.
 */
@Composable
internal fun TvAddRowPicker(
    pageName: String,
    rows: List<ProfileSectionSetting>,
    /** The libraries whose collections can be added. */
    libraries: List<UserLibrary>,
    error: UiText?,
    onAdd: (NewRow) -> Unit,
    onDismiss: () -> Unit,
    sources: RowSources = koinInject(),
) {
    var recipes by remember { mutableStateOf(RowSource<RecipeDefinition>()) }
    var recipesTry by remember { mutableIntStateOf(0) }
    LaunchedEffect(recipesTry) {
        recipes = recipes.copy(isLoading = true)
        recipes = sources.recipes()
    }
    var collections by remember { mutableStateOf(RowSource<RowCollection>()) }
    var collectionsTry by remember { mutableIntStateOf(0) }
    LaunchedEffect(libraries, collectionsTry) {
        collections = collections.copy(isLoading = true)
        collections = sources.collections(libraries)
    }
    var tab by remember { mutableStateOf(AddRowTab.Rows) }

    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        BackHandler(onBack = onDismiss)
        val firstTab = remember { FocusRequester() }
        var hasFocus by remember { mutableStateOf(false) }
        LaunchedEffect(Unit) {
            requestFocusUntilObserved(
                maxAttempts = TvContentInitialFocusMaxAttempts,
                awaitAttempt = { withFrameNanos { } },
                requestFocus = firstTab::requestFocus,
                isFocused = { hasFocus },
            )
        }
        Column(
            Modifier.fillMaxSize().background(SettingsBackground).padding(horizontal = 48.dp, vertical = 24.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    stringResource(CommonR.string.home_customize_addRow),
                    Modifier.weight(1f),
                    style = MaterialTheme.typography.displaySmall.copy(fontSize = 24.sp, lineHeight = 28.sp),
                    fontWeight = FontWeight.SemiBold,
                    color = Color.White,
                )
                HomeSectionsControlButton(label = stringResource(CommonR.string.common_done), onClick = onDismiss)
            }
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                AddRowTab.entries.forEach { entry ->
                    AddRowTabButton(
                        label = stringResource(entry.title),
                        active = entry == tab,
                        modifier = if (entry == AddRowTab.Rows) {
                            Modifier.focusRequester(firstTab).onFocusChanged { hasFocus = it.isFocused }
                        } else {
                            Modifier
                        },
                    ) { tab = entry }
                }
            }
            if (error != null) Text(error.text(), fontSize = 14.sp, color = MaterialTheme.colorScheme.error)
            val onPage = stringResourceWithNames(CommonR.string.home_addRow_onPageBadge, pageName)
            fun badge(row: NewRow) = onPage.takeIf { rows.any { !it.hidden && row.matches(it) } }
            when (tab) {
                AddRowTab.Rows -> RecipeCards(recipes, ::badge, { recipesTry++ }, onAdd)
                AddRowTab.Own, AddRowTab.Server -> CollectionCards(
                    collections.copy(items = collections.items.filter { (it.libraryName == null) == (tab == AddRowTab.Own) }),
                    ::badge, { collectionsTry++ }, onAdd,
                )
            }
        }
    }
}

@Composable
private fun RecipeCards(
    recipes: RowSource<RecipeDefinition>,
    badge: (NewRow) -> String?,
    retry: () -> Unit,
    onAdd: (NewRow) -> Unit,
) {
    val groups = recipeEntries(recipes.items).groupBy { it.group }
    CardGrid(recipes, retry, emptyText = CommonR.string.rowPage_empty) {
        for ((group, entries) in groups) {
            item(key = group.name, span = { GridItemSpan(maxLineSpan) }) {
                Text(
                    stringResource(group.title), Modifier.padding(top = 6.dp), fontSize = 16.sp,
                    fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            items(entries.flatMap { entry -> entry.recipe.presets.map { entry to it } }, key = { (_, preset) -> preset.key }) { (entry, preset) ->
                val row = NewRow(entry.recipe.type, preset.name(), preset.defaultParams)
                AddRowCard(preset.name(), preset.summary(), badge(row), { onAdd(row) }) {
                    Icon(entry.icon, contentDescription = null, Modifier.size(26.dp))
                }
            }
        }
    }
}

@Composable
private fun CollectionCards(
    collections: RowSource<RowCollection>,
    badge: (NewRow) -> String?,
    retry: () -> Unit,
    onAdd: (NewRow) -> Unit,
) {
    CardGrid(collections, retry, emptyText = CommonR.string.home_addRow_noCollectionsTitle) {
        items(collections.items, key = { it.reference.toString() }) { collection ->
            val row = NewRow.of(collection)
            val count = collection.itemCount?.takeIf { it > 0 }?.let {
                pluralStringResource(CommonR.plurals.collections_itemCount, it, it, LocaleFormat.groupedCount(it))
            }
            AddRowCard(collection.title, listOfNotNull(collection.libraryName, count).joinToString(" · "), badge(row), { onAdd(row) }) {
                if (collection.posterUrl.isNullOrBlank()) {
                    Icon(Icons.Filled.Collections, contentDescription = null, Modifier.size(22.dp))
                } else {
                    ThumbhashImage(collection.posterUrl, collection.posterThumbhash, contentDescription = null, decodeSizePx = 160)
                }
            }
        }
    }
}

/** The cards, with what loading left to say above them. */
@Composable
private fun CardGrid(source: RowSource<*>, retry: () -> Unit, emptyText: Int, cards: LazyGridScope.() -> Unit) {
    val error = source.error
    LazyVerticalGrid(
        columns = GridCells.Fixed(3),
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = 6.dp, end = 6.dp, top = 4.dp, bottom = 24.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        if (error != null || source.items.isEmpty()) {
            item(key = "status", span = { GridItemSpan(maxLineSpan) }) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                    val message = when {
                        source.isLoading -> stringResource(CommonR.string.common_loading)
                        error != null -> error.text()
                        else -> stringResource(emptyText)
                    }
                    Text(message, fontSize = 16.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    if (error != null && !source.isLoading) {
                        HomeSectionsControlButton(label = stringResource(CommonR.string.common_retry), onClick = retry)
                    }
                }
            }
        }
        cards()
    }
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun AddRowTabButton(label: String, active: Boolean, modifier: Modifier, onClick: () -> Unit) {
    Surface(
        onClick = onClick,
        modifier = modifier.semantics { selected = active },
        shape = ClickableSurfaceDefaults.shape(RoundedCornerShape(50)),
        colors = ClickableSurfaceDefaults.colors(
            containerColor = Color.White.copy(alpha = if (active) 0.18f else 0.05f),
            contentColor = Color.White,
            focusedContainerColor = FocusedContainer,
            focusedContentColor = FocusedContent,
        ),
        scale = ClickableSurfaceDefaults.scale(focusedScale = 1.04f),
    ) {
        Text(label, Modifier.padding(horizontal = 18.dp, vertical = 9.dp), fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
    }
}

/** [addedLabel] is set once the page shows this row. The card keeps focus and does nothing then. */
@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun AddRowCard(title: String, subtitle: String, addedLabel: String?, onAdd: () -> Unit, art: @Composable () -> Unit) {
    Surface(
        onClick = { if (addedLabel == null) onAdd() },
        modifier = Modifier.fillMaxWidth().height(82.dp),
        shape = ClickableSurfaceDefaults.shape(RoundedCornerShape(10.dp)),
        colors = ClickableSurfaceDefaults.colors(
            containerColor = Color.White.copy(alpha = 0.07f),
            contentColor = Color.White,
            focusedContainerColor = FocusedContainer,
            focusedContentColor = FocusedContent,
        ),
        scale = ClickableSurfaceDefaults.scale(focusedScale = 1.03f),
    ) {
        Row(
            Modifier.fillMaxSize().padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Box(
                Modifier.size(42.dp, 60.dp).clip(RoundedCornerShape(6.dp)).background(LocalContentColor.current.copy(alpha = 0.10f)),
                contentAlignment = Alignment.Center,
            ) { art() }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(title, fontSize = 15.sp, lineHeight = 18.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (subtitle.isNotEmpty()) {
                    Text(
                        subtitle, fontSize = 13.sp, lineHeight = 16.sp, maxLines = 2, overflow = TextOverflow.Ellipsis,
                        color = LocalContentColor.current.copy(alpha = 0.72f),
                    )
                }
            }
            Icon(
                if (addedLabel != null) Icons.Filled.CheckCircle else Icons.Filled.AddCircle,
                contentDescription = addedLabel ?: stringResource(CommonR.string.profiles_add),
                modifier = Modifier.size(22.dp),
            )
        }
    }
}
