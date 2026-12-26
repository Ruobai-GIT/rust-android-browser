package dev.m0browser.ui

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.tween
import androidx.compose.animation.core.updateTransition
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.m0browser.BrowserUiState
import dev.m0browser.BrowserViewModel
import dev.m0browser.browser.core.BookmarkDto

@Composable
internal fun SafariLibrary(state: BrowserUiState, model: BrowserViewModel,
    onDismiss: () -> Unit, afterDismiss: (() -> Unit) -> Unit) {
    val colors = MaterialTheme.colorScheme
    val sections = listOf("bookmarks", "reading", "history")
    val current = sections.indexOf(state.libraryTab).coerceAtLeast(0)
    val privateMode = state.selectedTab?.mode == 1u
    var clearing by remember { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth().fillMaxHeight(.85f).testTag("library_sheet")) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            SegmentPicker(listOf("书签", "阅读列表", "历史记录"), current, Modifier.weight(1f)) {
                model.setLibraryTab(sections[it])
            }
            TextButton(onClick = onDismiss) { Text("完成", fontSize = 17.sp, fontWeight = FontWeight.SemiBold) }
        }
        val savedScroll = rememberLazyListState()
        val historyScroll = rememberLazyListState()
        val queueScroll = rememberLazyListState()
        val section = updateTransition(current, label = "library section")
        val moving = section.isRunning || section.currentState != section.targetState
        section.AnimatedContent(modifier = Modifier.weight(1f).fillMaxWidth().blockWhen(moving), transitionSpec = {
            val side = if (targetState < initialState) -1 else 1
            (fadeIn(tween(135, delayMillis = 55)) + slideInHorizontally(
                tween(SafariMotion.chromeMs, easing = SafariMotion.settle)) { side * it / 10 }) togetherWith
                (fadeOut(tween(105)) + slideOutHorizontally(tween(130)) { -side * it / 16 })
        }) { index ->
            LibraryContent(state, model, StartSection.entries[index + 1], listOf(savedScroll, queueScroll, historyScroll)[index],
                afterDismiss = afterDismiss)
        }
        HorizontalDivider()
        Row(Modifier.fillMaxWidth().padding(horizontal = 10.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween) {
            if (privateMode) {
                Text("无痕浏览中只读，历史记录来自普通标签页", Modifier.padding(12.dp), color = colors.onSurfaceVariant, fontSize = 14.sp)
            } else {
                TextButton(onClick = { clearing = true }, modifier = Modifier.testTag("clear_data")) { Text("清除浏览数据") }
                val url = state.activePage?.confirmedUrl
                if (current == 1 && url != null && state.readingList.none { it.url == url }) {
                    TextButton(onClick = { model.saveForReading(url) }) { Text("加入阅读列表") }
                } else if (current == 0 && url != null && state.bookmarks.none { it.url == url }) {
                    TextButton(onClick = { model.saveBookmark() }) { Text("添加当前页") }
                }
            }
        }
    }
    if (clearing && !privateMode) ClearDialog(onDismiss = { clearing = false }) { scope, include ->
        clearing = false
        afterDismiss { model.clearData(scope, include) }
    }
}

/** Shared data and row actions. Only an explicit page-menu invocation owns a sheet. */
@Composable
internal fun LibraryContent(
    state: BrowserUiState, model: BrowserViewModel, section: StartSection, scroll: LazyListState,
    modifier: Modifier = Modifier, onAdd: (() -> Unit)? = null, afterDismiss: (() -> Unit) -> Unit,
) {
    val inlinePage = onAdd != null
    val privateMode = state.selectedTab?.mode == 1u
    val colors = MaterialTheme.colorScheme
    var remove by remember { mutableStateOf<BookmarkDto?>(null) }
    var clearing by remember { mutableStateOf(false) }
    val empty = when (section) {
        StartSection.Bookmarks -> state.bookmarks.isEmpty()
        StartSection.Reading -> state.readingList.isEmpty()
        StartSection.History -> state.visits.isEmpty()
        StartSection.Home -> return
    }
    val insets = if (inlinePage) PaddingValues(top = 72.dp,
        bottom = 88.dp + WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()) else PaddingValues(10.dp)
    fun open(url: String) = afterDismiss { model.submitInput(url) }
    val row = if (inlinePage) Modifier.clip(RoundedCornerShape(17.dp)).background(colors.surface.copy(.95f)) else Modifier
    LazyColumn(modifier.fillMaxSize().testTag("content_" + section.tag), state = scroll, contentPadding = insets,
        verticalArrangement = Arrangement.spacedBy(if (inlinePage) 7.dp else 0.dp)) {
        if (inlinePage) item {
            Row(Modifier.fillMaxWidth().heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(section.title, Modifier.weight(1f), color = colors.onBackground,
                    fontWeight = FontWeight.Bold, fontSize = 27.sp)
                if (!privateMode && section == StartSection.Bookmarks && onAdd != null) {
                    GlyphButton(SafariIcons.Plus, "添加书签", Modifier.testTag("add_bookmark"), size = 21.dp, onClick = onAdd)
                } else if (!privateMode && section == StartSection.History) {
                    TextButton(onClick = { clearing = true }, modifier = Modifier.testTag("clear_data")) {
                        Text("清除浏览数据", fontSize = 15.sp)
                    }
                }
            }
        }
        if (empty) item {
            Column(Modifier.fillMaxWidth().fillParentMaxHeight(if (inlinePage) .80f else 1f).padding(horizontal = 20.dp),
                verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally) {
                Icon(section.icon, null, Modifier.size(44.dp), colors.onSurfaceVariant)
                Text(when (section) {
                    StartSection.Bookmarks -> "还没有书签"
                    StartSection.Reading -> "还没有稍后阅读的网页"
                    else -> "没有浏览记录"
                }, Modifier.padding(top = 12.dp), color = colors.onSurface, fontSize = 18.sp,
                    textAlign = TextAlign.Center, fontWeight = FontWeight.SemiBold)
                val hint = when {
                    privateMode -> null
                    section == StartSection.Reading -> "打开网页，点地址栏左侧的菜单，选择“加入阅读列表”。"
                    !inlinePage -> null
                    section == StartSection.Bookmarks -> "轻点右上角的加号，添加常用网站。"
                    else -> "在普通标签页中访问的网页会显示在这里。"
                }
                if (hint != null) Text(hint, Modifier.padding(top = 7.dp), fontSize = 15.sp,
                    color = colors.onSurfaceVariant, lineHeight = 21.sp, textAlign = TextAlign.Center)
            }
        } else when (section) {
            StartSection.Bookmarks -> items(state.bookmarks, key = { it.id }) { item ->
                SiteRow(item.title, item.url, { open(item.url) }, Modifier.animateItem().then(row)) {
                    if (!privateMode) GlyphButton(SafariIcons.Trash, "删除书签", Modifier.testTag("remove_" + item.id),
                        size = 19.dp) { remove = item }
                }
            }
            StartSection.Reading -> items(state.readingList, key = { it.url }) { item ->
                SiteRow(item.title, item.url, { open(item.url) }, Modifier.animateItem().then(row).testTag("reading_row")) {
                    if (!privateMode) GlyphButton(SafariIcons.Minus, "从阅读列表移除",
                        Modifier.testTag("remove_reading"), size = 20.dp) { model.removeFromReading(item.url) }
                }
            }
            StartSection.History -> items(state.visits, key = { it.navId }) { item ->
                SiteRow(item.title, item.url, { open(item.url) }, Modifier.animateItem().then(row))
            }
            StartSection.Home -> Unit
        }
    }
    if (!privateMode) remove?.let { item ->
        AlertDialog(onDismissRequest = { remove = null }, title = { Text("删除书签？") },
            text = { Text(item.title.ifBlank { item.url }) },
            confirmButton = { TextButton(onClick = { model.removeBookmark(item.id); remove = null }) {
                Text("删除", color = colors.error)
            } }, dismissButton = { TextButton(onClick = { remove = null }) { Text("取消") } })
    }
    if (clearing && !privateMode) ClearDialog(onDismiss = { clearing = false }) { scope, include ->
        clearing = false
        model.clearData(scope, include)
    }
}

@Composable
private fun ClearDialog(onDismiss: () -> Unit, onClear: (Int, Boolean) -> Unit) {
    var scope by remember { mutableIntStateOf(0) }
    var include by remember { mutableStateOf(false) }
    val choices = listOf("历史记录", "关闭并删除普通标签页", "历史记录及所有标签页", "全部书签")
    AlertDialog(onDismissRequest = onDismiss, title = { Text("清除浏览数据") }, text = {
        Column(Modifier.verticalScroll(rememberScrollState())) {
            choices.forEachIndexed { index, label ->
                SheetAction(label, if (scope == index) SafariIcons.Check else SafariIcons.Minus) { scope = index }
            }
            if (scope == 2) {
                Text("将结束所有无痕会话。普通网站的登录信息和站点数据会保留。")
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(include, onCheckedChange = { include = it })
                    Text("同时删除书签")
                }
            }
            Text("清除后无法恢复。", color = MaterialTheme.colorScheme.error)
        }
    }, confirmButton = { TextButton(onClick = { onClear(scope, scope == 2 && include) }) {
        Text("确认清除", color = MaterialTheme.colorScheme.error)
    } }, dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } })
}
