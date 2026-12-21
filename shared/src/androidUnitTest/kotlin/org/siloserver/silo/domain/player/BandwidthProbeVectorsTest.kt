package org.siloserver.silo.domain.player

import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * Replays the server's speed test vectors (`probe_cases` in
 * `docs/design/schemas/buffering-quality/v1/vectors.json`, vendored unchanged)
 * against [SpeedTestMeter]. Web and Apple replay the same cases.
 */
class BandwidthProbeVectorsTest {

    private val vectors: JsonObject by lazy { bufferingQualityVectors() }

    @Test
    fun constantsMatchTheVendoredVectors() {
        val constants = vectors.getValue("probe_constants").jsonObject
        fun long(name: String) = constants.getValue(name).jsonPrimitive.long
        assertEquals(SpeedTestMeter.WINDOW_MS, long("PROBE_WINDOW_MS"))
        assertEquals(SpeedTestMode.QUICK.requestBytes, long("QUICK_PROBE_BYTES"))
        assertEquals(SpeedTestMode.QUICK.maxMs, long("QUICK_PROBE_MAX_MS"))
        assertEquals(SpeedTestMode.QUICK.settleWindows.toLong(), long("QUICK_SETTLE_WINDOWS"))
        assertEquals(SpeedTestMode.ACCURATE.requestBytes, long("ACCURATE_PROBE_BYTES"))
        assertEquals(SpeedTestMode.ACCURATE.maxMs, long("ACCURATE_PROBE_MAX_MS"))
        assertEquals(SpeedTestMode.ACCURATE.settleWindows.toLong(), long("ACCURATE_SETTLE_WINDOWS"))
        assertEquals(SpeedTestMeter.FIRST_BYTE_DEADLINE_MS, long("PROBE_FIRST_BYTE_DEADLINE_MS"))
        assertEquals(SpeedTestMeter.MIN_KBPS.toLong(), long("MIN_PROBE_KBPS"))
        assertEquals(SpeedTestMeter.MAX_KBPS.toLong(), long("MAX_PROBE_KBPS"))
    }

    @Test
    fun aCustomDeadlineCountsOnlyCompleteWindowsAndStopsEvenBetweenThem() {
        for (limit in listOf(1_000L, 1_250L)) {
            val meter = SpeedTestMeter(SpeedTestMode.ACCURATE, null, SpeedTestLimits(10_000_000, limit))
            meter.onBytes(0, 500_000)
            meter.onBytes(500, 1_000_000)
            meter.onBytes(1_000, 2_000_000)
            meter.onBytes(limit, 3_000_000)
            assertEquals(limit, meter.stopAtMs)
            meter.onBytes(1_300, 4_000_000)
            meter.advanceTo(1_500)
            assertEquals(SpeedTestResult(16_000, lowerBound = false, bytes = 1_000_000, durationMs = 500), meter.result())
        }
    }

    @Test
    fun advancingPastTheDeadlineCannotReachTheQuickTargetInAPartialWindow() {
        val meter = SpeedTestMeter(SpeedTestMode.QUICK, 20_000, SpeedTestLimits(10_000_000, 1_250))
        meter.onBytes(500, 1_000_000)
        meter.onBytes(1_000, 2_000_000)
        meter.advanceTo(1_500)
        assertEquals(1_250, meter.stopAtMs)
        assertEquals(SpeedTestResult(16_000, lowerBound = false, bytes = 1_000_000, durationMs = 500), meter.result())
    }

    @Test
    fun everyCaseReplays() {
        val cases = vectors.getValue("probe_cases").jsonArray.map { it.jsonObject }
        assertTrue(cases.isNotEmpty(), "vectors.json has no probe_cases")
        val failures = mutableListOf<String>()
        for (case in cases) {
            val name = case.getValue("name").jsonPrimitive.content
            try {
                replay(case)
            } catch (e: Throwable) {
                failures += "$name: ${e.message ?: e::class.simpleName}"
            }
        }
        if (failures.isNotEmpty()) {
            fail("${failures.size} of ${cases.size} probe cases failed:\n" + failures.joinToString("\n"))
        }
    }

    private fun replay(case: JsonObject) {
        val mode = when (val mode = case.getValue("mode").jsonPrimitive.content) {
            "quick" -> SpeedTestMode.QUICK
            "accurate" -> SpeedTestMode.ACCURATE
            else -> fail("unknown mode $mode")
        }
        val target = case["target_kbps"]?.takeIf { it !is JsonNull }?.jsonPrimitive?.int
        val meter = SpeedTestMeter(mode, target)
        for (chunk in case.getValue("chunks").jsonArray) {
            val (at, bytes) = chunk.jsonArray.map { it.jsonPrimitive.long }
            meter.onBytes(at, bytes)
        }
        val end = case["end"]?.takeIf { it !is JsonNull }?.jsonPrimitive?.long
        // Absent, the transfer ran past the test's limit.
        if (end != null) meter.onEnd(end) else meter.advanceTo(mode.maxMs)

        val expect = case.getValue("expect")
        val result = meter.result()
        if (expect is JsonNull) {
            assertEquals(null, result, "expected no measurement")
            return
        }
        val expected = expect.jsonObject
        assertEquals(
            SpeedTestResult(
                kbps = expected.getValue("kbps").jsonPrimitive.int,
                lowerBound = expected.getValue("lower_bound").jsonPrimitive.boolean,
                bytes = expected.getValue("bytes").jsonPrimitive.long,
                durationMs = expected.getValue("duration_ms").jsonPrimitive.int,
            ),
            result,
        )
        assertEquals(expected.getValue("stop").jsonPrimitive.long, meter.stopAtMs, "stop")
    }
}
