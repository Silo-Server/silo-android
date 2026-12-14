package org.siloserver.silo.common.sync

import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import org.siloserver.silo.common.pairing.PairingTransport
import org.siloserver.silo.pairing.PairingMessage

/** Discovery uses the v1 transport. Its opening hello counts as the receiver's first frame. */
internal class SyncLanFound(
    private val transport: PairingTransport,
    private val receiver: Boolean,
    private val next: suspend () -> PairingMessage,
) : SyncChannel {
    @Volatile private var sent = if (receiver) 1L else 0L
    @Volatile private var received = if (receiver) 0L else 1L
    private var acknowledged = 0L

    override suspend fun send(type: String, fields: JsonObject) {
        transport.send(PairingMessage.Found(fields.set("type", type).set("v", 2).set("seq", ++sent).set("ack", received)))
    }

    override suspend fun receive(): JsonObject = withTimeout(180_000) {
        var accepted: JsonObject? = null
        while (accepted == null) {
            val frame = (next() as PairingMessage.Found).fields
            val seq = frame.number("seq")
            if (seq <= received) continue
            val ack = frame.number("ack")
            require(seq == received + 1 && frame.number("v") == 2L && ack in acknowledged..sent)
            val type = frame.str("type")
            if (receiver && received == 0L) {
                require(type == "select" && frame.str("route") == "found" && frame.number("version") == 2L)
            } else {
                require(type != "select" && type != "cancel")
            }
            if (type == "done") require(ack == sent)
            acknowledged = ack
            received = seq
            accepted = frame
        }
        accepted
    }

    override suspend fun finish() {
        require(!receiver)
        send("done")
        require(receive().str("type") == "done")
    }
}
