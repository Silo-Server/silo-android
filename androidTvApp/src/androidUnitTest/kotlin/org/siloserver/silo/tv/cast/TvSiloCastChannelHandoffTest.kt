package org.siloserver.silo.tv.cast

import android.app.Application
import kotlin.test.*
import kotlinx.coroutines.runBlocking
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.siloserver.silo.cast.SiloCastFeature
import org.siloserver.silo.cast.SiloCastMessage
import org.siloserver.silo.model.livetv.TvChannel

/** A phone on another profile takes over a TV that shows a channel. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
@LooperMode(LooperMode.Mode.INSTRUMENTATION_TEST)
class TvSiloCastChannelHandoffTest {
    private val timeline = mutableListOf<String>()
    private val tv: ReceiverOverTheWire = ReceiverOverTheWire(awaitPlaybackTeardown = { note("answered") })
    private var channel: TvChannel? = TvChannel("ch-5", "News", number = "5", mode = "live")

    @AfterTest fun stop() = tv.close()

    /** With the login in use at that moment. */
    private fun note(what: String) {
        timeline += "$what ${if (runBlocking { tv.tokens.hasTemporaryScope() }) "phone" else "tv"}"
    }

    @Test fun aChannelIsReplacedOnlyWithConsentAndStopsUnderTheLoginThatOpenedIt() {
        tv.receiver.registerLiveScreen(current = { channel }) {
            note("stopped")
            channel = null
        }
        tv.receiver.start()
        tv.Phone(features = listOf(SiloCastFeature.ReplaceConfirmation)).use { phone ->
            phone.offer()
            val asked = phone.await<SiloCastMessage.HandoffCancel>().handoffCancel
            assertEquals("replace_confirmation_required", asked.reason)
            assertEquals("ch-5", asked.nowPlaying?.contentId)
            assertEquals("News", asked.nowPlaying?.title)
            assertEquals(emptyList(), timeline)

            phone.offer { it.copy(replaceConfirmed = true, replacingContentId = "ch-5") }
            phone.await<SiloCastMessage.HandoffReady>()
        }
        assertEquals(listOf("stopped tv", "answered tv"), timeline)
        assertTrue(runBlocking { tv.tokens.hasTemporaryScope() })
    }
}
