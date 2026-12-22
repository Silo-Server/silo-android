package org.siloserver.silo.common.player

import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import java.io.ByteArrayOutputStream
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertTrue
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@OptIn(UnstableApi::class)
@RunWith(RobolectricTestRunner::class)
class DirectPlaySmallReadsTest {
    private val film = Random(1139).nextBytes(400_000)
    private var transportReads = 0

    private fun source(): DataSource = SiloMediaLoadErrorHandlingPolicy({ true }, { 0L })
        .trackDirectPlayReads { FilmSource() }.createDataSource()

    /** Media3 reads a Matroska index in fields of one to eight bytes (#1139). */
    @Test
    fun anIndexReadFieldByFieldReachesTheTransportInBlocks() {
        val source = source()
        source.open(DataSpec(Uri.parse("https://media.example/film.mkv")))
        assertContentEquals(film, source.readAll { 1 + it % 8 })
        assertTrue(transportReads <= film.size / SEGMENT + 2, "$transportReads transport reads")
    }

    @Test
    fun mixedReadSizesAndASeekKeepEveryByteInPlace() {
        val source = source()
        // Index fields, then sample data past any buffer, then fields again.
        val sizes = intArrayOf(1, 7, 100_000, 3, 65_536, 2, 8_192, 5)
        source.open(DataSpec(Uri.parse("https://media.example/film.mkv")))
        assertContentEquals(film, source.readAll { sizes[it % sizes.size] })
        source.open(DataSpec(Uri.parse("https://media.example/film.mkv")))
        source.read(ByteArray(3), 0, 3)
        source.close()
        source.open(DataSpec(Uri.parse("https://media.example/film.mkv"), 250_000, C.LENGTH_UNSET.toLong()))
        assertContentEquals(film.copyOfRange(250_000, film.size), source.readAll { sizes[it % sizes.size] })
    }

    private fun DataSource.readAll(size: (Int) -> Int): ByteArray {
        val out = ByteArrayOutputStream()
        val target = ByteArray(100_000)
        var reads = 0
        while (true) {
            val count = read(target, 0, size(reads++))
            if (count == C.RESULT_END_OF_INPUT) return out.toByteArray()
            out.write(target, 0, count)
        }
    }

    /** Hands over at most one OkHttp segment per read, as a response body does. */
    private inner class FilmSource : BaseDataSource(true) {
        private var position = 0
        private var opened: DataSpec? = null
        override fun open(dataSpec: DataSpec): Long {
            opened = dataSpec
            position = dataSpec.position.toInt()
            return (film.size - position).toLong()
        }
        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            transportReads++
            if (position == film.size) return C.RESULT_END_OF_INPUT
            val count = minOf(length, SEGMENT, film.size - position)
            film.copyInto(buffer, offset, position, position + count)
            position += count
            return count
        }
        override fun getUri(): Uri? = opened?.uri
        override fun close() { opened = null }
    }

    private companion object { const val SEGMENT = 8 * 1024 }
}
