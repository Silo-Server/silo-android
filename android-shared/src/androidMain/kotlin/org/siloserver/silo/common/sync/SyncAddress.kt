package org.siloserver.silo.common.sync

import android.icu.text.IDNA
import okhttp3.HttpUrl.Companion.toHttpUrl

private val portNumber = Regex("[1-9][0-9]{0,4}")
private val ipv6Literal = Regex("[a-fA-F0-9:]+")
private val hostLabel = Regex("[a-z0-9_-]{1,63}")
private val numericLabel = Regex("[0-9]+|0x[0-9a-f]*")
private val pathSegment = Regex("(?:[A-Za-z0-9._~!$&'()*+,;=:@-]|%[0-9A-F]{2})++")

/** Only text entered by the person can be converted from an international host name.
 * On the wire each service and device must already agree on its ASCII spelling. */
private fun addressHost(input: String, typed: Boolean): String {
    require(input.all { it.code >= 128 || it in 'A'..'Z' || it in 'a'..'z' || it in '0'..'9' || it in "._-" })
    val ascii = if (input.all { it.code < 128 }) input.lowercase() else {
        require(typed)
        val info = IDNA.Info()
        // Normalize capital sharp S before mapping so older and newer ICU versions agree.
        val idna = IDNA.getUTS46Instance(IDNA.NONTRANSITIONAL_TO_ASCII or IDNA.CHECK_BIDI or IDNA.CHECK_CONTEXTJ)
        val name = idna.nameToASCII(input.replace('ẞ', 'ß'), StringBuilder(), info).toString()
        require(!info.hasErrors())
        name
    }
    val host = if (typed) ascii.removeSuffix(".") else ascii
    val labels = host.split('.')
    require(host.length <= 253 && labels.all(hostLabel::matches))
    if (numericLabel.matches(labels.last())) {
        require(labels.size == 4 && labels.all { it.toIntOrNull() in 0..255 && it.toInt().toString() == it })
    }
    return host
}

/** Parse the authority before a general URL parser can discard a default port,
 * rewrite a numeric host or reduce a dot segment. */
internal fun syncOrigin(value: String, typed: Boolean = false): String {
    val scheme = value.substringBefore("://").lowercase()
    require(scheme == "http" || scheme == "https")
    val authority = value.substringAfter("://", "").substringBefore('/').substringBefore('?').substringBefore('#')
    val host: String
    val suffix: String
    if (authority.startsWith('[')) {
        val literal = authority.substringAfter('[').substringBefore(']')
        require(']' in authority && ipv6Literal.matches(literal))
        val canonical = "https://[$literal]".toHttpUrl().host
        require(':' in canonical)
        host = "[$canonical]"
        suffix = authority.substringAfter(']')
    } else {
        val name = authority.substringBefore(':')
        host = addressHost(name, typed)
        suffix = authority.drop(name.length)
    }
    val origin = "$scheme://$host"
    if (suffix.isEmpty()) return origin
    val port = suffix.drop(1)
    require(suffix.startsWith(':') && portNumber.matches(port) && port.toInt() <= 65535)
    if (port == (if (scheme == "http") "80" else "443")) {
        require(typed)
        return origin
    }
    return origin + suffix
}

internal fun normalizedServerAddress(value: String, typed: Boolean = false): String {
    require(value.length <= 2048)
    val text = if (typed) value.trim { it.isWhitespace() || it == '\u0085' } else value
    val origin = syncOrigin(text, typed)
    val path = text.substringAfter("://").substringBefore('?').substringBefore('#').trimEnd('/').substringAfter('/', "")
    if (path.isEmpty()) return origin
    require(path.split('/').all { pathSegment.matches(it) && it.replace("%2E", ".") !in setOf(".", "..") })
    return "$origin/$path"
}

internal fun serverAddress(value: String): String = normalizedServerAddress(value).also { require(it == value) }

internal fun pageOrigin(address: String): String? = runCatching {
    serverAddress(address)
    syncOrigin(address)
}.getOrNull()
