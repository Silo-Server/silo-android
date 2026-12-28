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
 * for one request in each language the recap turns to: a server that cannot
 * read the subtitles it meant to use turns to another language, and what was
 * asked for in the first is then never written. No language is asked for twice.
 */
internal class RecapGrants {
    private enum class Grant {
        /** The viewer opened it; no read has said yet what is missing. */
        Opened,

        /** The recap may be asked for. */
        Recap,

        /** The recap is being written. Its translation may be asked for if it is missing then. */
        Waiting,

        /** It was refused, failed or its writer is gone. Only another language may still be asked for. */
        Spent,

        /** The translation may be asked for. */
        Translation,
    }

    private class Held(var grant: Grant) {
        /** The languages asked for, or seen being written, since the viewer's action. */
        val used = mutableSetOf<String>()

        /** The one the last read named. */
        var language: String? = null

        /** A server that names no language has not changed it. */
        fun turnsTo(language: String?): Boolean =
            grant != Grant.Translation && language != null && used.isNotEmpty() && language !in used

        fun use(language: String?) {
            language?.let(used::add)
        }
    }

    private val held = mutableMapOf<RecapKey, Held>()

    /** The viewer opened [keys], or chose Try again on them. */
    fun open(vararg keys: RecapKey) = keys.forEach { held[it] = Held(Grant.Opened) }

    fun revoke(key: RecapKey) {
        held -= key
    }

    fun clear() = held.clear()

    /** What was read of [key] is about another point now. What nobody has read yet still waits for its first read. */
    fun revokeRead(key: RecapKey) {
        if (held[key]?.grant != Grant.Opened) held -= key
    }

    /** As [revokeRead], for everything: the file is another one. */
    fun revokeRead() = held.keys.toList().forEach(::revokeRead)

    /** The recap of [key] will not be written in the language last read. */
    fun spend(key: RecapKey) {
        val now = held[key] ?: return
        now.use(now.language)
        now.grant = Grant.Spent
    }

    /** Whether what [key] allows now follows a request, or another client's: a recap in a new language, or its translation. */
    fun isFollowUp(key: RecapKey): Boolean = allows(key) && held[key]?.used?.isNotEmpty() == true

    /**
     * Any read, whatever it was sent for, says how the recap of [key] stands. One that is there, or cannot be, ends
     * what may be asked for, but for the translation of the one that is there. What the viewer has only just opened
     * waits for its own first read, which is newer.
     */
    fun onAnyRead(key: RecapKey, section: RecapSection?) {
        val now = held[key]?.takeIf { it.grant != Grant.Opened } ?: return
        when (section?.status) {
            RecapState.Empty, RecapState.Off -> held -= key
            RecapState.Ready -> if (now.grant == Grant.Spent && !now.turnsTo(section.language)) held -= key else now.grant = Grant.Translation
            else -> Unit
        }
    }

    /** Whether the recap the viewer asked for is still to be asked for: nothing was sent yet, or not in this [language]. */
    fun owes(key: RecapKey, need: RecapNeed, language: String?): Boolean {
        val now = held[key]?.takeIf { need == RecapNeed.Recap } ?: return false
        return now.grant == Grant.Opened || (now.grant == Grant.Recap && now.used.isEmpty()) || now.turnsTo(language)
    }

    /** A read sent since the viewer's action found that [key] needs [need], in [language]. Whether that may be asked for. */
    fun onRead(key: RecapKey, need: RecapNeed, language: String? = null): Boolean {
        val now = held[key] ?: return false
        val next = when (need) {
            RecapNeed.Recap -> when {
                now.grant == Grant.Translation -> null
                // Allowed, and not sent: by now it can be back in a language that was.
                now.grant == Grant.Recap && now.used.isEmpty() -> Grant.Recap
                now.grant == Grant.Opened || now.turnsTo(language) -> Grant.Recap
                else -> Grant.Spent
            }
            // Whoever has it written in a new language, it is the recap the viewer asked for.
            RecapNeed.Writing -> when {
                // Older than the read that found it there. Its translation is still to come.
                now.grant == Grant.Translation -> Grant.Translation
                now.grant == Grant.Spent && !now.turnsTo(language) -> Grant.Spent
                else -> Grant.Waiting
            }
            RecapNeed.Failed -> Grant.Spent.takeIf { now.grant != Grant.Translation }
            RecapNeed.Translation -> Grant.Translation.takeIf { now.grant != Grant.Spent || now.turnsTo(language) }
            RecapNeed.Nothing, RecapNeed.Translating -> null
        }
        if (next == null) {
            held -= key
            return false
        }
        now.grant = next
        now.language = language
        if (next == Grant.Waiting || next == Grant.Spent) now.use(language)
        return (need == RecapNeed.Recap || need == RecapNeed.Translation) && allows(key)
    }

    /** Whether a request for [key] may go out now. */
    fun allows(key: RecapKey): Boolean = held[key]?.grant.let { it == Grant.Recap || it == Grant.Translation }

    /** The request for [key] was answered with [need], in [language]: only what the server writes now can still need a translation. */
    fun onAnswer(key: RecapKey, need: RecapNeed, language: String?) {
        val now = held[key] ?: return
        now.use(language)
        when (need) {
            RecapNeed.Writing, RecapNeed.Translation -> Unit
            RecapNeed.Recap, RecapNeed.Failed -> now.grant = Grant.Spent
            RecapNeed.Nothing, RecapNeed.Translating -> held -= key
        }
    }

    /** Uses up the permission for the request that goes out now. False when there is none. */
    fun take(key: RecapKey): Boolean {
        val now = held[key] ?: return false
        if (!allows(key)) return false
        if (now.grant == Grant.Recap) {
            now.use(now.language)
            now.grant = Grant.Waiting
        } else {
            held -= key
        }
        return true
    }
}
