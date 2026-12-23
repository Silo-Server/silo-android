package org.siloserver.silo.android.ui.components

import org.siloserver.silo.android.ui.theme.SiloAccent
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.BookmarkAdd
import androidx.compose.material.icons.outlined.BookmarkRemove
import androidx.compose.material.icons.outlined.Cancel
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.Circle
import androidx.compose.material.icons.outlined.FavoriteBorder
import androidx.compose.material.icons.outlined.HeartBroken
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf
import org.siloserver.silo.android.ui.screens.collections.AddToCollectionRow
import org.siloserver.silo.android.ui.screens.collections.rememberCollectionPicker
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import org.siloserver.silo.android.ui.metadata.ManageRow
import org.siloserver.silo.android.ui.metadata.LocalManagement
import org.siloserver.silo.android.ui.metadata.MetadataTarget
import org.siloserver.silo.common.R as CommonR

/**
 * Bundle of optional callbacks for the long-press context menu on a media card.
 *
 * Mirrors the iOS/tvOS card context menu (see iosApp/iosApp/Components/MediaCard.swift).
 * Callers leave callbacks null to omit the corresponding menu item.
 */
data class MediaCardActions(
    val onSetWatched: ((watched: Boolean) -> Unit)? = null,
    val onToggleFavorite: ((favorite: Boolean) -> Unit)? = null,
    val onToggleWatchlist: ((inWatchlist: Boolean) -> Unit)? = null,
    /** Removes the card from its Home row; [removeFromHomeLabel] names the list it leaves. */
    val onRemoveFromHome: (() -> Unit)? = null,
    /** Null names Continue Watching. */
    val removeFromHomeLabel: String? = null,
    val metadata: MetadataTarget? = null,
) {
    internal val hasPersonalActions: Boolean
        get() = onSetWatched != null || onToggleFavorite != null || onToggleWatchlist != null

    val isEmpty: Boolean
        get() = !hasPersonalActions && onRemoveFromHome == null
}

@Composable
private fun MediaCardActions.canManage() = metadata?.supported == true && LocalManagement.current != null

@Composable
internal fun MediaCardActions.hasMenu() = !isEmpty || metadata?.supported == true

/** A collection grid owns its picker because the selected card can disappear during an edit. */
internal val LocalCollectionCardPicker = compositionLocalOf<((MetadataTarget) -> Unit)?> { null }

/**
 * Long-press context menu for [MediaCard] and [BackdropCard]. Renders as a
 * [CardActionMenu] anchored to the press. Each item invokes the
 * matching callback in [actions] then closes the menu.
 */
@Composable
internal fun MediaCardContextMenu(
    menu: CardMenuState,
    actions: MediaCardActions,
    isPlayed: Boolean,
    isFavorite: Boolean,
    isInWatchlist: Boolean,
    isNotInterested: Boolean?,
) {
    if (!actions.hasMenu()) return
    val title = actions.metadata?.takeIf { it.matchable && it.id.isNotBlank() }
    val gridPicker = LocalCollectionCardPicker.current
    val addToCollection = title?.let { target ->
        gridPicker?.let { open -> { open(target) } } ?: rememberCollectionPicker(target.id, target.title)
    }

    val onDismiss = menu::dismiss
    CardActionMenu(menu) {
        actions.onSetWatched?.let { setWatched ->
            WatchedActionRow(
                text = stringResource(if (isPlayed) CommonR.string.menu_card_markUnwatched else CommonR.string.menu_card_markWatched),
                isWatched = isPlayed,
                onClick = {
                    setWatched(!isPlayed)
                    onDismiss()
                },
            )
        }
        actions.onToggleFavorite?.let { toggle ->
            MediaActionRow(
                text = stringResource(if (isFavorite) CommonR.string.detail_more_removeFavorite else CommonR.string.detail_more_addFavorite),
                icon = if (isFavorite) Icons.Outlined.HeartBroken else Icons.Outlined.FavoriteBorder,
                accent = SiloAccent.Rose,
                onClick = {
                    toggle(!isFavorite)
                    onDismiss()
                },
            )
        }
        actions.onToggleWatchlist?.let { toggle ->
            MediaActionRow(
                text = stringResource(if (isInWatchlist) CommonR.string.personal_watchlist_remove else CommonR.string.cardMenu_addWatchlist),
                icon = if (isInWatchlist) Icons.Outlined.BookmarkRemove else Icons.Outlined.BookmarkAdd,
                accent = SiloAccent.Blue,
                onClick = {
                    toggle(!isInWatchlist)
                    onDismiss()
                },
            )
        }
        if (title != null && addToCollection != null) {
            AddToCollectionRow(addToCollection, onDismiss)
            NotInterestedActionRow(title.id, title.type, isNotInterested, onDismiss)
        }
        if (actions.hasPersonalActions && (actions.canManage() || actions.onRemoveFromHome != null)) {
            HorizontalDivider(
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                color = MaterialTheme.colorScheme.onSurface.copy(alpha = .1f),
            )
        }
        actions.onRemoveFromHome?.let { remove ->
            MediaActionRow(
                text = actions.removeFromHomeLabel ?: stringResource(CommonR.string.cardMenu_removeContinueWatching),
                icon = Icons.Outlined.Cancel,
                accent = SiloAccent.Rose,
                destructive = true,
                onClick = {
                    remove()
                    onDismiss()
                },
            )
        }
        ManageRow(actions.metadata, dismiss = onDismiss)
    }
}

@Composable
internal fun WatchedActionRow(text: String, isWatched: Boolean, onClick: () -> Unit) {
    MediaActionRow(
        text = text,
        icon = if (isWatched) Icons.Outlined.Circle else Icons.Outlined.CheckCircle,
        accent = SiloAccent.Mint,
        onClick = onClick,
    )
}
