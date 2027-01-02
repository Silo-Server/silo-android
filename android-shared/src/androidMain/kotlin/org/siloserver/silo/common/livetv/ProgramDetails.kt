package org.siloserver.silo.common.livetv

import androidx.annotation.StringRes
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.BasicText
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Star
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.siloserver.silo.common.R
import org.siloserver.silo.model.livetv.TvCredit
import org.siloserver.silo.viewmodel.GuideSelection

/** What the open program is about: as the library tells it, or its guide. */
val GuideSelection.overview: String?
    get() = listOf(item?.overview, cell.program?.description, cell.summary?.overview).firstOrNull { !it.isNullOrBlank() }

/** The people of one role. */
internal data class ProgramCreditLine(@StringRes val label: Int, val people: List<TvCredit>)

/** Each role once, in the order the program first names it. A role this app doesn't know is left out. */
internal fun creditLines(credits: List<TvCredit>): List<ProgramCreditLine> = credits
    .filter { it.name.isNotBlank() }
    .distinct()
    .groupBy { creditLabel(it.role) }
    .mapNotNull { (label, people) -> label?.let { ProgramCreditLine(it, people) } }

@StringRes
private fun creditLabel(role: String): Int? = when (role) {
    "director" -> R.string.web_tv_credit_director
    "actor" -> R.string.web_tv_credit_actor
    "writer" -> R.string.web_tv_credit_writer
    "adapter" -> R.string.web_tv_credit_adapter
    "producer" -> R.string.web_tv_credit_producer
    "composer" -> R.string.web_tv_credit_composer
    "editor" -> R.string.web_tv_credit_editor
    "presenter" -> R.string.web_tv_credit_presenter
    "commentator" -> R.string.web_tv_credit_commentator
    "guest" -> R.string.web_tv_credit_guest
    else -> null
}

/** Who made the program and who is in it, actors with the character they play. Nothing without credits. */
@Composable
fun ProgramCredits(credits: List<TvCredit>, color: Color, quiet: Color, size: Int) {
    val lines = creditLines(credits)
    if (lines.isEmpty()) return
    val style = TextStyle(color = color, fontSize = size.sp, lineHeight = (size * 1.4f).sp, textDirection = TextDirection.Content)
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        lines.forEach { line ->
            // A screen reader says a role and its people in one go.
            Column(Modifier.semantics(mergeDescendants = true) { }) {
                BasicText(stringResource(line.label), style = style.copy(color = quiet, fontWeight = FontWeight.SemiBold))
                if (line.people.all { it.character.isNullOrBlank() }) {
                    BasicText(line.people.joinToString(", ") { it.name }, style = style)
                } else line.people.forEach { person ->
                    BasicText(
                        buildAnnotatedString {
                            append(person.name)
                            person.character?.takeIf { it.isNotBlank() }?.let { withStyle(SpanStyle(quiet)) { append(" · $it") } }
                        },
                        style = style,
                    )
                }
            }
        }
    }
}

/** The guide's star rating as it writes it, "7.5/10", after a star. */
@Composable
fun ProgramStarRating(rating: String, color: Color, size: Int) {
    val spoken = stringResource(R.string.web_tv_detail_starRating, rating)
    Row(
        Modifier.clearAndSetSemantics { contentDescription = spoken },
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        val star = with(LocalDensity.current) { size.sp.toDp() }
        Image(Icons.Rounded.Star, null, Modifier.size(star), colorFilter = ColorFilter.tint(color))
        BasicText(rating, style = TextStyle(color = color, fontSize = size.sp, textDirection = TextDirection.Ltr))
    }
}
