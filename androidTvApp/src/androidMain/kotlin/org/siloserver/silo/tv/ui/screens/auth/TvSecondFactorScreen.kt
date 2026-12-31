package org.siloserver.silo.tv.ui.screens.auth

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Key
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.tv.material3.Text
import org.koin.compose.koinInject
import org.siloserver.silo.common.R as CommonR
import org.siloserver.silo.common.i18n.hint
import org.siloserver.silo.common.i18n.label
import org.siloserver.silo.common.i18n.text
import org.siloserver.silo.common.i18n.useLabel
import org.siloserver.silo.common.ui.marquee.MarqueeColors
import org.siloserver.silo.model.auth.SecondFactorMethod
import org.siloserver.silo.model.auth.SecondFactorStep
import org.siloserver.silo.repository.RecentSecondFactor
import org.siloserver.silo.tv.ui.components.TvDialogDefaults
import org.siloserver.silo.tv.ui.components.marquee.TvMarqueeBody
import org.siloserver.silo.tv.ui.components.marquee.TvMarqueeButton
import org.siloserver.silo.tv.ui.components.marquee.TvMarqueeButtonKind
import org.siloserver.silo.tv.ui.components.marquee.TvMarqueeCard
import org.siloserver.silo.tv.ui.components.marquee.TvMarqueeCardSymbol
import org.siloserver.silo.tv.ui.components.marquee.TvMarqueeErrorText
import org.siloserver.silo.tv.ui.components.marquee.TvMarqueeField
import org.siloserver.silo.tv.ui.components.marquee.TvMarqueeHeadline
import org.siloserver.silo.tv.ui.components.marquee.TvMarqueeScreen
import org.siloserver.silo.tv.ui.components.rememberTvImeAwareFormScrollState
import org.siloserver.silo.tv.ui.components.tvDialogSurface
import org.siloserver.silo.tv.ui.components.tvImeAwareFieldContext
import org.siloserver.silo.tv.ui.focus.TvContentInitialFocusMaxAttempts
import org.siloserver.silo.tv.ui.focus.requestFocusUntilObserved
import org.siloserver.silo.tv.ui.focus.tvModalFocusBoundary

/** Asks for the code after an accepted password, in place of the sign-in form. */
@Composable
internal fun TvSecondFactorScreen(
    step: SecondFactorStep,
    serverName: String,
    notices: @Composable () -> Unit,
    onCodeChanged: (String) -> Unit,
    onUseMethod: (SecondFactorMethod) -> Unit,
    onSubmit: () -> Unit,
    onLeave: () -> Unit,
) {
    TvMarqueeScreen(
        copyScroll = rememberTvImeAwareFormScrollState(),
        copy = {
            notices()
            TvMarqueeHeadline(stringResource(CommonR.string.signIn_twoStep_title), Modifier.padding(top = 22.dp))
            CodeForm(step, onCodeChanged, onUseMethod, onSubmit, stringResource(CommonR.string.signIn_twoStep_back), onLeave)
        },
        card = { ServerCard(serverName) },
    )
}

/** Shown once after signing in with a recovery code, before going on. */
@Composable
internal fun TvRecoveryCodeUsedScreen(serverName: String, notices: @Composable () -> Unit, onContinue: () -> Unit) {
    val focus = remember { FocusRequester() }
    var focused by remember { mutableStateOf(false) }
    ClaimFocus(Unit, focus) { focused }
    TvMarqueeScreen(
        copy = {
            notices()
            TvMarqueeHeadline(stringResource(CommonR.string.signIn_twoStep_title), Modifier.padding(top = 22.dp))
            TvMarqueeBody(
                stringResource(CommonR.string.signIn_twoStep_recovery_used),
                Modifier.padding(top = 11.dp).semantics { liveRegion = LiveRegionMode.Polite },
            )
            TvMarqueeButton(
                text = stringResource(CommonR.string.signIn_twoStep_submit),
                onClick = onContinue,
                focusRequester = focus,
                modifier = Modifier.padding(top = 20.dp).onFocusChanged { focused = it.hasFocus },
            )
        },
        card = { ServerCard(serverName) },
    )
}

/**
 * Asks for a code when the server wants a recent second step before an action
 * (see [RecentSecondFactor]). App-wide because the action can come from any screen.
 */
@Composable
fun TvSecondFactorHost(secondFactor: RecentSecondFactor = koinInject()) {
    val prompt by secondFactor.prompt.collectAsState()
    val step = prompt ?: return
    Dialog(onDismissRequest = secondFactor::cancel, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Box(
            Modifier.fillMaxSize().background(TvDialogDefaults.Scrim).imePadding(),
            contentAlignment = Alignment.Center,
        ) {
            Column(
                Modifier
                    .width(520.dp)
                    .tvDialogSurface()
                    .tvModalFocusBoundary()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 32.dp, vertical = 28.dp),
            ) {
                TvMarqueeHeadline(stringResource(CommonR.string.signIn_twoStep_fresh_title))
                TvMarqueeBody(stringResource(CommonR.string.signIn_twoStep_fresh_description), Modifier.padding(top = 11.dp), size = 16.sp)
                CodeForm(
                    step,
                    secondFactor::onCodeChanged,
                    secondFactor::onUseMethod,
                    secondFactor::submit,
                    stringResource(CommonR.string.common_cancel),
                    secondFactor::cancel,
                )
            }
        }
    }
}

/**
 * The hint, the field and the buttons. All of them stay enabled while a code
 * is checked so focus doesn't drop; the step ignores what is pressed meanwhile.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ColumnScope.CodeForm(
    step: SecondFactorStep,
    onCodeChanged: (String) -> Unit,
    onUseMethod: (SecondFactorMethod) -> Unit,
    onSubmit: () -> Unit,
    leaveLabel: String,
    onLeave: () -> Unit,
) {
    val fieldFocus = remember { FocusRequester() }
    val submitFocus = remember { FocusRequester() }
    var fieldFocused by remember { mutableStateOf(false) }
    // The field again after each refused code, which is where the person goes on.
    ClaimFocus(step.method to step.error, fieldFocus) { fieldFocused }
    val keyboard = LocalSoftwareKeyboardController.current
    val isTotp = step.method == SecondFactorMethod.Totp
    TvMarqueeBody(step.method.hint(), Modifier.padding(top = 11.dp), size = 16.sp)
    Box(Modifier.padding(top = 18.dp).width(380.dp).tvImeAwareFieldContext()) {
        TvMarqueeField(
            value = step.code,
            onValueChange = onCodeChanged,
            icon = if (isTotp) Icons.Outlined.Lock else Icons.Outlined.Key,
            placeholder = step.method.label(),
            // Ascii: a recovery code is no word to correct or capitalise.
            keyboardType = if (isTotp) KeyboardType.Number else KeyboardType.Ascii,
            imeAction = ImeAction.Go,
            onImeAction = {
                // It would cover the answer.
                keyboard?.hide()
                onSubmit()
            },
            isError = step.error != null,
            focusRequester = fieldFocus,
            onFocusChange = { fieldFocused = it },
            // The nearest button by position is the one for the other method.
            modifier = Modifier.focusProperties { down = submitFocus },
        )
    }
    step.error?.let {
        TvMarqueeErrorText(
            it.text(),
            Modifier.padding(top = 9.dp).widthIn(max = 440.dp).semantics { liveRegion = LiveRegionMode.Polite },
        )
    }
    FlowRow(
        Modifier.padding(top = 18.dp),
        horizontalArrangement = Arrangement.spacedBy(11.dp),
        verticalArrangement = Arrangement.spacedBy(11.dp),
    ) {
        TvMarqueeButton(
            text = stringResource(if (step.submitting) CommonR.string.signIn_twoStep_checking else CommonR.string.signIn_twoStep_submit),
            onClick = onSubmit,
            isLoading = step.submitting,
            focusRequester = submitFocus,
        )
        step.otherMethod?.let { other ->
            TvMarqueeButton(text = other.useLabel(), onClick = { onUseMethod(other) }, kind = TvMarqueeButtonKind.Glass)
        }
        TvMarqueeButton(text = leaveLabel, onClick = onLeave, kind = TvMarqueeButtonKind.Plain)
    }
}

@Composable
private fun ServerCard(serverName: String) = TvMarqueeCard {
    TvMarqueeCardSymbol(Icons.Outlined.Lock)
    Text(
        serverName,
        color = MarqueeColors.Ink,
        fontSize = 20.sp,
        fontWeight = FontWeight.Bold,
        textAlign = TextAlign.Center,
        modifier = Modifier.padding(top = 17.dp),
    )
}

/** Puts D-pad focus on [target] whenever [key] changes; pointer users keep theirs. */
@Composable
private fun ClaimFocus(key: Any?, target: FocusRequester, isFocused: () -> Boolean) {
    val inputMode = LocalInputModeManager.current.inputMode
    LaunchedEffect(key, inputMode) {
        if (inputMode == InputMode.Touch) return@LaunchedEffect
        requestFocusUntilObserved(
            maxAttempts = TvContentInitialFocusMaxAttempts,
            awaitAttempt = { withFrameNanos { } },
            requestFocus = target::requestFocus,
            isFocused = isFocused,
        )
    }
}
