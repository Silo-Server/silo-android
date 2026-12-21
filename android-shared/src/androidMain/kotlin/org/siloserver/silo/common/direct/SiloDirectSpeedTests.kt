package org.siloserver.silo.common.direct

import kotlinx.coroutines.CancellationException
import org.siloserver.direct.Reading
import org.siloserver.silo.common.player.probe.DirectSpeedTests
import org.siloserver.silo.network.AuthScopeSnapshot

/**
 * [DirectSpeedTests] through the process's coordinator, whichever is
 * installed when a test asks ([coordinator]). The probe's media
 * authorization is [bearer]'s token for the test's own identity.
 */
class SiloDirectSpeedTests(
    private val coordinator: () -> SiloDirectCoordinator?,
    private val comparisons: DirectRouteComparisonStore,
    private val bearer: suspend (AuthScopeSnapshot) -> String?,
) : DirectSpeedTests {
    override suspend fun runsDirectLeg(scope: AuthScopeSnapshot): Boolean =
        coordinator()?.runsDirectSpeedLeg(scope) == true

    override fun lacksRouteComparison(scope: AuthScopeSnapshot, network: String): Boolean {
        val accountId = scope.accountId ?: return false
        return coordinator() != null && comparisons.current(accountId, network) == null
    }

    override suspend fun hasDirectPath(scope: AuthScopeSnapshot, waits: Boolean): Boolean =
        coordinator()?.hasDirectPathToMeasure(scope, waits) == true

    override fun recordRouteComparison(scope: AuthScopeSnapshot, network: String, comparison: DirectRouteComparison) {
        scope.accountId?.let { comparisons.record(it, network, comparison) }
    }

    override suspend fun openProbe(scope: AuthScopeSnapshot, sizeBytes: Long): DirectProbeOpening {
        val owner = coordinator() ?: return DirectProbeOpening.NoLeg
        val token = try {
            bearer(scope)?.takeIf(String::isNotBlank)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        } ?: return DirectProbeOpening.Failed
        return owner.openSpeedProbe(scope, sizeBytes, token)
    }

    override suspend fun record(scope: AuthScopeSnapshot, reading: Reading) {
        coordinator()?.recordSpeedReading(scope, reading)
    }

    override suspend fun recordDirect(binding: DirectBinding, reading: Reading): Boolean =
        coordinator()?.recordReading(binding, reading) == true

    override fun comparison(): DirectSpeedComparison? = coordinator()?.speedComparison()

    override fun clientKey(): String? = coordinator()?.speedClientKey()
}
