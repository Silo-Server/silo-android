package org.siloserver.silo.common.direct

import android.content.Context
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import org.siloserver.direct.Action
import org.siloserver.direct.ComparedReading
import org.siloserver.direct.ConnectionPath
import org.siloserver.direct.Intent
import org.siloserver.direct.MediaAuthorization
import org.siloserver.direct.Reading
import org.siloserver.direct.SiloDirectClient
import org.siloserver.direct.Status

/** [DirectClient] over the bundle's [SiloDirectClient]: one call each, nothing decided here. */
internal class BundleDirectClient(private val client: SiloDirectClient) : DirectClient {
    override val statuses: Flow<DirectStatus> = client.statuses.map { it.toDirectStatus() }
    override suspend fun setCapability(document: String) = client.setCapability(document)
    override fun setConnectionPath(path: ConnectionPath) = client.setConnectionPath(path)
    override fun setLocalRoute(active: Boolean) = client.setLocalRoute(active)
    override fun setTicket(enrollId: String, ticket: String, expiresAtUnixMs: Long) = client.setTicket(enrollId, ticket, expiresAtUnixMs)
    override suspend fun enrollFailed(enrollId: String, code: String) = client.enrollFailed(enrollId, code)
    override fun noteIntent(intent: Intent) = client.noteIntent(intent)
    override suspend fun mediaTransport(): DirectAdvice = client.mediaTransport().let { DirectAdvice(it.mediaTransport, it.stop, it.reason?.wire) }
    override suspend fun openPlan(plan: String, bearer: String): DirectRoute =
        client.openPlan(plan, MediaAuthorization(bearer)).let {
            DirectRoute(it.plan, it.planId, it.executor, it.mediaTransport, it.requireHttp11, bundle = it)
        }
    override fun closePlan(route: DirectRoute) = client.closePlan(checkNotNull(route.bundle))
    override fun updateAuthorization(route: DirectRoute, bearer: String) =
        client.updateAuthorization(checkNotNull(route.bundle), MediaAuthorization(bearer))
    override fun dismissAction(actionId: String, planId: String?) = client.dismissAction(actionId, planId)
    override fun sampleFailed(sampleId: String) = client.sampleFailed(sampleId)
    override fun recordReading(reading: Reading) = client.recordReading(reading)
    override suspend fun openProbe(sizeBytes: Long, bearer: String): DirectProbeUrl =
        DirectProbeUrl(client.openProbe(sizeBytes, MediaAuthorization(bearer)).url)
    override fun speedComparison(): DirectSpeedComparison = client.speedComparison().let { pair ->
        DirectSpeedComparison(pair.direct?.toDirectSpeedReading(), pair.regular?.toDirectSpeedReading())
    }
    override fun status(): DirectStatus = client.status().toDirectStatus()
    override suspend fun close() = client.close()

    companion object {
        fun factory(context: Context) = DirectClientFactory { key ->
            BundleDirectClient(SiloDirectClient.create(context.applicationContext, key.baseUrl, key.deviceId, key.storageKey))
        }
    }
}

private fun ComparedReading.toDirectSpeedReading() =
    DirectSpeedReading(reading.kbps, reading.lowerBound, reading.startedUnixMs, ageSeconds)

internal fun Status.toDirectStatus() = DirectStatus(
    engine = engine.wire,
    path = path.wire,
    advice = advice.wire,
    adviceReason = adviceReason.wire,
    facts = facts.map { it.wire },
    actions = actions.map { it.toDirectAction() },
    lowPower = lowPower,
)

private fun Action.toDirectAction(): DirectAction = when (this) {
    is Action.Enroll -> DirectAction.Enroll(id, enrollId, reason, nodeKey, connectionPath)
    is Action.RefreshCapability -> DirectAction.RefreshCapability(id, operation, status)
    is Action.Replan -> DirectPlanAction.Replan(id, planId, mediaTransport, requireHttp11, reason)
    is Action.StopDirectOnly -> DirectPlanAction.StopDirectOnly(id, planId, reason)
    is Action.RegularSample -> DirectPlanAction.RegularSample(id, sampleId, planId, maxBytes, maxMs, requireHttp11)
    is Action.ReopenPlans -> DirectPlanAction.ReopenPlans(id, planIds)
    is Action.Unknown -> DirectAction.Unknown(id, type)
    // A later bundle can add an action type this app does not know: it is skipped.
    else -> DirectAction.Unknown(id, "unrecognized")
}
