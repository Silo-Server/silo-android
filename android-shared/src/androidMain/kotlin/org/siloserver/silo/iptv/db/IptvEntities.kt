package org.siloserver.silo.iptv.db

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

@Entity(tableName = "iptv_accounts")
data class IptvAccountEntity(
    @PrimaryKey val id: String,
    val name: String,
    /** "XTREAM" or "M3U" */
    val type: String,
    /** Xtream base URL (scheme://host[:port]) or M3U playlist URL. */
    val serverUrl: String,
    /** Optional custom XMLTV EPG URL (overrides provider EPG if non-blank). */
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
)

@Entity(
    tableName = "iptv_categories",
    primaryKeys = ["accountId", "categoryId"],
    indices = [Index(value = ["accountId", "sortOrder"])],
)
data class IptvCategoryEntity(
    val accountId: String,
    val categoryId: String,
    val name: String,
    val sortOrder: Int = 0,
    val isAdult: Boolean = false,
    val isHidden: Boolean = false,
    val isLocked: Boolean = false,
)

@Entity(
    tableName = "iptv_channels",
    primaryKeys = ["accountId", "channelKey"],
    indices = [
        Index(value = ["accountId", "categoryId", "sortOrder"]),
        Index(value = ["accountId", "epgChannelId"]),
        Index(value = ["accountId", "number"]),
    ],
)
data class IptvChannelEntity(
    val accountId: String,
    val channelKey: String,
    val streamId: Int,
    val number: Int,
    val name: String,
    val categoryId: String,
    /** Non-null for M3U channels; null for Xtream (built dynamically from credentials + format). */
    val streamUrl: String? = null,
    val logoUrl: String? = null,
    val epgChannelId: String? = null,
    val hasArchive: Boolean = false,
    val archiveDays: Int = 0,
    val isAdult: Boolean = false,
    val userAgent: String? = null,
    val referrer: String? = null,
    val sortOrder: Int = 0,
)

@Entity(
    tableName = "iptv_programs",
    primaryKeys = ["accountId", "epgChannelId", "startUtcMs"],
    indices = [
        Index(value = ["accountId", "epgChannelId", "startUtcMs", "endUtcMs"]),
        Index(value = ["accountId", "endUtcMs"]),
    ],
)
data class IptvProgramEntity(
    val accountId: String,
    val epgChannelId: String,
    val startUtcMs: Long,
    val endUtcMs: Long,
    val title: String,
    val description: String? = null,
    val category: String? = null,
    val hasArchive: Boolean = false,
)

@Entity(
    tableName = "iptv_channel_prefs",
    primaryKeys = ["accountId", "channelKey"],
)
data class IptvChannelPrefsEntity(
    val accountId: String,
    val channelKey: String,
    val isFavorite: Boolean = false,
    val favoriteOrder: Int = 0,
    val isHidden: Boolean = false,
    val customNumber: Int? = null,
    val customGroupId: String? = null,
    val lastWatchedAtMs: Long? = null,
)

@Entity(tableName = "iptv_custom_groups")
data class IptvCustomGroupEntity(
    @PrimaryKey val id: String,
    val name: String,
    val sortOrder: Int = 0,
)

@Entity(tableName = "iptv_reminders")
data class IptvReminderEntity(
    @PrimaryKey val id: String,
    val accountId: String,
    val channelKey: String,
    val channelName: String,
    val programTitle: String,
    val startUtcMs: Long,
    val endUtcMs: Long,
)

@Entity(
    tableName = "iptv_request_logs",
    indices = [Index(value = ["timestampMs"]), Index(value = ["accountId", "timestampMs"])],
)
data class IptvRequestLogEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0L,
    val accountId: String,
    val endpointName: String,
    val statusCode: Int,
    val bytes: Long,
    val durationMs: Long,
    val timestampMs: Long,
    val errorMessage: String? = null,
)
