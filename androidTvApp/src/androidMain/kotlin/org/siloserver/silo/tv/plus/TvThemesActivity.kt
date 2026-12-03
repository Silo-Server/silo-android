package org.siloserver.silo.tv.plus

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.text.font.FontFamily
import androidx.core.content.res.ResourcesCompat
import org.siloserver.silo.common.plus.SiloPlusThemes
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * Silo+ on TV: pick a colour theme and a font with the remote. Themes on the
 * left, fonts on the right, a preview at the top. Changes apply at once.
 * Custom CSS stays on the phone, where there's a keyboard.
 */
class TvThemesActivity : Activity() {

    private lateinit var preview: LinearLayout
    private lateinit var previewTitle: TextView
    private lateinit var previewBody: TextView
    private lateinit var previewButton: TextView
    private lateinit var themeColumn: LinearLayout
    private lateinit var fontColumn: LinearLayout
    private lateinit var root: LinearLayout
    private lateinit var outer: FrameLayout
    private lateinit var frame: View
    private lateinit var fitValue: TextView
    private lateinit var menuButton: TextView
    private lateinit var tabsButton: TextView
    private lateinit var logoButton: TextView
    private val scope = kotlinx.coroutines.MainScope()

    private fun logoLabel() = "  Logo: ${org.siloserver.silo.common.plus.SiloPlusLogo.name()}  "

    private fun menuLabel() = if (SiloPlusThemes.tvMenu == "side") "  Sidebar on the left  " else "  Top bar  "
    private fun tabsLabel() = if (SiloPlusThemes.showForYouCalendar) "  For You & Calendar: shown  " else "  For You & Calendar: hidden  "

    private fun dp(v: Int) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        SiloPlusThemes.ensureLoaded(this)
        root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        root.addView(text(28f, bold = true).apply { text = "Themes, fonts, menu & screen" })
        root.addView(
            text(14f).apply {
                text = "Up and down to browse, OK to pick. Changes apply straight away. Custom CSS is in the phone app."
                alpha = 0.7f
            },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(14) },
        )

        preview = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(22), dp(16), dp(22), dp(16))
        }
        val words = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        previewTitle = text(26f, bold = true).apply { text = "Movies · TV · Live" }
        previewBody = text(15f).apply { text = "The quick brown fox watched the big match on Silo+. 1 2 3 4 5" }
        words.addView(previewTitle)
        words.addView(previewBody)
        preview.addView(words, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        previewButton = text(16f, bold = true).apply {
            text = "▶  Play"
            setPadding(dp(20), dp(10), dp(20), dp(10))
        }
        preview.addView(previewButton)
        root.addView(preview, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(12) })

        // Screen fit: for TVs that cut off the edges of the picture.
        val fit = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        fit.addView(text(16f, bold = true).apply { text = "Screen fit" })
        fit.addView(fitButton("−") { changeInset(-1) }, LinearLayout.LayoutParams(dp(56), ViewGroup.LayoutParams.WRAP_CONTENT).apply { leftMargin = dp(16) })
        fitValue = text(16f, bold = true).apply { gravity = Gravity.CENTER }
        fit.addView(fitValue, LinearLayout.LayoutParams(dp(64), ViewGroup.LayoutParams.WRAP_CONTENT))
        fit.addView(fitButton("+") { changeInset(1) }, LinearLayout.LayoutParams(dp(56), ViewGroup.LayoutParams.WRAP_CONTENT))
        fit.addView(text(13f).apply {
            text = "Press + until you can see all four corners of the yellow frame. Applies to the whole app and Live TV."
            alpha = 0.7f
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { leftMargin = dp(16) })
        root.addView(fit, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(10) })

        // Menu layout and which tabs it shows.
        val menuRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        menuRow.addView(text(16f, bold = true).apply { text = "Menu" })
        menuButton = fitButton(menuLabel()) {
            SiloPlusThemes.setTvMenu(this, if (SiloPlusThemes.tvMenu == "side") "top" else "side")
            menuButton.text = menuLabel()
        }
        menuRow.addView(menuButton, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { leftMargin = dp(16) })
        tabsButton = fitButton(tabsLabel()) {
            SiloPlusThemes.setShowForYouCalendar(this, !SiloPlusThemes.showForYouCalendar)
            tabsButton.text = tabsLabel()
        }
        menuRow.addView(tabsButton, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { leftMargin = dp(12) })
        org.siloserver.silo.common.plus.SiloPlusLogo.ensureLoaded(this)
        logoButton = fitButton(logoLabel()) { chooseLogo() }
        menuRow.addView(logoButton, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { leftMargin = dp(12) })
        org.siloserver.silo.common.plus.SiloPlusSeasons.ensureLoaded(this)
        val seasons = org.siloserver.silo.common.plus.SiloPlusSeasons
        var decoButton: TextView? = null
        decoButton = fitButton("  Decorations: ${seasons.label()}  ") {
            val options = listOf(seasons.AUTO to "Automatic", seasons.OFF to "Off") + org.siloserver.silo.common.plus.SiloPlusSeasons.Season.entries.map { it.id to it.label }
            android.app.AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle("Seasonal decorations")
                .setItems(options.map { (id, l) -> (if (seasons.mode == id) "✓  " else "     ") + l }.toTypedArray()) { _, which ->
                    seasons.select(this, options[which].first)
                    decoButton?.text = "  Decorations: ${seasons.label()}  "
                }
                .show()
        }
        menuRow.addView(decoButton, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { leftMargin = dp(12) })
        menuRow.addView(fitButton("  About Silo+  ") { org.siloserver.silo.common.plus.SiloPlusAbout.show(this) },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { leftMargin = dp(12) })
        // Scrolls sideways: the row has more buttons than a narrow screen fits.
        root.addView(android.widget.HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false; addView(menuRow) }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(14) })

        val columns = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        themeColumn = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        fontColumn = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        columns.addView(column("Colour theme", themeColumn), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f).apply { rightMargin = dp(24) })
        columns.addView(column("Font", fontColumn), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f))
        root.addView(columns, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        outer = FrameLayout(this)
        outer.addView(root, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        frame = View(this).apply {
            background = GradientDrawable().apply {
                setColor(Color.TRANSPARENT)
                setStroke(dp(3), Color.rgb(255, 204, 77))
            }
            isFocusable = false
            isClickable = false
        }
        outer.addView(frame, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        setContentView(outer)
        applyInset()
        build()
        themeColumn.getChildAt(SiloPlusThemes.all.indexOfFirst { it.id == SiloPlusThemes.themeId }.coerceAtLeast(0))?.requestFocus()
    }

    /** Silo+: the top-bar logo. A built-in one, or your own picture from a link or a file. */
    private fun chooseLogo() {
        val logo = org.siloserver.silo.common.plus.SiloPlusLogo
        val built = logo.choices.filter { it.id != logo.CUSTOM || logo.hasCustom(this) }
        val labels = built.map { (if (it.id == logo.logoId) "✓  " else "     ") + it.name }.toMutableList()
        labels += "＋  Your own picture from a link…"
        val canPick = Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("image/*").resolveActivity(packageManager) != null
        if (canPick) labels += "＋  Your own picture from a file…"
        android.app.AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("Logo")
            .setItems(labels.toTypedArray()) { _, which ->
                when {
                    which < built.size -> {
                        logo.select(this, built[which].id)
                        logoButton.text = logoLabel()
                    }
                    which == built.size -> askLogoLink()
                    else -> runCatching {
                        startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("image/*"), PICK_LOGO)
                    }
                }
            }
            .show()
    }

    private fun askLogoLink() {
        val field = android.widget.EditText(this).apply {
            hint = "https://example.com/logo.png"
            setSingleLine(true)
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_URI
        }
        android.app.AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("Logo from a link")
            .setMessage("A PNG with a see-through background looks best.")
            .setView(field)
            .setPositiveButton("Use it") { _, _ ->
                val link = field.text.toString()
                if (link.isNotBlank()) loadLogo { org.siloserver.silo.common.plus.SiloPlusLogo.setCustom(this, link) }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun loadLogo(load: suspend () -> Unit) {
        android.widget.Toast.makeText(this, "Getting your logo…", android.widget.Toast.LENGTH_SHORT).show()
        scope.launch {
            try {
                load()
                logoButton.text = logoLabel()
                android.widget.Toast.makeText(this@TvThemesActivity, "Logo updated", android.widget.Toast.LENGTH_SHORT).show()
            } catch (c: kotlinx.coroutines.CancellationException) {
                throw c
            } catch (t: Throwable) {
                android.widget.Toast.makeText(this@TvThemesActivity, "Couldn't use that picture: ${t.message}", android.widget.Toast.LENGTH_LONG).show()
            }
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        val uri = data?.data
        if (requestCode == PICK_LOGO && resultCode == RESULT_OK && uri != null) {
            loadLogo { org.siloserver.silo.common.plus.SiloPlusLogo.setCustom(this, uri) }
        }
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    private fun fitButton(label: String, onClick: () -> Unit) = text(20f, bold = true).apply {
        text = label
        gravity = Gravity.CENTER
        isFocusable = true
        isClickable = true
        setPadding(0, dp(6), 0, dp(6))
        setOnClickListener { onClick() }
        setOnFocusChangeListener { v, has -> v.background = rounded(if (has) withAlpha(SiloPlusThemes.p.primary.toArgb(), 0x66) else SiloPlusThemes.p.surfaceElevated.toArgb(), SiloPlusThemes.p.primary.toArgb(), 10, if (has) 3 else 1) }
        background = rounded(SiloPlusThemes.p.surfaceElevated.toArgb(), SiloPlusThemes.p.border.toArgb(), 10)
    }

    private fun changeInset(delta: Int) {
        SiloPlusThemes.setScreenInset(this, SiloPlusThemes.screenInset + delta)
        applyInset()
    }

    /** Pads the screen by the screen fit, with the yellow frame on its edge. */
    private fun applyInset() {
        val dm = resources.displayMetrics
        val x = (dm.widthPixels * SiloPlusThemes.insetFraction).toInt()
        val y = (dm.heightPixels * SiloPlusThemes.insetFraction).toInt()
        root.setPadding(x + dp(40), y + dp(20), x + dp(40), y + dp(16))
        (frame.layoutParams as FrameLayout.LayoutParams).setMargins(x, y, x, y)
        frame.requestLayout()
        fitValue.text = "${SiloPlusThemes.screenInset}%"
    }

    private fun column(title: String, list: LinearLayout): View {
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        box.addView(text(16f, bold = true).apply { text = title; alpha = 0.75f; setPadding(dp(4), 0, 0, dp(8)) })
        box.addView(
            ScrollView(this).apply {
                isVerticalScrollBarEnabled = false
                clipToPadding = false
                setPadding(dp(4), dp(4), dp(4), dp(4))
                addView(list)
            },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f),
        )
        return box
    }

    private fun build() {
        val p = SiloPlusThemes.p
        outer.setBackgroundColor(p.page.toArgb())
        preview.background = rounded(p.surfaceElevated.toArgb(), p.border.toArgb(), 16)
        previewButton.background = rounded(p.primary.toArgb(), p.primary.toArgb(), 22)
        previewButton.setTextColor(p.onPrimary.toArgb())
        val face = SiloPlusThemes.typeface(this)
        val bold = SiloPlusThemes.typeface(this, bold = true)
        previewTitle.typeface = bold
        previewButton.typeface = bold
        previewBody.typeface = face
        listOf(previewTitle, previewBody).forEach { it.setTextColor(p.text.toArgb()) }
        for (i in 0 until root.childCount) (root.getChildAt(i) as? TextView)?.apply {
            setTextColor(p.text.toArgb())
            typeface = if (i == 0) bold else face
        }

        val focused = currentFocus
        val focusedTag = focused?.tag
        themeColumn.removeAllViews()
        SiloPlusThemes.all.forEach { t ->
            themeColumn.addView(
                row(
                    tag = "theme:${t.id}",
                    title = t.name,
                    subtitle = "Font: " + (SiloPlusThemes.fonts.firstOrNull { it.id == t.font }?.name ?: "Silo"),
                    selected = t.id == SiloPlusThemes.themeId,
                    swatches = listOf(t.page.toArgb(), t.surfaceElevated.toArgb(), t.primary.toArgb()),
                    titleFace = bold,
                ) {
                    SiloPlusThemes.select(this, t.id)
                    build()
                },
            )
        }
        fontColumn.removeAllViews()
        val themeFont = SiloPlusThemes.fonts.firstOrNull { it.id == p.font } ?: SiloPlusThemes.fonts.first()
        fontColumn.addView(
            row("font:theme", "Match the theme", "Now: ${themeFont.name}", SiloPlusThemes.fontId == SiloPlusThemes.THEME_FONT, emptyList(), faceFor(themeFont.id)) {
                SiloPlusThemes.selectFont(this, SiloPlusThemes.THEME_FONT)
                build()
            },
        )
        SiloPlusThemes.fonts.forEach { f ->
            fontColumn.addView(
                row("font:${f.id}", f.name, "Aa Bb 123 · ${f.description}", SiloPlusThemes.fontId == f.id, emptyList(), faceFor(f.id)) {
                    SiloPlusThemes.selectFont(this, f.id)
                    build()
                },
            )
        }
        // Keep the remote's focus where it was after redrawing.
        if (focusedTag != null) {
            (themeColumn.findViewWithTag<View>(focusedTag) ?: fontColumn.findViewWithTag(focusedTag))?.requestFocus()
        }
    }

    private fun faceFor(id: String): Typeface? {
        val f = SiloPlusThemes.fonts.firstOrNull { it.id == id } ?: return null
        return when {
            f.res != 0 -> runCatching { ResourcesCompat.getFont(this, f.res) }.getOrNull()
            f.family == FontFamily.Serif -> Typeface.SERIF
            f.family == FontFamily.Monospace -> Typeface.MONOSPACE
            else -> null
        }
    }

    private fun row(
        tag: String,
        title: String,
        subtitle: String,
        selected: Boolean,
        swatches: List<Int>,
        titleFace: Typeface?,
        onClick: () -> Unit,
    ): View {
        val p = SiloPlusThemes.p
        val row = LinearLayout(this).apply {
            this.tag = tag
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isFocusable = true
            isClickable = true
            setPadding(dp(16), dp(10), dp(16), dp(10))
            setOnClickListener { onClick() }
        }
        val idle = rounded(if (selected) withAlpha(p.primary.toArgb(), 0x30) else p.surfaceElevated.toArgb(), if (selected) p.primary.toArgb() else p.border.toArgb(), 12)
        val focus = rounded(withAlpha(p.primary.toArgb(), 0x55), p.primary.toArgb(), 12, strokeWidth = 3)
        row.background = idle
        row.setOnFocusChangeListener { v, has ->
            v.background = if (has) focus else idle
            v.animate().scaleX(if (has) 1.03f else 1f).scaleY(if (has) 1.03f else 1f).setDuration(120).start()
        }
        swatches.forEach { c ->
            row.addView(View(this).apply { background = rounded(c, Color.argb(80, 255, 255, 255), 10) }, LinearLayout.LayoutParams(dp(20), dp(20)).apply { rightMargin = dp(6) })
        }
        val words = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        words.addView(text(18f, bold = true).apply { text = title; typeface = titleFace ?: Typeface.DEFAULT_BOLD; setTextColor(p.text.toArgb()) })
        words.addView(text(13f).apply { text = subtitle; typeface = titleFace; setTextColor(p.secondaryText.toArgb()) })
        row.addView(words, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { leftMargin = dp(if (swatches.isEmpty()) 0 else 8) })
        if (selected) row.addView(text(20f, bold = true).apply { text = "✓"; setTextColor(p.primary.toArgb()) })
        val wrap = FrameLayout(this)
        wrap.addView(row)
        row.layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { setMargins(0, dp(4), 0, dp(4)) }
        // The row itself takes focus; the wrapper only adds spacing.
        return wrap.also { it.tag = null; row.tag = tag }
    }

    private fun withAlpha(c: Int, a: Int) = (c and 0x00FFFFFF) or (a shl 24)

    private fun rounded(fill: Int, strokeColor: Int, radius: Int, strokeWidth: Int = 1): GradientDrawable =
        GradientDrawable().apply {
            setColor(fill)
            cornerRadius = dp(radius).toFloat()
            setStroke(dp(strokeWidth), strokeColor)
        }

    private fun text(size: Float, bold: Boolean = false) = TextView(this).apply {
        setTextSize(TypedValue.COMPLEX_UNIT_SP, size)
        if (bold) setTypeface(typeface, Typeface.BOLD)
        setTextColor(Color.WHITE)
    }

    companion object {
        private const val PICK_LOGO = 41

        fun start(context: Context) {
            context.startActivity(Intent(context, TvThemesActivity::class.java))
        }
    }
}
