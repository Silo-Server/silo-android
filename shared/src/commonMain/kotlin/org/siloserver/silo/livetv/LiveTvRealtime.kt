package org.siloserver.silo.livetv

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import org.siloserver.silo.model.notifications.WsFrameEnvelope
import org.siloserver.silo.network.SiloJson

const val TV_EVENTS_CHANNEL = "tv"

/**
 * Decodes one raw frame of the events socket into a [TvFrame], or null for a
 * frame Live TV does not act on (hello, subscribed, another channel, an event
 * name it does not know, malformed JSON). Never throws.
 */
fun decodeTvFrame(raw: String): TvFrame? {
    val envelope = try {
        SiloJson.decodeFromString(WsFrameEnvelope.serializer(), raw)
    } catch (_: Exception) {
        return null
    }
    if (envelope.channel != TV_EVENTS_CHANNEL) return null
    fun text(name: String) = ((envelope.data as? JsonObject)?.get(name) as? JsonPrimitive)
        ?.takeIf { it.isString }?.contentOrNull
    // The body is null when the server could not read the profile's revision.
    val revision = text("lineup_revision")
    return when (envelope.type) {
        "snapshot" -> TvFrame(TvFrame.Kind.Snapshot, null, revision)
        "event" -> when (envelope.event) {
            TvFrame.GUIDE_CHANGED, TvFrame.COLLECTIONS_CHANGED -> TvFrame(TvFrame.Kind.Event, envelope.event, revision)
            TvFrame.SESSION_ENDED -> text("session_id")?.let { TvFrame(TvFrame.Kind.Event, envelope.event, null, sessionId = it) }
            else -> null
        }
        else -> null
    }
}
