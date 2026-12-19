package org.siloserver.silo.network.apiv2

import kotlinx.coroutines.flow.MutableStateFlow
import org.siloserver.silo.network.AuthScopeSnapshot
import org.siloserver.silo.network.httpOrigin
import org.siloserver.silo.network.isSameHttpOrigin

private val sessionIdPattern = Regex("[A-Za-z0-9_-]+")

/** A refresh can replace a token, never the stream's account, profile or login. */
fun AuthScopeSnapshot.isSameMediaIdentityAs(current: AuthScopeSnapshot?): Boolean =
    current != null && isSameIdentityAs(current) && accountId == current.accountId &&
        profileId == current.profileId && credentialGenerationId == current.credentialGenerationId &&
        isSameHttpOrigin(serverUrl, current.serverUrl)

/**
 * The proxy origin one playback attempt may send the account's `Authorization`
 * header to, under `authorized_media_origins_v1`.
 *
 * A plan of such an attempt may name `{proxy}/stream/v3/{session}` or
 * `{proxy}/stream/v3/{session}/master.m3u8`. Those URLs carry no credential,
 * and the proxy checks the bearer against the live login session. This scope
 * is the only way that header leaves the server's own origin: it covers the
 * issued origin and the attempt's own session path, nothing else. Subtitle
 * routes are not part of it.
 *
 * Ephemeral, like [ProxyAuxiliaryRequestHeaders]: built for the stream on
 * screen and never serialized.
 */
class AuthorizedMediaOrigin private constructor(
    private val streamUrl: String,
    private val sessionId: String,
    private val serverUrl: String,
) {
    /**
     * Whether [requestUrl] is the issued stream or one of its HLS children:
     * the issued origin, and a path that is exactly `/stream/v3/{session}`,
     * `/stream/v3/{session}/master.m3u8` or
     * `/stream/v3/{session}/segment/{name}`. The query is not part of the
     * decision: these routes take `seek`, `remux_range`, `silo_rendition` and
     * `silo_transport`, never a credential.
     */
    fun covers(requestUrl: String): Boolean {
        val path = mediaPath(requestUrl) ?: return false
        if (!isSameHttpOrigin(streamUrl, requestUrl)) return false
        val root = "/stream/v3/$sessionId"
        if (path == root || path == "$root/master.m3u8") return true
        val name = path.removePrefix("$root/segment/")
        return name != path && name.isNotEmpty() && '/' !in name
    }

    // Media3 loaders can race to read the first segment. Exactly one identity
    // can win, even if an account switch falls between the two reads.
    private val owner = MutableStateFlow<AuthScopeSnapshot?>(null)

    /**
     * Set once a request here answered 401 to a token the server had just
     * issued: this proxy refuses valid tokens (its signing secret is out of
     * date, say), so another refresh cannot help and each one would rotate the
     * account's tokens for nothing.
     */
    @kotlin.concurrent.Volatile var refusesFreshTokens: Boolean = false
        private set

    fun noteFreshTokenRefused() {
        refusesFreshTokens = true
    }

    /**
     * Whether the session [current], signed in to [currentServerUrl], may send
     * its bearer to [requestUrl]: [covers], while that server is still the one
     * whose plan named this origin and the identity is still the one that
     * first read the stream. A stream outlives a server or account switch, and
     * the end of a phone's borrowed identity on a TV, by a moment; the next
     * identity's bearer must not follow it.
     *
     * Without a scoped identity the bearer must stay on the saved server.
     */
    fun authorizes(currentServerUrl: String, requestUrl: String, current: AuthScopeSnapshot? = null): Boolean {
        if (current == null || !isSameHttpOrigin(serverUrl, currentServerUrl) ||
            !isSameHttpOrigin(serverUrl, current.serverUrl) || !covers(requestUrl)
        ) return false
        val pinned = owner.value
        if (pinned != null) return pinned.isSameMediaIdentityAs(current)
        return owner.compareAndSet(null, current.copy(profileToken = null)) ||
            owner.value?.isSameMediaIdentityAs(current) == true
    }

    override fun toString(): String = "AuthorizedMediaOrigin(<redacted>)"

    companion object {
        /**
         * The scope for the stream a plan issued at [streamUrl], or null when
         * the account header stays on the server's own origin: the attempt did
         * not negotiate the feature ([sessionId] is null), or [streamUrl] is
         * not an absolute proxy URL of that session.
         *
         * Consent to use an HTTP server does not extend to another origin.
         * Keep [mounted]'s identity and refresh refusal on a remount.
         */
        fun of(
            streamUrl: String,
            sessionId: String?,
            serverUrl: String,
            mounted: AuthorizedMediaOrigin? = null,
        ): AuthorizedMediaOrigin? {
            if (mounted != null && mounted.streamUrl == streamUrl && mounted.sessionId == sessionId &&
                isSameHttpOrigin(mounted.serverUrl, serverUrl)
            ) return mounted
            if (sessionId == null || !sessionIdPattern.matches(sessionId)) return null
            val issued = httpOrigin(streamUrl) ?: return null
            val server = httpOrigin(serverUrl) ?: return null
            if (issued == server || issued.scheme != "https") return null
            val path = mediaPath(streamUrl) ?: return null
            val root = "/stream/v3/$sessionId"
            if (path != root && path != "$root/master.m3u8") return null
            return AuthorizedMediaOrigin(streamUrl, sessionId, serverUrl)
        }
    }
}

/**
 * The path of an absolute `http(s)` URL exactly as written, or null for a URL
 * an HTTP client could read another way than this text does: a fragment, a
 * backslash, whitespace or a control character anywhere, an encoded slash or
 * backslash, or a `.` or `..` segment, plain or percent-encoded.
 */
private fun mediaPath(raw: String): String? {
    if (!raw.startsWith("https://", ignoreCase = true) && !raw.startsWith("http://", ignoreCase = true)) return null
    if (raw.any { it == '#' || it == '\\' || it.isWhitespace() || it.code <= 0x1f || it.code == 0x7f }) return null
    val afterScheme = raw.substringAfter("://")
    val pathStart = afterScheme.indexOf('/')
    val queryStart = afterScheme.indexOf('?')
    if (pathStart < 0 || (queryStart in 0 until pathStart)) return null
    val path = afterScheme.substring(pathStart).substringBefore('?')
    if (path.contains("%2f", ignoreCase = true) || path.contains("%5c", ignoreCase = true)) return null
    val dotSegment = path.split('/').any { segment ->
        val decoded = segment.replace("%2e", ".", ignoreCase = true)
        decoded == "." || decoded == ".."
    }
    return path.takeUnless { dotSegment }
}
