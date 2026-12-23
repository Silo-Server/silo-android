package org.siloserver.silo.common.player

import org.siloserver.silo.common.settings.PlayerSettingsStore
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import java.lang.reflect.Proxy
import kotlin.test.Test
import kotlin.test.assertEquals

@OptIn(ExperimentalCoroutinesApi::class)
class NetworkQualityFollowerTest {
    private val main = PlaybackQualityPair("2160p", 40_000)
    private val cellular = PlaybackQualityPair("720p", 2_000)
    private val store = qualityStore(main = main, cellular = cellular)

    @Test
    fun `the start pair follows the network tier and Data Saver ceiling`() = runTest {
        assertEquals(cellular, store.qualityPair(tier = snapshot("wifi", metered = true).networkTier))
        assertEquals(main, store.qualityPair(tier = snapshot("wifi", metered = false).networkTier))

        // Default Auto/10 Mbps on normal cellular tightens to Auto/2 Mbps under Data Saver.
        val defaultStore = qualityStore(
            main = PlaybackQualityPair("auto", null),
            cellular = PlaybackQualityPair("auto", 10_000),
        )
        assertEquals(
            PlaybackQualityPair("auto", 10_000),
            defaultStore.qualityPair(tier = snapshot("cellular", metered = true, dataSaver = false).networkTier),
        )
        assertEquals(
            PlaybackQualityPair("auto", LOW_DATA_CAP_KBPS),
            defaultStore.qualityPair(tier = snapshot("cellular", metered = true, dataSaver = true).networkTier),
        )
        // Data Saver on unmetered Wi-Fi does not cap Wi-Fi.
        assertEquals(
            PlaybackQualityPair("auto", null),
            defaultStore.qualityPair(tier = snapshot("wifi", metered = false, dataSaver = true).networkTier),
        )
        // A stricter cellular override (480p / 1.5 Mbps) is never raised by Data Saver.
        val strictStore = qualityStore(
            main = main,
            cellular = PlaybackQualityPair("480p", 1_500),
        )
        assertEquals(
            PlaybackQualityPair("480p", 1_500),
            strictStore.qualityPair(tier = snapshot("cellular", metered = true, dataSaver = true).networkTier),
        )
    }

    @Test
    fun `a network change that holds moves the session to the other pair`() = runTest {
        val network = MutableStateFlow(snapshot("wifi"))
        var playing = FollowedSession("s1", main)
        val replans = follow(network, { playing }) { _, pair -> playing = FollowedSession("s1", pair) }

        settle()
        assertEquals(emptyList(), replans, "already on the Wi-Fi pair")

        network.value = snapshot("cellular", metered = true)
        advanceTimeBy(4_000)
        runCurrent()
        assertEquals(emptyList(), replans, "not settled yet")
        settle()
        assertEquals(listOf(cellular), replans)

        network.value = snapshot("wifi")
        settle()
        assertEquals(listOf(cellular, main), replans)
    }

    @Test
    fun `a move that does not take is tried again, reading the session afresh, until it takes`() = runTest {
        val network = MutableStateFlow(snapshot("wifi"))
        var playing = FollowedSession("s1", main)
        val attempts = mutableListOf<Pair<FollowedSession, Long>>()
        backgroundScope.launch {
            NetworkQualityFollower(network, store).follow({ playing }) { session, pair ->
                attempts += session to currentTime
                // The first request fails; then a recovery replaces the
                // session, still on the Wi-Fi pair; the second try takes.
                playing = if (attempts.size == 1) FollowedSession("s2", main) else FollowedSession("s2", pair)
            }
        }
        network.value = snapshot("cellular", metered = true)
        settle()
        val first = attempts.single().second

        advanceTimeBy(NetworkQualityFollower.RETRY_DELAYS_MS[1])
        runCurrent()
        // The retry moves the session playing now, not the one the first try read.
        assertEquals(listOf("s1", "s2"), attempts.map { it.first.sessionId })
        assertEquals(first + NetworkQualityFollower.RETRY_DELAYS_MS[1], attempts.last().second)

        advanceTimeBy(120_000)
        runCurrent()
        assertEquals(2, attempts.size, "nothing left to move once it took")
    }

    @Test
    fun `retries are bounded`() = runTest {
        val network = MutableStateFlow(snapshot("wifi"))
        // Every request fails: the session stays on the Wi-Fi pair.
        val replans = follow(network, { FollowedSession("s1", main) })

        network.value = snapshot("cellular", metered = true)
        settle()
        advanceTimeBy(10 * 60_000)
        runCurrent()

        assertEquals(List(NetworkQualityFollower.RETRY_DELAYS_MS.size) { cellular }, replans)
    }

    private fun TestScope.follow(
        network: Flow<PlaybackNetworkSnapshot>,
        playing: () -> FollowedSession?,
        onReplan: (FollowedSession, PlaybackQualityPair) -> Unit = { _, _ -> },
    ): List<PlaybackQualityPair> {
        val replans = mutableListOf<PlaybackQualityPair>()
        // Collects forever, so it runs where the test does not wait for it.
        backgroundScope.launch {
            NetworkQualityFollower(network, store).follow(playing) { session, pair ->
                replans += pair
                onReplan(session, pair)
            }
        }
        return replans
    }

    private fun TestScope.settle() {
        advanceTimeBy(NetworkQualityFollower.DEFAULT_SETTLE_MS + 1_000)
        runCurrent()
    }

    private fun snapshot(
        transport: String,
        metered: Boolean = false,
        dataSaver: Boolean = false,
    ) =
        PlaybackNetworkSnapshot(
            connected = true,
            validated = true,
            metered = metered,
            transport = transport,
            cellular = transport == "cellular",
            dataSaver = dataSaver,
        )

    /** Only the four quality flows answer; anything else fails the test. */
    private fun qualityStore(
        main: PlaybackQualityPair,
        cellular: PlaybackQualityPair,
    ): PlayerSettingsStore {
        val unused = Proxy.newProxyInstance(
            PlayerSettingsStore::class.java.classLoader,
            arrayOf(PlayerSettingsStore::class.java),
        ) { _, method, _ -> throw UnsupportedOperationException(method.name) } as PlayerSettingsStore
        return object : PlayerSettingsStore by unused {
            override val preferredQualityFlow = flowOf(main.qualityPreference)
            override val maxBitrateKbpsFlow = flowOf(main.bandwidthCapKbps)
            override val cellularPreferredQualityFlow = flowOf(cellular.qualityPreference)
            override val cellularMaxBitrateKbpsFlow = flowOf(cellular.bandwidthCapKbps)
        }
    }
}
