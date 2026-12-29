package org.siloserver.silo.tv.ui.focus

import androidx.compose.runtime.Composable
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged

/**
 * The card a row was left on, by its lazy key, so entering the row again
 * returns to it. It outlives the row's scrolling out of the feed and back.
 *
 * Compose's `focusRestorer` can't be relied on for that. It recognises a card by
 * a composition hash, and in a row that has been away the hash can match another
 * card: moving up through Home landed on a row's ninth card.
 *
 * Like the restorer, it answers every entry into the row from outside, so a
 * request for one card must be made after the row itself has focus.
 */
internal class TvRowPlace(private var key: String? = null) {
    private val requesters = mutableMapOf<String, FocusRequester>()

    /**
     * For the row. Where the remembered card is gone, or nobody has been in the
     * row yet, it is entered at [returning], the card a caller is bringing
     * someone back to, or else at [first].
     */
    fun row(returning: FocusRequester?, first: FocusRequester?): Modifier = Modifier.focusProperties {
        onEnter = { sequenceOf(requesters[key], returning, first).any { it?.requestFocus() == true } }
    }

    /** For each card. Nothing here is state: moving between cards recomposes none of them. */
    fun card(cardKey: String): Modifier =
        Modifier.focusRequester(requesters.getOrPut(cardKey) { FocusRequester() })
            .onFocusChanged { if (it.isFocused) key = cardKey }

    companion object {
        val Saver = Saver<TvRowPlace, String>(save = { it.key }, restore = { TvRowPlace(it) })
    }
}

@Composable
internal fun rememberTvRowPlace(): TvRowPlace = rememberSaveable(saver = TvRowPlace.Saver) { TvRowPlace() }
