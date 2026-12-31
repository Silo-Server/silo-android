package org.siloserver.silo.android.ui.screens.detail

import androidx.compose.material.icons.outlined.ClosedCaption
import androidx.compose.material.icons.automirrored.outlined.VolumeUp
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.UnfoldMore
import androidx.compose.ui.semantics.Role
import org.siloserver.silo.android.ui.components.SiloMenuItem
import org.siloserver.silo.android.ui.components.SiloDropdownMenu
import org.siloserver.silo.common.i18n.LocaleFormat
import org.siloserver.silo.common.i18n.localizedResources
import android.content.res.Resources
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Layers
import androidx.compose.material.icons.outlined.VideoLibrary
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.siloserver.silo.android.ui.theme.PillShape
import org.siloserver.silo.android.ui.theme.SiloDetailActionControl
import org.siloserver.silo.common.R as CommonR
import org.siloserver.silo.model.catalog.AudioTrack
import org.siloserver.silo.model.catalog.ItemDetail
import org.siloserver.silo.model.catalog.editionLabel
import org.siloserver.silo.model.catalog.playbackEditions
import org.siloserver.silo.model.catalog.hasEditionChoices
import org.siloserver.silo.model.catalog.showsEdition
import org.siloserver.silo.model.catalog.FileVersion
import org.siloserver.silo.model.catalog.LeafItemUserData
import org.siloserver.silo.model.catalog.PlaybackVariant
import org.siloserver.silo.model.catalog.SubtitleTrack
import org.siloserver.silo.model.playback.AutoSubtitleContext
import org.siloserver.silo.model.playback.catalogAutoSubtitleCandidates
import org.siloserver.silo.model.playback.combinedSubtitleSelectionIndexes
import org.siloserver.silo.model.playback.isHearingImpaired
import org.siloserver.silo.model.playback.isUnplayableSubtitle
import org.siloserver.silo.model.playback.resolveAutoSubtitle
import org.siloserver.silo.model.playback.selectedCandidate
import org.siloserver.silo.model.profile.Profile
import org.siloserver.silo.player.isDolbyVision
import org.siloserver.silo.player.isHdr
import org.siloserver.silo.player.meaningfulAudioTitle
import org.siloserver.silo.player.orderTraits
import org.siloserver.silo.player.subtitleDisplayOrder
import org.siloserver.silo.player.titleWithoutSdhWords
import org.siloserver.silo.player.trackLanguageDisplayName
import org.siloserver.silo.player.trackLanguageEnglishName
import org.siloserver.silo.playback.autoVersion
import org.siloserver.silo.playback.hasResumePoint
import org.siloserver.silo.playback.orNullIfBlank
import org.siloserver.silo.playback.selectDetailPlaybackVersion
import org.siloserver.silo.playback.subtitleLabelIndicatesHearingImpaired

/** True beside Play on a landscape tablet, where each picker is a pill instead of a row in a card. */
internal val LocalPlaybackSelectorPills = staticCompositionLocalOf { false }

/**
 * One iOS-style row inside [PlaybackSelectorCard]. Icon + group label lead,
 * while the current value and disclosure chevron trail. Rows deliberately do
 * not draw their own boxes; the three controls share one rounded container.
 *
 * [menu] holds the choices, and is null when there is only one, mirroring
 * Apple's `DetailPlaybackFormatting.shouldEnable*Selector`. The row then keeps
 * its value but drops the chevrons and the tap target: a menu whose only
 * outcome is the value already printed is a dead end, not a choice. "Auto"
 * doesn't count as one; "Off" does, for subtitles.
 */
@Composable
fun TrackSelectorRow(
    icon: ImageVector,
    label: String,
    value: String,
    modifier: Modifier = Modifier,
    /** A shorter [value] for a pill, where there is less room; TalkBack still reads [value]. */
    pillValue: String? = null,
    menu: (@Composable ColumnScope.(close: () -> Unit) -> Unit)?,
) {
    var expanded by remember { mutableStateOf(false) }
    val open = { expanded = true }.takeIf { menu != null }
    Box(modifier) {
        if (LocalPlaybackSelectorPills.current) SelectorPill(icon, label, value, pillValue ?: value, open)
        else Row(
            modifier = Modifier
                .fillMaxWidth()
                .then(if (open != null) Modifier.clickable(role = Role.DropdownList, onClick = open) else Modifier)
                .heightIn(min = 44.dp)
                .padding(horizontal = 14.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Box(modifier = Modifier.width(20.dp), contentAlignment = Alignment.CenterStart) {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    modifier = Modifier.size(17.dp),
                    tint = Color.White.copy(alpha = 0.55f),
                )
            }
            Text(
                text = label,
                fontSize = 14.sp,
                color = Color.White.copy(alpha = 0.72f),
                fontWeight = FontWeight.Medium,
            )
            Text(
                text = value,
                fontSize = 14.sp,
                color = Color.White,
                fontWeight = FontWeight.SemiBold,
                textAlign = TextAlign.End,
                modifier = Modifier.weight(1f),
            )
            if (menu != null) {
                Icon(
                    imageVector = Icons.Rounded.UnfoldMore,
                    contentDescription = stringResource(CommonR.string.detail_picker_select),
                    modifier = Modifier.size(16.dp),
                    tint = Color.White.copy(alpha = 0.45f),
                )
            }
        }
        if (menu != null) {
            SiloDropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
                menu { expanded = false }
            }
        }
    }
}

/** A picker beside Play, matching Apple's `PhonePlaybackSelectorPill`. [onClick] is null where there is no choice. */
@Composable
private fun SelectorPill(icon: ImageVector, label: String, value: String, pillValue: String, onClick: (() -> Unit)?) {
    Row(
        modifier = Modifier
            .clip(PillShape)
            .background(SiloDetailActionControl)
            .then(if (onClick != null) Modifier.clickable(role = Role.DropdownList, onClick = onClick) else Modifier)
            .clearAndSetSemantics { contentDescription = "$label, $value" }
            .heightIn(min = SelectorPillHeight)
            .padding(horizontal = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            modifier = Modifier.size(15.dp),
            tint = Color.White.copy(alpha = 0.72f),
        )
        Text(
            text = pillValue,
            fontSize = 14.sp,
            color = Color.White.copy(alpha = if (onClick != null) 0.94f else 0.78f),
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f, fill = false),
        )
        if (onClick != null) {
            Icon(
                imageVector = Icons.Rounded.KeyboardArrowDown,
                contentDescription = null,
                modifier = Modifier.size(16.dp),
                tint = Color.White.copy(alpha = 0.5f),
            )
        }
    }
}

/** Play's height, so the pills line up with it. */
private val SelectorPillHeight = 52.dp

/**
 * The common Version / Audio / Subtitles control: one 12dp rounded card with
 * shared hairline dividers, matching `PhonePlaybackSelectorRow` on iOS, or a
 * line of pills beside Play ([LocalPlaybackSelectorPills]).
 */
@Composable
fun PlaybackSelectorCard(
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    if (LocalPlaybackSelectorPills.current) {
        SelectorPillRow(modifier, content)
        return
    }
    Column(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = 133.dp)
            .clip(RoundedCornerShape(12.dp))
            .background(Color.White.copy(alpha = 0.05f))
            .border(0.5.dp, Color.White.copy(alpha = 0.10f), RoundedCornerShape(12.dp)),
    ) {
        content()
    }
}

@Composable
fun PlaybackSelectorDivider() {
    if (LocalPlaybackSelectorPills.current) return
    HorizontalDivider(
        modifier = Modifier.padding(start = 30.dp),
        thickness = 0.5.dp,
        color = Color.White.copy(alpha = 0.08f),
    )
}

/**
 * Loading state with the same 44dp rows, or pills, as [PlaybackSelectorCard]:
 * three, or four [withEdition].
 * Keeping the complete card mounted while a newly centred episode hydrates
 * prevents the season controls and episode rail from moving vertically.
 */
@Composable
fun PlaybackSelectorSkeleton(modifier: Modifier = Modifier, withEdition: Boolean = false) {
    val rows = listOfNotNull((52.dp to 96.dp).takeIf { withEdition }, 52.dp to 128.dp, 42.dp to 154.dp, 64.dp to 48.dp)

    val loading = stringResource(CommonR.string.detail_playbackOptionsLoading)
    val pills = LocalPlaybackSelectorPills.current
    PlaybackSelectorCard(modifier = modifier.semantics { contentDescription = loading }) {
        if (pills) {
            repeat(rows.size) { SelectorSkeletonShape(width = 120.dp, height = SelectorPillHeight, shape = PillShape) }
            return@PlaybackSelectorCard
        }
        rows.forEachIndexed { index, (labelWidth, valueWidth) ->
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(44.dp)
                    .padding(horizontal = 14.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                SelectorSkeletonShape(width = 13.dp, height = 13.dp)
                SelectorSkeletonShape(width = labelWidth, height = 12.dp)
                Spacer(modifier = Modifier.weight(1f))
                SelectorSkeletonShape(width = valueWidth, height = 12.dp)
            }
            if (index < rows.lastIndex) PlaybackSelectorDivider()
        }
    }
}

@Composable
private fun SelectorSkeletonShape(width: Dp, height: Dp, shape: Shape = RoundedCornerShape(4.dp)) {
    Box(
        modifier = Modifier
            .width(width)
            .height(height)
            .clip(shape)
            .background(Color.White.copy(alpha = 0.10f)),
    )
}

/** Edition and quality selections retain the original detail-list file identity. */
@Composable
fun EditionVersionSelectorRows(
    detail: ItemDetail,
    selectedVersionIndex: Int,
    isAutoVersion: Boolean,
    preferredQuality: String?,
    onVersionSelected: (Int?) -> Unit,
    onEditionSelected: (String) -> Unit,
) {
    val selectedVersion = detail.versions.getOrNull(selectedVersionIndex)
    val editions = playbackEditions(detail.versions, detail.playbackVariants)
    val hasChoices = editions.hasEditionChoices()
    val currentEdition = editions.firstOrNull { selectedVersion?.fileId in it.fileIds }
        ?: editions.firstOrNull()
    val versions = if (hasChoices) currentEdition?.versions.orEmpty() else detail.versions
    val resources = localizedResources()

    if (editions.showsEdition()) {
        val editionMenu: (@Composable ColumnScope.(close: () -> Unit) -> Unit) = { close ->
            editions.forEach { edition ->
                SiloMenuItem(
                    label = edition.label,
                    detail = formatVersionMenuLabel(resources, edition.autoVersion(preferredQuality)),
                    checked = edition.id == currentEdition?.id,
                    onClick = {
                        close()
                        onEditionSelected(edition.id)
                    },
                )
            }
        }
        TrackSelectorRow(
            icon = Icons.Outlined.Layers,
            label = stringResource(CommonR.string.detail_edition),
            value = currentEdition?.label.orEmpty(),
            menu = editionMenu.takeIf { hasChoices },
        )
        PlaybackSelectorDivider()
    }
    val versionMenu: (@Composable ColumnScope.(close: () -> Unit) -> Unit) = { close ->
        SiloMenuItem(
            label = stringResource(CommonR.string.detail_auto),
            detail = stringResource(CommonR.string.detail_picker_bestVersion),
            checked = isAutoVersion,
            onClick = {
                close()
                onVersionSelected(null)
            },
        )
        versions.forEach { version ->
            SiloMenuItem(
                label = formatVersionTitle(resources, version),
                detail = formatVersionSubtitle(resources, version),
                checked = !isAutoVersion && version.fileId == selectedVersion?.fileId,
                onClick = {
                    close()
                    detail.versions.indexOfFirst { it.fileId == version.fileId }
                        .takeIf { it >= 0 }?.let(onVersionSelected)
                },
            )
        }
    }
    TrackSelectorRow(
        icon = Icons.Outlined.VideoLibrary,
        label = stringResource(CommonR.string.detail_version),
        value = formatVersionValueLabel(resources, selectedVersion, isAutoVersion),
        pillValue = formatVersionPillValue(selectedVersion),
        menu = versionMenu.takeIf { versions.size > 1 },
    )
}

/** The Audio row of a [PlaybackSelectorCard]. [selectedIndex] is null for Auto. */
@Composable
fun AudioSelectorRow(
    value: String,
    tracks: List<AudioTrack>,
    selectedIndex: Int?,
    onSelect: (Int?) -> Unit,
    pillValue: String? = null,
) {
    val resources = localizedResources()
    val menu: (@Composable ColumnScope.(close: () -> Unit) -> Unit) = { close ->
        SiloMenuItem(
            label = stringResource(CommonR.string.detail_auto),
            detail = stringResource(CommonR.string.detail_picker_fileDefaultTrack),
            checked = selectedIndex == null,
            onClick = {
                close()
                onSelect(null)
            },
        )
        tracks.forEachIndexed { index, track ->
            SiloMenuItem(
                label = formatAudioTitle(resources, track, index),
                detail = menuDetail(formatAudioSubtitle(resources, track), buildAudioBadges(resources, track)),
                checked = index == selectedIndex,
                onClick = {
                    close()
                    onSelect(index)
                },
            )
        }
    }
    TrackSelectorRow(
        icon = Icons.AutoMirrored.Outlined.VolumeUp,
        label = stringResource(CommonR.string.detail_audio),
        value = value,
        pillValue = pillValue,
        menu = menu.takeIf { tracks.size > 1 },
    )
}

/** The Subtitles row of a [PlaybackSelectorCard]. [selectedIndex] is null for Auto and -1 for Off. */
@Composable
fun SubtitleSelectorRow(
    value: String,
    tracks: List<SubtitleTrack>,
    selectedIndex: Int?,
    /** The profile's subtitle language, whose tracks lead the list; null when it has none. */
    preferredLanguage: String?,
    onSelect: (Int?) -> Unit,
) {
    val resources = localizedResources()
    val languageLocale = LocaleFormat.interfaceLocale()
    // Rows move, but each keeps its place in [tracks]: that is what is selected.
    val order = remember(tracks, preferredLanguage, languageLocale) {
        subtitleDisplayOrder(tracks.map(SubtitleTrack::orderTraits), preferredLanguage, languageLocale)
    }
    val menu: (@Composable ColumnScope.(close: () -> Unit) -> Unit) = { close ->
        SiloMenuItem(
            label = stringResource(CommonR.string.detail_auto),
            detail = stringResource(CommonR.string.detail_autoSubtitles),
            checked = selectedIndex == null,
            onClick = {
                close()
                onSelect(null)
            },
        )
        SiloMenuItem(
            label = stringResource(CommonR.string.detail_off),
            detail = stringResource(CommonR.string.detail_picker_noSubtitles),
            checked = selectedIndex == -1,
            onClick = {
                close()
                onSelect(-1)
            },
        )
        order.forEach { index ->
            val track = tracks[index]
            // A track the server has no way to show stays listed, disabled.
            val unplayable = track.isUnplayableSubtitle()
            SiloMenuItem(
                label = formatSubtitleTitle(resources, track, index),
                detail = if (unplayable) {
                    stringResource(CommonR.string.subtitle_trackUnsupportedFormat)
                } else {
                    menuDetail(formatSubtitleSubtitle(resources, track), buildSubtitleBadges(resources, track))
                },
                checked = index == selectedIndex,
                enabled = !unplayable,
                onClick = {
                    close()
                    onSelect(index)
                },
            )
        }
    }
    TrackSelectorRow(
        icon = Icons.Outlined.ClosedCaption,
        label = stringResource(CommonR.string.detail_subtitles),
        value = value,
        menu = menu.takeIf { tracks.isNotEmpty() },
    )
}

private fun menuDetail(format: String, traits: List<String>): String =
    (listOf(format) + traits).filter { it.isNotBlank() }.joinToString(" \u00B7 ")

// ── Display version ───────────────────────────────────────────

/**
 * Index of the version a video detail page shows for [versions], which is
 * also the version its Play and Download buttons use. An explicit pick wins.
 * Auto resolves through [selectDetailPlaybackVersion]: the current edition
 * ([editionId], else the last-played one, else the preferred cut by name
 * whose Auto file compares best), then its best file for the quality preference. While the preference
 * is still loading, Auto names no version (-1, the bare "Auto" placeholder)
 * unless the viewer picked an edition, so the page never shows a file the
 * arriving preference contradicts.
 * [fallbackIndex] covers an empty list or an unmatched version.
 */
internal fun detailDisplayVersionIndex(
    versions: List<FileVersion>,
    variants: List<PlaybackVariant>,
    explicitIndex: Int?,
    editionId: String?,
    userData: LeafItemUserData?,
    preferredQuality: String?,
    fallbackIndex: Int,
): Int {
    if (versions.isEmpty()) return fallbackIndex
    // A stale pick (the list shrank after a refresh) names no version rather
    // than a different one, since playback would not use a clamped file.
    if (explicitIndex != null) return explicitIndex.takeIf { it in versions.indices } ?: -1
    // Until the preference loads, Auto names no file, except within a picked
    // edition: Play must not leave the cut the viewer chose.
    if (preferredQuality == null && editionId == null) return -1
    val resolvedFileId = selectDetailPlaybackVersion(
        versions = versions,
        variants = variants,
        pinnedFileId = null,
        editionId = editionId,
        lastFileId = userData?.lastFileId,
        lastEditionKey = userData?.lastEditionKey,
        inProgress = userData.hasResumePoint,
        preferredQuality = preferredQuality,
    )?.fileId
    return versions.indexOfFirst { it.fileId == resolvedFileId }.takeIf { it >= 0 } ?: fallbackIndex
}

// ── Label formatting ──────────────────────────────────────────

/**
 * Selector value for the Video row. Auto (no item-level override)
 * previews what it resolves to — "Auto - 1080p · HEVC" — mirroring the
 * TV client's `versionValueLabel` (QA 2026-07-08 / Apple parity).
 */
fun formatVersionValueLabel(resources: Resources, version: FileVersion?, isAuto: Boolean): String {
    if (version == null) return resources.getString(CommonR.string.detail_auto)
    val label = formatVersionMenuLabel(resources, version)
    return if (isAuto) resources.getString(CommonR.string.detail_autoWithValue, label) else label
}

/**
 * Selector value for the Audio row. Auto (no item-level override) previews
 * what it resolves to with an "Auto - <track>" prefix, mirroring the Video row
 * and the TV client's tvOS-style annotation (Jim 2026-07-09: apply "Auto -" to
 * all three rows for consistency). Auto resolves to the server's effective
 * track ([effectiveIndex] = `FileVersion.effectiveAudioTrackIndex`), else the
 * file's default track, else the first — selected → effective → default →
 * first. [selectedIndex] null = Auto; an explicit pick is named outright.
 */
fun formatAudioValueLabel(
    resources: Resources,
    tracks: List<AudioTrack>,
    selectedIndex: Int?,
    effectiveIndex: Int? = null,
): String {
    val track = resolvedAudioTrack(tracks, selectedIndex, effectiveIndex)
        ?: return resources.getString(CommonR.string.detail_unknown)
    val label = formatAudioLabel(resources, track)
    return if (selectedIndex == null) resources.getString(CommonR.string.detail_autoWithValue, label) else label
}

private fun resolvedAudioTrack(tracks: List<AudioTrack>, selectedIndex: Int?, effectiveIndex: Int?): AudioTrack? =
    selectedIndex?.let(tracks::getOrNull)
        ?: effectiveIndex?.let(tracks::getOrNull)
        ?: tracks.firstOrNull { it.isDefault }
        ?: tracks.firstOrNull()

/**
 * The audio pill's value: language and channels ("English 5.1"), as on Apple.
 * Where another track reads the same, this one's title comes first
 * ("Commentary · English Stereo"), as a short pill cuts off the end. Null when
 * the track says none of these.
 */
fun formatAudioPillValue(
    resources: Resources,
    tracks: List<AudioTrack>,
    selectedIndex: Int?,
    effectiveIndex: Int? = null,
): String? {
    fun AudioTrack.compact() =
        listOfNotNull(trackLanguageName(language), formatCompactAudioLayout(resources, this)).joinToString(" ")
    val track = resolvedAudioTrack(tracks, selectedIndex, effectiveIndex) ?: return null
    val value = track.compact()
    val title = audioTitle(track).takeIf { tracks.count { it.compact() == value } > 1 }
    return listOfNotNull(title, value.ifEmpty { null }).joinToString(" \u00B7 ").ifEmpty { null }
}

/** The version pill's value: resolution and dynamic range ("4K HDR10"), as on Apple. Null when the file says neither. */
private fun formatVersionPillValue(version: FileVersion?): String? = version?.let {
    listOfNotNull(formatResolutionLabel(it.resolution), formatHdrLabel(it)).joinToString(" ").ifEmpty { null }
}

/**
 * What Auto subtitles resolve from for [detail], read as
 * `MobileVideoPlaybackStarter` reads it when playback starts: the server's
 * effective choice for the item, a remembered series choice included, then
 * [profile]'s own preferences. Null while the profile is needed and unknown, or
 * while the audio language is: with no pick and no answer from the server, such
 * as right after Audio goes back to Auto, playback uses settings not read here.
 */
internal fun subtitleAutoContext(
    detail: ItemDetail,
    version: FileVersion?,
    selectedAudioIndex: Int?,
    profile: Profile?,
): AutoSubtitleContext? {
    // Empty is the viewer's own None, which the profile's language must not replace.
    val language = detail.effectiveSubtitleLanguage
    val mode = detail.effectiveSubtitleMode.orNullIfBlank()
    val showForced = detail.effectiveShowForcedSubtitles
    if (profile == null && (language == null || mode == null || showForced == null)) return null
    val audioTracks = version?.audioTracks.orEmpty()
    val audio = (selectedAudioIndex ?: version?.effectiveAudioTrackIndex)?.let(audioTracks::getOrNull)
    if (audio == null && audioTracks.distinctBy { it.language }.size > 1) return null
    return AutoSubtitleContext(
        preferredLanguage = (language ?: profile?.subtitleLanguage).orNullIfBlank(),
        mode = mode ?: profile?.subtitleMode.orNullIfBlank(),
        showForced = showForced ?: profile?.showForcedSubtitles ?: true,
        audioLanguage = (audio ?: audioTracks.firstOrNull())?.language,
        trackSignature = detail.effectiveSubtitleTrackSignature,
        fallbackLanguage = detail.effectiveSubtitleFallbackLanguage.orNullIfBlank(),
    )
}

/**
 * Selector value for the Subtitles row. [selectedIndex] is a place in
 * [tracks], -1 for Off, or null for Auto, which names what the player's own
 * resolver ([resolveAutoSubtitle]) picks: "Auto - English" or "Auto - Off".
 * Without [autoContext] the pick is unknown, so it stays a bare "Auto".
 */
fun formatSubtitleValueLabel(
    resources: Resources,
    tracks: List<SubtitleTrack>,
    selectedIndex: Int?,
    autoContext: AutoSubtitleContext?,
): String {
    if (selectedIndex == null) {
        autoContext ?: return resources.getString(CommonR.string.detail_auto)
        val picked = resolveAutoSubtitle(catalogAutoSubtitleCandidates(tracks), autoContext).selectedCandidate()
        val track = picked?.let { tracks[combinedSubtitleSelectionIndexes(tracks).indexOf(it.selectionIndex)] }
        // A null track is labelled "Off".
        return resources.getString(CommonR.string.detail_autoWithValue, formatSubtitleLabel(resources, track))
    }
    if (selectedIndex == -1) return resources.getString(CommonR.string.detail_off)
    // A stale explicit index (the track list shrank under the selection) still
    // means subtitles ARE requested — surface "On" rather than a bare track
    // label (which reads as an explicit pick) or "Auto" (mirrors iOS).
    val track = tracks.getOrNull(selectedIndex) ?: return resources.getString(CommonR.string.detail_subtitlesOn)
    return formatSubtitleLabel(resources, track)
}

fun formatVersionMenuLabel(resources: Resources, version: FileVersion): String {
    val parts = mutableListOf<String>()
    formatResolutionLabel(version.resolution)?.let { parts.add(it) }
    formatHdrLabel(version)?.let { parts.add(it) }
    formatVideoCodecLabel(version.codecVideo)?.let { parts.add(it) }
    formatPrimaryAudioSummary(resources, version)?.let { parts.add(it) }
    return parts.joinToString(" · ").ifBlank { resources.getString(CommonR.string.detail_defaultVersion) }
}

fun formatAudioLabel(resources: Resources, track: AudioTrack?): String {
    if (track == null) return resources.getString(CommonR.string.detail_auto)
    val parts = mutableListOf<String>()
    audioHeadline(track)?.let { parts.add(it) }
    track.channelLayout?.let { parts.add(it) }
        ?: track.channels?.let { parts.add(resources.getString(CommonR.string.detail_channels, LocaleFormat.integer(it))) }
    return parts.joinToString(" \u00B7 ").ifBlank { resources.getString(CommonR.string.detail_track, LocaleFormat.integer(1)) }
}

fun formatSubtitleLabel(resources: Resources, track: SubtitleTrack?): String {
    if (track == null) return resources.getString(CommonR.string.detail_off)
    val parts = mutableListOf<String>()
    subtitleHeadline(track)?.let { parts.add(it) }
    if (track.forced) parts.add(resources.getString(CommonR.string.detail_trackForced))
    if (track.showsSdhMark()) parts.add(resources.getString(CommonR.string.detail_trackSdh))
    return parts.joinToString(" \u00B7 ").ifBlank { resources.getString(CommonR.string.detail_trackFallback) }
}

/** An audio track's language, then what its title adds ([audioTitle]). Null when neither says anything. */
private fun audioHeadline(track: AudioTrack): String? = listOfNotNull(
    trackLanguageName(track.language),
    audioTitle(track),
).joinToString(" \u00B7 ").ifEmpty { null }

private fun audioTitle(track: AudioTrack): String? =
    meaningfulAudioTitle(track.title, track.language, LocaleFormat.interfaceLocale())

private fun trackLanguageCode(language: String?): String? =
    language?.trim()?.takeUnless { it.isEmpty() || it.equals("und", ignoreCase = true) }

/** The language as a row names it: "English", or the raw code when it has no name. */
internal fun trackLanguageName(language: String?): String? {
    val code = trackLanguageCode(language)
    return trackLanguageDisplayName(code, LocaleFormat.interfaceLocale()) ?: code?.uppercase()
}

/**
 * How a subtitle track is named in the picker: its language, then what its
 * title adds ("SDH", "Signs"). Codec names ("SUBRIP") and the language itself
 * are stripped from the title, which is dropped only when nothing else
 * remains, as on TV and Apple. Null when neither says anything.
 */
internal fun trackHeadline(language: String?, title: String?): String? {
    val code = trackLanguageCode(language)
    val name = trackLanguageName(language)
    // Titles name the language in English ("English SDH"), whatever the interface shows.
    val extra = title?.let { meaningfulTrackTitle(it, listOfNotNull(name, trackLanguageEnglishName(code), code).distinct()) }
    return listOfNotNull(name, extra).joinToString(" \u00B7 ").takeIf { it.isNotBlank() }
}

/** [title] without codec names or the language's [languageWords], or null when nothing else remains. */
private fun meaningfulTrackTitle(title: String, languageWords: List<String>): String? {
    var text = TECHNICAL_TRACK_TITLE.replace(title, " ")
    languageWords.forEach { word ->
        text = Regex("(?i)(?<![\\p{L}\\p{N}])${Regex.escape(word)}(?![\\p{L}\\p{N}])").replace(text, " ")
    }
    // Brackets the strip emptied, then separators left at either end or doubled.
    repeat(2) { text = Regex("[(\\[{]\\s*[)\\]}]").replace(text, " ") }
    text = text.replace(Regex("\\s+"), " ").trim().trim('-', '/', '|', ',', ':', '\u00B7', ' ').trim()
    return text.takeIf { it.any(Char::isLetterOrDigit) }
}

private val TECHNICAL_TRACK_TITLE = Regex(
    "(?i)advanced audio coding|(?<![\\p{L}\\p{N}])(?:e-?ac-?3|ac-?3|aac|truehd|dts(?:-hd)?(?: ma)?|flac|opus|mp3|pcm|" +
        "subrip|srt|webvtt|vtt|ass|ssa|pgs|vobsub)(?![\\p{L}\\p{N}])",
)

private fun formatVersionTitle(resources: Resources, version: FileVersion): String {
    val parts = mutableListOf<String>()
    version.editionLabel?.let(parts::add)
    formatResolutionLabel(version.resolution)?.let { parts.add(it) }
    formatHdrLabel(version)?.let { parts.add(it) }
    return parts.joinToString(" · ").ifBlank { resources.getString(CommonR.string.detail_unknown) }
}

private fun formatVersionSubtitle(resources: Resources, version: FileVersion): String {
    val parts = mutableListOf<String>()
    version.codecVideo?.let { parts.add(resources.getString(CommonR.string.detail_versionVideoCodec, it.uppercase())) }
    version.codecAudio?.let { parts.add(resources.getString(CommonR.string.detail_versionAudioCodec, it.uppercase())) }
    formatFileSize(resources, version.fileSize)?.let(parts::add)
    return parts.joinToString(" \u00B7 ")
}

internal fun formatFileSize(resources: Resources, bytes: Long): String? {
    if (bytes <= 0) return null
    val sizeMB = bytes / (1024.0 * 1024.0)
    return if (sizeMB >= 1024) {
        resources.getString(CommonR.string.detail_sizeGb, String.format(LocaleFormat.locale(), "%.1f", sizeMB / 1024.0))
    } else {
        resources.getString(CommonR.string.detail_sizeMb, String.format(LocaleFormat.locale(), "%.0f", sizeMB))
    }
}

private fun formatResolutionLabel(raw: String?): String? {
    val value = raw?.trim()?.lowercase() ?: return null
    return when {
        value.contains("2160") || value.contains("4k") -> "4K"
        value.contains("1440") -> "1440p"
        value.contains("1080") -> "1080p"
        value.contains("720") -> "720p"
        value.contains("480") -> "480p"
        else -> raw.uppercase()
    }
}

internal fun formatVideoCodecLabel(raw: String?): String? {
    val value = raw?.trim()?.lowercase() ?: return null
    return when {
        value.contains("hevc") || value.contains("h265") -> "HEVC"
        value.contains("av1") -> "AV1"
        value.contains("avc") || value.contains("h264") -> "H.264"
        else -> raw.uppercase()
    }
}

internal fun formatAudioCodecLabel(raw: String?): String? {
    val value = raw?.trim()?.lowercase() ?: return null
    return when {
        value.contains("truehd") -> "TrueHD"
        value.contains("dts-hd") && value.contains("ma") -> "DTS-HD MA"
        value.contains("dtshd") && value.contains("ma") -> "DTS-HD MA"
        value.contains("dts-hd") -> "DTS-HD"
        value.contains("dtshd") -> "DTS-HD"
        value.contains("dts:x") || value.contains("dtsx") -> "DTS:X"
        value.contains("eac3") || value.contains("ec-3") -> "EAC3"
        value.contains("ac3") || value.contains("ac-3") -> "AC3"
        value.contains("aac") -> "AAC"
        value.contains("flac") -> "FLAC"
        value.contains("opus") -> "Opus"
        value.contains("mp3") -> "MP3"
        else -> raw.uppercase()
    }
}

/** "DV" or "HDR", as on TV and Apple. */
private fun formatHdrLabel(version: FileVersion): String? = when {
    version.isDolbyVision() -> "DV"
    version.isHdr() -> "HDR"
    else -> null
}

private fun formatPrimaryAudioSummary(resources: Resources, version: FileVersion): String? {
    val track = version.audioTracks
        ?.firstOrNull { it.isDefault }
        ?: version.audioTracks?.firstOrNull()

    val codec = formatAudioCodecLabel(track?.codec ?: version.codecAudio)
    val layout = track?.let { formatCompactAudioLayout(resources, it) }
    val hasAtmos = track?.channelLayout
        ?.lowercase()
        ?.contains("atmos") == true

    return when {
        codec == null && hasAtmos -> null
        codec != null && hasAtmos -> codec
        codec != null && layout != null -> "$codec $layout"
        codec != null -> codec
        layout != null -> layout
        else -> null
    }
}

internal fun formatCompactAudioLayout(resources: Resources, track: AudioTrack): String? {
    val layout = track.channelLayout?.trim()
    val lowered = layout?.lowercase()
    return when {
        lowered == null || lowered.isEmpty() -> when (track.channels) {
            1 -> resources.getString(CommonR.string.detail_mono)
            2 -> resources.getString(CommonR.string.detail_stereo)
            6 -> "5.1"
            8 -> "7.1"
            else -> track.channels?.let { resources.getString(CommonR.string.detail_channels, LocaleFormat.integer(it)) }
        }
        "7.1" in lowered -> "7.1"
        "5.1" in lowered -> "5.1"
        "stereo" in lowered || lowered == "2.0" -> resources.getString(CommonR.string.detail_stereo)
        "mono" in lowered || lowered == "1.0" -> resources.getString(CommonR.string.detail_mono)
        "atmos" in lowered -> null
        else -> layout
    }
}

private fun formatAudioTitle(resources: Resources, track: AudioTrack, index: Int): String {
    return audioHeadline(track)
        ?: resources.getString(CommonR.string.detail_audioTrackNumber, LocaleFormat.integer(index + 1))
}

private fun formatAudioSubtitle(resources: Resources, track: AudioTrack): String {
    val parts = mutableListOf<String>()
    track.codec?.uppercase()?.let { parts.add(it) }
    track.channelLayout?.let { parts.add(it) }
        ?: track.channels?.let { parts.add(resources.getString(CommonR.string.detail_channels, LocaleFormat.integer(it))) }
    track.bitrate?.let { br ->
        if (br > 0) parts.add(resources.getString(CommonR.string.detail_bitrateKbps, LocaleFormat.integer(br / 1000)))
    }
    return parts.joinToString(" \u00B7 ")
}

private fun buildAudioBadges(resources: Resources, track: AudioTrack): List<String> {
    val badges = mutableListOf<String>()
    if (track.isDefault) badges.add(resources.getString(CommonR.string.detail_trackDefault))
    return badges
}

/** [trackHeadline] without the SDH words, which the row's own mark shows. */
private fun subtitleHeadline(track: SubtitleTrack): String? =
    trackHeadline(track.language, titleWithoutSdhWords(track.title))

/** SDH by the server's flag or the title, unless the title still says it another way ("CC"). */
private fun SubtitleTrack.showsSdhMark(): Boolean =
    isHearingImpaired() && !subtitleLabelIndicatesHearingImpaired(titleWithoutSdhWords(title))

private fun formatSubtitleTitle(resources: Resources, track: SubtitleTrack, index: Int): String {
    return subtitleHeadline(track) ?: titleWithoutSdhWords(track.title)
        ?: resources.getString(CommonR.string.detail_track, LocaleFormat.integer(index + 1))
}

private fun formatSubtitleSubtitle(resources: Resources, track: SubtitleTrack): String {
    val parts = mutableListOf<String>()
    track.codec?.uppercase()?.let { parts.add(it) }
    if (track.external) parts.add(resources.getString(CommonR.string.detail_trackExternal))
    return parts.joinToString(" \u00B7 ")
}

private fun buildSubtitleBadges(resources: Resources, track: SubtitleTrack): List<String> {
    val badges = mutableListOf<String>()
    if (track.forced) badges.add(resources.getString(CommonR.string.detail_trackForced))
    if (track.showsSdhMark()) badges.add(resources.getString(CommonR.string.detail_trackSdh))
    if (track.isDefault) badges.add(resources.getString(CommonR.string.detail_trackDefault))
    return badges
}
