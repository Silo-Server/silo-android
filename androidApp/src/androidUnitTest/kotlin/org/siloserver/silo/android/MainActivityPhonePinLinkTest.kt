package org.siloserver.silo.android

import android.app.Application
import android.content.Intent
import android.net.Uri
import kotlinx.coroutines.test.runTest
import org.junit.runner.RunWith
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.siloserver.silo.android.ui.screens.pin.PhonePinController
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertNotNull
import kotlin.test.assertNull

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [28])
class MainActivityPhonePinLinkTest {
    @BeforeTest fun setUp() {
        stopKoin()
    }

    @AfterTest fun tearDown() = stopKoin()

    /** Back closes an app opened by a link, and Recents then starts it with that link again. */
    @Test
    fun aPinLinkOpensTheKeypadOnceAndNotAgainFromRecents() = runTest {
        val controller = PhonePinController(backgroundScope)
        startKoin { modules(module { single { controller } }) }
        val link = Intent(Intent.ACTION_VIEW, Uri.parse("silo://pin?x=1"))

        suspend fun launchedWith(intent: Intent) =
            Robolectric.buildActivity(MainActivity::class.java, intent).get().queueExternalRouteFrom(intent)

        launchedWith(Intent(link))
        assertNotNull(controller.ui.value)
        controller.close()

        launchedWith(Intent(link).addFlags(Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY))
        assertNull(controller.ui.value)

        launchedWith(Intent(link))
        assertNotNull(controller.ui.value, "a second link")
    }
}
