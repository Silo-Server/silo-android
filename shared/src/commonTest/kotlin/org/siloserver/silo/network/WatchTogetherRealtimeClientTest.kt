package org.siloserver.silo.network

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.isActive
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class WatchTogetherRealtimeClientTest {

    @Test
    fun `socket request string never exposes query credentials or profile token`() {
        val request = WatchTogetherSocketRequest(
            roomId = "room-1",
            roomToken = "room-secret",
            authScope = AuthScopeSnapshot(
                serverId = "aHR0cHM6Ly9wcml2YXRlLXNpbG8uZXhhbXBsZQ",
                profileId = "private-profile-id",
                serverUrl = "https://user:url-secret@private-silo.example/path?api_key=url-query-secret",
                profileToken = "profile-secret",
                credentialGenerationId = "credential-generation-secret",
                identityGeneration = 987654321L,
                credentialEpoch = 123456789L,
            ),
        )

        val rendered = request.toString()

        assertFalse(rendered.contains("room-1"))
        assertFalse(rendered.contains("room-secret"))
        assertFalse(rendered.contains("profile-secret"))
        assertFalse(rendered.contains("aHR0cHM6Ly9wcml2YXRlLXNpbG8uZXhhbXBsZQ"))
        assertFalse(rendered.contains("private-profile-id"))
        assertFalse(rendered.contains("private-silo.example"))
        assertFalse(rendered.contains("url-secret"))
        assertFalse(rendered.contains("url-query-secret"))
        assertFalse(rendered.contains("credential-generation-secret"))
        assertFalse(rendered.contains("987654321"))
        assertFalse(rendered.contains("123456789"))
        assertTrue(rendered.contains("<redacted>"))
    }

    @Test
    fun `normal socket EOF is transport termination not protocol room close`() = runTest {
        val connection = FakeConnection().apply { incoming.close() }
        val client = client(FakeConnector(connection))

        val events = mutableListOf<RoomRealtimeEvent>()
        client.connect("room-1", "room-token").collect(events::add)

        assertIs<RoomRealtimeEvent.Opened>(events[0])
        assertIs<RoomRealtimeEvent.TransportTerminated>(events[1])
        assertNull(events[1].let { it as RoomRealtimeEvent.TransportTerminated }.cause)
        assertTrue(events.none { it is RoomRealtimeEvent.Closed })
    }

    @Test
    fun `sends report delivery only while a writable connection is current`() = runTest {
        val connection = FakeConnection()
        val client = client(FakeConnector(connection))
        assertFalse(client.attachSession("session-before-open"))

        val opened = CompletableDeferred<Unit>()
        val job = launch {
            client.connect("room-1", "room-token").collect {
                if (it is RoomRealtimeEvent.Opened) opened.complete(Unit)
            }
        }
        opened.await()

        assertTrue(client.attachSession("session-1"))
        assertTrue(client.transportRequest("seek", 12.5, false))
        assertTrue(client.stateReport("session-1", 13.5, false))
        assertTrue(client.ready("session-1", 14.5, false))
        assertTrue(client.buffering("session-1", 15.5, true))
        assertTrue(client.ping("2026-07-27T10:00:00Z"))
        assertEquals(
            listOf(
                "attach_session",
                "transport_request",
                "state_report",
                "ready",
                "buffering",
                "ping",
            ),
            connection.sent.map { SiloJson.parseToJsonElement(it).jsonObject.getValue("type").jsonPrimitive.content },
        )

        connection.sendFailure = IllegalStateException("closed")
        assertFalse(client.ping("2026-07-27T10:00:01Z"))
        // A socket that dies under a pending send cancels its outgoing
        // channel. That is a failed send, not the caller's cancellation.
        connection.sendFailure = CancellationException("outgoing channel cancelled")
        assertFalse(client.stateReport("session-1", 16.5, false))
        assertFalse(client.transportRequestOnConnection(client.currentConnectionId() ?: -1L, "play", null, false))
        assertTrue(coroutineContext.isActive)
        job.cancelAndJoin()
        assertFalse(client.attachSession("session-after-close"))
    }

    @Test
    fun `connection scoped transport never crosses into a replacement socket`() = runTest {
        val first = FakeConnection()
        val second = FakeConnection()
        val client = client(FakeConnector(first, second))
        val firstOpened = CompletableDeferred<Unit>()
        val firstJob = launch {
            client.connect("room-1", "room-token-1").collect {
                if (it is RoomRealtimeEvent.Opened) firstOpened.complete(Unit)
            }
        }
        firstOpened.await()
        val firstId = requireNotNull(client.currentConnectionId())

        val secondOpened = CompletableDeferred<Unit>()
        val secondJob = launch {
            client.connect("room-2", "room-token-2").collect {
                if (it is RoomRealtimeEvent.Opened) secondOpened.complete(Unit)
            }
        }
        secondOpened.await()
        val secondId = requireNotNull(client.currentConnectionId())

        assertFalse(client.transportRequestOnConnection(firstId, "pause", 12.0, true))
        assertTrue(client.transportRequestOnConnection(secondId, "pause", 12.0, true))
        assertTrue(first.sent.isEmpty())
        assertEquals(1, second.sent.size)
        firstJob.cancelAndJoin()
        secondJob.cancelAndJoin()
    }

    @Test
    fun `old connection finalizer cannot clear a writable replacement`() = runTest {
        val first = FakeConnection()
        val second = FakeConnection()
        val connector = FakeConnector(first, second)
        val client = client(connector)
        val firstOpened = CompletableDeferred<Unit>()
        val secondOpened = CompletableDeferred<Unit>()
        val firstJob = launch {
            client.connect("room-1", "room-token").collect {
                if (it is RoomRealtimeEvent.Opened) firstOpened.complete(Unit)
            }
        }
        firstOpened.await()
        val secondJob = launch {
            client.connect("room-1", "room-token").collect {
                if (it is RoomRealtimeEvent.Opened) secondOpened.complete(Unit)
            }
        }
        secondOpened.await()

        firstJob.cancelAndJoin()
        assertTrue(client.ping("replacement-ping"))
        assertTrue(first.sent.isEmpty())
        assertEquals(1, second.sent.size)

        secondJob.cancelAndJoin()
    }

    private fun client(connector: WatchTogetherSocketConnector): DefaultWatchTogetherRealtimeClient {
        val scope = AuthScopeSnapshot(
            serverId = "server",
            profileId = "profile",
            serverUrl = "http://localhost:8090",
            profileToken = "profile-token",
        )
        val tokens = SnapshotTokenManager(scope)
        return DefaultWatchTogetherRealtimeClient(
            tokenManager = tokens,
            socketConnector = connector,
        )
    }

    private class FakeConnector(
        vararg connections: FakeConnection,
    ) : WatchTogetherSocketConnector {
        private val connections = Channel<FakeConnection>(Channel.UNLIMITED).apply {
            connections.forEach { trySend(it) }
        }

        override suspend fun open(request: WatchTogetherSocketRequest): WatchTogetherSocketConnection =
            connections.receive()
    }

    private class SnapshotTokenManager(
        private val scope: AuthScopeSnapshot,
        private val delegate: TokenManager = TokenManagerImpl(),
    ) : TokenManager by delegate {
        override suspend fun snapshotCurrentScope(): AuthScopeSnapshot = scope

        override suspend fun getAccessTokenForScope(scope: AuthScopeSnapshot): String? =
            "access".takeIf { scope == this.scope }
    }

    private class FakeConnection : WatchTogetherSocketConnection {
        val incoming = Channel<String>(Channel.UNLIMITED)
        val sent = mutableListOf<String>()
        var sendFailure: Throwable? = null

        override suspend fun receiveText(): String? {
            val result = incoming.receiveCatching()
            result.exceptionOrNull()?.let { throw it }
            return result.getOrNull()
        }

        override suspend fun sendText(text: String) {
            sendFailure?.let { throw it }
            sent += text
        }

        override suspend fun close() {
            incoming.cancel(CancellationException("test connection closed"))
        }
    }
}
