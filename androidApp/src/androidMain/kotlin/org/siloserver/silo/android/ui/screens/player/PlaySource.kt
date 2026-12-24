package org.siloserver.silo.android.ui.screens.player

/** Where the viewer said a title plays from, when they were asked. */
enum class PlaySource(val wire: String) {
    /** The copy saved on this device, and nothing else. */
    Download("download"),

    /** The server's stream, although a copy is saved on this device. */
    Stream("stream"),
    ;

    companion object {
        fun fromWire(value: String?): PlaySource? = entries.firstOrNull { it.wire == value }
    }
}
