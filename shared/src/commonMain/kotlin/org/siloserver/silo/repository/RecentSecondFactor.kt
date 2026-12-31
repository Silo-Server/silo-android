package org.siloserver.silo.repository

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.siloserver.silo.common.i18n.SharedString
import org.siloserver.silo.common.i18n.UiText
import org.siloserver.silo.model.auth.RECENT_SECOND_FACTOR_REQUIRED
import org.siloserver.silo.model.auth.SecondFactorAnswer
import org.siloserver.silo.model.auth.SecondFactorMethod
import org.siloserver.silo.model.auth.SecondFactorOwner
import org.siloserver.silo.model.auth.SecondFactorStep
import org.siloserver.silo.model.auth.SecondFactorStop
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.network.AuthScopeSnapshot
import org.siloserver.silo.network.ServerRegistry
import org.siloserver.silo.network.apiv2.identityChanged
import org.siloserver.silo.network.currentAccountOn
import org.siloserver.silo.util.wallClockMillis

/**
 * Asks for a code when the server wants a recent second step before an action
 * the person started, then sends that action once more. App-wide, like
 * [HouseholdManagementSession]: the action can come from any screen, and a
 * host over them shows [prompt]. Never run background work through it.
 */
class RecentSecondFactor(
    /** `verifySecondFactor`, in the scope the action runs in. */
    private val verify: suspend (AuthScopeSnapshot, SecondFactorAnswer) -> ApiResult<Unit>,
    private val currentScope: suspend () -> AuthScopeSnapshot?,
    /** Who a scope belongs to, for the prompt to name. */
    private val ownerOf: (AuthScopeSnapshot) -> SecondFactorOwner? = { null },
    private val nowMillis: () -> Long = ::wallClockMillis,
) {
    private val _prompt = MutableStateFlow<SecondFactorStep?>(null)
    val prompt: StateFlow<SecondFactorStep?> = _prompt.asStateFlow()

    private val onePrompt = Mutex()
    private var submissions: Channel<Unit>? = null
    private var ended: CompletableDeferred<ApiResult<Unit>>? = null

    /**
     * [action]'s answer, asking for a code first when it needs one. [scope] is
     * the pinned scope [action] uses, null for the active session. [abandoned]
     * returns when the action is no longer wanted: the prompt closes or never
     * opens, and [action] is not sent again.
     */
    suspend fun <T> run(
        scope: AuthScopeSnapshot?,
        abandoned: (suspend () -> Unit)? = null,
        action: suspend () -> ApiResult<T>,
    ): ApiResult<T> {
        val owner = scope ?: currentScope()
        val refused = action()
        if (refused !is ApiResult.Error || refused.error != RECENT_SECOND_FACTOR_REQUIRED || owner == null) return refused
        val step = SecondFactorStep.of(refused.secondFactor)?.copy(owner = ownerOf(owner))
            ?: return refused.copy(error = SecondFactorStop.NoMethod.code, text = UiText.Key(SharedString.SecondFactorNoMethod))
        return coroutineScope {
            // Runs up to its first wait at once, so what is gone already is seen before a prompt opens.
            val gone = abandoned?.let { launch(start = CoroutineStart.UNDISPATCHED) { it() } }
            // The active session may move while another prompt or this one is open.
            suspend fun stopped(): ApiResult.Error? = when {
                gone?.isCompleted == true -> canceled()
                scope == null && !owner.isSameIdentityAs(currentScope()) -> identityChanged()
                else -> null
            }
            val proved = onePrompt.withLock {
                ensureActive()
                stopped() ?: ask(step, owner, gone)
            }
            val result = when (proved) {
                is ApiResult.Success -> stopped() ?: action()
                is ApiResult.Error -> proved
                is ApiResult.NetworkError -> proved
            }
            gone?.cancel()
            result
        }
    }

    private suspend fun ask(
        first: SecondFactorStep,
        scope: AuthScopeSnapshot,
        gone: Job?,
    ): ApiResult<Unit> = coroutineScope {
        val end = CompletableDeferred<ApiResult<Unit>>()
        val submits = Channel<Unit>(Channel.CONFLATED)
        ended = end
        submissions = submits
        _prompt.value = first
        try {
            if (gone != null) {
                launch {
                    gone.join()
                    end.complete(canceled())
                }
            }
            launch {
                for (submit in submits) {
                    val step = _prompt.value ?: break
                    val result = verify(scope, step.answer)
                    val next = step.after(result, nowMillis())
                    when {
                        // Not once the prompt has ended: this answer may come after that.
                        next != null -> _prompt.compareAndSet(step, next)
                        // The account stopped using two-step sign-in, so it needs no such step.
                        result is ApiResult.Error && result.code == 409 -> end.complete(ApiResult.Success(Unit))
                        else -> end.complete(result)
                    }
                }
            }
            end.await()
        } finally {
            _prompt.value = null
            ended = null
            submissions = null
            coroutineContext.cancelChildren()
        }
    }

    fun onCodeChanged(value: String) = _prompt.update { it?.typed(value) }

    fun onUseMethod(method: SecondFactorMethod) = _prompt.update { it?.using(method) }

    fun submit() {
        val step = _prompt.value ?: return
        val next = step.submitted() ?: return
        if (_prompt.compareAndSet(step, next) && next.submitting) submissions?.trySend(Unit)
    }

    fun cancel() {
        ended?.complete(canceled())
    }

    private fun canceled() = ApiResult.Error(
        0,
        SecondFactorStop.Canceled.code,
        "Nothing was changed, because no code was entered.",
        text = UiText.Key(SharedString.SecondFactorCanceled),
    )
}

/** [RecentSecondFactor.run], or [action] alone where nothing can ask for a code. */
suspend fun <T> RecentSecondFactor?.runWithCode(
    scope: AuthScopeSnapshot?,
    abandoned: (suspend () -> Unit)? = null,
    action: suspend () -> ApiResult<T>,
): ApiResult<T> = if (this == null) action() else run(scope, abandoned, action)

/** The saved names behind [scope]. Without an account it stands for its server's current one, unless its login isn't saved. */
internal fun ServerRegistry.secondFactorOwner(scope: AuthScopeSnapshot) = SecondFactorOwner(
    serverName = entries.value.firstOrNull { it.id == scope.serverId }?.displayName,
    accountName = when {
        scope.accountId != null -> accounts.value.firstOrNull { it.localAccountId == scope.accountId }
        scope.credentialGenerationId != null -> null
        else -> currentAccountOn(scope.serverId)
    }?.username,
)
