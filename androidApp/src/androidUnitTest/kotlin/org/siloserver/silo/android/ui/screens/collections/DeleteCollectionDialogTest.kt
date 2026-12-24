package org.siloserver.silo.android.ui.screens.collections

import android.app.Application
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.lifecycle.SavedStateHandle
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.siloserver.silo.network.api.CollectionApi
import org.siloserver.silo.network.api.SectionApi
import org.siloserver.silo.network.apiv2.ApiV2Gate
import org.siloserver.silo.repository.CollectionRepository
import org.siloserver.silo.repository.SectionRepository

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class DeleteCollectionDialogTest {
    @get:Rule
    val composeRule = createComposeRule()

    /** A page refresh that started before a rename can put the old name back in the page's title. */
    @Test
    fun namesTheVersionItWillDelete() {
        val client = HttpClient(MockEngine { respond("") })
        val viewModel = CollectionDetailViewModel(
            CollectionRepository(CollectionApi(client, ApiV2Gate.Unrestricted)),
            SectionRepository(SectionApi(client)),
            SavedStateHandle(),
        )
        val state = CollectionDetailUiState(
            title = "Old name",
            draftName = "New name",
            dialog = CollectionDialog.Delete,
            editorReady = true,
        )
        composeRule.setContent { ManageCollectionDialog(state, viewModel) }
        composeRule.onNodeWithText("New name", substring = true).assertExists()
        composeRule.onNodeWithText("Old name", substring = true).assertDoesNotExist()
    }
}
