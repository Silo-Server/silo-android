package org.siloserver.silo.common.player

import org.siloserver.silo.common.player.audio.TrueHdPreroll
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SiloLoadControlTest {
    @Test
    fun directTrueHdWaitsForTheTrackToFillOrPushBackButNeverIndefinitely() {
        var capacity = 765_625
        val track = TrueHdPreroll { capacity }
        track.wrote(264_744, consumed = true)
        assertTrue(track.shouldWait(100))
        track.wrote(140_610, consumed = true)
        assertTrue(track.shouldWait(600))
        track.wrote(360_271, consumed = true)
        capacity = 1_048_576
        assertTrue(track.shouldWait(700))
        track.wrote(282_951, consumed = true)
        assertFalse(track.shouldWait(800))

        val shortWrite = TrueHdPreroll { 765_625 }
        shortWrite.wrote(700_000, consumed = false)
        assertFalse(shortWrite.shouldWait(100))

        val stalled = TrueHdPreroll { 765_625 }
        assertTrue(stalled.shouldWait(100))
        assertFalse(stalled.shouldWait(2_100))
    }

    @Test
    fun parallelRangesLeaveRoomForThePlayerBeforeTracksAreKnown() {
        fun fits(heap: Int, lowRam: Boolean = false) =
            PlaybackBufferPolicy.forConditions(PlaybackBufferDeviceProfile(heap, lowRam)).canBufferParallelRanges()

        assertFalse(fits(512, lowRam = true))
        assertFalse(fits(128))
        assertTrue(fits(192))
        assertTrue(fits(512))
    }

    @Test
    fun dolbyVisionUsesFixedHeapReserveWhenHeapLimitIsKnown() {
        val mib = 1024 * 1024
        val cases = listOf(
            // (heapLimitMb, baseBudgetMb, expectedBudgetMb)
            Triple(96L, 48, 24),    // Small non-low-RAM heap: keeps legacy halved budget
            Triple(128L, 64, 32),   // 128 MiB phone heap: keeps legacy 32 MiB without regressing to 16 MiB
            Triple(192L, 96, 48),   // Legacy Shield 192 MiB heap: keeps 48 MiB (#563 OOM fix)
            Triple(256L, 128, 112), // 256 MiB heap: leaves 144 MiB reserve
            Triple(384L, 192, 192), // Google TV Streamer 384 MiB heap: full cap, 192 MiB reserve
            Triple(512L, 192, 192), // Shield TV largeHeap 512 MiB: full cap, 320 MiB reserve
            Triple(512L, 140, 140), // Physical-RAM-capped 1.5 GiB box: never exceeds base budget
            Triple(96L, 24, 16),    // Low-RAM 96 MiB heap: hits floor
        )
        for ((heapMb, baseMb, expectedMb) in cases) {
            assertEquals(
                "heap=${heapMb}MiB base=${baseMb}MiB",
                expectedMb * mib,
                playbackBufferBudgetBytes(
                    baseBudgetBytes = baseMb * mib,
                    hasDolbyVision = true,
                    minimumBytes = SiloLoadControl.MIN_TARGET_BUFFER_BYTES,
                    heapLimitBytes = heapMb * mib.toLong(),
                ),
            )
        }
    }

    @Test
    fun `known audio cannot hide an unknown high bitrate video track`() {
        val selected =
            resolveBufferSizingBitrate(
                listOf(
                    BufferSizingTrackBitrates(384_000, 384_000, 100_000_000L),
                    BufferSizingTrackBitrates(-1, -1, 100_000_000L),
                ),
            ).bitrateBps

        assertEquals(100_384_000L, selected)
    }

    @Test
    fun `composed sizing derives depth from the budget and sizes bytes just under the ceiling`() {
        // A 40 Mbps stream on a 48 MiB budget cannot hold the 180s the policy
        // asks for; the budget-derived depth (~8.75s, once the overhead
        // margin is accounted for) is neither the request nor the 20s floor.
        // The resulting byte target is sized from that depth and lands at or
        // just under the budget — not the (distinct) fallback — which is
        // exactly what proves the depth actually determines the bytes,
        // rather than both overshooting and clamping to the same ceiling
        // regardless of which depth was used.
        val budgetBytes = 48 * 1024 * 1024
        val fallbackBytes = 30 * 1024 * 1024 // distinct from budgetBytes: catches a maximumBytes mix-up
        val result =
            computeBufferSizing(
                selectedBitrateBps = 40_000_000L,
                desiredDepthMs = PlaybackBufferPolicy.MAX_DEPTH_MS,
                minimumDepthMs = PlaybackBufferPolicy.MIN_DEPTH_MS,
                budgetBytes = budgetBytes,
                minimumBytes = SiloLoadControl.MIN_TARGET_BUFFER_BYTES,
                unknownBitrateFallbackBytes = fallbackBytes,
            )

        assertEquals("depth should be the honest budget-derived value", 8_753, result.depth.ms)
        assertTrue(
            "byte target ${result.target.bytes} should not exceed the budget $budgetBytes",
            result.target.bytes <= budgetBytes,
        )
        assertTrue(
            "byte target ${result.target.bytes} should land just under the budget, not clamp to it",
            result.target.bytes > budgetBytes - (budgetBytes / 50),
        )
    }

    @Test
    fun `composed sizing keeps the budget authoritative when it is below the nominal byte floor`() {
        // MIN_TARGET_BUFFER_BYTES and the policy's memory floor are both
        // 16 MiB today, so nothing on shipping hardware reaches this case.
        // A future change to either constant could separate them, and the
        // relation must then be restored by lowering the floor, not raising
        // the ceiling: a device allowed 8 MiB must get 8 MiB, not the 16 MiB
        // floor its heap cannot hold. Both a known and an unknown bitrate are
        // exercised, since the unknown path routes a caller-supplied fallback
        // that is itself larger than the budget here.
        val budgetBytes = 8 * 1024 * 1024

        for (bitrate in listOf(6_000_000L, null)) {
            val result =
                computeBufferSizing(
                    selectedBitrateBps = bitrate,
                    desiredDepthMs = PlaybackBufferPolicy.MAX_DEPTH_MS,
                    minimumDepthMs = PlaybackBufferPolicy.MIN_DEPTH_MS,
                    budgetBytes = budgetBytes,
                    minimumBytes = SiloLoadControl.MIN_TARGET_BUFFER_BYTES,
                    unknownBitrateFallbackBytes = 40 * 1024 * 1024,
                )

            assertTrue(
                "byte target ${result.target.bytes} exceeded the budget $budgetBytes at bitrate $bitrate",
                result.target.bytes <= budgetBytes,
            )
        }
    }

    // A 91 Mbps Dolby Vision remux with DTS-HD passthrough on a Shield: the
    // halved byte target stopped loading before the 2.25 MB AudioTrack was
    // full, so audio never started and the position never moved.
    @Test
    fun `a playing player whose position does not move is stalled after the grace period`() {
        val guard = StalledStartLoadGuard(stallMs = 1_000L)

        assertFalse(guard.isStalled(nowMs = 0L, isPlaying = true, playbackPositionUs = 0L))
        assertFalse(guard.isStalled(nowMs = 999L, isPlaying = true, playbackPositionUs = 0L))
        assertTrue(guard.isStalled(nowMs = 1_000L, isPlaying = true, playbackPositionUs = 0L))
    }
}
