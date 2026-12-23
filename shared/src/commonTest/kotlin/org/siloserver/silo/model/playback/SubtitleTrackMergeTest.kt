// shared/src/commonTest/kotlin/org/siloserver/silo/model/playback/SubtitleTrackMergeTest.kt
package org.siloserver.silo.model.playback

import org.siloserver.silo.model.subtitles.DownloadedSubtitle
import kotlin.test.Test
import kotlin.test.assertEquals

class SubtitleTrackMergeTest {

    private fun track(
        index: Int,
        source: String?,
        url: String = "/stream/sess-1/subtitles/$index.srt",
        label: String? = "Track $index",
    ) = PlayerSubtitleInfo(
        index = index,
        language = "en",
        codec = "subrip",
        label = label,
        source = source,
        forced = null,
        url = url,
    )

    private fun downloaded(
        id: Int,
        language: String = "en",
        format: String = "srt",
        releaseName: String = "Release.$id",
        provider: String = "opensubtitles",
    ) = DownloadedSubtitle(
        id = id,
        mediaFileId = 1048,
        provider = provider,
        language = language,
        format = format,
        releaseName = releaseName,
    )

    @Test
    fun `re-merge replaces previously merged downloaded tracks instead of duplicating`() {
        val firstMerge = mergeDownloadedSubtitles(
            existing = listOf(track(0, source = "embedded")),
            downloaded = listOf(downloaded(id = 312)),
            sessionId = "sess-1",
        )
        assertEquals(2, firstMerge.size)

        val secondMerge = mergeDownloadedSubtitles(
            existing = firstMerge,
            downloaded = listOf(downloaded(id = 312), downloaded(id = 313)),
            sessionId = "sess-1",
        )

        assertEquals(3, secondMerge.size)  // 1 embedded + 2 downloaded, no duplicate of 312
        assertEquals(listOf("embedded", "downloaded", "downloaded"), secondMerge.map { it.source })
        assertEquals(listOf(0, 1, 2), secondMerge.map { it.index })
    }

    @Test
    fun `base index continues from max existing index not list size`() {
        // Server-side burn-in skipping can leave index gaps (playback.go:1484).
        val existing = listOf(track(0, source = "external"), track(3, source = "embedded"))

        val merged = mergeDownloadedSubtitles(
            existing = existing,
            downloaded = listOf(downloaded(id = 312)),
            sessionId = "sess-1",
        )

        assertEquals(4, merged.last().index)  // max(0,3)+1, not size (2)
        assertEquals("/stream/sess-1/subtitles/4.vtt", merged.last().url)
    }
}
