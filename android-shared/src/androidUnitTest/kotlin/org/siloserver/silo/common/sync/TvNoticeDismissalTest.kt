package org.siloserver.silo.common.sync

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.siloserver.silo.common.pairing.RegistryPairingAuthPort
import org.siloserver.silo.network.AndroidServerRegistry
import org.siloserver.silo.network.EncryptedTokenManagerImpl

@RunWith(RobolectricTestRunner::class)
class TvNoticeDismissalTest {
    private fun notice(id: String) = emptyBody.set("id", id).set("label", id)
    private var state = emptyBody.replaceRow("slots", tvSlot("tv")
        .replaceRow("notices", notice("first")).replaceRow("notices", notice("second")))

    private fun reader(onWrite: () -> Unit): TvSync {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val prefs = context.getSharedPreferences("notice-dismissal", Context.MODE_PRIVATE)
        val registry = AndroidServerRegistry(prefs)
        val tokens = EncryptedTokenManagerImpl(prefs, registry)
        val vault = object : RecordVault {
            override fun read() = state
            override fun write(doc: JsonObject) { onWrite(); state = doc }
            override fun lockAppKey(item: String) = error("unexpected")
            override fun newWrapKey() = error("unexpected")
            override fun wrapKey(info: JsonObject) = error("unexpected")
        }
        return TvSync(context, registry, tokens, RegistryPairingAuthPort(tokens, registry), vault) {
            error("Notice retries should not poll an idle inbox")
        }
    }

    @Test
    fun persistentFailureYieldsToLaterNoticesAndKeepsTheDismissalForTheNextCheck() = runTest {
        var writes = 0
        val receiver = reader { if (++writes <= 3) throw IOException("storage unavailable") }
        val job = launch { receiver.readForeground() }
        try {
            suspend fun next() = withTimeout(5_000) { receiver.removal.filterNotNull().first() }
            assertEquals("first", next())
            receiver.dismissRemoval()
            assertEquals("second", next())
            assertEquals(3, writes)
            assertEquals(2, state.rows("slots").single().rows("notices").size)
            receiver.dismissRemoval()
            testScheduler.runCurrent()
            assertTrue(job.isActive)
            assertEquals(4, writes)
            receiver.requestInboxRefresh()
            assertEquals("first", next())
            receiver.dismissRemoval()
            testScheduler.runCurrent()
            assertTrue(state.rows("slots").single().rows("notices").isEmpty())
        } finally {
            job.cancelAndJoin()
        }
    }

    @Test
    fun cancellationDuringDismissalEndsTheReaderImmediately() = runTest {
        var writes = 0
        val receiver = reader { writes++; throw CancellationException() }
        val job = launch { receiver.readForeground() }
        receiver.removal.filterNotNull().first()
        receiver.dismissRemoval()
        withTimeout(5_000) { job.join() }
        assertTrue(job.isCancelled)
        assertEquals(1, writes)
    }
}
