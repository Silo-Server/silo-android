package org.siloserver.silo.android.ui.screens.settings

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.graphics.toColorInt
import org.siloserver.silo.android.ui.components.SiloConfirmDialog
import org.siloserver.silo.android.ui.components.SiloDropdownMenu
import org.siloserver.silo.android.ui.components.SiloMenuHeader
import org.siloserver.silo.android.ui.components.SiloMenuItem
import org.siloserver.silo.android.ui.theme.SettingsDimens
import org.siloserver.silo.common.R as CommonR
import org.siloserver.silo.common.i18n.text
import org.siloserver.silo.common.player.ArabicSubtitleTypeface
import org.siloserver.silo.common.ui.settings.TheatreGlassColors
import org.siloserver.silo.common.ui.withSubtitleBrightness
import org.siloserver.silo.model.settings.LanguageOptions
import org.siloserver.silo.model.settings.SettingKeys
import org.siloserver.silo.model.settings.SubtitleAppearance
import org.siloserver.silo.model.settings.SubtitleBackgroundStylePreset
import org.siloserver.silo.model.settings.SubtitleBrightness
import org.siloserver.silo.model.settings.SubtitleDynamicRange
import org.siloserver.silo.model.settings.SubtitleFontSizePreset
import org.siloserver.silo.model.settings.SubtitlePositionPreset
import org.siloserver.silo.model.settings.pointSize

/**
 * Sticky live Subtitle preview pinned at the top of the Subtitles screen,
 * featuring `SDR | HDR | Dolby Vision` dynamic-range chips and a live luminance
 * badge matching the Theatre Glass design spec.
 */
@Composable
fun PinnedSubtitlePreview(
    appearance: SubtitleAppearance,
    brightness: Int,
    previewRange: SubtitleDynamicRange,
    onPreviewRangeChanged: (SubtitleDynamicRange) -> Unit,
    showRangeChips: Boolean,
    modifier: Modifier = Modifier,
) {
    val previewText = stringResource(CommonR.string.settings_subtitles_preview)
    val safe = appearance.sanitized()
    val fontFamily = ArabicSubtitleTypeface.previewFontFamily(LocalContext.current, safe.fontFamily, previewText)
    val fontSize = (safe.fontSize.pointSize * 0.36).sp
    val foreground = previewColor(safe.fontColor).copy(alpha = safe.textOpacity.coerceIn(1, 100) / 100f)
        .withSubtitleBrightness(brightness)
    val outline = previewColor(safe.textOutlineColor).withSubtitleBrightness(brightness)
    val showOutline = safe.textOutline || safe.backgroundStyle == SubtitleBackgroundStylePreset.Outline
    val boxed = safe.backgroundStyle == SubtitleBackgroundStylePreset.Box
    val boxColor = previewColor(safe.backgroundColor).copy(
        alpha = if (boxed) safe.backgroundOpacity.coerceIn(0, 100) / 100f else 0f,
    ).withSubtitleBrightness(brightness)
    val shadow = if (safe.backgroundStyle == SubtitleBackgroundStylePreset.Shadow) {
        Shadow(color = Color.Black, blurRadius = 6f)
    } else {
        null
    }

    val shape = RoundedCornerShape(SettingsDimens.groupRadius)
    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(shape)
            .background(TheatreGlassColors.Glass)
            .border(BorderStroke(1.dp, TheatreGlassColors.GlassBorder), shape)
            .padding(10.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(10.dp))
                .background(
                    Brush.linearGradient(
                        colors = listOf(Color(0xFF282C36), Color(0xFF12141B), Color(0xFF0A0B0F)),
                    ),
                )
                .padding(horizontal = 14.dp, vertical = 12.dp),
        ) {
            // Reserve the badge’s actual height so a wrapped preview cannot cover it.
            Box(
                modifier = Modifier
                    .align(Alignment.End)
                    .clip(RoundedCornerShape(6.dp))
                    .background(Color.Black.copy(alpha = 0.55f))
                    .border(BorderStroke(0.5.dp, Color.White.copy(alpha = 0.14f)), RoundedCornerShape(6.dp))
                    .padding(horizontal = 7.dp, vertical = 2.dp),
            ) {
                Text(
                    text = stringResource(CommonR.string.settings_subtitles_percent, brightness),
                    fontSize = 14.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = TheatreGlassColors.PrimaryText.copy(alpha = 0.85f),
                )
            }

            Box(Modifier.fillMaxWidth().padding(top = 4.dp).heightIn(min = 62.dp)) {
                Box(
                    modifier = Modifier
                        .align(
                            when (safe.position) {
                                SubtitlePositionPreset.Top -> Alignment.TopCenter
                                SubtitlePositionPreset.LowerThird -> Alignment.Center
                                SubtitlePositionPreset.Bottom -> Alignment.BottomCenter
                            },
                        )
                        .clip(RoundedCornerShape(4.dp))
                        .background(boxColor)
                        .padding(horizontal = if (boxed) 8.dp else 0.dp, vertical = if (boxed) 3.dp else 0.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    if (showOutline) {
                        listOf(-1 to -1, -1 to 1, 1 to -1, 1 to 1).forEach { (x, y) ->
                            Text(
                                text = previewText,
                                color = outline,
                                fontFamily = fontFamily,
                                fontSize = fontSize,
                                fontWeight = FontWeight.SemiBold,
                                modifier = Modifier.offset(x.dp, y.dp).clearAndSetSemantics { },
                            )
                        }
                    }
                    Text(
                        text = previewText,
                        color = foreground,
                        fontFamily = fontFamily,
                        fontSize = fontSize,
                        fontWeight = FontWeight.SemiBold,
                        style = TextStyle(shadow = shadow),
                    )
                }
            }
        }

        if (showRangeChips) {
            val rows = SubtitleBrightnessLabels.ROWS
            SettingsChoices(
                options = rows.map { stringResource(it.third) },
                selectedIndex = rows.indexOfFirst { it.first == previewRange },
                enabled = true,
                onIndexSelected = { onPreviewRangeChanged(rows[it].first) },
            )
        }
    }
}

/**
 * Subtitles → Tracks: inline Subtitle mode (`Off | Auto | Always`), Subtitle language,
 * its fallback, and Forced subtitles. Edits write at `profile` scope and clear any stale
 * `profile_device` override automatically (`gpt-4`). Choosing Always while the
 * profile has no language asks for one first.
 */
@Composable
fun SubtitleTracksSection(
    subtitleLanguage: String,
    subtitleLanguageKnown: Boolean,
    subtitleLanguageSuggestions: List<String>,
    /** Null hides the fallback, for a server without it. */
    subtitleFallbackLanguage: String?,
    subtitleMode: SubtitleMode,
    showForcedSubtitles: Boolean,
    onLanguageChanged: (String) -> Unit,
    onFallbackLanguageChanged: (String) -> Unit,
    onModeChanged: (SubtitleMode) -> Unit,
    onAlwaysOnWithLanguage: (String) -> Unit,
    onForcedSubtitlesChanged: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
) {
    val subtitleLanguageOptions = remember(subtitleLanguage, subtitleLanguageSuggestions) {
        LanguageOptions.options(
            key = SettingKeys.PLAYBACK_SUBTITLE_LANGUAGE,
            currentValue = subtitleLanguage,
            runtimeValues = subtitleLanguageSuggestions,
        )
    }
    SettingsSection(
        title = stringResource(CommonR.string.settings_subtitles_profile),
        modifier = modifier,
    ) {
        val hasNoLanguage = subtitleLanguageKnown && subtitleLanguage.isEmpty()
        var choosingLanguage by remember { mutableStateOf(false) }
        Box {
            SettingsSegmentedRow(
                label = stringResource(CommonR.string.settings_control_behavior),
                options = SubtitleMode.entries.map { stringResource(it.label) },
                selectedIndex = subtitleMode.ordinal,
                onIndexSelected = {
                    val mode = SubtitleMode.entries[it]
                    if (mode == SubtitleMode.ALWAYS && hasNoLanguage) choosingLanguage = true else onModeChanged(mode)
                },
                showDivider = false,
            )
            SubtitleLanguageMenu(
                expanded = choosingLanguage,
                onDismiss = { choosingLanguage = false },
                onChosen = onAlwaysOnWithLanguage,
                suggestions = subtitleLanguageSuggestions,
                modifier = Modifier.align(Alignment.BottomEnd),
            )
        }

        // Off uses neither language. They stay stored for when it is left.
        val languagesUsed = subtitleMode != SubtitleMode.OFF
        val languageValue = LanguageOptions.label(subtitleLanguage, SettingKeys.PLAYBACK_SUBTITLE_LANGUAGE)
        val languageLabels = subtitleLanguageOptions.map { it.second }
        SettingsIndexedDropdownRow(
            label = stringResource(CommonR.string.settings_control_language),
            value = languageValue.text(),
            options = languageLabels.map { it.text() },
            selectedIndex = languageLabels.indexOf(languageValue),
            onIndexSelected = { onLanguageChanged(subtitleLanguageOptions[it].first) },
            description = if (hasNoLanguage && subtitleMode != SubtitleMode.OFF) {
                stringResource(CommonR.string.settings_subtitles_chooseLanguageNote)
            } else {
                null
            },
            enabled = languagesUsed,
        )
        if (subtitleFallbackLanguage != null) {
            val fallbackOptions = remember(subtitleFallbackLanguage, subtitleLanguageSuggestions) {
                LanguageOptions.options(
                    key = SettingKeys.PLAYBACK_SUBTITLE_FALLBACK_LANGUAGE,
                    currentValue = subtitleFallbackLanguage,
                    runtimeValues = subtitleLanguageSuggestions,
                )
            }
            SettingsIndexedDropdownRow(
                label = stringResource(CommonR.string.settingsManifest_playback_subtitle_fallback_language_label),
                description = stringResource(CommonR.string.settingsManifest_playback_subtitle_fallback_language_description),
                value = LanguageOptions.label(subtitleFallbackLanguage, SettingKeys.PLAYBACK_SUBTITLE_FALLBACK_LANGUAGE).text(),
                options = fallbackOptions.map { it.second.text() },
                selectedIndex = fallbackOptions.indexOfFirst { it.first == subtitleFallbackLanguage },
                onIndexSelected = { onFallbackLanguageChanged(fallbackOptions[it].first) },
                // Nor does it do anything without a preferred language.
                enabled = languagesUsed && !hasNoLanguage,
            )
        }

        SettingsSwitchRow(
            label = stringResource(CommonR.string.settings_control_forced),
            checked = showForcedSubtitles,
            onCheckedChange = onForcedSubtitlesChanged,
        )
    }
}

/**
 * The list that opens when Always is chosen and there is no preferred subtitle
 * language: the Language setting's own, without None. Closing it changes nothing.
 */
@Composable
internal fun SubtitleLanguageMenu(
    expanded: Boolean,
    onDismiss: () -> Unit,
    onChosen: (String) -> Unit,
    modifier: Modifier = Modifier,
    suggestions: List<String> = emptyList(),
) {
    val languages = remember(suggestions) {
        LanguageOptions.namedOptions(SettingKeys.PLAYBACK_SUBTITLE_LANGUAGE, runtimeValues = suggestions)
    }
    Box(modifier) {
        SiloDropdownMenu(expanded = expanded, onDismissRequest = onDismiss) {
            SiloMenuHeader(title = stringResource(CommonR.string.settings_subtitles_chooseLanguageTitle))
            languages.forEach { (tag, label) ->
                SiloMenuItem(
                    label = label.text(),
                    checked = false,
                    onClick = {
                        onChosen(tag)
                        onDismiss()
                    },
                )
            }
        }
    }
}

/**
 * Subtitles → Appearance: `Use system captions` (collapses all manual controls
 * when On), inline style & swatch controls, conditional Box opacity/color,
 * conditional Outline color (`textOutline || backgroundStyle == Outline` per `gpt-16`),
 * lossless SDR/HDR/Dolby Vision brightness steppers (rev 32+), unified
 * `This device only` toggle (`gpt-5`, `gpt-13`), and `Reset subtitle style`.
 */
@Composable
fun SubtitleAppearanceControlsSection(
    appearance: SubtitleAppearance,
    brightness: SubtitleBrightness,
    subtitleMatchesDevice: Boolean,
    subtitleUsesDeviceOverride: Boolean,
    showTextOpacity: Boolean,
    showBrightness: Boolean,
    onSubtitleMatchesDeviceChanged: (Boolean) -> Unit,
    onSubtitleDeviceOverrideChanged: (Boolean) -> Unit,
    onEditAppearance: ((SubtitleAppearance) -> SubtitleAppearance) -> Unit,
    onBrightnessChanged: (SubtitleDynamicRange, Int) -> Unit,
    onPreviewRangeChanged: (SubtitleDynamicRange) -> Unit,
    onResetStyle: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var confirmingReset by rememberSaveable { mutableStateOf(false) }

    SettingsSection(
        title = stringResource(CommonR.string.settings_subtitles_appearance),
        modifier = modifier,
    ) {
        SettingsSwitchRow(
            label = stringResource(CommonR.string.settings_subtitles_useSystemCaptions),
            checked = subtitleMatchesDevice,
            onCheckedChange = onSubtitleMatchesDeviceChanged,
            showDivider = false,
        )

        if (!subtitleMatchesDevice) {
            // Font size inline pills
            SettingsSegmentedRow(
                label = stringResource(CommonR.string.settings_subtitles_fontSize),
                options = SubtitleOptionLabels.FONT_SIZES.map { stringResource(it.second) },
                selectedIndex = SubtitleOptionLabels.FONT_SIZES.indexOfFirst { it.first == appearance.fontSize }
                    .coerceAtLeast(0),
                onIndexSelected = { index ->
                    onEditAppearance { it.copy(fontSize = SubtitleOptionLabels.FONT_SIZES[index].first) }
                },
            )

            // Font family inline pills
            SettingsSegmentedRow(
                label = stringResource(CommonR.string.settings_subtitles_fontFamily),
                options = SubtitleOptionLabels.FONT_FAMILIES.map { stringResource(it.second) },
                selectedIndex = SubtitleOptionLabels.FONT_FAMILIES.indexOfFirst {
                    it.first.equals(appearance.fontFamily, ignoreCase = true)
                }.coerceAtLeast(0),
                onIndexSelected = { index ->
                    onEditAppearance { it.copy(fontFamily = SubtitleOptionLabels.FONT_FAMILIES[index].first) }
                },
            )

            // Text color inline swatches
            SettingsColorSwatchRow(
                label = stringResource(CommonR.string.settings_subtitles_fontColor),
                palette = SubtitleOptionLabels.FONT_COLORS,
                selectedHex = appearance.fontColor,
                onHexSelected = { hex -> onEditAppearance { it.copy(fontColor = hex) } },
            )

            // Text opacity (rev 14+, lossless for off-list 1..100 values)
            if (showTextOpacity) {
                val steps = SubtitleOptionLabels.percentSteps(5, appearance.textOpacity)
                SettingsIndexedDropdownRow(
                    label = stringResource(CommonR.string.settings_subtitles_textOpacity),
                    value = stringResource(CommonR.string.settings_subtitles_percent, appearance.textOpacity),
                    options = steps.map { stringResource(CommonR.string.settings_subtitles_percent, it) },
                    selectedIndex = steps.indexOf(appearance.textOpacity),
                    onIndexSelected = { idx -> onEditAppearance { it.copy(textOpacity = steps[idx]) } },
                )
            }

            // Background style inline pills (`Box | Shadow | Outline | None`, default `Box`)
            SettingsSegmentedRow(
                label = stringResource(CommonR.string.settings_subtitles_backgroundStyleShort),
                options = SubtitleOptionLabels.BACKGROUND_STYLES.map { stringResource(it.second) },
                selectedIndex = SubtitleOptionLabels.BACKGROUND_STYLES.indexOfFirst { it.first == appearance.backgroundStyle }
                    .coerceAtLeast(0),
                onIndexSelected = { index ->
                    onEditAppearance { it.copy(backgroundStyle = SubtitleOptionLabels.BACKGROUND_STYLES[index].first) }
                },
            )

            // Conditional Box opacity & color (ONLY shown when backgroundStyle == Box)
            if (appearance.backgroundStyle == SubtitleBackgroundStylePreset.Box) {
                val bgSteps = SubtitleOptionLabels.percentSteps(0, appearance.backgroundOpacity)
                SettingsIndexedDropdownRow(
                    label = stringResource(CommonR.string.settings_subtitles_opacity),
                    value = stringResource(CommonR.string.settings_subtitles_percent, appearance.backgroundOpacity),
                    options = bgSteps.map { stringResource(CommonR.string.settings_subtitles_percent, it) },
                    selectedIndex = bgSteps.indexOf(appearance.backgroundOpacity),
                    onIndexSelected = { idx -> onEditAppearance { it.copy(backgroundOpacity = bgSteps[idx]) } },
                )
                SettingsColorSwatchRow(
                    label = stringResource(CommonR.string.settings_subtitles_backgroundColorShort),
                    palette = SubtitleOptionLabels.DARK_COLORS,
                    selectedHex = appearance.backgroundColor,
                    onHexSelected = { hex -> onEditAppearance { it.copy(backgroundColor = hex) } },
                )
            }

            // Text outline toggle + conditional Outline color (`textOutline || backgroundStyle == Outline`, gpt-16)
            SettingsSwitchRow(
                label = stringResource(CommonR.string.settings_subtitles_textOutline),
                checked = appearance.textOutline,
                onCheckedChange = { outline -> onEditAppearance { it.copy(textOutline = outline) } },
            )
            if (appearance.textOutline || appearance.backgroundStyle == SubtitleBackgroundStylePreset.Outline) {
                SettingsColorSwatchRow(
                    label = stringResource(CommonR.string.settings_subtitles_outlineColor),
                    palette = SubtitleOptionLabels.DARK_COLORS,
                    selectedHex = appearance.textOutlineColor,
                    onHexSelected = { hex -> onEditAppearance { it.copy(textOutlineColor = hex) } },
                )
            }

            // Position inline pills (`Bottom | Lower Third | Top`)
            SettingsSegmentedRow(
                label = stringResource(CommonR.string.settings_subtitles_position),
                options = SubtitleOptionLabels.POSITIONS.map { stringResource(it.second) },
                selectedIndex = SubtitleOptionLabels.POSITIONS.indexOfFirst { it.first == appearance.position }
                    .coerceAtLeast(0),
                onIndexSelected = { index ->
                    onEditAppearance { it.copy(position = SubtitleOptionLabels.POSITIONS[index].first) }
                },
            )

            // SDR / HDR / Dolby Vision brightness steppers (rev 32+)
            if (showBrightness) {
                SubtitleBrightnessLabels.ROWS.forEach { (range, labelRes, _) ->
                    SettingsBrightnessStepperRow(
                        label = stringResource(labelRes),
                        percent = brightness.forRange(range),
                        onPercentChanged = { percent ->
                            onPreviewRangeChanged(range)
                            onBrightnessChanged(range, percent)
                        },
                    )
                }
            }

            // Reset subtitle style (resets both appearance & brightness)
            SettingsDestructiveRow(
                label = stringResource(CommonR.string.settings_subtitles_resetStyle),
                onClick = { confirmingReset = true },
            )
        }
        SettingsSwitchRow(
            label = stringResource(CommonR.string.settings_subtitles_thisDeviceOnly),
            description = stringResource(
                if (subtitleUsesDeviceOverride) {
                    CommonR.string.settings_subtitles_thisDeviceOnlyOnCaption
                } else {
                    CommonR.string.settings_subtitles_thisDeviceOnlyOffCaption
                },
            ),
            checked = subtitleUsesDeviceOverride,
            onCheckedChange = onSubtitleDeviceOverrideChanged,
        )
    }

    if (confirmingReset) {
        SiloConfirmDialog(
            title = stringResource(CommonR.string.settings_subtitles_resetStyleTitle),
            body = stringResource(CommonR.string.settings_subtitles_resetStyleMessage),
            confirmLabel = stringResource(CommonR.string.settings_subtitles_resetConfirm),
            onConfirm = {
                confirmingReset = false
                onResetStyle()
            },
            onDismiss = { confirmingReset = false },
        )
    }
}

internal object SubtitleBrightnessLabels {
    val ROWS = listOf(
        Triple(
            SubtitleDynamicRange.Sdr,
            CommonR.string.settings_subtitles_brightnessSdr,
            CommonR.string.settings_subtitles_previewSdr,
        ),
        Triple(
            SubtitleDynamicRange.Hdr,
            CommonR.string.settings_subtitles_brightnessHdr,
            CommonR.string.settings_subtitles_previewHdr,
        ),
        Triple(
            SubtitleDynamicRange.DolbyVision,
            CommonR.string.settings_subtitles_brightnessDolbyVision,
            CommonR.string.settings_subtitles_previewDolbyVision,
        ),
    )
}

private fun previewColor(hex: String): Color =
    runCatching { Color(("#" + hex.removePrefix("#")).toColorInt()) }.getOrDefault(Color.White)

internal object SubtitleOptionLabels {
    val FONT_SIZES = listOf(
        SubtitleFontSizePreset.Small to CommonR.string.settings_subtitles_size_small,
        SubtitleFontSizePreset.Medium to CommonR.string.settings_subtitles_size_medium,
        SubtitleFontSizePreset.Large to CommonR.string.settings_subtitles_size_large,
        SubtitleFontSizePreset.XLarge to CommonR.string.settings_subtitles_size_xLarge,
        SubtitleFontSizePreset.XXLarge to CommonR.string.settings_subtitles_size_xxLarge,
    )

    val FONT_FAMILIES = listOf(
        SubtitleAppearance.SANS_SERIF to CommonR.string.settings_subtitles_font_sansSerif,
        SubtitleAppearance.SERIF to CommonR.string.settings_subtitles_font_serif,
        SubtitleAppearance.MONOSPACE to CommonR.string.settings_subtitles_font_monospace,
    )

    val FONT_COLORS = listOf(
        "#ffffff" to CommonR.string.settings_subtitles_color_white,
        "#facc15" to CommonR.string.settings_subtitles_color_yellow,
        "#22c55e" to CommonR.string.settings_subtitles_color_green,
        "#06b6d4" to CommonR.string.settings_subtitles_color_cyan,
        "#d946ef" to CommonR.string.settings_subtitles_color_magenta,
        "#ef4444" to CommonR.string.settings_subtitles_color_red,
        "#3b82f6" to CommonR.string.settings_subtitles_color_blue,
        "#9ca3af" to CommonR.string.settings_subtitles_color_gray,
        "#000000" to CommonR.string.settings_subtitles_color_black,
    )

    val DARK_COLORS = listOf(
        "#000000" to CommonR.string.settings_subtitles_color_black,
        "#374151" to CommonR.string.settings_subtitles_color_darkGray,
        "#1e3a5f" to CommonR.string.settings_subtitles_color_navy,
        "#7f1d1d" to CommonR.string.settings_subtitles_color_darkRed,
        "#14532d" to CommonR.string.settings_subtitles_color_darkGreen,
    )

    val BACKGROUND_STYLES = listOf(
        SubtitleBackgroundStylePreset.Box to CommonR.string.settings_subtitles_style_box,
        SubtitleBackgroundStylePreset.Shadow to CommonR.string.settings_subtitles_style_dropShadow,
        SubtitleBackgroundStylePreset.Outline to CommonR.string.settings_subtitles_style_outline,
        SubtitleBackgroundStylePreset.None to CommonR.string.settings_subtitles_style_none,
    )

    val POSITIONS = listOf(
        SubtitlePositionPreset.Bottom to CommonR.string.settings_subtitles_position_bottom,
        SubtitlePositionPreset.LowerThird to CommonR.string.settings_subtitles_position_lowerThird,
        SubtitlePositionPreset.Top to CommonR.string.settings_subtitles_position_top,
    )

    fun percentSteps(from: Int, current: Int): List<Int> = ((from..100 step 5) + current).toSortedSet().toList()
}
