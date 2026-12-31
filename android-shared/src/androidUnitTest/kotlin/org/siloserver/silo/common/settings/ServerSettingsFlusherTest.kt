package org.siloserver.silo.common.settings

import kotlinx.coroutines.cancelChildren
import org.siloserver.silo.domain.settings.ProfileSettingsQueue
import org.siloserver.silo.model.settings.SettingKeys
import org.siloserver.silo.model.settings.SettingScope
import org.siloserver.silo.model.settings.SettingScopeIdentity
import org.siloserver.silo.model.settings.SettingValueChange
import org.siloserver.silo.model.settings.SettingsContractCapabilities
import org.siloserver.silo.model.settings.StoredSettingValue
import org.siloserver.silo.model.settings.SubtitleAppearance
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.network.AuthScopeSnapshot
import org.siloserver.silo.network.api.SettingsApi
import io.ktor.client.HttpClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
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
        override fun read(owner: String) = lists[owner].orEmpty()
        override fun write(owner: String, writes: List<JournaledSettingWrite>) {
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

    private val mode = SettingKeys.PLAYBACK_SUBTITLE_MODE
    private val alwaysOnInEnglish = linkedMapOf(SettingKeys.PLAYBACK_SUBTITLE_LANGUAGE to "en", mode to "always")

    @Test
    fun `settings saved together go out in one write, also after waiting`() = runTest {
        val api = RecordingSettingsApi().apply {
            batchesWrites()
            batchAnswers += listOf(offline, ApiResult.Success(Unit))
        }
        val journal = MemoryJournal()
        val owner = signedIn()
        var active = owner
        val flusher = flusher(api, journal, { active })

        assertEquals(ProfileSettingsQueue.Save.WAITING, flusher.saveTogether(alwaysOnInEnglish, clearDevice = true, owner))
        assertEquals(alwaysOnInEnglish.toMap(), flusher.unsavedValues(owner, alwaysOnInEnglish.keys))
        // Another profile is used in between, so they come back from the journal.
        active = signedIn(profileId = "p2", generation = 2)
        flusher.flushNow()
        assertEquals(1, api.batches.size)
        active = signedIn(generation = 3)
        flusher.flushNow()

        assertEquals(2, api.batches.size)
        assertEquals(
            listOf(
                SettingValueChange(SettingKeys.PLAYBACK_SUBTITLE_LANGUAGE, SettingScope.PROFILE, JsonPrimitive("en")),
                SettingValueChange(SettingKeys.PLAYBACK_SUBTITLE_LANGUAGE, SettingScope.PROFILE_DEVICE, null),
                SettingValueChange(mode, SettingScope.PROFILE, JsonPrimitive("always")),
                SettingValueChange(mode, SettingScope.PROFILE_DEVICE, null),
            ),
            api.batches.last(),
        )
        assertTrue(api.calls.isEmpty())
        assertTrue(journal.lists.isEmpty())
        coroutineContext.cancelChildren()
    }

    @Test
    fun `settings refused together both go`() = runTest {
        val api = RecordingSettingsApi().apply {
            batchesWrites()
            batchAnswers += ApiResult.Error(400, "invalid_value", "no")
        }
        val owner = signedIn()
        val flusher = flusher(api, MemoryJournal(), { owner })

        assertEquals(ProfileSettingsQueue.Save.REFUSED, flusher.saveTogether(alwaysOnInEnglish, clearDevice = true, owner))
        assertTrue(flusher.unsavedValues(owner, alwaysOnInEnglish.keys).isEmpty())
        assertEquals(setOf(alwaysOnInEnglish.keys), flusher.unsaved.value.values.map { it.refused }.toSet())
        assertTrue(api.calls.isEmpty())
        coroutineContext.cancelChildren()
    }

    @Test
    fun `a newer change replaces only its own part of settings saved together and goes out with the rest`() = runTest {
        val api = RecordingSettingsApi().apply {
            batchesWrites()
            batchAnswers += offline
        }
        val owner = signedIn()
        val flusher = flusher(api, MemoryJournal(), { owner })
        flusher.saveTogether(alwaysOnInEnglish, clearDevice = false, owner)

        assertEquals(ProfileSettingsQueue.Save.SAVED, flusher.save(SettingKeys.PLAYBACK_SUBTITLE_LANGUAGE, "fr", clearDevice = false, owner))

        assertEquals(2, api.batches.size)
        assertEquals(
            mapOf(mode to JsonPrimitive("always"), SettingKeys.PLAYBACK_SUBTITLE_LANGUAGE to JsonPrimitive("fr")),
            api.batches.last().associate { it.key to it.value },
        )
        assertTrue(api.calls.isEmpty())
        coroutineContext.cancelChildren()
    }

    @Test
    fun `clearing the fallback language leaves settings saved together waiting`() = runTest {
        val fallback = SettingKeys.PLAYBACK_SUBTITLE_FALLBACK_LANGUAGE
        for (batches in listOf(true, false)) {
            val api = RecordingSettingsApi().apply {
                manifestRevision(SettingKeys.REVISION)
                if (batches) {
                    batchesWrites()
                    batchAnswers += listOf(offline, offline)
                } else {
                    failNextPuts(2, offline)
                }
            }
            val owner = signedIn()
            val flusher = flusher(api, MemoryJournal(), { owner })
            flusher.saveTogether(alwaysOnInEnglish, clearDevice = false, owner)

            flusher.save(fallback, "", clearDevice = false, owner)
            assertEquals(alwaysOnInEnglish.toMap(), flusher.unsavedValues(owner, alwaysOnInEnglish.keys))
            flusher.flushNow()
            flusher.flushNow()

            assertTrue(flusher.unsaved.value.isEmpty())
            if (batches) {
                assertEquals(
                    alwaysOnInEnglish.mapValues { JsonPrimitive(it.value) },
                    api.batches.last().associate { it.key to it.value },
                )
            } else {
                assertEquals(alwaysOnInEnglish.keys.toList(), api.calls.map { it.key }.filter { it != fallback }.takeLast(2))
            }
        }
        coroutineContext.cancelChildren()
    }

    @Test
    fun `a server without batched writes gets the next setting only once the first is saved`() = runTest {
        val api = RecordingSettingsApi().apply { failNextPuts(1, offline) }
        val owner = signedIn()
        val flusher = flusher(api, MemoryJournal(), { owner })

        assertEquals(ProfileSettingsQueue.Save.WAITING, flusher.saveTogether(alwaysOnInEnglish, clearDevice = false, owner))
        assertEquals(listOf(SettingKeys.PLAYBACK_SUBTITLE_LANGUAGE), api.calls.map { it.key })
        flusher.flushNow()

        assertEquals(listOf(SettingKeys.PLAYBACK_SUBTITLE_LANGUAGE, mode), api.calls.drop(1).map { it.key })
        assertTrue(flusher.unsaved.value.isEmpty())
        coroutineContext.cancelChildren()
    }

    @Test
    fun `without batched writes a newer first setting still goes out before the next`() = runTest {
        val api = RecordingSettingsApi().apply { failNextPuts(1, offline) }
        val owner = signedIn()
        val flusher = flusher(api, MemoryJournal(), { owner })
        flusher.saveTogether(alwaysOnInEnglish, clearDevice = false, owner)

        flusher.save(SettingKeys.PLAYBACK_SUBTITLE_LANGUAGE, "fr", clearDevice = false, owner)

        assertEquals(
            listOf(SettingKeys.PLAYBACK_SUBTITLE_LANGUAGE to JsonPrimitive("fr"), mode to JsonPrimitive("always")),
            api.calls.drop(1).map { it.key to it.value },
        )
        coroutineContext.cancelChildren()
    }

    @Test
    fun `a change made while settings are sent together goes out again with the rest, saved or refused`() = runTest {
        for (answer in listOf(ApiResult.Success(Unit), ApiResult.Error(400, "invalid_value", "no"))) {
            val owner = signedIn()
            lateinit var flusher: DefaultServerSettingsFlusher
            val api = RecordingSettingsApi().apply {
                batchesWrites()
                batchAnswers += listOf(offline, answer)
                onBatch = {
                    if (batches.size == 1) {
                        flusher.enqueue(
                            "p1", SettingKeys.PLAYBACK_SUBTITLE_LANGUAGE, "fr", owner.serverUrl, owner, SettingWriteScope.Profile(clearDevice = false),
                        )
                    }
                }
            }
            flusher = flusher(api, MemoryJournal(), { owner })

            flusher.saveTogether(alwaysOnInEnglish, clearDevice = false, owner)
            flusher.flushNow()

            assertTrue(api.calls.isEmpty())
            assertEquals(
                listOf(SettingKeys.PLAYBACK_SUBTITLE_LANGUAGE to JsonPrimitive("fr"), mode to JsonPrimitive("always")),
                api.batches.last().map { it.key to it.value },
            )
            assertEquals(2, api.batches.size)
            assertTrue(flusher.unsavedValues(owner, alwaysOnInEnglish.keys).isEmpty())
        }
        coroutineContext.cancelChildren()
    }

    @Test
    fun `settings sent again together leave a device value written since alone`() = runTest {
        val owner = signedIn()
        lateinit var flusher: DefaultServerSettingsFlusher
        val language = SettingKeys.PLAYBACK_SUBTITLE_LANGUAGE
        val api = RecordingSettingsApi().apply {
            batchesWrites()
            batchAnswers += listOf(offline, offline)
            onBatch = {
                if (batches.size == 1) {
                    flusher.enqueue("p1", language, "de", owner.serverUrl, owner)
                    flusher.enqueue("p1", language, "fr", owner.serverUrl, owner, SettingWriteScope.Profile(clearDevice = false))
                }
            }
        }
        flusher = flusher(api, MemoryJournal(), { owner })

        flusher.saveTogether(alwaysOnInEnglish, clearDevice = true, owner)
        flusher.flushNow()

        assertEquals(listOf(JsonPrimitive("de")), api.calls.map { it.value })
        assertEquals(3, api.batches.size)
        assertFalse(SettingValueChange(language, SettingScope.PROFILE_DEVICE, null) in api.batches.last())
        assertTrue(SettingValueChange(mode, SettingScope.PROFILE_DEVICE, null) in api.batches.last())
        coroutineContext.cancelChildren()
    }

    @Test
    fun `a profile switch before settings are sent together again keeps them together and the newer device value`() = runTest {
        val owner = signedIn()
        var active = owner
        lateinit var flusher: DefaultServerSettingsFlusher
        val language = SettingKeys.PLAYBACK_SUBTITLE_LANGUAGE
        val api = RecordingSettingsApi().apply {
            batchesWrites()
            batchAnswers += offline
            onBatch = {
                if (batches.size == 1) {
                    flusher.enqueue("p1", language, "de", owner.serverUrl, owner)
                    flusher.enqueue("p1", mode, "off", owner.serverUrl, owner, SettingWriteScope.Profile(clearDevice = false))
                }
            }
            onPut = { active = signedIn("p2", generation = 2) }
        }
        flusher = flusher(api, MemoryJournal(), { active })
        flusher.saveTogether(alwaysOnInEnglish, clearDevice = true, owner)
        assertEquals(1, api.batches.size)

        active = signedIn(generation = 3)
        flusher.flushNow()

        assertEquals(listOf(JsonPrimitive("de")), api.calls.map { it.value })
        assertEquals(2, api.batches.size)
        assertEquals(
            mapOf(language to JsonPrimitive("en"), mode to JsonPrimitive("off")),
            api.batches.last().filter { it.scope == SettingScope.PROFILE }.associate { it.key to it.value },
        )
        assertFalse(SettingValueChange(language, SettingScope.PROFILE_DEVICE, null) in api.batches.last())
        coroutineContext.cancelChildren()
    }

    @Test
    fun `a change and a profile switch while settings are sent together keep them together`() = runTest {
        for (answer in listOf(offline, ApiResult.Error(0, "identity_changed", ""))) for (heldBefore in listOf(false, true)) {
            val owner = signedIn()
            var active = owner
            lateinit var flusher: DefaultServerSettingsFlusher
            val api = RecordingSettingsApi().apply { batchesWrites() }
            flusher = flusher(api, MemoryJournal(), { active })
            if (heldBefore) {
                repeat(20) { api.batchAnswers += offline }
                flusher.saveTogether(alwaysOnInEnglish, clearDevice = false, owner)
                advanceUntilIdle()
                api.batchAnswers.clear()
            }
            api.batchAnswers += answer
            api.onBatch = {
                if (active == owner) {
                    flusher.enqueue(
                        "p1", SettingKeys.PLAYBACK_SUBTITLE_LANGUAGE, "fr", owner.serverUrl, owner, SettingWriteScope.Profile(clearDevice = false),
                    )
                    active = signedIn("p2", generation = 2)
                }
            }
            if (heldBefore) {
                flusher.releaseHeld(settingsOwnerKey("p1", serverUrl, owner), alwaysOnInEnglish.keys, owner)
                flusher.flushNow()
            } else {
                flusher.saveTogether(alwaysOnInEnglish, clearDevice = false, owner)
            }

            active = signedIn(generation = 3)
            flusher.flushNow()

            assertEquals(
                listOf(SettingKeys.PLAYBACK_SUBTITLE_LANGUAGE to JsonPrimitive("fr"), mode to JsonPrimitive("always")),
                api.batches.last().map { it.key to it.value },
            )
            assertTrue(api.calls.isEmpty())
            assertTrue(flusher.unsaved.value.isEmpty())
        }
        coroutineContext.cancelChildren()
    }

    @Test
    fun `a change to one of the settings held together sends both again, also after a profile switch`() = runTest {
        val api = RecordingSettingsApi().apply {
            batchesWrites()
            repeat(20) { batchAnswers += offline }
        }
        val owner = signedIn()
        var active = owner
        val flusher = flusher(api, MemoryJournal(), { active })
        flusher.saveTogether(alwaysOnInEnglish, clearDevice = false, owner)
        advanceUntilIdle()
        assertEquals(alwaysOnInEnglish.keys, flusher.unsaved.value.values.single().held)

        flusher.save(SettingKeys.PLAYBACK_SUBTITLE_LANGUAGE, "fr", clearDevice = false, owner)
        active = signedIn("p2", generation = 2)
        flusher.flushNow()
        api.batchAnswers.clear()
        active = signedIn(generation = 3)
        flusher.flushNow()

        assertEquals(
            listOf(SettingKeys.PLAYBACK_SUBTITLE_LANGUAGE to JsonPrimitive("fr"), mode to JsonPrimitive("always")),
            api.batches.last().map { it.key to it.value },
        )
        assertTrue(api.calls.isEmpty())
        assertTrue(flusher.unsaved.value.isEmpty())
    }

    @Test
    fun `a server whose storage can't batch gets the settings one by one`() = runTest {
        val api = RecordingSettingsApi().apply {
            batchesWrites()
            batchAnswers += ApiResult.Error(501, "capability_unsupported", "no")
        }
        val owner = signedIn()
        val flusher = flusher(api, MemoryJournal(), { owner })

        assertEquals(ProfileSettingsQueue.Save.SAVED, flusher.saveTogether(alwaysOnInEnglish, clearDevice = false, owner))

        assertEquals(1, api.batches.size)
        assertEquals(alwaysOnInEnglish.keys.toList(), api.calls.map { it.key })
        coroutineContext.cancelChildren()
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

    private var putFailuresRemaining = 0
    private var putFailure: ApiResult<StoredSettingValue>? = null
    private var deleteFailuresRemaining = 0
    private var deleteFailure: ApiResult<Unit>? = null

    private fun capabilitiesAt(revision: Int): ApiResult<SettingsContractCapabilities> =
        ApiResult.Success(
            SettingsContractCapabilities(apiVersion = 1, manifestRevision = revision, supportsBatchedEffective = true),
        )

    val batches = mutableListOf<List<SettingValueChange>>()

    /** What the next batched writes answer; saved once these run out. */
    val batchAnswers = ArrayDeque<ApiResult<Unit>>()

    /** Runs while a batched write is on its way. */
    var onBatch: () -> Unit = {}

    fun batchesWrites() {
        capabilities = ApiResult.Success(
            SettingsContractCapabilities(apiVersion = 1, manifestRevision = SettingKeys.REVISION, supportsBatchedWrites = true),
        )
    }

    override suspend fun putValues(
        changes: List<SettingValueChange>,
        profileId: String?,
        authority: AuthScopeSnapshot?,
    ): ApiResult<Unit> {
        batches += changes
        onBatch()
        return batchAnswers.removeFirstOrNull() ?: ApiResult.Success(Unit)
    }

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
