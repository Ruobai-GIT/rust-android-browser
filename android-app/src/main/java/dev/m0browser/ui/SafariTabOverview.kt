package dev.m0browser.ui

import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.m0browser.BrowserUiState
import dev.m0browser.BrowserViewModel
import dev.m0browser.browser.core.TabInfoDto

@Composable
internal fun SafariTabOverview(
    state: BrowserUiState,
    model: BrowserViewModel,
    prefs: StartPreferences,
    onPrivatePreview: (Boolean) -> Unit,
) {
    var privateGroup by remember { mutableStateOf(state.selectedTab?.mode == 1u) }
    val tabs = state.tabs.filter { it.mode == if (privateGroup) 1u else 0u }
    var confirmClose by remember { mutableStateOf(false) }
    val previewChanged by rememberUpdatedState(onPrivatePreview)
    if (privateGroup) DisposableEffect(Unit) {
        previewChanged(true)
        onDispose { previewChanged(false) }
    }
    fun dismiss() {
        // The normal grid can also be opened while a private tab is selected underneath it.
        val needsStartPage = state.selectedTab == null || (!privateGroup && tabs.isEmpty())
        if (needsStartPage && !model.openNewTab(false)) return
        model.toggleTabsPanel(false)
    }
    fun newTab(isolated: Boolean = false) {
        if (model.openNewTab(privateGroup, newSessionGroup = isolated)) model.toggleTabsPanel(false)
    }
    BackHandler { dismiss() }
    SafariTheme(privateGroup) {
        val colors = MaterialTheme.colorScheme
        Column(Modifier.fillMaxSize().background(colors.background).safeDrawingPadding().testTag("tab_overview"),
            horizontalAlignment = Alignment.CenterHorizontally) {
            Row(Modifier.fillMaxWidth().padding(start = 21.dp, end = 12.dp, top = 10.dp, bottom = 4.dp),
                verticalAlignment = Alignment.CenterVertically) {
                Text(if (privateGroup) "无痕浏览" else "标签页", fontSize = 28.sp, fontWeight = FontWeight.Bold,
                    color = colors.onBackground, modifier = Modifier.weight(1f))
                if (privateGroup && tabs.isNotEmpty()) {
                    TextButton(onClick = { confirmClose = true }, modifier = Modifier.testTag("close_private")) {
                        Text("全部关闭", color = colors.error)
                    }
                }
            }
            Box(Modifier.weight(1f).widthIn(max = 780.dp).fillMaxWidth(), contentAlignment = Alignment.Center) {
                if (tabs.isEmpty()) {
                    Column(Modifier.padding(horizontal = 32.dp), horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Icon(if (privateGroup) SafariIcons.Private else SafariIcons.Tabs, null,
                            Modifier.size(51.dp), tint = colors.onSurfaceVariant)
                        Text(when {
                            privateGroup && !state.privateSupported -> "此设备的 WebView 暂不支持独立无痕配置"
                            privateGroup -> "没有无痕标签页"
                            else -> "没有普通标签页"
                        }, color = colors.onSurfaceVariant, fontSize = 17.sp, textAlign = TextAlign.Center)
                        if (!privateGroup || state.privateSupported) TextButton(onClick = { newTab() }) {
                            Text(if (privateGroup) "新建无痕标签页" else "新建标签页", fontSize = 17.sp)
                        }
                    }
                } else key(privateGroup) {
                    val selected = tabs.indexOfFirst { it.isSelected }.coerceAtLeast(0)
                    val grid = rememberLazyGridState(initialFirstVisibleItemIndex = selected - selected % 2)
                    LazyVerticalGrid(GridCells.Fixed(2), state = grid, modifier = Modifier.fillMaxSize(),
                        contentPadding = PaddingValues(16.dp), horizontalArrangement = Arrangement.spacedBy(15.dp),
                        verticalArrangement = Arrangement.spacedBy(18.dp)) {
                        items(tabs, key = { it.tabId }) { tab ->
                            TabCard(tab, model, prefs, onSelect = {
                                if (model.selectTab(tab.tabId)) model.toggleTabsPanel(false)
                            }, onClose = { model.closeTab(tab.tabId) }, onNew = { newTab(privateGroup) })
                        }
                    }
                }
            }
            if (privateGroup && (state.pendingCleanupCount > 0 || state.statusMessage?.contains("无痕") == true)) {
                Text(if (state.pendingCleanupCount > 0) state.privateStatusLabel else state.statusMessage.orEmpty(),
                    Modifier.padding(horizontal = 18.dp), fontSize = 13.sp, color = colors.onSurfaceVariant)
            }
            Row(Modifier.widthIn(max = 580.dp).fillMaxWidth().padding(horizontal = 8.dp, vertical = 9.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                CompositionLocalProvider(LocalContentColor provides colors.primary) {
                    GlyphButton(SafariIcons.Plus, if (privateGroup) "新建无痕标签页" else "新建标签页",
                        Modifier.testTag("overview_add"), enabled = !privateGroup || state.privateSupported, size = 26.dp) { newTab() }
                }
                SegmentPicker(listOf("普通 (" + state.tabs.count { it.mode == 0u } + ")", "无痕"),
                    if (privateGroup) 1 else 0, Modifier.weight(1f)) { privateGroup = it == 1 }
                TextButton(onClick = {
                    if (tabs.isEmpty() || tabs.any { it.isSelected }) dismiss()
                    else if (model.selectTab(tabs.last().tabId)) model.toggleTabsPanel(false)
                }, modifier = Modifier.testTag("tabs_done")) { Text("完成", fontSize = 17.sp, fontWeight = FontWeight.SemiBold) }
            }
        }
        if (confirmClose) AlertDialog(onDismissRequest = { confirmClose = false },
            title = { Text("关闭全部无痕标签页？") }, text = { Text("所有无痕会话都将结束，站点数据将进入清理流程。") },
            confirmButton = { TextButton(onClick = {
                confirmClose = false
                model.closeAllPrivateTabs()
                privateGroup = false
            }) { Text("全部关闭", color = colors.error) } },
            dismissButton = { TextButton(onClick = { confirmClose = false }) { Text("取消") } })
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun TabCard(tab: TabInfoDto, model: BrowserViewModel, prefs: StartPreferences,
    onSelect: () -> Unit, onClose: () -> Unit, onNew: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(18.dp)
    val privateMode = tab.mode == 1u
    val url = tab.confirmedUrl
    val name = tab.title.ifBlank { siteName(url).ifBlank { if (privateMode) "无痕浏览" else "起始页" } }
    val preview = model.previews.get(tab)
    var menu by remember { mutableStateOf(false) }
    var offset by remember { mutableFloatStateOf(0f) }
    var dragging by remember { mutableStateOf(false) }
    val x by animateFloatAsState(offset, tween(if (dragging) 0 else 170), label = "swipe")
    val scale by animateFloatAsState(if (tab.isSelected) 1f else .976f, tween(200), label = "selection")
    val close by rememberUpdatedState(onClose)
    Box(Modifier.graphicsLayer {
        scaleX = scale
        scaleY = scale
        translationX = x
        alpha = (1f - kotlin.math.abs(x) / size.width).coerceIn(.3f, 1f)
    }) {
        Column(Modifier.fillMaxWidth().aspectRatio(.77f).shadow(5.dp, shape).clip(shape)
            .background(colors.surface).then(if (tab.isSelected) Modifier.border(3.dp, colors.primary, shape) else Modifier)
            .testTag("tab_card_" + tab.tabId).pointerInput(tab.tabId) {
                detectHorizontalDragGestures(onDragStart = { dragging = true }, onDragCancel = { offset = 0f; dragging = false },
                    onDragEnd = {
                        if (kotlin.math.abs(offset) > size.width * .4f) close()
                        offset = 0f
                        dragging = false
                    }) { change, dx -> change.consume(); offset += dx }
            }.combinedClickable(onClick = onSelect, role = Role.Button, onLongClickLabel = "标签页选项", onLongClick = { menu = true })
            .padding(4.dp)) {
            Row(Modifier.fillMaxWidth().padding(start = 9.dp), verticalAlignment = Alignment.CenterVertically) {
                if (url.isNotBlank()) SiteIcon(url, 20.dp)
                else Icon(if (privateMode) SafariIcons.Private else SafariIcons.Tabs, null, Modifier.size(19.dp), colors.primary)
                Text(name, modifier = Modifier.weight(1f).padding(start = 7.dp), maxLines = 1,
                    overflow = TextOverflow.Ellipsis, fontSize = 13.sp, color = colors.onSurface, fontWeight = FontWeight.Medium)
                GlyphButton(SafariIcons.Close, "关闭标签页", Modifier.testTag("close_tab_" + tab.tabId), size = 16.dp, onClick = onClose)
            }
            Box(Modifier.fillMaxSize().clip(RoundedCornerShape(13.dp)).background(colors.surfaceVariant),
                contentAlignment = Alignment.Center) {
                when {
                    preview != null -> Image(preview.asImageBitmap(), null, Modifier.fillMaxSize().testTag("preview_" + tab.tabId),
                        contentScale = ContentScale.Crop, alignment = Alignment.TopCenter)
                    url.isNotBlank() -> SiteIcon(url, 48.dp)
                    privateMode -> Icon(SafariIcons.Private, null, Modifier.size(44.dp), tint = colors.onSurfaceVariant)
                    else -> {
                        StartBackground(prefs.wallpaper, Modifier.fillMaxSize())
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            if (prefs.favorites && prefs.suggestions) {
                                Suggested.forEach { SiteIcon(it.url, 26.dp) }
                            } else Icon(SafariIcons.Search, null, tint = colors.onSurfaceVariant)
                        }
                    }
                }
            }
        }
        DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
            DropdownMenuItem(text = { Text(if (privateMode) "新建独立无痕会话" else "新建标签页") },
                onClick = { menu = false; onNew() })
            DropdownMenuItem(text = { Text("关闭标签页", color = colors.error) }, onClick = { menu = false; onClose() })
        }
    }
}
