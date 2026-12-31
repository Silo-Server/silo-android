package org.siloserver.silo.tv.ui.screens.detail

import android.app.Application
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertHeightIsEqualTo
import androidx.compose.ui.test.assertWidthIsEqualTo
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.dp
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.siloserver.silo.common.ui.components.DescriptionTranslationAnnouncer

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class DescriptionTranslationAnnouncerTest {
    @get:Rule
    val composeRule = createComposeRule()

    /** It lies over the page, so at the page's size it would hide the page from TalkBack. */
    @Test
    fun staysTinyWhereThePageStretchesItsChildren() {
        composeRule.setContent {
            Box(Modifier.fillMaxSize(), propagateMinConstraints = true) {
                DescriptionTranslationAnnouncer(contentId = "movie", translating = false, translated = false)
            }
        }

        composeRule.onNode(SemanticsMatcher.keyIsDefined(SemanticsProperties.LiveRegion))
            .assertWidthIsEqualTo(1.dp)
            .assertHeightIsEqualTo(1.dp)
    }
}
