package org.siloserver.silo.tv.ui.screens.requests

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.siloserver.silo.common.requests.RequestRowCopy
import org.siloserver.silo.model.request.MediaRequest
import org.siloserver.silo.model.request.RequestProgress
import org.siloserver.silo.network.SiloJson

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class RequestRowCopyTest {
    private val resources = ApplicationProvider.getApplicationContext<Context>().resources

    private fun meta(fields: String): String {
        val record = SiloJson.decodeFromString<MediaRequest>(
            """{"id":"r","media_type":"series","tmdb_id":1,"title":"Show","status":"pending","outcome":"active","created_at":"","updated_at":"",$fields}""",
        )
        return RequestRowCopy.meta(resources, record, RequestProgress.of(record))
    }

    @Test
    fun rowsNameTheVersionAndSeasons() {
        assertContains(meta(""""requested_version":"uhd","seasons":[1,2,3,5]"""), " · 4K · Season 1–3, 5")
        assertContains(meta(""""requested_version":"standard","seasons":[2]"""), " · Standard · Season 2")
    }

    @Test
    fun aProviderResultShowsItsOwnNames() {
        assertContains(meta(""""result_labels":["Dub","Original"]"""), " · Dub + Original")
        assertEquals("Automatic", RequestRowCopy.copies(resources, "automatic", emptyList(), emptyList()))
    }
}
