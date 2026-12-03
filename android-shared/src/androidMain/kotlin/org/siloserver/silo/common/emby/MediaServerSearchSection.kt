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
import org.json.JSONObject

/**
 * Silo+: the movies and shows that match a Silo search on every Emby and
 * Jellyfin server Silo+ is signed in to, one row per server. Shows nothing
 * when no server is connected. Opening a result opens it on its server.
 */
@Composable
fun MediaServerSearchSection(
    query: String,
    tv: Boolean,
    modifier: Modifier = Modifier,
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
                        val list = try {
                            EmbyClient.searchTitles(context, acc, q)
                        } catch (c: CancellationException) {
                            throw c
                        } catch (_: Throwable) {
                            emptyList()
                        }
                        results[acc.kind] = list
                    }
                }.awaitAll()
            }
        } finally {
            searching = false
        }
    }
    if (q.length < 2) return
    Column(modifier = modifier.fillMaxWidth().padding(top = 12.dp, bottom = 8.dp)) {
        accounts.forEach { acc ->
            val list = results[acc.kind]
            if (list == null && !searching) return@forEach
            if (list != null && list.isEmpty()) return@forEach
            Row(
                modifier = Modifier.padding(horizontal = horizontalPadding, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Image(
                    imageVector = MediaServerBadge.icon(acc.kind),
                    contentDescription = null,
                    colorFilter = ColorFilter.tint(accent),
                    modifier = Modifier.size(if (tv) 24.dp else 20.dp),
                )
                Spacer(Modifier.width(8.dp))
                BasicText(
                    text = "On ${EmbyClient.label(acc.kind)} · ${acc.serverName}" + if (list == null) "  (searching…)" else "",
                    style = TextStyle(color = textColor, fontSize = if (tv) 20.sp else 16.sp, fontWeight = FontWeight.Bold),
                )
            }
            if (list != null) {
                LazyRow(
                    horizontalArrangement = Arrangement.spacedBy(if (tv) 16.dp else 10.dp),
                    contentPadding = PaddingValues(horizontal = horizontalPadding + 4.dp, vertical = 8.dp),
                ) {
                    items(list, key = { it.optString("Id") }) { item ->
                        ServerCard(acc, item, tv, textColor, subtleColor, accent)
                    }
                }
            }
        }
    }
}

@Composable
private fun ServerCard(acc: EmbyClient.Account, item: JSONObject, tv: Boolean, textColor: Color, subtleColor: Color, accent: Color) {
    val context = LocalContext.current
    var focused by remember { mutableStateOf(false) }
    val shape = RoundedCornerShape(10.dp)
    val tag = item.optJSONObject("ImageTags")?.optString("Primary").orEmpty()
    Column(
        modifier = Modifier
            .width(if (tv) 132.dp else 108.dp)
            .scale(if (focused) 1.06f else 1f)
            .onFocusChanged { focused = it.isFocused }
            .clickable { EmbyActivity.open(context, acc.kind, item.optString("Id"), item.optString("Type")) },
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
                text = item.optString("Name"),
                style = TextStyle(color = subtleColor, fontSize = 12.sp),
                maxLines = 4,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(8.dp),
            )
            if (tag.isNotEmpty()) {
                AsyncImage(
                    model = EmbyClient.imageUrl(acc, item.optString("Id"), "Primary", tag),
                    contentDescription = item.optString("Name"),
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize(),
                )
            }
        }
        BasicText(
            text = item.optString("Name"),
            style = TextStyle(color = textColor, fontSize = if (tv) 14.sp else 12.sp, fontWeight = FontWeight.Bold),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(top = 4.dp),
        )
        val year = item.optInt("ProductionYear").takeIf { it > 0 }?.toString().orEmpty()
        val type = if (item.optString("Type") == "Series") "Show" else "Movie"
        BasicText(
            text = listOf(year, type).filter { it.isNotEmpty() }.joinToString(" · "),
            style = TextStyle(color = subtleColor, fontSize = if (tv) 12.sp else 11.sp),
            maxLines = 1,
        )
    }
}
