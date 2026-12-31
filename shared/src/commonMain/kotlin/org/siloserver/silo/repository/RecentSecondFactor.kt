package org.siloserver.silo.repository

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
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
import org.siloserver.silo.model.auth.SECOND_FACTOR_CANCELED
import org.siloserver.silo.model.auth.SecondFactorAnswer
import org.siloserver.silo.model.auth.SecondFactorMethod
import org.siloserver.silo.model.auth.SecondFactorStep
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.network.AuthScopeSnapshot
import org.siloserver.silo.network.apiv2.identityChanged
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
     * returns when the action is no longer wanted, which closes the prompt.
     */
    suspend fun <T> run(
        scope: AuthScopeSnapshot?,
        abandoned: (suspend () -> Unit)? = null,
        action: suspend () -> ApiResult<T>,
    ): ApiResult<T> {
        val owner = scope ?: currentScope()
        val refused = action()
        if (refused !is ApiResult.Error || refused.error != RECENT_SECOND_FACTOR_REQUIRED || owner == null) return refused
        val step = SecondFactorStep.of(refused.secondFactor)
            ?: return refused.copy(text = UiText.Key(SharedString.SecondFactorNoMethod))
        return when (val proved = onePrompt.withLock { ask(step, owner, abandoned) }) {
            is ApiResult.Success ->
                // The active session may have moved while the prompt was open.
                if (scope == null && !owner.isSameIdentityAs(currentScope())) identityChanged() else action()
            is ApiResult.Error -> proved
            is ApiResult.NetworkError -> proved
        }
    }

    private suspend fun ask(
        first: SecondFactorStep,
        scope: AuthScopeSnapshot,
        abandoned: (suspend () -> Unit)?,
    ): ApiResult<Unit> = coroutineScope {
        val end = CompletableDeferred<ApiResult<Unit>>()
        val submits = Channel<Unit>(Channel.CONFLATED)
        ended = end
        submissions = submits
        _prompt.value = first
        try {
            if (abandoned != null) {
                launch {
                    abandoned()
                    end.complete(canceled())
                }
            }
            launch {
                for (submit in submits) {
                    val step = _prompt.value ?: break
                    val result = verify(scope, step.answer)
                    val next = step.after(result, nowMillis())
                    when {
                        next != null -> _prompt.value = next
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
        val step = _prompt.value?.takeIf { !it.submitting } ?: return
        val next = step.submitted()
        if (_prompt.compareAndSet(step, next) && next.submitting) submissions?.trySend(Unit)
    }

    fun cancel() {
        ended?.complete(canceled())
    }

    private fun canceled() = ApiResult.Error(
        0,
        SECOND_FACTOR_CANCELED,
        "Nothing was changed, because no code was entered.",
        text = UiText.Key(SharedString.SecondFactorCanceled),
    )
}
