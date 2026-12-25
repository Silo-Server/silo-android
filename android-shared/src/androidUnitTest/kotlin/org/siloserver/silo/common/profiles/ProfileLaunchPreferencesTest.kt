package org.siloserver.silo.common.profiles

import android.content.SharedPreferences
import org.siloserver.silo.common.player.ActivePlayerHolder
import org.siloserver.silo.model.server.AccountEntry
import org.siloserver.silo.model.server.CachedProfile
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Profile Selection timing rules, mirroring silo-apple
 * `ProfileLaunchPolicyTests`: when Who's Watching is required, and when the
 * launcher's Watch Next row may show the active profile.
 */
class ProfileLaunchPreferencesTest {

    private val hour = 60 * 60 * 1000L
    private val start = 1_000_000_000L

    private fun state(behavior: ProfileLaunchBehavior, backgroundedAt: Long? = null) =
        ProfileLaunchState(behavior = behavior, backgroundedAtMs = backgroundedAt)

    @Test
    fun `Every Time asks at every launch and every real return, and hides Watch Next`() {
        val everyTime = state(ProfileLaunchBehavior.EveryTime)
        // A process that died without recording a background still asks.
        assertTrue(everyTime.requiresSelectionAtLaunch(start))
        // A return needs a recorded background, so a brief pause never locks.
        assertFalse(everyTime.requiresSelectionAfterBackground(start))
        assertTrue(everyTime.markedBackgrounded(start).requiresSelectionAfterBackground(start))
        assertFalse(everyTime.allowsWatchNext(start))
    }

    @Test
    fun `a clock behind the recorded start asks instead of trusting it`() {
        val away = state(ProfileLaunchBehavior.AfterTwelveHours, backgroundedAt = start)
        assertTrue(away.requiresSelectionAtLaunch(start - 1))
        assertTrue(away.requiresSelectionAfterBackground(start - 1))
    }

    @Test
    fun `the choice and the away interval survive a process restart`() {
        val prefs = InMemoryPrefs()
        var now = start
        val first = ProfileLaunchPreferences(prefs) { now }
        first.setBehavior(ProfileLaunchBehavior.AfterOneHour)
        first.markBackgrounded()

        now = start + hour
        val restarted = ProfileLaunchPreferences(prefs) { now }
        assertEquals(ProfileLaunchBehavior.AfterOneHour, restarted.state.value.behavior)
        assertEquals(start, restarted.state.value.backgroundedAtMs)
        assertTrue(restarted.requiresSelectionAtLaunch())

        restarted.clearBackgroundedAt()
        assertFalse(ProfileLaunchPreferences(prefs) { now }.requiresSelectionAtLaunch())
    }

    @Test
    fun `with another account active, Automatic opens the last profile only when it has no PIN`() {
        val store = ProfileLaunchPreferences(InMemoryPrefs()) { start }
        val tile = LaunchTile(serverId = "server", accountId = "first", profileId = "last")
        store.rememberTile(tile)
        fun accounts(vararg profiles: CachedProfile) = listOf(
            AccountEntry("first", "server", profileId = "last", cachedProfiles = profiles.toList()),
            AccountEntry("second", "server"),
        )
        val open = accounts(CachedProfile("last", "Last"))
        val locked = accounts(CachedProfile("last", "Last", hasPin = true))

        assertNull(store.tileElsewhere(open, activeAccountId = "first"))
        for (active in listOf("second", null)) {
            assertEquals(LaunchTileElsewhere(tile, opensProfile = true), store.tileElsewhere(open, active))
        }
        for (protectedOrUnknown in listOf(locked, accounts())) {
            assertNull(store.tileElsewhere(protectedOrUnknown, activeAccountId = "second"))
            assertEquals(LaunchTileElsewhere(tile, opensProfile = false), store.tileElsewhere(protectedOrUnknown, activeAccountId = null))
        }
    }

    @Test
    fun `Cast that stops while Silo is hidden starts the away clock, so Every Time asks`() {
        val store = ProfileLaunchPreferences(InMemoryPrefs()) { start }
        store.setBehavior(ProfileLaunchBehavior.EveryTime)
        var casting = true
        val tracker = ProfileAwayTracker(store, ActivePlayerHolder(), isCasting = { casting })

        tracker.onBackground()
        assertFalse(store.requiresSelectionAfterBackground(), "casting still uses the profile")

        casting = false
        tracker.onRemotePlaybackChanged()
        assertEquals(start, store.state.value.backgroundedAtMs)

        tracker.onForeground()
        assertTrue(tracker.selectionRequired.value)
    }
}

/** Just enough SharedPreferences for the store: strings, longs and booleans. */
internal class InMemoryPrefs : SharedPreferences {
    private val values = mutableMapOf<String, Any?>()

    override fun getAll(): MutableMap<String, *> = values.toMutableMap()
    override fun getString(key: String?, defValue: String?): String? = values[key] as String? ?: defValue
    override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? = defValues
    override fun getInt(key: String?, defValue: Int): Int = defValue
    override fun getLong(key: String?, defValue: Long): Long = values[key] as Long? ?: defValue
    override fun getFloat(key: String?, defValue: Float): Float = defValue
    override fun getBoolean(key: String?, defValue: Boolean): Boolean = values[key] as Boolean? ?: defValue
    override fun contains(key: String?): Boolean = key in values
    override fun edit(): SharedPreferences.Editor = Editor()
    override fun registerOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener?) {}
    override fun unregisterOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener?) {}

    private inner class Editor : SharedPreferences.Editor {
        private val pending = mutableMapOf<String, Any?>()
        private val removed = mutableSetOf<String>()

        override fun putString(key: String, value: String?): SharedPreferences.Editor {
            pending[key] = value
            return this
        }

        override fun putLong(key: String, value: Long): SharedPreferences.Editor {
            pending[key] = value
            return this
        }

        override fun remove(key: String): SharedPreferences.Editor {
            removed += key
            return this
        }

        override fun putStringSet(key: String, values: MutableSet<String>?): SharedPreferences.Editor = this
        override fun putInt(key: String, value: Int): SharedPreferences.Editor = this
        override fun putFloat(key: String, value: Float): SharedPreferences.Editor = this
        override fun putBoolean(key: String, value: Boolean): SharedPreferences.Editor {
            pending[key] = value
            return this
        }
        override fun clear(): SharedPreferences.Editor = this
        override fun commit(): Boolean {
            apply()
            return true
        }

        override fun apply() {
            removed.forEach(values::remove)
            values.putAll(pending)
        }
    }
}
