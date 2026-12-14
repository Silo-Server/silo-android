package org.siloserver.silo.android.sync

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.pdf.PdfDocument
import android.net.Uri
import android.text.Layout
import android.text.StaticLayout
import android.text.TextDirectionHeuristics
import android.text.TextPaint
import androidx.credentials.CreatePasswordRequest
import androidx.credentials.CredentialManager
import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import java.io.OutputStream
import java.security.MessageDigest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.siloserver.silo.common.R as CommonR

// The serialized recovery item already carries the service and record locator.
// Never pass a separate recovery password to either export path.
internal class RecoveryKitExport(private val code: String) {
    private val fingerprint = MessageDigest.getInstance("SHA-256").digest(code.encodeToByteArray())
        .take(6).joinToString("") { "%02x".format(it) }

    val filename = "Silo-Sync-$fingerprint.pdf"

    suspend fun saveCredential(context: Context) {
        CredentialManager.create(context).createCredential(context, credentialRequest(context))
    }

    internal fun credentialRequest(context: Context): CreatePasswordRequest {
        // Distinct entries let a replacement and its predecessor coexist until activation.
        val id = context.getString(CommonR.string.sync_title) + " · " +
            context.getString(CommonR.string.sync_recoveryCode) + " · " + fingerprint
        return CreatePasswordRequest(id, code)
    }

    suspend fun savePdf(context: Context, uri: Uri) = withContext(Dispatchers.IO) {
        require(uri.scheme == "content")
        checkNotNull(context.contentResolver.openOutputStream(uri, "wt")).use { writePdf(context, it) }
    }

    private fun writePdf(context: Context, output: OutputStream) {
        val document = PdfDocument()
        try {
            val page = document.startPage(PdfDocument.PageInfo.Builder(612, 792, 1).create())
            try {
                renderPage(context, page.canvas)
            } finally {
                document.finishPage(page)
            }
            document.writeTo(output)
        } finally {
            document.close()
        }
    }

    internal fun renderPage(context: Context, canvas: Canvas) {
        canvas.translate(48f, 48f)
        fun paragraph(text: String, size: Float, face: Typeface, literal: Boolean = false) {
            val paint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
                textSize = size
                typeface = face
            }
            val layout = StaticLayout.Builder.obtain(text, 0, text.length, paint, 516)
                .setAlignment(Layout.Alignment.ALIGN_CENTER)
                .setTextDirection(if (literal) TextDirectionHeuristics.LTR else TextDirectionHeuristics.FIRSTSTRONG_LTR)
                .setHyphenationFrequency(Layout.HYPHENATION_FREQUENCY_NONE)
                .build()
            layout.draw(canvas)
            canvas.translate(0f, layout.height + 16f)
        }
        paragraph(context.getString(CommonR.string.sync_title), 24f, Typeface.DEFAULT_BOLD)
        paragraph(context.getString(CommonR.string.sync_recoveryPrintHelp), 14f, Typeface.DEFAULT)
        val qr = QRCodeWriter().encode(code, BarcodeFormat.QR_CODE, 1, 1)
        val dot = 264f / qr.width
        val ink = Paint()
        for (y in 0 until qr.height) for (x in 0 until qr.width) {
            if (qr[x, y]) canvas.drawRect(126f + x * dot, y * dot, 126f + (x + 1) * dot, (y + 1) * dot, ink)
        }
        canvas.translate(0f, 280f)
        paragraph(context.getString(CommonR.string.sync_recoveryCode) + " · " + fingerprint, 14f, Typeface.DEFAULT_BOLD)
        paragraph(code.chunked(56).joinToString("\n"), 13f, Typeface.MONOSPACE, literal = true)
    }
}
