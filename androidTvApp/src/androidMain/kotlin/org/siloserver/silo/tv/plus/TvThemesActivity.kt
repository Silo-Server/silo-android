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

    private fun dp(v: Int) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        SiloPlusThemes.ensureLoaded(this)
        root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(48), dp(28), dp(48), dp(20))
        }
        root.addView(text(28f, bold = true).apply { text = "Themes & fonts" })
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
        root.addView(preview, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(16) })

        val columns = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        themeColumn = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        fontColumn = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        columns.addView(column("Colour theme", themeColumn), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f).apply { rightMargin = dp(24) })
        columns.addView(column("Font", fontColumn), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f))
        root.addView(columns, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        setContentView(root)
        build()
        themeColumn.getChildAt(SiloPlusThemes.all.indexOfFirst { it.id == SiloPlusThemes.themeId }.coerceAtLeast(0))?.requestFocus()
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
        root.setBackgroundColor(p.page.toArgb())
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
        fun start(context: Context) {
            context.startActivity(Intent(context, TvThemesActivity::class.java))
        }
    }
}
