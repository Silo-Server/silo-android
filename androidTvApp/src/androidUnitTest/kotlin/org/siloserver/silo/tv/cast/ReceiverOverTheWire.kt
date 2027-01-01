package org.siloserver.silo.tv.cast

import java.io.Closeable
import java.lang.reflect.Proxy
import java.net.Socket
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.serialization.json.Json
import org.robolectric.RuntimeEnvironment
import org.robolectric.shadows.ShadowLog
import org.siloserver.silo.cast.SiloCastHandoffOffer
import org.siloserver.silo.cast.SiloCastHello
import org.siloserver.silo.cast.SiloCastMessage
import org.siloserver.silo.cast.SiloCastPeerRole
import org.siloserver.silo.common.cast.SiloCastNsdAdvertiser
import org.siloserver.silo.common.lan.SiloCastTls
import org.siloserver.silo.common.lan.asConnection
import org.siloserver.silo.model.livetv.TvChannel
import org.siloserver.silo.model.server.ServerEntry
import org.siloserver.silo.network.AndroidServerRegistry
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.network.DefaultIdentityTransitionBarrier
import org.siloserver.silo.network.ServerRegistry
import org.siloserver.silo.network.TokenManagerImpl

/** A receiver on its real socket, and phones that talk to it over TLS. */
internal class ReceiverOverTheWire(
    awaitPlaybackTeardown: suspend () -> Unit = {},
    awaitLiveTeardown: suspend () -> Unit = {},
    /** Runs before a channel is read, with its ID. */
    beforeLookup: suspend (String) -> Unit = {},
) : Closeable {
    /** The lineup of whoever is signed in. */
    val channels = mutableMapOf<String, TvChannel>()
    val identity = DefaultIdentityTransitionBarrier()
    val api = FakeRemotePlaybackApi()
    val tokens = TokenManagerImpl()
    val receiver = TvSiloCastReceiver(
        advertiser = SiloCastNsdAdvertiser(RuntimeEnvironment.getApplication(), { "TV" }, { "tv-device" }),
        serverRegistry = registry(ServerEntry(id = "tv-server", url = "https://tv.example.test", fetchedName = "TV server")),
        tokenManager = tokens,
        identityTransitions = identity,
        identityManager = RemotePlaybackIdentityManager(api, tokens, deviceNameProvider = { "TV" }),
        deviceNameProvider = { "TV" },
        deviceIdProvider = { "tv-device" },
        awaitPlaybackTeardown = awaitPlaybackTeardown,
        awaitLiveTeardown = awaitLiveTeardown,
        findChannel = { id ->
            beforeLookup(id)
            channels[id]?.let { ApiResult.Success(it) } ?: ApiResult.Error(404, "not_found", "")
        },
    )

    /** A phone signed in to another server than the TV's, so it needs a handoff. */
    inner class Phone(
        private val serverName: String = "Home",
        private val serverUrl: String = URL,
        features: List<String>? = null,
        deviceId: String = "phone",
    ) : Closeable {
        private val connection = SiloCastTls.connect(Socket("127.0.0.1", listeningPort()).apply { soTimeout = 15_000 }).asConnection()

        init {
            say(SiloCastMessage.Hello(SiloCastHello(SiloCastPeerRole.Phone, "Phone", deviceId, SERVER_ID, serverName, listOf(2), features = features)))
        }

        fun say(message: SiloCastMessage) =
            connection.writeFrame(json.encodeToString(SiloCastMessage.serializer(), message).encodeToByteArray())

        fun offer(change: (SiloCastHandoffOffer) -> SiloCastHandoffOffer = { it }) =
            say(SiloCastMessage.HandoffOffer(change(SiloCastHandoffOffer("request", SERVER_ID, serverUrl, serverName, profileId = "profile-1"))))

        fun hear(): SiloCastMessage? =
            SiloCastMessage.decodeOrNull(json, checkNotNull(connection.readFrame()) { "The TV hung up." }.decodeToString())

        /** The next message of this kind. */
        inline fun <reified T : SiloCastMessage> await(): T {
            while (true) (hear() as? T)?.let { return it }
        }

        override fun close() = connection.close()
    }

    override fun close() = receiver.stop()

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

    companion object {
        const val ADDRESS = "10.0.2.2:18642"
        const val URL = "http://$ADDRESS"
        val SERVER_ID = AndroidServerRegistry.idFor(URL)
        private val LISTENING = Regex("""SiloCast listening on (\d+)""")
        private val json = Json { encodeDefaults = false; ignoreUnknownKeys = true }
    }
}
