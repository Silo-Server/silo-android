package org.siloserver.silo.livetv

/**
 * The names a channel's `color` can have. The server sends a name, not a
 * value: each client draws it from its own theme. Names are only ever added,
 * and one this client does not know reads as no color.
 */
enum class TvChannelColor(val wire: String) {
    Red("red"),
    Orange("orange"),
    Amber("amber"),
    Green("green"),
    Teal("teal"),
    Cyan("cyan"),
    Blue("blue"),
    Indigo("indigo"),
    Purple("purple"),
    Pink("pink"),
    Slate("slate");

    /** Close to a dark background: its tile gets an edge there. */
    val needsEdgeOnDark: Boolean get() = this == Indigo || this == Purple || this == Slate

    companion object {
        fun of(name: String?): TvChannelColor? = entries.firstOrNull { it.wire == name }
    }
}

/**
 * The letters on a channel's tile when it has no logo: the first letters of
 * the first two words of its name, or the first two letters of a one-word
 * name. Its number always stands beside the tile, so it is used only for a
 * name with no letter or digit in it.
 */
fun channelMonogram(name: String, number: String? = null): String {
    val words = name.split(' ', '-', '_', '/', '.').map(::signs).filter { it.isNotEmpty() }
    val letters = when {
        // A name of symbols alone has no initials: the number stands in.
        words.isEmpty() -> signs(number.orEmpty()).take(2)
        words.size == 1 -> words[0].take(2)
        else -> words.take(2).map { it.first() }
    }
    return letters.joinToString("").uppercase()
}

/**
 * The letters and digits of [text], each whole: a character outside the basic
 * plane is two `Char`s, and half of one draws nothing.
 */
private fun signs(text: String): List<String> {
    val out = ArrayList<String>()
    var i = 0
    while (i < text.length) {
        val c = text[i]
        if (c.isHighSurrogate() && i + 1 < text.length && text[i + 1].isLowSurrogate()) {
            out += text.substring(i, i + 2)
            i += 2
        } else {
            if (c.isLetterOrDigit()) out += c.toString()
            i += 1
        }
    }
    return out
}
