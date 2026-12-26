package org.siloserver.silo.common.settings

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.siloserver.silo.model.settings.PlaybackSettingsKeys
import org.siloserver.silo.model.settings.SubtitleAppearance
import org.siloserver.silo.model.settings.SubtitlePlacement
import org.siloserver.silo.model.settings.SubtitlePositionPreset
import java.lang.reflect.Proxy
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class SubtitlePositionEditorTest {
    private val store = FakeStore()

    private fun TestScope.editor(): SubtitlePositionEditor =
        SubtitlePositionEditor(store, backgroundScope).also { runCurrent() }

    private fun SubtitlePositionEditor.moveTo(height: Int) = move { it.atHeight(height) }

    @Test
    fun `a run of steps shows at once and is saved once, after the last`() = runTest {
        val editor = editor()
        for (height in 10..20) {
            editor.moveTo(height)
            runCurrent()
            assertEquals(height, editor.placement.value.y)
            advanceTimeBy(100)
        }
        assertEquals(emptyList(), store.saves)

        advanceTimeBy(400)
        assertEquals(listOf(20), store.saves.map { it.positionY })
        assertEquals(20, editor.placement.value.y)
    }

    @Test
    fun `done saves without the wait, and only once`() = runTest {
        val editor = editor()
        editor.moveTo(30)
        editor.flush()
        runCurrent()
        assertEquals(listOf(30), store.saves.map { it.positionY })
        advanceTimeBy(5_000)
        editor.flush()
        runCurrent()
        assertEquals(1, store.saves.size)
    }

    @Test
    fun `saves don't overlap, and a move made during one is kept`() = runTest {
        val editor = editor()
        val slow = CompletableDeferred<Unit>().also { store.hold = it }
        editor.moveTo(30)
        editor.flush()
        store.hold = null
        editor.moveTo(40)
        advanceTimeBy(1_000)
        assertEquals(emptyList(), store.saves, "the second save has to wait for the first")
        assertEquals(40, editor.placement.value.y)

        slow.complete(Unit)
        advanceTimeBy(5_000)
        assertEquals(listOf(30, 40), store.saves.map { it.positionY })
        assertEquals(40, editor.placement.value.y)
    }

    @Test
    fun `a failed save goes back to the saved place and says so`() = runTest {
        store.show(SubtitleAppearance(positionY = 12))
        val editor = editor()
        store.failure = IllegalStateException("disk full")
        editor.moveTo(50)
        advanceTimeBy(500)

        assertEquals(12, editor.placement.value.y)
        assertTrue(editor.saveFailed.value)

        store.failure = null
        editor.moveTo(60)
        runCurrent()
        assertFalse(editor.saveFailed.value)
        advanceTimeBy(500)
        assertEquals(60, editor.placement.value.y)
    }

    @Test
    fun `a refused move goes back to what the server has, not to a step it never got`() = runTest {
        store.show(SubtitleAppearance(positionY = 10))
        store.onServer = store.current
        val editor = editor()
        editor.moveTo(30)
        advanceTimeBy(500)
        // Stored here, but the queue waits longer than the editor: only the next one is sent.
        editor.moveTo(50)
        advanceTimeBy(500)
        store.refuse()
        runCurrent()

        assertEquals(10, editor.placement.value.y)
        assertTrue(editor.saveFailed.value)
        assertEquals(listOf(30, 50), store.saves.map { it.positionY }, "going back must not be sent as another edit")
    }

    @Test
    fun `nothing waits for the server while a refused move is undone`() = runTest {
        val editor = editor()
        val slow = CompletableDeferred<Unit>().also { store.serverRead = it }
        editor.moveTo(50)
        advanceTimeBy(500)
        store.refuse()
        runCurrent()
        assertTrue(editor.saveFailed.value)
        assertEquals(50, editor.placement.value.y, "until the server's place is known")

        editor.setDeviceOnly(true)
        runCurrent()
        assertTrue(store.deviceOnly)
        editor.moveTo(60)
        advanceTimeBy(500)
        slow.complete(Unit)
        runCurrent()
        assertEquals(60, editor.placement.value.y)
        assertFalse(editor.saveFailed.value)
    }

    @Test
    fun `a refusal undoes neither a newer move nor a restyle`() = runTest {
        val editor = editor()
        editor.moveTo(50)
        advanceTimeBy(500)
        editor.moveTo(60)
        store.refuse()
        advanceTimeBy(500)
        assertEquals(60, editor.placement.value.y)
        assertFalse(editor.saveFailed.value)

        val recoloured = store.current.copy(fontColor = "#facc15")
        store.updateSubtitleAppearance { recoloured }
        store.refuse()
        runCurrent()
        assertEquals(recoloured, store.current)
        assertFalse(editor.saveFailed.value)
    }

    @Test
    fun `a move still waiting is saved where it was made before the scope changes`() = runTest {
        val editor = editor()
        editor.moveTo(30)
        editor.setDeviceOnly(true)
        advanceTimeBy(5_000)
        editor.moveTo(40)
        editor.setDeviceOnly(false)
        advanceTimeBy(5_000)
        assertEquals(listOf(30, 40), store.saves.map { it.positionY })
        assertEquals(listOf(false, true), store.savedToDevice)
        assertFalse(store.deviceOnly)
    }

    @Test
    fun `a scope change waits for a save under way`() = runTest {
        store.deviceOnly = true
        val editor = editor()
        val slow = CompletableDeferred<Unit>().also { store.hold = it }
        editor.moveTo(30)
        editor.flush()
        editor.setDeviceOnly(false)
        runCurrent()
        assertTrue(store.deviceOnly)
        slow.complete(Unit)
        runCurrent()
        assertEquals(listOf(true), store.savedToDevice)
        assertFalse(store.deviceOnly)
    }

    @Test
    fun `a scope change never lands on another profile`() = runTest {
        for (enabled in listOf(true, false)) {
            store.deviceOnly = !enabled
            store.owned.value = OwnedSubtitleAppearance("me", SubtitleAppearance.DEFAULT)
            val editor = editor()
            val slow = CompletableDeferred<Unit>().also { store.hold = it }
            editor.moveTo(30)
            editor.flush()
            editor.setDeviceOnly(enabled)
            store.owned.value = OwnedSubtitleAppearance("other", SubtitleAppearance.DEFAULT)
            slow.complete(Unit)
            advanceTimeBy(5_000)
            assertEquals(!enabled, store.deviceOnly)
        }
    }

    @Test
    fun `a move never lands on another profile or server`() = runTest {
        val editor = editor()
        editor.moveTo(50)
        store.owned.value = OwnedSubtitleAppearance("other", SubtitleAppearance(positionY = 5))
        runCurrent()
        assertEquals(5, editor.placement.value.y)
        advanceTimeBy(5_000)
        assertEquals(emptyList(), store.saves)
        assertEquals(5, store.current.positionY)
        assertFalse(editor.saveFailed.value)
    }

    @Test
    fun `a preset from an older app wins over a move not saved yet, on any server`() = runTest {
        val editor = editor()
        editor.moveTo(50)
        editor.usePreset(SubtitlePositionPreset.Top)
        advanceTimeBy(5_000)
        assertEquals(SubtitlePlacement(SubtitlePositionPreset.Top), store.current.placement)
        assertEquals(SubtitlePlacement(SubtitlePositionPreset.Top), editor.placement.value)

        store.subtitleFreePositionSupportedFlow.value = false
        editor.usePreset(SubtitlePositionPreset.Bottom)
        advanceTimeBy(5_000)
        assertEquals(SubtitlePlacement.DEFAULT, store.current.placement)
    }

    @Test
    fun `a preset shows until the store has caught up with it`() = runTest {
        val editor = editor()
        store.showsLate = true
        editor.usePreset(SubtitlePositionPreset.Top)
        advanceTimeBy(500)
        assertEquals(SubtitlePositionPreset.Top, editor.placement.value.position)
        store.show(store.saves.single())
        runCurrent()
        assertEquals(SubtitlePositionPreset.Top, editor.placement.value.position)
    }

    @Test
    fun `a reset wins over a move being saved, and keeps edits made meanwhile`() = runTest {
        val editor = editor()
        val slow = CompletableDeferred<Unit>().also { store.hold = it }
        editor.moveTo(50)
        editor.flush()
        store.hold = null
        editor.reset()
        store.updateSubtitleAppearance { it.copy(fontColor = "#facc15") }
        slow.complete(Unit)
        advanceTimeBy(5_000)
        assertEquals(SubtitleAppearance(fontColor = "#facc15"), store.current)
    }

    @Test
    fun `nothing moves while the server can't store it`() = runTest {
        store.subtitleFreePositionSupportedFlow.value = false
        val editor = editor()
        editor.moveTo(50)
        editor.flush()
        advanceTimeBy(1_000)
        assertEquals(emptyList(), store.saves)
        assertEquals(SubtitlePlacement.DEFAULT, editor.placement.value)
    }

    @Test
    fun `an older preset can be undone on a server that stores no free position`() = runTest {
        store.subtitleFreePositionSupportedFlow.value = false
        store.show(SubtitleAppearance(position = SubtitlePositionPreset.Top))
        val editor = editor()
        editor.reset()
        advanceTimeBy(1_000)
        assertEquals(SubtitleAppearance(), store.current)
    }

    private class FakeStore : PlayerSettingsStore by unused {
        val owned = MutableStateFlow(OwnedSubtitleAppearance("me", SubtitleAppearance.DEFAULT))
        val current: SubtitleAppearance get() = owned.value.appearance
        val saves = mutableListOf<SubtitleAppearance>()
        val savedToDevice = mutableListOf<Boolean>()
        var onServer = SubtitleAppearance.DEFAULT
        var deviceOnly = false
        var showsLate = false
        var failure: Exception? = null
        var hold: CompletableDeferred<Unit>? = null
        var serverRead: CompletableDeferred<Unit>? = null

        override val ownedSubtitleAppearanceFlow = owned
        override val subtitleFreePositionSupportedFlow = MutableStateFlow(true)
        override val unsavedSettingsFlow = MutableStateFlow(UnsavedSettings())

        fun show(appearance: SubtitleAppearance) = owned.update { it.copy(appearance = appearance) }

        fun refuse() {
            unsavedSettingsFlow.value = UnsavedSettings(refused = setOf(PlaybackSettingsKeys.SubtitleAppearance))
        }

        override suspend fun updateSubtitleAppearance(transform: (SubtitleAppearance) -> SubtitleAppearance) {
            updateSubtitleAppearanceOf(owned.value.owner, transform)
        }

        override suspend fun updateSubtitleAppearanceOf(
            owner: String,
            transform: (SubtitleAppearance) -> SubtitleAppearance,
        ): Boolean {
            hold?.await()
            failure?.let { throw it }
            if (owner != owned.value.owner) return false
            val next = transform(current)
            unsavedSettingsFlow.value = UnsavedSettings()
            if (next == current) return true
            if (!showsLate) show(next)
            saves += next
            savedToDevice += deviceOnly
            return true
        }

        override suspend fun setSubtitleDeviceOverrideEnabled(enabled: Boolean, owner: String?) {
            if (owner == null || owner == owned.value.owner) deviceOnly = enabled
        }

        override suspend fun undoRefusedSubtitleAppearance(owner: String) {
            serverRead?.await()
            if (unsavedSettingsFlow.value.refused.isEmpty()) return
            unsavedSettingsFlow.value = UnsavedSettings()
            show(onServer)
        }
    }

    private companion object {
        val unused = Proxy.newProxyInstance(
            PlayerSettingsStore::class.java.classLoader,
            arrayOf(PlayerSettingsStore::class.java),
        ) { _, method, _ -> error("unexpected ${method.name}") } as PlayerSettingsStore
    }
}
