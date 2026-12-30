package org.siloserver.silo.tv.cast

import android.app.Application
import java.io.Closeable
import java.lang.reflect.Proxy
import java.net.ConnectException
import java.net.Socket
import kotlin.test.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog
import org.siloserver.silo.cast.SiloCastHandoffCancel
import org.siloserver.silo.cast.SiloCastHandoffOffer
import org.siloserver.silo.cast.SiloCastHello
import org.siloserver.silo.cast.SiloCastMessage
import org.siloserver.silo.cast.SiloCastPeerRole
import org.siloserver.silo.cast.SiloCastPlaybackState
import org.siloserver.silo.common.cast.SiloCastNsdAdvertiser
import org.siloserver.silo.common.lan.SiloCastTls
import org.siloserver.silo.common.lan.asConnection
import org.siloserver.silo.model.server.ServerEntry
import org.siloserver.silo.network.AndroidServerRegistry
import org.siloserver.silo.network.DefaultIdentityTransitionBarrier
import org.siloserver.silo.network.ServerRegistry
import org.siloserver.silo.network.TokenManagerImpl

/** What a phone hears over the wire when its handoff fails on this TV: words for people, never the server's address. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class TvSiloCastHandoffFailureTest {
    private val api = FakeRemotePlaybackApi()
    private val tokens = TokenManagerImpl()
    private val receiver = TvSiloCastReceiver(
        advertiser = SiloCastNsdAdvertiser(RuntimeEnvironment.getApplication(), { "TV" }, { "tv-device" }),
        serverRegistry = registry(ServerEntry(id = "tv-server", url = "https://tv.example.test", fetchedName = "TV server")),
        tokenManager = tokens,
        identityTransitions = DefaultIdentityTransitionBarrier(),
        identityManager = RemotePlaybackIdentityManager(api, tokens, deviceNameProvider = { "TV" }),
        deviceNameProvider = { "TV" },
        deviceIdProvider = { "tv-device" },
        awaitPlaybackTeardown = {},
    )

    @AfterTest fun stop() = receiver.stop()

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

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun aTvThatKeepsPlayingSaysSo() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        try {
            // Another title starts as the handoff stops the first one.
            var first: Closeable? = null
            first = receiver.registerPlayer(player { first?.close(); receiver.registerPlayer(player {}) { state } }) { state }

            assertEquals("The TV is still playing. Try again.", cancelFor(serverName = "Home").message)
        } finally {
            receiver.stop()
            Dispatchers.resetMain()
        }
    }

    private val state = SiloCastPlaybackState(
        title = "Film", isPlaying = true, isLoading = false, isBuffering = false, currentTime = 0.0, duration = 60.0,
        audioTracks = emptyList(), subtitleTracks = emptyList(), qualityOptions = emptyList(), activeQualityId = "",
        isQualitySwitching = false, playbackSpeed = 1.0, videoGravity = "", hdrEnabled = false,
        supportsVideoGravity = false, supportsHDRToggle = false, volume = 1.0, isMuted = false, hasNextEpisode = false,
    )

    private fun player(stop: () -> Unit) = TvSiloCastPlayerAdapter(
        play = { true }, pause = { true }, playPause = { true }, seek = { true }, stop = stop,
        selectAudio = { true }, selectSubtitle = { true }, setPlaybackSpeed = {}, setQuality = {}, setVideoGravity = {},
        setSubtitleSyncMs = {}, setSubtitlePosition = {}, setVolume = {}, setMuted = {}, playNext = { true },
    )

    private fun cancelFor(serverName: String, serverUrl: String = URL): SiloCastHandoffCancel {
        receiver.start()
        val connection = SiloCastTls.connect(Socket("127.0.0.1", listeningPort()).apply { soTimeout = 15_000 }).asConnection()
        try {
            fun say(message: SiloCastMessage) =
                connection.writeFrame(json.encodeToString(SiloCastMessage.serializer(), message).encodeToByteArray())
            val serverId = AndroidServerRegistry.idFor(URL)
            say(SiloCastMessage.Hello(SiloCastHello(SiloCastPeerRole.Phone, "Phone", "phone", serverId, serverName, listOf(2))))
            say(SiloCastMessage.HandoffOffer(SiloCastHandoffOffer("request", serverId, serverUrl, serverName, profileId = "profile-1")))
            while (true) {
                val frame = checkNotNull(connection.readFrame()) { "The TV hung up." }
                val message = SiloCastMessage.decodeOrNull(json, frame.decodeToString())
                if (message is SiloCastMessage.HandoffCancel) return message.handoffCancel
            }
        } finally {
            connection.close()
        }
    }

    private fun listeningPort(): Int {
        val until = System.nanoTime() + 15_000_000_000
        while (System.nanoTime() < until) {
            ShadowLog.getLogs().firstNotNullOfOrNull { LISTENING.find(it.msg) }?.let { return it.groupValues[1].toInt() }
            Thread.sleep(10)
        }
        error("The receiver never listened.")
    }

    private fun registry(entry: ServerEntry): ServerRegistry = Proxy.newProxyInstance(
        ServerRegistry::class.java.classLoader, arrayOf(ServerRegistry::class.java),
    ) { _, method, _ ->
        when (method.name) {
            "getActiveEntry" -> MutableStateFlow(entry)
            "getActiveServerId" -> MutableStateFlow(entry.id)
            "getActiveAccount" -> MutableStateFlow(null)
            else -> error(method.name)
        }
    } as ServerRegistry

    private companion object {
        const val ADDRESS = "10.0.2.2:18642"
        const val URL = "http://$ADDRESS"
        val LISTENING = Regex("""SiloCast listening on (\d+)""")
        val json = Json { encodeDefaults = false; ignoreUnknownKeys = true }
    }
}
