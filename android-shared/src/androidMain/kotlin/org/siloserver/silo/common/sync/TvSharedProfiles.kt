package org.siloserver.silo.common.sync

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.siloserver.silo.model.profile.Profile
import org.siloserver.silo.model.profile.authorizedProfileToken
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.network.AuthScopeSnapshot
import org.siloserver.silo.network.EncryptedTokenManagerImpl
import org.siloserver.silo.network.PairedProfileChoice
import org.siloserver.silo.network.ServerRegistry
import org.siloserver.silo.network.api.ProfileApi
import org.siloserver.silo.repository.toCached

internal data class TvProfileOwner(val owner: String, val serverId: String, val accountId: String, val loginId: String)

class TvProfileList(
    internal val owner: String,
    val serverId: String,
    val accountId: String,
    internal val loginId: String,
    val serverName: String,
    val accountName: String,
    val profiles: List<Profile>,
    val online: Boolean,
)

class TvProfileMember(val account: TvProfileList, val profile: Profile)

class TvProfileFace(val tile: Profile, val members: List<TvProfileMember>) {
    val available get() = members.filter { it.account.online }
    val servers get() = members.joinToString(" · ") { it.account.serverName }
}

/** A pairing slot belongs to one sender. An unrelated slot can contain the same UUID. */
fun tvProfileFaces(activeAccount: String, accounts: List<TvProfileList>): List<TvProfileFace> {
    val active = accounts.singleOrNull { it.accountId == activeAccount } ?: return emptyList()
    if (active.profiles.none { !it.syncId.isNullOrBlank() }) return emptyList()
    val selected = accounts.filter { it.owner == active.owner }.sortedBy { it.accountId != activeAccount }
    val grouped = linkedMapOf<String, MutableList<TvProfileMember>>()
    for (account in selected) {
        for (profile in account.profiles) {
            val shared = profile.syncId?.takeIf { it.isNotBlank() } ?: continue
            if (account.profiles.count { it.syncId == shared } != 1) continue
            grouped.getOrPut(shared) { mutableListOf() }.add(TvProfileMember(account, profile))
        }
    }
    return grouped.map { (id, members) ->
        val first = members.first()
        val representative = members.firstOrNull { it.account.online } ?: first
        val tile = representative.profile.copy(
            id = if (first.account === active) first.profile.id else "sync:$id",
            hasPin = members.any { it.profile.hasPin },
            isChild = members.any { it.profile.isChild },
        )
        TvProfileFace(tile, members)
    }
}

sealed interface TvProfileResult {
    class Selected(val scope: AuthScopeSnapshot) : TvProfileResult
    data object Changed : TvProfileResult
    data object Locked : TvProfileResult
    data object Offline : TvProfileResult
}

interface TvProfilePicker {
    suspend fun refresh(): List<TvProfileFace>
    suspend fun select(
        expected: AuthScopeSnapshot,
        face: TvProfileFace,
        destination: String,
        pin: String?,
        current: () -> Boolean,
    ): TvProfileResult
}

/** One explicit entry verifies each available login once. An offline or rejected destination stays locked. */
internal suspend fun tvProfileChoices(
    face: TvProfileFace,
    pin: String?,
    verify: suspend (TvProfileMember, String) -> String?,
): List<PairedProfileChoice> = coroutineScope {
    if (face.tile.hasPin && pin.isNullOrBlank()) return@coroutineScope emptyList()
    val successful = face.available.map { member ->
        async {
            val profile = member.profile
            val account = member.account
            val token = if (profile.hasPin) verify(member, requireNotNull(pin))?.takeIf { it.isNotBlank() }
                ?: return@async null else null
            PairedProfileChoice(account.serverId, account.accountId, account.loginId,
                requireNotNull(profile.syncId), profile.id, token)
        }
    }.awaitAll().filterNotNull()
    if (face.tile.hasPin && successful.none { it.token != null }) emptyList() else successful
}

/** A TV only sees the profiles its saved server logins can list. It never receives the personal profile set. */
class TvSharedProfiles(
    private val sync: TvSync,
    private val registry: ServerRegistry,
    private val tokens: EncryptedTokenManagerImpl,
    private val api: ProfileApi,
) : TvProfilePicker {
    private val refreshLock = Mutex()
    private val removed = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    val activeRemoved = removed.asSharedFlow()

    suspend fun oneHousehold(): Boolean {
        val eligible = registry.accounts.value.filterNot { it.needsSignIn }
        if (eligible.size < 2 || eligible.any { it.cachedProfiles.isNotEmpty() && it.cachedProfiles.none { p -> p.syncId != null } })
            return false
        val ids = eligible.map { it.localAccountId }
        val owners = owners()
        val active = owners[registry.activeAccountId.value] ?: return false
        return ids.all { owners[it]?.owner == active.owner }
    }

    private suspend fun owners(): Map<String, TvProfileOwner> = try {
        sync.profileOwners()
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        emptyMap()
    }

    private fun scope(server: String, account: String, generation: Long): AuthScopeSnapshot? {
        val url = registry.entries.value.singleOrNull { it.id == server }?.url ?: return null
        return AuthScopeSnapshot.profileless(server, url, generation, account)
    }

    override suspend fun refresh(): List<TvProfileFace> = withContext(Dispatchers.IO) {
        refreshLock.withLock {
            val expected = tokens.snapshotCurrentScope() ?: return@withLock emptyList()
            val active = expected.accountId ?: return@withLock emptyList()
            if (expected.credentialGenerationId != null) return@withLock emptyList()
            val owned = owners()
            if (owned.isEmpty()) return@withLock emptyList()
            val lists = coroutineScope {
                owned.values.map { owner -> async { read(owner, expected.identityGeneration) } }.awaitAll().filterNotNull()
            }
            if (owned != owners() || expected != tokens.snapshotCurrentScope()) return@withLock emptyList()
            val clear = mutableListOf<PairedProfileChoice>()
            for (list in lists.filter { it.online }) {
                val account = registry.accounts.value.singleOrNull { it.localAccountId == list.accountId } ?: continue
                val previous = account.profileId
                if (previous != null && list.profiles.none { it.id == previous }) {
                    clear.add(PairedProfileChoice(list.serverId, list.accountId, list.loginId, "", null, null, previous))
                }
                if (!tokens.cachePairedProfiles(expected, list.serverId, list.accountId, list.loginId,
                        list.profiles.map { it.toCached() })) return@withLock emptyList()
            }
            if (owned != owners() || expected != tokens.snapshotCurrentScope()) return@withLock emptyList()
            if (clear.isNotEmpty()) {
                val cleared = tokens.commitPairedProfiles(expected, clear, null) { true }
                val after = tokens.snapshotCurrentScope()
                if (cleared && clear.any { it.accountId == active } &&
                    after == expected.copy(profileId = null, profileToken = null,
                        identityGeneration = expected.identityGeneration + 1)) removed.tryEmit(Unit)
                // Even an inactive deletion enters the identity barrier. Rebuild under the new scope.
                return@withLock emptyList()
            }
            tvProfileFaces(active, lists)
        }
    }

    private suspend fun read(owner: TvProfileOwner, generation: Long): TvProfileList? {
        val server = registry.entries.value.singleOrNull { it.id == owner.serverId } ?: return null
        val account = registry.accounts.value.singleOrNull { it.localAccountId == owner.accountId } ?: return null
        val scope = scope(server.id, owner.accountId, generation) ?: return null
        val result = withTimeoutOrNull(6_000) { api.listProfiles(scope) }
        val live = (result as? ApiResult.Success)?.data?.profiles
        if (tokens.savedLoginId(server.id, owner.accountId) != owner.loginId) return null
        val cached = if (result is ApiResult.NetworkError || result == null) account.cachedProfiles.map {
            Profile(it.id, it.name, it.avatar, isPrimary = it.isPrimary, hasPin = it.hasPin,
                isChild = it.isChild, syncId = it.syncId)
        } else emptyList()
        return TvProfileList(owner.owner, server.id, owner.accountId, owner.loginId, server.displayName,
            account.username.orEmpty(), live ?: cached, live != null)
    }

    override suspend fun select(
        expected: AuthScopeSnapshot,
        face: TvProfileFace,
        destination: String,
        pin: String?,
        current: () -> Boolean,
    ): TvProfileResult = withContext(Dispatchers.IO) {
        val active = expected.accountId ?: return@withContext TvProfileResult.Changed
        if (!current() || expected != tokens.snapshotCurrentScope()) return@withContext TvProfileResult.Changed
        val ownership = owners()
        val owner = ownership[active]?.owner ?: return@withContext TvProfileResult.Changed
        if (face.members.any { member ->
                member.account.owner != owner || ownership[member.account.accountId]?.loginId != member.account.loginId
            }) return@withContext TvProfileResult.Changed
        // Check membership again before sending a PIN. A stale tile must not authorize a new local profile.
        val fresh = coroutineScope {
            ownership.values.filter { it.owner == owner }.map {
                async { read(it, expected.identityGeneration) }
            }.awaitAll().filterNotNull()
        }
        if (ownership != owners() || expected != tokens.snapshotCurrentScope() || !current())
            return@withContext TvProfileResult.Changed
        val checked = tvProfileFaces(active, fresh).singleOrNull { it.tile.syncId == face.tile.syncId }
            ?: return@withContext TvProfileResult.Changed
        if (checked.available.none { it.account.accountId == destination }) return@withContext TvProfileResult.Offline
        if (checked.tile.hasPin != face.tile.hasPin || checked.available.any { member ->
                face.available.none { it.account.accountId == member.account.accountId && it.profile.id == member.profile.id &&
                    it.profile.hasPin == member.profile.hasPin }
            }) return@withContext TvProfileResult.Changed
        val unavailable = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
        val choices = tvProfileChoices(checked, pin) { member, digits ->
            val account = member.account
            val scope = scope(account.serverId, account.accountId, expected.identityGeneration) ?: return@tvProfileChoices null
            val result = withTimeoutOrNull(8_000) { api.verifyPin(scope, member.profile.id, digits) }
            if (result !is ApiResult.Success) unavailable.add(account.accountId)
            (result as? ApiResult.Success)?.data?.authorizedProfileToken()
        }
        if (expected != tokens.snapshotCurrentScope() || !current()) return@withContext TvProfileResult.Changed
        if (choices.none { it.accountId == destination }) {
            return@withContext if (destination in unavailable) TvProfileResult.Offline else TvProfileResult.Locked
        }
        val rejected = face.members.mapNotNull { member ->
            val account = member.account
            if (choices.any { it.accountId == account.accountId }) return@mapNotNull null
            val live = fresh.singleOrNull { it.accountId == account.accountId && it.online }
            // Detaching a profile leaves its local selection alone.
            if (live?.profiles?.any { it.id == member.profile.id && it.syncId != member.profile.syncId } == true)
                return@mapNotNull null
            val prior = registry.accounts.value.singleOrNull { it.localAccountId == account.accountId }?.profileId
            if (prior != member.profile.id) return@mapNotNull null
            PairedProfileChoice(account.serverId, account.accountId, account.loginId, "", null, null, prior)
        }
        if (ownership != owners() || !tokens.commitPairedProfiles(expected, choices + rejected, destination, current))
            return@withContext TvProfileResult.Changed
        val target = choices.single { it.accountId == destination }
        val selected = tokens.snapshotCurrentScope() ?: return@withContext TvProfileResult.Changed
        if (!current() || selected.identityGeneration != expected.identityGeneration + 1 ||
            selected.credentialGenerationId != null || selected.accountId != destination ||
            selected.serverId != target.serverId || selected.profileId != target.profileId ||
            selected.profileToken != target.token) return@withContext TvProfileResult.Changed
        TvProfileResult.Selected(selected)
    }
}
