package org.siloserver.silo.model.settings

/** What an Android TV may send undecoded to its sound system. See [PlaybackSettingsKeys.SurroundPassthrough]. */
enum class SurroundPassthroughMode(val value: String) {
    /** Every format the output reports it can play. */
    Automatic("automatic"),

    /** The same, but DTS-HD goes out as its standard DTS core. */
    DtsCore("dts_core"),

    /** Nothing: Silo decodes every format it can and sends PCM. */
    Off("off"),
    ;

    companion object {
        fun from(value: String?): SurroundPassthroughMode = entries.firstOrNull { it.value == value } ?: Automatic
    }
}
