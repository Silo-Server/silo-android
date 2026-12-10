package org.siloserver.silo.network

import io.ktor.client.request.HttpRequestBuilder
import io.ktor.http.HttpHeaders

/**
 * The product name alone. The app's full User-Agent names its version, the
 * Android release and the device model, so it follows the rule for device
 * metadata: only the user's server and the storage it hands out get it. An
 * address that has not proven it is that server, and the hosted diagnostics
 * collector, get this instead.
 */
const val ANONYMOUS_USER_AGENT = "Silo-Android"

internal fun HttpRequestBuilder.useAnonymousUserAgent() {
    headers[HttpHeaders.UserAgent] = ANONYMOUS_USER_AGENT
}
