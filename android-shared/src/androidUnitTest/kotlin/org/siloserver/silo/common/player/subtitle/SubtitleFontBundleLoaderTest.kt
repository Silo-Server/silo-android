package org.siloserver.silo.common.player.subtitle

import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.ByteArrayDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.util.Base64
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * libass keeps the fallback font it picks for a style, so a sidecar script must
 * not be parsed before the fonts it uses, and must still be parsed without them.
 */
@OptIn(UnstableApi::class)
@RunWith(RobolectricTestRunner::class)
class SubtitleFontBundleLoaderTest {
    private val events = Collections.synchronizedList(ArrayList<String>())
    private val fonts = Collections.synchronizedMap(LinkedHashMap<String, ByteArray>())

    private val scriptRequested = CountDownLatch(1)
    private val script = DataSource.Factory {
        ByteArrayDataSource { scriptRequested.countDown(); "[Script Info]".toByteArray() }
    }

    private fun loader(timeoutMs: Long = 10_000L, bundle: () -> ByteArray) = SubtitleFontBundleLoader(
        dataSourceFactory = {
            val source = ByteArrayDataSource { bundle() }
            object : DataSource by source {
                // A network read can end inside a group of four base64 characters.
                override fun read(buffer: ByteArray, offset: Int, length: Int) =
                    source.read(buffer, offset, minOf(length, 3))
            }
        },
        timeoutMs = timeoutMs,
    )

    private fun SubtitleFontBundleLoader.withFonts() =
        withFonts(script, Uri.parse("https://silo.example/1/fonts")) { name, data ->
            events += name
            fonts[name] = data
            true
        }

    /** Reads as Media3's subtitle extractor does: to the end it was told, or else until nothing is left. */
    private fun DataSource.Factory.readScript(knownLength: Boolean = true) = createDataSource().run {
        val length = open(DataSpec(Uri.parse("https://silo.example/1.ass")))
        val buffer = ByteArray(5)
        var count = 0L
        while (!knownLength || count < length) {
            val read = read(buffer, 0, buffer.size)
            if (read == C.RESULT_END_OF_INPUT) break
            count += read
        }
        events += "script"
        close()
    }

    private fun json(vararg entries: String) = """{"items":[${entries.joinToString()}],"next_cursor":null}""".toByteArray()

    private fun base64(data: ByteArray) = Base64.getEncoder().encodeToString(data)

    @Test
    fun fontsAreAddedOnceAndBeforeTheScriptIsParsed() {
        // Larger than one decoding chunk, and not a whole number of base64 groups.
        val signs = Random(1).nextBytes(600_001)
        val dialogue = Random(2).nextBytes(20)
        val scripts = loader {
            json(
                """{"name":"Signs \"Bold\" \u00e9.ttf","data":"${base64(signs)}"}""",
                """{"index":4,"tags":{"a":["]",1]},"data":"${base64(dialogue)}","name":"dialogue.otf"}""",
            )
        }.withFonts()

        // The player closes a script it is still reading when it picks the track.
        scripts.createDataSource().run { open(DataSpec(Uri.parse("https://silo.example/1.ass"))); close() }
        scripts.readScript()
        scripts.readScript()

        assertEquals(listOf("Signs \"Bold\" é.ttf", "dialogue.otf", "script", "script"), events)
        assertContentEquals(signs, fonts["Signs \"Bold\" é.ttf"])
        assertContentEquals(dialogue, fonts["dialogue.otf"])
    }

    @Test
    fun aSlowBundleNeitherDelaysTheScriptsRequestNorHoldsItBackForLong() {
        for (knownLength in listOf(true, false)) {
            events.clear()
            val fontsArrive = CountDownLatch(1)
            val requestedDuringTheWait = AtomicBoolean()
            val scripts = loader(timeoutMs = 300L) {
                requestedDuringTheWait.set(scriptRequested.await(10, TimeUnit.SECONDS))
                while (runCatching { fontsArrive.await() }.isFailure) Unit
                json("""{"name":"late.ttf","data":"${base64(ByteArray(9))}"}""")
            }.withFonts()

            scripts.readScript(knownLength)
            val fontThreads = Thread.getAllStackTraces().keys.filter { it.name == "SubtitleFonts" }
            fontsArrive.countDown()
            fontThreads.forEach { it.join() }

            assertTrue(requestedDuringTheWait.get())
            assertEquals(listOf("script"), events)
        }
    }
}
