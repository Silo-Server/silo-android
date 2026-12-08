package org.siloserver.silo.common.downloads

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Bundle
import androidx.test.core.app.ApplicationProvider
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Deletes made while an SD card is out run on that card once it is back, and only there. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class MediaStoreVolumeDeletesTest {

    private lateinit var provider: RecordingProvider
    private val mounted = mutableSetOf(PRIMARY)
    private lateinit var volumes: DownloadVolumes
    private lateinit var store: MediaStorePublicDownloadStore

    @Before
    fun setUp() {
        provider = Robolectric.setupContentProvider(RecordingProvider::class.java, "media")
        volumes = DownloadVolumes(ApplicationProvider.getApplicationContext()) { mounted.toSet() }
        store = MediaStorePublicDownloadStore(ApplicationProvider.getApplicationContext(), volumes)
        volumes.recordWrite(PRIMARY)
        volumes.recordWrite(CARD)
    }

    @Test
    fun `a delete made while the card is out runs on the card once it is back`() {
        store.delete(listOf(listOf("srv", "prof")), 4, uriString = null)
        assertTrue(provider.deletes.none { it.volume == CARD })

        store.finishVolumeDeletes()
        assertTrue(provider.deletes.none { it.volume == CARD }, "Card still out: nothing to run yet")

        mounted += CARD
        val before = provider.deletes.size
        store.finishVolumeDeletes()
        val replayed = provider.deletes.drop(before)
        assertTrue(replayed.isNotEmpty())
        assertTrue(replayed.all { it.volume == CARD }, "An owed delete touches only its own volume")
        assertTrue(replayed.all { it.arguments.single().endsWith("/srv/prof/4/") })

        store.finishVolumeDeletes()
        assertEquals(before + replayed.size, provider.deletes.size, "An owed delete runs once")
    }

    @Test
    fun `owed deletes run before the next download is inserted`() {
        store.deleteAll(listOf("srv"))
        mounted += CARD

        store.create(listOf(listOf("srv", "prof")), 7, "Movie.mp4", "mp4", "movie")

        val cardDelete = provider.events.indexOfFirst { it.startsWith("delete:$CARD") }
        val insert = provider.events.indexOfFirst { it.startsWith("insert:") }
        assertTrue(cardDelete in 0 until insert, "Events: ${provider.events}")
    }

    data class Delete(val volume: String, val arguments: List<String>)

    class RecordingProvider : ContentProvider() {
        val deletes = mutableListOf<Delete>()
        val events = mutableListOf<String>()

        override fun onCreate(): Boolean = true

        override fun delete(uri: Uri, extras: Bundle?): Int {
            val volume = uri.pathSegments.first()
            deletes += Delete(volume, extras?.getStringArray(android.content.ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS).orEmpty().toList())
            events += "delete:$volume"
            return 0
        }

        override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0

        override fun insert(uri: Uri, values: ContentValues?): Uri {
            events += "insert:${uri.pathSegments.first()}"
            return uri.buildUpon().appendPath("1").build()
        }

        override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): Cursor =
            MatrixCursor(projection ?: emptyArray())

        override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0

        override fun getType(uri: Uri): String? = null
    }

    private companion object {
        const val PRIMARY = "external_primary"
        const val CARD = "1234-abcd"
    }
}
