package org.siloserver.silo.iptv

import java.io.BufferedReader
import java.io.Reader
import java.io.StringReader

/**
 * Streaming line-by-line M3U / M3U8+ playlist parser for Live TV channels.
 *
 * Supports:
 * - `#EXTM3U` header `url-tvg` / `x-tvg-url` attributes
 * - `#EXTINF` attributes: `tvg-id`, `tvg-name`, `tvg-logo`, `group-title`, `tvg-chno`,
 *   `catchup`, `catchup-days`, `tvg-rec`
 * - `#EXTGRP:<group>`
 * - `#EXTVLCOPT:http-user-agent=...` and `#EXTVLCOPT:http-referrer=...`
 * - Filters out obvious VOD/Series paths (`/movie/`, `/series/`) to uphold the Live TV-only contract.
 */
object M3uParser {
    data class ParsedChannel(
        val number: Int,
        val name: String,
        val groupName: String,
        val streamUrl: String,
        val logoUrl: String? = null,
        val epgChannelId: String? = null,
        val hasArchive: Boolean = false,
        val archiveDays: Int = 0,
        val userAgent: String? = null,
        val referrer: String? = null,
    )

    data class ParseResult(
        val epgUrl: String?,
        val channels: List<ParsedChannel>,
    )

    private val attrRegex = Regex("""([a-zA-Z0-9_-]+)\s*=\s*"([^"]*)"""")

    fun parse(content: String): ParseResult = parse(StringReader(content))

    fun parse(reader: Reader): ParseResult {
        var headerEpgUrl: String? = null
        val channels = mutableListOf<ParsedChannel>()

        var pendingName: String? = null
        var pendingAttrs: Map<String, String> = emptyMap()
        var pendingExtGrp: String? = null
        var pendingUserAgent: String? = null
        var pendingReferrer: String? = null
        var nextAutoNumber = 1

        BufferedReader(reader).use { br ->
            while (true) {
                val rawLine = br.readLine() ?: break
                val line = rawLine.trim().removePrefix("\uFEFF")
                if (line.isEmpty()) continue

                when {
                    line.startsWith("#EXTM3U", ignoreCase = true) -> {
                        val attrs = parseAttributes(line)
                        val rawTvg = attrs["url-tvg"] ?: attrs["x-tvg-url"]
                        if (!rawTvg.isNullOrBlank()) {
                            headerEpgUrl = rawTvg.split(',').firstOrNull()?.trim()?.takeIf { it.isNotEmpty() }
                        }
                    }

                    line.startsWith("#EXTINF:", ignoreCase = true) -> {
                        val commaIdx = findDisplayNameComma(line)
                        val metaPart = if (commaIdx >= 0) line.substring(0, commaIdx) else line
                        val titlePart = if (commaIdx >= 0) line.substring(commaIdx + 1).trim() else ""
                        pendingAttrs = parseAttributes(metaPart)
                        pendingName = titlePart.ifEmpty { pendingAttrs["tvg-name"].orEmpty().trim() }
                        pendingExtGrp = null
                        pendingUserAgent = null
                        pendingReferrer = null
                    }

                    line.startsWith("#EXTGRP:", ignoreCase = true) -> {
                        pendingExtGrp = line.substringAfter(':').trim().takeIf { it.isNotEmpty() }
                    }

                    line.startsWith("#EXTVLCOPT:", ignoreCase = true) -> {
                        val opt = line.substringAfter(':').trim()
                        val eqIdx = opt.indexOf('=')
                        if (eqIdx > 0) {
                            val key = opt.substring(0, eqIdx).trim().lowercase()
                            val value = opt.substring(eqIdx + 1).trim()
                            when (key) {
                                "http-user-agent" -> if (value.isNotEmpty()) pendingUserAgent = value
                                "http-referrer", "http-referer" -> if (value.isNotEmpty()) pendingReferrer = value
                            }
                        }
                    }

                    line.startsWith("#") -> {
                        // Ignore other comments/directives
                    }

                    else -> {
                        val url = line
                        if (isValidLiveStreamUrl(url)) {
                            val name = pendingName?.takeIf { it.isNotBlank() } ?: "Channel $nextAutoNumber"
                            val group = (pendingAttrs["group-title"]?.trim()?.takeIf { it.isNotEmpty() }
                                ?: pendingExtGrp
                                ?: "Uncategorised")
                            val explicitNum = pendingAttrs["tvg-chno"]?.trim()?.toIntOrNull()
                            val num = explicitNum ?: nextAutoNumber
                            nextAutoNumber = maxOf(nextAutoNumber + 1, num + 1)

                            val catchupDays = pendingAttrs["catchup-days"]?.toIntOrNull()
                                ?: pendingAttrs["tvg-rec"]?.toIntOrNull()
                                ?: 0
                            val hasCatchup = catchupDays > 0 || !pendingAttrs["catchup"].isNullOrBlank()

                            channels.add(
                                ParsedChannel(
                                    number = num,
                                    name = name,
                                    groupName = group,
                                    streamUrl = url,
                                    logoUrl = pendingAttrs["tvg-logo"]?.trim()?.takeIf { it.isNotEmpty() },
                                    epgChannelId = pendingAttrs["tvg-id"]?.trim()?.takeIf { it.isNotEmpty() },
                                    hasArchive = hasCatchup,
                                    archiveDays = catchupDays.coerceAtLeast(0),
                                    userAgent = pendingUserAgent,
                                    referrer = pendingReferrer,
                                ),
                            )
                        }
                        pendingName = null
                        pendingAttrs = emptyMap()
                        pendingExtGrp = null
                        pendingUserAgent = null
                        pendingReferrer = null
                    }
                }
            }
        }

        return ParseResult(epgUrl = headerEpgUrl, channels = channels)
    }

    private fun parseAttributes(line: String): Map<String, String> {
        val map = LinkedHashMap<String, String>()
        for (match in attrRegex.findAll(line)) {
            map[match.groupValues[1].lowercase()] = match.groupValues[2]
        }
        return map
    }

    /** Finds the first comma outside double-quoted attribute values. */
    private fun findDisplayNameComma(line: String): Int {
        var inQuotes = false
        for (i in line.indices) {
            when (line[i]) {
                '"' -> inQuotes = !inQuotes
                ',' -> if (!inQuotes) return i
            }
        }
        return -1
    }

    private fun isValidLiveStreamUrl(url: String): Boolean {
        val lower = url.lowercase()
        if (!lower.startsWith("http://") && !lower.startsWith("https://")) return false
        // Uphold the Live TV-only contract: never ingest Xtream VOD/Series URLs from mixed M3U lists.
        if (lower.contains("/movie/") || lower.contains("/series/")) return false
        return true
    }
}
