package org.siloserver.silo.common.settings

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit
import org.siloserver.silo.common.store.AccountScopedKeys
import org.siloserver.silo.model.settings.AdvisoryAge
import org.siloserver.silo.model.settings.EffectiveSettingValue
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.network.AuthScopeSnapshot
import org.siloserver.silo.repository.SettingsRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull

/** Whether the connected server knows `catalog.show_advisory_age` (manifest rev 10+). */
enum class AdvisoryAgeSupport {
    Supported,
    Unsupported,
    Unknown,
}

data class AdvisoryAgeState(
    val support: AdvisoryAgeSupport = AdvisoryAgeSupport.Unknown,
    val showAdvisoryAge: Boolean = false,
) {
    val isSupported: Boolean get() = support == AdvisoryAgeSupport.Supported

    /** Effective rendering value: false unless the server supports the key and it is enabled. */
    val effectiveShowAdvisoryAge: Boolean get() = isSupported && showAdvisoryAge
}

/**
 * Signed-in profile's `catalog.show_advisory_age` preference (settings
 * manifest revision 10, `profile` scope only), shared by phone, tablet, and TV
 * detail pages via [LocalShowAdvisoryAge] and Settings via `Appearance › Title pages`.
 */
interface AdvisoryAgeStore {
    val state: StateFlow<AdvisoryAgeState>
    val saveError: StateFlow<SettingsSaveError?>

    suspend fun hydrateIfNeeded()
    suspend fun refresh()
    fun setShowAdvisoryAge(enabled: Boolean)
    fun clear()
}

class DefaultAdvisoryAgeStore private constructor(
    private val repository: SettingsRepository,
    private val scope: CoroutineScope,
    private val getActiveProfileId: suspend () -> String?,
    private val getServerUrl: suspend () -> String?,
    private val captureAuthority: suspend () -> AuthScopeSnapshot?,
    private val getActiveAccountId: suspend () -> String?,
    private val cache: AdvisoryAgeCache,
    identityChanges: Flow<Unit>,
) : AdvisoryAgeStore {

    constructor(
        context: Context,
        repository: SettingsRepository,
        scope: CoroutineScope,
        getActiveProfileId: suspend () -> String?,
        getServerUrl: suspend () -> String?,
        captureAuthority: suspend () -> AuthScopeSnapshot?,
        getActiveAccountId: suspend () -> String? = { null },
        identityChanges: Flow<Unit> = emptyFlow(),
    ) : this(
        repository = repository,
        scope = scope,
        getActiveProfileId = getActiveProfileId,
        getServerUrl = getServerUrl,
        captureAuthority = captureAuthority,
        getActiveAccountId = getActiveAccountId,
        cache = SharedPreferencesAdvisoryAgeCache(
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE),
        ),
        identityChanges = identityChanges,
    )

    private val _state = MutableStateFlow(AdvisoryAgeState())
    private val _saveError = MutableStateFlow<SettingsSaveError?>(null)
    override val state: StateFlow<AdvisoryAgeState> = _state.asStateFlow()
    override val saveError: StateFlow<SettingsSaveError?> = _saveError.asStateFlow()

    private val lock = Any()

    @Volatile
    private var generation = 0
    private var mutationEpoch = 0L

    @Volatile
    private var hasHydrated = false

    @Volatile
    private var stateIdentity: String? = null
    private var stateAuthority: AuthScopeSnapshot? = null
    private var confirmed = AdvisoryAgeState()
    private var latestRequest: Long = 0L
    private var requestCounter = 0L

    private val refreshLock = Mutex()
    private val writeLock = Mutex()

    init {
        scope.launch {
            identityChanges.collectLatest { onIdentityChanged() }
        }
    }

    private suspend fun onIdentityChanged() {
        val identity = currentIdentity()
        val authority = captureAuthority()
        val startGeneration = synchronized(lock) {
            resetLocked()
            stateIdentity = identity
            stateAuthority = authority
            generation
        }
        if (identity != null) seedFromCache(identity, startGeneration)
        hydrateIfNeeded()
    }

    override suspend fun hydrateIfNeeded() {
        if (hasHydrated && stateIdentity == currentIdentity()) return
        refresh()
    }

    override suspend fun refresh(): Unit = refreshLock.withLock {
        val identity = currentIdentity() ?: return
        val authority = captureAuthority()
        val startGeneration: Int
        val startEpoch: Long
        synchronized(lock) {
            if (stateIdentity != identity) {
                resetLocked()
                stateIdentity = identity
            }
            stateAuthority = authority
            startGeneration = generation
            startEpoch = mutationEpoch
        }
        seedFromCache(identity, startGeneration)

        val supported = when (val caps = repository.contractCapabilities()) {
            is ApiResult.Success -> AdvisoryAge.isSupported(caps.data)
            is ApiResult.Error -> if (caps.code == 404) false else return
            is ApiResult.NetworkError -> return
        }
        if (generation != startGeneration) return

        val resolved = if (!supported) {
            AdvisoryAgeState(support = AdvisoryAgeSupport.Unsupported)
        } else {
            when (val result = repository.getEffectiveValues(listOf(AdvisoryAge.KEY), authority = authority)) {
                is ApiResult.Success -> AdvisoryAgeState(
                    support = AdvisoryAgeSupport.Supported,
                    showAdvisoryAge = decode(result.data),
                )
                is ApiResult.Error ->
                    if (result.code == 404) AdvisoryAgeState(support = AdvisoryAgeSupport.Unsupported) else return
                is ApiResult.NetworkError -> return
            }
        }
        val committed = synchronized(lock) {
            if (generation != startGeneration || mutationEpoch != startEpoch || latestRequest != 0L) {
                return@synchronized false
            }
            _state.value = resolved
            confirmed = resolved
            hasHydrated = true
            true
        }
        if (committed) cache.write(identity, resolved)
    }

    private fun seedFromCache(identity: String, startGeneration: Int) {
        if (hasHydrated) return
        val cached = cache.read(identity) ?: return
        synchronized(lock) {
            if (!hasHydrated && generation == startGeneration && _state.value.support == AdvisoryAgeSupport.Unknown) {
                _state.value = cached
                confirmed = cached
            }
        }
    }

    override fun setShowAdvisoryAge(enabled: Boolean) {
        val startGeneration: Int
        val request: Long
        val identity: String
        val authority: AuthScopeSnapshot?
        synchronized(lock) {
            val current = _state.value
            if (!current.isSupported) return
            identity = stateIdentity ?: return
            authority = stateAuthority
            startGeneration = generation
            request = ++requestCounter
            latestRequest = request
            mutationEpoch += 1
            _state.value = current.copy(showAdvisoryAge = enabled)
        }
        scope.launch {
            val result = writeLock.withLock {
                if (generation != startGeneration) return@launch
                repository.setProfileValue(AdvisoryAge.KEY, JsonPrimitive(enabled), authority)
            }
            val detail = when (result) {
                is ApiResult.Success -> null
                is ApiResult.Error -> result.message.ifBlank { null }
                is ApiResult.NetworkError -> result.exception.message
            }
            val failed = result !is ApiResult.Success
            val snapshot = synchronized(lock) {
                if (generation != startGeneration) return@launch
                if (!failed) confirmed = confirmed.copy(showAdvisoryAge = enabled)
                if (latestRequest == request) {
                    latestRequest = 0L
                    mutationEpoch += 1
                    val shown = if (!failed) enabled else confirmed.showAdvisoryAge
                    _state.value = _state.value.copy(showAdvisoryAge = shown)
                }
                _saveError.value = if (failed) SettingsSaveError.AdvisoryAge(detail) else null
                confirmed
            }
            if (!failed) synchronized(lock) {
                if (generation == startGeneration && stateIdentity == identity) cache.write(identity, snapshot)
            }
        }
    }

    override fun clear() {
        synchronized(lock) { resetLocked() }
    }

    private fun resetLocked() {
        generation += 1
        mutationEpoch += 1
        hasHydrated = false
        stateIdentity = null
        stateAuthority = null
        _saveError.value = null
        _state.value = AdvisoryAgeState()
        confirmed = AdvisoryAgeState()
        latestRequest = 0L
    }

    private suspend fun currentIdentity(): String? = AccountScopedKeys.readStable(getActiveAccountId) { accountId ->
        val profileId = getActiveProfileId()?.takeIf { it.isNotBlank() } ?: return@readStable null
        AccountScopedKeys.identity(getServerUrl().orEmpty(), accountId, profileId)
    }

    internal companion object {
        const val PREFS_NAME = "silo_advisory_age"

        fun decode(effective: Map<String, EffectiveSettingValue>): Boolean =
            decodeValue(effective[AdvisoryAge.KEY]?.value)

        private fun decodeValue(value: JsonElement?): Boolean {
            val primitive = value as? JsonPrimitive ?: return false
            return !primitive.isString && primitive.booleanOrNull == true
        }

        internal fun forTest(
            repository: SettingsRepository,
            scope: CoroutineScope,
            getActiveProfileId: suspend () -> String? = { "profile-1" },
            getServerUrl: suspend () -> String? = { "https://server.test" },
            captureAuthority: suspend () -> AuthScopeSnapshot? = { null },
            cache: AdvisoryAgeCache = InMemoryAdvisoryAgeCache(),
            identityChanges: Flow<Unit> = emptyFlow(),
        ): DefaultAdvisoryAgeStore = DefaultAdvisoryAgeStore(
            repository = repository,
            scope = scope,
            getActiveProfileId = getActiveProfileId,
            getServerUrl = getServerUrl,
            captureAuthority = captureAuthority,
            getActiveAccountId = { null },
            cache = cache,
            identityChanges = identityChanges,
        )
    }
}

internal interface AdvisoryAgeCache {
    fun read(identity: String): AdvisoryAgeState?
    fun write(identity: String, state: AdvisoryAgeState)
}

internal class InMemoryAdvisoryAgeCache : AdvisoryAgeCache {
    private val entries = mutableMapOf<String, AdvisoryAgeState>()
    override fun read(identity: String): AdvisoryAgeState? = synchronized(entries) { entries[identity] }
    override fun write(identity: String, state: AdvisoryAgeState) {
        if (state.support == AdvisoryAgeSupport.Unknown) return
        synchronized(entries) { entries[identity] = state }
    }
}

private class SharedPreferencesAdvisoryAgeCache(
    private val prefs: SharedPreferences,
) : AdvisoryAgeCache {

    override fun read(identity: String): AdvisoryAgeState? {
        val prefix = settingsCachePrefix("aa_", identity)
        val support = when (prefs.getString("$prefix.support", null)) {
            SUPPORTED -> AdvisoryAgeSupport.Supported
            UNSUPPORTED -> AdvisoryAgeSupport.Unsupported
            else -> return null
        }
        return AdvisoryAgeState(
            support = support,
            showAdvisoryAge = prefs.getBoolean("$prefix.show", false),
        )
    }

    override fun write(identity: String, state: AdvisoryAgeState) {
        val support = when (state.support) {
            AdvisoryAgeSupport.Supported -> SUPPORTED
            AdvisoryAgeSupport.Unsupported -> UNSUPPORTED
            AdvisoryAgeSupport.Unknown -> return
        }
        val prefix = settingsCachePrefix("aa_", identity)
        prefs.edit {
            putString("$prefix.support", support)
            putBoolean("$prefix.show", state.showAdvisoryAge)
        }
    }

    private companion object {
        const val SUPPORTED = "supported"
        const val UNSUPPORTED = "unsupported"
    }
}
