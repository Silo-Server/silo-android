package org.siloserver.silo.common.sync

import kotlinx.serialization.json.JsonObject
import kotlinx.coroutines.withTimeoutOrNull
import org.siloserver.silo.common.pairing.CompanionPairingServer
import org.siloserver.silo.model.auth.User
import org.siloserver.silo.model.server.AccountEntry
import org.siloserver.silo.network.AuthScopeSnapshot
import org.siloserver.silo.network.IdentityTransitionBarrier
import org.siloserver.silo.network.ServerRegistry
import org.siloserver.silo.network.TokenManager

/** Local navigation only. Incoming links always use their validated request. */
enum class SyncEntry { Settings, Accounts, Devices, Join, Receive, Transferred, More, Enroll, Restore }

/** Each successful introduction activates its login. Restore the previous choice
 * or the first successful login unless another action changed the active account. */
internal fun restoreSelection(
    previous: AccountEntry?,
    connected: List<AccountEntry>,
    current: AccountEntry?,
    accounts: List<AccountEntry>,
): AccountEntry? {
    if (current == null || current != connected.lastOrNull()) return null
    val candidates = listOfNotNull(previous?.takeUnless { it.needsSignIn }) + connected
    return candidates.firstOrNull { choice ->
        accounts.any { it.localAccountId == choice.localAccountId && it.serverId == choice.serverId &&
            it.serverUserId == choice.serverUserId && !it.needsSignIn }
    }?.takeUnless { it.localAccountId == current.localAccountId }
}

internal data class TvAccess(val confirmed: List<String>, val uncertain: List<String>)

/** Receipts are private to the approving phone. A cleanup reference on its
 * own (including an older or imported one) cannot prove installation. */
internal fun JsonObject.tvAccess(
    device: JsonObject,
    doc: JsonObject,
    accounts: List<SyncAccount>,
    saved: List<SyncAccount>,
): TvAccess {
    val id = device.str("id")
    val receipts = member("tv_receipts", id)?.rows("bindings").orEmpty()
    val recovery = member("pending_tv_inboxes", id)?.rows("confirmed").orEmpty()
    val confirmed = mutableListOf<String>()
    val uncertain = mutableListOf<String>()
    for (ref in device.rows("tv_bindings")) {
        val server = ref.str("server_id")
        val user = ref.str("account_id")
        val join = ref.str("join_id")
        if (join != EARLIEST && doc.server(server)?.account(user)?.joinAt() != join) continue
        val receipt = receipts.singleOrNull { JsonObject(it - "label" - "state") == ref }
        if (receipt?.optional("state") == "failed") continue
        val pending = recovery.singleOrNull { JsonObject(it - "label") == ref }
        val source = if (join == EARLIEST) saved else accounts
        val member = source.singleOrNull { it.serverId == server && it.accountId == user }
        val label = member?.let { "${it.name} · ${it.server}" }
            ?: receipt?.optional("label") ?: pending?.optional("label") ?: "$user · $server"
        if (receipt?.optional("state") == "signedIn" || pending != null) confirmed += label else uncertain += label
    }
    return TvAccess(confirmed.distinct(), uncertain.distinct())
}

/** The registry migrates a legacy token to a local slot before creating the
 * pairing store. Resolve missing identity only for an explicit v2 request. */
internal suspend fun CompanionPairingServer.resolveTvAccounts(
    registry: ServerRegistry,
    tokens: TokenManager,
    identities: IdentityTransitionBarrier,
    read: suspend (AuthScopeSnapshot) -> User?,
): CompanionPairingServer {
    if (!url.startsWith("https://", ignoreCase = true)) return this
    return copy(accounts = accounts.map { account ->
        val slot = account.id ?: return@map account
        if (!account.canApprove || account.hasServerUserId || tokens.hasTemporaryScope()) return@map account
        val generation = identities.generation.value
        val login = tokens.savedLoginId(id, slot) ?: return@map account
        val scope = AuthScopeSnapshot.profileless(id, url, generation, slot)
        val user = withTimeoutOrNull(5_000) { read(scope) } ?: return@map account
        if (user.id.isBlank() || user.impersonation != null || tokens.hasTemporaryScope() ||
            tokens.savedLoginId(id, slot) != login) return@map account
        identities.withCurrentGeneration(generation) {
            if (registry.entries.value.none { it.id == id && it.url == url } ||
                registry.accounts.value.none { it.localAccountId == slot && it.serverId == id &&
                    !it.needsSignIn && (it.serverUserId.isNullOrBlank() || it.serverUserId == user.id) }) {
                return@withCurrentGeneration account
            }
            registry.setAccountIdentity(slot, user.id, user.username)
            account.copy(username = user.username.ifBlank { user.id }, hasServerUserId = true)
        } ?: account
    })
}
