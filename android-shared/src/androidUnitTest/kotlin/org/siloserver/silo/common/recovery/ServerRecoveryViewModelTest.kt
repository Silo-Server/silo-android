package org.siloserver.silo.common.recovery

import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.siloserver.silo.model.server.ServerEntry
import org.siloserver.silo.repository.SavedServerCheck
import org.siloserver.silo.repository.ServerRecoveryReason

/** The page about "home", which was reset, while "cabin" is a server that works. */
@OptIn(ExperimentalCoroutinesApi::class)
class ServerRecoveryViewModelTest {
    private val servers = MutableStateFlow(listOf(server("home")))
    private val active = MutableStateFlow<String?>("home")
    private val problem = SavedServerCheck.Recovery("home", ServerRecoveryReason.NeedsSetup)

    @BeforeTest
    fun setUp() = Dispatchers.setMain(UnconfinedTestDispatcher())

    @AfterTest
    fun tearDown() = Dispatchers.resetMain()

    /** Manage servers, add "cabin", and Back to this page. */
    @Test
    fun anotherServerNeitherShowsUnderThisWarningNorIsForgotten() {
        val page = ServerRecoveryViewModel(problem, servers, active) { problem }
        val forgotten = mutableListOf<String>()
        servers.value += server("cabin")
        active.value = "cabin"

        assertEquals("home", page.uiState.value.server?.id)
        assertTrue(page.uiState.value.isDone, "nothing here is about the server that opens now")
        page.forget(forgotten::add)
        assertEquals(emptyList(), forgotten)

        // Leaving that server's sign-in opened the first one again.
        active.value = "home"
        assertFalse(page.uiState.value.isDone)
    }

    private fun server(id: String) = ServerEntry(id = id, url = "https://$id.example")
}
