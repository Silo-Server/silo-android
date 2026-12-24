package org.siloserver.silo.common.player.subtitle

import android.net.Uri
import android.os.SystemClock
import android.util.Log
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSourceInputStream
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import java.io.InterruptedIOException
import java.util.concurrent.ExecutionException
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/**
 * Gives libass the fonts attached to a video when the server sends its ASS
 * subtitle as a separate file. A script read straight from the MKV gets them
 * from the container instead.
 *
 * The fonts go in before the script is parsed. libass keeps the fallback font
 * it picked for a style it has drawn, and the wrapper has no call to make it
 * choose again. Both are fetched at once and the video plays meanwhile, so the
 * script waits only a short time for them.
 *
 * [dataSourceFactory] is the one the script itself is fetched with: a font
 * bundle is media (Silo rule 4), so it takes the same credentials and, on a
 * Direct-only device, the same routes. [fontReceiver] takes the fonts of the
 * video that is playing when it is called, and returns false once that changes.
 */
@UnstableApi
internal class SubtitleFontBundleLoader(
    private val dataSourceFactory: DataSource.Factory,
    private val timeoutMs: Long = FONT_TIMEOUT_MS,
    private val fontReceiver: () -> (name: String, data: ByteArray) -> Boolean,
) {
    private val waits = MutableStateFlow(0)

    /** Whether a script is being held back for its fonts. */
    val loading: Flow<Boolean> = waits.map { it > 0 }.distinctUntilChanged()

    /**
     * [scripts], loading the fonts at [bundle] beside the first one read. The
     * factory belongs to one mounted sidecar, and all its reads share that
     * load: the player reads the script again after a seek, and when it picks
     * the track. Without its fonts a script still draws, in fallback ones.
     */
    fun withFonts(scripts: DataSource.Factory, bundle: Uri): DataSource.Factory {
        val fonts = FontLoad(bundle)
        return DataSource.Factory { ScriptDataSource(scripts.createDataSource(), fonts) }
    }

    /** Holds back the end of [script] until [fonts] are in or have taken too long. */
    private inner class ScriptDataSource(
        private val script: DataSource,
        private val fonts: FontLoad,
    ) : DataSource {
        private var waiting = false
        private var remaining = C.LENGTH_UNSET.toLong()

        override fun open(dataSpec: DataSpec): Long {
            setWaiting(fonts.start())
            remaining = script.open(dataSpec)
            return remaining
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            val count = script.read(buffer, offset, length)
            if (count > 0 && remaining != C.LENGTH_UNSET.toLong()) remaining -= count
            // The parser starts at the last byte when it knows the length.
            if (waiting && (count == C.RESULT_END_OF_INPUT || remaining == 0L)) {
                fonts.await()
                setWaiting(false)
            }
            return count
        }

        override fun close() {
            setWaiting(false)
            script.close()
        }

        private fun setWaiting(now: Boolean) {
            if (waiting == now) return
            waiting = now
            waits.update { if (now) it + 1 else it - 1 }
        }

        override fun addTransferListener(transferListener: TransferListener) = script.addTransferListener(transferListener)
        override fun getUri(): Uri? = script.uri
        override fun getResponseHeaders(): Map<String, List<String>> = script.responseHeaders
    }

    /** The load of [bundle], on its own thread and for the video playing when it starts. */
    private inner class FontLoad(private val bundle: Uri) {
        private var task: FutureTask<Int>? = null

        /** One limit for the load, so a seek or a second read doesn't start the wait over. */
        private var deadline = 0L

        /** The fonts are in, or were given up on. */
        @Volatile
        private var settled = false

        /** Starts the load unless an earlier read did. False when there is nothing to wait for. */
        @Synchronized
        fun start(): Boolean {
            if (task == null) {
                deadline = SystemClock.elapsedRealtime() + timeoutMs
                val addFont = fontReceiver()
                task = FutureTask { fetch(addFont) }.also { Thread(it, "SubtitleFonts").start() }
            }
            return !settled
        }

        fun await() {
            val (task, deadline) = synchronized(this) { (task ?: return) to deadline }
            try {
                val count = task.get((deadline - SystemClock.elapsedRealtime()).coerceAtLeast(0), TimeUnit.MILLISECONDS)
                Log.i(TAG, "attached subtitle fonts loaded count=$count")
            } catch (_: InterruptedException) {
                // The player cancelled this read. The next one waits for the same load.
                throw InterruptedIOException("Subtitle read cancelled")
            } catch (error: ExecutionException) {
                Log.w(TAG, "attached subtitle fonts failed: ${error.cause?.javaClass?.simpleName}")
            } catch (_: TimeoutException) {
                Log.w(TAG, "attached subtitle fonts timed out")
            }
            settled = true
            task.cancel(true)
        }

        private fun fetch(addFont: (name: String, data: ByteArray) -> Boolean): Int {
            var count = 0
            // Media3 asks for no compression by default, and fonts as text shrink by almost half.
            val spec = DataSpec.Builder().setUri(bundle).setFlags(DataSpec.FLAG_ALLOW_GZIP).build()
            DataSourceInputStream(dataSourceFactory.createDataSource(), spec).use { input ->
                SubtitleFontBundleReader(input).read { name, data ->
                    // Ends the download too: nobody needs the rest.
                    if (settled || !addFont(name, data)) throw InterruptedIOException("Subtitle fonts no longer wanted")
                    count++
                }
            }
            return count
        }
    }

    private companion object {
        const val TAG = "SubtitleFonts"

        /**
         * From the start of both loads. Lines spoken meanwhile are lost, but a
         * bundle of 16 MB can take a busy device 7 seconds.
         */
        const val FONT_TIMEOUT_MS = 10_000L
    }
}
