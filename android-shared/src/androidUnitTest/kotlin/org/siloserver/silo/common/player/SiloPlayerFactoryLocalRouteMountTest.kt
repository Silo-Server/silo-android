package org.siloserver.silo.common.player

import android.content.Context
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.upstream.DefaultBandwidthMeter
import androidx.test.core.app.ApplicationProvider
import okhttp3.OkHttpClient
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.siloserver.silo.common.player.audio.DelayAudioProcessor
import org.siloserver.silo.common.player.subtitle.SubtitleOffsetHolder
import org.siloserver.silo.libass.LibassBridge
import org.siloserver.silo.model.playback.PlayMethod
import org.siloserver.silo.network.HttpOrigin
import org.siloserver.silo.network.TokenManagerImpl
import org.siloserver.silo.network.httpOrigin
import org.siloserver.silo.network.localroute.LocalRoute
import org.siloserver.silo.network.localroute.LocalRouteHeaders
import org.siloserver.silo.network.localroute.LocalRoutes
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * The session manager judges a Direct-only device's stream by the Local
 * route generation its mount started on (Silo rule 5), so each mount has to
 * report the generation its requests will carry: the active route's on a
 * first mount, the one it kept on a remount of the same stream, none off the
 * route.
 */
@UnstableApi
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30])
class SiloPlayerFactoryLocalRouteMountTest {
    private val server = "https://example.invalid"
    private val route = LocalRoute(
        serverId = "server-1",
        savedOrigin = checkNotNull(httpOrigin(server)),
        localOrigin = HttpOrigin("https", "192.168.1.10", 443),
        generation = 1,
    )

    @Test
    fun `Direct only requires Local for media and subtitles even when the route is lost before mount`() {
        var directOnly = false
        val factory = factory(directOnly = { directOnly }) { _, _ -> }
        fun required() = listOf(
            factory.localRouteHeadersFor(android.net.Uri.parse("$server/api/v2/stream/s1")),
            factory.sidecarRouteHeadersFor(android.net.Uri.parse("$server/api/v2/subtitles/1.vtt")),
        ).map { it[LocalRouteHeaders.REQUIRE_LOCAL] }
        fun mount() = factory.buildMediaItem(
            streamUrl = "/api/v2/stream/s1", playMethod = PlayMethod.DIRECT, serverUrl = server, allowsLocalRoute = true,
        )
        try {
            LocalRoutes.state.publish(route)
            mount()
            assertEquals(listOf("0", "0"), required())
            directOnly = true
            assertEquals(listOf("1", "1"), required())
            LocalRoutes.state.publish(null)
            assertEquals(listOf("1", "1"), required())
            factory.buildMediaItem(streamUrl = "/api/v2/stream/s2", playMethod = PlayMethod.DIRECT, serverUrl = server)
            mount()
            assertEquals(listOf("1", "1"), required())
            directOnly = false
            assertEquals(listOf("0", "0"), required())
        } finally {
            LocalRoutes.state.publish(null)
        }
    }

    @Test
    fun `proxy video and subtitles follow the policy and gateway requests stay unmarked`() {
        var directOnly = false
        val factory = factory(directOnly = { directOnly }) { _, _ -> }
        val proxy = "https://media.invalid/stream/v3/session"
        factory.buildMediaItem(streamUrl = proxy, playMethod = PlayMethod.DIRECT, serverUrl = server)
        fun video(url: String) = factory.localRouteHeadersFor(android.net.Uri.parse(url))
        fun subtitle() = factory.sidecarRouteHeadersFor(android.net.Uri.parse("$proxy/subtitles/2.vtt"))
        assertEquals(mapOf(LocalRouteHeaders.REQUIRE_LOCAL to "0"), video(proxy))
        assertEquals(video(proxy), subtitle())
        directOnly = true
        assertEquals(mapOf(LocalRouteHeaders.REQUIRE_LOCAL to "1"), video(proxy))
        assertEquals(video(proxy), subtitle())
        val gateway = "http://127.0.0.1:41234/d/test/api/v2/stream/s1"
        factory.buildMediaItem(streamUrl = gateway, playMethod = PlayMethod.DIRECT, serverUrl = server)
        assertEquals(emptyMap(), video(gateway))
        assertEquals(emptyMap(), video("$server/api/v2/stream/s2"))
    }

    @Test
    fun `a gateway exempts its own sidecars and pins saved-server sidecars to the Local route at mount`() {
        val factory = factory(directOnly = { true }) { _, _ -> }
        val stream = "http://127.0.0.1:41234/d/test/api/v2/stream/s1"
        val subtitle = "$server/api/v2/subtitles/42/3.vtt"
        fun mount(url: String) = factory.buildMediaItem(
            streamUrl = url, playMethod = PlayMethod.DIRECT, serverUrl = server, allowsLocalRoute = true,
        )
        fun headers(url: String) = factory.sidecarRouteHeadersFor(android.net.Uri.parse(url))
        val required = mapOf(LocalRouteHeaders.REQUIRE_LOCAL to "1")
        val key = Any()
        checkNotNull(DirectGatewayRoutes.register(key, stream) { true })
        try {
            LocalRoutes.state.publish(null)
            mount(stream)
            assertEquals(emptyMap(), headers("$stream/subtitles/1.vtt"))
            assertEquals(required, headers(stream.replace("/d/test/", "/d/other/") + "/subtitles/1.vtt"))
            assertEquals(required, headers(subtitle))

            LocalRoutes.state.publish(route)
            mount(stream)
            assertEquals(required, headers(subtitle))
            mount("$stream?seek=12")
            val local = required + (LocalRouteHeaders.MEDIA to "1")
            assertEquals(local, headers(subtitle))
            assertEquals(required, headers("$server/static/3.vtt"))
            assertEquals(required, headers("https://other.invalid/api/v2/subtitles/42/3.vtt"))
            assertEquals(emptyMap(), factory.localRouteHeadersFor(android.net.Uri.parse("$stream?seek=12")))
            LocalRoutes.state.publish(route.copy(generation = 2))
            assertEquals(local, headers(subtitle))
        } finally {
            DirectGatewayRoutes.unregister(key)
            LocalRoutes.state.publish(null)
        }
    }

    @Test
    fun `a Direct-only device's sidecar subtitles travel the Local route their stream started on`() {
        var directOnly = true
        val factory = factory(directOnly = { directOnly }) { _, _ -> }
        fun marked(url: String) = factory.sidecarRouteHeadersFor(android.net.Uri.parse(url))[LocalRouteHeaders.MEDIA]
        fun mount(allowsLocalRoute: Boolean = true) = factory.buildMediaItem(
            streamUrl = "/api/v2/stream/s1",
            playMethod = PlayMethod.DIRECT,
            serverUrl = server,
            allowsLocalRoute = allowsLocalRoute,
        )
        val subtitle = "$server/api/v2/subtitles/42/3.vtt"
        try {
            // Nothing mounted: nothing marked.
            assertNull(marked(subtitle))
            LocalRoutes.state.publish(route)
            mount()
            assertEquals("1", marked(subtitle))
            // Any other device: the subtitle stays on the address its URL names.
            directOnly = false
            assertNull(marked(subtitle))
            directOnly = true
            // Another address or a path the route does not carry has no eligible generation.
            assertNull(marked("https://other.invalid/api/v2/subtitles/42/3.vtt"))
            assertNull(marked("$server/static/3.vtt"))
            // A new generation cannot carry this stream or subtitle. Both keep the old
            // generation and the transport refuses to send them on the saved address.
            LocalRoutes.state.publish(route.copy(generation = 2))
            mount()
            assertEquals("1", marked(subtitle))
            // A stream with no mounted Local route has no generation to authorize a fetch.
            LocalRoutes.state.publish(null)
            factory.buildMediaItem(streamUrl = "/api/v2/stream/s2", playMethod = PlayMethod.DIRECT, serverUrl = server, allowsLocalRoute = true)
            assertNull(marked(subtitle))
        } finally {
            LocalRoutes.state.publish(null)
        }
    }

    private fun factory(directOnly: () -> Boolean = { false }, streamMounted: (String, Long?) -> Unit): SiloPlayerFactory {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val tokenManager = TokenManagerImpl()
        return SiloPlayerFactory(
            context = context,
            tokenManager = tokenManager,
            subtitleManager = SubtitleManager(),
            httpDataSourceFactory = DefaultHttpDataSource.Factory(),
            mediaAuthSession = MediaAuthSession(tokenManager, OkHttpClient()),
            bandwidthMeter = DefaultBandwidthMeter.Builder(context).build(),
            delayProcessor = DelayAudioProcessor(),
            subtitleOffsetHolder = SubtitleOffsetHolder(),
            libassBridge = LibassBridge(false),
            playbackAnalytics = PlaybackAnalyticsListener(),
            throughputMeter = PlaybackThroughputMeter(),
            streamMounted = streamMounted,
            directOnly = directOnly,
        )
    }

    @Test
    fun `each mount reports the Local route generation its stream's requests carry`() {
        val mounts = mutableListOf<Pair<String, Long?>>()
        val context = ApplicationProvider.getApplicationContext<Context>()
        val tokenManager = TokenManagerImpl()
        val factory = SiloPlayerFactory(
            context = context,
            tokenManager = tokenManager,
            subtitleManager = SubtitleManager(),
            httpDataSourceFactory = DefaultHttpDataSource.Factory(),
            mediaAuthSession = MediaAuthSession(tokenManager, OkHttpClient()),
            bandwidthMeter = DefaultBandwidthMeter.Builder(context).build(),
            delayProcessor = DelayAudioProcessor(),
            subtitleOffsetHolder = SubtitleOffsetHolder(),
            libassBridge = LibassBridge(false),
            playbackAnalytics = PlaybackAnalyticsListener(),
            throughputMeter = PlaybackThroughputMeter(),
            streamMounted = { url, generation -> mounts += url to generation },
        )
        fun mount(stream: String, allowsLocalRoute: Boolean = true) = factory.buildMediaItem(
            streamUrl = stream,
            playMethod = PlayMethod.DIRECT,
            serverUrl = server,
            allowsLocalRoute = allowsLocalRoute,
        )
        try {
            LocalRoutes.state.publish(route)
            mount("/api/v2/stream/s1")
            // The route came back as a new generation: a remount of the same stream keeps the one it
            // started on, and its requests go to the saved address from now on.
            LocalRoutes.state.publish(route.copy(generation = 2))
            mount("/api/v2/stream/s1")
            // Another stream starts on the route that is active now.
            mount("/api/v2/stream/s2")
            // A stream kept off the route, and one mounted with no route, start on none.
            mount("/api/v2/stream/s3", allowsLocalRoute = false)
            LocalRoutes.state.publish(null)
            mount("/api/v2/stream/s4")
            assertEquals(
                listOf<Pair<String, Long?>>(
                    "/api/v2/stream/s1" to 1L,
                    "/api/v2/stream/s1" to 1L,
                    "/api/v2/stream/s2" to 2L,
                    "/api/v2/stream/s3" to null,
                    "/api/v2/stream/s4" to null,
                ),
                mounts,
            )
        } finally {
            LocalRoutes.state.publish(null)
        }
    }
}
