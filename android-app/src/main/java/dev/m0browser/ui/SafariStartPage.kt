package dev.m0browser.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.m0browser.BrowserUiState
import dev.m0browser.BrowserViewModel

internal data class Site(val title: String, val url: String)

internal val Suggested = listOf(
    Site("Google", "https://www.google.com/"), Site("百度", "https://www.baidu.com/"), Site("GitHub", "https://github.com/"),
)

@Composable
internal fun SafariStartPage(state: BrowserUiState, model: BrowserViewModel, prefs: StartPreferences, edit: () -> Unit) {
    val favorites = remember(state.bookmarks, prefs.suggestions) {
        val pinned = state.bookmarks.map { Site(it.title.ifBlank { siteName(it.url) }, it.url) }
        (pinned + if (prefs.suggestions) Suggested else emptyList()).distinctBy { it.url }.take(11)
    }
    val frequent = remember(state.visits) {
        state.visits.groupBy { siteName(it.url) }.values.filter { it.size >= 2 }
            .sortedByDescending { it.size }.take(2).map { it.first() }
    }
    val recent = remember(state.visits) { state.visits.distinctBy { it.url }.take(5) }
    var editingFavorite by remember { mutableStateOf(false) }
    val colors = MaterialTheme.colorScheme
    BoxWithConstraints(Modifier.fillMaxSize().testTag("start_page"), contentAlignment = Alignment.TopCenter) {
        val columns = when {
            maxWidth >= 620.dp -> 6
            maxWidth < 335.dp -> 3
            else -> 4
        }
        // Keep the first row anchored when the IME eats into the available content height.
        val top = if (LocalConfiguration.current.screenHeightDp < 560) 8.dp else 46.dp
        LazyColumn(Modifier.widthIn(max = 684.dp).fillMaxSize().padding(horizontal = 19.dp),
            horizontalAlignment = Alignment.CenterHorizontally) {
            item { Spacer(Modifier.height(top)) }
            if (prefs.favorites) {
                item {
                    SectionTitle("收藏夹")
                    val tiles = favorites + listOf(null)
                    tiles.chunked(columns).forEach { row ->
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
                            row.forEach { site ->
                                Column(
                                    Modifier.weight(1f).clip(RoundedCornerShape(16.dp))
                                        .then(if (site == null) Modifier.testTag("add_favorite") else Modifier).safariTap {
                                        if (site == null) editingFavorite = true else model.submitInput(site.url)
                                    }.padding(vertical = 7.dp, horizontal = 2.dp),
                                    horizontalAlignment = Alignment.CenterHorizontally,
                                ) {
                                    if (site == null) {
                                        Box(Modifier.size(58.dp).background(colors.surface.copy(.68f), RoundedCornerShape(16.dp)),
                                            contentAlignment = Alignment.Center) {
                                            Icon(SafariIcons.Plus, null, Modifier.size(26.dp), colors.primary)
                                        }
                                    } else {
                                        SiteIcon(site.url, 58.dp)
                                    }
                                    Text(site?.title ?: "添加", color = colors.onBackground, maxLines = 1, overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.padding(top = 7.dp), fontSize = 13.sp, fontWeight = FontWeight.Medium)
                                }
                            }
                            repeat(columns - row.size) { Spacer(Modifier.weight(1f)) }
                        }
                    }
                }
            }
            if (prefs.frequent && frequent.isNotEmpty()) {
                item {
                    SectionTitle("经常访问")
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        frequent.forEach { visit ->
                            val tab = state.tabs.firstOrNull { it.mode == 0u && it.confirmedUrl == visit.url }
                            val preview = tab?.let { model.previews.get(it) }
                            Column(Modifier.weight(1f).clip(RoundedCornerShape(16.dp)).background(colors.surface.copy(.95f))
                                .safariTap { model.submitInput(visit.url) }) {
                                Box(Modifier.fillMaxWidth().height(86.dp).background(colors.surfaceVariant.copy(.65f)),
                                    contentAlignment = Alignment.Center) {
                                    if (preview == null) SiteIcon(visit.url, 44.dp)
                                    else Image(preview.asImageBitmap(), null, Modifier.fillMaxSize(), alignment = Alignment.TopCenter,
                                        contentScale = ContentScale.Crop)
                                }
                                Text(siteName(visit.url), color = colors.onSurface, fontSize = 14.sp, fontWeight = FontWeight.Medium,
                                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp), maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                        }
                        if (frequent.size == 1) Spacer(Modifier.weight(1f))
                    }
                }
            }
            if (prefs.recent && recent.isNotEmpty()) {
                item {
                    SectionTitle("最近访问")
                    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(19.dp)).background(colors.surface.copy(.95f))) {
                        recent.forEachIndexed { index, visit ->
                            if (index > 0) HorizontalDivider(Modifier.padding(start = 60.dp), thickness = .5.dp)
                            SiteRow(visit.title, visit.url, onOpen = { model.submitInput(visit.url) })
                        }
                    }
                }
            }
            item {
                Surface(modifier = Modifier.padding(vertical = 26.dp), shape = CircleShape,
                    color = colors.surface.copy(.80f), contentColor = colors.onSurface) {
                    Row(Modifier.testTag("edit_start").safariTap(onClick = edit).padding(horizontal = 20.dp, vertical = 12.dp),
                        horizontalArrangement = Arrangement.spacedBy(7.dp), verticalAlignment = Alignment.CenterVertically) {
                        Icon(SafariIcons.Sliders, null, Modifier.size(16.dp))
                        Text("编辑起始页", fontSize = 14.sp, fontWeight = FontWeight.Medium)
                    }
                }
            }
        }
    }
    if (editingFavorite) AddFavoriteDialog(model, onDismiss = { editingFavorite = false })
}

@Composable
private fun SectionTitle(title: String) {
    Text(title, fontWeight = FontWeight.Bold, fontSize = 23.sp, color = MaterialTheme.colorScheme.onBackground,
        modifier = Modifier.fillMaxWidth().padding(start = 4.dp, top = 18.dp, bottom = 11.dp))
}

@Composable
internal fun SiteRow(title: String, url: String, onOpen: () -> Unit, modifier: Modifier = Modifier, trailing: @Composable () -> Unit = {}) {
    val colors = MaterialTheme.colorScheme
    val host = siteName(url)
    Row(modifier.fillMaxWidth().safariTap(onClick = onOpen).padding(horizontal = 14.dp, vertical = 11.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        SiteIcon(url, 34.dp)
        Column(Modifier.weight(1f)) {
            Text(title.ifBlank { host }, maxLines = 1, overflow = TextOverflow.Ellipsis,
                color = colors.onSurface, fontSize = 16.sp, fontWeight = FontWeight.Medium)
            Text(if (title.isBlank() || title == host) url else host, maxLines = 1,
                overflow = TextOverflow.Ellipsis, fontSize = 13.sp, color = colors.onSurfaceVariant)
        }
        trailing()
    }
}

@Composable
internal fun SiteIcon(url: String, size: Dp) {
    val name = siteName(url)
    val shape = RoundedCornerShape(27)
    val side = size * .63f
    val tint = when (name) {
        "google.com", "baidu.com" -> Color.White
        "github.com" -> Color(0xFF191A20)
        else -> Color.hsl((name.hashCode() and 0x7fffffff) % 360f, .56f, .38f)
    }
    Box(Modifier.size(size).shadow(if (size > 40.dp) 5.dp else 0.dp, shape).background(tint, shape),
        contentAlignment = Alignment.Center) {
        when (name) {
            "google.com" -> Canvas(Modifier.size(side)) {
                val w = this.size.width
                val style = Stroke(w * .19f)
                val bounds = Size(w * .8f, w * .8f)
                val start = Offset(w * .1f, w * .1f)
                fun arc(color: Long, from: Float, degrees: Float) = drawArc(Color(color), from, degrees, false, start, bounds, style = style)
                arc(0xFFEA4335, 205f, 111f)
                arc(0xFFFBBC05, 145f, 61f)
                arc(0xFF34A853, 49f, 100f)
                arc(0xFF4285F4, -5f, 55f)
                drawRect(Color(0xFF4285F4), Offset(w * .51f, w * .42f), Size(w * .48f, w * .18f))
            }
            "baidu.com" -> Box(Modifier.size(side), contentAlignment = Alignment.BottomCenter) {
                Canvas(Modifier.fillMaxSize()) {
                    val w = this.size.width
                    val blue = Color(0xFF2932E1)
                    drawOval(blue, Offset(.12f * w, .41f * w), Size(.76f * w, .57f * w))
                    listOf(.12f to .32f, .36f to .15f, .64f to .13f, .88f to .32f).forEach { (x, y) ->
                        drawOval(blue, Offset((x - .105f) * w, (y - .135f) * w), Size(w * .21f, w * .29f))
                    }
                }
                Text("du", fontSize = (size.value * .23f).sp, lineHeight = (size.value * .28f).sp,
                    fontWeight = FontWeight.Bold, color = Color.White)
            }
            "github.com" -> {
                val cat = remember { PathParser().parsePathString(
                    "M12 0.8A11.3 11.3 0 0 0 8.5 22.8C9 23 9.2 22.6 9.2 22.3V20.2C6.1 20.9 5.5 18.9 5.5 18.9C5 17.6 4.2 17.3 4.2 17.3C3.2 16.6 4.3 16.6 4.3 16.6C5.4 16.7 6 17.8 6 17.8C7 19.5 8.6 19 9.3 18.7C9.4 18 9.7 17.5 10.1 17.2C7.6 16.9 4.9 16 4.9 11.6C4.9 10.4 5.4 9.3 6.1 8.5C6 8.2 5.6 7.1 6.3 5.5C6.3 5.5 7.2 5.2 9.4 6.6Q12 5.9 14.6 6.6C16.8 5.2 17.7 5.5 17.7 5.5C18.4 7.1 18 8.2 17.9 8.5C18.6 9.3 19.1 10.4 19.1 11.6C19.1 16 16.4 16.9 13.9 17.2C14.4 17.6 14.7 18.3 14.7 19.4V22.3C14.7 22.6 15 23 15.5 22.8A11.3 11.3 0 0 0 12 0.8Z",
                ).toPath() }
                Canvas(Modifier.size(size * .69f)) {
                    val scale = this.size.width / 24f
                    drawContext.canvas.save()
                    drawContext.canvas.scale(scale, scale)
                    drawPath(cat, Color.White)
                    drawContext.canvas.restore()
                }
            }
            else -> Text(name.firstOrNull()?.uppercase() ?: "·", fontSize = (size.value * .48f).sp,
                color = Color.White, fontWeight = FontWeight.SemiBold, maxLines = 1)
        }
    }
}

@Composable
private fun AddFavoriteDialog(model: BrowserViewModel, onDismiss: () -> Unit) {
    var title by remember { mutableStateOf("") }
    var url by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    AlertDialog(onDismissRequest = onDismiss, title = { Text("添加到收藏夹") }, text = {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            OutlinedTextField(title, { title = it }, singleLine = true, label = { Text("名称（可选）") })
            OutlinedTextField(url, { url = it; error = null }, modifier = Modifier.testTag("favorite_url"),
                label = { Text("网址") }, singleLine = true, isError = error != null,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, autoCorrectEnabled = false))
            error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        }
    }, confirmButton = {
        TextButton(enabled = url.isNotBlank(), onClick = {
            if (model.addFavorite(url.trim(), title.trim())) onDismiss()
            else error = model.uiState.value.statusMessage ?: "无法保存书签"
        }) { Text("添加") }
    }, dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } })
}

@Composable
internal fun SafariPrivatePage(onNewGroup: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Column(Modifier.fillMaxWidth().widthIn(max = 440.dp).padding(horizontal = 34.dp, vertical = 22.dp),
        horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(14.dp)) {
        Box(Modifier.size(78.dp).background(Color.White.copy(.1f), CircleShape), contentAlignment = Alignment.Center) {
            Icon(SafariIcons.Private, null, Modifier.size(51.dp), colors.onSurface)
        }
        Text("无痕浏览", fontWeight = FontWeight.Bold, fontSize = 26.sp, color = colors.onSurface)
        Text("此会话的浏览记录不会保存。关闭组内所有标签页后，浏览器会清理该会话的站点数据。",
            color = colors.onSurfaceVariant, fontSize = 16.sp, lineHeight = 24.sp, textAlign = TextAlign.Center)
        TextButton(onClick = onNewGroup) { Text("新建独立无痕会话", fontSize = 16.sp) }
    }
}
