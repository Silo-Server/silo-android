package org.siloserver.silo.common.settings

import org.siloserver.silo.model.settings.PlaybackSettingsKeys
import org.siloserver.silo.model.settings.SettingKeys
import org.siloserver.silo.model.settings.SettingScope
import org.siloserver.silo.model.settings.SettingScopeIdentity
import org.siloserver.silo.model.settings.SettingsContractCapabilities
import org.siloserver.silo.model.settings.StoredSettingValue
import org.siloserver.silo.model.settings.SubtitleAppearance
import org.siloserver.silo.model.settings.SubtitleBrightness
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.network.api.SettingsApi
import io.ktor.client.HttpClient
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class ServerSettingsFlusherTest {

    @Test
    fun `queued retry cannot cross same-profile relogin or missing authority`() = runTest {
        val original = org.siloserver.silo.network.AuthScopeSnapshot(
            "server", "p1", "https://one.example", "proof", identityGeneration = 1, credentialEpoch = 1,
        )
        var active = original
        val api = RecordingSettingsApi()
        val flusher = DefaultServerSettingsFlusher(api, this, debounceMs = 200,
            getServerUrl = { active.serverUrl }, getAuthScope = { active })
        flusher.enqueue("p1", stringKey, "720p", original.serverUrl, original)
        active = original.copy(credentialEpoch = 2)
        flusher.flushNow()
        assertTrue(api.calls.isEmpty())
        flusher.enqueue("p1", stringKey, "720p", original.serverUrl)
        flusher.flushNow()
        assertTrue(api.calls.isEmpty())
        flusher.enqueue("p1", stringKey, "1080p", active.serverUrl, active)
        flusher.flushNow()
        assertEquals(1, api.calls.size)
        api.failNextPuts(1, ApiResult.NetworkError(IllegalStateException("lost response")))
        api.onPut = { active = active.copy(credentialEpoch = 3) }
        flusher.enqueue("p1", stringKey, "480p", active.serverUrl, active)
        flusher.flushNow()
        advanceUntilIdle()
        assertEquals(2, api.calls.size, "uncertain old-login write must not retry as replacement login")

    }

    // Real contract keys so the flusher's remote-key gate and type tables
    // classify them the way production traffic is classified.
    private val boolKey = SettingKeys.PLAYBACK_AUTO_SKIP_INTRO
    private val intKey = SettingKeys.PLAYER_AUDIO_SYNC_MS
    private val doubleKey = SettingKeys.PLAYER_PLAYBACK_SPEED
    private val stringKey = SettingKeys.PLAYBACK_PREFERRED_QUALITY
    private val languageKey = SettingKeys.PLAYBACK_AUDIO_LANGUAGE
    private val objectKey = SettingKeys.PLAYBACK_SUBTITLE_APPEARANCE

    // The server ops are authored against. The flusher's requests are relative
    // and it outlives a server switch, so every op carries its origin.
    private val serverUrl = "https://one.example"
    private val otherServerUrl = "https://two.example"

    @Test
    fun `enqueue debounces multiple writes for same key`() = runTest {
        val api = RecordingSettingsApi()
        val flusher = DefaultServerSettingsFlusher(api, this, debounceMs = 200)

        flusher.enqueue("p1", stringKey, "480p", serverUrl)
        advanceTimeBy(50)
        flusher.enqueue("p1", stringKey, "720p", serverUrl)
        advanceTimeBy(50)
        flusher.enqueue("p1", stringKey, "1080p", serverUrl)

        // Not yet — total elapsed 100, debounce 200.
        assertEquals(0, api.calls.size)

        advanceUntilIdle()

        assertEquals(1, api.calls.size, "expected only the latest write to be sent (coalesced)")
        assertEquals(stringKey, api.calls.first().key)
        assertEquals(JsonPrimitive("1080p"), api.calls.first().value)
    }

    @Test
    fun `enqueue with multiple distinct keys flushes all`() = runTest {
        val api = RecordingSettingsApi()
        val flusher = DefaultServerSettingsFlusher(api, this, debounceMs = 200)

        flusher.enqueue("p1", boolKey, "true", serverUrl)
        flusher.enqueue("p1", intKey, "120", serverUrl)
        flusher.enqueue("p1", stringKey, "720p", serverUrl)

        advanceUntilIdle()

        assertEquals(3, api.calls.size)
        val byKey = api.calls.associate { it.key to it.value }
        assertEquals(JsonPrimitive(true), byKey[boolKey])
        assertEquals(JsonPrimitive(120L), byKey[intKey])
        assertEquals(JsonPrimitive("720p"), byKey[stringKey])
    }

    @Test
    fun `values are encoded as the contract JSON type`() = runTest {
        val api = RecordingSettingsApi()
        val flusher = DefaultServerSettingsFlusher(api, this, debounceMs = 200)

        flusher.enqueue("p1", boolKey, "false", serverUrl)
        flusher.enqueue("p1", intKey, "-250", serverUrl)
        flusher.enqueue("p1", doubleKey, "1.5", serverUrl)
        flusher.enqueue("p1", languageKey, "en-US", serverUrl)
        flusher.enqueue("p1", objectKey, SubtitleAppearance.DEFAULT.toJsonString(), serverUrl)

        advanceUntilIdle()

        val byKey = api.calls.associate { it.key to it.value }
        assertEquals(JsonPrimitive(false), byKey[boolKey])
        assertEquals(JsonPrimitive(-250L), byKey[intKey])
        assertEquals(JsonPrimitive(1.5), byKey[doubleKey])
        assertEquals(JsonPrimitive("en-US"), byKey[languageKey])
        assertTrue(byKey[objectKey] is JsonObject, "subtitle appearance must go up as a JSON object")
    }

    @Test
    fun `empty language tag is sent as JSON null`() = runTest {
        // The store spells "no preference" as ""; the contract spells it as
        // null (its language_tag validator rejects the empty string).
        val api = RecordingSettingsApi()
        val flusher = DefaultServerSettingsFlusher(api, this, debounceMs = 200)

        flusher.enqueue("p1", languageKey, "", serverUrl)
        advanceUntilIdle()

        assertEquals(1, api.calls.size)
        assertEquals(JsonNull, api.calls.first().value)
    }

    @Test
    fun `writes address the profile_device scope with the enqueued profile`() = runTest {
        val api = RecordingSettingsApi()
        val flusher = DefaultServerSettingsFlusher(api, this, debounceMs = 200)

        flusher.enqueue("p1", boolKey, "true", serverUrl)
        flusher.enqueueDelete("p2", intKey, serverUrl)
        advanceUntilIdle()

        assertEquals(2, api.calls.size)
        assertTrue(api.calls.all { it.scope == SettingScopeIdentity.profileDevice() })
        assertEquals("p1", api.calls.first { it.key == boolKey }.profileId)
        assertEquals("p2", api.calls.first { it.key == intKey }.profileId)
    }

    @Test
    fun `enqueue preserves profile id when flushing same key for multiple profiles`() = runTest {
        val api = RecordingSettingsApi()
        val flusher = DefaultServerSettingsFlusher(api, this, debounceMs = 200)

        flusher.enqueue("p1", stringKey, "720p", serverUrl)
        flusher.enqueue("p2", stringKey, "1080p", serverUrl)

        advanceUntilIdle()

        assertEquals(2, api.calls.size)
        val byProfile = api.calls.associate { it.profileId to it.value }
        assertEquals(JsonPrimitive("720p"), byProfile["p1"])
        assertEquals(JsonPrimitive("1080p"), byProfile["p2"])
    }

    @Test
    fun `enqueueDelete then enqueue coalesces to latest set`() = runTest {
        val api = RecordingSettingsApi()
        val flusher = DefaultServerSettingsFlusher(api, this, debounceMs = 200)

        flusher.enqueueDelete("p1", stringKey, serverUrl)
        flusher.enqueue("p1", stringKey, "480p", serverUrl)

        advanceUntilIdle()

        assertEquals(1, api.calls.size, "set should win after delete since it was enqueued later")
        assertEquals(RecordingSettingsApi.Call.Kind.PUT, api.calls.first().kind)
        assertEquals(JsonPrimitive("480p"), api.calls.first().value)
    }

    @Test
    fun `enqueue then enqueueDelete coalesces to delete`() = runTest {
        val api = RecordingSettingsApi()
        val flusher = DefaultServerSettingsFlusher(api, this, debounceMs = 200)

        flusher.enqueue("p1", stringKey, "480p", serverUrl)
        flusher.enqueueDelete("p1", stringKey, serverUrl)

        advanceUntilIdle()

        assertEquals(1, api.calls.size, "delete should win after set since it was enqueued later")
        assertEquals(RecordingSettingsApi.Call.Kind.DELETE, api.calls.first().kind)
        assertEquals(stringKey, api.calls.first().key)
    }

    @Test
    fun `flushNow drains pending without waiting for debounce`() = runTest {
        val api = RecordingSettingsApi()
        val flusher = DefaultServerSettingsFlusher(api, this, debounceMs = 5_000)

        flusher.enqueue("p1", boolKey, "true", serverUrl)
        flusher.enqueueDelete("p1", intKey, serverUrl)

        // Don't advance — flushNow should drain immediately.
        flusher.flushNow()

        assertEquals(2, api.calls.size)
        val byKey = api.calls.associateBy { it.key }
        assertEquals(RecordingSettingsApi.Call.Kind.PUT, byKey[boolKey]?.kind)
        assertEquals(JsonPrimitive(true), byKey[boolKey]?.value)
        assertEquals(RecordingSettingsApi.Call.Kind.DELETE, byKey[intKey]?.kind)
    }

    @Test
    fun `flushNow with empty queue is a no-op`() = runTest {
        val api = RecordingSettingsApi()
        val flusher = DefaultServerSettingsFlusher(api, this, debounceMs = 200)

        flusher.flushNow()

        assertEquals(0, api.calls.size)
    }

    @Test
    fun `transient failure keeps the write queued and retries it`() = runTest {
        val api = RecordingSettingsApi()
        api.failNextPuts(1, ApiResult.Error(503, "unavailable", "restarting"))
        val flusher = DefaultServerSettingsFlusher(api, this, debounceMs = 200)

        flusher.enqueue("p1", boolKey, "true", serverUrl)
        advanceUntilIdle()

        assertEquals(2, api.calls.size, "failed write must be retried, not dropped")
        assertEquals(JsonPrimitive(true), api.calls[1].value)
    }

    @Test
    fun `network failure keeps the write queued and retries it`() = runTest {
        val api = RecordingSettingsApi()
        api.failNextPuts(2, ApiResult.NetworkError(RuntimeException("offline")))
        val flusher = DefaultServerSettingsFlusher(api, this, debounceMs = 200)

        flusher.enqueue("p1", intKey, "500", serverUrl)
        advanceUntilIdle()

        assertEquals(3, api.calls.size)
    }

    @Test
    fun `write survives exhausting automatic retries and flushes on the next trigger`() = runTest {
        val api = RecordingSettingsApi()
        api.failNextPuts(Int.MAX_VALUE, ApiResult.Error(500, "internal", "boom"))
        val flusher = DefaultServerSettingsFlusher(api, this, debounceMs = 200)

        flusher.enqueue("p1", boolKey, "true", serverUrl)
        advanceUntilIdle()

        // Initial attempt + capped automatic retries, then parked — the old
        // behavior dropped the write on the first failure.
        val attemptsWhileParked = api.calls.size
        assertTrue(attemptsWhileParked >= 2, "expected automatic retries, got $attemptsWhileParked")

        // The op is still queued: a later explicit flush (app foreground,
        // player exit) replays it — same id — and this time it lands.
        api.failNextPuts(0, ApiResult.Error(500, "internal", "boom"))
        flusher.flushNow()

        assertEquals(attemptsWhileParked + 1, api.calls.size)
    }

    @Test
    fun `contract rejection drops the write instead of retrying forever`() = runTest {
        val api = RecordingSettingsApi()
        api.failNextPuts(Int.MAX_VALUE, ApiResult.Error(400, "invalid_value", "expected a boolean"))
        val flusher = DefaultServerSettingsFlusher(api, this, debounceMs = 200)

        flusher.enqueue("p1", boolKey, "true", serverUrl)
        advanceUntilIdle()

        assertEquals(1, api.calls.size, "a 4xx contract rejection retries identically forever; drop it")

        // And the queue is actually empty afterwards.
        flusher.flushNow()
        assertEquals(1, api.calls.size)
    }

    @Test
    fun `a 409 conflict drops the write`() = runTest {
        val api = RecordingSettingsApi()
        api.failNextPuts(Int.MAX_VALUE, ApiResult.Error(409, "mutation_id_conflict", "id reused"))
        val flusher = DefaultServerSettingsFlusher(api, this, debounceMs = 200)

        flusher.enqueue("p1", boolKey, "true", serverUrl)
        advanceUntilIdle()

        assertEquals(1, api.calls.size)
    }

    @Test
    fun `delete answered not_found is treated as already done`() = runTest {
        val api = RecordingSettingsApi()
        api.failNextDeletes(Int.MAX_VALUE, ApiResult.Error(404, "not_found", "No value is set at this scope"))
        val flusher = DefaultServerSettingsFlusher(api, this, debounceMs = 200)

        flusher.enqueueDelete("p1", stringKey, serverUrl)
        advanceUntilIdle()

        assertEquals(1, api.calls.size, "nothing stored means the reset is already true; no retry")
    }

    @Test
    fun `transient delete failure keeps the delete queued`() = runTest {
        val api = RecordingSettingsApi()
        api.failNextDeletes(1, ApiResult.Error(502, "bad_gateway", "proxy hiccup"))
        val flusher = DefaultServerSettingsFlusher(api, this, debounceMs = 200)

        flusher.enqueueDelete("p1", stringKey, serverUrl)
        advanceUntilIdle()

        assertEquals(2, api.calls.size)
        assertTrue(api.calls.all { it.kind == RecordingSettingsApi.Call.Kind.DELETE })
    }

    @Test
    fun `re-enqueueing a different value sends the new value`() = runTest {
        val api = RecordingSettingsApi()
        val flusher = DefaultServerSettingsFlusher(api, this, debounceMs = 200)

        flusher.enqueue("p1", stringKey, "720p", serverUrl)
        advanceUntilIdle()
        flusher.enqueue("p1", stringKey, "1080p", serverUrl)
        advanceUntilIdle()

        assertEquals(2, api.calls.size)
        assertEquals(JsonPrimitive("1080p"), api.calls[1].value)
    }

    @Test
    fun `a retained retry is dropped once its origin server is no longer active`() = runTest {
        // The failure mode: a write fails transiently against server one, stays
        // queued, and the user switches to server two. Requests are relative and
        // this flusher is application-scoped, so replaying the op now would
        // write server one's device setting to server two — which a restored or
        // cloned server recognizing the same profile id would accept.
        val api = RecordingSettingsApi()
        // Fail every attempt, so the op exhausts its automatic retries and is
        // still sitting in the queue when the switch happens.
        api.failNextPuts(Int.MAX_VALUE, ApiResult.Error(500, "internal", "boom"))
        var activeServer = serverUrl
        val flusher = DefaultServerSettingsFlusher(
            api, this, debounceMs = 200, getServerUrl = { activeServer },
        )

        flusher.enqueue("p1", stringKey, "720p", serverUrl)
        advanceUntilIdle()
        val attemptsBeforeSwitch = api.calls.size
        assertTrue(attemptsBeforeSwitch >= 1, "the write must have been attempted at least once")

        activeServer = otherServerUrl
        flusher.flushNow()
        advanceUntilIdle()

        assertEquals(
            attemptsBeforeSwitch,
            api.calls.size,
            "a queued write must never be replayed against a server it was not authored for",
        )

        // And it is gone, not merely deferred: a later flush against the
        // original server must not resurrect it either.
        activeServer = serverUrl
        flusher.flushNow()
        advanceUntilIdle()
        assertEquals(
            attemptsBeforeSwitch,
            api.calls.size,
            "the dropped op must not be revived by a later flush",
        )
    }

    @Test
    fun `a queued write still lands when the active server is unchanged`() = runTest {
        // The other side of the guard: same setup, no switch. The retry has to
        // go through, or the drop rule would quietly break normal persistence.
        val api = RecordingSettingsApi()
        api.failNextPuts(1, ApiResult.Error(500, "internal", "boom"))
        val flusher = DefaultServerSettingsFlusher(
            api, this, debounceMs = 200, getServerUrl = { serverUrl },
        )

        flusher.enqueue("p1", stringKey, "720p", serverUrl)
        advanceUntilIdle()

        assertTrue(
            api.calls.count { it.key == stringKey } >= 2,
            "a transient failure on the still-active server must retry",
        )
    }

    @Test
    fun `failure does not abort other queued writes or future flushes`() = runTest {
        val api = RecordingSettingsApi()
        api.failNextPuts(1, ApiResult.Error(500, "internal", "boom"))
        val flusher = DefaultServerSettingsFlusher(api, this, debounceMs = 200)

        flusher.enqueue("p1", boolKey, "true", serverUrl)
        advanceUntilIdle()

        flusher.enqueue("p1", stringKey, "720p", serverUrl)
        advanceUntilIdle()

        assertTrue(api.calls.any { it.key == stringKey && it.value == JsonPrimitive("720p") })
        // And the originally failed write also landed in the end.
        assertTrue(api.calls.count { it.key == boolKey } >= 2)
    }

    @Test
    fun `a newer value flushed in the same drain is not reverted by the failed older one`() = runTest {
        // The shape that loses a user edit: flushNow() drains on the caller's
        // coroutine (nothing cancels it), so a value the user changes while
        // the first PUT is in flight is drained and sent by a LATER pass of
        // the same drain. If the failed older op stayed queued, the retry
        // would replay it over the newer value the server already accepted.
        val api = RecordingSettingsApi()
        val flusher = DefaultServerSettingsFlusher(api, this, debounceMs = 200)
        api.failNextPuts(1, ApiResult.Error(502, "bad_gateway", "proxy hiccup"))
        api.onPut = { call ->
            // The user edits the same setting while the first PUT is in flight.
            if (call.value == JsonPrimitive("480p")) flusher.enqueue("p1", stringKey, "1080p", serverUrl)
        }

        flusher.enqueue("p1", stringKey, "480p", serverUrl)
        flusher.flushNow()
        advanceUntilIdle()

        assertEquals(
            listOf(JsonPrimitive("480p"), JsonPrimitive("1080p")),
            api.calls.map { it.value },
            "the superseded value must not be replayed after the newer one landed",
        )
    }

    @Test
    fun `a delete that failed is not replayed after a newer set landed`() = runTest {
        // Same defect, worse outcome: a re-queued delete clears a value the
        // user explicitly chose after the reset.
        val api = RecordingSettingsApi()
        val flusher = DefaultServerSettingsFlusher(api, this, debounceMs = 200)
        api.failNextDeletes(1, ApiResult.Error(503, "unavailable", "restarting"))
        api.onDelete = { flusher.enqueue("p1", stringKey, "1080p", serverUrl) }

        flusher.enqueueDelete("p1", stringKey, serverUrl)
        flusher.flushNow()
        advanceUntilIdle()

        assertEquals(
            listOf(RecordingSettingsApi.Call.Kind.DELETE, RecordingSettingsApi.Call.Kind.PUT),
            api.calls.map { it.kind },
            "the failed delete must not be replayed over the value set after it",
        )
        assertEquals(JsonPrimitive("1080p"), api.calls.last().value)
    }

    @Test
    fun `a newer value that also fails is the one retried`() = runTest {
        // Evicting the stale entry must not lose a genuine failure: when the
        // newer op fails too, it is the newer op — and its id — that stays
        // queued.
        val api = RecordingSettingsApi()
        val flusher = DefaultServerSettingsFlusher(api, this, debounceMs = 200)
        api.failNextPuts(2, ApiResult.Error(500, "internal", "boom"))
        api.onPut = { call ->
            if (call.value == JsonPrimitive("480p")) flusher.enqueue("p1", stringKey, "1080p", serverUrl)
        }

        flusher.enqueue("p1", stringKey, "480p", serverUrl)
        flusher.flushNow()
        advanceUntilIdle()

        assertEquals(3, api.calls.size, "the newer failed write must still be retried")
        assertEquals(JsonPrimitive("1080p"), api.calls[2].value)
    }

    @Test
    fun `keys the contract does not store never reach the server`() = runTest {
        val api = RecordingSettingsApi()
        val flusher = DefaultServerSettingsFlusher(api, this, debounceMs = 200)

        flusher.enqueue("p1", PlaybackSettingsKeys.SubtitleFontSize, "large", serverUrl)
        flusher.enqueue("p1", "made.up_key", "x", serverUrl)
        advanceUntilIdle()
        flusher.flushNow()

        assertEquals(0, api.calls.size, "non-remote keys would 404 as unknown_setting; drop locally")
    }

    // ---- Settings revision gate for subtitle text opacity -------------------

    private val translucentText = SubtitleAppearance.DEFAULT.copy(textOpacity = 40).toJsonString()

    private fun sentAppearance(api: RecordingSettingsApi): JsonObject =
        api.calls.last { it.key == objectKey }.value as JsonObject

    @Test
    fun `subtitle appearance omits textOpacity for a server below revision 14`() = runTest {
        val api = RecordingSettingsApi().apply { manifestRevision(13) }
        val flusher = DefaultServerSettingsFlusher(api, this, debounceMs = 200)

        flusher.enqueue("p1", objectKey, translucentText, serverUrl)
        advanceUntilIdle()

        val sent = sentAppearance(api)
        assertFalse(SubtitleAppearance.TEXT_OPACITY_FIELD in sent, "a revision 13 server rejects the whole object")
        assertEquals(JsonPrimitive("#ffffff"), sent["fontColor"], "every other field still goes up")
    }

    @Test
    fun `subtitle appearance keeps textOpacity for a revision 14 server`() = runTest {
        val api = RecordingSettingsApi().apply { manifestRevision(14) }
        val flusher = DefaultServerSettingsFlusher(api, this, debounceMs = 200)

        flusher.enqueue("p1", objectKey, translucentText, serverUrl)
        advanceUntilIdle()

        assertEquals(JsonPrimitive(40), sentAppearance(api)[SubtitleAppearance.TEXT_OPACITY_FIELD])
    }

    @Test
    fun `subtitle appearance is held while the revision is unknown, then sent whole`() = runTest {
        val api = RecordingSettingsApi().apply {
            capabilities = ApiResult.NetworkError(IllegalStateException("offline"))
        }
        val flusher = DefaultServerSettingsFlusher(api, this, debounceMs = 200)

        flusher.enqueue("p1", objectKey, translucentText, serverUrl)
        flusher.enqueue("p1", stringKey, "720p", serverUrl)
        flusher.flushNow()

        // Neither stripped nor whole: stripped could reset a revision-14
        // server's stored value, whole would be refused by an older one.
        assertTrue(api.calls.none { it.key == objectKey })
        assertEquals(setOf(objectKey), flusher.pendingKeys("p1"), "held, not dropped")
        assertTrue(api.calls.any { it.key == stringKey }, "the hold is per key; other writes still land")

        // Queued before the revision was known; gated when it is sent.
        api.manifestRevision(14)
        flusher.flushNow()

        assertEquals(JsonPrimitive(40), sentAppearance(api)[SubtitleAppearance.TEXT_OPACITY_FIELD])
        assertTrue(flusher.pendingKeys("p1").isEmpty())
    }

    @Test
    fun `the revision is probed once per server, not per write`() = runTest {
        val api = RecordingSettingsApi().apply { manifestRevision(13) }
        val flusher = DefaultServerSettingsFlusher(api, this, debounceMs = 200)

        flusher.enqueue("p1", objectKey, translucentText, serverUrl)
        flusher.flushNow()
        flusher.enqueue("p1", objectKey, SubtitleAppearance.DEFAULT.copy(textOpacity = 60).toJsonString(), serverUrl)
        flusher.flushNow()

        assertEquals(1, api.capabilityCalls)
        assertEquals(2, api.calls.count { it.key == objectKey })
    }

    // ---- Settings revision gate for cellular quality (revision 20) ----------

    private val cellularQuality = SettingKeys.PLAYBACK_CELLULAR_PREFERRED_QUALITY
    private val cellularBitrate = SettingKeys.PLAYBACK_CELLULAR_MAX_BITRATE_KBPS

    @Test
    fun `cellular quality is dropped for a server below revision 20`() = runTest {
        val api = RecordingSettingsApi().apply { manifestRevision(19) }
        val flusher = DefaultServerSettingsFlusher(api, this, debounceMs = 200)

        flusher.enqueue("p1", cellularQuality, "1080p", serverUrl)
        flusher.enqueue("p1", cellularBitrate, "3000", serverUrl)
        flusher.enqueueDelete("p2", cellularQuality, serverUrl)
        flusher.enqueue("p1", stringKey, "720p", serverUrl)
        flusher.flushNow()

        // The server would refuse them as unknown_setting; the device keeps them.
        assertTrue(api.calls.none { it.key == cellularQuality || it.key == cellularBitrate })
        assertTrue(flusher.pendingKeys("p1").isEmpty() && flusher.pendingKeys("p2").isEmpty(), "dropped, not held")
        assertTrue(api.calls.any { it.key == stringKey }, "other writes still land")
    }

    @Test
    fun `cellular quality is sent to a revision 20 server`() = runTest {
        val api = RecordingSettingsApi().apply { manifestRevision(20) }
        val flusher = DefaultServerSettingsFlusher(api, this, debounceMs = 200)

        flusher.enqueue("p1", cellularQuality, "auto", serverUrl)
        flusher.enqueue("p1", cellularBitrate, "0", serverUrl)
        flusher.flushNow()

        assertEquals(JsonPrimitive("auto"), api.calls.single { it.key == cellularQuality }.value)
        assertEquals(JsonNull, api.calls.single { it.key == cellularBitrate }.value, "uncapped is JSON null")
    }

    @Test
    fun `cellular quality is held while the revision is unknown`() = runTest {
        val api = RecordingSettingsApi().apply {
            capabilities = ApiResult.NetworkError(IllegalStateException("offline"))
        }
        val flusher = DefaultServerSettingsFlusher(api, this, debounceMs = 200)

        flusher.enqueue("p1", cellularQuality, "480p", serverUrl)
        flusher.flushNow()
        assertTrue(api.calls.isEmpty())
        assertEquals(setOf(cellularQuality), flusher.pendingKeys("p1"))

        api.manifestRevision(20)
        flusher.flushNow()
        assertEquals(JsonPrimitive("480p"), api.calls.single { it.key == cellularQuality }.value)
    }

    private val brightnessKey = SettingKeys.PLAYBACK_SUBTITLE_BRIGHTNESS

    @Test
    fun `subtitle brightness goes up as a JSON object to a revision 32 server`() = runTest {
        val api = RecordingSettingsApi().apply { manifestRevision(32) }
        val flusher = DefaultServerSettingsFlusher(api, this, debounceMs = 200)

        flusher.enqueue(
            "p1", brightnessKey, SubtitleBrightness(sdr = 100, hdr = 70, dolbyVision = 50).toJsonString(), serverUrl,
            scope = SettingWriteScope.Profile(),
        )
        flusher.flushNow()

        val call = api.calls.single { it.key == brightnessKey }
        assertEquals(
            JsonObject(
                mapOf("sdr" to JsonPrimitive(100L), "hdr" to JsonPrimitive(70L), "dolbyVision" to JsonPrimitive(50L)),
            ).toString(),
            call.value.toString(),
        )
        assertTrue(call.value is JsonObject, "an object, never the JSON string of one")
        assertEquals(SettingScopeIdentity.profile(), call.scope)
    }

    @Test
    fun `subtitle brightness is dropped for a revision 31 server`() = runTest {
        val api = RecordingSettingsApi().apply { manifestRevision(31) }
        val flusher = DefaultServerSettingsFlusher(api, this, debounceMs = 200)

        flusher.enqueue("p1", brightnessKey, SubtitleBrightness(hdr = 70).toJsonString(), serverUrl)
        flusher.enqueueDelete("p2", brightnessKey, serverUrl)
        flusher.enqueue("p1", stringKey, "720p", serverUrl)
        flusher.flushNow()

        // A revision 31 server would refuse it as unknown_setting.
        assertTrue(api.calls.none { it.key == brightnessKey })
        assertTrue(flusher.pendingKeys("p1").isEmpty() && flusher.pendingKeys("p2").isEmpty(), "dropped, not held")
        assertTrue(api.calls.any { it.key == stringKey }, "other writes still land")
    }

    @Test
    fun `subtitle brightness is held while the revision is unknown`() = runTest {
        val api = RecordingSettingsApi().apply {
            capabilities = ApiResult.NetworkError(IllegalStateException("offline"))
        }
        val flusher = DefaultServerSettingsFlusher(api, this, debounceMs = 200)

        flusher.enqueue("p1", brightnessKey, SubtitleBrightness(dolbyVision = 40).toJsonString(), serverUrl)
        flusher.flushNow()
        assertTrue(api.calls.isEmpty())
        assertEquals(setOf(brightnessKey), flusher.pendingKeys("p1"))

        api.manifestRevision(32)
        flusher.flushNow()
        assertTrue(api.calls.single { it.key == brightnessKey }.value is JsonObject)
    }

    @Test
    fun `subtitle brightness is encoded as an object and nothing else is`() {
        val encoded = encodeSettingWireValue(brightnessKey, """{"sdr":100,"hdr":70,"dolbyVision":100}""")
        assertTrue(encoded is JsonObject)
        assertEquals(null, encodeSettingWireValue(brightnessKey, "70"), "a bare number is a client bug, not a value")
    }

    // ---- Write scope ----------------------------------------------------

    private val syncKey = SettingKeys.PLAYER_SUBTITLE_SYNC_MS

    @Test
    fun `a profile save addresses the profile and then clears the stale device row`() = runTest {
        val api = RecordingSettingsApi()
        val flusher = DefaultServerSettingsFlusher(api, this, debounceMs = 200)

        flusher.enqueue(
            "p1", objectKey, translucentText, serverUrl,
            scope = SettingWriteScope.Profile(clearDevice = true),
        )
        advanceUntilIdle()

        assertEquals(
            listOf(
                RecordingSettingsApi.Call.Kind.PUT to SettingScopeIdentity.profile(),
                RecordingSettingsApi.Call.Kind.DELETE to SettingScopeIdentity.profileDevice(),
            ),
            api.calls.map { it.kind to it.scope },
        )
        assertTrue(api.calls.all { it.profileId == "p1" && it.key == objectKey })
    }

    @Test
    fun `a profile save without a device row sends only the profile write`() = runTest {
        val api = RecordingSettingsApi()
        val flusher = DefaultServerSettingsFlusher(api, this, debounceMs = 200)

        flusher.enqueue("p1", objectKey, translucentText, serverUrl, scope = SettingWriteScope.Profile())
        advanceUntilIdle()

        assertEquals(listOf(SettingScopeIdentity.profile()), api.calls.map { it.scope })
    }

    @Test
    fun `a failed device clear retries only the clear`() = runTest {
        val api = RecordingSettingsApi()
        api.failNextDeletes(1, ApiResult.Error(503, "unavailable", "busy"))
        val flusher = DefaultServerSettingsFlusher(api, this, debounceMs = 200)

        flusher.enqueue("p1", objectKey, translucentText, serverUrl, scope = SettingWriteScope.Profile(clearDevice = true))
        flusher.flushNow()
        assertEquals(setOf(objectKey), flusher.pendingKeys("p1"))
        advanceUntilIdle()

        assertTrue(flusher.pendingKeys("p1").isEmpty())
        // Replaying the landed PUT could overwrite a newer profile value
        // saved from another device during the retry delay.
        assertEquals(
            listOf(
                RecordingSettingsApi.Call.Kind.PUT to SettingScopeIdentity.profile(),
                RecordingSettingsApi.Call.Kind.DELETE to SettingScopeIdentity.profileDevice(),
                RecordingSettingsApi.Call.Kind.DELETE to SettingScopeIdentity.profileDevice(),
            ),
            api.calls.map { it.kind to it.scope },
        )
    }

    @Test
    fun `a device clear cancelled after the profile save landed retries only the clear`() = runTest {
        val api = RecordingSettingsApi()
        val flusher = DefaultServerSettingsFlusher(api, this, debounceMs = 200)
        var cancelled = false
        api.onDelete = {
            // The caller's flush is torn down while the clear is in flight.
            if (!cancelled) {
                cancelled = true
                throw kotlinx.coroutines.CancellationException("flush cancelled")
            }
        }

        flusher.enqueue("p1", objectKey, translucentText, serverUrl, scope = SettingWriteScope.Profile(clearDevice = true))
        flusher.flushNow()
        assertEquals(setOf(objectKey), flusher.pendingKeys("p1"))
        advanceUntilIdle()

        assertTrue(flusher.pendingKeys("p1").isEmpty())
        assertEquals(
            listOf(
                RecordingSettingsApi.Call.Kind.PUT to SettingScopeIdentity.profile(),
                RecordingSettingsApi.Call.Kind.DELETE to SettingScopeIdentity.profileDevice(),
                RecordingSettingsApi.Call.Kind.DELETE to SettingScopeIdentity.profileDevice(),
            ),
            api.calls.map { it.kind to it.scope },
            "the landed profile save must not be replayed",
        )
    }

    @Test
    fun `a second profile edit inside the debounce keeps the first one's device clear`() = runTest {
        val api = RecordingSettingsApi()
        val flusher = DefaultServerSettingsFlusher(api, this, debounceMs = 200)

        // The store drops its device marker with the first edit, so the
        // second arrives without the clear.
        flusher.enqueue("p1", syncKey, "100", serverUrl, scope = SettingWriteScope.Profile(clearDevice = true))
        flusher.enqueue("p1", syncKey, "200", serverUrl, scope = SettingWriteScope.Profile(clearDevice = false))
        advanceUntilIdle()

        assertEquals(
            listOf(
                RecordingSettingsApi.Call.Kind.PUT to SettingScopeIdentity.profile(),
                RecordingSettingsApi.Call.Kind.DELETE to SettingScopeIdentity.profileDevice(),
            ),
            api.calls.map { it.kind to it.scope },
        )
        assertEquals(JsonPrimitive(200L), api.calls.first().value)
    }

    @Test
    fun `a profile edit made while a failed save waits keeps that save's device clear`() = runTest {
        val api = RecordingSettingsApi()
        val flusher = DefaultServerSettingsFlusher(api, this, debounceMs = 200)
        api.failNextPuts(1, ApiResult.Error(503, "unavailable", "busy"))
        var edited = false
        api.onPut = {
            if (!edited) {
                edited = true
                flusher.enqueue("p1", syncKey, "200", serverUrl, scope = SettingWriteScope.Profile(clearDevice = false))
            }
        }

        flusher.enqueue("p1", syncKey, "100", serverUrl, scope = SettingWriteScope.Profile(clearDevice = true))
        flusher.flushNow()
        advanceUntilIdle()

        assertEquals(RecordingSettingsApi.Call.Kind.DELETE, api.calls.last().kind)
        assertEquals(SettingScopeIdentity.profileDevice(), api.calls.last().scope)
        assertTrue(flusher.pendingKeys("p1").isEmpty())
    }

    @Test
    fun `a revision-gated clear waits for the revision and clears from revision 19`() = runTest {
        val api = RecordingSettingsApi().apply {
            capabilities = ApiResult.NetworkError(IllegalStateException("offline"))
        }
        val flusher = DefaultServerSettingsFlusher(api, this, debounceMs = 200)

        flusher.enqueueDelete("p1", syncKey, serverUrl, onlyWhereStoredPerProfile = true)
        flusher.flushNow()
        assertTrue(api.calls.isEmpty())
        assertEquals(setOf(syncKey), flusher.pendingKeys("p1"), "an unknown revision holds the clear")

        api.manifestRevision(19)
        flusher.flushNow()
        assertEquals(RecordingSettingsApi.Call.Kind.DELETE, api.calls.single().kind)
        assertTrue(flusher.pendingKeys("p1").isEmpty())
    }

    @Test
    fun `a revision-gated clear leaves the device row alone below revision 19`() = runTest {
        val api = RecordingSettingsApi().apply { manifestRevision(18) }
        val flusher = DefaultServerSettingsFlusher(api, this, debounceMs = 200)

        flusher.enqueueDelete("p1", syncKey, serverUrl, onlyWhereStoredPerProfile = true)
        flusher.flushNow()

        assertTrue(api.calls.isEmpty(), "below 19 the device row is the only timing")
        assertTrue(flusher.pendingKeys("p1").isEmpty())
    }

    @Test
    fun `a revision-gated clear below revision 19 still sends the device write it replaced`() = runTest {
        val api = RecordingSettingsApi().apply {
            capabilities = ApiResult.NetworkError(IllegalStateException("offline"))
        }
        val flusher = DefaultServerSettingsFlusher(api, this, debounceMs = 200)

        // Delay edited offline with the toggle on, then the toggle turned off.
        flusher.enqueue("p1", syncKey, "250", serverUrl)
        flusher.enqueueDelete("p1", syncKey, serverUrl, onlyWhereStoredPerProfile = true)
        flusher.flushNow()
        assertTrue(api.calls.isEmpty())

        api.manifestRevision(18)
        flusher.flushNow()

        val call = api.calls.single()
        assertEquals(RecordingSettingsApi.Call.Kind.PUT, call.kind)
        assertEquals(SettingScopeIdentity.profileDevice(), call.scope)
        assertEquals(JsonPrimitive(250L), call.value)
        assertTrue(flusher.pendingKeys("p1").isEmpty())
    }

    @Test
    fun `a revision-gated clear enqueued while the device write is in flight keeps it if that write fails`() = runTest {
        val api = RecordingSettingsApi().apply { manifestRevision(18) }
        val flusher = DefaultServerSettingsFlusher(api, this, debounceMs = 200)
        api.failNextPuts(1, ApiResult.Error(503, "unavailable", "busy"))
        var toggledOff = false
        api.onPut = {
            // The toggle is turned off while the delay's device write is on the wire.
            if (!toggledOff) {
                toggledOff = true
                flusher.enqueueDelete("p1", syncKey, serverUrl, onlyWhereStoredPerProfile = true)
            }
        }

        flusher.enqueue("p1", syncKey, "250", serverUrl)
        flusher.flushNow()
        advanceUntilIdle()

        // Below revision 19 the clear is a no-op, so the failed write must
        // still be retried rather than settled by the clear.
        assertTrue(api.calls.none { it.kind == RecordingSettingsApi.Call.Kind.DELETE }, "${api.calls}")
        assertEquals(2, api.calls.count { it.kind == RecordingSettingsApi.Call.Kind.PUT })
        assertEquals(JsonPrimitive(250L), api.calls.last().value)
        assertTrue(flusher.pendingKeys("p1").isEmpty())
    }

    @Test
    fun `a revision-gated clear from revision 19 drops the device write it replaced`() = runTest {
        val api = RecordingSettingsApi().apply { manifestRevision(19) }
        val flusher = DefaultServerSettingsFlusher(api, this, debounceMs = 200)

        flusher.enqueue("p1", syncKey, "250", serverUrl)
        flusher.enqueueDelete("p1", syncKey, serverUrl, onlyWhereStoredPerProfile = true)
        flusher.flushNow()

        assertEquals(RecordingSettingsApi.Call.Kind.DELETE, api.calls.single().kind)
    }

    @Test
    fun `a timing save queued before a device write in the same drain does not overwrite it`() = runTest {
        val api = RecordingSettingsApi().apply { manifestRevision(18) }
        val flusher = DefaultServerSettingsFlusher(api, this, debounceMs = 200)
        api.failNextPuts(1, ApiResult.Error(503, "unavailable", "busy"))

        // Both queued before the revision was known, so they drain together.
        flusher.enqueue("p1", syncKey, "100", serverUrl, scope = SettingWriteScope.Profile())
        flusher.enqueue("p1", syncKey, "200", serverUrl)
        flusher.flushNow()
        advanceUntilIdle()

        // At revision 18 the profile save falls back to the row the newer
        // device write owns, so it is dropped; only the failed device write
        // is retried.
        assertTrue(api.calls.isNotEmpty())
        assertTrue(
            api.calls.all { it.value == JsonPrimitive(200L) },
            "the older value must not be sent over the newer one: ${api.calls.map { it.value }}",
        )
        assertTrue(flusher.pendingKeys("p1").isEmpty())
    }

    @Test
    fun `a carried-over device clear does not delete a device write sent later in the same drain`() = runTest {
        val api = RecordingSettingsApi()
        val flusher = DefaultServerSettingsFlusher(api, this, debounceMs = 200)
        val deviceValue = SubtitleAppearance.DEFAULT.toJsonString()
        api.failNextPuts(1, ApiResult.Error(503, "unavailable", "busy"))
        api.failNextDeletes(1, ApiResult.Error(503, "unavailable", "busy"))
        var edited = false
        api.onPut = {
            // A second profile edit, then "Only on This Device" turned on,
            // while the first save is on the wire.
            if (!edited) {
                edited = true
                flusher.enqueue("p1", objectKey, translucentText, serverUrl, scope = SettingWriteScope.Profile())
                flusher.enqueue("p1", objectKey, deviceValue, serverUrl)
            }
        }

        flusher.enqueue("p1", objectKey, translucentText, serverUrl, scope = SettingWriteScope.Profile(clearDevice = true))
        flusher.flushNow()
        advanceUntilIdle()

        val last = api.calls.last()
        assertEquals(RecordingSettingsApi.Call.Kind.PUT to SettingScopeIdentity.profileDevice(), last.kind to last.scope)
        assertTrue(flusher.pendingKeys("p1").isEmpty())
    }

    @Test
    fun `a failed timing save that fell back to the device row does not overwrite a newer device write`() = runTest {
        val api = RecordingSettingsApi().apply { manifestRevision(18) }
        val flusher = DefaultServerSettingsFlusher(api, this, debounceMs = 200)
        api.failNextPuts(1, ApiResult.Error(503, "unavailable", "busy"))
        var edited = false
        api.onPut = {
            // Queued once the store knows the revision is 18: a device write.
            if (!edited) {
                edited = true
                flusher.enqueue("p1", syncKey, "200", serverUrl)
            }
        }

        // Queued before the revision was known: a profile intent.
        flusher.enqueue("p1", syncKey, "100", serverUrl, scope = SettingWriteScope.Profile())
        flusher.flushNow()
        advanceUntilIdle()

        assertEquals(
            listOf(JsonPrimitive(100L), JsonPrimitive(200L)),
            api.calls.map { it.value },
            "the older value must not be replayed over the newer one",
        )
        assertTrue(api.calls.all { it.scope == SettingScopeIdentity.profileDevice() })
        assertTrue(flusher.pendingKeys("p1").isEmpty())
    }

    @Test
    fun `retried timing writes below revision 19 land in the order they were made`() = runTest {
        val api = RecordingSettingsApi().apply { manifestRevision(18) }
        val flusher = DefaultServerSettingsFlusher(api, this, debounceMs = 200)
        api.failNextPuts(3, ApiResult.Error(503, "unavailable", "busy"))
        var puts = 0
        api.onPut = {
            puts++
            // Each edit is made while the previous write is on the wire.
            when (puts) {
                1 -> flusher.enqueue("p1", syncKey, "200", serverUrl)
                2 -> flusher.enqueue("p1", syncKey, "300", serverUrl, scope = SettingWriteScope.Profile())
            }
        }

        flusher.enqueue("p1", syncKey, "100", serverUrl, scope = SettingWriteScope.Profile())
        flusher.flushNow()
        advanceUntilIdle()

        assertTrue(api.calls.all { it.scope == SettingScopeIdentity.profileDevice() })
        assertEquals(JsonPrimitive(300L), api.calls.last().value, "the newest edit lands last")
        assertTrue(flusher.pendingKeys("p1").isEmpty())
    }

    @Test
    fun `a held timing save does not overwrite a device write made while the revision was unknown`() = runTest {
        val api = RecordingSettingsApi().apply {
            capabilities = ApiResult.NetworkError(IllegalStateException("offline"))
        }
        val flusher = DefaultServerSettingsFlusher(api, this, debounceMs = 200)

        flusher.enqueue("p1", syncKey, "100", serverUrl, scope = SettingWriteScope.Profile())
        flusher.flushNow()
        assertTrue(api.calls.isEmpty())
        // "Only on This Device" turned on and the delay edited: a device
        // write, which needs no revision and lands.
        flusher.enqueue("p1", syncKey, "200", serverUrl)
        flusher.flushNow()

        api.manifestRevision(18)
        flusher.flushNow()

        assertEquals(
            listOf(JsonPrimitive(200L)),
            api.calls.map { it.value },
            "at revision 18 the held save falls back to the row the newer write owns",
        )
        assertTrue(flusher.pendingKeys("p1").isEmpty())
    }

    @Test
    fun `a failed device write kept by a revision-gated clear checks the revision again on retry`() = runTest {
        val api = RecordingSettingsApi().apply { manifestRevision(18) }
        val revision = SettingsContractRevision({ api.getContractCapabilities() })
        val flusher = DefaultServerSettingsFlusher(api, this, debounceMs = 200, contractRevision = revision)
        api.failNextPuts(1, ApiResult.Error(503, "unavailable", "busy"))

        flusher.enqueue("p1", syncKey, "250", serverUrl)
        flusher.enqueueDelete("p1", syncKey, serverUrl, onlyWhereStoredPerProfile = true)
        flusher.flushNow()
        assertEquals(RecordingSettingsApi.Call.Kind.PUT, api.calls.single().kind)

        // The server is upgraded before the retry.
        api.manifestRevision(19)
        revision.refresh(serverUrl)
        flusher.flushNow()

        assertEquals(2, api.calls.size)
        assertEquals(RecordingSettingsApi.Call.Kind.DELETE, api.calls.last().kind)
        assertTrue(flusher.pendingKeys("p1").isEmpty())
    }

    @Test
    fun `subtitle timing goes to the profile from revision 19`() = runTest {
        val api = RecordingSettingsApi().apply { manifestRevision(19) }
        val flusher = DefaultServerSettingsFlusher(api, this, debounceMs = 200)

        flusher.enqueue(
            "p1", syncKey, "250", serverUrl,
            scope = SettingWriteScope.Profile(clearDevice = true),
        )
        advanceUntilIdle()

        assertEquals(
            listOf(SettingScopeIdentity.profile(), SettingScopeIdentity.profileDevice()),
            api.calls.map { it.scope },
        )
    }

    @Test
    fun `subtitle timing stays on the device below revision 19 and clears nothing`() = runTest {
        val api = RecordingSettingsApi().apply { manifestRevision(18) }
        val flusher = DefaultServerSettingsFlusher(api, this, debounceMs = 200)

        flusher.enqueue(
            "p1", syncKey, "250", serverUrl,
            scope = SettingWriteScope.Profile(clearDevice = true),
        )
        advanceUntilIdle()

        assertEquals(1, api.calls.size, "a revision 18 server refuses scope=profile with a 422")
        assertEquals(RecordingSettingsApi.Call.Kind.PUT, api.calls.single().kind)
        assertEquals(SettingScopeIdentity.profileDevice(), api.calls.single().scope)
        assertEquals(JsonPrimitive(250L), api.calls.single().value)
    }

    @Test
    fun `subtitle timing is held while the revision is unknown`() = runTest {
        val api = RecordingSettingsApi().apply {
            capabilities = ApiResult.NetworkError(IllegalStateException("offline"))
        }
        val flusher = DefaultServerSettingsFlusher(api, this, debounceMs = 200)

        flusher.enqueue("p1", syncKey, "250", serverUrl, scope = SettingWriteScope.Profile())
        flusher.flushNow()
        assertTrue(api.calls.isEmpty(), "neither scope is safe to guess")
        assertEquals(setOf(syncKey), flusher.pendingKeys("p1"))

        api.manifestRevision(19)
        flusher.flushNow()
        assertEquals(SettingScopeIdentity.profile(), api.calls.single().scope)
    }

    @Test
    fun `a device write after a profile save is not cleared by it`() = runTest {
        val api = RecordingSettingsApi()
        val flusher = DefaultServerSettingsFlusher(api, this, debounceMs = 200)

        flusher.enqueue("p1", objectKey, translucentText, serverUrl, scope = SettingWriteScope.Profile(clearDevice = true))
        flusher.enqueue("p1", objectKey, SubtitleAppearance.DEFAULT.toJsonString(), serverUrl)
        advanceUntilIdle()

        assertEquals(
            listOf(
                RecordingSettingsApi.Call.Kind.PUT to SettingScopeIdentity.profile(),
                RecordingSettingsApi.Call.Kind.PUT to SettingScopeIdentity.profileDevice(),
            ),
            api.calls.map { it.kind to it.scope },
        )
    }

    @Test
    fun `a profile save that clears the device row supersedes a queued device write`() = runTest {
        val api = RecordingSettingsApi()
        val flusher = DefaultServerSettingsFlusher(api, this, debounceMs = 200)

        flusher.enqueue("p1", objectKey, SubtitleAppearance.DEFAULT.toJsonString(), serverUrl)
        flusher.enqueue("p1", objectKey, translucentText, serverUrl, scope = SettingWriteScope.Profile(clearDevice = true))
        advanceUntilIdle()

        assertEquals(
            listOf(
                RecordingSettingsApi.Call.Kind.PUT to SettingScopeIdentity.profile(),
                RecordingSettingsApi.Call.Kind.DELETE to SettingScopeIdentity.profileDevice(),
            ),
            api.calls.map { it.kind to it.scope },
        )
    }

    @Test
    fun `a retried profile save does not delete a device value written while it was in flight`() = runTest {
        val api = RecordingSettingsApi()
        val flusher = DefaultServerSettingsFlusher(api, this, debounceMs = 200)
        val deviceValue = SubtitleAppearance.DEFAULT.toJsonString()
        api.failNextPuts(1, ApiResult.Error(503, "unavailable", "busy"))
        var deviceWritten = false
        api.onPut = { call ->
            // "Only on This Device" turned on while the profile save is on the wire.
            if (call.scope == SettingScopeIdentity.profile() && !deviceWritten) {
                deviceWritten = true
                flusher.enqueue("p1", objectKey, deviceValue, serverUrl)
            }
        }

        flusher.enqueue("p1", objectKey, translucentText, serverUrl, scope = SettingWriteScope.Profile(clearDevice = true))
        flusher.flushNow()
        advanceUntilIdle()

        assertTrue(
            api.calls.none { it.kind == RecordingSettingsApi.Call.Kind.DELETE },
            "the retry must not clear the newer device value: ${api.calls}",
        )
        assertEquals(
            listOf(SettingScopeIdentity.profile(), SettingScopeIdentity.profileDevice(), SettingScopeIdentity.profile()),
            api.calls.map { it.scope },
        )
        assertTrue(flusher.pendingKeys("p1").isEmpty())
    }

    @Test
    fun `profile writes for two profiles keep their own profile and scope`() = runTest {
        val api = RecordingSettingsApi()
        val flusher = DefaultServerSettingsFlusher(api, this, debounceMs = 200)

        flusher.enqueue("p1", objectKey, translucentText, serverUrl, scope = SettingWriteScope.Profile())
        flusher.enqueue("p2", objectKey, translucentText, serverUrl)
        advanceUntilIdle()

        assertEquals(SettingScopeIdentity.profile(), api.calls.single { it.profileId == "p1" }.scope)
        assertEquals(SettingScopeIdentity.profileDevice(), api.calls.single { it.profileId == "p2" }.scope)
    }
}

/**
 * Records every putValue / deleteValue call. Constructed with a no-op
 * HttpClient because we override the only methods the flusher invokes —
 * the underlying client is never touched.
 */
private class RecordingSettingsApi : SettingsApi(org.siloserver.silo.network.apiv2.SettingsV2Api(HttpClient(), org.siloserver.silo.network.TokenManagerImpl(), org.siloserver.silo.network.apiv2.ApiV2Gate.Unrestricted)) {
    data class Call(
        val kind: Kind,
        val key: String,
        val value: JsonElement?,
        val profileId: String?,
        val scope: SettingScopeIdentity,
    ) {
        enum class Kind { PUT, DELETE }
    }

    val calls = mutableListOf<Call>()

    /** What the settings capabilities probe answers; the generated revision by default. */
    var capabilities: ApiResult<SettingsContractCapabilities> = capabilitiesAt(SettingKeys.REVISION)
    var capabilityCalls = 0

    fun manifestRevision(revision: Int) {
        capabilities = capabilitiesAt(revision)
    }

    override suspend fun getContractCapabilities(): ApiResult<SettingsContractCapabilities> {
        capabilityCalls++
        return capabilities
    }

    /**
     * Runs while a call is "in flight", before its result is returned — the
     * hook for simulating the user editing the same setting during a flush.
     */
    var onPut: ((Call) -> Unit)? = null
    var onDelete: ((Call) -> Unit)? = null

    private var putFailuresRemaining = 0
    private var putFailure: ApiResult<StoredSettingValue>? = null
    private var deleteFailuresRemaining = 0
    private var deleteFailure: ApiResult<Unit>? = null

    private fun capabilitiesAt(revision: Int): ApiResult<SettingsContractCapabilities> =
        ApiResult.Success(
            SettingsContractCapabilities(apiVersion = 1, manifestRevision = revision, supportsBatchedEffective = true),
        )

    fun failNextPuts(count: Int, failure: ApiResult<StoredSettingValue>) {
        putFailuresRemaining = count
        putFailure = failure
    }

    fun failNextDeletes(count: Int, failure: ApiResult<Unit>) {
        deleteFailuresRemaining = count
        deleteFailure = failure
    }

    override suspend fun putValue(
        key: String,
        scope: SettingScopeIdentity,
        value: JsonElement,
        profileId: String?,
        authority: org.siloserver.silo.network.AuthScopeSnapshot?,
    ): ApiResult<StoredSettingValue> {
        val call = Call(Call.Kind.PUT, key, value, profileId, scope)
        calls.add(call)
        onPut?.invoke(call)
        if (putFailuresRemaining > 0) {
            putFailuresRemaining--
            return putFailure ?: ApiResult.Error(500, "internal", "boom")
        }
        return ApiResult.Success(
            StoredSettingValue(key = key, scope = SettingScope.PROFILE_DEVICE.wire, value = value),
        )
    }

    override suspend fun deleteValue(
        key: String,
        scope: SettingScopeIdentity,
        profileId: String?,
        authority: org.siloserver.silo.network.AuthScopeSnapshot?,
    ): ApiResult<Unit> {
        val call = Call(Call.Kind.DELETE, key, null, profileId, scope)
        calls.add(call)
        onDelete?.invoke(call)
        if (deleteFailuresRemaining > 0) {
            deleteFailuresRemaining--
            return deleteFailure ?: ApiResult.Error(500, "internal", "boom")
        }
        return ApiResult.Success(Unit)
    }
}
