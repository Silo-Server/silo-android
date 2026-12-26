package org.siloserver.silo.common.player

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.database.ContentObserver
import android.media.AudioDeviceCallback
import android.media.AudioFormat
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.AudioTrack
import android.hardware.display.DisplayManager
import android.os.Handler
import android.os.Looper
import android.os.Build
import android.provider.Settings
import android.util.Log
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.audio.AudioCapabilities
import androidx.media3.exoplayer.audio.AudioCapabilitiesReceiver
import org.siloserver.silo.common.player.audio.APP_PACKED_PASSTHROUGH_LOG_TAG
import org.siloserver.silo.common.player.audio.AppPackedPassthroughCapabilities
import org.siloserver.silo.common.player.audio.AppPackedPassthroughSwitch
import org.siloserver.silo.common.player.audio.DtsSupport
import org.siloserver.silo.common.player.audio.HdmiSinkDtsSupport
import org.siloserver.silo.common.player.audio.SurroundPassthroughLimit
import org.siloserver.silo.common.player.audio.limitedTo
import org.siloserver.silo.model.playback.AudioPassthroughCapabilities
import org.siloserver.silo.model.playback.AudioPassthroughEntry
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicLong

data class AudioDiagnosticsSnapshot(
    val sinkType: String,
    val routeHashes: List<String>,
    val routeGeneration: Long,
    val capabilities: AudioPassthroughCapabilities,
)

/** One atomically published planning view of the active audio route. */
data class AudioPlaybackRouteSnapshot(
    val sinkType: String,
    val routeGeneration: Long,
    val capabilities: AudioPassthroughCapabilities,
)

/**
 * Identity used to decide whether playback must be replanned for a new output.
 *
 * Volatile per-device route hashes (ephemeral AudioFlinger port ids, addresses,
 * and pre-API-33 unrelated connected outputs) are excluded because the server
 * never receives them and `PlaybackOutputContext.hasSamePlanningRouteAs` only
 * compares planning fields. Route hashes remain in [diagnosticsSnapshot].
 *
 * Spatializer enablement is deliberately excluded. Android can toggle it while
 * Media3 tears down and recreates an audio sink, so including it makes a player
 * remount look like a physical route change and feeds the remount back into
 * another server replan. The server does not route on this flag; it remains in
 * the published diagnostics/capability snapshot.
 */
internal data class AudioPlanningRouteIdentity(
    val sinkType: String,
    val capabilities: AudioPassthroughCapabilities,
)

internal fun audioPlanningRouteIdentity(
    sinkType: String,
    capabilities: AudioPassthroughCapabilities,
): AudioPlanningRouteIdentity = AudioPlanningRouteIdentity(
    sinkType = sinkType,
    capabilities = capabilities.copy(spatializerEnabled = false),
)

/**
 * Tracks the current [AudioCapabilities] of the active audio sink (built-in
 * speaker, HDMI receiver, Bluetooth, USB DAC) and exposes them as an
 * [AudioPassthroughCapabilities] suitable for the server's playback resolver.
 *
 * Backed by [AudioCapabilitiesReceiver], which monitors:
 * - `Intent.ACTION_HDMI_AUDIO_PLUG` (TV form factor — AVR power on/off, EDID renegotiation)
 * - `AudioDeviceCallback` adds/removes (Q+ in Media3; pre-Q registered here)
 * - Global surround settings (pre-Q evidence is invalidated here independently of Media3)
 * - `Spatializer.OnSpatializerStateChangedListener` on Android 12+
 *
 * The manager registers at construction and lives for the application lifetime
 * (Koin singleton), so the [capabilities] flow is always current when a
 * ViewModel reads it. The receiver is cheap and idle until a route changes.
 */
@UnstableApi
class AudioCapabilityManager(
    context: Context,
    /**
     * Quiet period before hardware audio/display callbacks publish a new route
     * snapshot and advance [outputRouteGeneration]. Absorbs transient HDMI
     * hotplug / AVR EDID / display mode flaps at the source so `outputContextId`
     * never churns when a flap returns to the same planning route.
     */
    private val routeSettleDelayMs: Long = DEFAULT_ROUTE_SETTLE_DELAY_MS,
    /**
     * The opt-in app-packed IEC 61937 path (#823). While it is off, the
     * capabilities published here are exactly what the route probe reports.
     */
    private val appPackedPassthrough: AppPackedPassthroughSwitch = AppPackedPassthroughSwitch(),
    /** The viewer's Surround Passthrough choice; what is published never exceeds it. */
    private val surroundPassthrough: SurroundPassthroughLimit = SurroundPassthroughLimit(),
) {
    private val appContext = context.applicationContext
    private val audioManager = appContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val mainHandler = Handler(Looper.getMainLooper())
    private val stateLock = Any()

    private val mediaAttrs = AudioAttributes.Builder()
        .setUsage(C.USAGE_MEDIA)
        .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
        .build()

    private val _capabilities = MutableStateFlow(AudioPassthroughCapabilities())
    val capabilities: StateFlow<AudioPassthroughCapabilities> = _capabilities.asStateFlow()
    private val generationCounter = AtomicLong(0)
    private val _outputRouteGeneration = MutableStateFlow(0L)
    val outputRouteGeneration: StateFlow<Long> = _outputRouteGeneration.asStateFlow()
    @Volatile
    private var playbackRouteSnapshot = AudioPlaybackRouteSnapshot(
        sinkType = "unknown",
        routeGeneration = 0L,
        capabilities = AudioPassthroughCapabilities(),
    )
    private var routeSnapshotInitialized = false
    private var planningRouteIdentity: AudioPlanningRouteIdentity? = null
    private var latestReceivedCapabilities: AudioCapabilities? = null
    private var latestSpatializerEnabled: Boolean? = null
    private var pendingAudioRefresh = false
    private var pendingCapabilityProbe = false
    private var pendingDisplayRefresh = false
    private val settleRouteRunnable = Runnable { flushSettledRouteUpdate() }

    private fun publishAudioCapabilitiesLocked(next: AudioPassthroughCapabilities) {
        val capabilitiesChanged = _capabilities.value != next
        val devices = runCatching(::currentOutputDevices).getOrDefault(emptyList())
        val sinkType = sinkType(devices)
        val nextRouteIdentity = audioPlanningRouteIdentity(
            sinkType = sinkType,
            capabilities = next,
        )
        val routeChanged = planningRouteIdentity != nextRouteIdentity
        if (!capabilitiesChanged && !routeChanged && routeSnapshotInitialized) return
        val generation = if (routeChanged) {
            generationCounter.incrementAndGet()
        } else {
            _outputRouteGeneration.value
        }
        playbackRouteSnapshot = AudioPlaybackRouteSnapshot(
            sinkType = sinkType,
            routeGeneration = generation,
            capabilities = next.immutableCopy(),
        )
        planningRouteIdentity = nextRouteIdentity
        routeSnapshotInitialized = true
        _capabilities.value = next
        _outputRouteGeneration.value = generation
        Log.i(
            TAG,
            "Audio output capabilities updated: " +
                "codecs=${next.passthroughCodecs} maxChannels=${next.maxChannels} " +
                "entries=${next.entries}",
        )
    }

    internal fun publishSpatializerEnabled(enabled: Boolean) {
        synchronized(stateLock) {
            latestSpatializerEnabled = enabled
            val current = _capabilities.value
            if (current.spatializerEnabled == enabled && routeSnapshotInitialized) return
            val next = current.copy(spatializerEnabled = enabled)
            playbackRouteSnapshot = playbackRouteSnapshot.copy(
                capabilities = next.immutableCopy(),
            )
            _capabilities.value = next
        }
    }

    private fun scheduleRouteRefresh(
        audio: Boolean = false,
        receivedCaps: AudioCapabilities? = null,
        probeCapabilities: Boolean = false,
        display: Boolean = false,
    ) {
        synchronized(stateLock) {
            if (audio) {
                pendingAudioRefresh = true
                if (receivedCaps != null) latestReceivedCapabilities = receivedCaps
                if (probeCapabilities) pendingCapabilityProbe = true
            }
            if (display) {
                pendingDisplayRefresh = true
            }
            mainHandler.removeCallbacks(settleRouteRunnable)
            if (routeSettleDelayMs > 0L) {
                mainHandler.postDelayed(settleRouteRunnable, routeSettleDelayMs)
            } else {
                mainHandler.post(settleRouteRunnable)
            }
        }
    }

    private fun flushSettledRouteUpdate() {
        synchronized(stateLock) {
            val refreshAudio = pendingAudioRefresh
            val probeCapabilities = pendingCapabilityProbe
            val refreshDisplay = pendingDisplayRefresh
            val receivedCaps = latestReceivedCapabilities
            pendingAudioRefresh = false
            pendingCapabilityProbe = false
            pendingDisplayRefresh = false
            if (!refreshAudio && !refreshDisplay) return

            var nextCaps: AudioPassthroughCapabilities? = null
            var nextSinkType: String? = null
            var nextIdentity: AudioPlanningRouteIdentity? = null
            var capabilitiesChanged = false
            var audioRouteChanged = false
            if (refreshAudio) {
                val rawCaps = if (probeCapabilities || Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
                    AudioCapabilities.getCapabilities(appContext, mediaAttrs, null, emptyList())
                } else {
                    receivedCaps ?: AudioCapabilities.getCapabilities(appContext, mediaAttrs, null, emptyList())
                }
                latestReceivedCapabilities = rawCaps
                val mapped = mapCapabilitiesLocked(rawCaps)
                val devices = runCatching(::currentOutputDevices).getOrDefault(emptyList())
                val sink = sinkType(devices)
                val identity = audioPlanningRouteIdentity(
                    sinkType = sink,
                    capabilities = mapped,
                )
                nextCaps = mapped
                nextSinkType = sink
                nextIdentity = identity
                capabilitiesChanged = _capabilities.value != mapped
                audioRouteChanged = planningRouteIdentity != identity
            }

            var displayChanged = false
            var nextDisplayHdr: DisplayHdrProbeResult? = null
            if (refreshDisplay) {
                val probed = DisplayHdrProbe.probeDetailed(appContext, playbackDisplayId)
                if (probed != lastDisplayHdr) {
                    displayChanged = true
                    nextDisplayHdr = probed
                }
            }

            val routeChanged = audioRouteChanged || displayChanged
            if (!capabilitiesChanged && !routeChanged && routeSnapshotInitialized) return

            val generation = if (routeChanged) {
                generationCounter.incrementAndGet()
            } else {
                _outputRouteGeneration.value
            }
            if (nextDisplayHdr != null) {
                lastDisplayHdr = nextDisplayHdr
            }
            // Display-only changes keep the last coherent audio snapshot so a
            // display event mid-flap cannot pin a transient sink in the snapshot.
            val publishedSinkType = nextSinkType ?: playbackRouteSnapshot.sinkType
            val publishedCapabilities = nextCaps ?: playbackRouteSnapshot.capabilities
            playbackRouteSnapshot = AudioPlaybackRouteSnapshot(
                sinkType = publishedSinkType,
                routeGeneration = generation,
                capabilities = publishedCapabilities.immutableCopy(),
            )
            if (nextIdentity != null) {
                planningRouteIdentity = nextIdentity
            }
            routeSnapshotInitialized = true
            if (nextCaps != null) {
                _capabilities.value = nextCaps
            }
            _outputRouteGeneration.value = generation
            if (nextCaps != null) {
                Log.i(
                    TAG,
                    "Audio output capabilities updated: " +
                        "codecs=${nextCaps.passthroughCodecs} maxChannels=${nextCaps.maxChannels} " +
                        "entries=${nextCaps.entries}",
                )
            }
        }
    }

    // Compared as the detailed result so an evidence-tier change (a probe
    // that went from unknown to a confirmed SDR panel, or a display hot-plug
    // that swapped the owning display) also rotates the output context id
    // and triggers the bounded output_change replan.
    private var lastDisplayHdr = DisplayHdrProbe.probeDetailed(appContext)

    /**
     * The display that owns the playback surface, mirrored from
     * [PlaybackCapabilityDetector.playbackDisplayId]. The change detector
     * below must watch the same panel the capability probe describes, or a
     * mode change on a secondary display never rotates the output context.
     * Setting it re-probes immediately so a switch of owning display is itself
     * an output change.
     */
    @Volatile
    var playbackDisplayId: Int? = null
        set(value) {
            synchronized(stateLock) {
                field = value
                publishDisplayCapabilitiesIfChangedLocked()
            }
        }

    private fun publishDisplayCapabilitiesIfChangedLocked() {
        val next = DisplayHdrProbe.probeDetailed(appContext, playbackDisplayId)
        if (next == lastDisplayHdr) return
        lastDisplayHdr = next
        val generation = generationCounter.incrementAndGet()
        // Keep the last coherent audio snapshot; never sample a potentially
        // mid-flap sink outside the settled audio update path.
        playbackRouteSnapshot = playbackRouteSnapshot.copy(
            routeGeneration = generation,
        )
        routeSnapshotInitialized = true
        _outputRouteGeneration.value = generation
    }

    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) = scheduleRouteRefresh(display = true)
        override fun onDisplayRemoved(displayId: Int) = scheduleRouteRefresh(display = true)
        override fun onDisplayChanged(displayId: Int) = scheduleRouteRefresh(display = true)
    }

    private val receiver = AudioCapabilitiesReceiver(
        appContext,
        AudioCapabilitiesReceiver.Listener { caps ->
            scheduleRouteRefresh(audio = true, receivedCaps = caps)
        },
        mediaAttrs,
        /* routedDevice = */ null,
    )

    // Media3 can merge different HDMI reports into identical capabilities.
    // Refresh the port evidence even when the device itself did not change.
    private var hdmiPlug: Intent? = null
    private val hdmiEvidenceReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (isInitialStickyBroadcast) return
            val disconnected = intent.getIntExtra(AudioManager.EXTRA_AUDIO_PLUG_STATE, -1) == 0
            appPackedPassthrough.invalidateHdmi(disconnected)
            synchronized(stateLock) { hdmiPlug = intent }
            scheduleRouteRefresh(audio = true, probeCapabilities = true)
        }
    }

    // Media3 only registers its device callback on Q+. Before Q a USB,
    // Bluetooth, wired or line output can own playback while HDMI stays plugged.
    private val preQDeviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<AudioDeviceInfo>) =
            scheduleRouteRefresh(audio = true, probeCapabilities = true)
        override fun onAudioDevicesRemoved(removedDevices: Array<AudioDeviceInfo>) {
            handleRemovedOutputs(removedDevices)
            scheduleRouteRefresh(audio = true, probeCapabilities = true)
        }
    }

    // Media3 only notifies when merged capabilities change. A receiver
    // replacement can look identical after the route settle delay.
    private fun handleRemovedOutputs(devices: Array<AudioDeviceInfo>) {
        if (devices.any { !it.isSource && sinkCategory(it) in HDMI_SINK_TYPES }) {
            appPackedPassthrough.invalidateHdmi(disconnected = true)
        }
    }

    private val appPackedDeviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<AudioDeviceInfo>) = refreshAppPackedRoute()
        override fun onAudioDevicesRemoved(removedDevices: Array<AudioDeviceInfo>) {
            handleRemovedOutputs(removedDevices)
            refreshAppPackedRoute()
        }
    }

    private fun refreshAppPackedRoute() {
        if (appPackedPassthrough.enabled) scheduleRouteRefresh(audio = true)
    }

    private val preQSurroundSettingsObserver = object : ContentObserver(mainHandler) {
        override fun onChange(selfChange: Boolean) =
            scheduleRouteRefresh(audio = true, probeCapabilities = true)
    }

    // Spatializer (Android 12+ / API 31+). The head-tracking + enabled state
    // flips independently of the audio route (e.g. plugging in BT head-tracked
    // earbuds on the same device), so we subscribe and re-emit.
    /**
     * All Spatializer access is confined to [SpatializerBridge], held here as
     * `Any?` so no Spatializer type appears in this class's fields, signatures
     * or method bodies. That isolation is the point: ART resolves a method's
     * referenced classes when the method runs, before any version branch inside
     * it is evaluated, so a reference sitting in an untaken `if` still throws
     * NoClassDefFoundError on a device without the class — and a runCatching
     * around it does not help, because the failure happens outside the try.
     */
    private val spatializerBridge: Any? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S_V2) {
            runCatching {
                SpatializerBridge(audioManager, Executor(mainHandler::post)) { enabled ->
                    publishSpatializerEnabled(enabled)
                }
            }.getOrNull()
        } else null

    init {
        // register() returns the current snapshot; the listener is only for
        // later changes. Discarding this value leaves a stable HDMI route at
        // the empty default forever because no route-change callback follows.
        val initialCapabilities = receiver.register()
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            audioManager.registerAudioDeviceCallback(preQDeviceCallback, mainHandler)
            for (setting in PRE_Q_SURROUND_SETTINGS) {
                appContext.contentResolver.registerContentObserver(
                    Settings.Global.getUriFor(setting), false, preQSurroundSettingsObserver,
                )
            }
        } else {
            audioManager.registerAudioDeviceCallback(appPackedDeviceCallback, mainHandler)
        }
        synchronized(stateLock) {
            hdmiPlug = appContext.registerReceiver(
                hdmiEvidenceReceiver,
                IntentFilter(AudioManager.ACTION_HDMI_AUDIO_PLUG),
                /* broadcastPermission = */ null,
                mainHandler,
            )
        }
        // Republish through the settled route path: a changed claim set is a
        // planning route change, so the open session replans against it.
        // Registered before the first publish, which reads the switch: the
        // TV app sets it from another thread at launch, and a change landing
        // between that read and a later registration would never republish.
        appPackedPassthrough.addListener { scheduleRouteRefresh(audio = true, probeCapabilities = true) }
        surroundPassthrough.addListener { scheduleRouteRefresh(audio = true, probeCapabilities = true) }
        synchronized(stateLock) {
            latestReceivedCapabilities = initialCapabilities
            publishAudioCapabilitiesLocked(mapCapabilitiesLocked(initialCapabilities))
        }
        (appContext.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager)
            ?.registerDisplayListener(displayListener, mainHandler)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S_V2) {
            runCatching { (spatializerBridge as? SpatializerBridge)?.subscribe() }
        }
    }

    private fun mapCapabilitiesLocked(caps: AudioCapabilities): AudioPassthroughCapabilities =
        mapRouteLocked(caps).limitedTo(surroundPassthrough.mode)

    private fun mapRouteLocked(caps: AudioCapabilities): AudioPassthroughCapabilities {
        // A toggle or removal can invalidate even the first read of the port.
        val switchGeneration = appPackedPassthrough.generationIfEnabled()
        // The platform can accept DTS for a sink that does not decode it (an
        // Amlogic box in front of an LG 2025 TV); never claim passthrough there.
        val sinkDtsReport by lazy { HdmiSinkDtsSupport.hdmiSinkDtsReport(appContext) }
        val preQ = Build.VERSION.SDK_INT < Build.VERSION_CODES.Q
        val rawSinkReport = if (preQ) hdmiAudioSinkReport(hdmiPlug) else null
        // Codec claims and entries use only a trusted report. An untrusted one
        // may still lower the channel ceiling below Media3's, never raise it.
        val sinkReport = rawSinkReport?.takeIf { preQHdmiEvidenceIsTrusted() }
        val supportedEncodings = encodingSupport.filter { support ->
            Build.VERSION.SDK_INT >= support.minSdk &&
                (caps.supportsEncoding(support.encoding) ||
                    (preQ && support.codec == "dts" &&
                        sinkReport?.encodings?.contains(AudioFormat.ENCODING_DTS_HD) == true &&
                        caps.supportsEncoding(AudioFormat.ENCODING_DTS_HD))) &&
                (support.codec !in DTS_CODECS || sinkDtsReport != DtsSupport.NONE)
        }
        val codecs = supportedEncodings.map(EncodingSupport::codec)

        val spatializerEnabled = latestSpatializerEnabled
            ?: if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S_V2) {
                runCatching { (spatializerBridge as? SpatializerBridge)?.isEnabled() }.getOrNull() ?: false
            } else false

        // Q+ probes each encoded format: Media3's aggregate maxChannelCount
        // alone cannot describe per-codec layouts. Pre-Q uses only explicit
        // HDMI sink evidence, never Media3's default/forced surround values.
        val entries = probePassthroughEntries(supportedEncodings, sinkReport)
        // This ceiling also bounds decoded/transcoded audio. Pre-Q entries
        // deliberately cap lossy codecs below the sink's PCM channel ceiling.
        val maxChannels = if (preQ) {
            val media3Ceiling = caps.maxChannelCount.coerceAtLeast(2)
            sinkReport?.maxChannelCount
                ?: rawSinkReport?.let { minOf(it.maxChannelCount, media3Ceiling).coerceAtLeast(2) }
                ?: media3Ceiling
        } else {
            entries.flatMap(AudioPassthroughEntry::channelCounts).maxOrNull()
                ?: caps.maxChannelCount.coerceAtLeast(2)
        }

        val probed = AudioPassthroughCapabilities(
            passthroughCodecs = codecs,
            spatializerEnabled = spatializerEnabled,
            maxChannels = maxChannels,
            entries = entries,
        )
        if (switchGeneration == null) return probed
        // Device lists can outlive an explicit unplug. A missing broadcast
        // is different: Q+ can still establish HDMI from the media route.
        val hdmi = hdmiPlug?.getIntExtra(AudioManager.EXTRA_AUDIO_PLUG_STATE, -1) != 0 &&
            appPackedRouteIsHdmi(preQ, rawSinkReport)
        // The port wins. A PCM-only port leaves the decision to the HDMI
        // report, then the platform. Core alone never authorizes HD bursts.
        val dts = if (!hdmi) DtsSupport.NONE else sinkDtsReport
            ?: hdmiPlug?.getIntArrayExtra(AudioManager.EXTRA_ENCODINGS)?.let {
                HdmiSinkDtsSupport.reportedDtsSupport(listOf(it))
            }
            ?: when {
                "dts_hd" in codecs -> DtsSupport.HD
                "dts" in codecs -> DtsSupport.CORE
                else -> DtsSupport.NONE
            }
        if (!appPackedPassthrough.publishRoute(switchGeneration, hdmi, dts)) return probed
        if (!hdmi) {
            Log.i(APP_PACKED_PASSTHROUGH_LOG_TAG, "App-packed passthrough on, but HDMI does not own the media route")
            return probed
        }
        return AppPackedPassthroughCapabilities.overlay(probed, dts).also {
            Log.i(
                APP_PACKED_PASSTHROUGH_LOG_TAG,
                "App-packed passthrough claims codecs=${AppPackedPassthroughCapabilities.codecs(dts)} " +
                    "probedCodecs=${probed.passthroughCodecs} probedEntries=${probed.entries.size}",
            )
        }
    }

    /**
     * App-packed bursts only mean something to an HDMI receiver. Pre-Q needs a
     * plugged HDMI report and no competing output, as for trusted evidence,
     * but deliberately not automatic surround policy: under a forced policy is
     * exactly where the platform converts TrueHD and DTS-HD and app packing is
     * needed.
     */
    private fun appPackedRouteIsHdmi(preQ: Boolean, rawSinkReport: HdmiAudioSinkReport?): Boolean =
        if (preQ) {
            // Legacy ARC cannot carry the eight-channel high-bit-rate carrier
            // here either; sinkCategory counts it as "hdmi", so check it apart.
            rawSinkReport != null && noOutputCompetesWithHdmi() && runCatching {
                audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS).none { it.type == AudioDeviceInfo.TYPE_HDMI_ARC }
            }.getOrDefault(false)
        } else {
            // Legacy ARC cannot carry the eight-channel high-bit-rate carrier.
            val devices = runCatching(::currentOutputDevices).getOrDefault(emptyList())
            sinkType(devices) in HDMI_SINK_TYPES &&
                devices.none { it.type == AudioDeviceInfo.TYPE_HDMI_ARC } &&
                // Below Android 13 the list is every connected output, not the
                // media route, so HDMI owns the route only with nothing
                // competing, as on pre-Q.
                (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU || noOutputCompetesWithHdmi())
        }

    /**
     * Returns a privacy-safe category for the active media sink. Device names,
     * addresses, and HDMI product strings are intentionally never sent to the
     * server. API 33+ exposes the route selected for media attributes; older
     * releases can only expose connected outputs, so their result is a
     * conservative category ordered by the routes most relevant to playback.
     */
    fun currentSinkType(): String {
        val devices = runCatching(::currentOutputDevices).getOrDefault(emptyList())
        return sinkType(devices)
    }

    /** Planning callers consume this single value, never separate route flows. */
    fun playbackRouteSnapshot(): AudioPlaybackRouteSnapshot = playbackRouteSnapshot

    /** Privacy-safe immutable route evidence. Raw device names and addresses never leave this class. */
    fun diagnosticsSnapshot(): AudioDiagnosticsSnapshot {
        val devices = currentOutputDevices()
        val planning = playbackRouteSnapshot
        return AudioDiagnosticsSnapshot(
            sinkType = planning.sinkType,
            routeHashes = devices.map(::routeHash).distinct().sorted(),
            routeGeneration = planning.routeGeneration,
            capabilities = planning.capabilities,
        )
    }

    private fun AudioPassthroughCapabilities.immutableCopy(): AudioPassthroughCapabilities = copy(
        passthroughCodecs = passthroughCodecs.toList(),
        entries = entries.map { entry ->
            entry.copy(
                channelCounts = entry.channelCounts.toList(),
                layouts = entry.layouts.toList(),
            )
        },
    )

    private fun currentOutputDevices(): List<AudioDeviceInfo> =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val attrs = android.media.AudioAttributes.Builder()
                .setUsage(android.media.AudioAttributes.USAGE_MEDIA)
                .setContentType(android.media.AudioAttributes.CONTENT_TYPE_MOVIE)
                .build()
            audioManager.getAudioDevicesForAttributes(attrs)
        } else {
            audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS).toList()
        }

    private fun sinkType(devices: List<AudioDeviceInfo>): String =
        devices.map(::sinkCategory).minByOrNull(::sinkPriority) ?: "unknown"

    private fun routeHash(device: AudioDeviceInfo): String {
        // getAddress() is API 28; below that the route is identified by type and
        // id alone. Unguarded this threw NoSuchMethodError on Android 7-8.1
        // whenever diagnostics were collected.
        val address =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) device.address else ""
        val raw = "${device.type}|${device.id}|$address"
        return MessageDigest.getInstance("SHA-256")
            .digest(raw.encodeToByteArray())
            .take(ROUTE_HASH_BYTES)
            .joinToString(separator = "") { byte -> "%02x".format(Locale.ROOT, byte.toInt() and 0xff) }
    }

    private fun sinkCategory(device: AudioDeviceInfo): String = when (device.type) {
        AudioDeviceInfo.TYPE_HDMI,
        AudioDeviceInfo.TYPE_HDMI_ARC,
        -> "hdmi"
        AudioDeviceInfo.TYPE_HDMI_EARC -> "hdmi_earc"
        AudioDeviceInfo.TYPE_USB_ACCESSORY,
        AudioDeviceInfo.TYPE_USB_DEVICE,
        AudioDeviceInfo.TYPE_USB_HEADSET,
        -> "usb"
        AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
        AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
        AudioDeviceInfo.TYPE_BLE_HEADSET,
        AudioDeviceInfo.TYPE_BLE_SPEAKER,
        -> "bluetooth"
        AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
        AudioDeviceInfo.TYPE_WIRED_HEADSET,
        AudioDeviceInfo.TYPE_LINE_ANALOG,
        AudioDeviceInfo.TYPE_LINE_DIGITAL,
        -> "wired"
        AudioDeviceInfo.TYPE_BUILTIN_EARPIECE,
        AudioDeviceInfo.TYPE_BUILTIN_SPEAKER,
        -> "built_in"
        else -> "other"
    }

    private fun sinkPriority(category: String): Int = when (category) {
        "hdmi_earc" -> 0
        "hdmi" -> 1
        "usb" -> 2
        "bluetooth" -> 3
        "wired" -> 4
        "built_in" -> 5
        else -> 6
    }

    /**
     * Pre-Q cannot query the selected media route or per-codec HDMI profiles.
     * Trust a plugged HDMI report only with no competing USB, Bluetooth,
     * wired, line, dock or hearing-aid output and with automatic surround
     * policy. Pre-Q media routing picks a digital dock or a hearing aid ahead
     * of HDMI; [AudioDeviceInfo.TYPE_DOCK] also covers analog docks, which
     * rank below HDMI, so those fail closed. Android 9 can
     * add policy-forced formats to the HDMI port itself, so an explicit report
     * alone is insufficient. Media3's forced external-surround override is
     * likewise unproven, so it fails closed.
     * Inspection failures never earn entries. The raw report still supplies
     * the aggregate ceiling used for decoded audio.
     */
    private fun preQHdmiEvidenceIsTrusted(): Boolean = runCatching {
        if (!noOutputCompetesWithHdmi()) return@runCatching false
        val resolver = appContext.contentResolver
        val surroundPolicy = Settings.Global.getString(resolver, "encoded_surround_output")
        if (surroundPolicy != null && surroundPolicy.toIntOrNull() != 0) return@runCatching false
        // external_surround_sound_enabled is deliberately not consulted: a Fire
        // TV Cube (Fire OS 7) set to Surround Sound "Best Available" reports 0,
        // and Media3 merges the HDMI report whatever its value. The AC3/E-AC3
        // Media3 adds when it is 1 cannot earn entries, because entries only
        // cover encodings in the raw HDMI report.
        Settings.Global.getInt(resolver, "use_external_surround_sound_flag", 0) != 1
    }.getOrDefault(false)

    /** No USB, Bluetooth, wired, line, dock or hearing-aid output competes with HDMI. */
    private fun noOutputCompetesWithHdmi(): Boolean = runCatching {
        audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS).none {
            sinkCategory(it) in setOf("usb", "bluetooth", "wired") ||
                it.type == AudioDeviceInfo.TYPE_DOCK ||
                // Hearing-aid outputs only exist from Android 9 (API 28).
                (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && it.type == AudioDeviceInfo.TYPE_HEARING_AID)
        }
    }.getOrDefault(false)

    /**
     * Probe encoded layouts on Q+, or derive them from the HDMI sink's own
     * encoding list and channel ceiling on older releases, after checking route
     * ownership and surround policy. Defaults or forced capabilities cannot
     * earn entries; [buildPassthroughEntries] bounds the per-codec claims.
     */
    private fun probePassthroughEntries(
        encodings: List<EncodingSupport>,
        sinkReport: HdmiAudioSinkReport?,
    ): List<AudioPassthroughEntry> {
        // All classes used here exist on minSdk 24. Newer direct-playback
        // methods stay behind the existing version checks below.
        val audioAttrs by lazy {
            android.media.AudioAttributes.Builder()
                .setUsage(android.media.AudioAttributes.USAGE_MEDIA)
                .setContentType(android.media.AudioAttributes.CONTENT_TYPE_MOVIE)
                .build()
        }
        return buildPassthroughEntries(
            sdkInt = Build.VERSION.SDK_INT,
            encodings = encodings,
            hdmiSinkReport = { sinkReport },
            supportsLayout = { support, candidate ->
                runCatching {
                    supportsBitstreamOutput(support.encoding, candidate.channelMask, audioAttrs)
                }.getOrDefault(false)
            },
        )
    }

    internal data class AudioLayoutProbe(
        val channelCount: Int,
        val channelMask: Int,
        val layoutNames: List<String>,
    )

    internal data class EncodingSupport(
        val codec: String,
        val encoding: Int,
        val minSdk: Int = 1,
        val maxChannels: Int = 8,
    )

    companion object {
        /**
         * Quiet window before hardware audio/display callbacks advance
         * [outputRouteGeneration]. Matches the track-selection settle window so
         * transient HDMI hotplug / AVR EDID / display mode flaps coalesce.
         */
        const val DEFAULT_ROUTE_SETTLE_DELAY_MS = 1_500L

        private const val TAG = "AudioCapabilityMgr"
        private const val ROUTE_HASH_BYTES = 16
        private val DTS_CODECS = setOf("dts", "dts_hd")
        private val HDMI_SINK_TYPES = setOf("hdmi", "hdmi_earc")
        private val PRE_Q_SURROUND_SETTINGS = listOf(
            "encoded_surround_output", "use_external_surround_sound_flag", "external_surround_sound_enabled",
        )

        private val encodingSupport = listOf(
            EncodingSupport("ac3", AudioFormat.ENCODING_AC3, maxChannels = 6),
            EncodingSupport("eac3", AudioFormat.ENCODING_E_AC3),
            EncodingSupport("eac3_joc", AudioFormat.ENCODING_E_AC3_JOC, Build.VERSION_CODES.P, maxChannels = 6),
            EncodingSupport("dts", AudioFormat.ENCODING_DTS, maxChannels = 6),
            EncodingSupport("dts_hd", AudioFormat.ENCODING_DTS_HD, Build.VERSION_CODES.M),
            EncodingSupport("truehd", AudioFormat.ENCODING_DOLBY_TRUEHD, Build.VERSION_CODES.N_MR1),
            EncodingSupport("ac4", AudioFormat.ENCODING_AC4, Build.VERSION_CODES.P, maxChannels = 6),
        )
    }
}

/**
 * Every reference to [android.media.Spatializer] lives here, and this class is
 * only ever loaded on API 32+.
 *
 * `Spatializer` and `AudioManager.getSpatializer()` were added in API 32
 * (S_V2), not 31 — an Android 12 device therefore has no such class, and
 * touching it from a class that loads on every API level takes the whole
 * process down at construction time.
 */
@androidx.annotation.RequiresApi(Build.VERSION_CODES.S_V2)
private class SpatializerBridge(
    audioManager: AudioManager,
    private val callbackExecutor: Executor,
    private val onEnabledChanged: (Boolean) -> Unit,
) {
    private val spatializer: android.media.Spatializer = audioManager.spatializer

    private val listener = object : android.media.Spatializer.OnSpatializerStateChangedListener {
        override fun onSpatializerEnabledChanged(sp: android.media.Spatializer, enabled: Boolean) {
            onEnabledChanged(enabled)
        }

        override fun onSpatializerAvailableChanged(sp: android.media.Spatializer, available: Boolean) {
            // Available but disabled == the user turned spatialisation off —
            // ride the enabledChanged callback above instead.
        }
    }

    fun subscribe() {
        spatializer.addOnSpatializerStateChangedListener(callbackExecutor, listener)
    }

    fun isEnabled(): Boolean = spatializer.isEnabled
}

// Planning omits failed probes. Playback keeps the platform decoder on failure.
@Suppress("DEPRECATION")
internal fun supportsBitstreamOutput(
    encoding: Int,
    channelMask: Int,
    attributes: android.media.AudioAttributes,
): Boolean {
    val format = AudioFormat.Builder()
        .setEncoding(encoding)
        .setSampleRate(48_000)
        .setChannelMask(channelMask)
        .build()
    return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        val support = AudioManager.getDirectPlaybackSupport(format, attributes)
        support and AudioManager.DIRECT_PLAYBACK_BITSTREAM_SUPPORTED != 0
    } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
        AudioTrack.isDirectPlaybackSupported(format, attributes)
    } else {
        false
    }
}

/**
 * The encoded layouts probed per audio format. Deliberately the single source
 * of truth: [PROBED_PASSTHROUGH_CHANNEL_COUNTS] is derived from it, so the
 * reader of a passthrough entry can never disagree with the writer about which
 * counts were actually asked. A constant that merely *claimed* to match would
 * need a runtime check, and a structural invariant is not worth crashing
 * capability detection over.
 */
@UnstableApi
internal val PASSTHROUGH_LAYOUT_PROBES: List<AudioCapabilityManager.AudioLayoutProbe> = listOf(
    AudioCapabilityManager.AudioLayoutProbe(2, AudioFormat.CHANNEL_OUT_STEREO, listOf("stereo")),
    // FFprobe commonly distinguishes 5.1 and 5.1(side), while Android exposes
    // one encoded six-channel mask to AudioTrack.
    AudioCapabilityManager.AudioLayoutProbe(
        6,
        AudioFormat.CHANNEL_OUT_5POINT1,
        listOf("5.1", "5.1(side)"),
    ),
    AudioCapabilityManager.AudioLayoutProbe(
        8,
        AudioFormat.CHANNEL_OUT_7POINT1_SURROUND,
        listOf("7.1"),
    ),
)
