package org.siloserver.silo.tv.ui.screens.requests

import android.app.Application
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.requestFocus
import java.lang.reflect.Proxy
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.siloserver.silo.common.requests.RequestOptionsDialog
import org.siloserver.silo.model.request.MediaRequest
import org.siloserver.silo.model.request.RequestDraft
import org.siloserver.silo.model.request.RequestOffer
import org.siloserver.silo.model.request.RequestSelection
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.network.api.RequestsApi
import org.siloserver.silo.repository.RequestsRepository
import org.siloserver.silo.viewmodel.RequestDetailUiState
import org.siloserver.silo.viewmodel.RequestDetailViewModel

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class TvRequestDialogsTest {
    @get:Rule
    val composeRule = createComposeRule()

    /** A title can have several requests, so the spoken action names its own. */
    @Test
    fun cancelAndRemoveNameTheVersionAndSeasons() {
        val record = MediaRequest(
            id = "r", mediaType = "series", tmdbId = 1, title = "Show", status = "pending", outcome = "active",
            requestedVersion = "uhd", seasons = listOf(1), createdAt = "", updatedAt = "",
        )
        composeRule.setContent {
            TvRequestActionDialog(TvRequestItem.Record(record), TvRequestAction.entries, onDismiss = {}, onAction = { _, _ -> })
        }
        composeRule.onNodeWithContentDescription("Cancel Request, 4K · Season 1", ignoreCase = true).assertExists()
        composeRule.onNodeWithContentDescription("Remove request, 4K · Season 1", ignoreCase = true).assertExists()
    }

    /** Cancel is disabled while it runs and then leaves with its request; the remote must not lose its place in the dialog. */
    @Test
    fun theDialogKeepsFocusWhenTheFocusedRequestLeaves() {
        val offline = Proxy.newProxyInstance(RequestsApi::class.java.classLoader, arrayOf(RequestsApi::class.java)) { _, _, _ ->
            ApiResult.NetworkError(IllegalStateException("offline"))
        } as RequestsApi
        val viewModel = RequestDetailViewModel(RequestsRepository(offline), "movie", 7)
        fun open(selections: List<RequestSelection>) = RequestDetailUiState(
            optionsOpen = true,
            selectionsSupported = true,
            draft = RequestDraft(titleOffer = RequestOffer(offer = "auto", options = emptyList(), selections = selections)),
        )
        val own = RequestSelection(id = "r1", version = "uhd", status = "pending", requestedByViewer = true, canCancel = true)
        val state = mutableStateOf(open(listOf(own)))
        composeRule.setContent { RequestOptionsDialog(state.value, viewModel, tv = true) }
        composeRule.onNodeWithText("Cancel Request", ignoreCase = true).requestFocus().assertIsFocused()

        state.value = state.value.copy(isCancelling = true)
        composeRule.onNode(isFocused()).assertExists()
        state.value = open(emptyList())
        composeRule.onNode(isFocused()).assertExists()
    }
}
