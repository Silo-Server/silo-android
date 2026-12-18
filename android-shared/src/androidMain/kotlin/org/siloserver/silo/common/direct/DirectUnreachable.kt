package org.siloserver.silo.common.direct

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * Debug builds only ([SiloDirectCoordinator.unreachable]); called from
 * `BuildConfig.DEBUG` branches alone, so R8 drops this file from release builds.
 *
 * A well-formed node key that no host has: with it in place of the API host's,
 * the device still enrolls and its engine runs and looks, but the path the app
 * asks for never confirms.
 *
 * This is not a cut network. The engine still learns the real host as its peer
 * and may hold a path to it; only the lookup by this key finds none, and the
 * bundle notes no network fact (`udp_blocked`). A run with the switch shows
 * what the app does with no direct path. It says nothing about how the engine
 * behaves on a network that drops its packets.
 */
internal const val UNREACHABLE_NODE_KEY = "nodekey:eae9adce7268c8f89ceda311707cc59a2fe6bee59bac6ee51bffddead712ee1b"

/**
 * [document] with the node key of its `api` host replaced by
 * [UNREACHABLE_NODE_KEY], every other field as it was and in its place. A
 * document that does not offer Direct, cannot be read or lists no `api` host
 * with a node key in text comes back unchanged, as the same string.
 */
internal fun unreachableCapability(document: String): String {
    // Also refuses a document that is not a JSON object, so the cast below holds.
    if (capabilityRefusal(document) != null) return document
    val head = Json.parseToJsonElement(document) as JsonObject
    val hosts = head["hosts"] as? JsonArray ?: return document
    if (hosts.none(::isKeyedApiHost)) return document
    val rewritten = hosts.map { host ->
        if (isKeyedApiHost(host)) JsonObject((host as JsonObject) + ("node_key" to JsonPrimitive(UNREACHABLE_NODE_KEY))) else host
    }
    return Json.encodeToString(JsonObject.serializer(), JsonObject(head + ("hosts" to JsonArray(rewritten))))
}

// A key that is not text (null, a number) is one the bundle turns down: such a document stays as it came.
private fun isKeyedApiHost(host: JsonElement): Boolean =
    host is JsonObject && (host["host_id"] as? JsonPrimitive)?.content == API_HOST_ID &&
        (host["node_key"] as? JsonPrimitive)?.isString == true

/** The `host_id` of the API host, the one the bundle connects to. */
private const val API_HOST_ID = "api"
