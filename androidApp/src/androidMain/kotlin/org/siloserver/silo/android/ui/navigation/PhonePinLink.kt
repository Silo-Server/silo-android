package org.siloserver.silo.android.ui.navigation

import org.siloserver.silo.model.server.ServerEntry
import java.net.URI
import java.net.URLDecoder

/**
 * `silo://pin?server=<server_id>&url=<base>&code=<code>`, from the web page a
 * TV's QR code opens. [code] is a secret: it never goes into a route, saved
 * state or a log.
 */
class PhonePinLink(
    /** The deployment identity; null when the page didn't know it. */
    val serverId: String?,
    val serverUrl: String,
    val code: String,
) {
    /** The page that takes the PIN without the app. */
    val browserUrl: String get() = "$serverUrl/unlock#$code"

    override fun toString(): String = "PhonePinLink(<redacted>)"
}

internal fun isPhonePinLink(rawUri: String?): Boolean =
    rawUri?.let { PIN_LINK.containsMatchIn(it) } == true

/** Null for anything but a complete, well-formed link: other apps can send these. */
internal fun phonePinLinkOrNull(rawUri: String?): PhonePinLink? {
    if (!isPhonePinLink(rawUri)) return null
    val uri = runCatching { URI(rawUri) }.getOrNull() ?: return null
    if (uri.rawUserInfo != null || uri.port != -1 || uri.rawFragment != null || uri.path.orEmpty().trim('/').isNotEmpty()) return null
    val pairs = uri.rawQuery.orEmpty().split('&').filter { it.isNotEmpty() }.map { pair ->
        runCatching { URLDecoder.decode(pair.substringBefore('='), "UTF-8") to URLDecoder.decode(pair.substringAfter('=', ""), "UTF-8") }
            .getOrNull() ?: return null
    }
    val params = pairs.toMap()
    if (params.size != pairs.size) return null
    return PhonePinLink(
        serverId = params["server"]?.trim()?.takeIf { it.isNotEmpty() },
        serverUrl = params["url"]?.let(::serverBaseOrNull) ?: return null,
        code = params["code"]?.takeIf(PIN_CODE::matches) ?: return null,
    )
}

private fun serverBaseOrNull(url: String): String? {
    val uri = runCatching { URI(url.trim()) }.getOrNull() ?: return null
    if (uri.scheme?.lowercase() !in setOf("http", "https")) return null
    if (uri.rawUserInfo != null || uri.rawQuery != null || uri.rawFragment != null) return null
    // Keep a reverse-proxy path prefix: it is part of the server's address.
    return deviceLoginOriginOf(url)?.let { it + uri.rawPath.orEmpty().trimEnd('/') }
}

/** The saved server [link] is for, or null when this phone doesn't have it. Nothing is switched. */
internal suspend fun savedServerFor(
    link: PhonePinLink,
    activeEntry: ServerEntry?,
    entries: List<ServerEntry>,
    identityOf: suspend (ServerEntry) -> String?,
    entriesWithIdentity: suspend (String, List<ServerEntry>) -> List<ServerEntry>,
): ServerEntry? {
    val saved = entries.filter { it.url.isNotBlank() }
    // The matcher starts from one entry; signed out there may be no active one.
    val anchor = activeEntry?.takeIf { it.url.isNotBlank() } ?: saved.firstOrNull() ?: return null
    val match = if (link.serverId == null) {
        deviceLoginServerMatch(deviceLoginOriginOf(link.serverUrl), anchor.url, saved)
    } else {
        deviceLoginServerMatchByIdentity(
            requiredServerId = link.serverId,
            linkUrl = link.serverUrl,
            activeEntry = anchor,
            entries = saved,
            identityOf = identityOf,
            entriesWithIdentity = entriesWithIdentity,
        )
    }
    return when (match) {
        DeviceLoginServerMatch.Active -> anchor
        is DeviceLoginServerMatch.SwitchRequired -> match.entry
        is DeviceLoginServerMatch.UnknownServer -> null
    }
}

private val PIN_LINK = Regex("^silo://pin(?=[/?#:]|$)", RegexOption.IGNORE_CASE)
private val PIN_CODE = Regex("^[A-Za-z0-9_-]{43}$")
