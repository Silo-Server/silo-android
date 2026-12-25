package org.siloserver.silo.common.player.subtitle

import android.util.Base64
import android.util.Base64InputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream

/**
 * Reads the server's font bundle, `{"items":[{"name":"…","data":"<base64>"}]}`,
 * handing over each font as it arrives.
 *
 * It decodes the base64 while streaming. A JSON parser would first build each
 * font as a string, and a large CJK font would then need more heap than a
 * small TV box has free while it plays.
 */
internal class SubtitleFontBundleReader(private val input: InputStream) {
    private val buffer = ByteArray(BUFFER_BYTES)
    private var position = 0
    private var limit = 0
    private var total = 0L

    fun read(onFont: (name: String, data: ByteArray) -> Unit) = forEachMember { key ->
        if (key == "items") forEachElement { readFont(onFont) } else skipValue()
    }

    private fun readFont(onFont: (name: String, data: ByteArray) -> Unit) {
        var name: String? = null
        var data: ByteArray? = null
        forEachMember { key ->
            when {
                key == "name" && nextToken() == '"' -> name = readString()
                key == "data" && nextToken() == '"' -> data = readBase64()
                else -> skipValue()
            }
        }
        onFont(name ?: return, data ?: return)
    }

    private fun forEachMember(onMember: (key: String) -> Unit) = forEachIn('{', '}') {
        val key = readString()
        expect(':')
        onMember(key)
    }

    private fun forEachElement(onElement: () -> Unit) = forEachIn('[', ']', onElement)

    private fun forEachIn(open: Char, close: Char, onEntry: () -> Unit) {
        expect(open)
        if (nextToken() != close) {
            onEntry()
            while (nextToken() == ',') {
                expect(',')
                onEntry()
            }
        }
        expect(close)
    }

    private fun skipValue() {
        when (nextToken()) {
            '"' -> skipString()
            '{' -> forEachMember { skipValue() }
            '[' -> forEachElement { skipValue() }
            else -> while (peek() !in ",]} \t\r\n") advance()
        }
    }

    private fun skipString() {
        expect('"')
        while (true) {
            when (advance()) {
                '"' -> return
                '\\' -> advance()
            }
        }
    }

    private fun readString(): String {
        expect('"')
        val bytes = ByteArrayOutputStream()
        while (true) {
            when (val char = advance()) {
                '"' -> return bytes.toString("UTF-8")
                '\\' -> bytes.write(readEscape().toString().toByteArray())
                else -> bytes.write(char.code)
            }
            if (bytes.size() > MAX_NAME_BYTES) throw IOException("Font bundle name is too long")
        }
    }

    private fun readEscape(): Char = when (val escape = advance()) {
        'b' -> '\b'
        'f' -> '\u000C'
        'n' -> '\n'
        'r' -> '\r'
        't' -> '\t'
        'u' -> String(CharArray(4) { advance() }).toIntOrNull(16)?.toChar() ?: throw malformed()
        else -> escape
    }

    /** The decoded string, or null when it is larger than libass takes. */
    private fun readBase64(): ByteArray? {
        expect('"')
        // Also skips the backslash of a "/" that JSON wrote as "\/".
        val decoded = Base64InputStream(StringContent(), Base64.DEFAULT)
        val chunks = ArrayList<ByteArray>()
        var size = 0
        do {
            val chunk = ByteArray(CHUNK_BYTES)
            val used = decoded.fill(chunk)
            if (size <= MAX_FONT_BYTES) chunks += chunk
            size += used
        } while (used == chunk.size)
        expect('"')
        if (size > MAX_FONT_BYTES) return null
        val font = ByteArray(size)
        chunks.forEachIndexed { index, chunk ->
            val start = index * CHUNK_BYTES
            chunk.copyInto(font, start, 0, minOf(CHUNK_BYTES, size - start))
        }
        return font
    }

    /** Reads until [target] is full or nothing is left, and returns how much it read. */
    private fun InputStream.fill(target: ByteArray): Int {
        var used = 0
        while (used < target.size) {
            val count = read(target, used, target.size - used)
            if (count < 0) break
            used += count
        }
        return used
    }

    /** What is left of the string being read, up to its closing quote. */
    private inner class StringContent : InputStream() {
        override fun read(): Int = if (peek() == '"') -1 else advance().code

        /**
         * Fills [target] unless the string ends: a Base64InputStream takes a
         * piece too short to decode for the end. Copies whole runs, because a
         * bundle is tens of megabytes.
         */
        override fun read(target: ByteArray, offset: Int, length: Int): Int {
            var used = 0
            while (used < length && peek() != '"') {
                val last = minOf(limit, position + length - used)
                var end = position
                while (end < last && buffer[end] != QUOTE) end++
                buffer.copyInto(target, offset + used, position, end)
                used += end - position
                position = end
            }
            return if (used == 0) -1 else used
        }
    }

    private fun expect(char: Char) {
        if (nextToken() != char) throw malformed()
        advance()
    }

    /** The next character that isn't white space, left unread. */
    private fun nextToken(): Char {
        while (peek() in " \t\r\n") advance()
        return peek()
    }

    private fun peek(): Char {
        if (position == limit) {
            limit = input.read(buffer)
            position = 0
            if (limit <= 0) {
                limit = 0
                throw EOFException("Font bundle ended early")
            }
            total += limit
            if (total > MAX_BUNDLE_BYTES) throw IOException("Font bundle is too large")
        }
        return (buffer[position].toInt() and 0xFF).toChar()
    }

    private fun advance(): Char = peek().also { position++ }

    private fun malformed() = IOException("Malformed font bundle")

    private companion object {
        const val BUFFER_BYTES = 32 * 1024
        const val CHUNK_BYTES = 256 * 1024
        const val MAX_NAME_BYTES = 4 * 1024
        const val QUOTE = '"'.code.toByte()

        /** The largest single font [org.siloserver.silo.libass.LibassBridge] accepts. */
        const val MAX_FONT_BYTES = 16 * 1024 * 1024

        /** The server's 32 MiB of fonts as base64, with room for their names. */
        const val MAX_BUNDLE_BYTES = 48L * 1024 * 1024
    }
}
