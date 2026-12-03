package org.siloserver.silo.common.plus

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import androidx.compose.ui.graphics.toArgb
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * Silo+ on the TV: waits for a phone to send its settings. Shows a code to
 * type on the phone, and what arrived once it's done.
 */
class ReceiveSetupActivity : Activity() {
    private var receiver: SiloPlusTransfer.Receiver? = null
    private var view: ReceiveView? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        view = ReceiveView(this).also { it.show { r -> receiver = r } }
    }

    override fun onDestroy() {
        receiver?.stop()
        view?.close()
        super.onDestroy()
    }

    companion object {
        fun start(context: Context) = context.startActivity(Intent(context, ReceiveSetupActivity::class.java).apply {
            if (context !is Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        })
    }
}

/** Builds the TV screen inside [a]. */
@SuppressLint("SetTextI18n")
private class ReceiveView(private val a: Activity) {
    private val p get() = SiloPlusThemes.p
    private val scope = MainScope()
    private fun dp(v: Int) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), a.resources.displayMetrics).toInt()
    private val isTv = a.packageManager.hasSystemFeature("android.software.leanback")

    private fun text(size: Float, bold: Boolean = false, muted: Boolean = false) = TextView(a).apply {
        setTextSize(TypedValue.COMPLEX_UNIT_SP, size)
        setTextColor(if (muted) p.secondaryText.toArgb() else p.text.toArgb())
        typeface = SiloPlusThemes.typeface(a, bold) ?: if (bold) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
    }

    fun close() = scope.cancel()

    fun show(onReceiver: (SiloPlusTransfer.Receiver) -> Unit) {
        SiloPlusThemes.ensureLoaded(a)
        a.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val col = LinearLayout(a).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            val inset = if (isTv) SiloPlusThemes.insetFraction else 0f
            val dm = a.resources.displayMetrics
            setPadding((dm.widthPixels * inset).toInt() + dp(48), (dm.heightPixels * inset).toInt() + dp(28), (dm.widthPixels * inset).toInt() + dp(48), dp(24))
        }
        a.setContentView(ScrollView(a).apply {
            setBackgroundColor(p.page.toArgb())
            addView(col)
        })
        fun add(v: View, top: Int = 12) = col.addView(v, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(top) })
        add(text(30f, bold = true).apply { text = "Set up from your phone" }, 0)
        add(text(16f, muted = true).apply {
            gravity = Gravity.CENTER
            text = "On your phone, open Silo+ → profile menu → Set up a TV.\nPick this TV and type the code below. Both need to be on the same Wi-Fi."
        })
        val codeView = text(64f, bold = true).apply {
            letterSpacing = 0.3f
            setTextColor(p.primary.toArgb())
        }
        add(codeView, 24)
        val where = text(15f, muted = true)
        add(where, 6)
        val status = text(17f).apply { gravity = Gravity.CENTER; text = "Waiting for your phone…" }
        add(status, 24)
        val spinner = ProgressBar(a)
        add(spinner, 12)
        val done = TextView(a)

        val tvName = "Silo+ TV · " + (Build.MODEL ?: "Android TV")
        val receiver = SiloPlusTransfer.Receiver(
            a, tvName,
            onDone = { summary ->
                a.runOnUiThread {
                    spinner.visibility = View.GONE
                    codeView.visibility = View.GONE
                    status.setTextColor(p.text.toArgb())
                    status.text = "All set. Copied from your phone:\n\n" + summary.lines.joinToString("\n") { "✓  $it" }
                    done.text = "  Done  "
                    done.visibility = View.VISIBLE
                    done.requestFocus()
                }
            },
            onWrongCode = { a.runOnUiThread { status.text = "That code didn't match. Check it on the phone and send again." } },
            onNewCode = { c -> a.runOnUiThread { codeView.text = c } },
        )
        val address = receiver.start()
        if (address == null) {
            codeView.text = "—"
            spinner.visibility = View.GONE
            status.text = "This TV isn't on a network. Connect it to your Wi-Fi and open this again."
        } else {
            codeView.text = receiver.code
            where.text = "$tvName  ·  $address"
        }
        onReceiver(receiver)
        done.apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            setTextColor(p.onPrimary.toArgb())
            typeface = Typeface.DEFAULT_BOLD
            isFocusable = true
            isClickable = true
            visibility = View.GONE
            setPadding(dp(24), dp(12), dp(24), dp(12))
            background = GradientDrawable().apply { setColor(p.primary.toArgb()); cornerRadius = dp(24).toFloat() }
            setOnClickListener { a.finish() }
        }
        add(done, 20)
    }
}

/**
 * Silo+ on the phone: sends this phone's Silo+ settings to a TV waiting in
 * Set up from phone.
 */
class SetupTvActivity : Activity() {
    private val scope = MainScope()
    private var stopDiscovery: (() -> Unit)? = null
    private val p get() = SiloPlusThemes.p

    private fun dp(v: Int) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()

    private fun text(size: Float, bold: Boolean = false, muted: Boolean = false) = TextView(this).apply {
        setTextSize(TypedValue.COMPLEX_UNIT_SP, size)
        setTextColor(if (muted) p.secondaryText.toArgb() else p.text.toArgb())
        typeface = SiloPlusThemes.typeface(this@SetupTvActivity, bold) ?: if (bold) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
    }

    private fun rounded(fill: Int, stroke: Int, radius: Int, width: Int = 1) = GradientDrawable().apply {
        setColor(fill)
        cornerRadius = dp(radius).toFloat()
        setStroke(dp(width), stroke)
    }

    private fun withAlpha(c: Int, a: Int) = (c and 0x00FFFFFF) or (a shl 24)

    private fun field(hint: String, kind: Int) = EditText(this).apply {
        this.hint = hint
        inputType = kind
        setSingleLine(true)
        setTextColor(p.text.toArgb())
        setHintTextColor(p.secondaryText.toArgb())
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
        setPadding(dp(14), dp(12), dp(14), dp(12))
        background = rounded(p.surfaceElevated.toArgb(), p.border.toArgb(), 12)
    }

    @SuppressLint("SetTextI18n")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        SiloPlusThemes.ensureLoaded(this)
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(18), dp(18), dp(24))
        }
        setContentView(ScrollView(this).apply {
            setBackgroundColor(p.page.toArgb())
            fitsSystemWindows = true
            addView(col)
        })
        fun add(v: View, top: Int = 12) = col.addView(v, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(top) })

        add(text(24f, bold = true).apply { text = "Set up a TV" }, 0)
        add(text(15f, muted = true).apply {
            text = "Copies your Silo+ settings from this phone to a TV, so you don't have to type them with a remote. " +
                "On the TV, sign in to Silo, then open the profile menu → Set up from phone. Both need to be on the same Wi-Fi."
        })

        add(text(17f, bold = true).apply { text = "What will be copied" }, 20)
        val summary = SiloPlusTransfer.summary(SiloPlusTransfer.export(this))
        add(text(15f).apply { text = summary.lines.joinToString("\n") { "•  $it" } }, 6)
        add(text(13f, muted = true).apply { text = "Screen fit, the TV menu layout and game files stay as they are on the TV." }, 6)

        add(text(17f, bold = true).apply { text = "1. Pick your TV" }, 22)
        val found = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val searching = text(14f, muted = true).apply { text = "Looking for TVs on your Wi-Fi…" }
        add(searching, 6)
        add(found, 4)
        add(text(13f, muted = true).apply { text = "Not listed? Type the address shown on the TV:" }, 10)
        val address = field("192.168.1.50:48710", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI)
        add(address, 6)

        add(text(17f, bold = true).apply { text = "2. Type the code on the TV" }, 22)
        val code = field("6-digit code", InputType.TYPE_CLASS_NUMBER).apply {
            letterSpacing = 0.3f
            imeOptions = EditorInfo.IME_ACTION_SEND
        }
        add(code, 6)

        val status = text(15f, muted = true)
        val spinner = ProgressBar(this).apply { visibility = View.GONE }
        val send = text(17f, bold = true).apply {
            text = "Send to TV"
            gravity = Gravity.CENTER
            setTextColor(p.onPrimary.toArgb())
            setPadding(dp(20), dp(14), dp(20), dp(14))
            background = rounded(p.primary.toArgb(), p.primary.toArgb(), 24)
            isClickable = true
            isFocusable = true
        }
        add(send, 22)
        add(spinner, 10)
        add(status, 8)

        var chosen: View? = null
        stopDiscovery = SiloPlusTransfer.discover(this) { tv ->
            runOnUiThread {
                if ((0 until found.childCount).any { found.getChildAt(it).tag == tv.address }) return@runOnUiThread
                searching.text = "TVs on your Wi-Fi:"
                val row = text(16f, bold = true).apply {
                    tag = tv.address
                    text = "📺  ${tv.name}"
                    setPadding(dp(14), dp(12), dp(14), dp(12))
                    background = rounded(p.surfaceElevated.toArgb(), p.border.toArgb(), 12)
                    isClickable = true
                    setOnClickListener { v ->
                        chosen?.background = rounded(p.surfaceElevated.toArgb(), p.border.toArgb(), 12)
                        v.background = rounded(withAlpha(p.primary.toArgb(), 0x40), p.primary.toArgb(), 12, 2)
                        chosen = v
                        address.setText(tv.address)
                        code.requestFocus()
                    }
                }
                found.addView(row, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(6) })
                // One TV: pick it straight away.
                if (found.childCount == 1) row.performClick()
            }
        }
        scope.launch {
            kotlinx.coroutines.delay(8000)
            if (found.childCount == 0) searching.text = "No TV found yet. Open Set up from phone on the TV, or type its address below."
        }

        fun go() {
            val addr = address.text.toString().trim()
            val c = code.text.toString().trim()
            when {
                addr.isEmpty() -> { status.text = "Pick your TV, or type the address shown on it."; return }
                c.length != 6 -> { status.text = "Type the 6-digit code shown on the TV."; return }
            }
            spinner.visibility = View.VISIBLE
            send.isEnabled = false
            status.setTextColor(p.secondaryText.toArgb())
            status.text = "Sending…"
            scope.launch {
                try {
                    val lines = SiloPlusTransfer.send(this@SetupTvActivity, addr, c)
                    status.setTextColor(p.text.toArgb())
                    status.text = "Done. Your TV now has:\n" + lines.joinToString("\n") { "✓  $it" }
                    send.text = "Close"
                    send.setOnClickListener { finish() }
                } catch (e: CancellationException) {
                    throw e
                } catch (t: Throwable) {
                    status.setTextColor(0xFFFF8A80.toInt())
                    status.text = t.message ?: "Couldn't reach the TV"
                } finally {
                    spinner.visibility = View.GONE
                    send.isEnabled = true
                }
            }
        }
        send.setOnClickListener { go() }
        code.setOnEditorActionListener { _, action, _ ->
            if (action == EditorInfo.IME_ACTION_SEND || action == EditorInfo.IME_ACTION_DONE) {
                go()
                true
            } else {
                false
            }
        }
    }

    override fun onDestroy() {
        stopDiscovery?.invoke()
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        fun start(context: Context) = context.startActivity(Intent(context, SetupTvActivity::class.java).apply {
            if (context !is Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        })
    }
}
