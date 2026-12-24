package org.siloserver.silo.common.ui.settings

import android.content.res.Resources
import androidx.annotation.RawRes
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.siloserver.silo.common.R

/**
 * Settings > Acknowledgements > Open Source Licenses: Silo's own notice and the
 * license texts of the code built into the phone and TV apps. When a component
 * changes, update `open_source_overview.txt` and THIRD_PARTY_NOTICES.md too.
 * License texts stay in English in every language.
 */
object OpenSourceLicenses {
    private class License(val title: String, @RawRes val text: Int)

    /** The AGPL's "Appropriate Legal Notices" for Silo itself. */
    private val siloNotice = """
        Silo
        ====

        Copyright (C) 2026 Silo Media L.L.C. and contributors.

        Silo is free software: you can redistribute it and/or modify it under the
        terms of the GNU Affero General Public License as published by the Free
        Software Foundation, either version 3 of the License, or (at your option)
        any later version, with the additional permission for platform libraries
        reproduced below.

        Silo is distributed in the hope that it will be useful, but WITHOUT ANY
        WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS
        FOR A PARTICULAR PURPOSE. See the GNU Affero General Public License below
        for more details.

        Source code: ${SettingsAcknowledgements.SOURCE_CODE_URL}

        The Silo name, logo, and wordmark are trademarks of Silo Media L.L.C. and
        are not licensed under the AGPL.
    """.trimIndent()

    private val licenses = listOf(
        License("GNU Affero General Public License version 3", R.raw.silo_license),
        License("Silo Platform Library Exception", R.raw.silo_platform_exception),
        License("Overview and source revisions", R.raw.open_source_overview),
        License("FFmpeg and FriBidi — LGPL 2.1", R.raw.lgpl_2_1_license),
        License("ass-media — MIT", R.raw.ass_media_license),
        License("libass — ISC", R.raw.libass_license),
        License("Fontconfig", R.raw.fontconfig_license),
        License("FreeType — FreeType License", R.raw.freetype_license),
        License("HarfBuzz", R.raw.harfbuzz_license),
        License("Expat — MIT", R.raw.expat_license),
        License("libunibreak — zlib", R.raw.libunibreak_license),
        License("libdovi — MIT", R.raw.libdovi_license),
        License("Rust crates in libdovi — MIT", R.raw.rust_license),
        License("Silo Direct — BSD 3-Clause", R.raw.silo_direct_license),
        License("Silo Direct's Go runtime and modules", R.raw.silo_direct_third_party_notices),
        License("LLVM libc++ — Apache 2.0 with LLVM Exceptions", R.raw.llvm_license),
        License("AndroidX, Kotlin and other libraries — Apache 2.0", R.raw.apache_2_0_license),
        License("Bouncy Castle — MIT", R.raw.bouncy_castle_license),
        License("Protocol Buffers — BSD 3-Clause", R.raw.protobuf_license),
        License("SLF4J — MIT", R.raw.slf4j_license),
        License("jsoup — MIT", R.raw.jsoup_license),
        License("ThumbHash — MIT", R.raw.thumbhash_license),
        License("Lucide — ISC and MIT", R.raw.lucide_license),
        License("Inter — SIL Open Font License 1.1", R.raw.inter_license),
        License("Outfit — SIL Open Font License 1.1", R.raw.outfit_license),
        License("Noto Arabic fonts — SIL Open Font License 1.1", R.raw.noto_arabic_license),
    )

    /**
     * Every text in order, in blocks of [linesPerBlock] lines at most: the
     * Go notices alone run past 3,000 lines, too long to lay out at once.
     * A line longer than [columns] counts as the lines it wraps to.
     */
    fun blocks(resources: Resources, linesPerBlock: Int, columns: Int): List<Block> {
        val texts = listOf(siloNotice) + licenses.map { license ->
            val body = resources.openRawResource(license.text).bufferedReader().use { it.readText() }.trim('\n')
            "${license.title}\n${"=".repeat(license.title.length)}\n\n$body"
        }
        return texts.flatMap { text ->
            text.lines().chunkedAsWrapped(linesPerBlock, columns).mapIndexed { index, lines ->
                Block(text = lines.joinToString("\n"), startsLicense = index == 0)
            }
        }
    }

    private fun List<String>.chunkedAsWrapped(maxLines: Int, columns: Int): List<List<String>> {
        val chunks = mutableListOf(mutableListOf<String>())
        var chunkLines = 0
        for (line in this) {
            val wrappedLines = wrappedLineCount(line, columns)
            if (chunkLines > 0 && chunkLines + wrappedLines > maxLines) {
                chunks.add(mutableListOf())
                chunkLines = 0
            }
            chunks.last().add(line)
            chunkLines += wrappedLines
        }
        return chunks
    }

    /** Text breaks at spaces, so an indent before a long link gets a line of its own. */
    private fun wrappedLineCount(line: String, columns: Int): Int {
        var count = 1
        var column = 0
        for (word in line.split(' ')) {
            if (column > 0 && column + word.length > columns) {
                count++
                column = 0
            }
            // A word longer than a whole line breaks inside.
            count += (word.length - 1).coerceAtLeast(0) / columns
            column += word.length + 1
        }
        return count
    }

    data class Block(val text: String, val startsLicense: Boolean)
}

/** [OpenSourceLicenses.blocks], read off the main thread; empty until then. */
@Composable
fun rememberOpenSourceLicenseBlocks(
    linesPerBlock: Int,
    columns: Int = Int.MAX_VALUE,
): List<OpenSourceLicenses.Block> {
    val resources = LocalContext.current.resources
    val blocks by produceState(emptyList<OpenSourceLicenses.Block>(), resources, linesPerBlock, columns) {
        value = withContext(Dispatchers.IO) { OpenSourceLicenses.blocks(resources, linesPerBlock, columns) }
    }
    return blocks
}
