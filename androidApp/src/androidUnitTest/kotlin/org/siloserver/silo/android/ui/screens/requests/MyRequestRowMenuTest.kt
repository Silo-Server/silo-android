package org.siloserver.silo.android.ui.screens.requests

import android.app.Application
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performTouchInput
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.siloserver.silo.model.request.MediaRequest

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class MyRequestRowMenuTest {
    @get:Rule
    val composeRule = createComposeRule()

    /** A title can have several requests, so the menu shows which one it cancels. */
    @Test
    fun theMenuShowsTheVersionAndSeasons() {
        val record = MediaRequest(
            id = "r", mediaType = "series", tmdbId = 1, title = "Show", status = "pending", outcome = "active",
            requestedVersion = "uhd", seasons = listOf(1), createdAt = "", updatedAt = "",
        )
        composeRule.setContent { MyRequestRow(record = record, onOpen = {}, onCancel = {}) }
        composeRule.onNodeWithText("Show").performTouchInput { longClick() }
        composeRule.onNodeWithText("4K · Season 1", useUnmergedTree = true).assertIsDisplayed()
    }
}
