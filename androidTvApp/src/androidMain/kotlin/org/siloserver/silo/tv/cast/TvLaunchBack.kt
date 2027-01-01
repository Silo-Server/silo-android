package org.siloserver.silo.tv.cast

import android.os.Build
import android.view.KeyEvent
import android.window.BackEvent
import android.window.OnBackAnimationCallback
import android.window.OnBackInvokedDispatcher
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.LocalOnBackPressedDispatcherOwner
import androidx.annotation.RequiresApi
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.remember

// While a phone starts something here, Back ends that and goes no further, whatever screen is up. The screens can't
// tell: the player may be closing already, and a page that was made anew hears of Back before the one that covers it.
// Dialogs and menus have a window of their own, and come first.

/** Before Android 16, where Back is a key. A press is for whatever was going on when it went down. */
internal class TvLaunchBackKey(
    private val comesAsKey: Boolean = Build.VERSION.SDK_INT < Build.VERSION_CODES.BAKLAVA,
    private val endLaunch: () -> Boolean,
) {
    private var taken: Long? = null

    fun handle(event: KeyEvent): Boolean {
        if (!comesAsKey || event.keyCode != KeyEvent.KEYCODE_BACK) return false
        if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) taken = event.downTime.takeIf { endLaunch() }
        return taken == event.downTime
    }
}

/**
 * From Android 16, where the system asks the callbacks first. This one is there only while [isStarting], or it would
 * take Back from the keyboard on the screen. The press that ended the launch is its own to the end.
 */
@RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
internal class TvLaunchBackCallback(
    private val dispatcher: OnBackInvokedDispatcher,
    private val endLaunch: () -> Boolean,
    /** Back as it is without this. */
    private val goOn: () -> Unit,
) : OnBackAnimationCallback {
    var isStarting = false
        set(value) {
            field = value
            update()
        }
    private var isRegistered = false
    private var isTaken = false

    private fun update() {
        val isNeeded = isStarting || isTaken
        if (isNeeded == isRegistered) return
        isRegistered = isNeeded
        if (isNeeded) dispatcher.registerOnBackInvokedCallback(PRIORITY, this) else dispatcher.unregisterOnBackInvokedCallback(this)
    }

    override fun onBackStarted(backEvent: BackEvent) { isTaken = endLaunch() }

    override fun onBackCancelled() = end()

    override fun onBackInvoked() {
        val wasTaken = isTaken
        end()
        if (!wasTaken) goOn()
    }

    private fun end() {
        isTaken = false
        update()
    }

    private companion object {
        /** Before everything in this window. */
        const val PRIORITY = OnBackInvokedDispatcher.PRIORITY_OVERLAY + 1
    }
}

@Composable
internal fun TakeBackForLaunches(receiver: TvSiloCastReceiver, isStarting: Boolean) {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.BAKLAVA) return
    val activity = LocalActivity.current ?: return
    val back = LocalOnBackPressedDispatcherOwner.current?.onBackPressedDispatcher ?: return
    val callback = remember(activity, back, receiver) {
        TvLaunchBackCallback(activity.onBackInvokedDispatcher, receiver::backFromLaunch, back::onBackPressed)
    }
    SideEffect { callback.isStarting = isStarting }
    DisposableEffect(callback) { onDispose { callback.isStarting = false } }
}
