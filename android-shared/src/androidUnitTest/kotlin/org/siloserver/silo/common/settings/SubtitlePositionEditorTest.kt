package org.siloserver.silo.common.settings

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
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
        store.appearance.value = SubtitleAppearance(positionY = 12)
        val editor = editor()
        store.failure = IllegalStateException("disk full")
        editor.moveTo(50)
        advanceTimeBy(500)

        assertEquals(12, editor.placement.value.y)
        assertTrue(editor.saveFailed.value)

        store.failure = null
        editor.moveTo(60)
        assertFalse(editor.saveFailed.value)
        advanceTimeBy(500)
        assertEquals(60, editor.placement.value.y)
    }

    @Test
    fun `a move the server refuses is undone, other edits aren't`() = runTest {
        val editor = editor()
        editor.moveTo(50)
        advanceTimeBy(500)
        store.unsaved.value = UnsavedSettings(refused = setOf(PlaybackSettingsKeys.SubtitleAppearance))
        runCurrent()
        assertEquals(SubtitlePlacement.DEFAULT, editor.placement.value)
        assertTrue(editor.saveFailed.value)

        store.unsaved.value = UnsavedSettings()
        editor.moveTo(70)
        advanceTimeBy(500)
        val recoloured = store.appearance.value.copy(fontColor = "#facc15")
        store.appearance.value = recoloured
        store.unsaved.value = UnsavedSettings(refused = setOf(PlaybackSettingsKeys.SubtitleAppearance))
        runCurrent()
        assertEquals(recoloured, store.appearance.value)
        assertFalse(editor.saveFailed.value)
    }

    @Test
    fun `a preset from an older app wins over a move not saved yet, on any server`() = runTest {
        val editor = editor()
        editor.moveTo(50)
        editor.usePreset(SubtitlePositionPreset.Top)
        advanceTimeBy(5_000)
        assertEquals(SubtitlePlacement(SubtitlePositionPreset.Top), store.appearance.value.placement)
        assertEquals(SubtitlePlacement(SubtitlePositionPreset.Top), editor.placement.value)

        store.subtitleFreePositionSupportedFlow.value = false
        editor.usePreset(SubtitlePositionPreset.Bottom)
        advanceTimeBy(5_000)
        assertEquals(SubtitlePlacement.DEFAULT, store.appearance.value.placement)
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
        assertEquals(SubtitleAppearance(fontColor = "#facc15"), store.appearance.value)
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

    private class FakeStore : PlayerSettingsStore by unused {
        val appearance = MutableStateFlow(SubtitleAppearance.DEFAULT)
        val unsaved = MutableStateFlow(UnsavedSettings())
        val saves = mutableListOf<SubtitleAppearance>()
        var failure: Exception? = null
        var hold: CompletableDeferred<Unit>? = null

        override val subtitleAppearanceFlow = appearance
        override val subtitleFreePositionSupportedFlow = MutableStateFlow(true)
        override val unsavedSettingsFlow = unsaved

        override suspend fun updateSubtitleAppearance(transform: (SubtitleAppearance) -> SubtitleAppearance) {
            hold?.await()
            failure?.let { throw it }
            val next = transform(appearance.value)
            if (next == appearance.value) return
            appearance.value = next
            saves += next
        }
    }

    private companion object {
        val unused = Proxy.newProxyInstance(
            PlayerSettingsStore::class.java.classLoader,
            arrayOf(PlayerSettingsStore::class.java),
        ) { _, method, _ -> error("unexpected ${method.name}") } as PlayerSettingsStore
    }
}
