package org.siloserver.silo.android.sync

import android.app.Application
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Canvas
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import com.google.zxing.BinaryBitmap
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.siloserver.silo.android.ui.screens.auth.SyncWatchOffer

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [34])
class SyncHandoffTest {
    private val context get() = ApplicationProvider.getApplicationContext<Application>()

    @Test
    fun browserShareAndExplicitViewRequireTheConfiguredPageIncludingItsPort() {
        val page = "https://sync.example.org:8443"
        val link = "$page/allow#v1.synthetic"
        fun share(value: String) = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, value)
        val intent = share(link)
        assertEquals(link, intent.takeSyncPageLink(page))
        assertNull(intent.getStringExtra(Intent.EXTRA_TEXT))
        assertEquals(link, Intent(Intent.ACTION_VIEW, Uri.parse(link)).takeSyncPageLink(page))
        assertNull(share(link).takeSyncPageLink("https://sync.example.org"))
        assertNull(share(link).takeSyncPageLink("https://sync.siloserver.org"))
        assertNull(share("$page/allow?other#v1.synthetic").takeSyncPageLink(page))
        assertNull(share(link + "x".repeat(8192)).takeSyncPageLink(page))
    }

    @Test
    fun firstWatchSurvivesLeavingThePlayerAndDismissalSurvivesLaterPlayback() {
        val offer = SyncWatchOffer(context)
        assertFalse(offer.launchShown)
        assertFalse(offer.pending)
        offer.watched()
        val reopened = SyncWatchOffer(context)
        assertTrue(reopened.pending)
        reopened.finish()
        val again = SyncWatchOffer(context)
        assertTrue(again.launchShown)
        again.watched()
        assertFalse(again.pending)
    }

    @Test
    fun savingAReplacementUsesADistinctPasswordManagerEntry() {
        val old = RecoveryKitExport("silo-recovery-v2.record.first")
        val replacement = RecoveryKitExport("silo-recovery-v2.record.second")
        val request = replacement.credentialRequest(context)
        assertEquals("silo-recovery-v2.record.second", request.password)
        assertNotEquals(old.credentialRequest(context).id, request.id)
        assertNotEquals(old.filename, replacement.filename)
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun printableRecoveryQrPreservesTheEntireCustomServiceItem() {
        val code = "silo-recovery-v2." + "A".repeat(22) + "." + "B".repeat(42) + "A.aHR0cHM6Ly9zdG9yZS5leGFtcGxlLm9yZw"
        val export = RecoveryKitExport(code)
        // Use the same page canvas at print scale. Robolectric has no native PDF writer.
        val image = Bitmap.createBitmap(1224, 1584, Bitmap.Config.ARGB_8888)
        image.eraseColor(Color.WHITE)
        export.renderPage(context, Canvas(image).apply { scale(2f, 2f) })
        val pixels = IntArray(image.width * image.height)
        image.getPixels(pixels, 0, image.width, 0, 0, image.width, image.height)
        val source = RGBLuminanceSource(image.width, image.height, pixels)
        assertEquals(code, QRCodeReader().decode(BinaryBitmap(HybridBinarizer(source))).text)
    }
}
