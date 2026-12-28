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
        val clear = JournaledSettingWrite(SettingKeys.PLAYER_SUBTITLE_PLACE, joins = preset.key, joinsProfile = true)
        journal.write("owner", listOf(preset, clear))
        assertEquals("", onDisk())
        assertEquals(listOf(preset, clear), journal.read("owner"))

        val move = clear.copy(value = "{\"positionY\":70}")
        journal.write("owner", listOf(preset, move))
        assertTrue("positionY" in onDisk())
        assertFalse("profileLevel" in onDisk())
        assertEquals(setOf(preset, move), journal.read("owner").toSet())
    }

    @Test
    fun `a clear stays on disk with this device's preset while one for the whole profile waits too`() {
        val own = preset.copy(profileLevel = false)
        val clear = JournaledSettingWrite(SettingKeys.PLAYER_SUBTITLE_PLACE, joins = own.key)
        for (writes in listOf(listOf(preset, own, clear), listOf(clear, own, preset))) {
            journal.write("owner", writes)
            assertEquals(writes.toSet(), journal.read("owner").toSet())
            assertFalse("profileLevel" in onDisk())
            assertTrue(clear.key in onDisk())
        }
        // Without its preset it is only this device's own clear.
        journal.write("owner", listOf(preset, clear))
        assertTrue(clear.key in onDisk())
    }

    @Test
    fun `an entry that doesn't say whose preset it goes with is read as this device's`() {
        context.getSharedPreferences(SharedPreferencesSettingsWriteJournal.PREFS_NAME, 0).edit()
            .putString("older", """[{"key":"${SettingKeys.PLAYER_SUBTITLE_PLACE}","value":"{}","joins":"${preset.key}"}]""").commit()
        val move = JournaledSettingWrite(SettingKeys.PLAYER_SUBTITLE_PLACE, value = "{}", joins = preset.key)
        assertEquals(listOf(move), journal.read("older"))
        assertFalse(move.joinsProfile)
    }
}
