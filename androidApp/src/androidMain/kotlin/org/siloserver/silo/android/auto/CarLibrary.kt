@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package org.siloserver.silo.android.auto

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import androidx.annotation.StringRes
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.session.CommandButton
import androidx.media3.session.LibraryResult
import androidx.media3.session.MediaConstants
import androidx.media3.session.MediaLibraryService.LibraryParams
import androidx.media3.session.MediaLibraryService.MediaLibrarySession
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSession.ConnectionResult
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionCommands
import androidx.media3.session.SessionError
import androidx.media3.session.SessionResult
import com.google.common.collect.ImmutableList
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import com.google.common.util.concurrent.SettableFuture
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.siloserver.silo.android.MainActivity
import org.siloserver.silo.android.ui.screens.audiobook.ActiveAudiobook
import org.siloserver.silo.android.ui.screens.audiobook.AudiobookPlaybackRequest
import org.siloserver.silo.android.ui.screens.audiobook.AudiobookSessions
import org.siloserver.silo.common.R
import org.siloserver.silo.common.audiobook.LastPlayedAudiobookStore
import org.siloserver.silo.common.i18n.AppLocales
import org.siloserver.silo.common.player.PlaybackLibrary
import org.siloserver.silo.common.player.PlaybackLibraryCallback
import org.siloserver.silo.common.player.PlaybackSessionLifecycle
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.repository.AuthRepository
import org.siloserver.silo.repository.PersonalDataRepository

/**
 * Silo in Android Auto: audiobooks to browse, search and play, with the phone's
 * one audiobook session behind them (silo-apple `CarPlayController`).
 *
 * Choosing a book opens it through [AudiobookSessions], as the phone does, and
 * that session loads the engine once the server has answered. So a request to
 * play here never returns items for Media3 to load itself.
 */
class CarLibrary(
    private val context: Context,
    private val tree: CarBrowseTree,
    private val sessions: AudiobookSessions,
    private val access: CarAccess,
    private val callers: CarCallers,
    private val lastPlayed: LastPlayedAudiobookStore,
    private val personal: PersonalDataRepository,
    private val auth: AuthRepository,
    private val playback: PlaybackSessionLifecycle,
    private val identity: StateFlow<Any?>,
) : PlaybackLibrary {
    private var scope: CoroutineScope? = null
    private var session: MediaLibrarySession? = null

    /** The lists a car has opened, some of them since closed. */
    private val openLists = mutableSetOf<String>()

    /** Android Auto has browsed Silo. Media3 doesn't report that it stopped; [carConnection] does. */
    private val carBrowsed = MutableStateFlow(false)

    override fun onSessionCreated(session: MediaLibrarySession) {
        this.session = session
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        this.scope = scope
        scope.launch { identity.drop(1).collect { access.usedInCar = false } }
        scope.launch {
            // Another profile's lists must not stay on the car's screen, nor any while the phone asks who is watching.
            merge(identity.drop(1), access.phoneIsChoosing.drop(1)).collect {
                openLists.removeAll { session.getSubscribedControllers(it).isEmpty() }
                refresh(openLists)
            }
        }
        scope.launch {
            combine(carBrowsed, carConnection(context)) { browsed, connected -> browsed && connected }
                .distinctUntilChanged()
                .collect { connected ->
                    sessions.carConnected.value = connected
                    access.usedInCar = connected && session.player.isPlaying
                    offerButtons()
                }
        }
        session.player.addListener(object : Player.Listener {
            private var heard = false
            private var refusedAtMs = Long.MIN_VALUE / 2

            override fun onIsPlayingChanged(isPlaying: Boolean) {
                if (!isPlaying) return
                heard = true
                if (sessions.carConnected.value) access.usedInCar = true
            }

            /**
             * With the phone locked, Android refuses sound until the playback service is in the
             * foreground, and the refused start is what puts it there. So a start the car asked
             * for gets one more try. A book that was heard and then lost the sound to another
             * app stays paused.
             */
            override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                if (playWhenReady) {
                    heard = false
                    return
                }
                val now = SystemClock.elapsedRealtime()
                val refused = reason == Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_FOCUS_LOSS && !heard
                if (!refused || !sessions.carConnected.value || now - refusedAtMs < REFUSED_AGAIN_MS) return
                refusedAtMs = now
                scope.launch {
                    delay(FOREGROUND_DELAY_MS)
                    if (!session.player.playWhenReady && mayStart(session.player)) session.player.play()
                }
            }
        })
        // Chapters, Resume and the car's buttons follow what is playing.
        scope.launch {
            sessions.active.collectLatest { book ->
                refresh(PLAYING_LISTS)
                offerButtons()
                if (book == null) return@collectLatest
                book.player.uiState.first { it.chapters.isNotEmpty() }
                refresh(PLAYING_LISTS)
            }
        }
        scope.launch {
            sessions.active.collectLatest { book ->
                if (book == null) return@collectLatest showFailure(null)
                book.player.uiState
                    .map { if (it.canRetryPlayback) it.errorRes ?: R.string.audiobook_error_playbackFailed else null }
                    .distinctUntilChanged()
                    .collect(::showFailure)
            }
        }
    }

    override fun onSessionReleased() {
        scope?.cancel()
        scope = null
        session = null
        openLists.clear()
        carBrowsed.value = false
        sessions.carConnected.value = false
        access.usedInCar = false
    }

    override fun keepsPlayingWithoutApp(): Boolean = sessions.carConnected.value && sessions.active.value != null

    override val callback = object : PlaybackLibraryCallback() {
        override fun onConnect(session: MediaSession, controller: MediaSession.ControllerInfo): ConnectionResult {
            if (!callers.mayBrowse(controller)) {
                // No library. Those Media3 trusts control what is playing, the rest only see it.
                return if (controller.isTrusted) {
                    accept(session, controller, ConnectionResult.DEFAULT_SESSION_COMMANDS, OTHER_APP_PLAYER_COMMANDS)
                } else {
                    accept(session, controller, ConnectionResult.DEFAULT_UNTRUSTED_SESSION_COMMANDS, ConnectionResult.DEFAULT_UNTRUSTED_PLAYER_COMMANDS)
                }
            }
            if (!session.isCar(controller)) {
                return accept(session, controller, ConnectionResult.DEFAULT_SESSION_AND_LIBRARY_COMMANDS, ConnectionResult.DEFAULT_PLAYER_COMMANDS)
            }
            carBrowsed.value = true
            return accept(session, controller, CAR_SESSION_COMMANDS, CAR_PLAYER_COMMANDS)
        }

        private fun accept(
            session: MediaSession,
            controller: MediaSession.ControllerInfo,
            sessionCommands: SessionCommands,
            playerCommands: Player.Commands,
        ): ConnectionResult = ConnectionResult.AcceptedResultBuilder(session, controller)
            .setAvailableSessionCommands(sessionCommands)
            .setAvailablePlayerCommands(playerCommands)
            .build()

        override fun onPostConnect(session: MediaSession, controller: MediaSession.ControllerInfo) {
            if (session.isMediaNotificationController(controller)) offerButtons()
        }

        override fun onGetLibraryRoot(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            params: LibraryParams?,
        ): ListenableFuture<LibraryResult<MediaItem>> = Futures.immediateFuture(
            // A "recent" root would promise a resumption card in the phone's own
            // media controls, which Silo doesn't offer.
            if (params?.isRecent == true) {
                LibraryResult.ofError(SessionError.ERROR_NOT_SUPPORTED)
            } else {
                LibraryResult.ofItem(tree.root, params)
            },
        )

        /** Media3 drops a subscription this doesn't accept, and the car then never hears that a list changed. */
        override fun onSubscribe(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            parentId: String,
            params: LibraryParams?,
        ): ListenableFuture<LibraryResult<Void>> {
            if (!callers.mayBrowse(browser)) return Futures.immediateFuture(LibraryResult.ofError(SessionError.ERROR_PERMISSION_DENIED))
            openLists += parentId
            return Futures.immediateFuture(LibraryResult.ofVoid(params))
        }

        override fun onGetChildren(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            parentId: String,
            page: Int,
            pageSize: Int,
            params: LibraryParams?,
        ): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> = answer(browser) { state ->
            when (state) {
                is CarAccess.State.Ready -> LibraryResult.ofItemList(
                    tree.children(parentId, state.listener).page(page, pageSize), params,
                )
                CarAccess.State.SignedOut -> refused(R.string.error_authentication_required, R.string.common_signIn)
                CarAccess.State.NeedsProfile ->
                    refused(R.string.settings_profilePrefs_chooseProfile, R.string.menu_switchProfile)
            }
        }

        override fun onSearch(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            query: String,
            params: LibraryParams?,
        ): ListenableFuture<LibraryResult<Void>> = answer(browser) { state ->
            val found = state.search(query)
            session.notifySearchResultChanged(browser, query, found.size, params)
            LibraryResult.ofVoid(params)
        }

        override fun onGetSearchResult(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            query: String,
            page: Int,
            pageSize: Int,
            params: LibraryParams?,
        ): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> = answer(browser) { state ->
            LibraryResult.ofItemList(state.search(query).page(page, pageSize), params)
        }

        override fun onSetMediaItems(
            mediaSession: MediaSession,
            controller: MediaSession.ControllerInfo,
            mediaItems: MutableList<MediaItem>,
            startIndex: Int,
            startPositionMs: Long,
        ): ListenableFuture<MediaSession.MediaItemsWithStartPosition> {
            val item = mediaItems.firstOrNull()
            val query = item?.requestMetadata?.searchQuery
            // Silo's own players hand over loadable items; the car sends a choice from the lists or a spoken request.
            if (callers.isSilo(controller.uid) || !callers.mayBrowse(controller) || item == null) {
                return super.onSetMediaItems(mediaSession, controller, mediaItems, startIndex, startPositionMs)
            }
            scope?.launch {
                val state = accessNow() as? CarAccess.State.Ready ?: return@launch
                when {
                    query == null -> choose(item.mediaId)
                    query.isBlank() -> resume(state, mediaSession)
                    else -> {
                        val found = tree.search(query).firstOrNull() ?: return@launch
                        // Asked by one listener, so it isn't played for another who has taken over since.
                        if (accessNow() == state) choose(found.mediaId)
                    }
                }
            }
            return openedElsewhere()
        }

        /**
         * What the phone left paused is also in the car's player. A video stays
         * paused, and so does a book while Silo wants a profile chosen: playing
         * counts as using the profile, which would open its lists too.
         */
        @Deprecated("Media3 prefers a wrapped player, which can't tell which controller asked.")
        override fun onPlayerCommandRequest(
            session: MediaSession,
            controller: MediaSession.ControllerInfo,
            playerCommand: Int,
        ): Int {
            val starts = playerCommand == Player.COMMAND_PLAY_PAUSE && !session.player.playWhenReady
            return if (starts && session.isCar(controller) && !mayStart(session.player)) {
                SessionError.ERROR_PERMISSION_DENIED
            } else {
                SessionResult.RESULT_SUCCESS
            }
        }

        /** Play with nothing loaded: a car does this when it connects. */
        override fun onPlaybackResumption(
            mediaSession: MediaSession,
            controller: MediaSession.ControllerInfo,
            isForPlayback: Boolean,
        ): ListenableFuture<MediaSession.MediaItemsWithStartPosition> {
            if (!callers.mayBrowse(controller)) return super.onPlaybackResumption(mediaSession, controller, isForPlayback)
            if (isForPlayback) {
                scope?.launch { (access.state(false) as? CarAccess.State.Ready)?.let { resume(it, mediaSession) } }
            }
            return openedElsewhere()
        }

        override fun onCustomCommand(
            session: MediaSession,
            controller: MediaSession.ControllerInfo,
            customCommand: SessionCommand,
            args: Bundle,
        ): ListenableFuture<SessionResult> {
            val action = Action.entries.firstOrNull { it.command.customAction == customCommand.customAction && callers.mayBrowse(controller) }
                ?: return super.onCustomCommand(session, controller, customCommand, args)
            if (access.awaitsProfile() && !session.player.playWhenReady) {
                return Futures.immediateFuture(SessionResult(SessionError.ERROR_PERMISSION_DENIED))
            }
            val done = SettableFuture.create<SessionResult>()
            scope?.launch {
                try {
                    if (perform(action)) done.set(SessionResult(SessionResult.RESULT_SUCCESS))
                } finally {
                    if (!done.isDone) done.set(SessionResult(SessionError.ERROR_UNKNOWN))
                }
            } ?: done.set(SessionResult(SessionError.ERROR_SESSION_DISCONNECTED))
            return done
        }
    }

    /** With nothing loaded, [PlaybackLibraryCallback.onPlaybackResumption] decides. */
    private fun mayStart(player: Player): Boolean {
        val loaded = player.currentMediaItem ?: return true
        return loaded.mediaMetadata.mediaType == MediaMetadata.MEDIA_TYPE_AUDIO_BOOK && !access.awaitsProfile()
    }

    // ---- What a choice does ----

    private fun choose(id: String) {
        val path = id.split('/').map(Uri::decode)
        when (path[0]) {
            CarBrowseTree.BOOK -> path.getOrNull(1)?.let { play(it, path.getOrNull(2)) }
            CarBrowseTree.CHAPTER -> {
                // The chapters on the car's screen can be those of the book before.
                val book = sessions.active.value?.takeIf { it.request.contentId == path.getOrNull(1) } ?: return
                val index = path.getOrNull(2)?.toIntOrNull() ?: return
                book.player.uiState.value.chapters.getOrNull(index)?.let(book.player::jumpToChapter)
            }
        }
    }

    private fun play(contentId: String, libraryId: String?, fromStart: Boolean = false) {
        val request = AudiobookPlaybackRequest(contentId, libraryId?.takeIf { it.isNotEmpty() }, fromStart = fromStart)
        val player = sessions.open(request, AudiobookSessions.OPENED_BY_CAR)
        val state = player.uiState.value
        if (state.isPaused || state.canRetryPlayback) player.togglePlay()
    }

    private fun resume(state: CarAccess.State.Ready, session: MediaSession) {
        val active = sessions.active.value
        if (active != null) return play(active.request.contentId, active.request.libraryId)
        val book = lastPlayed.get(state.listener) ?: return
        // A video may have been paused on the phone; the car asked for the book.
        if (!session.player.isPlaying) play(book.contentId, book.libraryId?.toString())
    }

    /** Returns whether it was done. */
    private suspend fun perform(action: Action): Boolean {
        val book = sessions.active.value ?: return false
        when (action) {
            Action.SkipBack -> book.player.skipBack()
            Action.SkipForward -> book.player.skipForward()
            Action.PreviousChapter -> book.player.skipToPreviousChapter()
            Action.NextChapter -> book.player.skipToNextChapter()
            Action.Speed -> {
                val now = book.player.uiState.value.playbackSpeed
                book.player.setSpeed(SPEEDS.firstOrNull { it > now + 0.001f } ?: SPEEDS.first())
            }
            Action.StartOver -> {
                sessions.stop()
                play(book.request.contentId, book.request.libraryId, fromStart = true)
            }
            Action.MarkFinished -> return markFinished(book)
        }
        return true
    }

    private suspend fun markFinished(book: ActiveAudiobook): Boolean {
        val state = access.state(true) as? CarAccess.State.Ready ?: return false
        // With no answer from the server the book just plays on.
        if (auth.getCurrentUser() !is ApiResult.Success || sessions.active.value !== book) return false
        // Stopped first, and written once: a position saved after the mark puts the book back
        // in progress, and the server counts marking it again as another play.
        val playing = book.player.uiState.value.sessionId
        sessions.stop()
        if (playing != null) {
            playback.stopAsync(playing)
            withTimeoutOrNull(STOP_WAIT_MS) { playback.awaitPendingStop() }
        }
        if (access.state(true) != state) return false
        val contentId = book.request.contentId
        if (personal.setWatched(contentId, true) !is ApiResult.Success) return false
        lastPlayed.clear(state.listener, contentId)
        return true
    }

    // ---- Buttons and answers ----

    private enum class Action(@StringRes val label: Int, val icon: Int, val slot: Int = CommandButton.SLOT_OVERFLOW) {
        SkipBack(R.string.audiobook_skipInterval_back, CommandButton.ICON_SKIP_BACK, CommandButton.SLOT_BACK),
        SkipForward(R.string.audiobook_skipInterval_forward, CommandButton.ICON_SKIP_FORWARD, CommandButton.SLOT_FORWARD),
        PreviousChapter(R.string.audiobook_transport_previousChapter, CommandButton.ICON_PREVIOUS),
        NextChapter(R.string.audiobook_transport_nextChapter, CommandButton.ICON_NEXT),
        Speed(R.string.player_speed_title, CommandButton.ICON_PLAYBACK_SPEED),
        MarkFinished(R.string.detail_audiobook_markFinished, CommandButton.ICON_CHECK_CIRCLE_UNFILLED),
        StartOver(R.string.detail_startOver, CommandButton.ICON_UNDEFINED),
        ;

        val command = SessionCommand("org.siloserver.silo.car.$name", Bundle.EMPTY)
    }

    /**
     * Android Auto takes its buttons from the same media session as the phone's own
     * media controls, so they are there only while a car is connected to a book.
     */
    private fun offerButtons() {
        val session = session ?: return
        val controls = session.mediaNotificationControllerInfo ?: return
        if (sessions.carConnected.value && sessions.active.value != null) {
            session.setAvailableCommands(controls, CAR_SESSION_COMMANDS, CAR_PLAYER_COMMANDS)
            session.setMediaButtonPreferences(controls, Action.entries.map(::button))
        } else {
            session.setAvailableCommands(
                controls,
                ConnectionResult.DEFAULT_SESSION_AND_LIBRARY_COMMANDS,
                ConnectionResult.DEFAULT_PLAYER_COMMANDS,
            )
            session.setMediaButtonPreferences(controls, emptyList())
        }
    }

    /** A book that couldn't start leaves an empty player, so the car shows why. Choosing it again retries. */
    private fun showFailure(@StringRes message: Int?) {
        val session = session ?: return
        val controls = session.mediaNotificationControllerInfo ?: return
        val failure = message?.takeIf { sessions.carConnected.value }
            ?.let { PlaybackException(words(it), null, PlaybackException.ERROR_CODE_REMOTE_ERROR) }
        session.setPlaybackException(controls, failure)
        // Clearing a failure puts back the commands from before it.
        if (failure == null) offerButtons()
    }

    private fun button(action: Action): CommandButton = CommandButton.Builder(action.icon)
        .setDisplayName(words(action.label))
        .setSessionCommand(action.command)
        .setSlots(action.slot)
        .apply { if (action == Action.StartOver) setCustomIconResId(org.siloserver.silo.android.R.drawable.ic_car_start_over) }
        .build()

    private fun words(@StringRes id: Int): String = AppLocales.wrap(context).getString(id)

    private fun MediaSession.isCar(controller: MediaSession.ControllerInfo): Boolean =
        isAutoCompanionController(controller) || isAutomotiveController(controller)

    private fun List<MediaItem>.page(page: Int, size: Int): List<MediaItem> =
        if (size == Int.MAX_VALUE) takeIf { page == 0 }.orEmpty() else drop(page * size).take(size)

    /** Something only the phone can settle: the car says so and offers to open Silo there. */
    private fun <T : Any> refused(@StringRes message: Int, @StringRes button: Int): LibraryResult<T> {
        val open = PendingIntent.getActivity(
            context, 0, Intent(context, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE,
        )
        val extras = Bundle().apply {
            putString(MediaConstants.EXTRAS_KEY_ERROR_RESOLUTION_ACTION_LABEL_COMPAT, words(button))
            putParcelable(MediaConstants.EXTRAS_KEY_ERROR_RESOLUTION_ACTION_INTENT_COMPAT, open)
        }
        return LibraryResult.ofError(
            SessionError(SessionError.ERROR_SESSION_AUTHENTICATION_EXPIRED, words(message), extras),
            LibraryParams.Builder().setExtras(extras).build(),
        )
    }

    /** The session loads the book itself, so there is nothing for Media3 to set. */
    private fun openedElsewhere(): ListenableFuture<MediaSession.MediaItemsWithStartPosition> =
        Futures.immediateFailedFuture(UnsupportedOperationException("AudiobookSessions loads the book"))

    /** Asks whoever has one of [lists] open to read it again. */
    private fun refresh(lists: Collection<String>) {
        lists.forEach { session?.notifyChildrenChanged(it, Int.MAX_VALUE, null) }
    }

    private suspend fun accessNow(): CarAccess.State = access.state(session?.player?.isPlaying == true)

    private suspend fun CarAccess.State.search(query: String): List<MediaItem> =
        if (this is CarAccess.State.Ready) tree.search(query) else emptyList()

    /** [build] waits for the server, and the phone can meanwhile change profile or ask who is watching: then it starts over. */
    private suspend fun <T> forListener(build: suspend (CarAccess.State) -> T): T {
        while (true) {
            val state = accessNow()
            val built = build(state)
            if (accessNow() == state) return built
        }
    }

    private fun <T : Any> answer(
        browser: MediaSession.ControllerInfo,
        build: suspend (CarAccess.State) -> LibraryResult<T>,
    ): ListenableFuture<LibraryResult<T>> {
        // onConnect already withholds these commands; a list is still never built for anyone else.
        if (!callers.mayBrowse(browser)) return Futures.immediateFuture(LibraryResult.ofError(SessionError.ERROR_PERMISSION_DENIED))
        val scope = scope ?: return Futures.immediateFuture(LibraryResult.ofError(SessionError.ERROR_SESSION_DISCONNECTED))
        val future = SettableFuture.create<LibraryResult<T>>()
        scope.launch {
            try {
                future.set(forListener(build))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // An id this version never handed out, for one. The phone's app must not crash over it.
                Log.w(TAG, "car list failed", e)
            } finally {
                // A cancelled scope or a failure must not leave the car waiting.
                if (!future.isDone) future.set(LibraryResult.ofError(SessionError.ERROR_UNKNOWN))
            }
        }
        return future
    }

    private companion object {
        const val TAG = "CarLibrary"

        /** Long enough for the refused start to bring the service to the foreground. */
        const val FOREGROUND_DELAY_MS = 500L

        /** A second refusal this soon has another cause, such as a phone call. */
        const val REFUSED_AGAIN_MS = 5_000L

        /** Longest a car's button waits for the server to end a book's session. */
        const val STOP_WAIT_MS = 5_000L
        val PLAYING_LISTS = listOf(CarBrowseTree.HOME, CarBrowseTree.CHAPTERS)
        val SPEEDS = listOf(0.75f, 1f, 1.25f, 1.5f, 1.75f, 2f, 2.5f, 3f)
        val CAR_SESSION_COMMANDS: SessionCommands = ConnectionResult.DEFAULT_SESSION_AND_LIBRARY_COMMANDS.buildUpon()
            .apply { Action.entries.forEach { add(it.command) } }
            .build()

        // Other apps can control playback, not replace it.
        val OTHER_APP_PLAYER_COMMANDS: Player.Commands = ConnectionResult.DEFAULT_PLAYER_COMMANDS.buildUpon()
            .removeAll(Player.COMMAND_SET_MEDIA_ITEM, Player.COMMAND_CHANGE_MEDIA_ITEMS)
            .build()

        // A book is one item to the player, so "previous" would start it over from the beginning.
        val CAR_PLAYER_COMMANDS: Player.Commands = ConnectionResult.DEFAULT_PLAYER_COMMANDS.buildUpon()
            .removeAll(Player.COMMAND_SEEK_TO_PREVIOUS, Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM)
            .build()
    }
}
