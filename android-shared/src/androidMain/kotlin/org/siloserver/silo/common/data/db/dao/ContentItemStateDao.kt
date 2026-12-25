package org.siloserver.silo.common.data.db.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import org.siloserver.silo.common.data.db.entity.ContentItemStateEntity

/**
 * Content-level user-state projection access. Partial-field merges
 * (a favorite toggle must not wipe an existing rating) are done as a
 * read-modify-write in the caller's transaction via [get] + [upsert].
 */
@Dao
interface ContentItemStateDao {

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(row: ContentItemStateEntity)

    @Query(
        "SELECT * FROM content_item_state " +
            "WHERE serverId = :serverId AND accountId = :accountId AND profileId = :profileId AND contentId = :contentId",
    )
    suspend fun get(serverId: String, accountId: String, profileId: String, contentId: String): ContentItemStateEntity?

    @Query(
        "SELECT * FROM content_item_state " +
            "WHERE serverId = :serverId AND accountId = :accountId AND profileId = :profileId AND favorite = 1",
    )
    suspend fun favorites(serverId: String, accountId: String, profileId: String): List<ContentItemStateEntity>

    /** Batch read for the card overlay. */
    @Query(
        "SELECT * FROM content_item_state " +
            "WHERE serverId = :serverId AND accountId = :accountId AND profileId = :profileId AND contentId IN (:contentIds)",
    )
    suspend fun getForContentIds(serverId: String, accountId: String, profileId: String, contentIds: List<String>): List<ContentItemStateEntity>

    @Query(
        "SELECT EXISTS(SELECT 1 FROM content_item_state " +
            "WHERE serverId = :serverId AND accountId = :accountId AND profileId = :profileId AND watchedUpdatedAtMs >= :sinceMs)",
    )
    suspend fun hasWatchedMarkSince(serverId: String, accountId: String, profileId: String, sinceMs: Long): Boolean

    // Revert a single optimistic field to "unknown" after its outbox op is dropped
    // (terminal server rejection) — the overlay then defers to server state.
    @Query("UPDATE content_item_state SET watched = NULL, watchedUpdatedAtMs = NULL WHERE serverId = :serverId AND accountId = :accountId AND profileId = :profileId AND contentId = :contentId")
    suspend fun clearWatched(serverId: String, accountId: String, profileId: String, contentId: String)

    @Query("UPDATE content_item_state SET favorite = NULL WHERE serverId = :serverId AND accountId = :accountId AND profileId = :profileId AND contentId = :contentId")
    suspend fun clearFavorite(serverId: String, accountId: String, profileId: String, contentId: String)

    @Query("UPDATE content_item_state SET ratingValue = NULL WHERE serverId = :serverId AND accountId = :accountId AND profileId = :profileId AND contentId = :contentId")
    suspend fun clearRating(serverId: String, accountId: String, profileId: String, contentId: String)

    @Query("DELETE FROM content_item_state WHERE serverId = :serverId AND accountId = :accountId AND profileId = :profileId AND contentId = :contentId")
    suspend fun delete(serverId: String, accountId: String, profileId: String, contentId: String)
}
