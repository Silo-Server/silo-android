package org.siloserver.silo.network

import io.ktor.client.*
import io.ktor.client.engine.okhttp.*
import okhttp3.ConnectionPool
import org.siloserver.silo.network.localroute.localRoute

/**
 * Creates the app's Ktor HttpClient on the OkHttp engine.
 *
 * Concurrency tuning and the shared connection pool live in [SiloOkHttp]; the
 * dispatcher is built fresh per client because Ktor's OkHttp engine derives a
 * new `OkHttpClient` for each Ktor client (force-resetting the dispatcher in
 * the process), and per-client dispatchers keep API, diagnostics, and image
 * traffic from queueing behind each other.
 *
 * Every client can take the active server's local route
 * ([org.siloserver.silo.network.localroute.LocalRouteInterceptor]), and
 * sends the app's [SiloUserAgent] in place of Ktor's `ktor-client`.
 *
 * [retryOnConnectionFailure] false stops the engine from silently resending a
 * request whose connection failed after it was sent. Operations that must
 * never be replayed (Watch Party start, select, promote) use such a client.
 *
 * [http1Only] true gives the client connections of its own, one for each
 * request in flight.
 */
fun createPlatformHttpClient(retryOnConnectionFailure: Boolean = true, http1Only: Boolean = false): HttpClient {
    return HttpClient(OkHttp) {
        engine {
            config {
                dispatcher(SiloOkHttp.newDispatcher())
                // Four HTTP/2 streams could otherwise measure a single TCP connection.
                if (http1Only) protocols(listOf(okhttp3.Protocol.HTTP_1_1))
                // Ktor's own default pool is one for all its clients.
                connectionPool(if (http1Only) ConnectionPool() else SiloOkHttp.connectionPool)
                retryOnConnectionFailure(retryOnConnectionFailure)
                localRoute()
            }
        }
        install(SiloUserAgentPlugin)
    }
}
