package org.siloserver.silo.tv.ui.screens.player

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupProperties
import androidx.tv.material3.Border
import androidx.tv.material3.ClickableSurfaceDefaults
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.Glow
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Surface
import androidx.tv.material3.Text
import org.siloserver.silo.common.R as CommonR
import org.siloserver.silo.common.i18n.LocaleFormat
import org.siloserver.silo.common.i18n.displayUppercase
import org.siloserver.silo.common.ui.LanguageNames
import org.siloserver.silo.playback.canonicalSubtitleLanguage
import org.siloserver.silo.tv.ui.components.TvDialogOption
import org.siloserver.silo.tv.ui.components.TvOptionDialog
import org.siloserver.silo.model.subtitles.SubtitleResult
import org.siloserver.silo.tv.ui.components.rememberTvDialogInitialFocus
import org.siloserver.silo.tv.ui.theme.DarkBackground
import org.siloserver.silo.tv.ui.theme.FocusedContainer
import org.siloserver.silo.tv.ui.theme.FocusedContent
import org.siloserver.silo.tv.ui.theme.inLayout

/**
 * Whether a track's language is the one a picker code names, whatever the
 * code's length or region ("bul" and "bg", "por" and "pt-BR"). A missing
 * source language never matches.
 */
internal fun tvIsSameLanguage(source: String?, target: String): Boolean {
    val language = canonicalSubtitleLanguage(source) ?: return false
    return language == canonicalSubtitleLanguage(target)
}

/** Wide enough for the AI dialog's language row to show "Spanish (Latin America)". */
internal val TvLanguageDialogWidth = 440.dp

/**
 * The language row of the search and AI dialogs. Left and Right step through
 * [choices]; Select opens them as a list, since the one wanted can be dozens
 * of steps away.
 */
@Composable
internal fun TvLanguageCyclerRow(
    title: String,
    choices: List<LanguageNames.Choice>,
    selectedCode: String,
    onSelect: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    var listOpen by remember { mutableStateOf(false) }
    val position = choices.indexOfFirst { it.code == selectedCode }.coerceAtLeast(0)
    fun step(by: Int) = onSelect(choices[(position + by + choices.size) % choices.size].code)

    // One child of the dialog's spaced column, open list or not.
    Box {
        TvDialogCyclerRow(
            title = title,
            value = choices[position].name,
            onPrevious = { step(-1) },
            onNext = { step(1) },
            onClick = { listOpen = true },
            modifier = modifier,
        )
        if (listOpen) {
            TvOptionDialog(
                title = title,
                options = choices.mapIndexed { index, choice ->
                    TvDialogOption(
                        key = choice.code,
                        title = choice.name,
                        subtitle = choice.hint?.let { stringResource(it.label) },
                        selected = index == position,
                        onClick = {
                            onSelect(choice.code)
                            listOpen = false
                        },
                    )
                },
                onDismiss = { listOpen = false },
            )
        }
    }
}

/**
 * Score bucket colors — web/mobile parity (SubtitleScoreBadge): >=70 green
 * (#22c55e), >=40 amber (#eab308), else red (#ef4444). [SubtitleResult.score]
 * is a 0–100 Double on the wire; we bucket on the rounded-down value.
 */
internal fun subtitleScoreColor(score: Double): Color = when {
    score >= 70 -> Color(0xFF22C55E)
    score >= 40 -> Color(0xFFEAB308)
    else -> Color(0xFFEF4444)
}

internal fun subtitleProviderAbbreviation(provider: String): String =
    when (provider.lowercase()) {
        "opensubtitles" -> "OS"
        "subdl" -> "SDL"
        "subsource" -> "SS"
        else -> provider.take(3).uppercase()
    }

/**
 * Provider badge colors — web/mobile parity (SubtitleSearchModal.tsx
 * providerInfo / SubtitleSearchSheet ProviderBadges): opensubtitles #EAB308,
 * subdl #3B82F6, subsource #EF4444.
 */
internal fun subtitleProviderColor(provider: String): Color =
    when (provider.lowercase()) {
        "opensubtitles" -> Color(0xFFEAB308)
        "subdl" -> Color(0xFF3B82F6)
        "subsource" -> Color(0xFFEF4444)
        else -> Color.White.copy(alpha = 0.40f)
    }

/**
 * D-pad subtitle provider-search dialog. Panel + row idiom mirrors
 * TvOptionDialog (Popup, dark panel, ClickableSurface rows). Flow: cycle
 * language ← →, Select on "Search", focus a result row, Select to download
 * (inline spinner), then the VM refreshes + auto-selects the track and bumps
 * `completedNonce` — observed here to self-dismiss.
 */
@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
fun TvSubtitleSearchDialog(
    state: SubtitleSearchUiState,
    preferredLanguage: String?,
    onLanguageChanged: (String) -> Unit,
    onSearch: () -> Unit,
    onDownload: (SubtitleResult) -> Unit,
    onDismiss: () -> Unit,
) {
    val languageRowFocus = remember { FocusRequester() }
    val initialNonce = remember { state.completedNonce }

    // Result ids are provider-scoped (the LazyColumn key is "provider:id"), so two
    // providers can return the same id. The VM's downloadingResultId carries only
    // the id, which would light the spinner on every same-id row. Track the full
    // provider+id key of the row the user actually triggered to scope the spinner.
    var downloadingKey by remember { mutableStateOf<String?>(null) }

    // Clear the local key once the VM reports the download settled (done/failed).
    LaunchedEffect(state.downloadingResultId) {
        if (state.downloadingResultId == null) downloadingKey = null
    }

    // Download finished → track merged + auto-selected by the VM → close.
    LaunchedEffect(state.completedNonce) {
        if (state.completedNonce != initialNonce) onDismiss()
    }

    Popup(
        alignment = Alignment.Center,
        onDismissRequest = onDismiss,
        properties = PopupProperties(
            focusable = true,
            dismissOnBackPress = true,
            dismissOnClickOutside = true,
            // The language list opens over this window and measures itself
            // against it: with this off the window has no edges.
            clippingEnabled = true,
        ),
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(start = 36.dp, top = 50.dp, end = 36.dp, bottom = 42.dp),
            contentAlignment = Alignment.Center,
        ) {
            val panelShape = RoundedCornerShape(14.dp)
            Column(
                modifier = Modifier
                    .width(TvLanguageDialogWidth)
                    .background(color = DarkBackground.copy(alpha = 0.68f), shape = panelShape)
                    .border(0.6.dp, Color.White.copy(alpha = 0.20f), panelShape)
                    .padding(horizontal = 14.dp, vertical = 14.dp)
                    .then(rememberTvDialogInitialFocus(languageRowFocus)),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    text = stringResource(CommonR.string.subtitleSearch_title).displayUppercase(),
                    style = MaterialTheme.typography.labelMedium.copy(
                        fontSize = 16.sp,
                        letterSpacing = 1.1.sp,
                        fontWeight = FontWeight.Bold,
                    ),
                    color = Color.White.copy(alpha = 0.58f),
                    modifier = Modifier.padding(horizontal = 8.dp),
                )

                val interfaceLocale = LocaleFormat.interfaceLocale()
                TvLanguageCyclerRow(
                    title = stringResource(CommonR.string.subtitleSearch_languageHeader),
                    choices = remember(preferredLanguage, interfaceLocale) {
                        LanguageNames.searchChoices(preferredLanguage)
                    },
                    selectedCode = state.language,
                    onSelect = onLanguageChanged,
                    modifier = Modifier.focusRequester(languageRowFocus),
                )

                TvDialogActionRow(
                    title = stringResource(
                        if (state.isSearching) {
                            CommonR.string.subtitleSearch_inProgress
                        } else {
                            CommonR.string.subtitleSearch_search
                        },
                    ),
                    enabled = !state.isSearching && state.downloadingResultId == null,
                    onClick = onSearch,
                )

                state.error?.let { error ->
                    Text(
                        text = tvPlayerMessageText(error),
                        style = MaterialTheme.typography.bodySmall,
                        color = Color(0xFFEF4444),
                        modifier = Modifier.padding(horizontal = 8.dp),
                    )
                }

                // Provider warnings (e.g. a provider was skipped/unconfigured)
                // surfaced from the search response — mirrors the phone sheet.
                state.warnings.forEach { warning ->
                    Text(
                        text = warning,
                        style = MaterialTheme.typography.bodySmall,
                        color = Color(0xFFFBBF24),
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
                    )
                }

                if (state.hasSearched && !state.isSearching &&
                    state.results.isEmpty() && state.error == null
                ) {
                    Text(
                        text = stringResource(CommonR.string.subtitleSearch_emptyResults),
                        style = MaterialTheme.typography.bodyMedium,
                        color = Color.White.copy(alpha = 0.56f),
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 6.dp),
                    )
                }

                if (state.results.isNotEmpty()) {
                    LazyColumn(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 320.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        items(
                            state.results,
                            key = { "${it.provider}:${it.id}" },
                        ) { result ->
                            TvSubtitleResultRow(
                                result = result,
                                isDownloading = state.downloadingResultId != null &&
                                    downloadingKey == "${result.provider}:${result.id}",
                                enabled = state.downloadingResultId == null,
                                onClick = {
                                    downloadingKey = "${result.provider}:${result.id}"
                                    onDownload(result)
                                },
                            )
                        }
                    }
                }
            }
        }
    }
}

/**
 * One provider search hit: score badge (bucket-colored), release name, and a
 * meta line with provider abbreviation badge, optional HI marker, and
 * download count. OK downloads; an inline spinner replaces the chevron slot
 * while this row's download is in flight.
 */
@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun TvSubtitleResultRow(
    result: SubtitleResult,
    isDownloading: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    val interactionSource = remember { MutableInteractionSource() }
    val isFocused by interactionSource.collectIsFocusedAsState()
    val shape = RoundedCornerShape(16.dp)

    Surface(
        onClick = { if (enabled) onClick() },
        interactionSource = interactionSource,
        shape = ClickableSurfaceDefaults.shape(shape = shape),
        colors = ClickableSurfaceDefaults.colors(
            containerColor = Color.White.copy(alpha = 0.04f),
            contentColor = Color.White,
            focusedContainerColor = FocusedContainer,
            focusedContentColor = FocusedContent,
            pressedContainerColor = FocusedContainer,
            pressedContentColor = FocusedContent,
            disabledContainerColor = Color.White.copy(alpha = 0.03f),
            disabledContentColor = Color.White.copy(alpha = 0.38f),
        ),
        scale = ClickableSurfaceDefaults.scale(focusedScale = 1.02f),
        border = ClickableSurfaceDefaults.border(
            focusedBorder = Border(
                border = BorderStroke(2.dp, DarkBackground.copy(alpha = 0.82f)),
                shape = shape,
            ),
        ),
        glow = ClickableSurfaceDefaults.glow(
            focusedGlow = Glow(
                elevationColor = Color.White.copy(alpha = 0.18f),
                elevation = 16.dp,
            ),
        ),
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 56.dp)
            .then(
                if (isFocused) {
                    Modifier.border(2.dp, Color.White.copy(alpha = 0.98f), shape)
                } else {
                    Modifier
                },
            ),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 10.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            // Score badge — bucket color, white score text.
            Box(
                modifier = Modifier
                    .background(subtitleScoreColor(result.score), RoundedCornerShape(8.dp))
                    .padding(horizontal = 8.dp, vertical = 4.dp),
            ) {
                Text(
                    text = result.score.toInt().toString(),
                    style = MaterialTheme.typography.labelMedium.copy(
                        fontSize = 16.sp,
                        fontWeight = FontWeight.Bold,
                    ),
                    color = Color.White,
                )
            }
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(3.dp),
            ) {
                Text(
                    text = result.releaseName.ifBlank { stringResource(CommonR.string.subtitleSearch_unnamedRelease) },
                    style = MaterialTheme.typography.titleMedium.copy(
                        fontSize = 16.sp,
                        lineHeight = 19.sp,
                        fontWeight = FontWeight.SemiBold,
                    ),
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    color = if (isFocused) FocusedContent else Color.White,
                )
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Box(
                        modifier = Modifier
                            .background(
                                subtitleProviderColor(result.provider),
                                RoundedCornerShape(6.dp),
                            )
                            .padding(horizontal = 6.dp, vertical = 2.dp),
                    ) {
                        Text(
                            text = subtitleProviderAbbreviation(result.provider),
                            style = MaterialTheme.typography.labelSmall.copy(
                                fontWeight = FontWeight.Bold,
                            ),
                            color = Color.White,
                        )
                    }
                    if (result.hearingImpaired) {
                        Text(
                            text = stringResource(CommonR.string.subtitleSearch_hearingImpaired),
                            style = MaterialTheme.typography.labelSmall.copy(
                                fontWeight = FontWeight.Bold,
                            ),
                            color = if (isFocused) {
                                FocusedContent.copy(alpha = 0.70f)
                            } else {
                                Color.White.copy(alpha = 0.66f)
                            },
                        )
                    }
                    Text(
                        text = pluralStringResource(
                            CommonR.plurals.subtitleSearch_downloadCount,
                            result.downloads,
                            result.downloads,
                            LocaleFormat.integer(result.downloads),
                        ) + " · " + (
                            LanguageNames.displayName(result.language)
                                ?: stringResource(CommonR.string.detail_unknown)
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = if (isFocused) {
                            FocusedContent.copy(alpha = 0.70f)
                        } else {
                            Color.White.copy(alpha = 0.56f)
                        },
                    )
                }
            }
            if (isDownloading) {
                CircularProgressIndicator(
                    color = if (isFocused) FocusedContent else Color.White,
                    strokeWidth = 2.dp,
                    modifier = Modifier.size(20.dp),
                )
            }
        }
    }
}

/**
 * Focusable "Title        ‹ Value ›" row — left/right cycles the value while
 * the row holds focus, Select also advances. Shared by the search dialog's
 * language picker and the AI dialog's mode/source/target pickers.
 */
@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
internal fun TvDialogCyclerRow(
    title: String,
    value: String,
    onPrevious: () -> Unit,
    onNext: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    onClick: () -> Unit = onNext,
) {
    val interactionSource = remember { MutableInteractionSource() }
    val isFocused by interactionSource.collectIsFocusedAsState()
    val shape = RoundedCornerShape(16.dp)
    val layoutDirection = LocalLayoutDirection.current

    Surface(
        onClick = { if (enabled) onClick() },
        interactionSource = interactionSource,
        shape = ClickableSurfaceDefaults.shape(shape = shape),
        colors = ClickableSurfaceDefaults.colors(
            containerColor = Color.White.copy(alpha = 0.04f),
            contentColor = if (enabled) Color.White else Color.White.copy(alpha = 0.42f),
            focusedContainerColor = FocusedContainer,
            focusedContentColor = FocusedContent,
            pressedContainerColor = FocusedContainer,
            pressedContentColor = FocusedContent,
            disabledContainerColor = Color.White.copy(alpha = 0.03f),
            disabledContentColor = Color.White.copy(alpha = 0.38f),
        ),
        scale = ClickableSurfaceDefaults.scale(focusedScale = 1.025f),
        border = ClickableSurfaceDefaults.border(
            focusedBorder = Border(
                border = BorderStroke(2.dp, DarkBackground.copy(alpha = 0.82f)),
                shape = shape,
            ),
        ),
        glow = ClickableSurfaceDefaults.glow(
            focusedGlow = Glow(
                elevationColor = Color.White.copy(alpha = 0.18f),
                elevation = 16.dp,
            ),
        ),
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = 52.dp)
            .onPreviewKeyEvent { ev ->
                if (!enabled || ev.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                when (ev.key.inLayout(layoutDirection)) {
                    Key.DirectionLeft -> { onPrevious(); true }
                    Key.DirectionRight -> { onNext(); true }
                    else -> false
                }
            }
            .then(
                if (isFocused) {
                    Modifier.border(2.dp, Color.White.copy(alpha = 0.98f), shape)
                } else {
                    Modifier
                },
            ),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleMedium.copy(
                    fontSize = 17.sp,
                    fontWeight = FontWeight.SemiBold,
                ),
                maxLines = 1,
                color = if (isFocused) FocusedContent else Color.White,
            )
            // One line: a long value (an audio track like "German AAC Stereo
            // (Deutsch)") must not grow the row and push the dialog's other
            // rows out of D-pad reach. Only the value truncates; both chevrons
            // stay visible as the cue that Left/Right cycle it.
            val valueStyle = MaterialTheme.typography.titleMedium.copy(fontSize = 16.sp)
            val valueColor = if (isFocused) FocusedContent else Color.White.copy(alpha = 0.80f)
            Row(
                modifier = Modifier.weight(1f),
                horizontalArrangement = Arrangement.End,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(text = "‹  ", style = valueStyle, color = valueColor, maxLines = 1)
                Text(
                    text = value,
                    style = valueStyle,
                    color = valueColor,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                Text(text = "  ›", style = valueStyle, color = valueColor, maxLines = 1)
            }
        }
    }
}

/** Centered full-width action row (Search / Start / Cancel) — TvOptionDialog row idiom. */
@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
internal fun TvDialogActionRow(
    title: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    val interactionSource = remember { MutableInteractionSource() }
    val isFocused by interactionSource.collectIsFocusedAsState()
    val shape = RoundedCornerShape(16.dp)

    Surface(
        onClick = { if (enabled) onClick() },
        interactionSource = interactionSource,
        shape = ClickableSurfaceDefaults.shape(shape = shape),
        colors = ClickableSurfaceDefaults.colors(
            containerColor = Color.White.copy(alpha = 0.08f),
            contentColor = if (enabled) Color.White else Color.White.copy(alpha = 0.42f),
            focusedContainerColor = FocusedContainer,
            focusedContentColor = FocusedContent,
            pressedContainerColor = FocusedContainer,
            pressedContentColor = FocusedContent,
            disabledContainerColor = Color.White.copy(alpha = 0.03f),
            disabledContentColor = Color.White.copy(alpha = 0.38f),
        ),
        scale = ClickableSurfaceDefaults.scale(focusedScale = 1.025f),
        border = ClickableSurfaceDefaults.border(
            focusedBorder = Border(
                border = BorderStroke(2.dp, DarkBackground.copy(alpha = 0.82f)),
                shape = shape,
            ),
        ),
        glow = ClickableSurfaceDefaults.glow(
            focusedGlow = Glow(
                elevationColor = Color.White.copy(alpha = 0.18f),
                elevation = 16.dp,
            ),
        ),
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = 52.dp)
            .then(
                if (isFocused) {
                    Modifier.border(2.dp, Color.White.copy(alpha = 0.98f), shape)
                } else {
                    Modifier
                },
            ),
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 14.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleMedium.copy(
                    fontSize = 18.sp,
                    fontWeight = FontWeight.SemiBold,
                ),
                color = if (isFocused) FocusedContent else Color.White,
            )
        }
    }
}
