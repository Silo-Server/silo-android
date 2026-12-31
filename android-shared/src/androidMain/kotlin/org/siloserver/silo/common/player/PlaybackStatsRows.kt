package org.siloserver.silo.common.player

import android.content.res.Resources
import androidx.annotation.StringRes
import org.siloserver.silo.common.R
import org.siloserver.silo.common.i18n.LocaleFormat
import org.siloserver.silo.model.playback.PlaybackDelivery
import org.siloserver.silo.model.playback.PlaybackExecutionPlan
import java.util.Locale

/** One stats row. An empty [label] continues the row above it. */
data class PlaybackStatsRow(val label: String, val value: String)

data class PlaybackStatsSection(val title: String, val rows: List<PlaybackStatsRow>)

/** What the player screens know that [PlayerStatsSnapshot]'s analytics events don't. */
data class PlaybackStatsContext(
    val plan: PlaybackExecutionPlan? = null,
    /** A downloaded file plays. */
    val isOffline: Boolean = false,
    val container: String? = null,
    /** The playing audio track's language, as the track menu names it. */
    val audioLanguage: String? = null,
    /** The selected subtitles, as the track menu names them. */
    val subtitles: String? = null,
    val speed: Double = 1.0,
    val isPlaying: Boolean = false,
    val isPaused: Boolean = false,
    val hasEnded: Boolean = false,
    val bufferedAheadSeconds: Double? = null,
)

/**
 * The playback stats in Apple's three sections, one per reader, with each fact
 * in exactly one of them: what is playing and how it reaches the device,
 * whether it is keeping up, and the player's internals for a bug report. A row
 * Media3 can't measure is left out. On [tv] the internals stand in Apple TV's
 * order, under its labels, before those only Android has.
 */
fun PlayerStatsSnapshot.sections(context: PlaybackStatsContext, resources: Resources, tv: Boolean = false): List<PlaybackStatsSection> =
    listOf(
        PlaybackStatsSection(resources.getString(R.string.player_hud_playback), playbackRows(context, resources)),
        PlaybackStatsSection(resources.getString(R.string.player_hud_stream), streamRows(context, resources)),
        PlaybackStatsSection(resources.getString(R.string.player_stats_sectionEngine), if (tv) tvEngineRows(context, resources) else engineRows(context, resources)),
    ).filter { it.rows.isNotEmpty() }

/** Keeps a number and its unit on one line when a row wraps. */
private const val NBSP = "\u00A0"

/** How the file reaches the device, in a viewer's terms: "Direct play". */
fun playMethodLabel(plan: PlaybackExecutionPlan?, isOffline: Boolean, resources: Resources): String? = when {
    isOffline -> R.string.player_stats_offlineFile
    else -> when (plan?.delivery) {
        PlaybackDelivery.ORIGINAL_HTTP, PlaybackDelivery.CLIENT_LOCAL_NORMALIZATION -> R.string.player_stats_playMethodDirectPlay
        PlaybackDelivery.SERVER_REMUX_HLS, PlaybackDelivery.SERVER_REMUX_PROGRESSIVE -> R.string.player_stats_playMethodRemuxed
        PlaybackDelivery.SERVER_TRANSCODE_HLS -> R.string.player_stats_playMethodTranscoded
        null -> null
    }
}?.let(resources::getString)

private fun PlayerStatsSnapshot.playbackRows(context: PlaybackStatsContext, resources: Resources) = buildList {
    val plan = context.plan
    row(resources, R.string.player_hud_playback, joined(
        playMethodLabel(plan, context.isOffline, resources),
        containerLabel(plan?.sourceFile?.container ?: context.container),
    ))
    // A downloaded file is read from the device, so no path carries it.
    row(resources, R.string.settingsManifest_playback_connection_path_label, connectionPath?.takeUnless { context.isOffline }
        ?.let { resources.getString(it.label) })
    row(resources, R.string.player_hud_video, joined(
        videoCodecShortName(videoCodec),
        if (videoWidth != null && videoHeight != null) "$videoWidth×$videoHeight" else null,
        frameRate?.takeIf { it > 0f }?.let { LocaleFormat.decimal(it.toDouble(), maxFractionDigits = 3) + "${NBSP}fps" },
        plan.mediaBitrateKbps()?.let { formatStatsBitrate(it * 1_000L) },
    ))
    row(resources, R.string.player_stats_dynamicRange, dynamicRangeLabel(plan, resources))
    row(resources, R.string.player_hud_audio, joined(
        context.audioLanguage,
        listOfNotNull(audioFormatShortName(audioCodec), audioChannels?.let { channelsLabel(it, resources) })
            .joinToString(" ").ifBlank { null },
    ))
    row(resources, R.string.player_stats_subtitles, context.subtitles)
    // The speed is the viewer's own setting; a stat only while it changes what the other rows mean.
    row(resources, R.string.player_stats_playbackRate, context.speed.takeIf { kotlin.math.abs(it - 1.0) > 0.001 }
        ?.let { LocaleFormat.decimal(it, maxFractionDigits = 2) + "×" })
    // The server's reason and warnings share one label; only the first row carries it.
    val notes = listOfNotNull(reasonLabel(plan?.decisionTrace?.firstOrNull())) +
        plan?.degradationWarnings.orEmpty().mapNotNull { it.message.trim().ifEmpty { null } }
    notes.forEachIndexed { index, note ->
        add(PlaybackStatsRow(if (index == 0) resources.getString(R.string.player_settings_diagnostics) else "", note))
    }
}

private fun PlayerStatsSnapshot.streamRows(context: PlaybackStatsContext, resources: Resources) = buildList {
    // Nothing to say before the player reports anything at all.
    if (this@streamRows != PlayerStatsSnapshot()) {
        row(resources, R.string.player_stats_playbackStatus, resources.getString(statusLabel(context)))
    }
    row(resources, R.string.player_stats_forwardBuffer, context.bufferedAheadSeconds
        ?.let { LocaleFormat.decimal(it.coerceAtLeast(0.0), maxFractionDigits = 1) + "${NBSP}s" })
    // Media3's bandwidth estimate: the network's speed, never the media's bitrate.
    row(resources, R.string.player_stats_networkThroughput, bitrateBps?.let(::formatStatsBitrate))
    if (hasPerformanceEvidence()) {
        row(resources, R.string.player_stats_droppedFrames, LocaleFormat.integer(droppedFrames))
    }
    row(resources, R.string.player_stats_audioUnderruns, audioUnderruns.takeIf { it > 0 }?.let { LocaleFormat.integer(it) })
}

@StringRes
private fun PlayerStatsSnapshot.statusLabel(context: PlaybackStatsContext): Int = when {
    context.hasEnded -> R.string.player_stats_phaseEnded
    context.isPlaying -> R.string.player_stats_phasePlaying
    seekStartedAtMs != null -> R.string.player_stats_phaseSeeking
    rebufferStartedAtMs != null -> R.string.player_stats_phaseRebuffering
    context.isPaused -> R.string.player_stats_phasePaused
    else -> R.string.common_loading
}

private fun PlayerStatsSnapshot.engineRows(context: PlaybackStatsContext, resources: Resources) = buildList {
    row(resources, R.string.player_stats_backend, backendDisplayName)
    row(resources, R.string.player_hud_route, backendRoute)
    row(resources, R.string.player_stats_delivery, deliveryLabel(context.plan, resources))
    row(resources, R.string.player_hud_statsSubtitleRenderer, subtitleRendering)
    row(resources, R.string.player_stats_videoDecoder, videoDecoderName)
    row(resources, R.string.player_stats_audioDecoder, audioDecoderName)
}

private fun PlayerStatsSnapshot.tvEngineRows(context: PlaybackStatsContext, resources: Resources) = buildList {
    row(resources, R.string.player_hud_route, backendRoute)
    row(resources, R.string.player_stats_delivery, deliveryLabel(context.plan, resources))
    row(resources, R.string.player_hud_video, videoDecoderName)
    row(resources, R.string.player_hud_audio, audioDecoderName)
    row(resources, R.string.player_stats_backend, backendDisplayName)
    row(resources, R.string.player_hud_statsSubtitleRenderer, subtitleRendering)
}

private fun deliveryLabel(plan: PlaybackExecutionPlan?, resources: Resources): String? = when (plan?.delivery) {
    PlaybackDelivery.ORIGINAL_HTTP -> R.string.player_stats_deliveryOriginalHttp
    PlaybackDelivery.SERVER_REMUX_PROGRESSIVE -> R.string.player_stats_deliveryServerRemux
    PlaybackDelivery.SERVER_REMUX_HLS -> R.string.player_stats_deliveryServerRemuxHls
    PlaybackDelivery.SERVER_TRANSCODE_HLS -> R.string.player_stats_deliveryServerTranscodeHls
    PlaybackDelivery.CLIENT_LOCAL_NORMALIZATION, null -> null
}?.let(resources::getString)

private fun MutableList<PlaybackStatsRow>.row(resources: Resources, @StringRes label: Int, value: String?) {
    value?.trim()?.ifEmpty { null }?.let { add(PlaybackStatsRow(resources.getString(label), it)) }
}

private fun joined(vararg parts: String?): String? =
    parts.mapNotNull { it?.trim()?.ifEmpty { null } }.joinToString(" · ").ifEmpty { null }

/** What is delivered: the plan's rate for a transcode, else the file's own. */
private fun PlaybackExecutionPlan?.mediaBitrateKbps(): Int? = when (this?.delivery) {
    null -> null
    PlaybackDelivery.SERVER_TRANSCODE_HLS -> effectiveRecipe?.bitrateKbps
    else -> sourceFile.bitrateKbps
}?.takeIf { it > 0 }

/** The range on screen, or "source → screen" when the server or this device converts it. */
private fun PlayerStatsSnapshot.dynamicRangeLabel(plan: PlaybackExecutionPlan?, resources: Resources): String? {
    // Media3 reports HDR10+ as plain PQ; the plan knows the stream carries it.
    // Until the decoder reports a range, the plan's own output range stands in.
    val shown = when {
        hdrMode == null -> planRangeName(plan?.effectiveRecipe?.dynamicRange)
        hdrMode == "HDR10" && plan?.claims?.video?.hdr10Plus == true -> "HDR10+"
        else -> hdrMode
    }
    val source = planRangeName(plan?.sourceFile?.dynamicRange)
    fun named(range: String): String = plan?.sourceFile?.dolbyVisionProfile
        ?.takeIf { range == "Dolby Vision" }
        ?.let { resources.getString(R.string.player_stats_dolbyVisionProfile, LocaleFormat.integer(it)) }
        ?: range
    return when {
        shown == null -> source?.let(::named)
        source == null || source == shown -> named(shown)
        else -> "${named(source)} → $shown"
    }
}

private fun planRangeName(range: String?): String? = when (range?.trim()?.lowercase(Locale.US)) {
    "sdr" -> "SDR"
    "hdr10" -> "HDR10"
    "hdr10_plus", "hdr10+" -> "HDR10+"
    "hlg" -> "HLG"
    "dolby_vision" -> "Dolby Vision"
    else -> null
}

/** The server's reason code in words: `video_codec_unsupported` reads "Video codec unsupported". */
private fun reasonLabel(code: String?): String? =
    code?.trim()?.replace('_', ' ')?.ifEmpty { null }
        ?.replaceFirstChar { it.titlecase(Locale.US) }
        ?.replace("Hls ", "HLS ")

private fun containerLabel(container: String?): String? = when (val value = container?.trim()?.lowercase(Locale.US)) {
    null, "" -> null
    "matroska", "mkv" -> "MKV"
    "mpegts", "mpeg-ts", "ts" -> "MPEG-TS"
    "quicktime", "mov" -> "MOV"
    else -> value.uppercase(Locale.US)
}

private fun channelsLabel(channels: Int, resources: Resources): String? = when {
    channels <= 0 -> null
    channels == 1 -> resources.getString(R.string.detail_mono)
    channels == 2 -> resources.getString(R.string.detail_stereo)
    channels == 6 -> "5.1"
    channels == 8 -> "7.1"
    else -> resources.getQuantityString(R.plurals.player_stats_channelCount, channels, channels)
}

fun formatStatsBitrate(bps: Long): String = when {
    bps >= 1_000_000 -> LocaleFormat.decimal(bps / 1_000_000.0, maxFractionDigits = 1) + "${NBSP}Mbps"
    bps >= 1_000 -> LocaleFormat.decimal(bps / 1_000.0, maxFractionDigits = 0) + "${NBSP}Kbps"
    else -> LocaleFormat.integer(bps) + "${NBSP}bps"
}
