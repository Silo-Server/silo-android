package org.siloserver.silo.android.ui.screens.pin

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.Warning
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import org.koin.compose.koinInject
import org.siloserver.silo.android.ui.components.marquee.MarqueeButton
import org.siloserver.silo.android.ui.components.marquee.MarqueeIconButton
import org.siloserver.silo.android.ui.screens.profiles.PINEntryOverlay
import org.siloserver.silo.common.R as CommonR
import org.siloserver.silo.common.i18n.stringResourceWithNames
import org.siloserver.silo.common.ui.marquee.MarqueeBackdrop
import org.siloserver.silo.common.ui.marquee.MarqueeColors
import org.siloserver.silo.common.ui.marquee.MarqueeScrim
import org.siloserver.silo.common.ui.marquee.MarqueeScrimStyle
import org.siloserver.silo.model.profile.Profile

/**
 * The PIN keypad for a TV, app-wide: a scanned code can arrive on any screen,
 * signed out included. Its own window, so it is above open sheets and dialogs.
 */
@Composable
fun PhonePinHost(controller: PhonePinController = koinInject()) {
    val ui = controller.ui.collectAsState().value ?: return
    Dialog(
        onDismissRequest = controller::close,
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
    ) {
        PhonePinContent(ui, onPin = controller::submit, onTryAgain = controller::tryAgain, onClose = controller::close)
    }
}

@Composable
internal fun PhonePinContent(ui: PhonePinUi, onPin: (String) -> Unit, onTryAgain: () -> Unit, onClose: () -> Unit) {
    Box(Modifier.fillMaxSize()) {
        MarqueeBackdrop()
        when (val step = ui.step) {
            is PhonePinStep.Entry, PhonePinStep.Checking, is PhonePinStep.Limited -> PINEntryOverlay(
                profile = Profile(id = "", name = ui.profileName),
                isVerifying = step == PhonePinStep.Checking,
                error = when (step) {
                    is PhonePinStep.Limited -> pluralStringResource(CommonR.plurals.phonePin_limitedMinutes, step.minutes, step.minutes)
                    is PhonePinStep.Entry -> when (step.error) {
                        PhonePinError.Wrong -> stringResource(CommonR.string.pin_wrong)
                        PhonePinError.LimitedLater -> stringResource(CommonR.string.phonePin_limitedLater)
                        PhonePinError.RequestFailed -> stringResource(CommonR.string.phonePin_requestFailed)
                        null -> null
                    }
                    else -> null
                },
                errorCount = ui.errorCount,
                onPinComplete = onPin,
                onDismiss = onClose,
                prompt = stringResourceWithNames(CommonR.string.phonePin_description, ui.deviceName),
                title = stringResourceWithNames(CommonR.string.phonePin_title, ui.profileName),
                hint = null,
                locked = step is PhonePinStep.Limited,
                messageHeight = 60.dp,
            )
            PhonePinStep.Loading -> Message(onClose) {
                CircularProgressIndicator(color = MarqueeColors.Ink, strokeWidth = 2.dp, modifier = Modifier.size(28.dp))
            }
            PhonePinStep.Done -> Message(onClose) {
                Icon(Icons.Outlined.CheckCircle, contentDescription = null, tint = MarqueeColors.Live, modifier = Modifier.size(56.dp))
                MessageText(stringResource(CommonR.string.phonePin_done))
                MarqueeButton(stringResource(CommonR.string.common_done), onClose)
            }
            PhonePinStep.Failed -> Problem(CommonR.string.phonePin_failed, CommonR.string.common_done, onClose, onClose)
            PhonePinStep.Ended -> Problem(CommonR.string.phonePin_ended, CommonR.string.common_done, onClose, onClose)
            PhonePinStep.Offline -> Problem(CommonR.string.phonePin_requestFailed, CommonR.string.common_tryAgain, onTryAgain, onClose)
            PhonePinStep.LookupLimited -> Problem(CommonR.string.phonePin_limitedLater, CommonR.string.common_tryAgain, onTryAgain, onClose)
        }
    }
}

@Composable
private fun Problem(text: Int, action: Int, onAction: () -> Unit, onClose: () -> Unit) = Message(onClose) {
    Icon(Icons.Outlined.Warning, contentDescription = null, tint = MarqueeColors.Warning, modifier = Modifier.size(56.dp))
    MessageText(stringResource(text))
    MarqueeButton(stringResource(action), onAction)
}

@Composable
private fun MessageText(text: String) = Text(
    text,
    color = MarqueeColors.Ink,
    fontSize = 17.sp,
    lineHeight = 24.sp,
    textAlign = TextAlign.Center,
    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
)

@Composable
private fun Message(onClose: () -> Unit, content: @Composable () -> Unit) {
    MarqueeScrim(MarqueeScrimStyle.Ambient)
    Box(Modifier.fillMaxSize().safeDrawingPadding()) {
        Column(
            Modifier
                .align(Alignment.Center)
                .widthIn(max = 440.dp)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 24.dp, vertical = 64.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(24.dp),
        ) { content() }
        MarqueeIconButton(
            Icons.AutoMirrored.Filled.ArrowBack,
            stringResource(CommonR.string.common_back),
            onClose,
            modifier = Modifier.padding(start = 24.dp, top = 6.dp),
        )
    }
}
