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
 * What to show for a failed handoff's [message]. TVs before this check sent a
 * network error as it was, server address included; that reads as the catalog's
 * network error. Every other text was written for people and is kept.
 */
internal fun handoffFailureText(message: String): SiloCastText =
    if (NETWORK_ADDRESS.containsMatchIn(message)) SiloCastText.Res(CommonR.string.catalog_error_network) else SiloCastText.Verbatim(message)

/** A URL, an IP address, a host with its port, or a system error that names a bare host. */
private val NETWORK_ADDRESS = Regex(
    "://" +
        """|(?<![\d.])\d{1,3}(?:\.\d{1,3}){3}(?!\.?\d)""" +
        """|(?:[0-9a-f]{1,4}:){4}|[0-9a-f]{0,4}::[0-9a-f]""" +
        """|[a-z][\w.-]*:\d{2,5}\b""" +
        """|^Unable to resolve host |^CLEARTEXT communication |^Hostname \S+ not verified""",
    RegexOption.IGNORE_CASE,
)
