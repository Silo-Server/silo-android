package org.siloserver.silo.common.player

/**
 * Buffering policy derived from what the player can observe. There is no user
 * setting and no server-supplied mode: the numbers follow from the device and
 * the stream.
 */
data class PlaybackBufferPolicy(
    val minBufferMs: Int,
    val maxBufferMs: Int,
    val bufferForPlaybackMs: Int,
    val bufferForPlaybackAfterRebufferMs: Int,
    /**
     * [bufferForPlaybackMs] for a server transcode. A transcoder that has just
     * started stays only a little ahead of real time, so a start on the
     * direct-play cushion would stall again within seconds.
     */
    val transcodeBufferForPlaybackMs: Int = bufferForPlaybackMs,
    val targetBufferBytes: Int,
    val prioritizeTimeOverSizeThresholds: Boolean,
    /** Process ART heap limit in bytes, or 0 when unknown. Used for Dolby Vision heap reserve. */
    val heapLimitBytes: Long = 0L,
) {
    init {
        require(maxBufferMs - minBufferMs == MAX_LOAD_IDLE_MS) {
            "idle window must be exactly MAX_LOAD_IDLE_MS; maxBufferMs is derived, never written by hand"
        }
    }

    companion object {
        /**
         * How long the load control may stop reading the socket, in MEDIA
         * time.
         *
         * DefaultLoadControl fills to maxBufferMs, then requests nothing until
         * the buffer drains below minBufferMs — so the gap between them is
         * literally how long the connection sits idle, in the player's media
         * clock. Upstream proxies close an idle response body based on WALL
         * CLOCK time: nginx's send_timeout defaults to 60s. The old
         * hand-written 50s/120s pair left a 70s gap and dropped the connection
         * every time the buffer filled on a long direct-play file.
         *
         * Those two clocks only agree at 1.0x. DefaultLoadControl scales
         * minBufferUs for speeds ABOVE 1.0, but not below it, and the UI
         * offers rates down to [SLOWEST_PLAYBACK_SPEED] (0.5x, see
         * SPEED_PRESETS in TvAudiobookSpeedPanel.kt and the clamp in
         * AudiobookSpeedSheet.kt) for audiobooks, which share this load
         * control. At 0.5x, one media-time second of idle window takes two
         * wall-clock seconds to elapse — so a naive 30s media-time window
         * becomes 60s of wall clock, exactly nginx's default send_timeout,
         * with zero margin.
         *
         * 15_000 is that same 30s wall-clock budget scaled down by the
         * slowest rate (30_000 * SLOWEST_PLAYBACK_SPEED = 15_000): at 0.5x it
         * stretches back out to 30s of wall clock, half of
         * ASSUMED_PROXY_SEND_TIMEOUT_MS, so the window holds at every speed
         * the UI offers, not just 1.0x.
         *
         * maxBufferMs is therefore never written by hand; it is always
         * minBufferMs + this. Depth can grow without ever widening the window.
         */
        const val MAX_LOAD_IDLE_MS = 15_000

        /**
         * The slowest rate the UI lets a viewer select (see SPEED_PRESETS in
         * TvAudiobookSpeedPanel.kt and the 0.5f..3.0f clamp in
         * AudiobookSpeedSheet.kt). Named so the derivation of
         * MAX_LOAD_IDLE_MS above isn't a bare magic number.
         */
        const val SLOWEST_PLAYBACK_SPEED = 0.5

        /** The timeout MAX_LOAD_IDLE_MS is chosen to stay clear of. */
        const val ASSUMED_PROXY_SEND_TIMEOUT_MS = 60_000

        /** Never buffer less than this, however constrained the device. */
        const val MIN_DEPTH_MS = 20_000

        /**
         * Never buffer more than this even when memory allows. Past a few
         * minutes we are mostly prefetching content the viewer may seek away
         * from — wasted bandwidth, and wasted allowance on mobile data.
         */
        const val MAX_DEPTH_MS = 180_000

        /** Start cushion for direct play and server remux. */
        private const val START_MS = 500

        /** Start cushion for a server transcode; see [transcodeBufferForPlaybackMs]. */
        private const val TRANSCODE_START_MS = 1_500

        /**
         * After a stall the viewer is watching a spinner, so the cushion we
         * rebuild before resuming is deliberately small.
         */
        const val REBUFFER_MS = 5_000

        fun forConditions(
            deviceProfile: PlaybackBufferDeviceProfile = PlaybackBufferDeviceProfile.Unknown,
        ): PlaybackBufferPolicy {
            val depthMs = MAX_DEPTH_MS
            return PlaybackBufferPolicy(
                minBufferMs = depthMs,
                maxBufferMs = depthMs + MAX_LOAD_IDLE_MS,
                bufferForPlaybackMs = START_MS,
                bufferForPlaybackAfterRebufferMs = REBUFFER_MS,
                transcodeBufferForPlaybackMs = TRANSCODE_START_MS,
                targetBufferBytes = memoryBudgetBytes(deviceProfile),
                prioritizeTimeOverSizeThresholds = false,
                heapLimitBytes = deviceProfile.heapLimitMb.toLong().coerceAtLeast(0L) * MIB,
            )
        }

        /**
         * The byte ceiling this device can afford. SiloLoadControl sizes the
         * real target from the stream's bitrate and clamps it to this.
         *
         * This is a fraction of the process's actual ART heap limit rather than
         * a pick from fixed tiers. A fixed tier either starves a small-heap
         * device (a flat 48 MiB floor is half of a 96 MB heap — a real OOM
         * risk) or leaves a large-heap device's headroom unused. Scaling with
         * [PlaybackBufferDeviceProfile.heapLimitMb] keeps the budget
         * proportionate at both ends without hand-picking where the tier
         * boundaries should sit.
         *
         * The fraction is half the heap, not a quarter. Measured hardware:
         * without `largeHeap` the NVIDIA Shield reports 192 MB and the Google
         * TV Streamer reports 384 MB, and neither is flagged low-RAM. Half the
         * heap gives a standard 192 MB heap 96 MiB and 384–512 MB heaps the
         * 192 MiB ceiling.
         *
         * ART's heap limit does not cover native MediaCodec, Surface/GPU, or
         * subtitle memory, and some 1–1.5 GB TV sticks are not flagged
         * `isLowRamDevice` even when granted `largeHeap`. When physical RAM is
         * known, also bound the budget to [PHYSICAL_RAM_BUDGET_DIVISOR] (1/10)
         * of total RAM so constrained boxes stay out of LMK pressure while
         * 3–4 GB boxes (Shield, Streamer) still reach the 192 MiB cap.
         */
        internal fun memoryBudgetBytes(deviceProfile: PlaybackBufferDeviceProfile): Int {
            val proportionalBytes =
                if (deviceProfile.heapLimitMb > 0) {
                    deviceProfile.heapLimitMb.toLong() * MIB / MEMORY_BUDGET_HEAP_DIVISOR
                } else {
                    null
                }
            val physicalRamCapBytes =
                if (deviceProfile.totalRamBytes > 0L) {
                    (deviceProfile.totalRamBytes / PHYSICAL_RAM_BUDGET_DIVISOR).coerceAtLeast(1L)
                } else {
                    null
                }

            if (deviceProfile.isLowRamDevice || deviceProfile.heapLimitMb <= 0) {
                // A flat 24 MiB is the conservative fallback for a heap size
                // we don't trust at all (unknown, or explicitly flagged
                // low-RAM). When heapLimitMb or physical RAM IS known, take the
                // smallest bound so the fallback only ever tightens the budget,
                // never loosens it.
                return listOfNotNull(
                    LOW_RAM_MEMORY_BUDGET_BYTES.toLong(),
                    proportionalBytes,
                    physicalRamCapBytes,
                ).min().toInt()
            }
            val boundedBytes = listOfNotNull(
                checkNotNull(proportionalBytes),
                physicalRamCapBytes,
            ).min()
            return boundedBytes
                .coerceIn(MIN_MEMORY_BUDGET_BYTES.toLong(), MAX_MEMORY_BUDGET_BYTES.toLong())
                .toInt()
        }

        private const val MIB = 1024 * 1024

        /** The budget is this fraction (1/2) of the process heap — see [memoryBudgetBytes]. */
        private const val MEMORY_BUDGET_HEAP_DIVISOR = 2L

        /**
         * Physical-RAM guard: cap the allocator budget to 1/10 of total RAM
         * when reported so `largeHeap` on a 1–1.5 GB TV box cannot crowd out
         * native decoders and graphics surfaces.
         */
        private const val PHYSICAL_RAM_BUDGET_DIVISOR = 10L

        /** Never budget less than this, however small the heap. */
        private const val MIN_MEMORY_BUDGET_BYTES = 16 * MIB

        /** Never budget more than this even on a very large heap. */
        private const val MAX_MEMORY_BUDGET_BYTES = 192 * MIB

        /**
         * Fixed fallback for devices that report no usable heap size, or that
         * flag themselves as low-RAM outright — conservative rather than
         * proportional, since half of an unknown heap is not a number worth
         * trusting. When heapLimitMb is known, this is only a ceiling on the
         * proportional share (see [memoryBudgetBytes]), not a value handed out
         * regardless of what the device actually reports.
         */
        private const val LOW_RAM_MEMORY_BUDGET_BYTES = 24 * MIB
    }
}

data class PlaybackBufferDeviceProfile(
    /** Process ART heap limit in MiB (from `Runtime.maxMemory()`, falling back to `memoryClass`). */
    val heapLimitMb: Int,
    val isLowRamDevice: Boolean,
    /** Total physical RAM in bytes (from `ActivityManager.MemoryInfo.totalMem`), or 0 if unknown. */
    val totalRamBytes: Long = 0L,
) {
    companion object {
        val Unknown = PlaybackBufferDeviceProfile(
            heapLimitMb = 0,
            isLowRamDevice = false,
            totalRamBytes = 0L,
        )
    }
}

/**
 * Derives a [PlaybackBufferDeviceProfile] from the process's actual ART heap
 * ceiling (`Runtime.maxMemory()`) with `ActivityManager.memoryClass` as a
 * fallback when the runtime limit is unavailable or unbounded.
 */
internal fun resolvePlaybackBufferDeviceProfile(
    runtimeMaxMemoryBytes: Long,
    memoryClassMb: Int,
    isLowRamDevice: Boolean,
    totalRamBytes: Long = 0L,
): PlaybackBufferDeviceProfile {
    val runtimeLimitMb = if (runtimeMaxMemoryBytes in 1L until Long.MAX_VALUE) {
        (runtimeMaxMemoryBytes / (1024L * 1024L))
            .coerceAtMost(Int.MAX_VALUE.toLong())
            .toInt()
            .takeIf { it > 0 }
    } else {
        null
    }
    return PlaybackBufferDeviceProfile(
        heapLimitMb = runtimeLimitMb ?: memoryClassMb.coerceAtLeast(0),
        isLowRamDevice = isLowRamDevice,
        totalRamBytes = totalRamBytes.coerceAtLeast(0L),
    )
}
