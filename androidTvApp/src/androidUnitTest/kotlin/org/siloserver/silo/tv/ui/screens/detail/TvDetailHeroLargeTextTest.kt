package org.siloserver.silo.tv.ui.screens.detail

import android.app.Application
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.height
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.siloserver.silo.tv.ui.theme.SiloTvTheme

/** A series hero keeps its synopsis lines and Play at every system font size. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "w960dp-h540dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class TvDetailHeroLargeTextTest {
    @get:Rule
    val composeRule = createComposeRule()

    private val overview = "A long synopsis that fills every line it is given. ".repeat(12).trim()

    private fun show(fontScale: Float, tabs: Boolean) {
        composeRule.setContent {
            CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, fontScale)) {
                SiloTvTheme {
                    TvDetailHero(
                        title = "Pilot",
                        seriesTitle = "Show",
                        logoUrl = "https://example.invalid/logo.png",
                        backdropUrl = null,
                        backdropThumbhash = null,
                        sourceTokens = listOf("Series"),
                        ratingChip = null,
                        overview = overview,
                        tagline = null,
                        factsLine = emptyList(),
                        directorText = "Starring Someone",
                        actions = { Box(Modifier.size(38.dp).testTag("play")) },
                        playbackSummary = { Box(Modifier.size(TV_PLAYBACK_SUMMARY_HEIGHT * (fontScale))) },
                        modifier = Modifier.testTag("hero"),
                        compactSeries = true,
                        episodeTabs = if (tabs) { { Box(Modifier.size(28.dp * fontScale).testTag("tabs")) } } else null,
                    )
                }
            }
        }
    }

    private fun check(fontScale: Float, tabs: Boolean) {
        show(fontScale, tabs)
        val lines = if (tabs) 2 else 3
        val synopsis = composeRule.onNodeWithText("Pilot", substring = true, useUnmergedTree = true).getBoundsInRoot()
        // 17.5sp lines under the TV theme's 0.86 text scale.
        val needed = 17.5f * 0.86f * fontScale * lines
        assertTrue("synopsis ${synopsis.height} of $needed", synopsis.height.value >= needed - 1f)
        val play = composeRule.onNodeWithTag("play").getBoundsInRoot()
        assertEquals(38f, play.height.value, 0.6f)
        assertTrue("play ends at ${play.bottom}", play.bottom <= 540.dp)
        if (tabs) assertEquals(28f * fontScale, composeRule.onNodeWithTag("tabs").getBoundsInRoot().height.value, 0.6f)
        if (fontScale == 1f) assertEquals(345f, composeRule.onNodeWithTag("hero").getBoundsInRoot().height.value, 0.6f)
    }

    @Test fun defaultText() = check(1f, tabs = false)

    @Test fun largeText() = check(1.3f, tabs = false)

    @Test fun largestText() = check(2f, tabs = false)

    @Test fun largeTextWithEpisodeTabs() = check(1.3f, tabs = true)

    @Test fun largestTextWithEpisodeTabs() = check(2f, tabs = true)

    /** The hero sits in a scrolling page, where nothing but its own size limits the artwork. */
    @Test
    fun artworkDoesNotStretchAMovieHero() {
        composeRule.setContent {
            SiloTvTheme {
                LazyColumn {
                    item {
                        TvDetailHero(
                            title = "Movie",
                            seriesTitle = null,
                            logoUrl = null,
                            backdropUrl = "https://example.invalid/backdrop.jpg",
                            backdropThumbhash = null,
                            sourceTokens = emptyList(),
                            ratingChip = null,
                            overview = overview,
                            tagline = null,
                            factsLine = emptyList(),
                            directorText = null,
                            actions = { Box(Modifier.size(38.dp)) },
                            modifier = Modifier.testTag("hero"),
                        )
                    }
                }
            }
        }
        assertEquals(345f, composeRule.onNodeWithTag("hero").getBoundsInRoot().height.value, 0.6f)
    }
}
