package org.siloserver.silo.android.ui.screens.book

import androidx.compose.foundation.clickable
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.MenuBook
import androidx.compose.material.icons.outlined.Headphones
import androidx.compose.material.icons.outlined.Layers
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.siloserver.silo.android.ui.components.PosterArtworkAspectRatio
import org.siloserver.silo.android.ui.components.SectionMenuHeading
import org.siloserver.silo.android.ui.components.SiloMenuDivider
import org.siloserver.silo.android.ui.components.SiloMenuItem
import org.siloserver.silo.android.ui.screens.detail.LocalDetailActionsReady
import org.siloserver.silo.android.ui.screens.detail.TrackSelectorRow
import org.siloserver.silo.android.ui.theme.PillShape
import org.siloserver.silo.common.R as CommonR
import org.siloserver.silo.common.audiobook.AudiobookText
import org.siloserver.silo.common.book.BookText
import org.siloserver.silo.common.i18n.LocaleFormat
import org.siloserver.silo.common.i18n.localizedResources
import org.siloserver.silo.model.book.BookEdition
import org.siloserver.silo.model.book.edition
import org.siloserver.silo.model.book.hasSquareBookCover
import org.siloserver.silo.model.book.isBook
import org.siloserver.silo.model.book.otherFormat
import org.siloserver.silo.model.catalog.ItemDetail

/**
 * What the page of an edition knows of its book: the editions to switch
 * between, and the one the other format's button opens. Each callback names its
 * edition, so what a tap started stays with the edition it was made for.
 */
@Immutable
class BookPageEditions(
    val editions: List<BookEdition>,
    val selectedId: String,
    /** What the book has in the format that is not open; null when it has none to open. */
    val otherFormat: BookEdition?,
    /** Width ÷ height of the book's cover. */
    val coverAspectRatio: Float,
    val onSelect: (String) -> Unit,
    val onOpenOtherFormat: (BookEdition) -> Unit,
) {
    val hasChoice: Boolean get() = editions.size > 1
}

/**
 * The editions of [title] while the one with [openId] is on its page. Null for a
 * title that is no book, as an older server's ebook is: that one keeps the page it had.
 */
internal fun bookPageEditions(
    title: ItemDetail,
    openId: String,
    onSelect: (String) -> Unit,
    onOpenOtherFormat: (BookEdition) -> Unit,
): BookPageEditions? {
    if (!title.isBook) return null
    return BookPageEditions(
        editions = title.book?.editions.orEmpty(),
        selectedId = openId,
        otherFormat = title.edition(openId)?.let(title::otherFormat),
        coverAspectRatio = if (title.hasSquareBookCover) 1f else PosterArtworkAspectRatio,
        onSelect = onSelect,
        onOpenOtherFormat = onOpenOtherFormat,
    )
}

/** The Edition row, as a movie with several editions has one: its menu lists the book's audiobooks, then its ebooks. */
@Composable
internal fun BookEditionSelectorRow(book: BookPageEditions) {
    val resources = localizedResources()
    val selected = book.editions.firstOrNull { it.contentId == book.selectedId }
    TrackSelectorRow(
        icon = Icons.Outlined.Layers,
        label = stringResource(CommonR.string.detail_edition),
        value = selected?.let { BookText.editionName(resources, it) }.orEmpty(),
    ) { close ->
        val groups = book.editions.groupBy { it.isAudiobook }.toSortedMap(reverseOrder())
        groups.entries.forEachIndexed { index, (isAudiobook, members) ->
            if (index > 0) SiloMenuDivider()
            SectionMenuHeading(
                stringResource(if (isAudiobook) CommonR.string.library_kind_audiobooks else CommonR.string.library_kind_ebooks),
            )
            members.forEach { edition ->
                SiloMenuItem(
                    label = BookText.editionName(resources, edition),
                    detail = BookText.editionLine(resources, edition, book.editions).takeIf { it.isNotEmpty() },
                    checked = edition.contentId == book.selectedId,
                    onClick = {
                        close()
                        book.onSelect(edition.contentId)
                    },
                )
            }
        }
    }
}

/** Opens the book in the format that is not selected, where the person left off: "Read · 18%", "Listen · 5h 28m left". */
@Composable
internal fun OtherFormatButton(book: BookPageEditions) {
    val edition = book.otherFormat ?: return
    val resources = localizedResources()
    val ratio = edition.progressRatio?.takeIf { it > 0 }
    val length = edition.durationSeconds?.takeIf { it > 0 }
    val label = when {
        edition.isEbook && ratio != null ->
            stringResource(CommonR.string.detail_books_readAt, LocaleFormat.integer(BookText.partWayPercent(ratio)))
        edition.isEbook -> stringResource(CommonR.string.reader_book_read)
        ratio != null && length != null ->
            stringResource(CommonR.string.detail_books_listenLeft, AudiobookText.runtime(resources, length * (1 - ratio)))
        else -> stringResource(CommonR.string.detail_books_listen)
    }
    val ready = LocalDetailActionsReady.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(48.dp)
            .clip(PillShape)
            .background(Color.White.copy(alpha = 0.10f))
            .clickable(enabled = ready, role = Role.Button) { book.onOpenOtherFormat(edition) }
            .padding(horizontal = 24.dp),
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        val tint = Color.White.copy(alpha = if (ready) 0.94f else 0.5f)
        Icon(
            imageVector = if (edition.isEbook) Icons.AutoMirrored.Outlined.MenuBook else Icons.Outlined.Headphones,
            contentDescription = null,
            tint = tint,
            modifier = Modifier.size(17.dp),
        )
        Spacer(Modifier.width(10.dp))
        Text(
            text = label,
            fontSize = 16.sp,
            fontWeight = FontWeight.SemiBold,
            color = tint,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}
