package org.siloserver.silo.common.settings

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.siloserver.silo.model.settings.SettingKeys
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SettingsWriteJournalTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val journal = SharedPreferencesSettingsWriteJournal(context)
    private val preset = JournaledSettingWrite(SettingKeys.PLAYBACK_SUBTITLE_APPEARANCE, profileLevel = true, value = "{}")

    /** What a killed app would find again. */
    private fun onDisk() =
        context.getSharedPreferences(SharedPreferencesSettingsWriteJournal.PREFS_NAME, 0).getString("owner", null).orEmpty()

    @Test
    fun `a preset for the whole profile takes its clear with it when the app is killed, not a later move`() {
        val clear = JournaledSettingWrite(SettingKeys.PLAYER_SUBTITLE_PLACE, joins = preset.key)
        journal.write("owner", listOf(preset, clear))
        assertEquals("", onDisk())
        assertEquals(listOf(preset, clear), journal.read("owner"))

        val move = clear.copy(value = "{\"positionY\":70}")
        journal.write("owner", listOf(preset, move))
        assertTrue("positionY" in onDisk())
        assertFalse("profileLevel" in onDisk())
        assertEquals(setOf(preset, move), journal.read("owner").toSet())
    }
}
