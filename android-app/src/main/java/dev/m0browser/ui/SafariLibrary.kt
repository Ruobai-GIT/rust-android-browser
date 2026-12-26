package dev.m0browser.ui

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.core.updateTransition
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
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
    var remove by remember { mutableStateOf<BookmarkDto?>(null) }
    var clearing by remember { mutableStateOf(false) }
    fun open(url: String) {
        afterDismiss { model.submitInput(url) }
    }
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
            val empty = when (index) {
                0 -> state.bookmarks.isEmpty()
                1 -> state.readingList.isEmpty()
                else -> state.visits.isEmpty()
            }
            if (empty) {
                Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.Center,
                    horizontalAlignment = Alignment.CenterHorizontally) {
                    Icon(listOf(SafariIcons.Book, SafariIcons.Reading, SafariIcons.History)[index], null,
                        Modifier.size(44.dp), colors.onSurfaceVariant)
                    Text(listOf("还没有书签", "还没有稍后阅读的网页", "没有浏览记录")[index],
                        Modifier.padding(top = 12.dp), color = colors.onSurfaceVariant)
                    if (index == 1 && !privateMode) Text("打开网页，点地址栏左侧的菜单，选择“加入阅读列表”。",
                        Modifier.padding(20.dp), fontSize = 14.sp, color = colors.onSurfaceVariant)
                }
            } else {
                LazyColumn(Modifier.fillMaxSize(), state = listOf(savedScroll, queueScroll, historyScroll)[index],
                    contentPadding = PaddingValues(10.dp)) {
                    if (index == 0) items(state.bookmarks, key = { it.id }) { item ->
                        SiteRow(item.title, item.url, { open(item.url) },
                            Modifier.animateItem(placementSpec = spring(dampingRatio = .92f, stiffness = 420f))) {
                            if (!privateMode) GlyphButton(SafariIcons.Trash, "删除书签", Modifier.testTag("remove_" + item.id),
                                size = 19.dp) { remove = item }
                        }
                    } else if (index == 1) items(state.readingList, key = { it.url }) { item ->
                        SiteRow(item.title, item.url, { open(item.url) }, Modifier.animateItem().testTag("reading_row")) {
                            if (!privateMode) GlyphButton(SafariIcons.Minus, "从阅读列表移除",
                                Modifier.testTag("remove_reading"), size = 20.dp) { model.removeFromReading(item.url) }
                        }
                    } else items(state.visits, key = { it.navId }) { item ->
                        SiteRow(item.title, item.url, { open(item.url) },
                            Modifier.animateItem(placementSpec = spring(dampingRatio = .92f, stiffness = 420f)))
                    }
                }
            }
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
    if (!privateMode) remove?.let { item ->
        AlertDialog(onDismissRequest = { remove = null }, title = { Text("删除书签？") },
            text = { Text(item.title.ifBlank { item.url }) },
            confirmButton = { TextButton(onClick = { model.removeBookmark(item.id); remove = null }) {
                Text("删除", color = colors.error)
            } }, dismissButton = { TextButton(onClick = { remove = null }) { Text("取消") } })
    }
    if (clearing && !privateMode) ClearDialog(onDismiss = { clearing = false }) { scope, include ->
        clearing = false
        afterDismiss { model.clearData(scope, include) }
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
