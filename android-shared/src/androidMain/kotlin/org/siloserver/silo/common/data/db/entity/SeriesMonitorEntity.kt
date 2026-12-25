package org.siloserver.silo.common.data.db.entity

import androidx.room.ColumnInfo
import androidx.room.Entity

/** The device's copy of one of its server series monitors, so the list shows offline. */
@Entity(tableName = "series_monitors", primaryKeys = ["serverId", "accountId", "profileId", "id"])
data class SeriesMonitorEntity(
    val serverId: String,
    /** Saved account ([org.siloserver.silo.model.server.AccountEntry.localAccountId]); '' = no saved account. */
    val accountId: String,
    val profileId: String,
    val id: String,
    val seriesId: String,
    val seriesTitle: String?,
    val mode: String,
    val targetSeason: Int?,
    /** Comma-separated; only a monitor for specific seasons has any. */
    val seasonNumbers: String,
    @ColumnInfo(defaultValue = "0")
    val deleteWatched: Boolean,
    val maxStorageBytes: Long,
    val quality: String?,
    val active: Boolean,
    val etag: String,
    /** The viewer stopped it and the server hasn't confirmed yet. Never shown, never synced. */
    val stopPending: Boolean = false,
)
