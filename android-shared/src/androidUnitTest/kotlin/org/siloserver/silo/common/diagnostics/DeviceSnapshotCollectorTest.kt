package org.siloserver.silo.common.diagnostics

import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.siloserver.silo.model.diagnostics.DiagnosticsDeviceProvenance
import org.siloserver.silo.model.diagnostics.DiagnosticsDeviceSentinel
import kotlin.test.Test
import kotlin.test.assertEquals

class DeviceSnapshotCollectorTest {
    @Test
    fun inaccessibleAudioProbeReportsUnknownWithoutDiscardingOtherSections() {
        val collector = DeviceSnapshotCollector(
            probe = DeniedAudioProbe,
            nowRfc3339 = { CAPTURED_AT },
        )

        val snapshot = collector.capture(DiagnosticsDeviceProvenance.PRE_FAILURE)

        assertEquals("NVIDIA", snapshot.identity.jsonObject.getValue("manufacturer").jsonPrimitive.content)
        assertEquals("Shield", snapshot.identity.jsonObject.getValue("model").jsonPrimitive.content)
        assertEquals(DiagnosticsDeviceSentinel.UNKNOWN.wireValue, snapshot.audio.jsonPrimitive.content)
        assertEquals("ethernet", snapshot.network.jsonObject.getValue("transport").jsonPrimitive.content)
        assertEquals(CAPTURED_AT, snapshot.capturedAt)
        assertEquals(DiagnosticsDeviceProvenance.PRE_FAILURE, snapshot.provenance)
    }

    private object DeniedAudioProbe : DiagnosticsDeviceProbe {
        override fun identity() = DiagnosticsIdentitySnapshot(
            manufacturer = "NVIDIA",
            model = "Shield",
            device = "foster",
            osRelease = "16",
            sdkInt = 36,
            formFactor = "tv",
            buildFingerprintHash = "a".repeat(32),
        )

        override fun display(): DiagnosticsDisplaySnapshot? = null

        override fun audio(): DiagnosticsAudioSnapshot = throw SecurityException("denied")

        override fun codecs(): List<DiagnosticsCodecSnapshot>? = null

        override fun network() = DiagnosticsNetworkSnapshot(
            connected = true,
            validated = true,
            metered = false,
            transport = "ethernet",
        )
    }

    private companion object {
        const val CAPTURED_AT = "2026-07-22T12:34:56.000Z"
    }
}
