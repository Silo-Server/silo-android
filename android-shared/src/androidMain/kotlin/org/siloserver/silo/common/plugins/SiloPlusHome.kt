package org.siloserver.silo.common.plugins

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import org.siloserver.silo.common.emby.MediaServerResume
import org.siloserver.silo.model.section.ResolvedSection
import org.siloserver.silo.model.section.SectionCollectionCard

/**
 * Silo+'s own rows at the top of Home on phone and TV: Live TV · Recently
 * watched, then Continue watching on your Emby, Jellyfin and Plex servers.
 */
object SiloPlusHome {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @Volatile private var lastMedia = 0L

    /** Fetches both rows again; call when Home comes into view. */
    fun refresh(context: Context) {
        val app = context.applicationContext
        scope.launch { runCatching { LiveTvRecents.sync(app) } }
        val now = System.currentTimeMillis()
        if (now - lastMedia < 3_000) return
        lastMedia = now
        scope.launch { runCatching { MediaServerResume.refresh(app) } }
    }

    /** The rows to put above Silo's own. */
    fun sections(live: List<LiveTvRecents.Recent>, media: List<MediaServerResume.Entry>): List<ResolvedSection> =
        listOfNotNull(LiveTvRecents.section(live), MediaServerResume.section(media))

    fun isSection(id: String): Boolean = id == LiveTvRecents.SECTION_ID || id == MediaServerResume.SECTION_ID

    /** Cards that show no item count. */
    fun isCardSource(source: String): Boolean = source == LiveTvRecents.SOURCE || source == MediaServerResume.SOURCE

    /** Opens a Silo+ card; false when it's one of Silo's own. */
    fun open(context: Context, card: SectionCollectionCard): Boolean = when {
        LiveTvRecents.isRecentCard(card) -> { LiveTvRecents.open(context, card); true }
        MediaServerResume.isCard(card) -> { MediaServerResume.open(context, card); true }
        else -> false
    }
}
