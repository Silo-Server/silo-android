package org.siloserver.silo.android.ui.screens.profiles

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import org.siloserver.silo.common.ui.marquee.MarqueeBackdrop
import org.siloserver.silo.common.ui.marquee.MarqueeColors
import org.siloserver.silo.model.profile.Profile

/**
 * Covers the app with a profile's picture while the app changes over to it
 * (silo-apple `ProfileOpeningCover`). Closing a profile resets what its cards
 * draw at once, and the next Home paints its saved rows and badges before the
 * server answers for each, so uncovered the two profiles' screens mix.
 */
@Stable
class ProfileOpeningCover {
    var profile by mutableStateOf<Profile?>(null)
        private set
    internal val visibility = MutableTransitionState(false)
    private var home = CompletableDeferred<Unit>()

    /** Returns once the cover hides the app. A device that draws nothing meanwhile, such as one just locked, doesn't hold it up. */
    suspend fun show(profile: Profile) {
        this.profile = profile
        visibility.targetState = true
        withTimeoutOrNull(3_000) { snapshotFlow { visibility.isIdle && visibility.currentState }.first { it } }
    }

    fun hide() {
        profile = null
        visibility.targetState = false
    }

    /** The next Home is about to open: only its load counts from here. */
    fun expectHome() {
        home = CompletableDeferred()
    }

    fun onHomeLoaded() {
        home.complete(Unit)
    }

    suspend fun awaitHome() = home.await()

    companion object {
        internal const val FADE_MS = 200

        /** Longest it stays once the profile is open. A slow Home then shows what it has and fills in. */
        const val LIMIT_MS = 5_000L
    }
}

val LocalProfileOpeningCover = staticCompositionLocalOf<ProfileOpeningCover?> { null }

@Composable
fun ProfileOpeningCoverHost(cover: ProfileOpeningCover) {
    AnimatedVisibility(
        visibleState = cover.visibility,
        enter = fadeIn(tween(ProfileOpeningCover.FADE_MS)),
        exit = fadeOut(tween(ProfileOpeningCover.FADE_MS)),
    ) {
        // Keep the profile while the cover fades out.
        var shown by remember { mutableStateOf(cover.profile) }
        cover.profile?.let { shown = it }
        BackHandler(enabled = cover.profile != null) {}
        // Most switches finish before a spinner would help.
        var showsProgress by remember { mutableStateOf(false) }
        LaunchedEffect(Unit) {
            delay(1_000)
            showsProgress = true
        }
        val progressAlpha by animateFloatAsState(if (showsProgress) 1f else 0f, label = "coverProgress")
        Box(
            Modifier
                .fillMaxSize()
                .pointerInput(Unit) {
                    awaitPointerEventScope { while (true) awaitPointerEvent().changes.forEach { it.consume() } }
                },
            contentAlignment = Alignment.Center,
        ) {
            MarqueeBackdrop()
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(28.dp),
            ) {
                shown?.let {
                    Box(Modifier.width(200.dp), contentAlignment = Alignment.TopCenter) {
                        ProfileTile(profile = it, size = 112.dp, enabled = true, onTap = {})
                    }
                }
                CircularProgressIndicator(
                    color = MarqueeColors.Ink,
                    strokeWidth = 2.dp,
                    modifier = Modifier.size(28.dp).alpha(progressAlpha),
                )
            }
        }
    }
}
