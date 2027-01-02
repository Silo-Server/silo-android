package org.siloserver.silo.android.ui.screens.detail

import android.content.res.Resources
import androidx.annotation.StringRes
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.siloserver.silo.common.R as CommonR
import org.siloserver.silo.common.i18n.LocaleFormat
import org.siloserver.silo.model.catalog.AudioTrack
import org.siloserver.silo.model.catalog.FileVersion
import org.siloserver.silo.model.catalog.VideoTrack
import org.siloserver.silo.player.meaningfulAudioTitle

/** The rows of a title page's Media Info section, as label and value. */
internal class MediaInfo(
    val file: List<Pair<String, String>>,
    val audio: List<Pair<String, String>>,
)

/**
 * "Media Info": the technical details of the file version the page's
 * selectors show, as on Apple's phone and tablet pages. It is the last section
 * and starts collapsed, so it never pushes another section down.
 *
 * The page owns [expanded], so the section stays open while an episode loads.
 */
@Composable
internal fun MediaInfoSection(
    info: MediaInfo,
    expanded: Boolean,
    onExpandedChange: (Boolean) -> Unit,
    /** The episode the version belongs to on a series page ("S1·E3"). */
    episodeCode: String? = null,
) {
    val state = stringResource(if (expanded) CommonR.string.setup_advanced_expanded else CommonR.string.setup_advanced_collapsed)
    val chevronRotation by animateFloatAsState(if (expanded) 180f else 0f, label = "mediaInfoChevron")
    Column {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable(role = Role.Button) { onExpandedChange(!expanded) }
                .semantics(mergeDescendants = true) {
                    heading()
                    stateDescription = state
                }
                .heightIn(min = 48.dp)
                .padding(end = SafePadding),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            SectionHeader(
                title = stringResource(CommonR.string.web_detail_mediaInfo_title),
                trailingText = episodeCode,
                modifier = Modifier.weight(1f),
            )
            Icon(
                imageVector = Icons.Filled.ExpandMore,
                contentDescription = null,
                tint = Color.White.copy(alpha = 0.7f),
                modifier = Modifier.size(24.dp).rotate(chevronRotation),
            )
        }
        AnimatedVisibility(visible = expanded) {
            Column(
                modifier = Modifier.padding(top = 6.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                DetailFactRows(info.file)
                if (info.audio.isNotEmpty()) {
                    Text(
                        text = stringResource(CommonR.string.detail_audio),
                        fontSize = 16.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = DetailPrimaryText,
                        modifier = Modifier.padding(start = SafePadding, end = SafePadding, top = 8.dp).semantics { heading() },
                    )
                    DetailFactRows(info.audio)
                }
            }
        }
    }
}

/**
 * The rows for [version], or null when the server knows nothing about it. A
 * file it never probed has "" and 0 in its fields, so those count as missing.
 */
internal fun mediaInfoOf(resources: Resources, version: FileVersion?): MediaInfo? {
    version ?: return null
    val track = version.videoTracks?.firstOrNull()
    val file = buildList {
        fun row(@StringRes label: Int, value: String?) {
            if (!value.isNullOrBlank()) add(resources.getString(label) to value)
        }
        row(CommonR.string.detail_mediaInfo_resolution, version.resolution)
        row(
            CommonR.string.player_hud_video,
            listOfNotNull(formatVideoCodecLabel(version.codecVideo), track?.profile).filter(String::isNotBlank).joinToString(" · "),
        )
        row(CommonR.string.player_stats_dynamicRange, dynamicRange(resources, version, track))
        track?.bitDepth?.takeIf { it > 0 }?.let {
            row(
                CommonR.string.web_detail_mediaInfo_row_bitDepthLabel,
                resources.getString(CommonR.string.web_detail_mediaInfo_bitDepth, LocaleFormat.integer(it)),
            )
        }
        track?.frameRate?.takeIf { it > 0 }?.let {
            row(
                CommonR.string.web_detail_mediaInfo_row_frameRateLabel,
                resources.getString(CommonR.string.web_detail_mediaInfo_frameRate, LocaleFormat.decimal(it, maxFractionDigits = 3)),
            )
        }
        row(CommonR.string.detail_mediaInfo_container, version.container?.uppercase())
        row(CommonR.string.detail_mediaInfo_size, formatFileSize(resources, version.fileSize))
        // The item detail gives kilobits per second.
        version.bitrate.takeIf { it > 0 }?.let { kbps ->
            row(
                CommonR.string.detail_mediaInfo_bitrate,
                if (kbps >= 1000) {
                    resources.getString(CommonR.string.settings_rate_mbps, LocaleFormat.decimal(kbps / 1000.0, maxFractionDigits = 1))
                } else {
                    resources.getString(CommonR.string.settings_rate_kbps, LocaleFormat.integer(kbps))
                },
            )
        }
    }
    val audio = version.audioTracks.orEmpty().mapIndexedNotNull { index, audioTrack -> audioFact(resources, audioTrack, index) }
    return MediaInfo(file, audio).takeIf { file.isNotEmpty() || audio.isNotEmpty() }
}

/**
 * The track's language, or "Track 2" without one, then what its title adds, the
 * codec, layout and default mark. Null when the server knows nothing about it
 * but whether it is the default.
 */
private fun audioFact(resources: Resources, track: AudioTrack, index: Int): Pair<String, String>? {
    val title = meaningfulAudioTitle(track.title, track.language, LocaleFormat.interfaceLocale())
    val known = listOfNotNull(
        title,
        formatAudioCodecLabel(track.codec),
        audioLayout(resources, track)?.takeUnless { title?.contains(it) == true },
    ).filter(String::isNotBlank)
    val language = trackLanguageName(track.language)
    if (known.isEmpty() && language == null) return null

    val facts = if (track.isDefault) known + resources.getString(CommonR.string.detail_trackDefault) else known
    val trackNumber = resources.getString(CommonR.string.detail_track, LocaleFormat.integer(index + 1))
    val name = language ?: trackNumber
    // With nothing beside it, the language is the value: "Track 2", "English".
    return if (facts.isEmpty()) trackNumber to name else name to facts.joinToString(" · ")
}

private fun audioLayout(resources: Resources, track: AudioTrack): String? =
    if (track.channelLayout?.contains("atmos", ignoreCase = true) == true) "Atmos" else formatCompactAudioLayout(resources, track)

/** "Dolby Vision Profile 8", "HDR10", "HLG", "HDR"; HDR10+ stands alone or follows Dolby Vision. Null for SDR. */
private fun dynamicRange(resources: Resources, version: FileVersion, track: VideoTrack?): String? {
    // The server's class of the range: "HDR10", "HDR10Plus", "HLG", "DOVIWithHDR10". Older rows differ in case.
    val rangeType = track?.videoRangeType?.trim()?.lowercase().orEmpty()
    val hdr10Plus = track?.hdr10Plus == true || rangeType.endsWith("hdr10plus")
    val dolbyVision = track?.dolbyVision?.trim().orEmpty()
    // Without the number, the text can still name it: "Profile 8".
    val profile = track?.dolbyVisionProfile?.takeIf { it > 0 } ?: dolbyVision.substringAfterLast(' ').toIntOrNull()
    val range = when {
        profile != null -> resources.getString(CommonR.string.player_stats_dolbyVisionProfile, LocaleFormat.codeNumber(profile))
        dolbyVision.isNotEmpty() || rangeType.startsWith("dovi") -> "Dolby Vision"
        hdr10Plus -> null
        rangeType == "hdr10" -> "HDR10"
        rangeType == "hlg" -> "HLG"
        else -> "HDR".takeIf { version.hdr }
    }
    return listOfNotNull(range, "HDR10+".takeIf { hdr10Plus }).joinToString(" · ").ifEmpty { null }
}
