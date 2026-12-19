package org.siloserver.silo.common.onboarding

import java.net.URI
import java.net.URLDecoder
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

/**
 * What a scanned or pasted setup code says: the server to connect to and,
 * from a server's scan code, the one-time app code that came with it.
 *
 * [appCode] is never logged, saved or put in a route. Nothing redeems it yet:
 * the app opens sign-in with the server filled in.
 */
data class SetupInput(
    val serverAddress: String,
    val appCode: String? = null,
) {
    override fun toString(): String = "SetupInput(serverAddress=$serverAddress, appCode=${if (appCode == null) "null" else "…"})"
}

/**
 * Reads text from the connect screen's scanner or the clipboard:
 *  - a server's scan code, `SILOSCANA <app code> <server address>`
 *    (silo-server `web/src/lib/scanCode.ts`), read exactly as written;
 *  - a setup link, `silo://connect?server=<address>` or
 *    `https://<host>/setup?server=<address>`;
 *  - a server address itself, `http(s)://host[:port][/path]`.
 *
 * Anything else, including a URL with user info, a query or a fragment where
 * an address is expected, is null.
 */
fun setupInputOrNull(text: String?): SetupInput? {
    if (text.isNullOrEmpty()) return null
    if (text.startsWith(ScanCode.PREFIX)) return ScanCode.parse(text)
    val trimmed = text.trim()
    if (trimmed.isEmpty() || trimmed.any { it.isWhitespace() }) return null
    setupLinkAddressOrNull(trimmed)?.let { return SetupInput(it) }
    return serverAddressOrNull(trimmed)?.let(::SetupInput)
}

/**
 * The server a setup link names: `silo://connect?server=` or an http(s)
 * `/setup?server=` link on any host (a Silo-owned link host, or a server's
 * own setup page). Null for anything else.
 */
fun setupLinkAddressOrNull(link: String?): String? {
    val uri = link?.takeIf { it.isNotBlank() }?.let { runCatching { URI(it.trim()) }.getOrNull() } ?: return null
    val isSetupLink = when (uri.scheme?.lowercase()) {
        "silo" -> uri.host.equals("connect", ignoreCase = true) && uri.path.isNullOrEmpty()
        "http", "https" -> uri.host != null && uri.path.orEmpty().trimEnd('/').equals("/setup", ignoreCase = true)
        else -> false
    }
    if (!isSetupLink) return null
    val server = queryParameter(uri.rawQuery, "server") ?: return null
    return serverAddressOrNull(server)
}

/**
 * [text] as a server address: http or https, a host, an optional port and
 * path, and no user info, query or fragment. The scheme and host are
 * lower-cased, a default port and a trailing slash dropped.
 */
fun serverAddressOrNull(text: String?): String? {
    val raw = text?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    val uri = runCatching { URI(raw) }.getOrNull() ?: return null
    val scheme = uri.scheme?.lowercase()?.takeIf { it == "http" || it == "https" } ?: return null
    if (uri.rawUserInfo != null || uri.rawQuery != null || uri.rawFragment != null) return null
    // URI leaves host null for anything it can't read as a server-based authority.
    val host = uri.host?.lowercase()?.takeIf { it.isNotBlank() && !it.endsWith(".") } ?: return null
    val port = uri.port
    if (port != -1 && port !in 1..65535) return null
    val defaultPort = if (scheme == "https") 443 else 80
    val portPart = if (port == -1 || port == defaultPort) "" else ":$port"
    val path = uri.rawPath.orEmpty().trimEnd('/')
    if (path.split('/').any { it == "." || it == ".." }) return null
    return "$scheme://$host$portPart$path"
}

/**
 * The server a Google Play install referrer hands over, read once on first
 * launch. A Silo setup referrer is the url-encoded query
 * `v=1&server=<address>&code=<one-time code>` (silo-server setup codes; keys
 * in any order). Without `v=1` it isn't Silo's: Play's default
 * `utm_source=google-play&utm_medium=organic`, or a campaign's. A private
 * server's referrer carries nothing, and the person reopens the setup link
 * after installing. The code is not read: nothing on this build redeems it.
 */
fun setupReferrerAddressOrNull(referrer: String?): String? {
    if (referrer.isNullOrBlank() || referrer.length > MAX_REFERRER_LENGTH) return null
    if (queryParameter(referrer, "v") != "1") return null
    return serverAddressOrNull(queryParameter(referrer, "server"))
}

/** Play allows longer referrers; Silo's stays under 1 KB. */
private const val MAX_REFERRER_LENGTH = 2048

private fun queryParameter(rawQuery: String?, name: String): String? =
    rawQuery.orEmpty().split('&').firstNotNullOfOrNull { pair ->
        val idx = pair.indexOf('=')
        if (idx <= 0) return@firstNotNullOfOrNull null
        runCatching {
            val key = URLDecoder.decode(pair.substring(0, idx), Charsets.UTF_8.name())
            if (key != name) null else URLDecoder.decode(pair.substring(idx + 1), Charsets.UTF_8.name())
        }.getOrNull()?.takeIf { it.isNotBlank() }
    }

/**
 * The scan code a server's web app draws for the Silo app's scanner
 * (silo-server `web/src/lib/scanCode.ts`):
 *
 *     SILOSCANA <app code: 64 letters> <server address: two letters a byte>
 *
 * Each byte is two letters from A to P, the high half first. The reader is as
 * strict as the writer: one spelling of the text and of the address, nothing
 * before or after it. The format's test vectors are checked in
 * `SetupCodeTest`.
 */
internal object ScanCode {
    const val PREFIX = "SILOSCANA "
    private const val CODE_LETTERS = 64
    private const val MAX_ADDRESS_BYTES = 128

    fun parse(text: String): SetupInput? {
        if (!text.startsWith(PREFIX)) return null
        val parts = text.substring(PREFIX.length).split(' ')
        if (parts.size != 2) return null
        val (codeLetters, addressLetters) = parts
        if (codeLetters.length != CODE_LETTERS) return null
        val codeBytes = bytesOf(codeLetters) ?: return null
        if (addressLetters.isEmpty() || addressLetters.length > MAX_ADDRESS_BYTES * 2) return null
        val addressBytes = bytesOf(addressLetters) ?: return null
        val address = strictUtf8(addressBytes) ?: return null
        if (!isServerAddress(address)) return null
        return SetupInput(serverAddress = address, appCode = base64Url(codeBytes))
    }

    /** Letters A–P, two a byte; null for anything else or an odd count. */
    private fun bytesOf(letters: String): ByteArray? {
        if (letters.length % 2 != 0) return null
        val out = ByteArray(letters.length / 2)
        for (i in out.indices) {
            val hi = letters[2 * i] - 'A'
            val lo = letters[2 * i + 1] - 'A'
            if (hi !in 0..15 || lo !in 0..15) return null
            out[i] = ((hi shl 4) or lo).toByte()
        }
        return out
    }

    /** UTF-8 that decodes without replacement: no overlong forms, no lone surrogates. */
    private fun strictUtf8(bytes: ByteArray): String? = try {
        Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(bytes))
            .toString()
    } catch (_: CharacterCodingException) {
        null
    }

    @OptIn(ExperimentalEncodingApi::class)
    private fun base64Url(bytes: ByteArray): String =
        Base64.UrlSafe.withPadding(Base64.PaddingOption.ABSENT).encode(bytes)

    private val urlParts = Regex("""^([A-Za-z][A-Za-z0-9+.-]*)://([^/?#]*)([^?#]*)(\?[^#]*)?(#.*)?$""", RegexOption.DOT_MATCHES_ALL)
    private val hostLabel = Regex("^[a-z0-9_-]{1,63}$")
    private val numericLabel = Regex("^(?:[0-9]+|0x[0-9a-f]*)$")
    private val decOctet = Regex("^(?:0|[1-9][0-9]{0,2})$")
    private val portPattern = Regex("^[1-9][0-9]{0,4}$")
    private val pathSegment = Regex("^(?:[A-Za-z0-9\\-._~!$&'()*+,;=:@]|%[0-9A-F]{2})+$")
    private val dotSegment = Regex("^(?:\\.|%2E){1,2}$", RegexOption.IGNORE_CASE)

    private fun isIpv4(host: String): Boolean {
        val parts = host.split('.')
        return parts.size == 4 && parts.all { decOctet.matches(it) && it.toInt() <= 255 }
    }

    /** An IPv6 literal (no brackets) in its RFC 5952 spelling, not IPv4-mapped. */
    private fun isIpv6(text: String): Boolean {
        if (text.isEmpty() || !text.all { it in '0'..'9' || it in 'a'..'f' || it == ':' }) return false
        val halves = text.split("::")
        if (halves.size > 2) return false
        fun groupsOf(part: String) = if (part.isEmpty()) emptyList() else part.split(':')
        val head = groupsOf(halves[0])
        val tail = if (halves.size == 2) groupsOf(halves[1]) else emptyList()
        if (!(head + tail).all { it.length in 1..4 }) return false
        val missing = 8 - head.size - tail.size
        if (if (halves.size == 2) missing < 1 else missing != 0) return false
        val groups = (head + List(missing) { "0" } + tail).map { it.toInt(16) }
        if (groups.take(5).all { it == 0 } && groups[5] == 0xffff) return false
        var bestStart = -1
        var bestLength = 1
        var i = 0
        while (i < 8) {
            if (groups[i] != 0) {
                i++
                continue
            }
            var j = i
            while (j < 8 && groups[j] == 0) j++
            if (j - i > bestLength) {
                bestStart = i
                bestLength = j - i
            }
            i = j
        }
        val hex = groups.map { it.toString(16) }
        val canonical = if (bestStart < 0) {
            hex.joinToString(":")
        } else {
            hex.subList(0, bestStart).joinToString(":") + "::" + hex.subList(bestStart + bestLength, 8).joinToString(":")
        }
        return canonical == text
    }

    private fun isHostName(host: String): Boolean {
        if (host.isEmpty() || host.length > 253) return false
        val labels = host.split('.')
        if (!labels.all { hostLabel.matches(it) }) return false
        return !numericLabel.matches(labels.last()) || isIpv4(host)
    }

    /** The scan code's address rule: the one spelling the server writes. */
    private fun isServerAddress(address: String): Boolean {
        val m = urlParts.matchEntire(address) ?: return false
        if (m.groups[4] != null || m.groups[5] != null) return false
        val scheme = m.groupValues[1]
        val authority = m.groupValues[2]
        val path = m.groupValues[3]
        if ((scheme != "http" && scheme != "https") || '@' in authority) return false
        var host: String
        var port: String? = null
        if (authority.startsWith("[")) {
            val close = authority.indexOf(']')
            if (close < 0) return false
            host = authority.substring(0, close + 1)
            val rest = authority.substring(close + 1)
            if (rest.isNotEmpty()) {
                if (!rest.startsWith(":")) return false
                port = rest.substring(1)
            }
            if (!isIpv6(host.substring(1, host.length - 1))) return false
        } else {
            val colon = authority.indexOf(':')
            host = authority
            if (colon >= 0) {
                host = authority.substring(0, colon)
                port = authority.substring(colon + 1)
            }
            if (!isHostName(host)) return false
        }
        if (port != null) {
            val defaultPort = if (scheme == "https") "443" else "80"
            if (!portPattern.matches(port) || port.toInt() > 65535 || port == defaultPort) return false
        }
        if (path.isEmpty()) return true
        if (path.endsWith("/")) return false
        return path.split('/').drop(1).all { pathSegment.matches(it) && !dotSegment.matches(it) }
    }
}
