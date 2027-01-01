package org.siloserver.silo.android.ui.screens.cast

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import org.koin.compose.koinInject
import org.siloserver.silo.android.cast.SiloCastArtwork
import org.siloserver.silo.android.cast.SiloCastControllerState
import org.siloserver.silo.android.cast.SiloCastPlay
import org.siloserver.silo.android.cast.followCastArtwork
import org.siloserver.silo.android.cast.resolveCastArtwork
import org.siloserver.silo.android.cast.viewer
import org.siloserver.silo.android.cast.withTitle
import org.siloserver.silo.livetv.LiveTvStore
import org.siloserver.silo.network.ServerRegistry
import org.siloserver.silo.repository.CatalogRepository

/**
 * Poster/backdrop artwork for the cast remote, resolved from the `contentId`
 * already present in the control playback state — no wire-protocol field
 * needed. Mirrors silo-apple's `SiloControlArtworkResolver`: cached item
 * detail first, then the API, degrading silently to no artwork.
 *
 * Episodes use the portrait series poster on the remote and the mini card,
 * and a wide backdrop only when the show has no poster. The Android media
 * session shares the same resolver.
 */
@Composable
fun rememberSiloCastArtwork(contentId: String?): SiloCastArtwork {
    val prefs = org.siloserver.silo.common.cards.LocalEpisodeSpoilerPrefs.current
    val repository: CatalogRepository = koinInject()
    val active by koinInject<ServerRegistry>().activeEntry.collectAsState()
    val owner = active?.let { Triple(it.id, it.accountId, it.profileId) }
    // Clear the image synchronously on an item or viewer change, even when
    // the new server uses the same content id.
    var artwork by remember(contentId, owner, prefs) { mutableStateOf(SiloCastArtwork()) }
    LaunchedEffect(contentId, owner, prefs) {
        if (owner != null && !contentId.isNullOrBlank()) {
            artwork = resolveCastArtwork(repository, contentId, prefs)
        }
    }
    return artwork
}

/** The artwork of what is on the TV or on its way there: a title, or a channel with what it shows now. */
@Composable
fun rememberSiloCastArtwork(state: SiloCastControllerState): SiloCastArtwork {
    val channelId = state.channelId
    val title = rememberSiloCastArtwork(if (state.launch != null) state.launch.contentId else state.playbackState?.contentId)
    if (channelId == null) return title
    return rememberChannelArtwork(channelId, state.launch?.channel).withTitle(title)
}

/** What channel [channelId] shows now. */
@Composable
internal fun rememberChannelArtwork(channelId: String, launched: SiloCastPlay.Channel? = null): SiloCastArtwork {
    val store: LiveTvStore = koinInject()
    val active by koinInject<ServerRegistry>().activeEntry.collectAsState()
    val owner = active?.viewer
    // What this phone knew of it belongs to who picked it, also when this remote opens later.
    val known = launched?.takeIf { it.pickedBy == owner }?.channel
    var artwork by remember(channelId, owner) { mutableStateOf(SiloCastArtwork(isChannel = true, channel = known)) }
    // This phone's own server, by the channel's ID. A profile that may not see it has only the TV's text.
    LaunchedEffect(channelId, owner, store) { store.followCastArtwork(channelId) { artwork = it } }
    return artwork
}
