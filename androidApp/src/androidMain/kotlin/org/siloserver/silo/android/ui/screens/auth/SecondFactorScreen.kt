package org.siloserver.silo.android.ui.screens.auth

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.outlined.Key
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.autofill.ContentType
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import org.koin.compose.koinInject
import org.siloserver.silo.android.ui.components.SiloDialog
import org.siloserver.silo.android.ui.components.SiloDialogAction
import org.siloserver.silo.android.ui.components.SiloDialogActionStyle
import org.siloserver.silo.android.ui.components.marquee.MarqueeButton
import org.siloserver.silo.android.ui.components.marquee.MarqueeButtonKind
import org.siloserver.silo.android.ui.components.marquee.MarqueeErrorHaptic
import org.siloserver.silo.android.ui.components.marquee.MarqueeErrorText
import org.siloserver.silo.android.ui.components.marquee.MarqueeHeadline
import org.siloserver.silo.android.ui.components.marquee.MarqueeIconButton
import org.siloserver.silo.android.ui.components.marquee.MarqueeStage
import org.siloserver.silo.android.ui.components.marquee.MarqueeTextField
import org.siloserver.silo.common.R as CommonR
import org.siloserver.silo.common.i18n.hint
import org.siloserver.silo.common.i18n.label
import org.siloserver.silo.common.i18n.text
import org.siloserver.silo.common.i18n.useLabel
import org.siloserver.silo.common.ui.marquee.MarqueeScrimStyle
import org.siloserver.silo.model.auth.SecondFactorMethod
import org.siloserver.silo.model.auth.SecondFactorStep
import org.siloserver.silo.repository.RecentSecondFactor

/** An SMS-style one-time code, or one a password manager makes for this server. */
private val OneTimeCode = ContentType.SmsOtpCode + ContentType("2faAppOTPCode")

/** Asks for the code after an accepted password, in place of the sign-in form. */
@Composable
internal fun SecondFactorScreen(
    step: SecondFactorStep,
    onCodeChanged: (String) -> Unit,
    onUseMethod: (SecondFactorMethod) -> Unit,
    onSubmit: () -> Unit,
    onLeave: () -> Unit,
) {
    MarqueeStage(
        scrim = MarqueeScrimStyle.BottomDeep,
        frostStart = 0.40f,
        onBack = onLeave,
        topBar = {
            MarqueeIconButton(
                icon = Icons.AutoMirrored.Filled.ArrowBack,
                contentDescription = stringResource(CommonR.string.signIn_twoStep_back),
                onClick = onLeave,
            )
        },
    ) {
        val title = stringResource(CommonR.string.signIn_twoStep_title)
        MarqueeHeadline(title, Modifier.semantics { paneTitle = title }, lead = step.method.hint())
        Column(Modifier.fillMaxWidth().padding(top = 24.dp)) {
            CodeField(step, onCodeChanged, onSubmit)
            MarqueeButton(
                text = stringResource(if (step.submitting) CommonR.string.signIn_twoStep_checking else CommonR.string.signIn_twoStep_submit),
                onClick = onSubmit,
                isLoading = step.submitting,
                enabled = !step.submitting,
                modifier = Modifier.padding(top = 14.dp),
            )
            OtherMethodButton(step, onUseMethod)
        }
    }
}

/** Shown once after signing in with a recovery code, before going on. */
@Composable
internal fun RecoveryCodeUsedScreen(onContinue: () -> Unit) {
    MarqueeStage(scrim = MarqueeScrimStyle.BottomDeep, frostStart = 0.40f, onBack = onContinue) {
        MarqueeHeadline(
            title = stringResource(CommonR.string.signIn_twoStep_title),
            lead = stringResource(CommonR.string.signIn_twoStep_recovery_used),
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
        )
        MarqueeButton(
            text = stringResource(CommonR.string.signIn_twoStep_submit),
            onClick = onContinue,
            modifier = Modifier.padding(top = 24.dp),
        )
    }
}

/**
 * Asks for a code when the server wants a recent second step before an action
 * (see [RecentSecondFactor]). App-wide because the action can come from any screen.
 */
@Composable
fun SecondFactorHost(secondFactor: RecentSecondFactor = koinInject()) {
    val prompt by secondFactor.prompt.collectAsState()
    val step = prompt ?: return
    SiloDialog(
        title = stringResource(CommonR.string.signIn_twoStep_fresh_title),
        onDismissRequest = secondFactor::cancel,
        actions = listOf(
            SiloDialogAction(
                stringResource(if (step.submitting) CommonR.string.signIn_twoStep_checking else CommonR.string.signIn_twoStep_submit),
                secondFactor::submit,
                SiloDialogActionStyle.Primary,
                enabled = !step.submitting,
            ),
            SiloDialogAction(stringResource(CommonR.string.common_cancel), secondFactor::cancel),
        ),
    ) {
        Column {
            step.owner?.let {
                it.serverName?.let { name -> Text(name, fontWeight = FontWeight.SemiBold) }
                it.accountName?.let { name -> Text(name) }
            }
            Text(stringResource(CommonR.string.signIn_twoStep_fresh_description), Modifier.padding(top = 10.dp))
            Text(step.method.hint(), Modifier.padding(top = 10.dp, bottom = 16.dp))
            CodeField(step, secondFactor::onCodeChanged, secondFactor::submit)
            OtherMethodButton(step, secondFactor::onUseMethod)
        }
    }
}

@Composable
private fun CodeField(step: SecondFactorStep, onCodeChanged: (String) -> Unit, onSubmit: () -> Unit) {
    val focus = remember { FocusRequester() }
    val isTotp = step.method == SecondFactorMethod.Totp
    LaunchedEffect(step.method) { runCatching { focus.requestFocus() } }
    MarqueeErrorHaptic(step.error)
    MarqueeTextField(
        value = step.code,
        onValueChange = onCodeChanged,
        icon = if (isTotp) Icons.Outlined.Lock else Icons.Outlined.Key,
        placeholder = step.method.label(),
        // Ascii: a recovery code is no word to correct or capitalise.
        keyboardType = if (isTotp) KeyboardType.Number else KeyboardType.Ascii,
        contentType = OneTimeCode.takeIf { isTotp },
        imeAction = ImeAction.Go,
        onImeAction = onSubmit,
        isError = step.error != null,
        // Enabled while a code is checked, so focus and the keyboard stay. The step ignores typing meanwhile.
        focusRequester = focus,
    )
    step.error?.let {
        MarqueeErrorText(
            it.text(),
            Modifier.padding(top = 10.dp, start = 4.dp).semantics { liveRegion = LiveRegionMode.Polite },
        )
    }
}

@Composable
private fun OtherMethodButton(step: SecondFactorStep, onUseMethod: (SecondFactorMethod) -> Unit) {
    val other = step.otherMethod ?: return
    MarqueeButton(
        onClick = { onUseMethod(other) },
        kind = MarqueeButtonKind.Plain,
        enabled = !step.submitting,
        modifier = Modifier.padding(top = 6.dp),
    ) { Text(other.useLabel(), textAlign = TextAlign.Center) }
}
