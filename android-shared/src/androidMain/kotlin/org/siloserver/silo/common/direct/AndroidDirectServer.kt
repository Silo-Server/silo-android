package org.siloserver.silo.common.direct

import org.siloserver.direct.ConnectionPath
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.network.DurableLoginAuthority
import org.siloserver.silo.network.DurableLoginAuthorityProvider
import org.siloserver.silo.network.api.ServerIdentityProbe
import org.siloserver.silo.network.apiv2.DirectConnectionsV2Api
import org.siloserver.silo.repository.SignOutTarget

/**
 * The Direct connections calls under the account's own durable login. A TV
 * playing under a phone's borrowed identity has none to give
 * ([DurableLoginAuthorityProvider.snapshotDurableLoginAuthority] is null then),
 * so the call waits instead of going out under the phone's account.
 */
internal class AndroidDirectServer(
    private val api: DirectConnectionsV2Api,
    private val authorities: DurableLoginAuthorityProvider,
    /** Probes the saved server [entryId]'s address for its `server_id` and records it; null for an unknown entry. */
    private val probeIdentity: suspend (entryId: String) -> ServerIdentityProbe?,
) : DirectServer {
    override suspend fun capability(account: DirectAccount): CapabilityAnswer {
        val scope = authorityOf(account)?.scope ?: return CapabilityAnswer.NoLogin
        return capabilityAnswerOf(api.capability(scope))
    }

    override suspend fun enroll(account: DirectAccount, nodeKey: String, connectionPath: ConnectionPath): EnrollAnswer {
        val scope = authorityOf(account)?.scope ?: return EnrollAnswer.NoLogin
        return enrollAnswerOf(api.enroll(scope, nodeKey, connectionPath.wire))
    }

    override suspend fun withdraw(account: DirectAccount, signOutTarget: SignOutTarget?): WithdrawAnswer {
        // DELETE names the device, so even another login of the same saved
        // account must never be used for an earlier sign-out.
        val authority = authorityOf(account) ?: return WithdrawAnswer.NOT_SENT
        val scope = authority.scope
        if (signOutTarget?.isSavedLogin(scope.serverId, scope.accountId, authority.loginId) != true) return WithdrawAnswer.NOT_SENT
        // The pinned scope's credential epoch also guards the later bearer read in SiloAuthPlugin.
        return if (api.withdraw(scope) is ApiResult.Success) WithdrawAnswer.DONE else WithdrawAnswer.REFUSED
    }

    override suspend fun identify(account: DirectAccount): IdentityAnswer = when (probeIdentity(account.entryId)) {
        is ServerIdentityProbe.Identity -> IdentityAnswer.RECORDED
        ServerIdentityProbe.UnsupportedServer -> IdentityAnswer.UNSUPPORTED
        ServerIdentityProbe.Unreachable, null -> IdentityAnswer.UNKNOWN
    }

    override suspend fun isOwnLogin(account: DirectAccount): Boolean = authorityOf(account) != null

    override suspend fun hasReplacementLogin(account: DirectAccount, retired: SignOutTarget): Boolean {
        val active = authorityOf(account) ?: return false
        return retired.isReplacementLogin(active.scope.serverId, active.scope.accountId, active.loginId)
    }

    /** The durable login of [account], when it is the one in use. */
    private suspend fun authorityOf(account: DirectAccount): DurableLoginAuthority? =
        authorities.snapshotDurableLoginAuthority()?.takeIf { isAccountLogin(it.scope, account) }
}
