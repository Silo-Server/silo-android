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
import org.siloserver.silo.model.server.ServerEntry
import org.siloserver.silo.network.AndroidServerRegistry
import org.siloserver.silo.network.DefaultIdentityTransitionBarrier
import org.siloserver.silo.network.IdentityTransitionKind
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
    fun `a profile switch stops a removal without costing anybody a download`() = runTest {
        // Each switch happens at one point: right after the tap, or while the second transfer is being stopped.
        for ((switchAt, expected) in listOf(null to listOf("other", "switched"), "tap" to emptyList(), "switched" to listOf("other"))) {
            val prefs = context.getSharedPreferences("other-downloads-$switchAt", Context.MODE_PRIVATE).apply { edit().clear().commit() }
            val registry = AndroidServerRegistry(prefs)
            val server = registry.addOrUpdate("https://one.example")
            val barrier = DefaultIdentityTransitionBarrier()
            val saved = object : ServerRegistry by registry {
                override val activeServerId = MutableStateFlow(server)
                override val activeAccountId = MutableStateFlow("account")
                override val activeEntry = MutableStateFlow(ServerEntry(id = server, url = "https://one.example", profileId = "asked"))
            }
            val store = DownloadMetadataStore(db)
            listOf("other", "switched", "asked").forEachIndexed { index, profile ->
                val record = DownloadRecord(profile, contentId = "c$index", mediaFileId = index, kind = "queued", status = "completed", createdAt = "")
                store.writeSidecar(server, "account", profile, DownloadSidecar(record = record, title = profile, updatedAtMs = 9L - index))
            }
            var openProfile = "asked"
            suspend fun switch() = barrier.changing(IdentityTransitionKind.PROFILE_SWITCH) { openProfile = "switched" }
            val removed = mutableListOf<String>()
            val cleanup = cleanup(removed) { if (it == switchAt) switch() }
            val downloads = OtherDownloads(store, DownloadStorage(context), saved, cleanup, barrier, { openProfile }, { null })

            val asker = checkNotNull(downloads.asker())
            if (switchAt == "tap") switch()
            downloads.remove(server, asker)

            assertEquals(expected, removed, "switch at $switchAt")
        }
    }

    /** Records what is deleted. [stopping] runs where the real one waits for the transfer to stop. */
    private fun cleanup(removed: MutableList<String>, stopping: suspend (String) -> Unit = {}) = object : RevokedDownloadCleanupPort {
        override suspend fun removeLocalCopy(
            serverId: String, accountId: String, profileId: String, recordId: String, mediaFileId: Int,
            ifAllowed: suspend (delete: suspend () -> Boolean) -> Boolean,
        ): Boolean {
            stopping(recordId)
            return ifAllowed { removed += recordId; true }
        }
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
            override val activeEntry = MutableStateFlow(ServerEntry(id = server, url = "https://one.example", profileId = "mine"))
        }
        val store = DownloadMetadataStore(db)
        listOf("mine", "other").forEachIndexed { index, profile ->
            val record = DownloadRecord(profile, contentId = "c$index", mediaFileId = index, kind = "queued", status = "completed", createdAt = "")
            store.writeSidecar(server, "", profile, DownloadSidecar(record = record, title = profile, updatedAtMs = 9L - index))
        }
        val removed = mutableListOf<String>()
        val downloads = OtherDownloads(
            store, DownloadStorage(context), registry, cleanup(removed), DefaultIdentityTransitionBarrier(), { "mine" }, { null },
        )
        downloads.remove(server, checkNotNull(downloads.asker()))
        assertEquals(listOf("other"), removed)

        // Deleting the profile takes them too, but not for an account they don't belong to.
        downloads.removeProfile(server, "someone-else", "mine")
        assertEquals(listOf("other"), removed)
        downloads.removeProfile(server, "account", "mine")
        assertEquals(listOf("other", "mine"), removed)
    }
}
