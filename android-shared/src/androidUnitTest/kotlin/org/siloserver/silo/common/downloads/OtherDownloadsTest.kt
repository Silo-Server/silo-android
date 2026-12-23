package org.siloserver.silo.common.downloads

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.siloserver.silo.common.data.db.SiloDatabase
import org.siloserver.silo.model.download.DownloadRecord
import org.siloserver.silo.model.download.DownloadSidecar
import org.siloserver.silo.model.server.AccountEntry
import org.siloserver.silo.network.AndroidServerRegistry
import org.siloserver.silo.network.ServerRegistry
import org.siloserver.silo.repository.port.RevokedDownloadCleanupPort
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals

@RunWith(RobolectricTestRunner::class)
class OtherDownloadsTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val db = Room.inMemoryDatabaseBuilder(context, SiloDatabase::class.java).allowMainThreadQueries().build()

    @AfterTest
    fun tearDown() = db.close()

    @Test
    fun `removing other data spares the profile that asked and the one switched to`() = runTest {
        val prefs = context.getSharedPreferences("other-downloads", Context.MODE_PRIVATE).apply { edit().clear().commit() }
        val registry = AndroidServerRegistry(prefs)
        val server = registry.addOrUpdate("https://one.example")
        registry.switchTo(server)
        val account = registry.activeAccountId.value.orEmpty()
        val storage = DownloadStorage(context).apply { if (account.isNotEmpty()) adoptLegacyFiles(server, account) }
        val store = DownloadMetadataStore(db)
        listOf("other", "asked", "switched").forEachIndexed { index, profile ->
            val record = DownloadRecord(profile, contentId = "c$index", mediaFileId = index, kind = "queued", status = "completed", createdAt = "")
            store.writeSidecar(server, account, profile, DownloadSidecar(record = record, title = profile, updatedAtMs = 9L - index))
        }
        var openProfile = "asked"
        val removed = mutableListOf<String>()
        val cleanup = object : RevokedDownloadCleanupPort {
            override suspend fun removeLocalCopy(
                serverId: String, accountId: String, profileId: String, recordId: String, mediaFileId: Int,
            ): Boolean {
                removed += recordId
                return true
            }
        }

        // The switch comes right after the tap, before the downloads are read.
        OtherDownloads(store, storage, registry, cleanup, { openProfile.also { openProfile = "switched" } }, { null }).remove(server)

        assertEquals(listOf("other"), removed)
    }

    @Test
    fun `downloads from before accounts existed stay with an account that has yet to take them over`() = runTest {
        val prefs = context.getSharedPreferences("other-downloads-legacy", Context.MODE_PRIVATE).apply { edit().clear().commit() }
        val saved = AndroidServerRegistry(prefs)
        val server = saved.addOrUpdate("https://one.example")
        saved.switchTo(server)
        val registry = object : ServerRegistry by saved {
            override val accounts = MutableStateFlow(listOf(AccountEntry("account", serverId = server, adoptsLegacyData = true)))
            override val activeAccountId = MutableStateFlow("account")
        }
        val store = DownloadMetadataStore(db)
        listOf("mine", "other").forEachIndexed { index, profile ->
            val record = DownloadRecord(profile, contentId = "c$index", mediaFileId = index, kind = "queued", status = "completed", createdAt = "")
            store.writeSidecar(server, "", profile, DownloadSidecar(record = record, title = profile, updatedAtMs = 9L - index))
        }
        val removed = mutableListOf<String>()
        val cleanup = object : RevokedDownloadCleanupPort {
            override suspend fun removeLocalCopy(
                serverId: String, accountId: String, profileId: String, recordId: String, mediaFileId: Int,
            ): Boolean {
                removed += recordId
                return true
            }
        }

        OtherDownloads(store, DownloadStorage(context), registry, cleanup, { "mine" }, { null }).remove(server)

        assertEquals(listOf("other"), removed)
    }
}
