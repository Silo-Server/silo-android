package org.siloserver.silo.iptv.epg

import android.util.Xml
import org.siloserver.silo.iptv.IptvGuideTimeline
import org.siloserver.silo.iptv.db.IptvProgramEntity
import org.xmlpull.v1.XmlPullParser
import java.io.BufferedInputStream
import java.io.InputStream
import java.io.PushbackInputStream
import java.util.zip.GZIPInputStream

/**
 * Memory-bounded streaming XMLTV parser.
 *
 * Automatically detects gzip-compressed streams via magic bytes (`0x1F 0x8B`),
 * streams XML via Android's [XmlPullParser], keeps ONLY programmes matching
 * [allowedChannelIds] inside `[windowStartMs, windowEndMs]`, and flushes in
 * batches of [batchSize] so a 200 MB XMLTV file never spikes heap usage.
 */
object XmltvStreamParser {
    data class ParseSummary(
        val parsedCount: Int,
        val keptCount: Int,
    )

    suspend fun parse(
        inputStream: InputStream,
        accountId: String,
        allowedChannelIds: Set<String>,
        windowStartMs: Long,
        windowEndMs: Long,
        timeOffsetMs: Long = 0L,
        batchSize: Int = 500,
        onBatch: suspend (List<IptvProgramEntity>) -> Unit,
    ): ParseSummary {
        val normalizedAllowed = if (allowedChannelIds.isEmpty()) {
            emptySet()
        } else {
            allowedChannelIds.mapTo(HashSet(allowedChannelIds.size * 2)) { it.lowercase() }
        }
        val canonicalLookup = allowedChannelIds.associateBy { it.lowercase() }

        val buffered = maybeGunzip(BufferedInputStream(inputStream, 32 * 1024))
        val parser = Xml.newPullParser().apply {
            setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, false)
            setInput(buffered, "UTF-8")
        }

        val batch = ArrayList<IptvProgramEntity>(batchSize)
        var parsedCount = 0
        var keptCount = 0

        var inProgramme = false
        var progChannelId: String? = null
        var progStartMs: Long? = null
        var progEndMs: Long? = null
        var progTitle: String? = null
        var progDesc: String? = null
        var progCategory: String? = null
        var currentTextTag: String? = null

        var eventType = parser.eventType
        while (eventType != XmlPullParser.END_DOCUMENT) {
            when (eventType) {
                XmlPullParser.START_TAG -> {
                    val tag = parser.name
                    if (tag.equals("programme", ignoreCase = true)) {
                        parsedCount++
                        val rawCh = parser.getAttributeValue(null, "channel")?.trim()
                        val startRaw = parser.getAttributeValue(null, "start")
                        val stopRaw = parser.getAttributeValue(null, "stop")

                        val canonicalCh = rawCh?.let {
                            if (normalizedAllowed.isEmpty()) it else canonicalLookup[it.lowercase()]
                        }
                        val start = IptvGuideTimeline.parseXmltvTimestamp(startRaw)?.plus(timeOffsetMs)
                        val end = IptvGuideTimeline.parseXmltvTimestamp(stopRaw)?.plus(timeOffsetMs)

                        if (
                            canonicalCh != null &&
                            start != null &&
                            end != null &&
                            end > start &&
                            end > windowStartMs &&
                            start < windowEndMs
                        ) {
                            inProgramme = true
                            progChannelId = canonicalCh
                            progStartMs = start
                            progEndMs = end
                            progTitle = null
                            progDesc = null
                            progCategory = null
                            currentTextTag = null
                        } else {
                            inProgramme = false
                        }
                    } else if (inProgramme) {
                        currentTextTag = when {
                            tag.equals("title", ignoreCase = true) && progTitle == null -> "title"
                            tag.equals("desc", ignoreCase = true) && progDesc == null -> "desc"
                            tag.equals("category", ignoreCase = true) && progCategory == null -> "category"
                            else -> null
                        }
                    }
                }

                XmlPullParser.TEXT -> {
                    if (inProgramme && currentTextTag != null) {
                        val text = parser.text?.trim()
                        if (!text.isNullOrEmpty()) {
                            when (currentTextTag) {
                                "title" -> progTitle = text
                                "desc" -> progDesc = text
                                "category" -> progCategory = text
                            }
                        }
                    }
                }

                XmlPullParser.END_TAG -> {
                    val tag = parser.name
                    if (inProgramme && tag.equals("programme", ignoreCase = true)) {
                        val ch = progChannelId
                        val start = progStartMs
                        val end = progEndMs
                        val title = progTitle
                        if (ch != null && start != null && end != null && !title.isNullOrBlank()) {
                            batch.add(
                                IptvProgramEntity(
                                    accountId = accountId,
                                    epgChannelId = ch,
                                    startUtcMs = start,
                                    endUtcMs = end,
                                    title = title,
                                    description = progDesc,
                                    category = progCategory,
                                    hasArchive = false,
                                ),
                            )
                            keptCount++
                            if (batch.size >= batchSize) {
                                onBatch(ArrayList(batch))
                                batch.clear()
                            }
                        }
                        inProgramme = false
                        currentTextTag = null
                    } else if (inProgramme) {
                        currentTextTag = null
                    }
                }
            }
            eventType = parser.next()
        }

        if (batch.isNotEmpty()) {
            onBatch(batch)
        }
        return ParseSummary(parsedCount = parsedCount, keptCount = keptCount)
    }

    private fun maybeGunzip(stream: InputStream): InputStream {
        val pb = PushbackInputStream(stream, 2)
        val header = ByteArray(2)
        val read = pb.read(header)
        if (read > 0) pb.unread(header, 0, read)
        val isGzip = read == 2 && header[0] == 0x1F.toByte() && header[1] == 0x8B.toByte()
        return if (isGzip) GZIPInputStream(pb, 32 * 1024) else pb
    }
}
