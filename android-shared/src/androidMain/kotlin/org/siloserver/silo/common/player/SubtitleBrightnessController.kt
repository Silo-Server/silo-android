package org.siloserver.silo.common.player

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import org.siloserver.silo.common.player.debug.PlaybackDebugState
import org.siloserver.silo.common.settings.PlayerSettingsStore
import org.siloserver.silo.common.settings.effectiveSubtitleBrightness
import org.siloserver.silo.model.settings.SubtitleBrightness
import org.siloserver.silo.model.settings.SubtitleDynamicRange

/**
 * The player's side of `playback.subtitle_brightness`, shared by the phone and
 * TV view models: which dynamic range is on screen, the brightness the
 * subtitle layer draws at, and the edits the in-player controls make.
 *
 * [mount] is the view model's current mount key (its mount generation or
 * transport nonce) with the plan's `source.hdr_format`. A decoder reading
 * reported for any other key is ignored, so a callback that arrives after a
 * remount, from the previous item, can never set the new item's range.
 */
class SubtitleBrightnessController(
    private val scope: CoroutineScope,
    private val store: PlayerSettingsStore,
    mount: Flow<Mount>,
) {
    data class Mount(val key: Long?, val plannedHdrFormat: String?)

    private data class Reading(val mountKey: Long?, val range: DecodedVideoDynamicRange)

    private val decoded = MutableStateFlow(Reading(null, DecodedVideoDynamicRange.Unknown))
    private val displayProbe = MutableStateFlow<DisplayHdrProbeResult?>(null)

    val brightness: StateFlow<SubtitleBrightness> = store.subtitleBrightnessFlow
        .stateIn(scope, SharingStarted.Eagerly, SubtitleBrightness.DEFAULT)
    val deviceOverride: StateFlow<Boolean> = store.subtitleBrightnessDeviceOverrideFlow
        .stateIn(scope, SharingStarted.Eagerly, false)
    val supported: StateFlow<Boolean> = store.subtitleBrightnessSupportedFlow
        .stateIn(scope, SharingStarted.Eagerly, true)
    val matchesDevice: StateFlow<Boolean> = store.subtitleMatchesDeviceFlow
        .stateIn(scope, SharingStarted.Eagerly, false)

    /** The range whose brightness applies to the picture on screen. */
    val activeDynamicRange: StateFlow<SubtitleDynamicRange> =
        combine(mount.distinctUntilChanged(), decoded, displayProbe) { current, reading, probe ->
            val decodedRange = if (reading.mountKey == current.key) reading.range else DecodedVideoDynamicRange.Unknown
            SubtitleDynamicRangeResolver.resolve(
                decoded = decodedRange,
                planned = plannedVideoDynamicRange(current.plannedHdrFormat),
                displayProbe = probe,
            )
        }.distinctUntilChanged().stateIn(scope, SharingStarted.Eagerly, SubtitleDynamicRange.Sdr)

    /** What the subtitle layer draws at, 10..100; 100 while captions follow the system. */
    val effectiveBrightness: StateFlow<Int> =
        combine(brightness, matchesDevice, activeDynamicRange, ::effectiveSubtitleBrightness)
            .distinctUntilChanged()
            .stateIn(scope, SharingStarted.Eagerly, SubtitleBrightness.MAX)

    init {
        scope.launch {
            combine(decoded, activeDynamicRange, brightness, effectiveBrightness) { reading, range, stored, effective ->
                PlaybackDebugState.SubtitleBrightness(
                    decodedDynamicRange = reading.range.name,
                    activeDynamicRange = range.name,
                    sdr = stored.sdr,
                    hdr = stored.hdr,
                    dolbyVision = stored.dolbyVision,
                    effectivePercent = effective,
                )
            }.collect { PlaybackDebugState.subtitleBrightness = it }
        }.invokeOnCompletion { PlaybackDebugState.subtitleBrightness = null }
    }

    /** The decoder's reading for the mount [mountKey] names. */
    fun onDecodedDynamicRange(range: DecodedVideoDynamicRange, mountKey: Long?) {
        decoded.value = Reading(mountKey, range)
    }

    fun onDisplayHdrProbe(result: DisplayHdrProbeResult?) {
        displayProbe.value = result
    }

    fun setBrightness(range: SubtitleDynamicRange, percent: Int) {
        scope.launch { store.updateSubtitleBrightness { it.withRange(range, percent) } }
    }

    fun setDeviceOverride(enabled: Boolean) {
        scope.launch { store.setSubtitleBrightnessDeviceOverrideEnabled(enabled) }
    }

    fun reset() {
        scope.launch { store.resetSubtitleBrightness() }
    }
}
