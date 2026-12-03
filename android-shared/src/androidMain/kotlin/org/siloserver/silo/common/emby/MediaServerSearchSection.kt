package org.siloserver.silo.common.emby

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil3.compose.AsyncImage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.abs

/** A movie or show from Silo's own search results, to merge with the servers'. */
data class SiloTitle(val id: String, val title: String, val year: Int, val type: String, val poster: String?)

private class Source(val kind: String, val account: EmbyClient.Account?, val id: String, val item: JSONObject?, val poster: String?)

private class TitleGroup(val name: String, var year: Int, val show: Boolean, val key: String) {
    val sources = ArrayList<Source>()
}

private fun norm(s: String) = s.lowercase().replace("&", "and").filter { it.isLetterOrDigit() }

private fun siloKind(type: String): Boolean? {
    val t = type.lowercase()
    return when {
        "movie" in t || "film" in t -> false
        "series" in t || "show" in t || t == "tv" -> true
        else -> null
    }
}

/** Puts every source of the same title together: one card per movie or show. */
private fun merge(silo: List<SiloTitle>, servers: List<Pair<EmbyClient.Account, List<JSONObject>>>): List<TitleGroup> {
    val groups = ArrayList<TitleGroup>()
    fun add(name: String, year: Int, show: Boolean, src: Source) {
        val n = norm(name)
        if (n.isEmpty()) return
        val g = groups.firstOrNull { it.key == n && it.show == show && (it.year == 0 || year == 0 || abs(it.year - year) <= 1) }
            ?: TitleGroup(name, year, show, n).also { groups += it }
        if (g.year == 0) g.year = year
        g.sources += src
    }
    silo.forEach { t ->
        val show = siloKind(t.type) ?: return@forEach
        add(t.title, t.year, show, Source(MediaServerBadge.SILO, null, t.id, null, t.poster))
    }
    servers.forEach { (acc, list) ->
        list.forEach { item ->
            val show = when (item.optString("Type")) {
                "Movie" -> false
                "Series" -> true
                else -> return@forEach
            }
            add(item.optString("Name"), item.optInt("ProductionYear"), show, Source(acc.kind, acc, item.optString("Id"), item, MediaApi.image(acc, item, MediaApi.Img.POSTER)))
        }
    }
    return groups
}

/**
 * Silo+: one list of the movies and shows matching a Silo search across Silo
 * and every Emby, Jellyfin and Plex server Silo+ is signed in to. Each title
 * shows once; opening it lists every place (and version) it can be watched.
 * Shows nothing when no server is connected.
 */
@Composable
fun MediaServerSearchSection(
    query: String,
    tv: Boolean,
    modifier: Modifier = Modifier,
    silo: List<SiloTitle> = emptyList(),
    textColor: Color = Color.White,
    subtleColor: Color = Color.White.copy(alpha = 0.6f),
    accent: Color = Color(0xFF6EC6FF),
    horizontalPadding: Dp = 0.dp,
) {
    val context = LocalContext.current
    val accounts = remember { EmbyClient.accounts(context) }
    if (accounts.isEmpty()) return
    val q = query.trim()
    val results = remember { mutableStateMapOf<String, List<JSONObject>>() }
    var searching by remember { mutableStateOf(false) }
    LaunchedEffect(q) {
        results.clear()
        if (q.length < 2) return@LaunchedEffect
        delay(350)
        searching = true
        try {
            coroutineScope {
                accounts.map { acc ->
                    async {
                        results[acc.kind] = try {
                            MediaApi.search(context, acc, q, episodes = false, limit = 30)
                        } catch (c: CancellationException) {
                            throw c
                        } catch (_: Throwable) {
                            emptyList()
                        }
                    }
                }.awaitAll()
            }
        } finally {
            searching = false
        }
    }
    if (q.length < 2) return
    val groups = merge(silo, accounts.mapNotNull { a -> results[a.kind]?.let { a to it } })
    Column(modifier = modifier.fillMaxWidth().padding(top = 12.dp, bottom = 8.dp)) {
        Row(
            modifier = Modifier.padding(horizontal = horizontalPadding, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            BasicText(
                text = "All your libraries",
                style = TextStyle(color = textColor, fontSize = if (tv) 20.sp else 16.sp, fontWeight = FontWeight.Bold),
            )
            Spacer(Modifier.width(10.dp))
            accounts.forEach { a ->
                Image(
                    imageVector = MediaServerBadge.icon(a.kind),
                    contentDescription = EmbyClient.label(a.kind),
                    colorFilter = ColorFilter.tint(subtleColor),
                    modifier = Modifier.padding(end = 4.dp).size(if (tv) 18.dp else 16.dp),
                )
            }
        }
        BasicText(
            text = when {
                groups.isEmpty() && searching -> "Searching Silo and your servers…"
                groups.isEmpty() -> "No movies or shows match on your servers"
                else -> "Pick a title, then choose where to watch it"
            },
            style = TextStyle(color = subtleColor, fontSize = if (tv) 13.sp else 12.sp),
            modifier = Modifier.padding(horizontal = horizontalPadding),
        )
        if (groups.isNotEmpty()) {
            LazyRow(
                horizontalArrangement = Arrangement.spacedBy(if (tv) 16.dp else 10.dp),
                contentPadding = PaddingValues(horizontal = horizontalPadding + 4.dp, vertical = 8.dp),
            ) {
                items(groups, key = { (if (it.show) "s:" else "m:") + it.key + ":" + it.year }) { g ->
                    TitleCard(g, tv, textColor, subtleColor, accent)
                }
            }
        }
    }
}

@Composable
private fun TitleCard(g: TitleGroup, tv: Boolean, textColor: Color, subtleColor: Color, accent: Color) {
    val context = LocalContext.current
    var focused by remember { mutableStateOf(false) }
    val shape = RoundedCornerShape(10.dp)
    val poster = g.sources.firstNotNullOfOrNull { it.poster?.takeIf { p -> p.isNotBlank() } }
    Column(
        modifier = Modifier
            .width(if (tv) 132.dp else 108.dp)
            .scale(if (focused) 1.06f else 1f)
            .onFocusChanged { focused = it.isFocused }
            .clickable {
                val only = g.sources.singleOrNull()
                if (only != null && only.kind == MediaServerBadge.SILO) {
                    runCatching {
                        context.startActivity(
                            android.content.Intent(android.content.Intent.ACTION_VIEW, android.net.Uri.parse("silo://item/${only.id}"))
                                .setPackage(context.packageName),
                        )
                    }
                } else {
                    val spec = JSONObject()
                        .put("name", g.name)
                        .put("year", g.year)
                        .put("type", if (g.show) "show" else "movie")
                        .put("sources", JSONArray(g.sources.map { JSONObject().put("kind", it.kind).put("id", it.id) }))
                    EmbyActivity.openTitle(context, spec)
                }
            },
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .aspectRatio(2f / 3f)
                .clip(shape)
                .background(Color.White.copy(alpha = 0.08f))
                .then(if (focused) Modifier.border(3.dp, accent, shape) else Modifier),
            contentAlignment = Alignment.Center,
        ) {
            BasicText(
                text = g.name,
                style = TextStyle(color = subtleColor, fontSize = 12.sp),
                maxLines = 4,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(8.dp),
            )
            if (poster != null) {
                AsyncImage(model = poster, contentDescription = g.name, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
            }
        }
        BasicText(
            text = g.name,
            style = TextStyle(color = textColor, fontSize = if (tv) 14.sp else 12.sp, fontWeight = FontWeight.Bold),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(top = 4.dp),
        )
        BasicText(
            text = listOfNotNull(g.year.takeIf { it > 0 }?.toString(), if (g.show) "Show" else "Movie").joinToString(" · "),
            style = TextStyle(color = subtleColor, fontSize = if (tv) 12.sp else 11.sp),
            maxLines = 1,
        )
        val where = g.sources.groupingBy { if (it.kind == MediaServerBadge.SILO) "Silo" else EmbyClient.label(it.kind) }.eachCount()
            .entries.joinToString(" · ") { (k, n) -> if (n > 1) "$k ×$n" else k }
        BasicText(
            text = where,
            style = TextStyle(color = accent, fontSize = if (tv) 12.sp else 11.sp, fontWeight = FontWeight.Medium),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}
