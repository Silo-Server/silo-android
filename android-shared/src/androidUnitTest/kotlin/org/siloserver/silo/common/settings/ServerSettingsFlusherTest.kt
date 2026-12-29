package org.siloserver.silo.common.settings

import org.siloserver.silo.model.settings.SettingBatchEntry
import org.siloserver.silo.model.settings.SettingKeys
import org.siloserver.silo.model.settings.SettingScope
import org.siloserver.silo.model.settings.SettingScopeIdentity
import org.siloserver.silo.model.settings.SettingsContractCapabilities
import org.siloserver.silo.model.settings.StoredSettingValue
import org.siloserver.silo.model.settings.SubtitleAppearance
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.network.AuthScopeSnapshot
import org.siloserver.silo.network.api.SettingsApi
import io.ktor.client.HttpClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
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

    private fun ServerSettingsFlusher.pendingFor(profileId: String, authority: AuthScopeSnapshot? = null) =
        pendingKeys(settingsOwnerKey(profileId, serverUrl, authority))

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
        assertEquals(setOf(objectKey), flusher.pendingFor("p1"), "held, not dropped")
        assertTrue(api.calls.any { it.key == stringKey }, "the hold is per key; other writes still land")

        // Queued before the revision was known; gated when it is sent.
        api.manifestRevision(14)
        flusher.flushNow()

        assertEquals(JsonPrimitive(40), sentAppearance(api)[SubtitleAppearance.TEXT_OPACITY_FIELD])
        assertTrue(flusher.pendingFor("p1").isEmpty())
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
        assertTrue(flusher.pendingFor("p1").isEmpty() && flusher.pendingFor("p2").isEmpty(), "dropped, not held")
        assertTrue(api.calls.any { it.key == stringKey }, "other writes still land")
    }

    // ---- Write scope ----------------------------------------------------

    private val syncKey = SettingKeys.PLAYER_SUBTITLE_SYNC_MS

    @Test
    fun `a failed device clear retries only the clear`() = runTest {
        val api = RecordingSettingsApi()
        api.failNextDeletes(1, ApiResult.Error(503, "unavailable", "busy"))
        val flusher = DefaultServerSettingsFlusher(api, this, debounceMs = 200)

        flusher.enqueue("p1", objectKey, translucentText, serverUrl, scope = SettingWriteScope.Profile(clearDevice = true))
        flusher.flushNow()
        assertEquals(setOf(objectKey), flusher.pendingFor("p1"))
        advanceUntilIdle()

        assertTrue(flusher.pendingFor("p1").isEmpty())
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
        assertTrue(flusher.pendingFor("p1").isEmpty())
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
        assertTrue(flusher.pendingFor("p1").isEmpty())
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
        assertTrue(flusher.pendingFor("p1").isEmpty())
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
        assertTrue(flusher.pendingFor("p1").isEmpty())
    }

    // ---- Kept on this device until the server has it --------------------

    private val account = "6f1c2f0a-0000-4000-8000-000000000001"
    private val offline = ApiResult.NetworkError(IllegalStateException("offline"))

    private fun signedIn(
        profileId: String = "p1",
        profileToken: String? = "pin-proof",
        generation: Long = 1,
        accountId: String = account,
    ) = AuthScopeSnapshot(
        "server", profileId, serverUrl, profileToken,
        identityGeneration = generation, credentialEpoch = generation, accountId = accountId,
    )

    private class MemoryJournal : SettingsWriteJournal {
        val lists = mutableMapOf<String, List<JournaledSettingWrite>>()
        val written = mutableListOf<List<JournaledSettingWrite>>()
        override fun read(owner: String) = lists[owner].orEmpty()
        override fun write(owner: String, writes: List<JournaledSettingWrite>) {
            written += writes
            if (writes.isEmpty()) lists.remove(owner) else lists[owner] = writes
        }
    }

    private fun CoroutineScope.flusher(
        api: RecordingSettingsApi,
        journal: MemoryJournal,
        active: () -> AuthScopeSnapshot?,
    ) = DefaultServerSettingsFlusher(
        api, this, debounceMs = 200,
        getServerUrl = { active()?.serverUrl }, getAuthScope = { active() }, journal = journal,
    )

    @Test
    fun `a held device change outlives the app and a held profile change waits for the viewer`() = runTest {
        val api = RecordingSettingsApi().apply { failNextPuts(Int.MAX_VALUE, offline) }
        val journal = MemoryJournal()
        val before = signedIn()
        val first = flusher(api, journal, { before })
        first.enqueue("p1", stringKey, "720p", serverUrl, before)
        first.enqueue("p1", objectKey, translucentText, serverUrl, before, SettingWriteScope.Profile(clearDevice = true))
        advanceUntilIdle()
        assertFalse("pin-proof" in journal.lists.toString(), "a PIN proof never reaches the disk")

        val after = signedIn(profileToken = "new-proof", generation = 9)
        api.calls.clear()
        api.failNextPuts(0, offline)
        val second = flusher(api, journal, { after })
        second.flushNow()
        assertEquals(listOf(stringKey), api.calls.map { it.key }, "another device may have saved a newer profile value")
        assertEquals(setOf(objectKey), second.unsaved.value.values.single().held)

        val owner = settingsOwnerKey("p1", serverUrl, after)
        second.releaseHeld(owner, setOf(stringKey), after)
        second.flushNow()
        assertEquals(setOf(objectKey), second.pendingFor("p1", after), "Try Again on another page")
        second.releaseHeld(owner, setOf(objectKey), after)
        second.flushNow()
        assertTrue(journal.lists.isEmpty())
    }

    @Test
    fun `a profile switch or an expired PIN during a send keeps the change for the profile that made it`() = runTest {
        for (answer in listOf(ApiResult.Error(0, "identity_changed", ""), ApiResult.Error(403, "profile_verification_required", ""))) {
            val api = RecordingSettingsApi().apply { failNextPuts(1, answer) }
            val journal = MemoryJournal()
            var active = signedIn("p1")
            val flusher = flusher(api, journal, { active })
            flusher.enqueue("p1", stringKey, "720p", serverUrl, active)
            api.onPut = { active = signedIn("p2") }
            flusher.flushNow()
            api.onPut = null
            flusher.flushNow()
            assertEquals(listOf<String?>("p1"), api.calls.map { it.profileId })
            assertTrue(flusher.unsaved.value.values.all { it.refused.isEmpty() })

            active = signedIn("p1", profileToken = "entered-again")
            flusher.flushNow()
            assertEquals(listOf<String?>("p1", "p1"), api.calls.map { it.profileId })
            assertEquals(JsonPrimitive("720p"), api.calls.last().value)
            assertTrue(journal.lists.isEmpty())
        }
    }

    @Test
    fun `a change is still sent when its screen closes during the send`() = runTest {
        val api = RecordingSettingsApi().apply { failNextPuts(1, offline) }
        val owner = signedIn()
        val mode = SettingKeys.PLAYBACK_SUBTITLE_MODE
        val flusher = DefaultServerSettingsFlusher(api, this, getServerUrl = { serverUrl },
            getAuthScope = { yield(); owner }, journal = MemoryJournal())
        val screen = launch { flusher.save(mode, "always", clearDevice = false, owner) }
        api.onPut = { screen.cancel() }
        advanceUntilIdle()
        assertEquals(2, api.calls.size)
        assertTrue(flusher.pendingFor("p1", owner).isEmpty())
    }

    @Test
    fun `two accounts with the same profile id never see or lose each other's changes`() = runTest {
        val api = RecordingSettingsApi().apply { failNextPuts(Int.MAX_VALUE, offline) }
        val journal = MemoryJournal()
        val mode = SettingKeys.PLAYBACK_SUBTITLE_MODE
        val one = signedIn("default", generation = 1)
        val two = signedIn("default", generation = 2, accountId = "6f1c2f0a-0000-4000-8000-000000000002")
        var active = one
        val flusher = flusher(api, journal, { active })
        flusher.save(mode, "always", clearDevice = true, one)
        flusher.enqueue("default", stringKey, "720p", serverUrl, one)
        advanceUntilIdle()

        // Before anything has noticed the switch, the first account's changes are still in memory.
        active = two
        assertTrue(flusher.unsavedValues(two, listOf(mode)).isEmpty())
        assertTrue(flusher.pendingFor("default", two).isEmpty())
        flusher.discardHeld(settingsOwnerKey("default", serverUrl, two), setOf(mode, stringKey), { true }, {})
        flusher.enqueue("default", stringKey, "480p", serverUrl, two)
        advanceUntilIdle()
        api.calls.clear()
        api.failNextPuts(0, offline)
        flusher.releaseHeld(settingsOwnerKey("default", serverUrl, two), setOf(mode, stringKey), two)
        flusher.flushNow()
        assertEquals(listOf<Any?>(JsonPrimitive("480p")), api.calls.map { it.value })

        active = one
        api.calls.clear()
        flusher.flushNow()
        assertEquals(listOf<Any?>(JsonPrimitive("720p")), api.calls.map { it.value })
        assertEquals(mapOf(mode to "always"), flusher.unsavedValues(one, listOf(mode)))
    }

    @Test
    fun `discarding keeps a change edited again while the server is read and lets a sign-out flush meanwhile`() = runTest {
        val api = RecordingSettingsApi().apply { failNextPuts(Int.MAX_VALUE, offline) }
        val journal = MemoryJournal()
        val owner = signedIn()
        val ownerKey = settingsOwnerKey("p1", serverUrl, owner)
        val flusher = flusher(api, journal, { owner })
        flusher.enqueue("p1", stringKey, "720p", serverUrl, owner)
        flusher.enqueue("p1", boolKey, "true", serverUrl, owner)
        advanceUntilIdle()

        assertFalse(flusher.discardHeld(ownerKey, setOf(stringKey, boolKey), { false }, { error("nothing was read") }))
        assertEquals(setOf(stringKey, boolKey), flusher.unsaved.value.values.single().held)

        var shown = emptySet<String>()
        val editsThenReads = suspend {
            flusher.enqueue("p1", stringKey, "480p", serverUrl, owner)
            flusher.flushNow()
            true
        }
        assertTrue(flusher.discardHeld(ownerKey, setOf(stringKey, boolKey), editsThenReads, { shown = it }))
        assertEquals(setOf(boolKey), shown)
        assertEquals(listOf<String?>("480p"), journal.lists.values.single().map { it.value })
    }

    // ---- A preset and this device's subtitle place ---------------------------

    private val placeKey = SettingKeys.PLAYER_SUBTITLE_PLACE
    private val preset = SubtitleAppearance.DEFAULT.toJsonString()
    private val device = SettingScopeIdentity.profileDevice()
    private val profile = SettingScopeIdentity.profile()

    private fun ServerSettingsFlusher.move(height: Int, authority: AuthScopeSnapshot? = null) =
        enqueue("p1", placeKey, "{\"positionY\":$height}", serverUrl, authority)

    private fun ServerSettingsFlusher.pickPreset(
        scope: SettingWriteScope = SettingWriteScope.Profile(clearDevice = false),
        authority: AuthScopeSnapshot? = null,
    ) = enqueue("p1", objectKey, preset, serverUrl, authority, scope, clearing = placeKey)

    private fun RecordingSettingsApi.sent() = calls.map { Triple(it.kind, it.key, it.scope) }

    @Test
    fun `a preset and the clear of the place go out in one request`() = runTest {
        val api = RecordingSettingsApi()
        val flusher = DefaultServerSettingsFlusher(api, this, debounceMs = 200)
        flusher.move(40)
        flusher.pickPreset(SettingWriteScope.Profile(clearDevice = true))
        advanceUntilIdle()

        assertTrue(api.calls.isEmpty(), "the older move is not sent, nor anything one by one")
        assertEquals(
            listOf(listOf(Triple(objectKey, profile, true), Triple(objectKey, device, false), Triple(placeKey, device, false))),
            api.batches.map { batch -> batch.map { Triple(it.key, it.scope, it.value != null) } },
        )
        assertTrue(flusher.pendingFor("p1").isEmpty())
    }

    @Test
    fun `the app can be killed at any moment without keeping a preset and losing its clear`() = runTest {
        val journal = MemoryJournal()
        val owner = signedIn()
        val flusher = flusher(RecordingSettingsApi(), journal, { owner })
        flusher.move(40, owner)
        flusher.pickPreset(SettingWriteScope.Device, owner)
        advanceUntilIdle()
        val withPreset = journal.written.filter { writes -> writes.any { it.key == objectKey } }
        assertTrue(withPreset.isNotEmpty())
        assertTrue(withPreset.all { writes -> writes.any { it.key == placeKey && it.value == null } }, "$withPreset")
    }

    /** What one request carried: each key and its value, null for a clear. */
    private fun List<SettingBatchEntry>.contents() = map { it.key to it.value?.toString() }

    private fun presetWith(place: String?) = listOf(objectKey to preset, placeKey to place)

    @Test
    fun `a move made before its preset was sent goes out in one request with it`() = runTest {
        val api = RecordingSettingsApi()
        val flusher = DefaultServerSettingsFlusher(api, this, debounceMs = 200)
        flusher.pickPreset()
        flusher.move(70)
        flusher.move(75)
        advanceUntilIdle()
        assertEquals(listOf(presetWith("{\"positionY\":75}")), api.batches.map { it.contents() })
        assertTrue(api.calls.isEmpty(), "neither may land alone: ${api.calls}")

        // Undone before it was sent, it is the preset's clear again.
        flusher.pickPreset()
        flusher.move(80)
        flusher.enqueueDelete("p1", placeKey, serverUrl)
        advanceUntilIdle()
        assertEquals(presetWith(null), api.batches.last().contents())
        assertTrue(api.calls.isEmpty())

        // Refused together: the old preset and the old place are both still there.
        api.batchFailures += ApiResult.Error(400, "invalid_value", "no")
        flusher.pickPreset()
        flusher.move(85)
        advanceUntilIdle()
        assertTrue(api.calls.isEmpty())
        assertEquals(setOf(objectKey, placeKey), flusher.unsaved.value.values.single().refused)
    }

    @Test
    fun `a move made while its preset is on its way follows it, or goes with the next try`() = runTest {
        val api = RecordingSettingsApi()
        val flusher = DefaultServerSettingsFlusher(api, this, debounceMs = 200)
        fun moveDuringNextBatch(height: Int) {
            api.onBatch = { api.onBatch = null; flusher.move(height) }
        }
        moveDuringNextBatch(80)
        flusher.pickPreset()
        advanceUntilIdle()
        assertEquals(1, api.batches.size)
        assertEquals("{\"positionY\":80}", api.calls.single().value.toString())

        api.calls.clear()
        api.batches.clear()
        api.batchFailures += offline
        moveDuringNextBatch(90)
        flusher.pickPreset()
        advanceUntilIdle()
        assertEquals(listOf(presetWith(null), presetWith("{\"positionY\":90}")), api.batches.map { it.contents() })
        assertTrue(api.calls.isEmpty(), "the move must not go ahead of its preset: ${api.calls}")
        assertTrue(flusher.pendingFor("p1").isEmpty())
    }

    @Test
    fun `a second preset refused after a first one landed keeps its clear with it`() = runTest {
        val api = RecordingSettingsApi()
        val flusher = DefaultServerSettingsFlusher(api, this, debounceMs = 200)
        flusher.pickPreset()
        advanceUntilIdle()
        api.batchFailures += ApiResult.Error(400, "invalid_value", "no")
        flusher.pickPreset()
        advanceUntilIdle()
        assertEquals(listOf(presetWith(null), presetWith(null)), api.batches.map { it.contents() })
        assertTrue(api.calls.isEmpty(), "the place must outlive the refused preset")
        assertEquals(setOf(objectKey, placeKey), flusher.unsaved.value.values.single().refused)
    }

    @Test
    fun `a server that turns out not to batch gets the preset, then the move or the clear`() = runTest {
        for (moves in listOf(true, false)) {
            val put = RecordingSettingsApi.Call.Kind.PUT
            val place = Triple(if (moves) put else RecordingSettingsApi.Call.Kind.DELETE, placeKey, device)
            val api = RecordingSettingsApi().apply { batchFailures += ApiResult.Error(501, "not_implemented", "") }
            val flusher = DefaultServerSettingsFlusher(api, this, debounceMs = 200)
            fun pick() {
                flusher.pickPreset()
                if (moves) flusher.move(70)
            }
            pick()
            advanceUntilIdle()
            assertEquals(1, api.batches.size, "asked once")
            assertEquals(listOf(Triple(put, objectKey, profile), place), api.sent())

            // The preset lands and the rest doesn't: that alone is tried again.
            api.calls.clear()
            api.onPut = { if (it.key == objectKey) api.placeFailure = ApiResult.Error(503, "unavailable", "busy") }
            pick()
            advanceUntilIdle()
            assertEquals(listOf(Triple(put, objectKey, profile), place, place), api.sent())
            assertTrue(flusher.unsaved.value.isEmpty())

            // Refused for good, it says so, without calling the preset refused.
            api.onPut = { if (it.key == objectKey) api.placeFailure = ApiResult.Error(400, "invalid_value", "no") }
            pick()
            advanceUntilIdle()
            assertEquals(setOf(placeKey), flusher.unsaved.value.values.single().refused)
            assertEquals(1, api.batches.size)
        }
    }

    @Test
    fun `a preset waits for the move being sent`() = runTest {
        val api = RecordingSettingsApi()
        val flusher = DefaultServerSettingsFlusher(api, this, debounceMs = 200)
        val order = mutableListOf<String>()
        api.onPut = { order += it.key; if (order.size == 1) flusher.pickPreset() }
        api.onBatch = { order += "batch" }
        flusher.move(40)
        advanceUntilIdle()
        assertEquals(listOf(placeKey, "batch"), order)
    }

    @Test
    fun `without batches the preset goes first and a refused one keeps the place`() = runTest {
        for (batchAnswer in listOf(null, ApiResult.Error(501, "not_implemented", ""))) {
            val api = RecordingSettingsApi().apply { batches(batchAnswer != null) }
            val flusher = DefaultServerSettingsFlusher(api, this, debounceMs = 200)
            batchAnswer?.let { api.batchFailures += it }
            flusher.pickPreset()
            advanceUntilIdle()
            assertEquals(
                listOf(
                    Triple(RecordingSettingsApi.Call.Kind.PUT, objectKey, profile),
                    Triple(RecordingSettingsApi.Call.Kind.DELETE, placeKey, device),
                ),
                api.sent(),
            )

            api.calls.clear()
            api.failNextPuts(1, ApiResult.Error(400, "invalid_value", "no"))
            flusher.pickPreset()
            advanceUntilIdle()
            assertEquals(listOf(objectKey), api.calls.map { it.key }, "the place must outlive a preset that wasn't saved")
            assertEquals(setOf(objectKey, placeKey), flusher.unsaved.value.values.single().refused)
        }
    }

    @Test
    fun `a clear that fails after its preset landed is retried alone`() = runTest {
        val api = RecordingSettingsApi().apply { batches(false) }
        api.failNextDeletes(1, ApiResult.Error(503, "unavailable", "busy"))
        val flusher = DefaultServerSettingsFlusher(api, this, debounceMs = 200)
        flusher.pickPreset()
        advanceUntilIdle()
        assertEquals(listOf(objectKey, placeKey, placeKey), api.calls.map { it.key })
        assertTrue(flusher.pendingFor("p1").isEmpty())

        api.failNextDeletes(1, ApiResult.Error(400, "invalid_value", "no"))
        flusher.pickPreset()
        advanceUntilIdle()
        assertEquals(setOf(placeKey), flusher.unsaved.value.values.single().refused)
    }

    @Test
    fun `a refused batch says so for both, a lost one is sent again whole`() = runTest {
        val api = RecordingSettingsApi()
        val flusher = DefaultServerSettingsFlusher(api, this, debounceMs = 200)
        api.batchFailures += offline
        flusher.pickPreset()
        advanceUntilIdle()
        assertEquals(2, api.batches.size)
        assertEquals(api.batches[0], api.batches[1])
        assertTrue(flusher.unsaved.value.isEmpty())

        api.batchFailures += ApiResult.Error(400, "invalid_value", "no")
        flusher.pickPreset()
        advanceUntilIdle()
        assertEquals(3, api.batches.size)
        assertTrue(api.calls.isEmpty())
        assertEquals(setOf(objectKey, placeKey), flusher.unsaved.value.values.single().refused)
    }

    @Test
    fun `nothing of a preset is sent before the server is known, and an older server gets no place`() = runTest {
        for (revision in listOf(39, 40)) {
            val api = RecordingSettingsApi().apply { capabilities = offline }
            val flusher = DefaultServerSettingsFlusher(api, this, debounceMs = 200)
            flusher.pickPreset()
            flusher.flushNow()
            assertTrue(api.calls.isEmpty() && api.batches.isEmpty())

            api.manifestRevision(revision)
            flusher.flushNow()
            advanceUntilIdle()
            if (revision == 40) {
                assertEquals(1, api.batches.size)
                assertTrue(api.calls.isEmpty())
            } else {
                assertTrue(api.batches.isEmpty())
                assertEquals(listOf(objectKey), api.calls.map { it.key })
                flusher.move(30)
                advanceUntilIdle()
                assertEquals(listOf(objectKey), api.calls.map { it.key }, "a revision 39 server refuses the key")
            }
            assertTrue(flusher.pendingFor("p1").isEmpty())
        }
    }

    @Test
    fun `a move and a device preset made offline are sent after a restart, in one piece`() = runTest {
        val offlineApi = RecordingSettingsApi().apply {
            failNextPuts(Int.MAX_VALUE, offline)
            repeat(20) { batchFailures += offline }
        }
        val journal = MemoryJournal()
        val before = signedIn()
        val moved = flusher(offlineApi, journal, { before })
        moved.move(55, before)
        advanceUntilIdle()

        val after = signedIn(profileToken = "new-proof", generation = 9)
        val api = RecordingSettingsApi()
        flusher(api, journal, { after }).flushNow()
        assertEquals("{\"positionY\":55}", api.calls.single().value.toString())
        assertTrue(journal.lists.isEmpty())

        val picked = flusher(offlineApi, journal, { before })
        picked.move(60, before)
        picked.pickPreset(SettingWriteScope.Device, before)
        advanceUntilIdle()
        api.calls.clear()
        flusher(api, journal, { after }).flushNow()
        assertTrue(api.calls.isEmpty(), "the superseded move must not come back: ${api.calls}")
        assertEquals(listOf(objectKey to true, placeKey to false), api.batches.single().map { it.key to (it.value != null) })
        assertTrue(journal.lists.isEmpty())
    }

    @Test
    fun `a clear waits as long as its preset waits for the viewer`() = runTest {
        val api = RecordingSettingsApi().apply { repeat(20) { batchFailures += offline } }
        val owner = signedIn()
        val flusher = flusher(api, MemoryJournal(), { owner })
        flusher.pickPreset(authority = owner)
        advanceUntilIdle()
        val tried = api.batches.size
        api.batchFailures.clear()
        flusher.flushNow()
        assertEquals(tried, api.batches.size)
        assertTrue(api.calls.isEmpty(), "half a choice: ${api.calls}")

        flusher.releaseHeld(settingsOwnerKey("p1", serverUrl, owner), setOf(objectKey), owner)
        flusher.flushNow()
        assertEquals(tried + 1, api.batches.size)
        assertTrue(flusher.pendingFor("p1", owner).isEmpty())
    }

    private val wholeProfile = SettingWriteScope.Profile(clearDevice = false)
    private val moved = "{\"positionY\":70}"
    private val put = RecordingSettingsApi.Call.Kind.PUT
    private val delete = RecordingSettingsApi.Call.Kind.DELETE

    /**
     * A preset for each scope and then a move, all before anything was sent, as the store queues them. [older] is
     * what is still sent for the first preset's scope, [latest] the second preset's.
     */
    private inner class TwoPresets(
        val older: Triple<RecordingSettingsApi.Call.Kind, String, SettingScopeIdentity>?,
        val latest: SettingWriteScope,
        val pick: ServerSettingsFlusher.(AuthScopeSnapshot?) -> Unit,
    ) {
        fun pickThenMove(flusher: ServerSettingsFlusher, authority: AuthScopeSnapshot? = null) {
            flusher.pick(authority)
            flusher.move(70, authority)
        }

        fun failOlder(api: RecordingSettingsApi, count: Int, failure: ApiResult.Error?) {
            if (older?.first == put) api.failNextPuts(count, failure ?: offline)
            if (older?.first == delete) api.failNextDeletes(count, failure ?: offline)
        }
    }

    private val bothOrders = listOf(
        TwoPresets(Triple(put, objectKey, profile), SettingWriteScope.Device) {
            pickPreset(wholeProfile, it)
            pickPreset(SettingWriteScope.Device, it)
        },
        SettingWriteScope.Profile(clearDevice = true).let { clearing ->
            TwoPresets(older = null, latest = clearing) {
                pickPreset(SettingWriteScope.Device, it)
                pickPreset(clearing, it)
            }
        },
        // "This device only" switched off in between.
        TwoPresets(Triple(delete, objectKey, device), wholeProfile) {
            pickPreset(SettingWriteScope.Device, it)
            enqueueDelete("p1", objectKey, serverUrl, it)
            pickPreset(wholeProfile, it)
        },
    )

    private val refusal = ApiResult.Error(400, "invalid_value", "no")

    /** The one batch the latest preset and the move belong in. */
    private fun latestWithMove(scope: SettingWriteScope) = listOfNotNull(
        Triple(objectKey, if (scope == SettingWriteScope.Device) device else profile, preset),
        Triple(objectKey, device, null).takeIf { (scope as? SettingWriteScope.Profile)?.clearDevice == true },
        Triple(placeKey, device, moved),
    )

    private fun List<SettingBatchEntry>.scoped() = map { Triple(it.key, it.scope, it.value?.toString()) }

    @Test
    fun `with a preset waiting for each scope a move goes with the latest, whichever is refused`() = runTest {
        for (order in bothOrders) {
            val api = RecordingSettingsApi()
            val flusher = DefaultServerSettingsFlusher(api, this, debounceMs = 200)
            order.failOlder(api, 1, refusal)
            order.pickThenMove(flusher)
            advanceUntilIdle()
            assertEquals(listOfNotNull(order.older), api.sent())
            assertEquals(listOf(latestWithMove(order.latest)), api.batches.map { it.scoped() }, "the move must outlive the older preset")

            api.calls.clear()
            api.batches.clear()
            api.batchFailures += refusal
            order.pickThenMove(flusher)
            advanceUntilIdle()
            assertEquals(listOfNotNull(order.older), api.sent())
            assertEquals(listOf(latestWithMove(order.latest)), api.batches.map { it.scoped() })
            assertEquals(setOf(objectKey, placeKey), flusher.unsaved.value.values.single().refused)
            assertTrue(flusher.pendingFor("p1").isEmpty())
        }
    }

    @Test
    fun `with a preset waiting for each scope a move stays with the latest through a lost connection`() = runTest {
        for (order in bothOrders) {
            val api = RecordingSettingsApi()
            val flusher = DefaultServerSettingsFlusher(api, this, debounceMs = 200)
            order.failOlder(api, 2, failure = null)
            repeat(2) { api.batchFailures += offline }
            order.pickThenMove(flusher)
            advanceUntilIdle()
            assertEquals(List(3) { listOfNotNull(order.older) }.flatten(), api.sent())
            assertEquals(List(3) { latestWithMove(order.latest) }, api.batches.map { it.scoped() })
            assertTrue(flusher.unsaved.value.isEmpty() && flusher.pendingFor("p1").isEmpty())
        }
    }

    @Test
    fun `with a preset waiting for each scope a server that can't batch gets the move after the latest`() = runTest {
        for (order in bothOrders) {
            val api = RecordingSettingsApi().apply { batchFailures += ApiResult.Error(501, "not_implemented", "") }
            val flusher = DefaultServerSettingsFlusher(api, this, debounceMs = 200)
            order.pickThenMove(flusher)
            advanceUntilIdle()
            val latest = latestWithMove(order.latest).map { (key, scope, value) -> Triple(if (value == null) delete else put, key, scope) }
            val inOrder = listOfNotNull(order.older) + latest
            assertEquals(1, api.batches.size)
            assertEquals(inOrder, api.sent())

            // Refused, the latest keeps the move from being sent; the older one doesn't.
            for (refused in listOfNotNull(order.older, latest.first())) {
                api.calls.clear()
                api.answer = { call -> refusal.takeIf { Triple(call.kind, call.key, call.scope) == refused } }
                order.pickThenMove(flusher)
                advanceUntilIdle()
                assertEquals(if (refused == order.older) inOrder else listOfNotNull(order.older, latest.first()), api.sent())
            }
            assertEquals(1, api.batches.size)
        }
    }

    @Test
    fun `a move read back from the journal goes with the preset it was made after, in any order of entries`() = runTest {
        for (order in bothOrders) {
            for (reversed in listOf(false, true)) {
                val journal = MemoryJournal()
                val owner = signedIn()
                val offlineApi = RecordingSettingsApi().apply {
                    failNextPuts(Int.MAX_VALUE, offline)
                    failNextDeletes(Int.MAX_VALUE, offline)
                    repeat(20) { batchFailures += offline }
                }
                flusher(offlineApi, journal, { owner }).run {
                    order.pickThenMove(this, owner)
                    flushNow()
                }
                // As another profile's turn, or the app closing, leaves it: not held yet.
                val ownerKey = settingsOwnerKey("p1", serverUrl, owner)
                val left = journal.read(ownerKey)
                assertEquals(if (order.older == null) 2 else 3, left.size)
                journal.write(ownerKey, if (reversed) left.reversed() else left)

                val api = RecordingSettingsApi().also { order.failOlder(it, 1, refusal) }
                val after = MemoryJournal().apply { lists += journal.lists }
                flusher(api, after, { owner }).flushNow()
                assertEquals(listOfNotNull(order.older), api.sent())
                assertEquals(listOf(latestWithMove(order.latest)), api.batches.map { it.scoped() })
                assertTrue(after.lists.isEmpty())
            }
        }
    }

    @Test
    fun `a move after a preset that waits for the viewer waits with it, until that is sent or dropped`() = runTest {
        for (released in listOf(true, false)) {
            val api = RecordingSettingsApi().apply { repeat(20) { batchFailures += offline } }
            val owner = signedIn()
            val ownerKey = settingsOwnerKey("p1", serverUrl, owner)
            val flusher = flusher(api, MemoryJournal(), { owner })
            flusher.pickPreset(authority = owner)
            advanceUntilIdle()
            api.batches.clear()
            api.batchFailures.clear()

            flusher.move(70, owner)
            advanceUntilIdle()
            assertTrue(api.batches.isEmpty() && api.calls.isEmpty(), "sent without its preset: ${api.calls}")
            assertEquals(setOf(objectKey, placeKey), flusher.pendingFor("p1", owner))

            if (released) {
                flusher.releaseHeld(ownerKey, setOf(objectKey), owner)
            } else {
                assertTrue(flusher.discardHeld(ownerKey, setOf(objectKey, placeKey), { true }, { assertEquals(setOf(objectKey), it) }))
            }
            flusher.flushNow()
            assertEquals(if (released) listOf(latestWithMove(wholeProfile)) else emptyList(), api.batches.map { it.scoped() })
            assertEquals(if (released) emptyList() else listOf(placeKey to moved), api.calls.map { it.key to it.value.toString() })
            assertTrue(flusher.pendingFor("p1", owner).isEmpty())
        }
    }

    @Test
    fun `a refused device preset keeps the place, whatever becomes of an older profile style that is held`() = runTest {
        for (released in listOf(true, false)) {
            val api = RecordingSettingsApi().apply { failNextPuts(Int.MAX_VALUE, offline) }
            val owner = signedIn()
            val ownerKey = settingsOwnerKey("p1", serverUrl, owner)
            val journal = MemoryJournal()
            val flusher = flusher(api, journal, { owner })
            flusher.enqueue("p1", objectKey, translucentText, serverUrl, owner, wholeProfile)
            advanceUntilIdle()
            assertEquals(setOf(objectKey), flusher.unsaved.value.getValue(ownerKey).held)
            api.failNextPuts(0, offline)
            api.calls.clear()

            api.batchFailures += refusal
            flusher.pickPreset(SettingWriteScope.Device, owner)
            advanceUntilIdle()
            assertEquals(1, api.batches.size)
            assertTrue(placeKey in flusher.unsaved.value.getValue(ownerKey).refused)
            assertEquals(setOf(objectKey), flusher.pendingFor("p1", owner), "nothing may still hide the place")
            assertEquals(listOf(objectKey), journal.read(ownerKey).map { it.key })

            if (released) {
                flusher.releaseHeld(ownerKey, setOf(objectKey), owner)
            } else {
                assertTrue(flusher.discardHeld(ownerKey, setOf(objectKey), { true }, { assertEquals(setOf(objectKey), it) }))
            }
            flusher.flushNow()
            advanceUntilIdle()
            assertEquals(1, api.batches.size)
            assertEquals(if (released) listOf(Triple(put, objectKey, profile)) else emptyList(), api.sent())
            assertTrue(flusher.pendingFor("p1", owner).isEmpty() && journal.lists.isEmpty())
        }
    }

    // What can happen to a preset and the clear of the place, crossed with each other below.
    private enum class Batches { Yes, No, SaysNoWhenAsked }

    private enum class Edit { None, NewerPreset, Move, Reset, Style }

    private enum class EditedAt { BeforeSending, WhileSending }

    private enum class Answer { Accepted, Refused, LostThenAccepted, LostThenRefused, LostForGood, ProfileSwitched, ServerSwitched }

    /** Fails on a snapshot the app must not be closed in: one with half of a choice the server has not taken. */
    private inner class PairJournal(private val api: RecordingSettingsApi, private val batched: Boolean) : SettingsWriteJournal {
        private val lists = mutableMapOf<String, List<JournaledSettingWrite>>()
        val halves = mutableListOf<String>()

        override fun read(owner: String) = lists[owner].orEmpty()

        override fun write(owner: String, writes: List<JournaledSettingWrite>) {
            lists[owner] = writes
            val style = writes.any { it.key == objectKey && it.value != null }
            val place = writes.firstOrNull { it.key == placeKey }
            if (style && place == null && api.landed.none { it.first == placeKey }) halves += "the preset without its clear"
            // Sent one by one, the clear is still owed after a preset that landed.
            val owed = !batched && api.landed.any { it.first == objectKey }
            if (!style && place?.joins != null && place.value == null && !owed) {
                halves += "the clear without its preset"
            }
        }
    }

    /**
     * A style edited while the preset before it is being refused goes on without the clear, which was refused with
     * that preset. The edit has the preset in it, so the place stays over it until the viewer picks a preset again.
     * Keeping the clear would tie it to any style that waits, also one made before the preset.
     */
    private fun styleGoesOnAlone(edit: Edit, at: EditedAt, answer: Answer) =
        edit == Edit.Style && at == EditedAt.WhileSending && answer == Answer.Refused

    /**
     * Every scope, kind of server, edit, moment of the edit, answer and start, one walk each: 1,260, of which 126
     * repeat another, as without an edit its moment changes nothing.
     */
    @Test
    fun `whatever happens to a preset, the app is never closed on half of it`() = runTest {
        val wrong = mutableSetOf<String>()
        var walks = 0
        for (scope in listOf(SettingWriteScope.Device, wholeProfile, SettingWriteScope.Profile(clearDevice = true))) {
            for (batches in Batches.entries) for (edit in Edit.entries) for (at in EditedAt.entries) for (answer in Answer.entries) {
                for (restored in listOf(false, true)) {
                    walks++
                    val halves = walk(scope, batches, edit, at, answer, restored)
                    if (styleGoesOnAlone(edit, at, answer)) {
                        assertEquals(setOf("the preset without its clear"), halves.toSet())
                        continue
                    }
                    halves.mapTo(wrong) { "$it: $scope, batches=$batches, $edit $at, $answer, restored=$restored" }
                }
            }
        }
        assertEquals("", wrong.joinToString("\n"))
        assertEquals(1_260, walks)
    }

    private suspend fun TestScope.walk(
        scope: SettingWriteScope, batches: Batches, edit: Edit, at: EditedAt, answer: Answer, restored: Boolean,
    ): List<String> {
        fun style(size: String) = "{\"fontSize\":\"$size\"}"
        val api = RecordingSettingsApi().apply {
            if (batches == Batches.No) batches(false)
            if (batches == Batches.SaysNoWhenAsked) batchFailures += ApiResult.Error(501, "not_implemented", "")
        }
        val journal = PairJournal(api, batched = batches == Batches.Yes)
        val owner = signedIn()
        var active = owner
        var server = serverUrl
        fun start(running: CoroutineScope) = DefaultServerSettingsFlusher(
            api, running, debounceMs = 200, getServerUrl = { server }, getAuthScope = { active }, journal = journal,
        )
        fun ServerSettingsFlusher.pick(value: String) = enqueue("p1", objectKey, value, serverUrl, owner, scope, clearing = placeKey)

        val flusher = start(this)
        if (restored) {
            val closed = CoroutineScope(coroutineContext + Job())
            start(closed).pick(style("Small"))
            closed.cancel()
            flusher.restore(owner)
        } else {
            flusher.pick(style("Small"))
        }
        fun edit() = when (edit) {
            Edit.None -> Unit
            Edit.NewerPreset -> flusher.pick(style("Large"))
            Edit.Move -> flusher.move(70, owner)
            Edit.Reset -> flusher.enqueueDelete("p1", placeKey, serverUrl, owner)
            Edit.Style -> flusher.enqueue("p1", objectKey, style("Medium"), serverUrl, owner, scope)
        }
        if (at == EditedAt.BeforeSending) edit()

        // The first request that carries the preset gets [answer]; the 501 is not one.
        var asked = 0
        api.answerStyle = {
            asked++
            if (asked == 1 && at == EditedAt.WhileSending) edit()
            when (answer) {
                Answer.Accepted -> null
                Answer.Refused -> refusal.takeIf { asked == 1 }
                Answer.LostThenAccepted -> offline.takeIf { asked == 1 }
                Answer.LostThenRefused -> if (asked == 1) offline else refusal.takeIf { asked == 2 }
                Answer.LostForGood -> offline
                Answer.ProfileSwitched -> ApiResult.Error(409, "identity_changed", "").takeIf { asked == 1 }?.also { active = signedIn("p2") }
                Answer.ServerSwitched -> offline.takeIf { asked == 1 }?.also { server = otherServerUrl }
            }
        }
        flusher.flushNow()
        advanceUntilIdle()
        active = owner
        server = serverUrl
        flusher.flushNow()
        advanceUntilIdle()
        assertTrue(asked > 0)
        return journal.halves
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

    fun manifestRevision(revision: Int) {
        capabilities = capabilitiesAt(revision)
    }

    override suspend fun getContractCapabilities(): ApiResult<SettingsContractCapabilities> = capabilities

    /**
     * Runs while a call is "in flight", before its result is returned — the
     * hook for simulating the user editing the same setting during a flush.
     */
    var onPut: ((Call) -> Unit)? = null
    var onDelete: ((Call) -> Unit)? = null

    /** The answer to one write, for a test that refuses some and not others. Null: as usual. */
    var answer: ((Call) -> ApiResult.Error?)? = null

    /** The answer to any request that saves a subtitle style. Null: it lands. */
    var answerStyle: (() -> ApiResult<Nothing>?)? = null

    /** Each key and value that was saved, null for a clear. */
    val landed = mutableListOf<Pair<String, String?>>()

    private var putFailuresRemaining = 0
    private var putFailure: ApiResult<StoredSettingValue>? = null
    private var deleteFailuresRemaining = 0
    private var deleteFailure: ApiResult<Unit>? = null

    private fun capabilitiesAt(revision: Int): ApiResult<SettingsContractCapabilities> =
        ApiResult.Success(
            SettingsContractCapabilities(
                apiVersion = 1, manifestRevision = revision, supportsBatchedEffective = true, supportsBatchedWrites = true,
            ),
        )

    fun batches(supported: Boolean) {
        capabilities = ApiResult.Success((capabilitiesAt(SettingKeys.REVISION) as ApiResult.Success).data.copy(supportsBatchedWrites = supported))
    }

    val batches = mutableListOf<List<SettingBatchEntry>>()
    val batchFailures = ArrayDeque<ApiResult<Unit>>()
    var onBatch: (() -> Unit)? = null

    override suspend fun putValues(
        entries: List<SettingBatchEntry>,
        profileId: String?,
        authority: org.siloserver.silo.network.AuthScopeSnapshot?,
    ): ApiResult<Unit> {
        batches += entries
        onBatch?.invoke()
        val style = entries.firstOrNull { it.key == SettingKeys.PLAYBACK_SUBTITLE_APPEARANCE && it.value != null }
        (batchFailures.removeFirstOrNull() ?: style?.let { answerStyle?.invoke() })?.let { return it }
        landed += entries.map { it.key to it.value?.toString() }
        return ApiResult.Success(Unit)
    }

    fun failNextPuts(count: Int, failure: ApiResult<StoredSettingValue>) {
        putFailuresRemaining = count
        putFailure = failure
    }

    fun failNextDeletes(count: Int, failure: ApiResult<Unit>) {
        deleteFailuresRemaining = count
        deleteFailure = failure
    }

    /** The answer to the next change of the subtitle place, a value or a clear. */
    var placeFailure: ApiResult.Error? = null

    private fun placeFailureFor(key: String) = placeFailure?.takeIf { key == SettingKeys.PLAYER_SUBTITLE_PLACE }?.also { placeFailure = null }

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
        (answer?.invoke(call) ?: placeFailureFor(key))?.let { return it }
        if (putFailuresRemaining > 0) {
            putFailuresRemaining--
            return putFailure ?: ApiResult.Error(500, "internal", "boom")
        }
        if (key == SettingKeys.PLAYBACK_SUBTITLE_APPEARANCE) answerStyle?.invoke()?.let { return it }
        landed += key to value.toString()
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
        (answer?.invoke(call) ?: placeFailureFor(key))?.let { return it }
        if (deleteFailuresRemaining > 0) {
            deleteFailuresRemaining--
            return deleteFailure ?: ApiResult.Error(500, "internal", "boom")
        }
        landed += key to null
        return ApiResult.Success(Unit)
    }
}
