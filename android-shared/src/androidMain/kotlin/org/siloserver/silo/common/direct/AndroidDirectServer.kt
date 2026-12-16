package org.siloserver.silo.common.direct

import org.siloserver.direct.ConnectionPath
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.network.AuthScopeSnapshot
import org.siloserver.silo.network.DurableLoginAuthorityProvider
import org.siloserver.silo.network.apiv2.DirectConnectionsV2Api

/**
 * The Direct connections calls under the account's own durable login. A TV
 * playing under a phone's borrowed identity has none to give
 * ([DurableLoginAuthorityProvider.snapshotDurableLoginAuthority] is null then),
 * so the call waits instead of going out under the phone's account.
 */
internal class AndroidDirectServer(
    private val api: DirectConnectionsV2Api,
    private val authorities: DurableLoginAuthorityProvider,
) : DirectServer {
    override suspend fun capability(account: DirectAccount): CapabilityAnswer {
        val scope = loginOf(account) ?: return CapabilityAnswer.NoLogin
        return capabilityAnswerOf(api.capability(scope))
    }

    override suspend fun enroll(account: DirectAccount, nodeKey: String, connectionPath: ConnectionPath): EnrollAnswer {
        val scope = loginOf(account) ?: return EnrollAnswer.NoLogin
        return enrollAnswerOf(api.enroll(scope, nodeKey, connectionPath.wire))
    }

    override suspend fun withdraw(account: DirectAccount): Boolean {
        val scope = loginOf(account) ?: return false
        return api.withdraw(scope) is ApiResult.Success
    }

    /** The durable login of [account], when it is the one in use. */
    private suspend fun loginOf(account: DirectAccount): AuthScopeSnapshot? =
        authorities.snapshotDurableLoginAuthority()?.scope?.takeIf {
            it.serverId == account.entryId && (it.accountId == null || it.accountId == account.localAccountId)
        }
}
