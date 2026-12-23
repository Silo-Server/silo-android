package org.siloserver.silo.common.network

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.*
import org.siloserver.silo.network.apiv2.*
import kotlin.test.*

@OptIn(ExperimentalCoroutinesApi::class)
class ServerReachabilityMonitorTest {
    private val good = ApiV2ProbeResult.V2(SystemInfo("test", 2, "digest", SystemInfoLinks("/openapi", "/capabilities")))
    private val bad = ApiV2ProbeResult.Failure(ApiV2ProbeResult.Kind.SERVER_ERROR, 503)
    private val targets = MutableStateFlow<ReachabilityTarget?>(ReachabilityTarget("s", "https://example.invalid", 1))
    private var calls = 0
    private var callbacks = 0
    private var response: suspend () -> ApiV2ProbeResult = { good }
    private fun TestScope.monitor() = ServerReachabilityMonitor(
        probe = { assertEquals(targets.value?.url, it); calls++; response() },
        scope = backgroundScope, captureTarget = { targets.value }, targetChanges = targets,
        nowMs = { testScheduler.currentTime }, onServerReconnected = { callbacks++ },
    )
    @Test fun failuresUseFastCadenceAndOnlySameServerReconnects() = runTest {
        val monitor = monitor(); response = { bad }
        monitor.startForeground(); runCurrent()
        assertEquals(ServerReachabilityStatus.Unreachable, monitor.state.value.status)
        assertFalse(monitor.state.value.canUseServer)
        response = { good }; advanceTimeBy(8_000); runCurrent()
        assertEquals(2, calls); assertEquals(1, callbacks)
        response = { bad }; monitor.retryNow()
        targets.value = ReachabilityTarget("other", "https://other.invalid", 2); runCurrent()
        assertEquals(ServerReachabilityStatus.Unknown, monitor.state.value.status)
        response = { good }; monitor.retryNow(); assertEquals(1, callbacks)
    }
}
