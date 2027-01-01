package org.siloserver.silo.android.cast

import android.content.res.Resources
import androidx.annotation.StringRes
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import org.siloserver.silo.common.R as CommonR
import org.siloserver.silo.common.i18n.EnglishText
import org.siloserver.silo.common.i18n.getStringWithNames
import org.siloserver.silo.common.i18n.stringResourceWithNames
import org.siloserver.silo.model.server.hostFromUrl

/**
 * Text the remote shows: a catalog message resolved when it is drawn, so a
 * language change applies to an error already on screen, or text a TV or the
 * server sent, shown as it arrived.
 */
sealed interface SiloCastText {
    data class Res(@StringRes val id: Int, val args: List<Any>) : SiloCastText {
        constructor(@StringRes id: Int, vararg args: Any) : this(id, args.toList())
    }

    data class Verbatim(val text: String) : SiloCastText

    /** The text as shown; TV names and other text arguments are isolated in a right-to-left interface. */
    fun resolve(resources: Resources): String = when (this) {
        is Res -> if (args.isNotEmpty() && args.all { it is String }) {
            resources.getStringWithNames(id, *args.map { it as String }.toTypedArray())
        } else {
            resources.getString(id, *args.toTypedArray())
        }
        is Verbatim -> text
    }

    /** The text in English, for logs and protocol messages a TV reads (null in unit tests). */
    fun english(): String? = when (this) {
        is Res -> EnglishText.string(id, *args.toTypedArray())
        is Verbatim -> text
    }
}

/** The viewer went back, stopped it or chose something else on the TV. In words of this phone's language, whatever the TV says. */
internal val CancelledOnTv = SiloCastText.Res(CommonR.string.cast_remote_error_cancelledOnTv)

/** Not for what the viewer did themself. */
internal val SiloCastText.isFailure: Boolean get() = this != CancelledOnTv

@Composable
fun SiloCastText.resolve(): String {
    return resolve(LocalResources.current)
}

/**
 * "Connected to Living Room" while this phone has a TV, "Reconnecting…"
 * while the link to it is down, and null with no TV. Non-null exactly when
 * [SiloCastController.launchOnConnectedTarget] takes Play for the TV instead
 * of leaving it to the phone, so Play and the Remote menus can name the TV.
 */
@Composable
fun SiloCastControllerState.engagedStatus(): String? {
    val target = destination ?: return null
    return if (isReconnecting) {
        stringResource(CommonR.string.cast_reconnecting)
    } else {
        stringResourceWithNames(CommonR.string.cast_remote_connectedTo, target.name)
    }
}

/**
 * A Remote Control failure the user sees. The exception message is its text in
 * English ([english], when the shown text is a translation of a server's
 * message), which logs and the handoff cancel sent to the TV carry.
 */
open class SiloCastFailure(val text: SiloCastText, cause: Throwable? = null, english: String? = text.english()) :
    IllegalStateException(english, cause) {
    constructor(@StringRes id: Int) : this(SiloCastText.Res(id))
}

/** What to show for this failure: its [SiloCastFailure.text], else its message. */
internal fun Throwable.castTextOrNull(): SiloCastText? =
    (this as? SiloCastFailure)?.text ?: message?.let(SiloCastText::Verbatim)

internal fun Throwable.castText(@StringRes fallback: Int): SiloCastText =
    castTextOrNull() ?: SiloCastText.Res(fallback)

/**
 * What to show for an error a TV reports. An older Android TV sends a network
 * error's own message, server address included, and it or an Apple TV names an
 * unnamed server by the host in [serverUrl]; both show as the catalog's
 * network error. Any other text is shown as sent, and so is a Roku's, which
 * only sends its own sentences.
 */
internal fun tvErrorText(message: String, isRoku: Boolean, serverUrl: String? = null): SiloCastText {
    // A host with no dot ("tv", "silo") can be an ordinary word, so it only counts in the TV's own sentence.
    val namesHost = serverUrl?.let(::hostFromUrl)?.let { host ->
        if ('.' in host) message.contains(host, ignoreCase = true) else message.endsWith(" TV can't reach $host.")
    } == true
    val hasAddress = namesHost || NETWORK_ADDRESS.containsMatchIn(message)
    return if (hasAddress && !isRoku) {
        SiloCastText.Res(CommonR.string.catalog_error_network)
    } else {
        SiloCastText.Verbatim(message)
    }
}

/** A URL, an IP address, a host with its port, or a system error that names a bare host. */
private val NETWORK_ADDRESS = Regex(
    "://" +
        """|(?<![\d.])\d{1,3}(?:\.\d{1,3}){3}(?!\.?\d)""" +
        """|(?:[0-9a-f]{1,4}:){4}|[0-9a-f]{0,4}::[0-9a-f]""" +
        """|[a-z][\w.-]{0,252}:\d{2,5}\b""" +
        """|Unable to resolve host |CLEARTEXT communication |Hostname \S{1,253} not verified""",
    RegexOption.IGNORE_CASE,
)
