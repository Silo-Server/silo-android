package org.siloserver.silo.companion

import org.siloserver.silo.model.companion.RecapKind
import org.siloserver.silo.model.companion.RecapSection
import org.siloserver.silo.model.companion.RecapState
import org.siloserver.silo.model.companion.RecapTranslation

/** What a request would be for: a recap, or the events of one episode. */
internal data class RecapKey(val kind: RecapKind, val episodeId: String? = null)

/** What a read says is still to come of a recap. */
internal enum class RecapNeed {
    Nothing,

    /** Nobody is writing it. */
    Recap,

    /** Somebody is writing it. */
    Writing,

    /** It is there, and nobody is translating it. */
    Translation,
    Translating,
    Failed,
}

internal fun RecapSection?.need(): RecapNeed = when (this?.status) {
    RecapState.NotStarted -> RecapNeed.Recap
    RecapState.Preparing -> RecapNeed.Writing
    RecapState.Failed -> RecapNeed.Failed
    RecapState.Ready -> translation.need()
    RecapState.Empty, RecapState.Off, null -> RecapNeed.Nothing
}

/** A failed translation leaves the original, so it needs nothing more. */
internal fun RecapTranslation?.need(): RecapNeed = when (this?.status) {
    RecapState.NotStarted -> RecapNeed.Translation
    RecapState.Preparing -> RecapNeed.Translating
    else -> RecapNeed.Nothing
}

/**
 * The permissions to ask for recaps and translations, which can cost the
 * server's owner money. No request goes out without one, and only [open] gives
 * one: call it for the viewer's own action, and for nothing else.
 *
 * The first read sent after that action says what the permission is for: a
 * recap nobody has written, and then its translation once it is there. Whatever
 * a later read turns up was not what the viewer asked for. A permission is good
 * for one request, and is gone once anything fails.
 */
internal class RecapGrants {
    private enum class Grant {
        /** The viewer opened it; no read has said yet what is missing. */
        Opened,

        /** The recap may be asked for. */
        Recap,

        /** The recap is being written. Its translation may be asked for if it is missing then. */
        Waiting,

        /** The translation may be asked for. */
        Translation,
    }

    private val held = mutableMapOf<RecapKey, Grant>()

    /** The viewer opened [keys], or chose Try again on them. */
    fun open(vararg keys: RecapKey) = keys.forEach { held[it] = Grant.Opened }

    fun revoke(key: RecapKey) {
        held -= key
    }

    fun clear() = held.clear()

    /** What was read of [key] is about another point now. What nobody has read yet still waits for its first read. */
    fun revokeRead(key: RecapKey) {
        if (held[key] != Grant.Opened) held -= key
    }

    /** As [revokeRead], for everything: the file is another one. */
    fun revokeRead() = held.keys.toList().forEach(::revokeRead)

    /** A read sent since the viewer's action found that [key] needs [need]. Whether that may be asked for. */
    fun onRead(key: RecapKey, need: RecapNeed): Boolean {
        val next = when (need) {
            RecapNeed.Recap -> Grant.Recap.takeIf { held[key] == Grant.Opened || held[key] == Grant.Recap }
            RecapNeed.Writing -> Grant.Waiting.takeIf { key in held && held[key] != Grant.Translation }
            RecapNeed.Translation -> Grant.Translation.takeIf { key in held }
            RecapNeed.Nothing, RecapNeed.Translating, RecapNeed.Failed -> null
        }
        if (next == null) held -= key else held[key] = next
        return next == Grant.Recap || next == Grant.Translation
    }

    /** Whether a request for [key] may go out now. */
    fun allows(key: RecapKey): Boolean = held[key] == Grant.Recap || held[key] == Grant.Translation

    /** The request for [key] was answered with [need]: only what the server writes now can still need a translation. */
    fun onAnswer(key: RecapKey, need: RecapNeed) {
        if (need != RecapNeed.Writing && need != RecapNeed.Translation) held -= key
    }

    /** Uses up the permission for the request that goes out now. False when there is none. */
    fun take(key: RecapKey): Boolean {
        val grant = held[key]
        if (grant == Grant.Recap) held[key] = Grant.Waiting else held -= key
        return grant == Grant.Recap || grant == Grant.Translation
    }
}
