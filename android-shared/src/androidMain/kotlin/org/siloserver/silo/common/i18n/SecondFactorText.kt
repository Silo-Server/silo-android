package org.siloserver.silo.common.i18n

import androidx.annotation.StringRes
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import java.time.Instant
import java.time.ZoneId
import org.siloserver.silo.common.R
import org.siloserver.silo.model.auth.SecondFactorError
import org.siloserver.silo.model.auth.SecondFactorMethod
import org.siloserver.silo.model.auth.SecondFactorStop

/** What the screen that asked says when no code came. */
@get:StringRes
val SecondFactorStop.messageRes: Int
    get() = when (this) {
        SecondFactorStop.Canceled -> R.string.signIn_twoStep_fresh_canceled
        SecondFactorStop.NoMethod -> R.string.signIn_twoStep_noMethod
    }

/** What the code step says about [this], the same on phone and TV. */
@Composable
fun SecondFactorError.text(): String = when (this) {
    SecondFactorError.TotpFormat -> stringResource(R.string.signIn_twoStep_totp_format)
    SecondFactorError.RecoveryEmpty -> stringResource(R.string.signIn_twoStep_recovery_empty)
    is SecondFactorError.Wrong -> stringResource(
        when (method) {
            SecondFactorMethod.Totp -> R.string.signIn_twoStep_totp_wrong
            SecondFactorMethod.RecoveryCode -> R.string.signIn_twoStep_recovery_wrong
        },
    )
    is SecondFactorError.TooMany -> {
        val wait = retryAtMillis?.let { stringResource(R.string.signIn_twoStep_tooMany, clockTime(it)) }
            ?: stringResource(R.string.signIn_twoStep_tooManyLater)
        if (recoveryMayWork) "$wait ${stringResource(R.string.signIn_twoStep_recovery_mayWork)}" else wait
    }
    SecondFactorError.Unavailable -> stringResource(R.string.error_second_factor_unavailable)
    SecondFactorError.Unreachable -> stringResource(R.string.signIn_twoStep_unreachable)
}

/** Rounded up to the next minute: a try at the minute shown is never too early. */
private fun clockTime(millis: Long): String =
    LocaleFormat.dateFormatter("jmm", "h:mm a").format(Instant.ofEpochMilli(millis + 59_999).atZone(ZoneId.systemDefault()))

/** The text above the code field. */
@Composable
fun SecondFactorMethod.hint(): String = stringResource(
    when (this) {
        SecondFactorMethod.Totp -> R.string.signIn_twoStep_totp_hint
        SecondFactorMethod.RecoveryCode -> R.string.signIn_twoStep_recovery_hint
    },
)

/** The code field's label. */
@Composable
fun SecondFactorMethod.label(): String = stringResource(
    when (this) {
        SecondFactorMethod.Totp -> R.string.signIn_twoStep_totp_label
        SecondFactorMethod.RecoveryCode -> R.string.signIn_twoStep_recovery_label
    },
)

/** The button that switches to this method. */
@Composable
fun SecondFactorMethod.useLabel(): String = stringResource(
    when (this) {
        SecondFactorMethod.Totp -> R.string.signIn_twoStep_totp_use
        SecondFactorMethod.RecoveryCode -> R.string.signIn_twoStep_recovery_use
    },
)
