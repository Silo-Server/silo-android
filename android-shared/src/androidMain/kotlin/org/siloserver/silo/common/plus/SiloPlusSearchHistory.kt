package org.siloserver.silo.common.plus

import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import org.json.JSONArray

/**
 * Silo+: the searches you made, newest first, kept on this device. A search
 * counts once you stop typing and it has found something, so half-typed words
 * don't pile up; "denn" is replaced by "dennis" when you carry on typing.
 */
object SiloPlusSearchHistory {

    private const val PREFS = "silo_plus_search"
    private const val MAX = 20

    val items = mutableStateListOf<String>()
    @Volatile private var loaded = false

    fun ensureLoaded(context: Context) {
        if (loaded) return
        val raw = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString("history", "[]") ?: "[]"
        val arr = runCatching { JSONArray(raw) }.getOrDefault(JSONArray())
        items.clear()
        for (i in 0 until arr.length()) arr.optString(i).takeIf { it.isNotBlank() }?.let { items += it }
        loaded = true
    }

    fun add(context: Context, query: String) {
        ensureLoaded(context)
        val q = query.trim().replace(Regex("\\s+"), " ")
        if (q.length < 2) return
        // Drop the same search, and the half-typed start of this one.
        items.removeAll { it.equals(q, ignoreCase = true) || (q.startsWith(it, ignoreCase = true) && it.length < q.length) }
        items.add(0, q)
        while (items.size > MAX) items.removeAt(items.size - 1)
        save(context)
    }

    /** Adds searches sent from a phone, the phone's first. */
    internal fun importFrom(context: Context, list: List<String>) {
        ensureLoaded(context)
        val merged = (list + items.toList()).distinctBy { it.lowercase() }.take(MAX)
        items.clear()
        items.addAll(merged)
        save(context)
    }

    fun remove(context: Context, query: String) {
        items.remove(query)
        save(context)
    }

    fun clear(context: Context) {
        items.clear()
        save(context)
    }

    private fun save(context: Context) {
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString("history", JSONArray(items.toList()).toString()).apply()
    }
}

/**
 * Remembers [query] once it has stayed put for a moment and [found] says it
 * matched something. Put this in a search screen; it draws nothing.
 */
@Composable
fun RememberSearch(query: String, found: Boolean) {
    val context = LocalContext.current
    LaunchedEffect(query, found) {
        if (!found || query.trim().length < 2) return@LaunchedEffect
        delay(1500)
        SiloPlusSearchHistory.add(context, query)
    }
}

/**
 * Recent searches, for an empty search screen: tap (or OK) one to search it
 * again, × to drop it, Clear for all. Shows nothing while the history is empty.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun RecentSearches(
    onPick: (String) -> Unit,
    tv: Boolean,
    modifier: Modifier = Modifier,
    textColor: Color = Color.White,
    subtleColor: Color = Color.White.copy(alpha = 0.6f),
    accent: Color = Color(0xFF6EC6FF),
    chipColor: Color = Color.White.copy(alpha = 0.08f),
    horizontalPadding: Dp = 0.dp,
) {
    val context = LocalContext.current
    SiloPlusSearchHistory.ensureLoaded(context)
    val list = SiloPlusSearchHistory.items
    if (list.isEmpty()) return
    Column(modifier.fillMaxWidth().padding(horizontal = horizontalPadding, vertical = 12.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
            BasicText(
                text = "Recent searches",
                style = TextStyle(color = textColor, fontSize = if (tv) 20.sp else 16.sp, fontWeight = FontWeight.Bold),
                modifier = Modifier.weight(1f),
            )
            Chip("Clear", tv, subtleColor, Color.Transparent, accent) { SiloPlusSearchHistory.clear(context) }
        }
        Spacer(Modifier.padding(top = 8.dp))
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            list.toList().forEach { q ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Chip("🕘  $q", tv, textColor, chipColor, accent) { onPick(q) }
                    Chip("×", tv, subtleColor, Color.Transparent, accent) { SiloPlusSearchHistory.remove(context, q) }
                }
            }
        }
    }
}

@Composable
private fun Chip(label: String, tv: Boolean, color: Color, fill: Color, accent: Color, onClick: () -> Unit) {
    var focused by remember { mutableStateOf(false) }
    val shape = RoundedCornerShape(50)
    BasicText(
        text = label,
        style = TextStyle(color = color, fontSize = if (tv) 15.sp else 14.sp, fontWeight = FontWeight.Medium),
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        modifier = Modifier
            .clip(shape)
            .background(if (focused) accent.copy(alpha = 0.3f) else fill)
            .then(if (focused) Modifier.border(2.dp, accent, shape) else Modifier)
            .onFocusChanged { focused = it.isFocused }
            .clickable(onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 8.dp),
    )
}
