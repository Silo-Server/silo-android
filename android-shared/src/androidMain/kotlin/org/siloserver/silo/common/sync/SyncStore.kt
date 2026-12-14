package org.siloserver.silo.common.sync

import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** A removal acquired from another copy must never be published under the old list key. */
internal fun JsonObject.requiresRekeySince(remote: JsonObject): Boolean {
    val removed = value("removed")
    val prior = remote.value("removed")
    return removed.rows("openers").any { prior.member("openers", it.str("id")) == null } ||
        removed.rows("devices").any { device ->
            device.requiresRotation() && prior.member("devices", device.str("id"))?.requiresRotation() != true
        }
}

internal fun JsonObject.recoveryId(): String? =
    book().objects("openers").singleOrNull { it.str("type") == "recovery" }?.openerKey()

internal fun JsonObject.reconcileWrites(): JsonObject {
    var next = JsonObject(this - "unavailable")
    val version = number("version")
    if ("pending_delete" in this && version > value("pending_delete").number("version"))
        next = JsonObject(next - "pending_delete").set("review_again", "delete")
    if ("pending_recovery" in this && version > value("pending_recovery").number("version")) {
        val matches = value("pending_recovery").text("id") == recoveryId().orEmpty()
        next = JsonObject(next - "pending_recovery")
        if (!matches) next = next.set("review_again", "recovery")
        else if (recoveryId() != null) next = next.set("recovery_confirmed", "recovery")
    }
    return if (next == this) this else next
}

internal fun JsonObject.deviceHeaders() = mapOf("Sync-Device-Token" to str("token"))
internal fun JsonObject.recordPath() = "${httpsAddress(str("store"))}/v1/records/${str("record").also { it.raw(16) }}"
internal fun JsonObject.book() = value("doc").replay(rows("edits"), str("id"))
internal fun JsonObject.queue(edit: JsonObject): JsonObject {
    if ("record" !in this) return with("doc" to value("doc").replay(listOf(edit), str("id")))
    val result = with("edits" to JsonArray(rows("edits") + edit))
    result.book()
    return result
}

internal fun checkedTag(response: SyncResponse): Long {
    val tag = requireNotNull(response.etag).removePrefix("W/")
    val version = response.body.number("version")
    require(version > 0 && tag == "\"$version\"")
    return version
}

/** The last accepted record and the ordered edits live together. A failed write leaves the edits available for retry. */
internal class SyncStore(
    private val vault: RecordVault,
    private val http: SyncTransport,
    private val name: String,
    store: String? = null,
    private val platform: SyncPlatform? = null,
    private val capture: suspend (JsonObject) -> JsonObject? = { null },
) {
    internal suspend fun retainingAuthority(state: JsonObject) = state.withDepartureAuthority(capture)

    internal suspend fun persistRemoval(staged: JsonObject): JsonObject {
        require("creating" !in staged)
        return retainingAuthority(staged).also(vault::write)
    }

    private val overrideStore = store
    private val store: String get() = overrideStore ?: SyncDefaults.store

    private fun register(state: JsonObject, doc: JsonObject, wrap: JsonObject, token: ByteArray): JsonObject {
        val id = state.str("id")
        val device = (doc.member("devices", id) ?: newDevice(id, name, stamp()))
            .set("token_hash", token.hash().b64()).set("wrap_key", vault.wrapKey(wrap).point.b64())
        return doc.replaceRow("devices", device)
    }

    // Block Store is optional. A missing provider must leave recovery and device pairing available.
    private suspend fun <T> optionalBackup(action: suspend SyncPlatform.() -> T): T? = try {
        platform?.action()
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        null
    }

    suspend fun clearBackup() { optionalBackup { clearBackup() } }

    suspend fun retryBackup(local: JsonObject, item: String? = null): JsonObject {
        if (platform == null || "backup_pending" !in local) return local
        val saved = optionalBackup {
            backup(item ?: vault.unlockAppKey(local.str("app_key")))
            true
        }
        return if (saved == true) JsonObject(local - "backup_pending").also(vault::write) else local
    }

    suspend fun transferredKey(): SyncKit? = optionalBackup {
        transferredItem()?.let(SyncKit::parse)?.takeIf { it.type == "app-key" && it.store == store }
    }

    suspend fun create(local: JsonObject): JsonObject {
        require("record" !in local && "creating" !in local && local.book().number("format") == 1L)
        val options = http.request("$store/v1/records/options", "POST", emptyBody).body
        val record = options.str("record_id")
        val kit = SyncKit.create(store, record, app = true)
        val locked = vault.lockAppKey(kit.item)
        val token = random()
        val wrap = vault.newWrapKey()
        val id = local.str("id")
        val key = random()
        val base = register(local, local.book(), wrap, token)
        val opener = OpenedList(base, key, record.raw(16), 1).opener("app-key", kit.secret(null), id, options.str("challenge"))
        val doc = base.replaceRow("openers", opener.row) { it.openerKey() }.bump()
        val opened = OpenedList(doc, key, record.raw(16), 1)
        val state = local.with("doc" to doc, "wrap" to wrap)
            .set("store", store).set("record", record).set("app_key", locked).set("backup_pending", 1)
            .set("token", token.b64()).set("key", key.b64()).set("epoch", 1).set("version", 0)
        val integrity = platform?.integrityToken(options.str("challenge").raw().hash().b64())
        val body = buildJsonObject {
            if (integrity != null) put("app_check", emptyBody.set("platform", "android").set("token", integrity))
            put("record_id", record)
            put("opener", opener.upload)
            put("sealed_list", opened.seal())
            put("device", opened.device(doc.publicDevice(id)))
        }
        // The server may accept a creation even if this connection dies before its reply.
        vault.write(local.with("creating" to state))
        val created = try {
            val result = http.request("$store/v1/records", "POST", body)
            require(result.status == 201 && result.body.str("record_id") == record && result.body.number("key_epoch") == 1L)
            state.set("version", result.body.number("version").also { require(it > 0) })
        } catch (failure: Exception) {
            return retryBackup(reconcileMutation(local, state, failure), kit.item)
        }
        vault.write(created)
        return retryBackup(created, kit.item)
    }

    /** Read once with the journaled authority. A failed read never justifies replaying the mutation. */
    private suspend fun reconcileMutation(before: JsonObject, intent: JsonObject, failure: Exception): JsonObject {
        if (failure is CancellationException) throw failure
        if (failure is SyncProblem && failure.status in 400..499 && failure.status != 408) {
            vault.write(before)
            if (failure.status == 412 && "record" in before) {
                fetch(before)
                throw SyncReviewChanged()
            }
            throw failure
        }
        val observed = try {
            fetch(intent)
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (read: Exception) {
            if (intent.number("version") == 0L && read is SyncProblem && read.status == 404) vault.write(before)
            throw failure
        }
        if (intent.number("version") == 0L) return observed
        if ("pending_recovery" in intent && "recovery_confirmed" in observed && "pending_recovery" !in observed) return observed
        if ("review_again" in observed) throw SyncReviewChanged()
        throw failure
    }

    suspend fun restore(local: JsonObject, kit: SyncKit, password: String?, selected: Set<SyncAccount>? = null): JsonObject {
        local.checkImport(selected)
        require(kit.store == store)
        val secret = kit.secret(password)
        val revoke = if (kit.type == "app-key") "app-key/" + SyncKey.appKey(secret).kid else null
        return registerOpener(local, revoke, selected) { device ->
            val endpoint = "$store/v1/records/${kit.record}"
            val response = if (kit.type == "recovery") {
                val recovery = secret.derive(kit.record.raw(16), "silo-sync-v1.recovery.token")
                http.request("$endpoint/open-recovery", "POST", buildJsonObject { put("device", device) },
                    mapOf("Sync-Recovery-Token" to recovery.b64()))
            } else {
                val challenge = http.request("$store/v1/open/options", "POST", emptyBody).body.str("challenge")
                val key = SyncKey.appKey(secret)
                http.request("$store/v1/open", "POST", buildJsonObject {
                    put("device", device)
                    put("challenge", challenge)
                    put("proof", buildJsonObject {
                        put("type", "app-key")
                        put("record_id", kit.record)
                        put("kid", key.kid)
                        put("sig", key.sign("silo-sync-v1.open.$challenge.${kit.record}.${device.str("token_hash")}"))
                    })
                })
            }
            checkedTag(response) to OpenedList.open(response.body, kit, secret)
        }
    }

    private suspend fun passkeyRequest() =
        PasskeyRequest(http.request("$store/v1/open/options", "POST", emptyBody).body)

    suspend fun addPasskey(local: JsonObject, provider: SyncPasskeys, name: String) {
        var state = refresh(local)
        val record = state.str("record")
        val result = passkeyRequest().register(provider, record, name)
        repeat(3) {
            val opened = OpenedList(state.book(), state.str("key").raw(32), record.raw(16), state.number("epoch"))
            val opener = opened.opener("passkey", result.secret, null, null, result)
            require(opened.doc.objects("openers").none { it.openerKey() == opener.row.openerKey() })
            val doc = opened.doc.replaceRow("openers", opener.row) { it.openerKey() }.bump()
            val body = buildJsonObject {
                put("sealed_list", OpenedList(doc, opened.listKey, opened.record, opened.epoch).seal())
                put("add_openers", JsonArray(listOf(opener.upload)))
            }
            try {
                vault.write(write(state.with("doc" to doc), body))
                return
            } catch (e: SyncProblem) {
                if (e.status != 412) throw e
                state = refresh(state)
            }
        }
        error("Sync record changed during passkey registration")
    }

    suspend fun restorePasskey(local: JsonObject, provider: SyncPasskeys, selected: Set<SyncAccount>? = null) {
        registerOpener(local, null, selected) { device ->
            val request = passkeyRequest()
            val result = request.open(provider)
            val response = http.request("$store/v1/open", "POST", buildJsonObject {
                put("device", device)
                put("challenge", request.challenge)
                put("proof", result.proof)
            })
            val record = result.proof.str("user_handle")
            checkedTag(response) to OpenedList.open(response.body, record, "passkey", result.id, result.secret)
        }
    }

    private suspend fun registerOpener(
        local: JsonObject,
        revoke: String?,
        selected: Set<SyncAccount>?,
        open: suspend (JsonObject) -> Pair<Long, OpenedList>,
    ): JsonObject {
        local.checkImport(selected)
        val wrap = vault.newWrapKey()
        val token = random()
        val device = emptyBody.set("token_hash", token.hash().b64())
        repeat(3) {
            val (version, opened) = open(device)
            val record = opened.record.b64()
            val keyKit = SyncKit.create(store, record, app = true)
            val item = vault.lockAppKey(keyKit.item)
            val challenge = http.request("$store/v1/open/options", "POST", emptyBody).body.str("challenge")
            val id = random(16).b64()
            val combined = retainingAuthority(local.adopt(emptyBody.set("id", id).with("doc" to opened.doc), selected))
            val rotate = combined.book().requiresRekeySince(opened.doc)
            val candidate = if (rotate) OpenedList(combined.book(), random(), opened.record, opened.epoch + 1) else opened
            val opener = candidate.opener("app-key", keyKit.secret(null), id, challenge)
            val doc = register(combined, combined.book(), wrap, token).replaceRow("openers", opener.row) { it.openerKey() }.bump()
            var state = combined.with("doc" to doc, "wrap" to wrap).set("store", store).set("record", record)
                .set("app_key", item).set("backup_pending", 1).set("token", token.b64()).set("key", opened.listKey.b64())
                .set("epoch", opened.epoch).set("version", version)
            if (rotate) state = state.set("provisional", 1)
            if (revoke != null) state = state.with("retire_openers" to JsonArray(listOf(JsonPrimitive(revoke))))
            vault.write(local.with("creating" to state))
            val registered = try {
                if (rotate) {
                    rotateOnce(state, OpenedList(doc, candidate.listKey, opened.record, candidate.epoch), opener)
                } else {
                    val body = buildJsonObject {
                        put("sealed_list", OpenedList(doc, opened.listKey, opened.record, opened.epoch).seal())
                        put("add_devices", JsonArray(listOf(opened.device(doc.publicDevice(id)))))
                        put("add_openers", JsonArray(listOf(opener.upload)))
                    }
                    write(state, body).also(vault::write)
                }
            } catch (e: SyncProblem) {
                if (e.status != 412) throw e
                vault.write(local)
                return@repeat
            }
            val backedUp = retryBackup(registered, keyKit.item)
            return if (revoke == null && !rotate) backedUp else refresh(backedUp)
        }
        error("Sync record changed during registration")
    }

    private suspend fun write(state: JsonObject, body: JsonObject, rekey: Boolean = false): JsonObject {
        val headers = state.deviceHeaders() + ("If-Match" to "\"${state.number("version")}\"")
        val response = if (rekey) http.request(state.recordPath() + "/rekey", "POST", body, headers)
            else http.request(state.recordPath(), "PUT", body, headers)
        val next = checkedTag(response)
        require(next > state.number("version"))
        val saved = state.set("version", next).with("edits" to noItems)
        if (!rekey) return saved
        require(response.body.number("key_epoch") == state.number("epoch"))
        val skipped = response.body.rows("skipped_openers").map { it.openerKey() }.toSet()
        val keep = saved.book().objects("openers").map { it.openerKey() }.toSet()
        val pending = saved.stringList("retire_openers").filter { it in keep }
        val completed = saved.putField("retire_openers", pending.takeIf { it.isNotEmpty() }?.asStrings())
        return completed.markMissing(skipped)
    }

    private fun JsonObject.markMissing(skipped: Set<String>): JsonObject {
        if (skipped.isEmpty()) return this
        val known = value("doc").objects("openers").map { it.openerKey() }.toSet()
        require(known.containsAll(skipped))
        val pending = stringList("retire_openers") + skipped
        return with("retire_openers" to JsonArray(pending.distinct().map(::JsonPrimitive)), "opener_lost" to JsonPrimitive(true))
    }

    private suspend fun fetch(state: JsonObject): JsonObject {
        val version = state.number("version")
        val headers = state.deviceHeaders() + if (version > 0) mapOf("If-None-Match" to "\"$version\"") else emptyMap()
        val response = try {
            http.request(state.recordPath(), headers = headers)
        } catch (problem: SyncProblem) {
            if (version > 0 && problem.status == 404) vault.write(state.set("unavailable", 1))
            throw problem
        }
        if (response.status == 304) {
            require(version > 0)
            return state.reconcileWrites().also { if (it !== state) vault.write(it) }
        }
        val body = response.body
        require(body.str("record_id") == state.str("record"))
        val nextVersion = checkedTag(response)
        val epoch = body.number("key_epoch")
        require(nextVersion >= version && epoch >= state.number("epoch"))
        val record = state.str("record").raw(16)
        if (version == 0L && "device_wrapped" !in body) throw SyncProblem(404, "registration_absent", null)
        val wrap = state.value("doc").str("wrap_secret").raw(32)
        val wrapKey = vault.wrapKey(state.value("wrap"))
        val key = wrapKey.unwrap(record, epoch, wrap, body.str("device_wrapped").raw(125))
        val doc = SyncRecord.open(body.str("sealed_list"), key, record, epoch)
        require(doc.number("format") == 1L && doc.str("wrap_secret") == wrap.b64())
        require(doc.number("version") >= state.value("doc").number("version"))
        val own = doc.publicDevice(state.str("id"))
        require(own.str("wrap_key") == wrapKey.point.b64() && own.str("token_hash") == state.str("token").raw(32).hash().b64())
        require(doc.value("removed").member("devices", state.str("id")) == null)
        val result = state.with("doc" to doc).set("version", nextVersion).set("epoch", epoch).set("key", key.b64())
        result.book()
        // A rekey may have succeeded while its response was lost.
        val missing = doc.objects("openers").map { it.openerKey() }.toSet() -
            body.objects("openers").map { it.openerKey() }.toSet()
        val next = result.markMissing(missing).departures(state.book()).introductions(state.book()).reconcileWrites()
        return retainingAuthority(next).also(vault::write)
    }

    private suspend fun finishRetiring(local: JsonObject): JsonObject {
        var state = local
        while ("retire_openers" in state) {
            val retire = state.stringList("retire_openers").toSet()
            val doc = state.book()
            val (lost, keep) = doc.objects("openers").partition { it.openerKey() in retire }
            if (lost.isEmpty()) return JsonObject(state - "retire_openers").also(vault::write)
            val removed = lost.fold(doc.value("removed")) { rows, opener ->
                rows.replaceRow("openers", emptyBody.set("id", opener.openerKey()).set("at", stamp()))
            }
            val updated = doc.with("removed" to removed, "openers" to JsonArray(keep)).bump()
            val next = OpenedList(updated, random(), state.str("record").raw(16), state.number("epoch") + 1)
            state = rotateOnce(state, next, null)
        }
        return state
    }

    suspend fun refresh(local: JsonObject): JsonObject {
        var state = local
        if ("creating" in state) {
            try {
                state = retryBackup(fetch(state.value("creating").set("version", 0)))
            } catch (e: SyncProblem) {
                if (e.status != 404) throw e
                state = JsonObject(state - "creating").also(vault::write)
            }
        }
        if ("record" !in state) return finishDeviceRemovals(state)
        repeat(3) {
            state = fetch(state)
            try {
                state = finishDeviceRemovals(finishRetiring(state))
                if ("provisional" in state) {
                    val doc = state.book().bump()
                    val opened = OpenedList(doc, state.str("key").raw(32), state.str("record").raw(16), state.number("epoch"))
                    val body = buildJsonObject {
                        put("sealed_list", opened.seal())
                        put("add_devices", JsonArray(listOf(opened.device(doc.publicDevice(state.str("id"))))))
                    }
                    state = write(JsonObject(state - "provisional").with("doc" to doc), body).also(vault::write)
                }
            } catch (e: SyncProblem) {
                if (e.status != 412) throw e
                state = vault.read()
                return@repeat
            }
            if (state.rows("edits").isEmpty()) return state
            val doc = state.book()
            if (doc == state.value("doc")) return state.with("edits" to noItems).also(vault::write)
            val opened = OpenedList(doc, state.str("key").raw(32), state.str("record").raw(16), state.number("epoch"))
            val removals = state.objects("edits").all { it.str("type") in setOf("leave", "disconnect") }
            val body = buildJsonObject { put("sealed_list", opened.seal(revoking = removals)) }
            try {
                return write(state.with("doc" to doc), body).also(vault::write)
            } catch (e: SyncProblem) {
                if (e.status != 412) throw e
            }
        }
        error("Sync record changed during upload")
    }

    private suspend fun finishDeviceRemovals(local: JsonObject): JsonObject {
        var state = local
        for (job in local.rows("device_removals")) {
            val id = job.str("id")
            require(id != state.str("id"))
            val doc = state.book()
            val device = doc.member("devices", id)
            val next = state.dropRow("device_removals", id)
            if (device == null || device.text("added_at") != job.text("join")) {
                state = next.also(vault::write)
                continue
            }
            val changed = doc.withoutDevice(id, job.str("at"))
            state = if (device.requiresRotation() || doc["openers"] != changed["openers"]) rekey(next, changed)
                else commitList(next.with("edits" to noItems), changed, revoking = true)
        }
        return state
    }

    suspend fun registerTransfer(state: JsonObject, device: JsonObject): JsonObject {
        require(state.rows("edits").isEmpty())
        val doc = state.book().replaceRow("devices", device).bump()
        val opened = OpenedList(doc, state.str("key").raw(32), state.str("record").raw(16), state.number("epoch"))
        val body = buildJsonObject {
            put("sealed_list", opened.seal())
            put("add_devices", JsonArray(listOf(opened.device(device))))
        }
        return write(state.with("doc" to doc), body).also(vault::write)
    }

    suspend fun commitProfiles(local: JsonObject, doc: JsonObject): JsonObject = commitList(local, doc)

    suspend fun commitList(local: JsonObject, doc: JsonObject, revoking: Boolean = false): JsonObject {
        require(local.rows("edits").isEmpty())
        if ("record" in local && doc.requiresRekeySince(local.book())) {
            return rekey(retainingAuthority(local.with("doc" to doc).departures(local.book())), doc)
        }
        val next = retainingAuthority(local.with("doc" to doc.bump()).departures(local.book()))
        if ("record" !in next) return next.also(vault::write)
        val opened = OpenedList(next.book(), next.str("key").raw(32), next.str("record").raw(16), next.number("epoch"))
        val body = buildJsonObject { put("sealed_list", opened.seal(revoking)) }
        return write(next, body).also(vault::write)
    }

    suspend fun recovery(local: JsonObject, kit: SyncKit?, password: String?, expected: String? = local.recoveryId()): JsonObject {
        val state = refresh(local)
        if (state.recoveryId() != expected) throw SyncReviewChanged()
        val old = state.book().objects("openers").singleOrNull { it.str("type") == "recovery" }
        val record = state.str("record").raw(16)
        var doc = state.book()
        val key = if (old == null) state.str("key").raw(32) else random()
        val epoch = state.number("epoch") + if (old == null) 0 else 1
        if (old != null) {
            val removed = doc.value("removed").replaceRow("openers", emptyBody.set("id", old.openerKey()).set("at", stamp()))
            doc = doc.with("removed" to removed, "openers" to JsonArray(doc.objects("openers") - old))
        }
        val new = kit?.let {
            require(it.record == state.str("record") && it.store == state.str("store") && it.type == "recovery")
            OpenedList(doc, key, record, epoch).opener("recovery", it.secret(password), null, null)
        }
        if (new != null) doc = doc.replaceRow("openers", new.row) { it.openerKey() }
        doc = doc.bump()
        val opened = OpenedList(doc, key, record, epoch)
        val intent = emptyBody.set("version", state.number("version")).set("id", new?.row?.openerKey().orEmpty())
        val staged = state.with("pending_recovery" to intent)
        vault.write(staged)
        val changed = try {
            if (old != null) rotateOnce(state, opened, new)
            else {
                val body = buildJsonObject {
                    put("sealed_list", opened.seal())
                    put("add_openers", JsonArray(listOf(requireNotNull(new).upload)))
                }
                write(state.with("doc" to doc), body).also(vault::write)
            }
        } catch (e: SyncListFull) {
            vault.write(state)
            throw e
        } catch (failure: Exception) {
            reconcileMutation(state, staged, failure)
        }
        return if (old == null) changed else finishRetiring(changed)
    }

    suspend fun rekey(state: JsonObject, doc: JsonObject): JsonObject {
        if ("record" !in state) return commitList(state, doc)
        val next = OpenedList(doc.bump(), random(), state.str("record").raw(16), state.number("epoch") + 1)
        return rotate(state, next, null)
    }

    private suspend fun rotate(state: JsonObject, opened: OpenedList, new: NewOpener?): JsonObject =
        finishRetiring(rotateOnce(state, opened, new))

    private suspend fun rotateOnce(state: JsonObject, opened: OpenedList, new: NewOpener?): JsonObject {
        val doc = opened.doc
        val body = buildJsonObject {
            put("sealed_list", opened.seal(revoking = true))
            put("key_epoch", opened.epoch)
            put("openers", JsonArray(doc.objects("openers").map { row ->
                if (row == new?.row) new.upload else buildJsonObject {
                    put("type", row.str("type"))
                    put("id", row.str("id"))
                    put("wrapped", opened.wrap(row.str("public_key").raw(65)))
                }
            }))
            put("devices", JsonArray(doc.objects("devices").filter { "token_hash" in it }.map(opened::device)))
        }
        val next = state.with("doc" to doc).set("epoch", opened.epoch).set("key", opened.listKey.b64())
        return write(next, body, true).also(vault::write)
    }

    /** Explicit local exit, including after a lost delete reply and unavailable record. */
    suspend fun turnOff(local: JsonObject) {
        require("record" in local)
        val pending = local.value("pending_delete")
        val detached = local.detached(keepKeys = pending["keep"] != JsonPrimitive(false), stop = pending["stop"] == JsonPrimitive(true))
        clearBackup()
        vault.write(detached)
    }

    suspend fun delete(
        local: JsonObject, expectedVersion: Long, keepKeys: Boolean = true, stop: Boolean = false,
    ): JsonObject {
        val state = refresh(local)
        if (state.number("version") != expectedVersion) throw SyncReviewChanged()
        val detached = state.detached(keepKeys, stop)
        val headers = state.deviceHeaders() + ("If-Match" to "\"$expectedVersion\"")
        val intent = emptyBody.set("version", expectedVersion).with("stop" to JsonPrimitive(stop), "keep" to JsonPrimitive(keepKeys))
        val staged = state.with("pending_delete" to intent)
        vault.write(staged)
        try {
            require(http.request(state.recordPath(), "DELETE", headers = headers).status == 204)
        } catch (failure: Exception) {
            // Absence and withdrawn access both return 404. Keep the latest reviewed
            // choices for explicit local exit without claiming the record was deleted.
            if (failure is SyncProblem && failure.status == 404) {
                vault.write(staged.set("unavailable", 1))
                throw failure
            }
            return reconcileMutation(state, staged, failure)
        }
        vault.write(detached)
        clearBackup()
        return detached
    }
}
