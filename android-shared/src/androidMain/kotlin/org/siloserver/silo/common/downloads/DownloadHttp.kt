package org.siloserver.silo.common.downloads

import io.ktor.client.HttpClient
import io.ktor.client.plugins.defaultRequest
import io.ktor.client.request.header
import io.ktor.http.HttpHeaders
import org.koin.core.qualifier.named

/** The HTTP client [DownloadWorker] fetches with; see [withNewConnections]. */
val DownloadHttp = named("downloads")

/**
 * Opens a connection for each request and closes it after. Android keeps mobile
 * data connected beside Wi-Fi, so a connection the app opened before Wi-Fi came
 * back still works, and would carry a Wi-Fi only download over mobile data. A
 * new one always uses the network the device is on.
 */
fun HttpClient.withNewConnections(): HttpClient = config { defaultRequest { header(HttpHeaders.Connection, "close") } }
