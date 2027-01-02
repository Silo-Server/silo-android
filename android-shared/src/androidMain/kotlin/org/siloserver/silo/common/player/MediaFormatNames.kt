package org.siloserver.silo.common.player

import java.util.Locale

/** Media3 video codec ids and mimes as the short names people know: "HEVC". */
fun videoCodecShortName(codecOrMime: String?): String? {
    val raw = codecOrMime?.trim()?.lowercase(Locale.US)?.takeIf { it.isNotBlank() } ?: return null
    val id = raw.substringAfterLast('/')
    return when {
        id.startsWith("avc") || id == "h264" -> "H.264"
        id.startsWith("hev") || id.startsWith("hvc") || id == "hevc" || id == "h265" -> "HEVC"
        id.startsWith("dvh") || id.startsWith("dva") -> "Dolby Vision"
        id.startsWith("av01") || id == "av1" -> "AV1"
        id.startsWith("vp09") || id == "vp9" || id == "x-vnd.on2.vp9" -> "VP9"
        id.startsWith("vp08") || id == "vp8" -> "VP8"
        id.startsWith("mp4v") || id == "mpeg4" -> "MPEG-4"
        id == "mpeg2" || id == "mpeg2video" -> "MPEG-2"
        else -> id.substringBefore('.').uppercase(Locale.US).take(12)
    }
}

/** Media3 audio mimes and codec ids as the short names people know: "E-AC3". */
fun audioFormatShortName(codecOrMime: String?): String? =
    when (val id = codecOrMime?.trim()?.lowercase(Locale.US)?.substringAfterLast('/')) {
        null, "" -> null
        "mp4a-latm", "aac", "mp4a" -> "AAC"
        "ac3" -> "AC3"
        "eac3" -> "E-AC3"
        "eac3-joc" -> "Atmos"
        "true-hd", "truehd" -> "TrueHD"
        "vnd.dts", "dts" -> "DTS"
        "vnd.dts.hd", "dts.hd" -> "DTS-HD"
        "vnd.dts.uhd;profile=p2", "dts.uhd" -> "DTS:X"
        "opus" -> "Opus"
        "flac" -> "FLAC"
        "mpeg", "mp3", "mpeg-l2" -> "MP3"
        "vorbis" -> "Vorbis"
        "raw", "pcm", "wav" -> "PCM"
        // HLS names its codecs in the RFC 6381 form: "mp4a.40.2".
        else -> if (id.startsWith("mp4a.40")) "AAC" else id.uppercase(Locale.US).take(12)
    }
