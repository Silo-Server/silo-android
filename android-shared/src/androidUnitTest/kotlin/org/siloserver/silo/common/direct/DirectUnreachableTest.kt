package org.siloserver.silo.common.direct

import android.app.Application
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assume.assumeTrue
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.siloserver.direct.ConnectionPath
import org.siloserver.silo.common.BuildConfig
import org.siloserver.silo.common.player.debug.PlaybackDebugReceiver
import org.siloserver.silo.repository.SignOutTarget

class DirectUnreachableTest {

    @Test
    fun `the api host's node key is replaced with a well-formed key no host has, and nothing else changes`() {
        val handed = unreachableCapability(DOCUMENT)

        val key = apiHostKey(handed)
        assertTrue(Regex("nodekey:[0-9a-f]{64}").matches(key), key)
        assertTrue(key.removePrefix("nodekey:").any { it != '0' }, "an all-zero key is no node key")
        assertNotEquals(apiHostKey(DOCUMENT), key)
        assertEquals(withoutApiKey(DOCUMENT), withoutApiKey(handed))
        // Field order and the text of numbers too: the same document with the one key exchanged.
        assertEquals(DOCUMENT.replace(FETCHED_KEY, UNREACHABLE_NODE_KEY), handed)
    }

    @Test
    fun `a document that does not offer Direct, has no api host or cannot be read comes back unchanged`() {
        val unchanged = listOf(
            DOCUMENT.replace("\"state\":\"available\",\"allowed\"", "\"state\":\"unavailable\",\"allowed\""),
            DOCUMENT.replace("\"allowed\":true", "\"allowed\":false"),
            DOCUMENT.replace("\"host_id\":\"api\"", "\"host_id\":\"edge\""),
            """{"state":"available","allowed":true,"hosts":[]}""",
            """{"state":"available","allowed":true}""",
            """{"state":"available","allowed":true,"hosts":{"host_id":"api","node_key":"$FETCHED_KEY"}}""",
            """{"state":"available","allowed":true,"hosts":[{"host_id":"api","state":"available"}]}""",
            // A key that is not text is one the bundle turns down; it is not made into one it takes.
            DOCUMENT.replace("\"$FETCHED_KEY\"", "null"),
            DOCUMENT.replace("\"$FETCHED_KEY\"", "7"),
            DOCUMENT.replace("\"$FETCHED_KEY\"", "true"),
            """{"state":"available","allowed":true,"hosts":[""",
            "[]",
            "",
        )
        for (document in unchanged) assertSame(document, unreachableCapability(document), document)
    }

    private fun apiHostKey(document: String): String {
        val hosts = Json.parseToJsonElement(document).let { it as JsonObject }["hosts"] as JsonArray
        val api = hosts.map { it as JsonObject }.single { (it["host_id"] as JsonPrimitive).content == "api" }
        return (api["node_key"] as JsonPrimitive).content
    }

    private fun withoutApiKey(document: String): JsonObject {
        val head = Json.parseToJsonElement(document) as JsonObject
        val hosts = (head["hosts"] as JsonArray).map { host ->
            host as JsonObject
            if ((host["host_id"] as JsonPrimitive).content == "api") JsonObject(host - "node_key") else host
        }
        return JsonObject(head + ("hosts" to JsonArray(hosts)))
    }

    internal companion object {
        val FETCHED_KEY = "nodekey:" + "1".repeat(64)

        /** A document with the fields the bundle reads, the `api` host listed second. */
        val DOCUMENT = """{"state":"available","allowed":true,"protocol_revision":"1",""" +
            """"coordination_url":"/api/v2/direct/coordination","tls_pin":"sha256/pin","stun_servers":["stun.example:3478"],""" +
            """"receive_window_mib":16,"quiet_idle":true,"hosts":[""" +
            """{"host_id":"edge","node_key":"nodekey:${"2".repeat(64)}","state":"available"},""" +
            """{"host_id":"api","node_key":"$FETCHED_KEY","state":"available","label":"API"}]}"""
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [28])
class DirectUnreachableStatusTest {

    @Test
    fun `the debug status says whether the switch is on`() = runTest {
        assumeTrue(BuildConfig.DEBUG) // the switch is not in a release build
        val coordinator = SiloDirectCoordinator(
            scope = backgroundScope,
            clients = DirectClientFactory { error("no client is made without an account") },
            server = NoServer,
            log = {},
        )
        val receiver = PlaybackDebugReceiver()
        assertFalse(receiver.directJson(coordinator)!!.getBoolean("unreachable"))

        coordinator.debugUnreachable(true)
        runCurrent()
        assertTrue(receiver.directJson(coordinator)!!.getBoolean("unreachable"))

        coordinator.debugUnreachable(false)
        runCurrent()
        assertFalse(receiver.directJson(coordinator)!!.getBoolean("unreachable"))
    }

    private object NoServer : DirectServer {
        override suspend fun capability(account: DirectAccount) = CapabilityAnswer.Unsupported
        override suspend fun enroll(account: DirectAccount, nodeKey: String, connectionPath: ConnectionPath) = EnrollAnswer.NoResponse
        override suspend fun withdraw(account: DirectAccount, signOutTarget: SignOutTarget?) = WithdrawAnswer.DONE
        override suspend fun identify(account: DirectAccount) = IdentityAnswer.UNKNOWN
        override suspend fun isOwnLogin(account: DirectAccount) = true
    }
}
