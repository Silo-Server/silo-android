package org.siloserver.silo.common.direct

import android.content.Context
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import org.siloserver.direct.Action
import org.siloserver.direct.ConnectionPath
import org.siloserver.direct.Intent
import org.siloserver.direct.SiloDirectClient
import org.siloserver.direct.Status

/** [DirectClient] over the bundle's [SiloDirectClient]. */
internal class BundleDirectClient(private val client: SiloDirectClient) : DirectClient {
    override val statuses: Flow<DirectStatus> = client.statuses.map { it.toDirectStatus() }
    override suspend fun setCapability(document: String) = client.setCapability(document)
    override fun setConnectionPath(path: ConnectionPath) = client.setConnectionPath(path)
    override fun setLocalRoute(active: Boolean) = client.setLocalRoute(active)
    override fun setTicket(enrollId: String, ticket: String, expiresAtUnixMs: Long) = client.setTicket(enrollId, ticket, expiresAtUnixMs)
    override suspend fun enrollFailed(enrollId: String, code: String) = client.enrollFailed(enrollId, code)
    override fun noteIntent(intent: Intent) = client.noteIntent(intent)
    override suspend fun close() = client.close()

    companion object {
        fun factory(context: Context) = DirectClientFactory { key ->
            BundleDirectClient(SiloDirectClient.create(context.applicationContext, key.baseUrl, key.deviceId, key.storageKey))
        }
    }
}

internal fun Status.toDirectStatus() = DirectStatus(
    engine = engine.wire,
    path = path.wire,
    advice = advice.wire,
    adviceReason = adviceReason.wire,
    facts = facts.map { it.wire },
    actions = actions.map { it.toDirectAction() },
)

private fun Action.toDirectAction(): DirectAction = when (this) {
    is Action.Enroll -> DirectAction.Enroll(id, enrollId, reason, nodeKey, connectionPath)
    is Action.RefreshCapability -> DirectAction.RefreshCapability(id, operation, status)
    is Action.Replan -> DirectAction.PlanBound(id, "replan", this)
    is Action.StopDirectOnly -> DirectAction.PlanBound(id, "stop_direct_only", this)
    is Action.RegularSample -> DirectAction.PlanBound(id, "regular_sample", this)
    is Action.ReopenPlans -> DirectAction.PlanBound(id, "reopen_plans", this)
    is Action.Unknown -> DirectAction.Unknown(id, type)
    // A later bundle can add an action type this app does not know: it is skipped.
    else -> DirectAction.Unknown(id, "unrecognized")
}
