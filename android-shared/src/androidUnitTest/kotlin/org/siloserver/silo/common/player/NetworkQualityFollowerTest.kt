package org.siloserver.silo.common.player

import org.siloserver.silo.common.settings.PlayerSettingsStore
import org.siloserver.silo.model.playback.PlaybackAvailableQualityV3
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import java.io.IOException
import java.lang.reflect.Proxy
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class NetworkQualityFollowerTest {
    private val main = PlaybackQualityPair("2160p", 40_000)
    private val cellular = PlaybackQualityPair("720p", 2_000)
    private val store = qualityStore(main = main, cellular = cellular)
    private val menu = listOf(
        PlaybackAvailableQualityV3("2160p-high", height = 2160, bitrateKbps = 60_000),
        PlaybackAvailableQualityV3("2160p-low", height = 2160, bitrateKbps = 10_000),
    )

    @Test
    fun `mobile data and metered networks use the cellular pair, a VPN only over mobile data`() {
        assertTrue(snapshot("cellular", metered = true).usesCellularQuality, "cellular")
        // A carrier that marks its plan unmetered is still mobile data.
        assertTrue(snapshot("cellular", metered = false).usesCellularQuality, "unmetered cellular")
        // A phone hotspot, or Wi-Fi the user marked metered.
        assertTrue(snapshot("wifi", metered = true).usesCellularQuality, "metered Wi-Fi")
        assertFalse(snapshot("wifi", metered = false).usesCellularQuality, "unmetered Wi-Fi")
        assertFalse(snapshot("ethernet", metered = false).usesCellularQuality, "ethernet")
        // Android marks most VPNs metered; Tailscale on home Wi-Fi is not mobile data.
        assertFalse(snapshot("wifi", metered = true, vpn = true).usesCellularQuality, "VPN over Wi-Fi")
        assertTrue(snapshot("cellular", metered = true, vpn = true).usesCellularQuality, "VPN over cellular")
        assertFalse(snapshot("cellular", metered = true).copy(connected = false).usesCellularQuality, "offline")
    }

    @Test
    fun `an Auto picked in the player takes the saved cap for the connection`() = runTest {
        assertEquals(PlaybackQualityPair("auto", 40_000), store.inPlayerQualityPair("auto", PlaybackNetworkTier.UNMETERED, menu))
        assertEquals(PlaybackQualityPair("auto", 2_000), store.inPlayerQualityPair("Auto", PlaybackNetworkTier.METERED, menu))
        // No limit sends no cap on Wi-Fi, and 2 Mbps in Data Saver.
        val uncapped = qualityStore(main = PlaybackQualityPair("1080p", null), cellular = PlaybackQualityPair("auto", null))
        assertEquals(PlaybackQualityPair("auto", null), uncapped.inPlayerQualityPair("auto", PlaybackNetworkTier.UNMETERED, menu))
        assertEquals(PlaybackQualityPair("auto", null), uncapped.inPlayerQualityPair("auto", PlaybackNetworkTier.METERED, menu))
        assertEquals(PlaybackQualityPair("auto", LOW_DATA_CAP_KBPS), uncapped.inPlayerQualityPair("auto", PlaybackNetworkTier.LOW_DATA, menu))
    }

    @Test
    fun `a rung picked in the player sends its own bitrate, not the saved cap`() = runTest {
        // The store caps mobile data at 2 Mbps and Wi-Fi at 40 Mbps; the pick
        // is "4K Low, 10 Mbps". Each tier's saved cap would hold it otherwise.
        val picked = PlaybackQualityPair("2160p-low", 10_000)
        assertEquals(picked, store.inPlayerQualityPair("2160p-low", PlaybackNetworkTier.METERED, menu))
        assertEquals(picked, store.inPlayerQualityPair("2160p-Low", PlaybackNetworkTier.LOW_DATA, menu))
        assertEquals(
            PlaybackQualityPair("2160p-high", 60_000),
            store.inPlayerQualityPair("2160p-high", PlaybackNetworkTier.UNMETERED, menu),
        )
        // A source entry or one with no bitrate has no rate to hold it to.
        val unrated = listOf(
            PlaybackAvailableQualityV3("1080p-source", height = 1080, bitrateKbps = 8_000, preservesSource = true),
            PlaybackAvailableQualityV3("720p-medium", height = 720),
        )
        assertEquals(PlaybackQualityPair("1080p-source", null), store.inPlayerQualityPair("1080p-source", PlaybackNetworkTier.METERED, unrated))
        assertEquals(PlaybackQualityPair("720p-medium", null), store.inPlayerQualityPair("720p-medium", PlaybackNetworkTier.METERED, unrated))
        // No pick, or one the plan does not list, keeps the session's cap.
        assertEquals(null, store.inPlayerQualityPair("1080p-medium", PlaybackNetworkTier.METERED, menu))
        assertEquals(null, store.inPlayerQualityPair(null, PlaybackNetworkTier.METERED, menu))
    }

    @Test
    fun `a later start of the file keeps a picked rung's cap, and anything else takes the saved one`() {
        val picked = pickedQuality("2160p-Low", fileId = 7, active = PlaybackQualityPair("2160p-low", 10_000))
        assertEquals(PickedQuality(7, PlaybackQualityPair("2160p-low", 10_000)), picked)
        assertEquals(10_000, startBandwidthCapKbps("2160p-low", fileId = 7, picked, saved = 2_000))
        // A pick that plays uncapped stays uncapped.
        val uncapped = PickedQuality(7, PlaybackQualityPair("1080p-source", null))
        assertEquals(null, startBandwidthCapKbps("1080p-source", fileId = 7, uncapped, saved = 2_000))
        // Another file (the next episode), another quality, or no pick takes the saved cap.
        assertEquals(2_000, startBandwidthCapKbps("2160p-low", fileId = 8, picked, saved = 2_000))
        assertEquals(2_000, startBandwidthCapKbps("1080p-high", fileId = 7, picked, saved = 2_000))
        assertEquals(2_000, startBandwidthCapKbps("auto", fileId = 7, picked, saved = 2_000))
        assertEquals(2_000, startBandwidthCapKbps("2160p-low", fileId = 7, picked = null, saved = 2_000))
        // Only the picked rung's own session pair is carried.
        assertEquals(null, pickedQuality("auto", fileId = 7, active = PlaybackQualityPair("auto", 40_000)))
        assertEquals(null, pickedQuality("2160p-low", fileId = 7, active = PlaybackQualityPair("1080p-high", 10_000)))
        assertEquals(null, pickedQuality("2160p-low", fileId = null, active = PlaybackQualityPair("2160p-low", 10_000)))
        assertEquals(null, pickedQuality(null, fileId = 7, active = PlaybackQualityPair("2160p-low", 10_000)))
    }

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
    fun `toggling Data Saver on cellular moves playback between cellular and low-data cap`() = runTest {
        val defaultCellular = PlaybackQualityPair("auto", 10_000)
        val lowData = PlaybackQualityPair("auto", LOW_DATA_CAP_KBPS)
        val defaultStore = qualityStore(main = PlaybackQualityPair("auto", null), cellular = defaultCellular)
        val network = MutableStateFlow(snapshot("cellular", metered = true, dataSaver = false))
        var playing = FollowedSession("s1", defaultCellular)
        val replans = mutableListOf<PlaybackQualityPair>()
        backgroundScope.launch {
            NetworkQualityFollower(network, defaultStore).follow({ playing }) { _, pair ->
                replans += pair
                playing = FollowedSession("s1", pair)
            }
        }

        settle()
        assertEquals(emptyList(), replans)

        network.value = snapshot("cellular", metered = true, dataSaver = true)
        settle()
        assertEquals(listOf(lowData), replans)

        network.value = snapshot("cellular", metered = true, dataSaver = false)
        settle()
        assertEquals(listOf(lowData, defaultCellular), replans)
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
    fun `a brief drop to another network does not replan`() = runTest {
        val network = MutableStateFlow(snapshot("wifi"))
        val replans = follow(network, { FollowedSession("s1", main) })

        network.value = snapshot("cellular", metered = true)
        advanceTimeBy(2_000)
        network.value = snapshot("wifi")
        settle()

        assertEquals(emptyList(), replans)
    }

    @Test
    fun `a stretch of several seconds on mobile data during steady Wi-Fi does not replan`() = runTest {
        val network = MutableStateFlow(snapshot("wifi"))
        val replans = follow(network, { FollowedSession("s1", main) })

        network.value = snapshot("cellular", metered = true)
        advanceTimeBy(6_000)
        runCurrent()
        network.value = snapshot("wifi")
        settle()

        assertEquals(emptyList(), replans)
    }

    @Test
    fun `moments without a connection are not read as unmetered`() = runTest {
        val network = MutableStateFlow(snapshot("cellular", metered = true))
        val replans = follow(network, { FollowedSession("s1", cellular) })

        network.value = PlaybackNetworkSnapshot()
        settle()
        network.value = snapshot("cellular", metered = true)
        settle()

        assertEquals(emptyList(), replans)
    }

    @Test
    fun `Auto picked in the player keeps following, with only the cap moving`() = runTest {
        val network = MutableStateFlow(snapshot("wifi"))
        // The saved resolution is 4K; the viewer picked Auto over it.
        var playing = FollowedSession("s1", PlaybackQualityPair("auto", 40_000), autoPicked = true)
        val replans = follow(network, { playing }) { _, pair -> playing = playing.copy(pair = pair) }

        settle()
        assertEquals(emptyList(), replans)

        network.value = snapshot("cellular", metered = true)
        settle()
        assertEquals(listOf(PlaybackQualityPair("auto", 2_000)), replans)

        network.value = snapshot("wifi")
        settle()
        assertEquals(listOf(PlaybackQualityPair("auto", 2_000), PlaybackQualityPair("auto", 40_000)), replans)
    }

    @Test
    fun `a fixed rung the viewer picked in the player is not overridden`() = runTest {
        val network = MutableStateFlow(snapshot("wifi"))
        // The player reports no followed session once the viewer picks a rung.
        val replans = follow(network, { null })

        network.value = snapshot("cellular", metered = true)
        settle()

        assertEquals(emptyList(), replans)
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
    fun `a settings read that fails is tried again, and following goes on`() = runTest {
        val network = MutableStateFlow(snapshot("wifi"))
        var failingReads = 1
        val flaky = qualityStore(main = main, cellular = cellular) { failingReads-- > 0 }
        var playing = FollowedSession("s1", main)
        val replans = mutableListOf<PlaybackQualityPair>()
        backgroundScope.launch {
            NetworkQualityFollower(network, flaky).follow({ playing }) { _, pair ->
                replans += pair
                playing = FollowedSession("s1", pair)
            }
        }

        network.value = snapshot("cellular", metered = true)
        settle()
        assertEquals(emptyList(), replans, "the read failed")
        advanceTimeBy(NetworkQualityFollower.RETRY_DELAYS_MS[1])
        runCurrent()
        assertEquals(listOf(cellular), replans)

        network.value = snapshot("wifi")
        settle()
        assertEquals(listOf(cellular, main), replans)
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

    @Test
    fun `a newer network supersedes a pending retry`() = runTest {
        val network = MutableStateFlow(snapshot("wifi"))
        val replans = follow(network, { FollowedSession("s1", main) })

        network.value = snapshot("cellular", metered = true)
        settle()
        assertEquals(listOf(cellular), replans)

        // Back on Wi-Fi before the retry: the session already plays its pair.
        network.value = snapshot("wifi")
        advanceTimeBy(10 * 60_000)
        runCurrent()
        assertEquals(listOf(cellular), replans)
    }

    @Test
    fun `a retry stops once the viewer picks a fixed rung`() = runTest {
        val network = MutableStateFlow(snapshot("wifi"))
        var playing: FollowedSession? = FollowedSession("s1", main)
        val replans = follow(network, { playing }) { _, _ -> playing = null }

        network.value = snapshot("cellular", metered = true)
        settle()
        advanceTimeBy(10 * 60_000)
        runCurrent()

        assertEquals(listOf(cellular), replans)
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
        vpn: Boolean = false,
        dataSaver: Boolean = false,
    ) =
        PlaybackNetworkSnapshot(
            connected = true,
            validated = true,
            metered = metered,
            transport = transport,
            cellular = transport == "cellular",
            vpn = vpn,
            dataSaver = dataSaver,
        )

    /**
     * Only the four quality flows answer; anything else fails the test. A
     * read throws while [readFails] says so, as DataStore does on a disk error.
     */
    private fun qualityStore(
        main: PlaybackQualityPair,
        cellular: PlaybackQualityPair,
        readFails: () -> Boolean = { false },
    ): PlayerSettingsStore {
        val unused = Proxy.newProxyInstance(
            PlayerSettingsStore::class.java.classLoader,
            arrayOf(PlayerSettingsStore::class.java),
        ) { _, method, _ -> throw UnsupportedOperationException(method.name) } as PlayerSettingsStore
        fun <T> read(value: T): Flow<T> = flow {
            if (readFails()) throw IOException("settings read failed")
            emit(value)
        }
        return object : PlayerSettingsStore by unused {
            override val preferredQualityFlow = read(main.qualityPreference)
            override val maxBitrateKbpsFlow = read(main.bandwidthCapKbps)
            override val cellularPreferredQualityFlow = read(cellular.qualityPreference)
            override val cellularMaxBitrateKbpsFlow = read(cellular.bandwidthCapKbps)
        }
    }
}
