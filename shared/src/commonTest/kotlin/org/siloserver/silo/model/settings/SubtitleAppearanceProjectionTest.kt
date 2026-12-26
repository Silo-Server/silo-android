package org.siloserver.silo.model.settings

import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The projection is what makes a per-field subtitle edit reach the server at
 * all: the contract has one composite object and no definitions for the
 * granular `subtitle.*` fields, so a field the projection drops is a
 * preference that silently never syncs.
 */
class SubtitleAppearanceProjectionTest {

    @Test
    fun `every field projects onto the composite`() {
        val projected = SubtitleAppearanceProjection.project(
            mapOf(
                PlaybackSettingsKeys.SubtitleFontSize to "xxlarge",
                PlaybackSettingsKeys.SubtitleFontFamily to "Avenir Next",
                PlaybackSettingsKeys.SubtitleTextColor to "#ffee00",
                PlaybackSettingsKeys.SubtitleBackgroundColor to "#101010",
                PlaybackSettingsKeys.SubtitleBackgroundStyle to "box",
                PlaybackSettingsKeys.SubtitleBackgroundOpacity to "40",
                PlaybackSettingsKeys.SubtitleTextOpacity to "65",
                PlaybackSettingsKeys.SubtitleTextOutline to "true",
                PlaybackSettingsKeys.SubtitleTextOutlineColor to "#001122",
                PlaybackSettingsKeys.SubtitlePosition to "lower-third",
                PlaybackSettingsKeys.SubtitlePositionX to "-7",
                PlaybackSettingsKeys.SubtitlePositionY to "35",
            ),
        )

        assertEquals(SubtitleFontSizePreset.XXLarge, projected.fontSize)
        assertEquals("Avenir Next", projected.fontFamily)
        assertEquals("#ffee00", projected.fontColor)
        assertEquals("#101010", projected.backgroundColor)
        assertEquals(SubtitleBackgroundStylePreset.Box, projected.backgroundStyle)
        assertEquals(40, projected.backgroundOpacity)
        assertEquals(65, projected.textOpacity)
        assertEquals(true, projected.textOutline)
        assertEquals("#001122", projected.textOutlineColor)
        assertEquals(SubtitlePositionPreset.LowerThird, projected.position)
        assertEquals(-7, projected.positionX)
        assertEquals(35, projected.positionY)
    }

    @Test
    fun `a bad or absent field leaves the base value alone`() {
        val base = SubtitleAppearance.DEFAULT.copy(
            fontSize = SubtitleFontSizePreset.XLarge,
            fontColor = "#abcdef",
            position = SubtitlePositionPreset.Top,
        )
        val projected = SubtitleAppearanceProjection.project(
            mapOf(
                PlaybackSettingsKeys.SubtitleFontSize to "enormous",
                PlaybackSettingsKeys.SubtitleTextColor to "not-a-color",
                PlaybackSettingsKeys.SubtitleFontFamily to "   ",
                PlaybackSettingsKeys.SubtitleTextOutline to "yes",
                PlaybackSettingsKeys.SubtitlePosition to null,
            ),
            base,
        )

        assertEquals(SubtitleFontSizePreset.XLarge, projected.fontSize)
        assertEquals("#abcdef", projected.fontColor)
        assertEquals(base.fontFamily, projected.fontFamily)
        assertEquals(base.textOutline, projected.textOutline)
        assertEquals(SubtitlePositionPreset.Top, projected.position)
    }

    @Test
    fun `flatten then project is the identity`() {
        val appearance = SubtitleAppearance(
            fontSize = SubtitleFontSizePreset.XLarge,
            fontFamily = "monospace",
            fontColor = "#00ff00",
            backgroundColor = "#220011",
            backgroundStyle = SubtitleBackgroundStylePreset.Outline,
            backgroundOpacity = 33,
            textOutline = true,
            textOutlineColor = "#334455",
            position = SubtitlePositionPreset.Top,
            positionX = 12,
            positionY = 100,
        )

        // Projecting over the DEFAULT base, not over the appearance itself:
        // a field flatten forgot would fall back to the default and be caught.
        assertEquals(
            appearance,
            SubtitleAppearanceProjection.project(
                SubtitleAppearanceProjection.flatten(appearance),
                SubtitleAppearance.DEFAULT,
            ),
        )
    }
}
