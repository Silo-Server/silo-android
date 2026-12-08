package org.siloserver.silo.common.plugins

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.os.Build
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.audio.AudioCapabilities
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import org.siloserver.silo.common.player.FfmpegAudioSupport
import org.siloserver.silo.common.player.audio.DelayAudioProcessor
import org.siloserver.silo.common.player.audio.HdmiSinkDtsSupport
import org.siloserver.silo.common.player.audio.PassthroughSuppressingAudioSink

/**
 * Silo+ player audio: per-format passthrough (Auto, On or Off), an audio
 * delay, and a wait after the TV changes frame rate. Mainly for Fire TV,
 * where bitstreaming DTS-HD and E-AC3 often fails:
 *
 * - The Fire TV Cube passes only the DTS core of DTS-HD and DTS:X, and
 *   asking it for full DTS-HD goes silent or freezes. On Auto, Silo+
 *   decodes DTS-HD itself (bundled FFmpeg) to multichannel PCM on Fire TV.
 * - E-AC3 (Dolby Digital Plus) bitstreaming fails or drifts out of sync on
 *   some Fire TVs; Off decodes it to PCM instead (Kodi's workaround).
 * - HD audio after a refresh-rate switch can freeze or go silent; the settle
 *   wait holds playback until the TV and receiver have caught up.
 *
 * Off on a format decodes it on the device: with the bundled FFmpeg decoder
 * where the platform has none, so the channels are kept.
 */
@OptIn(UnstableApi::class)
object SiloPlusAudio {

    enum class Codec(val key: String, val label: String, val mimes: Set<String>) {
        EAC3("eac3", "Dolby Digital Plus (E-AC3, Atmos)", setOf(MimeTypes.AUDIO_E_AC3, MimeTypes.AUDIO_E_AC3_JOC)),
        TRUEHD("truehd", "Dolby TrueHD", setOf(MimeTypes.AUDIO_TRUEHD)),
        DTS("dts", "DTS", setOf(MimeTypes.AUDIO_DTS, MimeTypes.AUDIO_DTS_EXPRESS)),
        DTSHD("dtshd", "DTS-HD and DTS:X", setOf(MimeTypes.AUDIO_DTS_HD, MimeTypes.AUDIO_DTS_X)),
    }

    const val AUTO = "auto"
    const val ON = "on"
    const val OFF = "off"
    private const val PREFS = "silo_plus_audio"

    /** Fire TV (any Amazon device): the reason Auto behaves differently. */
    val isFireTv: Boolean get() = Build.MANUFACTURER.equals("Amazon", true) || Build.MODEL.startsWith("AFT")

    fun mode(context: Context, c: Codec): String =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(c.key, AUTO) ?: AUTO

    fun setMode(context: Context, c: Codec, v: String) =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(c.key, v).apply()

    /** Audio delay, ms; positive = audio later. Applies when audio is decoded (not to passthrough). */
    fun delayMs(context: Context): Int = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getInt("delay", 0)
    fun setDelayMs(context: Context, v: Int) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
        .putInt("delay", v.coerceIn(DelayAudioProcessor.MIN_DELAY_MS, DelayAudioProcessor.MAX_DELAY_MS)).apply()

    /** How long to hold playback after a frame-rate switch; Auto = 2 s on Fire TV, none elsewhere. */
    fun settleMs(context: Context): Int {
        val v = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getInt("settle", -1)
        return if (v < 0) (if (isFireTv) 2000 else 0) else v
    }
    fun settleSetting(context: Context): Int = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getInt("settle", -1)
    fun setSettle(context: Context, v: Int) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putInt("settle", v).apply()

    /**
     * Formats whose passthrough failed while playing (the TV or receiver
     * refused the bitstream): decoded here for the rest of this session, as
     * Infuse falls back. Cleared when the app restarts, so a fixed HDMI chain
     * gets passthrough back.
     */
    private val failedPassthrough = java.util.Collections.synchronizedSet(HashSet<Codec>())

    /**
     * Passthrough of [format] just failed: decode it here from now on, unless
     * it already was. True when the player should be rebuilt and retried.
     */
    fun fallBackToDecoding(context: Context, format: Format?): Boolean {
        val mime = format?.sampleMimeType ?: return false
        val codec = Codec.entries.firstOrNull { mime in it.mimes } ?: return false
        // On means the person wants the bitstream whatever happens; already decoded means nothing to fall back to.
        if (mode(context, codec) == ON || decodeLocally(context, format)) return false
        return failedPassthrough.add(codec)
    }

    /** Should [format] be decoded here rather than sent to the TV or receiver as a bitstream? */
    fun decodeLocally(context: Context, format: Format): Boolean {
        val mime = format.sampleMimeType ?: return false
        val codec = Codec.entries.firstOrNull { mime in it.mimes } ?: return false
        if (codec in failedPassthrough && mode(context, codec) != ON) return true
        return when (mode(context, codec)) {
            OFF -> true
            ON -> false
            else -> when {
                // The sink can't decode DTS at all: decode it here (Silo's own check).
                (codec == Codec.DTS || codec == Codec.DTSHD) && FfmpegAudioSupport.isAvailable() &&
                    HdmiSinkDtsSupport.shouldDecodeWithFfmpeg(context, mime) -> true
                // Fire TV passes only the DTS core of DTS-HD: decode it for every channel.
                codec == Codec.DTSHD && isFireTv && FfmpegAudioSupport.isAvailable() -> true
                else -> false
            }
        }
    }

    /** The audio output for a Silo+ player: passthrough per the settings, plus the delay. */
    fun buildSink(context: Context, delay: DelayAudioProcessor? = null): AudioSink {
        val app = context.applicationContext
        val forced = Codec.entries.filter { mode(app, it) == ON }
        @Suppress("DEPRECATION")
        val builder = if (forced.isEmpty()) {
            DefaultAudioSink.Builder(app)
        } else {
            // On = bitstream even when the device says it can't (Silo-Server/silo-android#823:
            // Fire OS under-reports DTS-HD and TrueHD over HDMI). The sink takes the device's
            // reported formats plus the forced ones, up to 8 channels.
            DefaultAudioSink.Builder().setAudioCapabilities(forcedCapabilities(app, forced))
        }
        if (delay != null) builder.setAudioProcessorChain(DefaultAudioSink.DefaultAudioProcessorChain(delay))
        return PassthroughSuppressingAudioSink(builder.build(), forceDecode = { f -> decodeLocally(app, f) })
    }

    /** A renderers factory whose audio goes through [buildSink]. */
    fun renderersFactory(context: Context, delay: DelayAudioProcessor? = null): DefaultRenderersFactory {
        val sink = buildSink(context, delay)
        return object : DefaultRenderersFactory(context) {
            override fun buildAudioSink(
                context: Context,
                enableFloatOutput: Boolean,
                enableAudioOutputPlaybackParams: Boolean,
            ): AudioSink = sink
        }
    }

    private val knownEncodings = intArrayOf(
        C.ENCODING_PCM_16BIT, C.ENCODING_AC3, C.ENCODING_E_AC3, C.ENCODING_E_AC3_JOC, C.ENCODING_AC4,
        C.ENCODING_DTS, C.ENCODING_DTS_HD, C.ENCODING_DTS_UHD_P2, C.ENCODING_DOLBY_TRUEHD,
    )

    private fun encodings(c: Codec): List<Int> = when (c) {
        Codec.EAC3 -> listOf(C.ENCODING_E_AC3, C.ENCODING_E_AC3_JOC, C.ENCODING_AC3)
        Codec.TRUEHD -> listOf(C.ENCODING_DOLBY_TRUEHD)
        Codec.DTS -> listOf(C.ENCODING_DTS)
        Codec.DTSHD -> listOf(C.ENCODING_DTS_HD, C.ENCODING_DTS)
    }

    @Suppress("DEPRECATION")
    private fun forcedCapabilities(context: Context, forced: List<Codec>): AudioCapabilities {
        val real = runCatching {
            AudioCapabilities.getCapabilities(context, AudioAttributes.DEFAULT, null, emptyList())
        }.getOrNull()
        val set = LinkedHashSet<Int>()
        set += C.ENCODING_PCM_16BIT
        real?.let { r -> knownEncodings.filterTo(set) { r.supportsEncoding(it) } }
        forced.forEach { set += encodings(it) }
        return AudioCapabilities(set.toIntArray(), maxOf(real?.maxChannelCount ?: 2, 8))
    }

    private fun modeLabel(v: String) = when (v) {
        ON -> "On (always bitstream)"
        OFF -> "Off (decode here)"
        else -> "Auto"
    }

    /**
     * The audio settings dialog. [onChanged] runs after a change that needs
     * the player rebuilt (passthrough or delay) to take effect.
     */
    fun showSettings(activity: Activity, onChanged: () -> Unit) {
        val rows = ArrayList<Pair<String, () -> Unit>>()
        rows += "Emby, Jellyfin and Plex play with: ${SiloPlusPlayer.label(SiloPlusPlayer.setting(activity), activity)} (from the next title)" to {
            SiloPlusPlayer.showChooser(activity) { showSettings(activity, onChanged) }
        }
        Codec.entries.forEach { c ->
            rows += "${c.label}: ${modeLabel(mode(activity, c))}" to {
                val opts = listOf(AUTO, ON, OFF)
                AlertDialog.Builder(activity, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                    .setTitle(c.label)
                    .setSingleChoiceItems(opts.map(::modeLabel).toTypedArray(), opts.indexOf(mode(activity, c))) { d, w ->
                        setMode(activity, c, opts[w])
                        d.dismiss()
                        onChanged()
                        showSettings(activity, onChanged)
                    }
                    .show()
            }
        }
        val delay = delayMs(activity)
        rows += "Audio delay: " + (if (delay == 0) "none" else "${if (delay > 0) "+" else ""}$delay ms") to {
            val steps = listOf(-1000, -500, -250, -100, 0, 100, 250, 500, 1000, 1500, 2000)
            AlertDialog.Builder(activity, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle("Audio delay (decoded audio)")
                .setSingleChoiceItems(steps.map { if (it == 0) "None" else "${if (it > 0) "+" else ""}$it ms" }.toTypedArray(), steps.indexOf(delay).coerceAtLeast(4)) { d, w ->
                    setDelayMs(activity, steps[w])
                    d.dismiss()
                    onChanged()
                    showSettings(activity, onChanged)
                }
                .show()
        }
        val settle = settleSetting(activity)
        rows += "Wait after frame-rate switch: " + when {
            settle < 0 -> "Auto (${settleMs(activity) / 1000.0} s)"
            settle == 0 -> "None"
            else -> "${settle / 1000.0} s"
        } to {
            val opts = listOf(-1, 0, 1000, 2000, 3000, 5000)
            AlertDialog.Builder(activity, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle("Wait after frame-rate switch")
                .setSingleChoiceItems(opts.map { if (it < 0) "Auto" else if (it == 0) "None" else "${it / 1000.0} s" }.toTypedArray(), opts.indexOf(settle).coerceAtLeast(0)) { d, w ->
                    setSettle(activity, opts[w])
                    d.dismiss()
                    showSettings(activity, onChanged)
                }
                .show()
        }
        AlertDialog.Builder(activity, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("Audio")
            .setMessage(
                "Passthrough sends surround formats to your TV or receiver to decode. If a format plays silent, stutters or drifts out of sync, set it to Off and Silo+ decodes it here instead." +
                    (if (isFireTv) " On Fire TV, Auto decodes DTS-HD here because Fire TV may pass only its DTS core." else "") +
                    " On sends the format to your receiver even when the device says it can't, which some Fire TV Cube and receiver setups need for DTS-HD and TrueHD. If On plays silent or fails, go back to Auto.",
            )
            .setItems(rows.map { it.first }.toTypedArray()) { _, w -> rows[w].second() }
            .setPositiveButton("Done", null)
            .show()
    }
}
