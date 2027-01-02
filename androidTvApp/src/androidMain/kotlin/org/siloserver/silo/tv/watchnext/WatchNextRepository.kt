package org.siloserver.silo.tv.watchnext

import android.annotation.SuppressLint
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.net.Uri
import androidx.tvprovider.media.tv.TvContractCompat
import androidx.tvprovider.media.tv.WatchNextProgram
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.siloserver.silo.common.i18n.AppLocales
import org.siloserver.silo.common.i18n.text
import kotlin.coroutines.coroutineContext

@SuppressLint("RestrictedApi")
class WatchNextRepository(private val context: Context) {
    internal val writeGate = WatchNextWriteGate()

    fun invalidate() = writeGate.invalidate()

    suspend fun diffAndApply(
        remoteFields: List<WatchNextProgramFields>,
        run: Long,
        authority: suspend () -> Boolean,
    ): DiffResult? =
        withContext(Dispatchers.IO) {
            writeGate.write(run, authority) {
                val resolver = context.contentResolver
                val existing = readOurExistingPrograms()
                // Collapse duplicate externalIds up front: without this, two remote
                // rows sharing an externalId both hit the insert branch (measured
                // against the same pre-loop snapshot) and the second becomes an
                // orphan the delete pass never reaches.
                val remote = remoteFields.distinctBy { it.externalId }
                val remoteByExternalId = remote.associateBy { it.externalId }

                var inserted = 0
                var updated = 0
                var deleted = 0
                // For cards nothing dates (next-up ones leading their row):
                // one millisecond apart, so they keep the server's order.
                var undatedTime = System.currentTimeMillis()

                for (fields in remote) {
                    // Cooperative cancellation: a cancelled worker (profile switch /
                    // sign-out) stops before writing so it can't repopulate the
                    // previous profile's tiles into the shared launcher provider.
                    coroutineContext.ensureActive()
                    if (!writeGate.allowed(run, authority)) return@write null
                    val row = existing[fields.externalId]
                    val values = fields.toContentValues()
                    // Launchers leave out a card without this time. Stamped
                    // once: a card dated anew on every sync would keep
                    // jumping ahead of what was really watched last.
                    if (fields.lastEngagementTimeMs == null && row?.hasEngagementTime != true) {
                        values.put(TvContractCompat.WatchNextPrograms.COLUMN_LAST_ENGAGEMENT_TIME_UTC_MILLIS, undatedTime--)
                    }
                    if (row == null) {
                        val uri = resolver.insert(
                            TvContractCompat.WatchNextPrograms.CONTENT_URI,
                            values,
                        )
                        if (uri != null) inserted++
                    } else {
                        val rowUri = ContentUris.withAppendedId(
                            TvContractCompat.WatchNextPrograms.CONTENT_URI,
                            row.id,
                        )
                        val rows = resolver.update(rowUri, values, null, null)
                        if (rows > 0) updated++
                    }
                }

                for ((externalId, row) in existing) {
                    coroutineContext.ensureActive()
                    if (!writeGate.allowed(run, authority)) return@write null
                    if (externalId !in remoteByExternalId) {
                        val rowUri = ContentUris.withAppendedId(
                            TvContractCompat.WatchNextPrograms.CONTENT_URI,
                            row.id,
                        )
                        if (resolver.delete(rowUri, null, null) > 0) deleted++
                    }
                }

                DiffResult(inserted = inserted, updated = updated, deleted = deleted)
            }
        }

    suspend fun clearAll() = withContext(Dispatchers.IO) {
        writeGate.clear {
            val resolver = context.contentResolver
            for (row in readOurExistingPrograms().values) {
                val rowUri = ContentUris.withAppendedId(
                    TvContractCompat.WatchNextPrograms.CONTENT_URI,
                    row.id,
                )
                resolver.delete(rowUri, null, null)
            }
        }
    }

    private fun readOurExistingPrograms(): Map<String, ExistingRow> {
        val resolver = context.contentResolver
        val projection = arrayOf(
            TvContractCompat.WatchNextPrograms._ID,
            TvContractCompat.WatchNextPrograms.COLUMN_INTERNAL_PROVIDER_ID,
            TvContractCompat.WatchNextPrograms.COLUMN_LAST_ENGAGEMENT_TIME_UTC_MILLIS,
        )
        val result = mutableMapOf<String, ExistingRow>()
        resolver.query(
            TvContractCompat.WatchNextPrograms.CONTENT_URI,
            projection,
            null,
            null,
            null,
        )?.use { cursor ->
            val idIdx = cursor.getColumnIndexOrThrow(TvContractCompat.WatchNextPrograms._ID)
            val extIdx = cursor.getColumnIndexOrThrow(
                TvContractCompat.WatchNextPrograms.COLUMN_INTERNAL_PROVIDER_ID
            )
            val timeIdx = cursor.getColumnIndexOrThrow(
                TvContractCompat.WatchNextPrograms.COLUMN_LAST_ENGAGEMENT_TIME_UTC_MILLIS
            )
            while (cursor.moveToNext()) {
                val rowId = cursor.getLong(idIdx)
                val externalId = cursor.getString(extIdx) ?: continue
                result[externalId] = ExistingRow(rowId, hasEngagementTime = cursor.getLong(timeIdx) > 0)
            }
        }
        return result
    }

    private fun WatchNextProgramFields.toContentValues(): ContentValues {
        val localized = AppLocales.wrap(context)
        return WatchNextProgram.Builder()
            .setType(programType)
            .setWatchNextType(watchNextType)
            .setTitle(title.text(localized))
            .apply {
                episodeTitle?.let { setEpisodeTitle(it.text(localized)) }
                seasonNumber?.let { setSeasonNumber(it) }
                episodeNumber?.let { setEpisodeNumber(it) }
                durationMs?.let { setDurationMillis(it) }
                lastPlaybackPositionMs?.let { setLastPlaybackPositionMillis(it) }
            }
            .setPosterArtUri(Uri.parse(posterArtUri))
            .setPosterArtAspectRatio(posterArtAspectRatio)
            // Omitting the column leaves the row's own time untouched on update.
            .apply { lastEngagementTimeMs?.let { setLastEngagementTimeUtcMillis(it) } }
            .setIntentUri(Uri.parse(intentUri))
            .setInternalProviderId(externalId)
            .build()
            .toContentValues()
            // An update keeps every column it leaves out, so a card whose
            // progress was cleared would keep its old progress bar.
            .apply { CLEARED_WHEN_UNSET.filterNot(::containsKey).forEach(::putNull) }
    }

    private data class ExistingRow(val id: Long, val hasEngagementTime: Boolean)

    data class DiffResult(val inserted: Int, val updated: Int, val deleted: Int)

    private companion object {
        val CLEARED_WHEN_UNSET = listOf(
            TvContractCompat.WatchNextPrograms.COLUMN_EPISODE_TITLE,
            TvContractCompat.WatchNextPrograms.COLUMN_SEASON_DISPLAY_NUMBER,
            TvContractCompat.WatchNextPrograms.COLUMN_EPISODE_DISPLAY_NUMBER,
            TvContractCompat.WatchNextPrograms.COLUMN_DURATION_MILLIS,
            TvContractCompat.WatchNextPrograms.COLUMN_LAST_PLAYBACK_POSITION_MILLIS,
        )
    }
}
