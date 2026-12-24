package org.siloserver.silo.android.ui.screens.audiobook

import android.os.Bundle
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import org.siloserver.silo.android.ui.navigation.Route
import org.siloserver.silo.common.audiobook.AudiobookListener
import org.siloserver.silo.common.audiobook.LastPlayedAudiobook
import org.siloserver.silo.common.audiobook.LastPlayedAudiobookStore
import org.siloserver.silo.common.player.AudiobookPlayerUiState
import org.siloserver.silo.common.player.AudiobookPlayerViewModel
import org.siloserver.silo.network.TokenManager

/**
 * What the audiobook player route asked to play. The fields keep the route's
 * argument types, so the player view model reads the same values here as it
 * would from the route.
 */
data class AudiobookPlaybackRequest(
    val contentId: String,
    val libraryId: String? = null,
    val fileId: String? = null,
    val fromStart: Boolean = false,
    val startPosition: String? = null,
) {
    /**
     * True when opening this request should show the book already playing
     * instead of starting it again: the same book, with no restart, no start
     * offset, and no different file. Resume from the detail page, the mini
     * player, and a downloaded book's row all land here.
     */
    fun continues(active: AudiobookPlaybackRequest): Boolean =
        contentId == active.contentId &&
            !fromStart &&
            startPosition == null &&
            (fileId == null || fileId == active.fileId)

    /** The route that shows the full player for this book without restarting it. */
    fun resumeRoute(): String =
        Route.AudiobookPlayer(contentId = contentId, libraryId = libraryId?.toIntOrNull()).route

    internal fun savedState(): SavedStateHandle = SavedStateHandle(
        mapOf(
            Route.AudiobookPlayer.ARG_CONTENT_ID to contentId,
            "libraryId" to libraryId,
            Route.AudiobookPlayer.ARG_FILE_ID to fileId,
            Route.AudiobookPlayer.ARG_FROM_START to fromStart,
            Route.AudiobookPlayer.ARG_START_POSITION to startPosition,
        ),
    )

    companion object {
        fun from(arguments: Bundle?): AudiobookPlaybackRequest = AudiobookPlaybackRequest(
            contentId = arguments?.getString(Route.AudiobookPlayer.ARG_CONTENT_ID).orEmpty(),
            libraryId = arguments?.getString("libraryId"),
            fileId = arguments?.getString(Route.AudiobookPlayer.ARG_FILE_ID),
            fromStart = arguments?.getBoolean(Route.AudiobookPlayer.ARG_FROM_START, false) ?: false,
            startPosition = arguments?.getString(Route.AudiobookPlayer.ARG_START_POSITION),
        )
    }
}

/** What the page a book is opened from already shows of it (Apple `AudioPlaybackPreview`). */
data class AudiobookPreview(
    val contentId: String,
    val title: String,
    val author: String?,
    val coverUrl: String?,
    val coverThumbhash: String?,
)

/** The audiobook playing now, and the player view model that runs it. */
class ActiveAudiobook(
    val request: AudiobookPlaybackRequest,
    val player: AudiobookPlayerViewModel,
    /** The nav back stack entry that started this session, or the car. */
    internal val openedBy: String,
)

/**
 * Owns the phone's one audiobook playback session, for the whole app, so a book
 * keeps playing after its full player closes, the mini player above the tabs can
 * show and control it (iOS `AudioPlaybackStore`), and Android Auto can start and
 * control one with no phone screen open.
 *
 * The player view model lives in a store of its own rather than in the
 * player route's back stack entry: closing the route minimizes the player,
 * and only [stop] ends the session.
 *
 * [identity] names the signed-in server, account and profile. A session ends
 * when it changes, so a book never keeps playing (and reporting progress)
 * under a different account or profile than the one that started it, nor after
 * its sign-in expired.
 *
 * Main thread only, like the player it drives.
 */
class AudiobookSessions(
    private val identity: StateFlow<Any?>,
    private val createPlayer: (SavedStateHandle) -> AudiobookPlayerViewModel,
    /** Connects a session to the playback service until it is closed. */
    private val connectEngine: (ActiveAudiobook) -> AutoCloseable,
    scope: CoroutineScope,
) {
    private val _active = MutableStateFlow<ActiveAudiobook?>(null)
    val active: StateFlow<ActiveAudiobook?> = _active.asStateFlow()

    /** Whether a car is showing Silo; the book then outlives the phone's screens. */
    val carConnected = MutableStateFlow(false)

    /** How many of the phone's activities are alive. */
    private val phoneScreens = MutableStateFlow(0)

    private var store: ViewModelStore? = null
    private var engine: AutoCloseable? = null

    /** Set just before a page opens the player, which shows it while the book loads. */
    var preview: AudiobookPreview? = null
    private var sessionIdentity: Any? = null

    init {
        scope.launch {
            identity.collect { id -> if (_active.value != null && id != sessionIdentity) stop() }
        }
        // A book left with neither a car nor a phone screen plays on, and ends once it doesn't play.
        scope.launch {
            combine(active, carConnected, phoneScreens) { book, car, screens -> book.takeUnless { car || screens > 0 } }
                .collectLatest { book ->
                    if (book == null) return@collectLatest
                    book.player.uiState.map { it.endsAfterMs() }.distinctUntilChanged().collectLatest { wait ->
                        if (wait == null) return@collectLatest
                        // Also leaves the player's own callback, in which Media3 fails if its controller is released.
                        delay(wait)
                        stop()
                    }
                }
        }
    }

    /** How long a book left behind may stay in this state, or null while it can be heard. */
    private fun AudiobookPlayerUiState.endsAfterMs(): Long? = when {
        isPaused || canRetryPlayback -> LEFT_BEHIND_DELAY_MS
        !isPlaying -> SILENT_DELAY_MS
        else -> null
    }

    /**
     * Returns the player for [request], opened from [entryId] (a back stack
     * entry, or the car): the running one when that entry started it (the
     * activity was recreated) or the request
     * [continues][AudiobookPlaybackRequest.continues] it, otherwise a new
     * session, after stopping the one before.
     */
    fun open(request: AudiobookPlaybackRequest, entryId: String): AudiobookPlayerViewModel {
        _active.value
            ?.takeIf { (it.openedBy == entryId && entryId != OPENED_BY_CAR) || request.continues(it.request) }
            ?.let { return it.player }
        stop()
        val newStore = ViewModelStore()
        val factory = object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T =
                createPlayer(request.savedState()) as T
        }
        val player = ViewModelProvider(newStore, factory)[AudiobookPlayerViewModel::class.java]
        preview?.takeIf { it.contentId == request.contentId }
            ?.let { player.showPreview(it.title, it.author, it.coverUrl, it.coverThumbhash) }
        val session = ActiveAudiobook(request, player, openedBy = entryId)
        store = newStore
        sessionIdentity = identity.value
        _active.value = session
        engine = connectEngine(session)
        return player
    }

    /** Ends the session: saves the position, stops the server session, and
     *  clears the player. The engine then releases the media item.
     *  The job, if any, finishes once the server has been told. */
    fun stop(): Job? {
        val current = _active.value ?: return null
        _active.value = null
        current.player.flushPosition()
        val stopping = current.player.stopPlaybackSession()
        engine?.close()
        engine = null
        store?.clear()
        store = null
        return stopping
    }

    fun onPhoneOpened() {
        phoneScreens.value += 1
    }

    /** [forGood]: closed rather than recreated. The book ends with the last screen, unless a car is playing it. */
    fun onPhoneClosed(forGood: Boolean) {
        phoneScreens.value -= 1
        if (forGood && phoneScreens.value == 0 && !carConnected.value) stop()
    }

    companion object {
        const val OPENED_BY_CAR = "car"

        /** An activity being recreated is gone for a moment, and a pause can be followed by Play. */
        private const val LEFT_BEHIND_DELAY_MS = 2_000L

        /** Without a pause, a book falls silent at its end, between its files, and while its stream waits for the network. */
        private const val SILENT_DELAY_MS = 5 * 60_000L
    }
}

/** The app's audiobook session, provided above the nav host. */
val LocalAudiobookSession = staticCompositionLocalOf<AudiobookSessions?> { null }

/** Remembers [book] as its listener's last, once its title is known, for the car's Resume. */
internal suspend fun LastPlayedAudiobookStore.record(book: ActiveAudiobook, tokens: TokenManager) {
    val listener = AudiobookListener(
        serverId = tokens.getCurrentServerId() ?: return,
        accountId = tokens.getCurrentAccountId() ?: return,
        profileId = tokens.getProfileId() ?: return,
    )
    val loaded = book.player.uiState.first { it.title.isNotBlank() }
    save(
        listener,
        LastPlayedAudiobook(
            contentId = book.request.contentId,
            libraryId = book.request.libraryId?.toIntOrNull(),
            title = loaded.title,
            author = loaded.author,
            coverUrl = loaded.coverUrl,
            startedAtMs = System.currentTimeMillis(),
        ),
    )
}
