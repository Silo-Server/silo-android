package org.siloserver.silo.common.data.db.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import org.siloserver.silo.common.data.db.entity.CatalogCacheEntity

@Dao
interface CatalogCacheDao {

    @Query("""
        DELETE FROM catalog_cache WHERE serverId = :serverId AND accountId = :accountId AND profileId = :profileId
        AND (cacheKey LIKE 'item-detail:%' OR cacheKey LIKE 'seasons:%' OR cacheKey LIKE 'episodes:%')
    """)
    suspend fun deleteDetailMetadata(serverId: String, accountId: String, profileId: String)

    /** Home or one library's page, at every artwork width ([sized]) and as cached before widths ([legacy]). */
    @Query("""
        DELETE FROM catalog_cache WHERE serverId = :serverId AND accountId = :accountId AND profileId = :profileId
        AND (cacheKey = :legacy OR cacheKey LIKE :sized)
    """)
    suspend fun deleteSections(serverId: String, accountId: String, profileId: String, legacy: String, sized: String)

    /** [key], and [key] with a screen size after its `@`. */
    @Query("""
        SELECT cacheKey FROM catalog_cache WHERE serverId = :serverId AND accountId = :accountId AND profileId = :profileId
        AND (cacheKey = :key OR substr(cacheKey, 1, length(:key) + 1) = :key || '@')
    """)
    suspend fun sizedKeys(serverId: String, accountId: String, profileId: String, key: String): List<String>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(row: CatalogCacheEntity)

    @Query("SELECT * FROM catalog_cache WHERE serverId = :serverId AND accountId = :accountId AND profileId = :profileId AND cacheKey = :cacheKey")
    suspend fun get(serverId: String, accountId: String, profileId: String, cacheKey: String): CatalogCacheEntity?

    @Query("DELETE FROM catalog_cache WHERE serverId = :serverId AND accountId = :accountId AND profileId = :profileId AND cacheKey = :cacheKey")
    suspend fun delete(serverId: String, accountId: String, profileId: String, cacheKey: String)
}
