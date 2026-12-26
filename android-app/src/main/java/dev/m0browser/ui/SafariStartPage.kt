package dev.m0browser.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.updateTransition
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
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
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.m0browser.BrowserUiState
import dev.m0browser.BrowserViewModel

internal data class Site(val title: String, val url: String)

internal val Suggested = listOf(
    Site("Apple", "https://www.apple.com/"), Site("iCloud", "https://www.icloud.com/"),
    Site("百度", "https://www.baidu.com/"), Site("搜狗", "https://www.sogou.com/"),
    Site("Google", "https://www.google.com/"), Site("Bing", "https://www.bing.com/"),
    Site("GitHub", "https://github.com/"), Site("新浪网", "https://www.sina.com.cn/"),
)

@Composable
internal fun startFavorites(state: BrowserUiState, prefs: StartPreferences): List<Site> =
    remember(state.bookmarks, prefs.suggestions) {
        val pinned = state.bookmarks.map { Site(it.title.ifBlank { siteName(it.url) }, it.url) }
        (pinned + if (prefs.suggestions) Suggested else emptyList()).distinctBy { it.url }.take(if (pinned.size > 8) 12 else 8)
    }

@Composable
internal fun SafariStartPage(state: BrowserUiState, model: BrowserViewModel, prefs: StartPreferences,
    section: StartSection, onSelect: (StartSection) -> Unit, edit: () -> Unit) {
    var editingFavorite by remember { mutableStateOf(false) }
    val colors = MaterialTheme.colorScheme
    val scrolls = StartSection.entries.map { rememberLazyListState() }
    val transition = updateTransition(section, label = "start section")
    val moving = transition.isRunning || transition.currentState != transition.targetState
    val direction = if (LocalLayoutDirection.current == LayoutDirection.Ltr) 1 else -1
    BoxWithConstraints(Modifier.fillMaxSize().testTag("start_page"), contentAlignment = Alignment.TopCenter) {
        val columns = if (maxWidth < 295.dp) 3 else 4
        val margin = (maxWidth * .043f).coerceIn(12.dp, 22.dp)
        val tileSize = (((maxWidth - margin * 2) / columns) * .805f).coerceIn(48.dp, 80.dp)
        val width = Modifier.widthIn(max = 568.dp).fillMaxWidth().padding(horizontal = margin)
        // Move only the two pages involved. A jump from Home to History never visits
        // the intermediate sections. Both pages use exactly the same displacement curve.
        transition.AnimatedContent(modifier = Modifier.fillMaxSize().blockWhen(moving), transitionSpec = {
            val sign = if (targetState > initialState) direction else -direction
            val duration = tween<androidx.compose.ui.unit.IntOffset>(SafariMotion.sectionMs, easing = SafariMotion.section)
            (slideInHorizontally(duration) { sign * it } togetherWith
                slideOutHorizontally(duration) { -sign * it }).using(null)
        }) { target ->
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
                val scroll = scrolls[target.ordinal]
                if (target == StartSection.Home) {
                    HomeContent(state, model, prefs, width, scroll, columns, tileSize, edit, { editingFavorite = true })
                } else {
                    LibraryContent(state, model, target, scroll, width, onAdd = { editingFavorite = true }) { it() }
                }
            }
        }
        val base = colors.background
        val clear = base.copy(alpha = 0f)
        Box(Modifier.align(Alignment.BottomCenter).fillMaxWidth().imePadding()
            .background(Brush.verticalGradient(0f to clear, .42f to base.copy(.74f), .75f to base.copy(.96f), 1f to base))
            .navigationBarsPadding().height(101.dp))
        if (scrolls[section.ordinal].canScrollBackward || scrolls[transition.currentState.ordinal].canScrollBackward) {
            Box(Modifier.fillMaxWidth().height(73.dp)
                .background(Brush.verticalGradient(0f to base.copy(.97f), .55f to base.copy(.75f), 1f to clear)))
        }
        StartSectionPicker(section, width.padding(top = 6.dp), onSelect)
    }
    if (editingFavorite) AddFavoriteDialog(model, onDismiss = { editingFavorite = false })
}

@Composable
private fun HomeContent(
    state: BrowserUiState, model: BrowserViewModel, prefs: StartPreferences, width: Modifier,
    scroll: LazyListState, columns: Int, tileSize: Dp, edit: () -> Unit, onAdd: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val favorites = startFavorites(state, prefs)
    val frequent = remember(state.visits) {
        state.visits.groupBy { siteName(it.url) }.values.filter { it.size >= 2 }
            .sortedByDescending { it.size }.take(2).map { it.first() }
    }
    val recent = remember(state.visits) { state.visits.distinctBy { it.url }.take(5) }
    LazyColumn(width.fillMaxSize().testTag("start_content"), state = scroll,
        contentPadding = PaddingValues(top = 76.dp, bottom = 88.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        item(key = "intro") {
            AnimatedVisibility(prefs.intro, modifier = Modifier.blockWhen(!prefs.intro), exit = fadeOut(tween(115)) +
                shrinkVertically(tween(240, easing = SafariMotion.settle), shrinkTowards = Alignment.Top)) {
                StartIntroduction(edit) { prefs.intro = false; prefs.save() }
            }
        }
        if (prefs.favorites) {
            item(key = "favorites") {
                Row(Modifier.fillMaxWidth().padding(top = if (prefs.intro) 19.dp else 0.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    Text("个人收藏", fontWeight = FontWeight.Bold, fontSize = 20.sp,
                        modifier = Modifier.weight(1f), color = colors.onBackground)
                    GlyphButton(SafariIcons.Plus, "添加个人收藏", Modifier.testTag("add_favorite"), size = 18.dp, onClick = onAdd)
                }
                if (favorites.isEmpty()) {
                    Text("轻点加号添加常用网站", color = colors.onSurfaceVariant, fontSize = 15.sp,
                        modifier = Modifier.fillMaxWidth().padding(bottom = 12.dp))
                }
                favorites.chunked(columns).forEach { row ->
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        row.forEach { site ->
                            Column(Modifier.width(tileSize).clip(RoundedCornerShape(16.dp)).testTag("favorite_tile")
                                .safariTap { model.submitInput(site.url) }.padding(bottom = 12.dp),
                                horizontalAlignment = Alignment.CenterHorizontally) {
                                SiteIcon(site.url, tileSize)
                                Text(site.title, color = colors.onBackground, maxLines = 1, overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.padding(top = 6.dp), fontSize = 13.sp, lineHeight = 18.sp,
                                    fontWeight = FontWeight.Medium)
                            }
                        }
                        repeat(columns - row.size) { Spacer(Modifier.width(tileSize)) }
                    }
                }
            }
        }
        if (prefs.privacy) item(key = "privacy") {
            SectionTitle("隐私报告")
            Row(Modifier.fillMaxWidth().background(colors.surface.copy(.96f), RoundedCornerShape(20.dp))
                .padding(horizontal = 18.dp, vertical = 16.dp), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                Icon(SafariIcons.Shield, null, Modifier.size(23.dp), colors.onSurface)
                Text("网页无法直接读取本机文件。HTTPS 页面会阻止加载不安全的 HTTP 内容。",
                    color = colors.onSurface, fontSize = 15.sp, lineHeight = 21.sp)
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
        item { Spacer(Modifier.navigationBarsPadding()) }
    }
}

@Composable
private fun SectionTitle(title: String) {
    Text(title, fontWeight = FontWeight.Bold, fontSize = 20.sp, color = MaterialTheme.colorScheme.onBackground,
        modifier = Modifier.fillMaxWidth().padding(top = 18.dp, bottom = 11.dp))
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
        "google.com", "baidu.com", "icloud.com", "bing.com", "apple.com", "sina.com.cn" -> Color(0xFFF8F8FA)
        "sogou.com" -> Color(0xFFC05512)
        "github.com" -> Color(0xFF191A20)
        else -> Color.hsl((name.hashCode() and 0x7fffffff) % 360f, .56f, .38f)
    }
    Box(Modifier.size(size).shadow(if (size > 40.dp) 5.dp else 0.dp, shape).background(tint, shape),
        contentAlignment = Alignment.Center) {
        when (name) {
            "apple.com", "icloud.com", "bing.com", "sina.com.cn" -> SuggestedIcon(name, side)
            "sogou.com" -> Text("搜", fontSize = (size.value * .55f).sp, color = Color.White, maxLines = 1)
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
