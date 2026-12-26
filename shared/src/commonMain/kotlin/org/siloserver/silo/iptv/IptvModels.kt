package org.siloserver.silo.iptv

import kotlinx.serialization.Serializable

@Serializable
enum class IptvAccountType {
    XTREAM,
    M3U,
}

@Serializable
enum class IptvStreamFormat(val extension: String, val displayLabel: String) {
    MPEG_TS("ts", "MPEG-TS (.ts)"),
    HLS("m3u8", "HLS (.m3u8)"),
    ;

    companion object {
        fun fromRaw(raw: String?): IptvStreamFormat = when (raw?.lowercase()) {
            "m3u8", "hls" -> HLS
            else -> MPEG_TS
        }
    }
}

@Serializable
enum class IptvBufferSize(val label: String, val minBufferMs: Int, val maxBufferMs: Int, val playbackStartMs: Int, val rebufferMs: Int) {
    ZERO("Fast Zap", 1_500, 12_000, 1_000, 2_000),
    NORMAL("Normal", 4_000, 30_000, 2_000, 4_000),
    LARGE("Large", 15_000, 60_000, 5_000, 8_000),
    ;

    companion object {
        fun fromRaw(raw: String?): IptvBufferSize =
            entries.firstOrNull { it.name.equals(raw, ignoreCase = true) } ?: NORMAL
    }
}

@Serializable
data class IptvAccount(
    val id: String,
    val name: String,
    val type: IptvAccountType,
    val serverUrl: String,
    val epgUrl: String? = null,
    val username: String? = null,
    val status: String? = null,
    val expiresAtEpochMs: Long? = null,
    val activeConnections: Int? = null,
    val maxConnections: Int? = null,
    val serverTimeZone: String? = null,
    val isTrial: Boolean = false,
    val lastChannelSyncMs: Long? = null,
    val lastEpgSyncMs: Long? = null,
    val epgEtag: String? = null,
    val epgLastModified: String? = null,
    val lastError: String? = null,
    val enabled: Boolean = true,
    val createdAtMs: Long = 0L,
) {
    val isActive: Boolean
        get() = enabled && (status == null || status.equals("active", ignoreCase = true))
}

@Serializable
data class IptvCategory(
    val accountId: String,
    val categoryId: String,
    val name: String,
    val sortOrder: Int = 0,
    val isAdult: Boolean = false,
    val isHidden: Boolean = false,
    val isLocked: Boolean = false,
)

@Serializable
data class IptvChannel(
    val accountId: String,
    val channelKey: String,
    val streamId: Int,
    val number: Int,
    val name: String,
    val categoryId: String,
    val streamUrl: String? = null,
    val logoUrl: String? = null,
    val epgChannelId: String? = null,
    val hasArchive: Boolean = false,
    val archiveDays: Int = 0,
    val isAdult: Boolean = false,
    val userAgent: String? = null,
    val referrer: String? = null,
    val sortOrder: Int = 0,
) {
    /** Stable key matching XMLTV `<channel id>` or Xtream `epg_channel_id`. */
    val effectiveEpgKey: String?
        get() = epgChannelId?.trim()?.takeIf { it.isNotEmpty() }
}

@Serializable
data class IptvProgram(
    val accountId: String,
    val epgChannelId: String,
    val startUtcMs: Long,
    val endUtcMs: Long,
    val title: String,
    val description: String? = null,
    val category: String? = null,
    val hasArchive: Boolean = false,
) {
    val durationMs: Long
        get() = (endUtcMs - startUtcMs).coerceAtLeast(0L)

    fun isLiveAt(nowMs: Long): Boolean = nowMs in startUtcMs until endUtcMs
    fun isPastAt(nowMs: Long): Boolean = endUtcMs <= nowMs
    fun isUpcomingAt(nowMs: Long): Boolean = startUtcMs > nowMs

    fun progressAt(nowMs: Long): Float {
        if (durationMs <= 0L) return 0f
        return ((nowMs - startUtcMs).toFloat() / durationMs.toFloat()).coerceIn(0f, 1f)
    }
}

@Serializable
data class IptvChannelPrefs(
    val accountId: String,
    val channelKey: String,
    val isFavorite: Boolean = false,
    val favoriteOrder: Int = 0,
    val isHidden: Boolean = false,
    val customNumber: Int? = null,
    val customGroupId: String? = null,
    val lastWatchedAtMs: Long? = null,
)

@Serializable
data class IptvCustomGroup(
    val id: String,
    val name: String,
    val sortOrder: Int = 0,
)

@Serializable
data class IptvReminder(
    val id: String,
    val accountId: String,
    val channelKey: String,
    val channelName: String,
    val programTitle: String,
    val startUtcMs: Long,
    val endUtcMs: Long,
)

data class IptvPlaybackStats(
    val instantBitrateMbps: Double? = null,
    val avgBitrateMbps: Double? = null,
    val peakBitrateMbps: Double? = null,
    val lowBitrateMbps: Double? = null,
    val bitrateHistoryMbps: List<Double> = emptyList(),
    val forwardBufferSeconds: Double? = null,
    val liveLatencySeconds: Double = 0.0,
    val droppedFrames: Int = 0,
    val renderedFrames: Int? = null,
    val videoCodec: String? = null,
    val resolution: String? = null,
    val frameRate: String? = null,
    val colorInfo: String? = null,
    val videoDecoder: String? = null,
    val audioCodec: String? = null,
    val audioChannels: String? = null,
    val audioSampleRate: String? = null,
    val audioBitrate: String? = null,
    val protocol: String? = null,
    val container: String? = null,
    val throughputMbps: Double? = null,
    val errorCount: Int = 0,
    val reconnectCount: Int = 0,
    val providerLabel: String = "IPTV",
    val streamIdLabel: String = "–",
    val uptimeSeconds: Long = 0L,
    val formatBadge: String? = null,
    val fpsBadge: String? = null,
    val audioBadge: String? = null,
)

@Serializable
data class IptvBackupAccount(
    val id: String,
    val name: String,
    val type: IptvAccountType,
    val serverUrl: String,
    val epgUrl: String? = null,
    val username: String? = null,
    val password: String? = null,
)

@Serializable
data class IptvBackupPayload(
    val version: Int = 1,
    val exportedAtMs: Long,
    val accounts: List<IptvBackupAccount> = emptyList(),
    val channelPrefs: List<IptvChannelPrefs> = emptyList(),
    val customGroups: List<IptvCustomGroup> = emptyList(),
    val hiddenCategoryKeys: List<String> = emptyList(),
    val lockedCategoryKeys: List<String> = emptyList(),
    val categoryOrder: Map<String, Int> = emptyMap(),
)

object IptvAdultDetector {
    private val adultKeywords = listOf(
        "adult", "xxx", "18+", "+18", "porn", "erotic", "nsfw", "for adults", "playboy", "brazzers",
    )

    fun isLikelyAdult(name: String): Boolean {
        val lower = name.lowercase()
        return adultKeywords.any { lower.contains(it) }
    }
}
