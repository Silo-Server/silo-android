package org.siloserver.silo.tv.cast

import android.app.Application
import java.net.ConnectException
import kotlin.test.*
import kotlinx.serialization.SerializationException
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog
import org.siloserver.silo.cast.SiloCastHandoffCancel
import org.siloserver.silo.cast.SiloCastMessage
import org.siloserver.silo.tv.cast.ReceiverOverTheWire.Companion.ADDRESS
import org.siloserver.silo.tv.cast.ReceiverOverTheWire.Companion.URL

/** What a phone hears over the wire when its handoff fails on this TV: words for people, never the server's address. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class TvSiloCastHandoffFailureTest {
    private val tv = ReceiverOverTheWire()
    private val api = tv.api

    @AfterTest fun stop() = tv.close()

    @Test fun aLostServerIsNamedWithoutItsAddress() {
        api.failure = ConnectException("Failed to connect to /$ADDRESS")

        assertEquals("This TV can't reach Home.", cancelFor(serverName = "Home").message)

        val logged = ShadowLog.getLogs().filter { "handoff failed" in it.msg }
        assertTrue("ConnectException" in logged.single().msg)
        assertFalse(ShadowLog.getLogs().any { ADDRESS in it.msg || ADDRESS in it.throwable?.message.orEmpty() })
    }

    @Test fun aServerWithNoNameIsNotNamedByItsAddress() {
        api.failure = ConnectException("Failed to connect to /$ADDRESS")

        assertEquals("This TV can't reach the phone's server.", cancelFor(serverName = ADDRESS).message)
        assertEquals("This TV can't reach the phone's server.", cancelFor(serverName = URL, serverUrl = "$URL/").message)
    }

    @Test fun anUnreadableAnswerStaysOnTheTv() {
        api.failure = SerializationException("Unexpected JSON token at offset 0: <html>$ADDRESS</html>")

        assertEquals("Remote playback handoff failed.", cancelFor(serverName = "Home").message)
    }

    @Test fun aRefusalKeepsItsReason() {
        api.pollStatus = "denied"

        assertEquals("Remote playback handoff was denied.", cancelFor(serverName = "Home").message)
        assertTrue(ShadowLog.getLogs().any { "handoff failed: Remote playback handoff was denied." in it.msg })
    }

    private fun cancelFor(serverName: String, serverUrl: String = URL): SiloCastHandoffCancel {
        tv.receiver.start()
        return tv.Phone(serverName, serverUrl).use { phone ->
            phone.offer()
            phone.await<SiloCastMessage.HandoffCancel>().handoffCancel
        }
    }
}
