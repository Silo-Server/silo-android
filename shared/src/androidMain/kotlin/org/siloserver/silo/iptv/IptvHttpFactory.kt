package org.siloserver.silo.iptv

import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import okhttp3.OkHttpClient

/** Builds an isolated Ktor [HttpClient] backed by the caller's [OkHttpClient] (no Silo Server auth plugin). */
fun createIptvKtorClient(okHttpClient: OkHttpClient): HttpClient = HttpClient(OkHttp) {
    engine { preconfigured = okHttpClient }
}
