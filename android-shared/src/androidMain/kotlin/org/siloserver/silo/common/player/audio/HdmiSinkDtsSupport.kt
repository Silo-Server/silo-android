package org.siloserver.silo.common.player.audio

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.os.Build
import android.util.Log
import androidx.media3.common.C
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import org.siloserver.silo.common.player.FfmpegAudioSupport
import org.siloserver.silo.common.player.PASSTHROUGH_LAYOUT_PROBES
import org.siloserver.silo.common.player.supportsBitstreamOutput

internal enum class DtsSupport { NONE, CORE, HD }

/**
 * HDMI audio fallback for DTS and Dolby. On API 33+, AC-3 and E-AC-3 use
 * FFmpeg when the active HDMI route offers no bitstream support for the codec.
 *
 * DTS support comes from the encodings the sink's
 * output port lists (`AudioDeviceInfo.getEncodings()`) rather than from the
 * platform's passthrough answer (Media3 `AudioCapabilities`).
 *
 * The two disagree on Amlogic boxes (onn 4K Pro, Mi Box S): the platform
 * accepts DTS encodings and exposes a platform DTS decoder because the SoC
 * handles DTS itself, while the port of a sink with no DTS descriptor (every
 * LG 2025 TV) lists only Dolby codecs. On an onn 4K Pro in front of an LG C5,
 * DTS through that platform decoder played silent; the bundled FFmpeg decoder
 * plays it as multichannel PCM.
 */
@UnstableApi
object HdmiSinkDtsSupport {
    private const val TAG = "HdmiSinkDtsSupport"

    // AudioFormat constants newer than minSdk, as literals so they are read on
    // every platform level (a HAL can report them before the SDK names them).
    private const val ENCODING_PCM_24BIT_PACKED = 21
    private const val ENCODING_PCM_32BIT = 22
    private const val ENCODING_DTS_UHD_P1 = 27
    private const val ENCODING_DTS_HD_MA = 29
    private const val ENCODING_DTS_UHD_P2 = 30

    private val dtsMimeTypes = setOf(
        MimeTypes.AUDIO_DTS,
        MimeTypes.AUDIO_DTS_EXPRESS,
        MimeTypes.AUDIO_DTS_HD,
    )

    private val hdEncodings = setOf(
        AudioFormat.ENCODING_DTS_HD,
        ENCODING_DTS_UHD_P1,
        ENCODING_DTS_HD_MA,
        ENCODING_DTS_UHD_P2,
    )

    // Neither PCM nor the IEC 61937 transport says which codecs a sink decodes.
    private val nonCodecEncodings = setOf(
        AudioFormat.ENCODING_DEFAULT,
        AudioFormat.ENCODING_PCM_8BIT,
        AudioFormat.ENCODING_PCM_16BIT,
        AudioFormat.ENCODING_PCM_FLOAT,
        ENCODING_PCM_24BIT_PACKED,
        ENCODING_PCM_32BIT,
        AudioFormat.ENCODING_IEC61937,
    )

    @Volatile private var lastLoggedVerdict: String? = null
    @Volatile private var lastDolbyVerdict: String? = null

    // Absence of codec information preserves platform handling, but cannot
    // establish that a receiver can decode an app-packed DTS burst.
    internal fun reportedDtsSupport(hdmiSinkEncodings: List<IntArray>): DtsSupport? {
        if (hdmiSinkEncodings.any { port -> port.any { it in hdEncodings } }) return DtsSupport.HD
        if (hdmiSinkEncodings.any { AudioFormat.ENCODING_DTS in it }) return DtsSupport.CORE
        if (hdmiSinkEncodings.isEmpty() || hdmiSinkEncodings.any { port -> port.all { it in nonCodecEncodings } }) {
            return null
        }
        return DtsSupport.NONE
    }

    private val dolbyEncodings = mapOf(
        MimeTypes.AUDIO_AC3 to intArrayOf(C.ENCODING_AC3),
        MimeTypes.AUDIO_E_AC3 to intArrayOf(C.ENCODING_E_AC3),
        // Media3 can pass JOC to an ordinary E-AC-3 receiver.
        MimeTypes.AUDIO_E_AC3_JOC to intArrayOf(C.ENCODING_E_AC3_JOC, C.ENCODING_E_AC3),
    )

    internal fun shouldDecodeWithFfmpeg(
        mimeType: String?,
        ffmpegSupportsMimeType: (String) -> Boolean,
        keepPlatform: (String) -> Boolean,
    ): Boolean = mimeType != null &&
        (mimeType in dtsMimeTypes || mimeType in dolbyEncodings) &&
        ffmpegSupportsMimeType(mimeType) &&
        !keepPlatform(mimeType)

    fun shouldDecodeWithFfmpeg(context: Context, mimeType: String?): Boolean =
        shouldDecodeWithFfmpeg(mimeType, FfmpegAudioSupport::supportsMimeType) { mime ->
            if (mime in dtsMimeTypes) hdmiSinkDecodesDts(context) else keepPlatformDolby(context, mime)
        }

    // Amlogic can advertise offload and a decoder even when its Dolby library is
    // missing. Only API 33+ distinguishes bitstream from offload on the active route.
    internal fun keepPlatformDolby(context: Context, mime: String): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return true
        return runCatching {
            val manager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            val attrs = movieAttributes()
            val devices = manager.getAudioDevicesForAttributes(attrs)
            if (devices.isEmpty() || devices.any { !isHdmi(it.type) }) return true
            // The codec selector has only a MIME type. Keep working receivers
            // eligible if any layout in the planning probe carries this codec.
            dolbyEncodings.getValue(mime).any { encoding ->
                PASSTHROUGH_LAYOUT_PROBES.any { supportsBitstreamOutput(encoding, it.channelMask, attrs) }
            }
        }.onSuccess { supported ->
            val verdict = "$mime bitstream=$supported"
            if (verdict != lastDolbyVerdict) {
                lastDolbyVerdict = verdict
                Log.i(TAG, "HDMI Dolby support: $verdict")
            }
        }.getOrElse { error ->
            Log.w(TAG, "HDMI bitstream probe failed for $mime; keeping platform audio", error)
            true
        }
    }

    /**
     * [reportedDtsSupport] against the HDMI sink on the active media route.
     * Inspection failures answer true, keeping the platform's own handling.
     */
    fun hdmiSinkDecodesDts(context: Context): Boolean = hdmiSinkDtsReport(context) != DtsSupport.NONE

    internal fun hdmiSinkDtsReport(context: Context): DtsSupport? = runCatching {
        val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val encodings = activeHdmiSinkEncodings(audioManager)
        reportedDtsSupport(encodings).also { decodes ->
            val verdict = "$decodes ${encodings.joinToString { it.contentToString() }}"
            if (verdict != lastLoggedVerdict) {
                lastLoggedVerdict = verdict
                Log.i(TAG, "HDMI sink DTS support: $verdict")
            }
        }
    }.getOrElse { error ->
        Log.w(TAG, "HDMI sink inspection failed; keeping platform DTS handling", error)
        null
    }

    /**
     * Encodings of the HDMI outputs a movie plays through. API 33+ reads the
     * active media route; a route with no HDMI device (USB, Bluetooth, the
     * phone speaker) yields none, which [reportedDtsSupport] treats as
     * undescribed. Older releases can only list every connected HDMI output.
     */
    private fun activeHdmiSinkEncodings(audioManager: AudioManager): List<IntArray> {
        val devices = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            audioManager.getAudioDevicesForAttributes(movieAttributes())
        } else {
            audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS).toList()
        }
        return devices.filter { isHdmi(it.type) }.map(AudioDeviceInfo::getEncodings)
    }

    private fun movieAttributes() = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_MEDIA)
        .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
        .build()

    private fun isHdmi(type: Int): Boolean = type == AudioDeviceInfo.TYPE_HDMI ||
        type == AudioDeviceInfo.TYPE_HDMI_ARC ||
        (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && type == AudioDeviceInfo.TYPE_HDMI_EARC)
}
