package org.siloserver.silo.android.ui.screens.player

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.siloserver.silo.android.ui.components.SiloDropdownMenuItem
import org.siloserver.silo.common.R as CommonR
import org.siloserver.silo.common.ui.LanguageNames

/**
 * The rows of a language menu: the suggested languages under their own
 * heading, each with why it is suggested, then all the others. Without a
 * suggestion the list needs no headings.
 */
@Composable
internal fun LanguageMenuItems(choices: List<LanguageNames.Choice>, onSelect: (String) -> Unit) {
    val (suggested, others) = choices.partition { it.hint != null }
    if (suggested.isNotEmpty()) {
        MenuHeading(stringResource(CommonR.string.subtitleSearch_suggestedHeader))
        suggested.forEach { LanguageMenuItem(it, onSelect) }
        MenuHeading(stringResource(CommonR.string.subtitleSearch_allLanguagesHeader))
    }
    others.forEach { LanguageMenuItem(it, onSelect) }
}

@Composable
private fun LanguageMenuItem(choice: LanguageNames.Choice, onSelect: (String) -> Unit) {
    SiloDropdownMenuItem(
        text = {
            Column {
                Text(choice.name)
                choice.hint?.let { hint ->
                    Text(text = stringResource(hint.label), color = Color.White.copy(alpha = 0.6f), fontSize = 12.sp)
                }
            }
        },
        onClick = { onSelect(choice.code) },
    )
}

@Composable
private fun MenuHeading(text: String) {
    Text(
        text = text,
        color = Color.White.copy(alpha = 0.6f),
        fontSize = 12.sp,
        modifier = Modifier
            .padding(start = 16.dp, end = 16.dp, top = 10.dp, bottom = 4.dp)
            .semantics { heading() },
    )
}
