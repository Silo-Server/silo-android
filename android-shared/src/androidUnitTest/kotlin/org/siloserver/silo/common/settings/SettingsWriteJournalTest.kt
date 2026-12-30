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
        // With this device's own style deleted it goes with the whole profile's preset again.
        journal.write("owner", listOf(preset, clear, own.copy(value = null)))
        assertFalse(clear.key in onDisk())
        // Without either it is only this device's own clear.
        journal.write("owner", listOf(clear))
        assertTrue(clear.key in onDisk())
    }

    @Test
    fun `what a released version left unsent is read as it was, belonging to nothing`() {
        context.getSharedPreferences(SharedPreferencesSettingsWriteJournal.PREFS_NAME, 0).edit()
            .putString("older", """[{"key":"${preset.key}","value":"{}","held":true}]""").commit()
        assertEquals(listOf(JournaledSettingWrite(preset.key, value = "{}", held = true)), journal.read("older"))
    }
}
