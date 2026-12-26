package org.siloserver.silo.common.livetv

import android.app.Application
import android.net.ConnectivityManager
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.launch
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowNetwork
import org.siloserver.silo.livetv.LiveTvStore
import kotlin.test.Test
import kotlin.test.assertEquals

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class LiveTvNetworkWatchTest {
    @Test
    fun onlyANetworkThatCameBackOrChangedIsReported() {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val scope = CoroutineScope(Dispatchers.Unconfined)
        val store = LiveTvStore(LiveTvTestServer(), NoTvSettings, scope, { 0L }, { emptyFlow() })
        var returns = 0
        scope.launch { store.networkReturns.collect { returns++ } }
        val connectivity = context.getSystemService(ConnectivityManager::class.java)
        watchNetworkForLiveTv(context, store)
        val callback = shadowOf(connectivity).networkCallbacks.single()
        val wifi = checkNotNull(connectivity.activeNetwork)

        // The one that was there from the start.
        callback.onAvailable(wifi)
        assertEquals(0, returns)

        val mobile = ShadowNetwork.newInstance(7)
        callback.onAvailable(mobile)
        assertEquals(1, returns)
        callback.onAvailable(mobile)
        assertEquals(1, returns)

        callback.onLost(mobile)
        callback.onAvailable(mobile)
        assertEquals(2, returns)

        // Data Saver and battery limits take the network from the app without losing it.
        callback.onBlockedStatusChanged(mobile, true)
        assertEquals(2, returns)
        callback.onBlockedStatusChanged(mobile, false)
        assertEquals(3, returns)
        callback.onBlockedStatusChanged(mobile, false)
        assertEquals(3, returns)
        scope.cancel()
    }
}
