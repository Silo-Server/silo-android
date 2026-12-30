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
import org.siloserver.silo.model.settings.SubtitlePlacement
import org.siloserver.silo.model.settings.SubtitlePositionPreset
import java.lang.reflect.Proxy
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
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
        assertEquals(listOf(20), store.saves.map { it.y })
        assertEquals(20, editor.placement.value.y)
    }

    @Test
    fun `done saves without the wait, and only once`() = runTest {
        val editor = editor()
        editor.moveTo(30)
        editor.flush()
        runCurrent()
        assertEquals(listOf(30), store.saves.map { it.y })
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
        assertEquals(listOf(30, 40), store.saves.map { it.y })
        assertEquals(40, editor.placement.value.y)
    }

    @Test
    fun `a failed save goes back to the saved place and says so`() = runTest {
        store.show(SubtitlePlacement(y = 12))
        val editor = editor()
        store.failure = IllegalStateException("disk full")
        editor.moveTo(50)
        advanceTimeBy(500)

        assertEquals(12, editor.placement.value.y)
        assertEquals(SubtitlePositionFailure.Save, editor.failure.value)

        store.failure = null
        editor.moveTo(60)
        runCurrent()
        assertNull(editor.failure.value)
        advanceTimeBy(500)
        assertEquals(60, editor.placement.value.y)
    }

    @Test
    fun `a refused move goes back to what the server has, not to a step it never got`() = runTest {
        store.show(SubtitlePlacement(y = 10))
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
        assertEquals(SubtitlePositionFailure.Save, editor.failure.value)
        assertEquals(listOf(30, 50), store.saves.map { it.y }, "going back must not be sent as another edit")
    }

    @Test
    fun `nothing waits for the server while a refused move is undone`() = runTest {
        val editor = editor()
        val slow = CompletableDeferred<Unit>().also { store.serverRead = it }
        editor.moveTo(50)
        advanceTimeBy(500)
        store.refuse()
        runCurrent()
        assertEquals(SubtitlePositionFailure.Save, editor.failure.value)
        assertEquals(50, editor.placement.value.y, "until the server's place is known")

        editor.moveTo(60)
        advanceTimeBy(500)
        slow.complete(Unit)
        runCurrent()
        assertEquals(60, editor.placement.value.y)
        assertNull(editor.failure.value)
    }

    @Test
    fun `a refusal doesn't undo a newer move`() = runTest {
        val editor = editor()
        editor.moveTo(50)
        advanceTimeBy(500)
        editor.moveTo(60)
        store.refuse()
        advanceTimeBy(500)
        assertEquals(60, editor.placement.value.y)
        assertNull(editor.failure.value)
    }

    @Test
    fun `a move never lands on another profile or server`() = runTest {
        val editor = editor()
        editor.moveTo(50)
        store.subtitlePlacementFlow.value = OwnedSubtitlePlacement("other", SubtitlePlacement(y = 5))
        runCurrent()
        assertEquals(5, editor.placement.value.y)
        advanceTimeBy(5_000)
        assertEquals(emptyList(), store.saves)
        assertEquals(5, store.current.y)
        assertNull(editor.failure.value)
    }

    @Test
    fun `a preset ends a move, also one not saved yet`() = runTest {
        val editor = editor()
        editor.moveTo(50)
        editor.usePreset(SubtitlePositionPreset.Top)
        runCurrent()
        assertEquals(SubtitlePlacement(SubtitlePositionPreset.Top), editor.placement.value)
        advanceTimeBy(5_000)
        assertEquals(listOf(SubtitlePlacement(SubtitlePositionPreset.Top)), store.saves)
        assertEquals(SubtitlePlacement(SubtitlePositionPreset.Top), editor.placement.value)
        assertFalse(editor.canReset.value)

        // The one already chosen too: it is how a viewer gets back to it.
        editor.moveTo(30)
        advanceTimeBy(5_000)
        editor.usePreset(SubtitlePositionPreset.Top)
        runCurrent()
        assertEquals(SubtitlePlacement(SubtitlePositionPreset.Top), store.current)
    }

    @Test
    fun `a preset waits for the move being saved and has the last word`() = runTest {
        val editor = editor()
        val slow = CompletableDeferred<Unit>().also { store.hold = it }
        editor.moveTo(50)
        editor.flush()
        store.hold = null
        editor.usePreset(SubtitlePositionPreset.LowerThird)
        runCurrent()
        assertEquals(emptyList(), store.saves)
        slow.complete(Unit)
        advanceTimeBy(5_000)
        assertEquals(SubtitlePlacement(SubtitlePositionPreset.LowerThird), store.current)
        assertEquals(SubtitlePlacement(SubtitlePositionPreset.LowerThird), editor.placement.value)
    }

    @Test
    fun `a preset for a subtitle that can't be moved keeps the move, also one not saved yet`() = runTest {
        val editor = editor()
        editor.moveTo(50)
        editor.usePreset(SubtitlePositionPreset.Top, keepMove = true)
        advanceTimeBy(5_000)
        assertEquals(SubtitlePlacement(SubtitlePositionPreset.Top, y = 50), store.current)
        assertEquals(store.current, editor.placement.value)
    }

    @Test
    fun `presets work where the server can't store a move`() = runTest {
        store.subtitlePlaceSupportedFlow.value = false
        val editor = editor()
        editor.moveTo(50)
        editor.flush()
        editor.reset()
        advanceTimeBy(1_000)
        assertEquals(emptyList(), store.saves)
        assertEquals(SubtitlePlacement(), editor.placement.value)

        editor.usePreset(SubtitlePositionPreset.Top)
        advanceTimeBy(1_000)
        assertEquals(SubtitlePlacement(SubtitlePositionPreset.Top), store.current)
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
    fun `a reset wins over a move being saved and keeps the preset`() = runTest {
        store.show(SubtitlePlacement(SubtitlePositionPreset.Top))
        val editor = editor()
        val slow = CompletableDeferred<Unit>().also { store.hold = it }
        editor.moveTo(50)
        editor.flush()
        store.hold = null
        editor.reset()
        slow.complete(Unit)
        advanceTimeBy(5_000)
        assertEquals(SubtitlePlacement(SubtitlePositionPreset.Top), store.current)
        assertEquals(store.current, editor.placement.value)
    }

    @Test
    fun `a row that says nothing shows as not moved but can be reset`() = runTest {
        store.subtitlePlacementFlow.value = OwnedSubtitlePlacement("me", SubtitlePlacement(), hasRow = true)
        val editor = editor()
        assertFalse(editor.placement.value.isMoved)
        assertTrue(editor.canReset.value)
        editor.reset()
        advanceTimeBy(1_000)
        assertFalse(editor.canReset.value)
    }

    @Test
    fun `a refusal says which change it was`() = runTest {
        val place = PlaybackSettingsKeys.SubtitlePlace
        val appearance = PlaybackSettingsKeys.SubtitleAppearance
        val cases = listOf<Triple<SubtitlePositionEditor.() -> Unit, Set<String>, SubtitlePositionFailure>>(
            Triple({ moveTo(50) }, setOf(place), SubtitlePositionFailure.Save),
            Triple({ reset() }, setOf(place), SubtitlePositionFailure.Reset),
            Triple({ usePreset(SubtitlePositionPreset.Top) }, setOf(place, appearance), SubtitlePositionFailure.Save),
            Triple({ usePreset(SubtitlePositionPreset.Top) }, setOf(place), SubtitlePositionFailure.Clear),
        )
        val editor = editor()
        for ((change, refused, failure) in cases) {
            editor.change()
            advanceTimeBy(5_000)
            assertNull(editor.failure.value)
            store.refuse(refused)
            runCurrent()
            assertEquals(failure, editor.failure.value)
        }
    }

    private class FakeStore : PlayerSettingsStore by unused {
        val current: SubtitlePlacement get() = subtitlePlacementFlow.value.placement
        val saves = mutableListOf<SubtitlePlacement>()
        var onServer = SubtitlePlacement()
        var showsLate = false
        var failure: Exception? = null
        var hold: CompletableDeferred<Unit>? = null
        var serverRead: CompletableDeferred<Unit>? = null

        override val subtitlePlacementFlow = MutableStateFlow(OwnedSubtitlePlacement("me", SubtitlePlacement()))
        override val subtitlePlaceSupportedFlow = MutableStateFlow(true)
        override val unsavedSettingsFlow = MutableStateFlow(UnsavedSettings())

        fun show(placement: SubtitlePlacement) = subtitlePlacementFlow.update { OwnedSubtitlePlacement(it.owner, placement) }

        fun refuse(keys: Set<String> = setOf(PlaybackSettingsKeys.SubtitlePlace)) {
            unsavedSettingsFlow.value = UnsavedSettings(refused = keys)
        }

        override suspend fun moveSubtitles(owner: String, placement: SubtitlePlacement) =
            save(owner) { placement.copy(position = it.position) }

        override suspend fun pickSubtitlePreset(owner: String, preset: SubtitlePositionPreset, keepMove: Boolean) =
            save(owner) { if (keepMove) it.copy(position = preset) else SubtitlePlacement(preset) }

        private suspend fun save(owner: String, change: (SubtitlePlacement) -> SubtitlePlacement): Boolean {
            hold?.await()
            failure?.let { throw it }
            if (owner != subtitlePlacementFlow.value.owner) return false
            val next = change(current)
            unsavedSettingsFlow.value = UnsavedSettings()
            if (!showsLate) show(next)
            saves += next
            return true
        }

        override suspend fun undoRefusedSubtitlePlace(owner: String) {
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
