package org.siloserver.silo.iptv.db

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import kotlinx.coroutines.flow.Flow

@Dao
interface IptvAccountDao {
    @Query("SELECT * FROM iptv_accounts ORDER BY createdAtMs ASC")
    fun observeAll(): Flow<List<IptvAccountEntity>>

    @Query("SELECT * FROM iptv_accounts ORDER BY createdAtMs ASC")
    suspend fun getAll(): List<IptvAccountEntity>

    @Query("SELECT * FROM iptv_accounts WHERE id = :id LIMIT 1")
    suspend fun getById(id: String): IptvAccountEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(account: IptvAccountEntity)

    @Query("DELETE FROM iptv_accounts WHERE id = :id")
    suspend fun deleteById(id: String)

    @Query(
        "UPDATE iptv_accounts SET lastError = :error WHERE id = :id",
    )
    suspend fun setLastError(id: String, error: String?)
}

@Dao
interface IptvCategoryDao {
    @Query("SELECT * FROM iptv_categories WHERE accountId = :accountId ORDER BY sortOrder ASC, name ASC")
    fun observeByAccount(accountId: String): Flow<List<IptvCategoryEntity>>

    @Query("SELECT * FROM iptv_categories ORDER BY sortOrder ASC, name ASC")
    fun observeAll(): Flow<List<IptvCategoryEntity>>

    @Query("SELECT * FROM iptv_categories WHERE accountId = :accountId ORDER BY sortOrder ASC, name ASC")
    suspend fun getByAccount(accountId: String): List<IptvCategoryEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(categories: List<IptvCategoryEntity>)

    @Query("DELETE FROM iptv_categories WHERE accountId = :accountId")
    suspend fun deleteByAccount(accountId: String)

    @Query("UPDATE iptv_categories SET isHidden = :hidden WHERE accountId = :accountId AND categoryId = :categoryId")
    suspend fun setHidden(accountId: String, categoryId: String, hidden: Boolean)

    @Query("UPDATE iptv_categories SET isLocked = :locked WHERE accountId = :accountId AND categoryId = :categoryId")
    suspend fun setLocked(accountId: String, categoryId: String, locked: Boolean)

    @Query("UPDATE iptv_categories SET sortOrder = :sortOrder WHERE accountId = :accountId AND categoryId = :categoryId")
    suspend fun setSortOrder(accountId: String, categoryId: String, sortOrder: Int)

    @Transaction
    suspend fun replaceForAccount(accountId: String, categories: List<IptvCategoryEntity>) {
        val existing = getByAccount(accountId).associateBy { it.categoryId }
        val merged = categories.map { incoming ->
            val old = existing[incoming.categoryId]
            if (old != null) {
                incoming.copy(
                    sortOrder = old.sortOrder,
                    isHidden = old.isHidden,
                    isLocked = old.isLocked || incoming.isLocked,
                )
            } else {
                incoming
            }
        }
        deleteByAccount(accountId)
        if (merged.isNotEmpty()) upsertAll(merged)
    }
}

@Dao
interface IptvChannelDao {
    @Query("SELECT * FROM iptv_channels WHERE accountId = :accountId ORDER BY sortOrder ASC, number ASC")
    fun observeByAccount(accountId: String): Flow<List<IptvChannelEntity>>

    @Query("SELECT * FROM iptv_channels ORDER BY sortOrder ASC, number ASC")
    fun observeAll(): Flow<List<IptvChannelEntity>>

    @Query("SELECT * FROM iptv_channels WHERE accountId = :accountId ORDER BY sortOrder ASC, number ASC")
    suspend fun getByAccount(accountId: String): List<IptvChannelEntity>

    @Query("SELECT * FROM iptv_channels WHERE accountId = :accountId AND channelKey = :channelKey LIMIT 1")
    suspend fun getChannel(accountId: String, channelKey: String): IptvChannelEntity?

    @Query("SELECT DISTINCT epgChannelId FROM iptv_channels WHERE accountId = :accountId AND epgChannelId IS NOT NULL")
    suspend fun getEpgChannelIds(accountId: String): List<String>

    @Query("SELECT COUNT(*) FROM iptv_channels WHERE accountId = :accountId")
    suspend fun countByAccount(accountId: String): Int

    @Query("SELECT COUNT(*) FROM iptv_channels WHERE accountId = :accountId")
    fun observeCountByAccount(accountId: String): Flow<Int>

    @Query("SELECT * FROM iptv_channels WHERE name LIKE '%' || :query || '%' ORDER BY number ASC LIMIT :limit")
    suspend fun searchByName(query: String, limit: Int = 50): List<IptvChannelEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertBatch(channels: List<IptvChannelEntity>)

    @Query("DELETE FROM iptv_channels WHERE accountId = :accountId")
    suspend fun deleteByAccount(accountId: String)

    @Transaction
    suspend fun replaceForAccount(accountId: String, channels: List<IptvChannelEntity>) {
        deleteByAccount(accountId)
        channels.chunked(500).forEach { batch ->
            upsertBatch(batch)
        }
    }
}

@Dao
interface IptvProgramDao {
    @Query(
        """
        SELECT * FROM iptv_programs
        WHERE accountId = :accountId
          AND epgChannelId IN (:epgChannelIds)
          AND endUtcMs > :windowStartMs
          AND startUtcMs < :windowEndMs
        ORDER BY epgChannelId ASC, startUtcMs ASC
        """,
    )
    suspend fun getProgramsInWindow(
        accountId: String,
        epgChannelIds: List<String>,
        windowStartMs: Long,
        windowEndMs: Long,
    ): List<IptvProgramEntity>

    @Query(
        """
        SELECT * FROM iptv_programs
        WHERE accountId = :accountId
          AND epgChannelId = :epgChannelId
          AND endUtcMs > :windowStartMs
          AND startUtcMs < :windowEndMs
        ORDER BY startUtcMs ASC
        """,
    )
    suspend fun getProgramsForChannel(
        accountId: String,
        epgChannelId: String,
        windowStartMs: Long,
        windowEndMs: Long,
    ): List<IptvProgramEntity>

    @Query(
        """
        SELECT * FROM iptv_programs
        WHERE (title LIKE '%' || :query || '%' OR description LIKE '%' || :query || '%')
          AND endUtcMs > :minEndMs
        ORDER BY startUtcMs ASC
        LIMIT :limit
        """,
    )
    suspend fun searchPrograms(
        query: String,
        minEndMs: Long,
        limit: Int = 60,
    ): List<IptvProgramEntity>

    @Query("SELECT MAX(endUtcMs) FROM iptv_programs WHERE accountId = :accountId")
    suspend fun maxProgramEndMs(accountId: String): Long?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertBatch(programs: List<IptvProgramEntity>)

    @Query("DELETE FROM iptv_programs WHERE accountId = :accountId")
    suspend fun deleteByAccount(accountId: String)

    @Query("DELETE FROM iptv_programs WHERE accountId = :accountId AND epgChannelId = :epgChannelId")
    suspend fun deleteForChannel(accountId: String, epgChannelId: String)

    @Query("DELETE FROM iptv_programs WHERE endUtcMs < :cutoffMs")
    suspend fun pruneEndedBefore(cutoffMs: Long)
}

@Dao
interface IptvChannelPrefsDao {
    @Query("SELECT * FROM iptv_channel_prefs")
    fun observeAll(): Flow<List<IptvChannelPrefsEntity>>

    @Query("SELECT * FROM iptv_channel_prefs")
    suspend fun getAll(): List<IptvChannelPrefsEntity>

    @Query("SELECT * FROM iptv_channel_prefs WHERE accountId = :accountId AND channelKey = :channelKey LIMIT 1")
    suspend fun get(accountId: String, channelKey: String): IptvChannelPrefsEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(prefs: IptvChannelPrefsEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(prefs: List<IptvChannelPrefsEntity>)

    @Query("DELETE FROM iptv_channel_prefs WHERE accountId = :accountId")
    suspend fun deleteByAccount(accountId: String)
}

@Dao
interface IptvCustomGroupDao {
    @Query("SELECT * FROM iptv_custom_groups ORDER BY sortOrder ASC, name ASC")
    fun observeAll(): Flow<List<IptvCustomGroupEntity>>

    @Query("SELECT * FROM iptv_custom_groups ORDER BY sortOrder ASC, name ASC")
    suspend fun getAll(): List<IptvCustomGroupEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(group: IptvCustomGroupEntity)

    @Query("DELETE FROM iptv_custom_groups WHERE id = :id")
    suspend fun deleteById(id: String)
}

@Dao
interface IptvReminderDao {
    @Query("SELECT * FROM iptv_reminders ORDER BY startUtcMs ASC")
    fun observeAll(): Flow<List<IptvReminderEntity>>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(reminder: IptvReminderEntity)

    @Query("DELETE FROM iptv_reminders WHERE id = :id")
    suspend fun deleteById(id: String)

    @Query("DELETE FROM iptv_reminders WHERE endUtcMs < :cutoffMs")
    suspend fun pruneEndedBefore(cutoffMs: Long)
}

@Dao
interface IptvRequestLogDao {
    @Insert
    suspend fun insert(log: IptvRequestLogEntity)

    @Query("SELECT COUNT(*) FROM iptv_request_logs WHERE timestampMs >= :sinceMs")
    fun observeCountSince(sinceMs: Long): Flow<Int>

    @Query("SELECT COUNT(*) FROM iptv_request_logs WHERE accountId = :accountId AND timestampMs >= :sinceMs")
    suspend fun countForAccountSince(accountId: String, sinceMs: Long): Int

    @Query("SELECT * FROM iptv_request_logs ORDER BY timestampMs DESC LIMIT :limit")
    fun observeRecent(limit: Int = 100): Flow<List<IptvRequestLogEntity>>

    @Query("DELETE FROM iptv_request_logs WHERE timestampMs < :cutoffMs")
    suspend fun pruneBefore(cutoffMs: Long)

    @Query("DELETE FROM iptv_request_logs WHERE accountId = :accountId")
    suspend fun deleteByAccount(accountId: String)
}
