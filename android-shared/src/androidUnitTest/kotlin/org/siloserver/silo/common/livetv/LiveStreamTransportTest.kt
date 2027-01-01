package org.siloserver.silo.common.livetv

import android.os.Looper
import androidx.annotation.OptIn
import androidx.media3.common.MediaItem
import androidx.media3.common.Timeline
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.hls.HlsMediaSource
import androidx.media3.test.utils.robolectric.RobolectricUtil
import androidx.test.core.app.ApplicationProvider
import java.net.InetAddress
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.runner.RunWith
import org.koin.dsl.koinApplication
import org.koin.dsl.module
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.siloserver.silo.common.di.PLAYER_TRANSPORT_OKHTTP_QUALIFIER
import org.siloserver.silo.common.di.playerModule
import org.siloserver.silo.common.network.TestCertificate
import org.siloserver.silo.network.localroute.LocalRouteState
import org.siloserver.silo.network.localroute.LocalRouteTls
import org.siloserver.silo.network.localroute.localRoute

@OptIn(UnstableApi::class)
@RunWith(RobolectricTestRunner::class)
class LiveStreamTransportTest {
    @Test
    fun playlistAndSegmentUseTheSavedPinWithoutAccountHeaders() {
        val certificate = TestCertificate("live-tv")
        val server = MockWebServer()
        server.useHttps(certificate.serverSocketFactory(), false)
        server.enqueue(MockResponse().setBody(
            "#EXTM3U\n#EXT-X-TARGETDURATION:6\n#EXTINF:6,\nsegment.ts\n#EXT-X-ENDLIST\n",
        ))
        server.enqueue(MockResponse().setBody("synthetic segment"))
        server.start(InetAddress.getByName("127.0.0.1"), 0)
        // Give the test its own saved address without changing the app's routing state.
        val routes = LocalRouteState()
        routes.pinSavedAddress("127.0.0.1", server.port, certificate.pin)
        val client = OkHttpClient.Builder().localRoute(routes, LocalRouteTls(routes), media = true).build()
        val app = koinApplication {
            modules(playerModule, module { single(PLAYER_TRANSPORT_OKHTTP_QUALIFIER) { client } })
        }
        val stream = app.koin.get<LiveStreamPlayer>()
        try {
            val player = stream.player(ApplicationProvider.getApplicationContext())
            player.setMediaItem(MediaItem.fromUri("http://127.0.0.1:${server.port}/tv/live.m3u8"))
            player.prepare()
            RobolectricUtil.runMainLooperUntil { server.requestCount >= 2 }
            for (path in listOf("/tv/live.m3u8", "/tv/segment.ts")) {
                val request = requireNotNull(server.takeRequest(1, TimeUnit.SECONDS))
                assertEquals(path, request.path)
                assertNotNull(request.handshake)
                assertNull(request.getHeader("Authorization"))
                assertNull(request.getHeader("X-Profile-Id"))
                assertNull(request.getHeader("X-Profile-Token"))
            }
        } finally {
            stream.stop()
            // The player's state is Compose state. Left waiting, the news of it holds up every composition of later tests.
            shadowOf(Looper.getMainLooper()).idle()
            client.dispatcher.executorService.shutdown()
            client.connectionPool.evictAll()
            app.close()
            server.shutdown()
        }
    }

    @Test
    fun thePlaylistSaysWhereToStart() {
        val segments = (0 until 10).joinToString("") { "#EXTINF:6.0,\nseg$it.ts\n" }
        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val tags = if (request.path == "/uneven.m3u8") {
                    "#EXT-X-SERVER-CONTROL:HOLD-BACK=24.0\n#EXT-X-START:TIME-OFFSET=-24.0\n"
                } else ""
                return if (!request.path!!.endsWith(".m3u8")) MockResponse().setResponseCode(503)
                else MockResponse().setBody("#EXTM3U\n#EXT-X-VERSION:6\n#EXT-X-TARGETDURATION:6\n$tags$segments")
            }
        }
        server.start()
        val client = OkHttpClient()
        try {
            // A minute long: 24 seconds back as asked, else three target durations.
            for ((path, start) in listOf("/uneven.m3u8" to 36_000L, "/even.m3u8" to 42_000L)) {
                val player = ExoPlayer.Builder(ApplicationProvider.getApplicationContext())
                    .setMediaSourceFactory(HlsMediaSource.Factory(OkHttpDataSource.Factory(client)))
                    .build()
                val window = Timeline.Window()
                player.setMediaItem(liveItem(server.url(path).toString()))
                player.prepare()
                RobolectricUtil.runMainLooperUntil {
                    !player.currentTimeline.isEmpty && !player.currentTimeline.getWindow(0, window).isPlaceholder
                }
                assertEquals(start, window.defaultPositionMs, path)
                assertEquals(1f, window.liveConfiguration?.maxPlaybackSpeed)
                player.release()
            }
        } finally {
            client.dispatcher.executorService.shutdown()
            client.connectionPool.evictAll()
            server.shutdown()
        }
    }
}
