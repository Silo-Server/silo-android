package org.siloserver.silo.android.ui.screens.auth

import android.content.ClipboardManager
import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.codescanner.GmsBarcodeScannerOptions
import com.google.mlkit.vision.codescanner.GmsBarcodeScanning

/**
 * Opens Google's code scanner for a QR code. Play services draws the camera
 * screen, so Silo holds no camera permission. [onResult] gets the code's text;
 * [onUnavailable] means the scanner couldn't start (no Play services, or its
 * module failed to download). Closing the scanner calls neither.
 */
@Composable
fun rememberSetupCodeScanner(
    onResult: (String?) -> Unit,
    onUnavailable: () -> Unit,
): () -> Unit {
    val context = LocalContext.current
    return remember(context, onResult, onUnavailable) {
        {
            runCatching {
                val options = GmsBarcodeScannerOptions.Builder()
                    .setBarcodeFormats(Barcode.FORMAT_QR_CODE)
                    .build()
                GmsBarcodeScanning.getClient(context, options)
                    .startScan()
                    .addOnSuccessListener { barcode -> onResult(barcode.rawValue) }
                    .addOnFailureListener { onUnavailable() }
            }.onFailure { onUnavailable() }
        }
    }
}

/**
 * The clipboard's first item as text, or null. Android 13 and later show
 * their own "pasted from your clipboard" notice; reading it only on a tap
 * keeps that notice tied to the Paste button.
 */
fun readClipboardText(context: Context): String? = runCatching {
    val clipboard = context.getSystemService(ClipboardManager::class.java) ?: return null
    clipboard.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(context)?.toString()
}.getOrNull()
