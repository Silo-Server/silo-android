package org.siloserver.silo.common.data.db.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import kotlinx.coroutines.flow.Flow
import org.siloserver.silo.common.data.db.entity.SeriesMonitorEntity

@Dao
interface SeriesMonitorDao {
    @Query("SELECT * FROM series_monitors WHERE serverId = :serverId AND accountId = :accountId AND profileId = :profileId")
    fun observe(serverId: String, accountId: String, profileId: String): Flow<List<SeriesMonitorEntity>>

    @Query("SELECT * FROM series_monitors WHERE serverId = :serverId AND accountId = :accountId AND profileId = :profileId")
    suspend fun all(serverId: String, accountId: String, profileId: String): List<SeriesMonitorEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(row: SeriesMonitorEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(rows: List<SeriesMonitorEntity>)

    @Query("UPDATE series_monitors SET stopPending = 1 WHERE serverId = :serverId AND accountId = :accountId AND profileId = :profileId AND id = :id")
    suspend fun markStopped(serverId: String, accountId: String, profileId: String, id: String)

    @Query("DELETE FROM series_monitors WHERE serverId = :serverId AND accountId = :accountId AND profileId = :profileId AND id = :id")
    suspend fun delete(serverId: String, accountId: String, profileId: String, id: String)

    @Query("DELETE FROM series_monitors WHERE serverId = :serverId AND accountId = :accountId AND profileId = :profileId AND stopPending = 0")
    suspend fun deleteListed(serverId: String, accountId: String, profileId: String)

    /** Takes over a complete read of the server's list; a stop still on its way stays. */
    @Transaction
    suspend fun replaceListed(serverId: String, accountId: String, profileId: String, rows: List<SeriesMonitorEntity>) {
        deleteListed(serverId, accountId, profileId)
        upsertAll(rows)
    }
}
