package org.siloserver.silo.common.pairing

import android.app.Application
import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import androidx.test.core.app.ApplicationProvider
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.siloserver.silo.common.network.CleartextConsentStore
import org.siloserver.silo.repository.DeviceLoginRepository
import org.siloserver.silo.network.api.DeviceLoginApi
import java.lang.reflect.Proxy
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Leaves the answer to a registration to the test. */
@Implements(NsdManager::class)
class SilentNsdManager {
    @Implementation
    protected fun init() = Unit

    @Implementation
    protected fun registerService(info: NsdServiceInfo, protocol: Int, listener: NsdManager.RegistrationListener) {
        asked += info to listener
    }

    @Implementation
    protected fun unregisterService(listener: NsdManager.RegistrationListener) = Unit

    companion object {
        val asked = CopyOnWriteArrayList<Pair<NsdServiceInfo, NsdManager.RegistrationListener>>()
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [28], shadows = [SilentNsdManager::class])
class TvPairingAdvertiserTest {
    private inline fun <reified T> unused(): T =
        Proxy.newProxyInstance(T::class.java.classLoader, arrayOf(T::class.java)) { _, method, _ -> error("unused: ${method.name}") } as T

    private val advertiser = TvPairingAdvertiser(
        ApplicationProvider.getApplicationContext<Context>(),
        PairingReceiver(
            authPort = unused(),
            deviceLogin = DeviceLoginRepositoryPort(DeviceLoginRepository(unused<DeviceLoginApi>())),
            identityProvider = { PairingDeviceIdentity(name = "Den TV", deviceId = "tv-1") },
            cleartextConsent = unused<CleartextConsentStore>(),
        ),
    )

    @AfterTest
    fun tearDown() {
        advertiser.stop()
        SilentNsdManager.asked.clear()
    }

    private fun start(): Pair<NsdServiceInfo, NsdManager.RegistrationListener> {
        val before = SilentNsdManager.asked.size
        advertiser.start()
        val until = System.nanoTime() + 10_000_000_000
        while (SilentNsdManager.asked.size == before) {
            check(System.nanoTime() < until) { "nothing was registered" }
            Thread.sleep(5)
        }
        return SilentNsdManager.asked.last()
    }

    @Test
    fun phonesCanFindTheTvOnlyOnceTheSystemSaysSo() {
        val (info, listener) = start()
        assertFalse(advertiser.isRegistered.value, "asked for, not confirmed")
        listener.onServiceRegistered(info)
        assertTrue(advertiser.isRegistered.value)
        advertiser.stop()
        assertFalse(advertiser.isRegistered.value)

        val (refused, refusedListener) = start()
        refusedListener.onRegistrationFailed(refused, NsdManager.FAILURE_INTERNAL_ERROR)
        assertFalse(advertiser.isRegistered.value)
    }

    @Test
    fun aLateAnswerAboutAnEarlierServiceSaysNothing() {
        val (oldInfo, oldListener) = start()
        val (info, listener) = start()
        oldListener.onServiceRegistered(oldInfo)
        assertFalse(advertiser.isRegistered.value)
        listener.onServiceRegistered(info)
        oldListener.onServiceUnregistered(oldInfo)
        assertTrue(advertiser.isRegistered.value)
    }
}
