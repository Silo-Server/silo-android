package org.siloserver.silo.android.ui.screens.profiles

import android.app.Application
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.siloserver.silo.model.profile.Profile
import org.siloserver.silo.model.server.ServerEntry
import org.siloserver.silo.network.ServerRegistry
import java.lang.reflect.Proxy
import kotlin.test.assertTrue

/** A 640dp phone with navigation buttons leaves 568dp, too little for the keypad with a tall message area. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "w360dp-h568dp")
class PINEntryOverlayTest {
    @get:Rule
    val compose = createComposeRule()

    /** The avatar looks for the server its picture comes from. */
    @Before
    fun startWithoutServer() {
        val unused = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(ServerRegistry::class.java)) { _, method, _ ->
            error("Unexpected ${method.name}")
        } as ServerRegistry
        val servers = object : ServerRegistry by unused {
            override val activeEntry = MutableStateFlow<ServerEntry?>(null)
        }
        startKoin { modules(module { single<ServerRegistry> { servers } }) }
    }

    @After
    fun stop() = stopKoin()

    @Test
    fun `the last row of the keypad can be reached on a short screen`() {
        showOverlay()

        val zero = compose.onNodeWithContentDescription("0")
        zero.performScrollTo()
        zero.assertIsDisplayed()
        assertTrue(zero.getUnclippedBoundsInRoot().bottom <= compose.onRoot().getUnclippedBoundsInRoot().bottom)
    }

    /** Scrolling delays a key's press, which drops the vibration of a quick tap. */
    @Test
    @Config(qualifiers = "w360dp-h800dp")
    fun `the keypad does not scroll where it fits`() {
        showOverlay()

        compose.onNodeWithContentDescription("0").assertIsDisplayed()
        compose.onNode(hasScrollAction()).assertDoesNotExist()
    }

    private fun showOverlay() {
        compose.setContent {
            PINEntryOverlay(
                profile = Profile(id = "", name = "Alice"),
                isVerifying = false,
                error = null,
                errorCount = 0,
                onPinComplete = {},
                onDismiss = {},
                messageHeight = 60.dp,
            )
        }
    }
}
