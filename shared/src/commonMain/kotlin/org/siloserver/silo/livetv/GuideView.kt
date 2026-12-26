package org.siloserver.silo.livetv

/** The two views of the Live TV guide. */
enum class GuideView(val key: String) {
    /** A card for every channel with what it shows now: the landing view. */
    OnNow("on_now"),

    /** The time grid with its hero. */
    FullGuide("full_guide");

    companion object {
        fun fromKey(key: String?): GuideView? = entries.firstOrNull { it.key == key }
    }
}

/** Where the view last chosen is kept: on this device, for whoever uses it. */
interface GuideViewPreference {
    fun read(): GuideView?
    fun write(view: GuideView)

    /** Remembers nothing. */
    object None : GuideViewPreference {
        override fun read(): GuideView? = null
        override fun write(view: GuideView) = Unit
    }
}
