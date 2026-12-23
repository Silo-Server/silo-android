package org.siloserver.silo.common.i18n

import android.app.Application
import android.content.res.Resources
import androidx.test.core.app.ApplicationProvider
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import kotlin.test.Test
import kotlin.test.assertEquals

/** The shared module's catalog names on Android. */
@RunWith(RobolectricTestRunner::class)
class SharedTextTest {
    private val app = ApplicationProvider.getApplicationContext<Application>()
    private val english: Resources = app.resources

    @Test
    fun everyEntryMapsToTheResourceItsKeyGenerates() {
        for (entry in SharedString.entries) {
            assertEquals(entry.key.replace('.', '_'), english.getResourceEntryName(entry.resId), entry.name)
            assertEquals("string", english.getResourceTypeName(entry.resId), entry.name)
        }
        for (entry in SharedPlural.entries) {
            assertEquals(entry.key.replace('.', '_'), english.getResourceEntryName(entry.resId), entry.name)
            assertEquals("plurals", english.getResourceTypeName(entry.resId), entry.name)
        }
    }
}
