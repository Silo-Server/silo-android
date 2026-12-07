package org.siloserver.silo.common.plus

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Bundle
import android.os.SystemClock
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import androidx.compose.ui.graphics.toArgb
import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.isSuccess
import java.text.DateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import org.koin.java.KoinJavaComponent
import org.siloserver.silo.common.player.probe.BandwidthProbeScheduler
import org.siloserver.silo.common.player.probe.ProbeOutcome

/**
 * Silo+ Speed test (phone and TV): measures the link between this device and
 * the Silo server it's signed in to.
 *
 * - Ping and jitter: timed requests to `GET /api/v2/system/info`.
 * - Download: Silo's own accurate connection speed test
 *   ([BandwidthProbeScheduler.runNow], up to 10 seconds). Its result is also
 *   reported to the server, so Auto quality uses it straight away.
 *
 * Shows what the speed can play, and keeps the last results on this device.
 * Silo has no upload test endpoint, so upload isn't measured.
 */
class SpeedTestActivity : Activity() {
    private val scope = MainScope()
    private val p get() = SiloPlusThemes.p
    private val isTv by lazy { packageManager.hasSystemFeature("android.software.leanback") }
    private val client: HttpClient by lazy { KoinJavaComponent.get<HttpClient>(HttpClient::class.java) }
    private val probe: BandwidthProbeScheduler by lazy { KoinJavaComponent.get<BandwidthProbeScheduler>(BandwidthProbeScheduler::class.java) }

    private lateinit var speedView: TextView
    private lateinit var unitView: TextView
    private lateinit var pingView: TextView
    private lateinit var jitterView: TextView
    private lateinit var networkView: TextView
    private lateinit var status: TextView
    private lateinit var spinner: ProgressBar
    private lateinit var startButton: TextView
    private lateinit var verdicts: LinearLayout
    private lateinit var history: LinearLayout
    private var running = false

    private fun dp(v: Int) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()

    private fun text(size: Float, bold: Boolean = false, muted: Boolean = false) = TextView(this).apply {
        setTextSize(TypedValue.COMPLEX_UNIT_SP, size)
        setTextColor(if (muted) p.secondaryText.toArgb() else p.text.toArgb())
        typeface = SiloPlusThemes.typeface(this@SpeedTestActivity, bold) ?: if (bold) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
    }

    private fun rounded(fill: Int, stroke: Int, radius: Int) = GradientDrawable().apply {
        setColor(fill)
        cornerRadius = dp(radius).toFloat()
        setStroke(dp(1), stroke)
    }

    @SuppressLint("SetTextI18n")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        SiloPlusThemes.ensureLoaded(this)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            if (isTv) {
                val inset = SiloPlusThemes.insetFraction
                val dm = resources.displayMetrics
                val side = (dm.widthPixels * inset).toInt() + dp(64)
                setPadding(side, (dm.heightPixels * inset).toInt() + dp(28), side, dp(28))
            } else {
                setPadding(dp(18), dp(18), dp(18), dp(24))
            }
        }
        setContentView(ScrollView(this).apply {
            setBackgroundColor(p.page.toArgb())
            fitsSystemWindows = true
            addView(col)
        })
        fun add(v: View, top: Int = 12) = col.addView(
            v,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(top) },
        )

        add(text(if (isTv) 30f else 24f, bold = true).apply { text = "Speed test" }, 0)
        add(text(15f, muted = true).apply {
            text = "Tests the connection between this ${if (isTv) "TV" else "phone"} and your Silo server, " +
                "and shows what it can play smoothly."
        }, 6)
        networkView = text(14f, muted = true)
        add(networkView, 6)

        // Result card: big download number, then ping and jitter.
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(20), dp(22), dp(20), dp(20))
            background = rounded(p.surfaceElevated.toArgb(), p.border.toArgb(), 18)
        }
        card.addView(text(14f, muted = true).apply { text = "DOWNLOAD"; letterSpacing = 0.15f })
        speedView = text(if (isTv) 72f else 60f, bold = true).apply {
            text = "—"
            setTextColor(p.primary.toArgb())
        }
        card.addView(speedView)
        unitView = text(15f, muted = true).apply { text = "Mbps" }
        card.addView(unitView)
        val stats = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        fun stat(label: String): TextView {
            val box = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                setPadding(dp(22), dp(14), dp(22), 0)
            }
            box.addView(text(13f, muted = true).apply { text = label; letterSpacing = 0.12f })
            val value = text(22f, bold = true).apply { text = "—" }
            box.addView(value)
            stats.addView(box)
            return value
        }
        pingView = stat("PING")
        jitterView = stat("JITTER")
        card.addView(stats)
        add(card, 18)

        spinner = ProgressBar(this).apply { visibility = View.GONE }
        status = text(15f, muted = true).apply { gravity = Gravity.CENTER }
        startButton = text(18f, bold = true).apply {
            text = "Start test"
            gravity = Gravity.CENTER
            setTextColor(p.onPrimary.toArgb())
            setPadding(dp(20), dp(14), dp(20), dp(14))
            background = rounded(p.primary.toArgb(), p.primary.toArgb(), 26)
            isClickable = true
            isFocusable = true
            setOnFocusChangeListener { v, focused ->
                v.scaleX = if (focused) 1.04f else 1f
                v.scaleY = if (focused) 1.04f else 1f
                (v.background as? GradientDrawable)?.setStroke(dp(if (focused) 3 else 1), if (focused) p.text.toArgb() else p.primary.toArgb())
            }
            setOnClickListener { runTest() }
        }
        add(startButton, 18)
        add(spinner, 10)
        add(status, 6)

        add(text(17f, bold = true).apply { text = "What this connection can play" }, 22)
        verdicts = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        add(verdicts, 6)
        showVerdicts(null)

        add(text(17f, bold = true).apply { text = "Recent results" }, 22)
        history = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        add(history, 6)
        showHistory()

        add(text(13f, muted = true).apply {
            text = "The download result also goes to your Silo server, so Auto quality picks a matching quality " +
                "straight away. Stop any playback first. Upload isn't measured: Silo only streams to you."
        }, 22)

        networkView.text = "Network: ${networkName()}"
        startButton.requestFocus()
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    @SuppressLint("SetTextI18n")
    private fun runTest() {
        if (running) return
        running = true
        startButton.alpha = 0.5f
        spinner.visibility = View.VISIBLE
        speedView.text = "—"
        unitView.text = "Mbps"
        pingView.text = "—"
        jitterView.text = "—"
        networkView.text = "Network: ${networkName()}"
        status.setTextColor(p.secondaryText.toArgb())
        status.text = "Checking ping…"
        scope.launch {
            try {
                val ping = measurePing()
                if (ping == null) {
                    finish("Couldn't reach your Silo server. Check you're signed in and the server is online.", error = true)
                    return@launch
                }
                pingView.text = "${ping.first} ms"
                jitterView.text = "${ping.second} ms"
                status.text = "Testing download… (up to 10 seconds)"

                val outcome = try {
                    probe.runNow()
                } catch (c: CancellationException) {
                    throw c
                } catch (e: Exception) {
                    ProbeOutcome.NetworkError(e)
                }
                when (outcome) {
                    is ProbeOutcome.Measured -> {
                        val e = outcome.estimate
                        val mbps = e.kbps / 1000.0
                        speedView.text = formatMbps(mbps)
                        unitView.text = if (e.lowerBound) "Mbps or faster" else "Mbps"
                        showVerdicts(mbps)
                        save(mbps, e.lowerBound, ping.first)
                        showHistory()
                        finish(
                            if (outcome.saved) "Done. Auto quality now uses this result."
                            else "Done. (Your server didn't save it, so Auto quality keeps its last reading.)",
                        )
                    }
                    is ProbeOutcome.RateLimited ->
                        finish("Your server limits how often speed tests run. Try again in ${outcome.retryAfterSeconds} seconds.", error = true)
                    ProbeOutcome.PlaybackActive -> finish("Something is playing. Stop playback and try again.", error = true)
                    ProbeOutcome.Metered -> finish("You're on mobile data or a metered network, so Silo skips speed tests to save your data.", error = true)
                    ProbeOutcome.Offline -> finish("This device isn't connected to a network.", error = true)
                    ProbeOutcome.NotSupported -> finish("Your Silo server doesn't offer speed tests. Updating Silo on the server adds it.", error = true)
                    ProbeOutcome.Unavailable -> finish("Your server refused the speed test (no media path can serve it).", error = true)
                    ProbeOutcome.TooLittleData -> finish("Too little data arrived to measure. The connection may be very slow; try again.", error = true)
                    ProbeOutcome.Interrupted -> finish("The network or server changed during the test. Try again.", error = true)
                    is ProbeOutcome.NetworkError -> finish("The test couldn't finish: ${outcome.cause?.message ?: "network error"}.", error = true)
                    ProbeOutcome.NotTested -> finish("The test didn't run. Try again.", error = true)
                }
            } catch (c: CancellationException) {
                throw c
            } catch (e: Exception) {
                finish("The test couldn't finish: ${e.message ?: "unknown error"}.", error = true)
            }
        }
    }

    private fun finish(message: String, error: Boolean = false) {
        running = false
        startButton.alpha = 1f
        startButton.text = "Test again"
        spinner.visibility = View.GONE
        status.setTextColor(if (error) p.text.toArgb() else p.secondaryText.toArgb())
        status.text = message
        startButton.requestFocus()
    }

    /**
     * Median and jitter of [PING_SAMPLES] small requests, in ms, after one
     * warm-up request that opens the connection. Null when the server can't be reached.
     */
    private suspend fun measurePing(): Pair<Int, Int>? = withContext(Dispatchers.IO) {
        val ok = runCatching { client.get(PING_PATH).also { it.bodyAsText() }.status.isSuccess() }.getOrDefault(false)
        if (!ok) return@withContext null
        val times = mutableListOf<Long>()
        repeat(PING_SAMPLES) {
            val start = SystemClock.elapsedRealtime()
            val good = runCatching { client.get(PING_PATH).also { it.bodyAsText() }.status.isSuccess() }.getOrDefault(false)
            if (good) times += SystemClock.elapsedRealtime() - start
        }
        if (times.isEmpty()) return@withContext null
        val sorted = times.sorted()
        val median = sorted[sorted.size / 2]
        val jitter = if (times.size < 2) 0L else times.zipWithNext { a, b -> abs(a - b) }.average().toLong()
        median.toInt() to jitter.toInt()
    }

    @SuppressLint("SetTextI18n")
    private fun showVerdicts(mbps: Double?) {
        verdicts.removeAllViews()
        for (tier in TIERS) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(14), dp(10), dp(14), dp(10))
                background = rounded(p.surfaceElevated.toArgb(), p.border.toArgb(), 12)
            }
            val ok = mbps?.let { it >= tier.mbps }
            row.addView(text(18f, bold = true).apply {
                text = when (ok) { true -> "✓"; false -> "✗"; null -> "•" }
                setTextColor(
                    when (ok) {
                        true -> GOOD
                        false -> BAD
                        null -> p.secondaryText.toArgb()
                    },
                )
                setPadding(0, 0, dp(12), 0)
            })
            val labels = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            labels.addView(text(16f, bold = true).apply { text = tier.name })
            labels.addView(text(13f, muted = true).apply { text = "Needs about ${tier.mbps} Mbps · ${tier.note}" })
            row.addView(labels, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            verdicts.addView(
                row,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(6) },
            )
        }
    }

    @SuppressLint("SetTextI18n")
    private fun showHistory() {
        history.removeAllViews()
        val items = load()
        if (items.length() == 0) {
            history.addView(text(14f, muted = true).apply { text = "No tests yet on this device." })
            return
        }
        val fmt = DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT)
        for (i in 0 until items.length()) {
            val o = items.getJSONObject(i)
            val speed = formatMbps(o.optDouble("mbps")) + (if (o.optBoolean("lowerBound")) "+" else "") + " Mbps"
            val ping = o.optInt("ping", -1).takeIf { it >= 0 }?.let { " · $it ms ping" } ?: ""
            val net = o.optString("network").takeIf { it.isNotBlank() }?.let { " · $it" } ?: ""
            history.addView(text(14f).apply {
                text = "${fmt.format(Date(o.optLong("at")))}  —  $speed$ping$net"
                setPadding(0, dp(4), 0, dp(4))
            })
        }
    }

    private fun prefs() = getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun load(): JSONArray = runCatching { JSONArray(prefs().getString(KEY_HISTORY, "[]")) }.getOrDefault(JSONArray())

    private fun save(mbps: Double, lowerBound: Boolean, ping: Int) {
        val old = load()
        val out = JSONArray().put(
            JSONObject()
                .put("at", System.currentTimeMillis())
                .put("mbps", mbps)
                .put("lowerBound", lowerBound)
                .put("ping", ping)
                .put("network", networkName()),
        )
        for (i in 0 until minOf(old.length(), MAX_HISTORY - 1)) out.put(old.get(i))
        prefs().edit().putString(KEY_HISTORY, out.toString()).apply()
    }

    private fun networkName(): String {
        val cm = getSystemService(ConnectivityManager::class.java) ?: return "unknown"
        val caps = cm.getNetworkCapabilities(cm.activeNetwork) ?: return "not connected"
        return when {
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "Ethernet"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "Wi-Fi"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "Mobile data"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) -> "VPN"
            else -> "Other"
        }
    }

    private class Tier(val name: String, val mbps: Int, val note: String)

    companion object {
        private const val PING_PATH = "/api/v2/system/info"
        private const val PING_SAMPLES = 6
        private const val PREFS = "silo_plus_speed_test"
        private const val KEY_HISTORY = "history"
        private const val MAX_HISTORY = 10
        private const val GOOD = 0xFF3DDC84.toInt()
        private const val BAD = 0xFFFF5A5F.toInt()

        /** Rough bitrates with headroom, highest first. */
        private val TIERS = listOf(
            Tier("4K remux / Blu-ray quality", 100, "untouched 4K HDR files"),
            Tier("1080p remux", 45, "untouched 1080p Blu-ray files"),
            Tier("4K", 40, "typical 4K HDR encodes"),
            Tier("1080p", 12, "typical HD films and shows"),
            Tier("720p", 6, "lower HD"),
            Tier("SD", 3, "standard definition and most live TV"),
        )

        private fun formatMbps(mbps: Double): String =
            if (mbps >= 100) String.format(Locale.getDefault(), "%.0f", mbps) else String.format(Locale.getDefault(), "%.1f", mbps)

        fun start(context: Context) = context.startActivity(Intent(context, SpeedTestActivity::class.java).apply {
            if (context !is Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        })
    }
}
