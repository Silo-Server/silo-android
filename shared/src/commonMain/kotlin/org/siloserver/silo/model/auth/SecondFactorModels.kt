package org.siloserver.silo.model.auth

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import org.siloserver.silo.network.ApiResult

/** 403: the password was right and the sign-in waits for a code ([SecondFactorChallenge]). */
const val SECOND_FACTOR_REQUIRED = "second_factor_required"

/** 403: the action needs a second step proved in the last minutes; nothing changed. */
const val RECENT_SECOND_FACTOR_REQUIRED = "recent_second_factor_required"

/** 403: none of the account's codes can be checked any more. */
const val SECOND_FACTOR_UNAVAILABLE = "second_factor_unavailable"

/** The server took the code, but this device couldn't save the session. Never sent by a server. */
const val SESSION_NOT_SAVED = "session_not_saved"

/** 422 at `body.code`: the code is wrong or was used before. */
const val WRONG_SECOND_FACTOR_CODE = "wrong_second_factor_code"

/** 401: the challenge ended, or there were too many wrong codes. */
const val CHALLENGE_INVALID = "challenge_invalid"

/**
 * Why the code step before an action ended without the action: the app's own
 * answers, so nothing was changed. [code] is their [ApiResult.Error.error].
 */
enum class SecondFactorStop(val code: String) {
    /** The person closed the step, or what it was for is gone. A note, not a failure. */
    Canceled("second_factor_canceled"),

    /** This app knows none of the account's methods. */
    NoMethod("second_factor_no_method");

    companion object {
        fun of(code: String): SecondFactorStop? = entries.firstOrNull { it.code == code }
    }
}

/** Whom a code step before an action asks: the saved server's and account's names, as far as known. */
data class SecondFactorOwner(val serverName: String?, val accountName: String?)

/** `GET /auth/second-factor/capability`; the app needs only whether `login` takes `second_factor`. */
@Serializable
data class SecondFactorCapability(
    @SerialName("sign_in") val signIn: Boolean = false,
)

/**
 * The `second_factor` member of a problem. [challenge] is what a login's code
 * answers for, and a secret: it stays in memory and out of [toString]. It is
 * absent when a signed-in session is asked for a code.
 */
@Serializable
data class SecondFactorChallenge(
    val challenge: String? = null,
    val methods: List<String> = emptyList(),
) {
    override fun toString(): String = "SecondFactorChallenge(<redacted>, methods=$methods)"
}

/** A code, with the login challenge it answers; without one it proves the step for the current session. */
@Serializable
data class SecondFactorAnswer(
    val method: String,
    val code: String,
    val challenge: String? = null,
) {
    override fun toString(): String = "SecondFactorAnswer(<redacted>)"
}

enum class SecondFactorMethod(val wire: String) {
    Totp("totp"),
    RecoveryCode("recovery_code"),
}

sealed interface SecondFactorError {
    /** What was typed isn't a 6-digit code. */
    data object TotpFormat : SecondFactorError
    data object RecoveryEmpty : SecondFactorError
    data class Wrong(val method: SecondFactorMethod) : SecondFactorError

    /** [retryAtMillis] is wall-clock time, null when the server named none. */
    data class TooMany(val retryAtMillis: Long?, val recoveryMayWork: Boolean) : SecondFactorError
    data object Unavailable : SecondFactorError
    data object Unreachable : SecondFactorError
}

/**
 * The step that asks for a code: after a password, or before a sensitive
 * action. Immutable, so a view model holds it in its state. It is never saved:
 * a process that ends takes the challenge and the code with it.
 */
data class SecondFactorStep(
    val methods: List<SecondFactorMethod>,
    val method: SecondFactorMethod,
    val challenge: String? = null,
    val code: String = "",
    val submitting: Boolean = false,
    val error: SecondFactorError? = null,
    /** Set before an action only; a sign-in screen names its server itself. */
    val owner: SecondFactorOwner? = null,
) {
    /** The method the person can switch to, if the account has it. */
    val otherMethod: SecondFactorMethod? get() = methods.firstOrNull { it != method }

    val answer: SecondFactorAnswer get() = SecondFactorAnswer(method.wire, code.trim(), challenge)

    fun typed(value: String): SecondFactorStep = when {
        submitting -> this
        method == SecondFactorMethod.Totp -> copy(code = totpDigits(value), error = null)
        else -> copy(code = value, error = null)
    }

    fun using(other: SecondFactorMethod): SecondFactorStep =
        if (submitting || other !in methods) this else copy(method = other, code = "", error = null)

    /** Ready to send ([submitting]), or why what was typed can't be. Null while a code is being checked. */
    fun submitted(): SecondFactorStep? = when {
        submitting -> null
        method == SecondFactorMethod.Totp && code.length != TOTP_LENGTH -> copy(error = SecondFactorError.TotpFormat)
        code.isBlank() -> copy(error = SecondFactorError.RecoveryEmpty)
        else -> copy(submitting = true, error = null)
    }

    /**
     * What a refused or lost answer means: this step with its error, or null
     * when the step is over and the caller goes on with [result] itself.
     */
    fun after(result: ApiResult<*>, nowMillis: Long): SecondFactorStep? {
        val idle = copy(submitting = false)
        return when (result) {
            is ApiResult.Success -> null
            is ApiResult.NetworkError -> idle.copy(error = SecondFactorError.Unreachable)
            is ApiResult.Error -> when {
                result.error == WRONG_SECOND_FACTOR_CODE -> idle.copy(code = "", error = SecondFactorError.Wrong(method))
                result.code == 429 -> idle.copy(
                    error = SecondFactorError.TooMany(
                        retryAtMillis = result.retryAfterSeconds?.let { nowMillis + it * 1_000 },
                        recoveryMayWork = method == SecondFactorMethod.Totp && SecondFactorMethod.RecoveryCode in methods,
                    ),
                )
                result.error == SECOND_FACTOR_UNAVAILABLE -> idle.copy(error = SecondFactorError.Unavailable)
                // Not checked, so the challenge may still be good.
                result.code >= 500 || result.code == 408 -> idle.copy(error = SecondFactorError.Unreachable)
                else -> null
            }
        }
    }

    override fun toString(): String = "SecondFactorStep($method, submitting=$submitting, error=$error)"

    companion object {
        private const val TOTP_LENGTH = 6

        /** The step for a problem's `second_factor`, or null when this app knows none of its methods. */
        fun of(factor: SecondFactorChallenge?): SecondFactorStep? {
            val known = SecondFactorMethod.entries.filter { it.wire in factor?.methods.orEmpty() }
            return known.firstOrNull()?.let { SecondFactorStep(known, it, factor?.challenge) }
        }

        /** The digits of a typed or pasted code ("123 456"), as ASCII whatever keyboard they came from. */
        private fun totpDigits(value: String): String =
            value.mapNotNull { it.digitToIntOrNull() }.take(TOTP_LENGTH).joinToString("")
    }
}
