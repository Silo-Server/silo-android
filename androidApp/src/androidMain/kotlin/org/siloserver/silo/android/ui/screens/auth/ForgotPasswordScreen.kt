package org.siloserver.silo.android.ui.screens.auth

import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.outlined.Person
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.koin.compose.viewmodel.koinViewModel
import org.koin.core.parameter.parametersOf
import org.siloserver.silo.android.ui.components.marquee.MarqueeButton
import org.siloserver.silo.android.ui.components.marquee.MarqueeErrorHaptic
import org.siloserver.silo.android.ui.components.marquee.MarqueeErrorText
import org.siloserver.silo.android.ui.components.marquee.MarqueeHeadline
import org.siloserver.silo.android.ui.components.marquee.MarqueeIconButton
import org.siloserver.silo.android.ui.components.marquee.MarqueeStage
import org.siloserver.silo.android.ui.components.marquee.MarqueeTextField
import org.siloserver.silo.common.R as CommonR
import org.siloserver.silo.common.i18n.stringResourceWithNames
import org.siloserver.silo.common.i18n.text
import org.siloserver.silo.common.ui.marquee.MarqueeColors
import org.siloserver.silo.common.ui.marquee.MarqueeScrimStyle

/**
 * "Forgot password?" from sign-in, shown when the server emails reset links
 * (silo-apple `ForgotPasswordView`): the request, then "Check your email", or
 * that this server doesn't offer resets after all. [ForgotPasswordViewModel]
 * owns the rules; this screen lays them out.
 *
 * @param login What the sign-in screen's username field held.
 * @param serverId The saved server that offered resets, at [serverUrl]: the only one asked.
 */
@Composable
fun ForgotPasswordScreen(
    login: String,
    serverId: String,
    serverUrl: String,
    onBackToSignIn: () -> Unit,
    viewModel: ForgotPasswordViewModel = koinViewModel(parameters = { parametersOf(login, serverId, serverUrl) }),
) {
    val state by viewModel.uiState.collectAsState()
    MarqueeErrorHaptic(state.error)

    MarqueeStage(
        scrim = MarqueeScrimStyle.BottomDeep,
        frostStart = 0.40f,
        onBack = onBackToSignIn,
        blockBack = state.isSending,
        topBar = {
            MarqueeIconButton(
                icon = Icons.AutoMirrored.Filled.ArrowBack,
                contentDescription = stringResource(CommonR.string.account_backToSignIn),
                onClick = onBackToSignIn,
                enabled = !state.isSending,
            )
        },
    ) {
        val sentTo = state.sentTo
        when {
            sentTo != null -> {
                MarqueeHeadline(
                    title = stringResource(CommonR.string.signIn_forgot_sentTitle),
                    lead = stringResourceWithNames(CommonR.string.signIn_forgot_sentLead, sentTo),
                )
                Text(
                    stringResource(CommonR.string.signIn_forgot_sentNote),
                    color = MarqueeColors.InkTertiary,
                    fontSize = 13.sp,
                    modifier = Modifier.padding(top = 24.dp),
                )
                MarqueeButton(
                    text = stringResource(CommonR.string.account_backToSignIn),
                    onClick = onBackToSignIn,
                    modifier = Modifier.padding(top = 20.dp),
                )
            }

            state.unavailable -> {
                MarqueeHeadline(
                    title = stringResource(CommonR.string.signIn_forgot_title),
                    lead = stringResource(CommonR.string.signIn_forgot_unavailableLead),
                )
                MarqueeButton(
                    text = stringResource(CommonR.string.account_backToSignIn),
                    onClick = onBackToSignIn,
                    modifier = Modifier.padding(top = 24.dp),
                )
            }

            else -> RequestForm(state, onLoginChanged = viewModel::onLoginChanged, onSend = viewModel::send)
        }
    }
}

@Composable
private fun RequestForm(state: ForgotPasswordUiState, onLoginChanged: (String) -> Unit, onSend: () -> Unit) {
    val focusManager = LocalFocusManager.current
    val loginFocus = remember { FocusRequester() }
    LaunchedEffect(Unit) {
        if (state.login.isEmpty()) runCatching { loginFocus.requestFocus() }
    }
    val send = {
        focusManager.clearFocus()
        onSend()
    }
    MarqueeHeadline(
        title = stringResource(CommonR.string.signIn_forgot_title),
        lead = stringResource(CommonR.string.signIn_forgot_lead),
    )
    MarqueeTextField(
        value = state.login,
        onValueChange = onLoginChanged,
        icon = Icons.Outlined.Person,
        placeholder = stringResource(CommonR.string.signIn_forgot_loginPlaceholder),
        imeAction = ImeAction.Send,
        onImeAction = send,
        isError = state.error != null,
        enabled = !state.isSending,
        focusRequester = loginFocus,
        modifier = Modifier.padding(top = 24.dp),
    )
    state.error?.let {
        MarqueeErrorText(
            it.text(),
            Modifier.padding(top = 10.dp, start = 4.dp).semantics { liveRegion = LiveRegionMode.Polite },
        )
    }
    MarqueeButton(
        text = stringResource(if (state.isSending) CommonR.string.signIn_forgot_sending else CommonR.string.signIn_forgot_send),
        onClick = send,
        isLoading = state.isSending,
        enabled = !state.isSending,
        modifier = Modifier.padding(top = 14.dp),
    )
}
