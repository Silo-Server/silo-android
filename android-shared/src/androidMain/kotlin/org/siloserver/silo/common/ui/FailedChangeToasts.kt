package org.siloserver.silo.common.ui

import android.content.Context
import android.widget.Toast
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.platform.LocalContext
import org.siloserver.silo.common.R
import org.siloserver.silo.common.i18n.errorText
import org.siloserver.silo.common.i18n.text
import org.siloserver.silo.common.i18n.uiText
import org.siloserver.silo.repository.PersonalDataRepository
import org.siloserver.silo.repository.SectionRepository
import org.siloserver.silo.repository.WatchedChangeFailure

/**
 * Says when a watched change or a removal from Continue Watching or Next Up
 * fails, on whichever screen it was made. The menu has closed by then and the
 * card just goes back to how it was, so nothing else explains it.
 */
@Composable
fun FailedChangeToasts(personalData: PersonalDataRepository, sections: SectionRepository) {
    val context = LocalContext.current
    LaunchedEffect(context, personalData) {
        personalData.watchedFailures.collect { context.showLongToast(it.message(context)) }
    }
    LaunchedEffect(context, sections) {
        sections.dismissalFailures.collect { context.showLongToast(it.errorText(R.string.home_updateFailed_message).text(context)) }
    }
}

private fun WatchedChangeFailure.message(context: Context): String = uiText(
    if (watched) R.string.shell_card_markWatchedFailed else R.string.shell_card_markUnwatchedFailed,
    result.errorText(R.string.shell_card_markFailedRetry),
).text(context)

private fun Context.showLongToast(message: String) = Toast.makeText(this, message, Toast.LENGTH_LONG).show()
