package org.siloserver.silo.common.watchparty

import org.siloserver.silo.network.IdentityTransitionBarrier
import org.siloserver.silo.viewmodel.WatchPartyItem

/**
 * Title previews handed from a detail page or the picker to the party, so the
 * staged title can lay out before any catalog read.
 *
 * Process memory only, and only for the identity that saw the titles: every
 * profile, account or server change drops them, since the next one may not be
 * allowed the same titles.
 */
class WatchPartyPreviews(private val identityTransitions: IdentityTransitionBarrier) {
    private val lock = Any()
    private var identity = identityTransitions.generation.value
    private val items = LinkedHashMap<String, WatchPartyItem>()

    fun put(item: WatchPartyItem): Unit = synchronized(lock) {
        dropOtherIdentity()
        items.remove(item.contentId)
        items[item.contentId] = item
        if (items.size > CAPACITY) items.remove(items.keys.first())
    }

    fun get(contentId: String?): WatchPartyItem? = synchronized(lock) {
        dropOtherIdentity()
        items[contentId]
    }

    private fun dropOtherIdentity() {
        val current = identityTransitions.generation.value
        if (current == identity) return
        identity = current
        items.clear()
    }

    private companion object {
        const val CAPACITY = 32
    }
}
