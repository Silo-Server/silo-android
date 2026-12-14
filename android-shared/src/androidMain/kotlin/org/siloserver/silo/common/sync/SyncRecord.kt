package org.siloserver.silo.common.sync

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.util.zip.Deflater
import java.util.zip.Inflater
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.long

internal fun JsonElement.canonical(): String = when (this) {
    is JsonObject -> keys.sortedWith { a, b ->
        var i = 0
        while (i < minOf(a.length, b.length) && a.codePointAt(i) == b.codePointAt(i)) {
            i += Character.charCount(a.codePointAt(i))
        }
        if (i == minOf(a.length, b.length)) a.length.compareTo(b.length) else a.codePointAt(i).compareTo(b.codePointAt(i))
    }.joinToString(",", "{", "}") { JsonPrimitive(it).toString() + ":" + getValue(it).canonical() }
    is JsonArray -> joinToString(",", "[", "]") { it.canonical() }
    is JsonPrimitive -> if (isString || this === JsonNull || booleanOrNull != null) toString()
        else whole().toString()
}

class SyncListFull internal constructor() : IllegalArgumentException()

/** SL02 pads after compression. Cap every intermediate buffer, including inflated output. */
internal object SyncRecord {
    private const val SIZE = 131_072
    private const val MAGIC = 0x534c3032
    private const val LIMIT = 1_048_576
    private const val NORMAL = 917_504
    private const val PAYLOAD = SIZE - 28 - 16
    private const val QUOTE = 34.toByte()
    private const val ESCAPE = (-1).toByte()

    fun pack(json: ByteArray): ByteArray {
        val ids = mutableMapOf<String, Int>()
        val out = ByteArrayOutputStream()
        var pos = 0
        while (pos < json.size) {
            if (json[pos] == QUOTE && pos + 23 < json.size && json[pos + 23] == QUOTE) {
                val text = json.decodeToString(pos + 1, pos + 23)
                val bytes = try { text.raw(16) } catch (_: IllegalArgumentException) { null }
                if (bytes != null) {
                    out.write(255)
                    val index = ids[text]
                    if (index == null) {
                        ids[text] = ids.size
                        out.write(255)
                        out.write(255)
                        out.write(bytes)
                    } else {
                        out.write(index ushr 8)
                        out.write(index)
                    }
                    pos += 24
                    continue
                }
            }
            if (json[pos] == ESCAPE) {
                out.write(255)
                out.write(255)
                out.write(254)
            } else {
                out.write(json[pos].toInt())
            }
            pos++
        }
        return out.toByteArray()
    }

    fun unpack(input: ByteArray, length: Int): ByteArray {
        require(length in 1..LIMIT)
        val out = ByteBuffer.allocate(length)
        val ids = mutableListOf<ByteArray>()
        val buf = ByteBuffer.wrap(input)
        while (buf.hasRemaining()) {
            val b = buf.get()
            if (b != ESCAPE) {
                out.put(b)
                continue
            }
            when (val index = buf.short.toInt() and 0xffff) {
                0xfffe -> out.put(ESCAPE)
                0xffff -> {
                    val id = ByteArray(16).also { buf.get(it) }.b64().encodeToByteArray()
                    ids.add(id)
                    out.put(QUOTE).put(id).put(QUOTE)
                }
                else -> {
                    require(index < ids.size)
                    out.put(QUOTE).put(ids[index]).put(QUOTE)
                }
            }
        }
        require(!out.hasRemaining())
        return out.array()
    }

    fun seal(doc: JsonObject, key: ByteArray, record: ByteArray, epoch: Long, revoking: Boolean = false): String {
        val plain = padded(doc, revoking)
        if (!revoking) {
            val now = stamp()
            // All personal devices can see the same person keys. Generate the
            // replacement set once, then project each device's distinct history.
            var rotated: JsonElement? = null
            for (device in doc.rows("devices")) {
                if (!device.requiresRotation()) continue
                val after = doc.withoutDevice(device.str("id"), now, rotated)
                rotated = after["servers"]
                padded(after.bump(), true)
            }
        }
        return key.seal(plain, aad("silo-sync-v1.list", record, epoch)).b64()
    }

    private fun padded(doc: JsonObject, revoking: Boolean): ByteArray {
        val max = if (revoking) LIMIT else NORMAL
        val json = doc.canonical().encodeToByteArray(throwOnInvalidSequence = true)
        if (json.size > max) throw SyncListFull()
        val packed = pack(json)
        if (packed.size > max) throw SyncListFull()
        val buf = ByteArray(SIZE - 28)
        val deflater = Deflater(Deflater.DEFAULT_COMPRESSION, true)
        try {
            deflater.setInput(packed)
            deflater.finish()
            val length = deflater.deflate(buf, 16, PAYLOAD)
            if (!deflater.finished() || (!revoking && length > 114_644)) throw SyncListFull()
            ByteBuffer.wrap(buf).putInt(MAGIC).putInt(length).putInt(packed.size).putInt(json.size)
        } finally {
            deflater.end()
        }
        return buf
    }

    fun open(sealed: String, key: ByteArray, record: ByteArray, epoch: Long): JsonObject {
        val data = sealed.raw(if (sealed.length == 87_382) 65_536 else SIZE)
        val plain = key.open(data, aad("silo-sync-v1.list", record, epoch))
        return readListBytes(unpad(plain)).validateList()
    }

    fun unpad(plain: ByteArray): ByteArray {
        val buf = ByteBuffer.wrap(plain)
        if (plain.size == 65_508) {
            val length = buf.int
            require(length in 1..65_504 && (4 + length..<plain.size).all { plain[it] == 0.toByte() })
            return plain.copyOfRange(4, length + 4)
        }
        require(plain.size == SIZE - 28 && buf.int == MAGIC)
        val compressed = buf.int
        val packed = buf.int
        val json = buf.int
        require(compressed in 1..PAYLOAD && packed in 1..LIMIT && json in 1..LIMIT)
        require((16 + compressed..<plain.size).all { plain[it] == 0.toByte() })
        val inflater = Inflater(true)
        try {
            inflater.setInput(plain, 16, compressed)
            val bytes = ByteArray(packed + 1)
            require(inflater.inflate(bytes) == packed && inflater.finished() && inflater.remaining == 0)
            return unpack(bytes.copyOf(packed), json)
        } finally {
            inflater.end()
        }
    }
}
