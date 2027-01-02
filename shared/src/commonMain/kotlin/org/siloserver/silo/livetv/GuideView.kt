package org.siloserver.silo.livetv

/** The two views of the Live TV guide. */
enum class GuideView(val key: String) {
    /** A card for every channel with what it shows now. */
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

/** What the guide's program cells are tinted by. The web and Apple TV guides have the same three. */
enum class GuideColor(val key: String) {
    Type("type"),
    Channel("channel"),
    None("none");

    companion object {
        fun fromKey(key: String?): GuideColor = entries.firstOrNull { it.key == key } ?: Type
    }
}

/** Where a profile's [GuideColor] is kept on this device. */
interface GuideColorPreference {
    fun read(): GuideColor
    fun write(color: GuideColor)

    /** Remembers nothing. */
    object None : GuideColorPreference {
        override fun read(): GuideColor = GuideColor.Type
        override fun write(color: GuideColor) = Unit
    }
}
