package dev.m0browser.ui

import android.content.ActivityNotFoundException
import android.content.Intent
import android.widget.Toast
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.m0browser.BrowserUiState
import dev.m0browser.BrowserViewModel
import dev.m0browser.browser.NavigationSecurityPolicy

@Composable
internal fun SafariToolbar(state: BrowserUiState, model: BrowserViewModel) {
    val tab = state.selectedTab
    val privateMode = tab?.mode == 1u
    val url = state.activePage?.confirmedUrl
    val context = LocalContext.current
    val count = state.tabs.count { it.mode == tab?.mode }
    val colors = MaterialTheme.colorScheme
    CompositionLocalProvider(LocalContentColor provides colors.primary) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 14.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            GlyphButton(SafariIcons.Back, "后退", Modifier.testTag("back"), state.canGoBack) { model.back() }
            GlyphButton(SafariIcons.Forward, "前进", Modifier.testTag("forward"), state.canGoForward) { model.forward() }
            GlyphButton(SafariIcons.Share, "分享网页", Modifier.testTag("share"),
                enabled = url != null, size = 25.dp) {
                val send = Intent(Intent.ACTION_SEND).apply {
                    type = "text/plain"
                    putExtra(Intent.EXTRA_TEXT, url)
                }
                try {
                    context.startActivity(Intent.createChooser(send, "分享网页"))
                } catch (_: ActivityNotFoundException) {
                    Toast.makeText(context, "找不到可分享的应用", Toast.LENGTH_SHORT).show()
                }
            }
            GlyphButton(SafariIcons.Book, "书签与历史记录", Modifier.testTag("library"), size = 26.dp) {
                model.toggleLibraryPanel(true)
            }
            val interaction = remember { MutableInteractionSource() }
            IconButton(onClick = { model.toggleTabsPanel(true) }, interactionSource = interaction, modifier = Modifier.testTag("tabs_button")
                .semantics { contentDescription = if (privateMode) "$count 个无痕标签页" else "$count 个标签页" }) {
                Box(Modifier.pressFeedback(interaction, .84f), contentAlignment = Alignment.Center) {
                    Icon(SafariIcons.Tabs, null, Modifier.size(26.dp))
                    key(privateMode) {
                        AnimatedContent(count, modifier = Modifier.padding(start = 5.dp, top = 5.dp),
                            transitionSpec = {
                                val sign = if (targetState > initialState) 1 else -1
                                (slideInVertically(tween(190, easing = SafariMotion.settle)) { sign * it } +
                                    fadeIn(tween(120))) togetherWith
                                    (slideOutVertically(tween(130)) { -sign * it } + fadeOut(tween(90)))
                            }, label = "tab count") { number ->
                            Text(if (number > 99) "99+" else number.toString(), fontWeight = FontWeight.SemiBold,
                                fontSize = if (number > 9) 9.sp else 11.sp, lineHeight = 12.sp)
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun WideTabStrip(state: BrowserUiState, model: BrowserViewModel) {
    val colors = MaterialTheme.colorScheme
    val mode = state.selectedTab?.mode
    Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Row(Modifier.weight(1f).horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(5.dp)) {
            state.tabs.filter { it.mode == mode }.forEach { tab ->
                val shape = RoundedCornerShape(14.dp)
                val fill by animateColorAsState(if (tab.isSelected) colors.surface else colors.surfaceVariant,
                    tween(180), label = "active tab")
                Box(Modifier.widthIn(100.dp, 192.dp).clip(shape).background(fill)
                    .safariTap { model.selectTab(tab.tabId) }.heightIn(min = 44.dp).padding(horizontal = 14.dp),
                    contentAlignment = Alignment.Center) {
                    Text(tab.title.ifBlank { siteName(tab.confirmedUrl).ifBlank { "起始页" } },
                        maxLines = 1, overflow = TextOverflow.Ellipsis, fontSize = 14.sp,
                        color = if (tab.isSelected) colors.primary else colors.onSurfaceVariant)
                }
            }
        }
        GlyphButton(SafariIcons.Plus, "新建标签页") { model.openNewTab(mode == 1u) }
    }
}

@Composable
internal fun SheetAction(
    label: String,
    icon: ImageVector,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    destructive: Boolean = false,
    onClick: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val tint = when {
        !enabled -> colors.onSurfaceVariant
        destructive -> colors.error
        else -> colors.onSurface
    }
    Row(modifier.fillMaxWidth().clickable(enabled = enabled, onClick = onClick).heightIn(min = 54.dp)
        .padding(horizontal = 18.dp, vertical = 10.dp),
        horizontalArrangement = Arrangement.spacedBy(15.dp), verticalAlignment = Alignment.CenterVertically) {
        Icon(icon, null, Modifier.size(22.dp), tint)
        Text(label, fontSize = 17.sp, color = tint)
    }
}

@Composable
internal fun PageMenu(state: BrowserUiState, model: BrowserViewModel, afterDismiss: (() -> Unit) -> Unit, onEditStart: () -> Unit) {
    val tab = state.selectedTab
    val url = tab?.confirmedUrl.orEmpty()
    val privateMode = tab?.mode == 1u
    val view = model.selectedView()?.webView
    val colors = MaterialTheme.colorScheme
    val bookmark = state.bookmarks.firstOrNull { it.url == url }
    Column(Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 8.dp)) {
        if (url.isNotBlank()) {
            Text(siteName(url), fontSize = 20.sp, fontWeight = FontWeight.SemiBold,
                modifier = Modifier.padding(horizontal = 18.dp), maxLines = 2, overflow = TextOverflow.Ellipsis)
            Text(state.pageError ?: when {
                state.paused -> "页面已暂停"
                tab?.loading == true -> "正在加载…"
                NavigationSecurityPolicy.isHttp(url) -> "HTTP 明文连接（不安全）"
                state.showSecureConnection -> "HTTPS 加密连接"
                else -> ""
            }, color = if (NavigationSecurityPolicy.isHttp(url) || state.pageError != null) colors.error else colors.onSurfaceVariant,
                fontSize = 14.sp, modifier = Modifier.padding(horizontal = 18.dp, vertical = 4.dp))
            if (view != null) {
                var zoom by remember(view) { mutableIntStateOf(view.settings.textZoom) }
                Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp), horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically) {
                    GlyphButton(SafariIcons.Minus, "缩小文字", enabled = zoom > 50) {
                        zoom = (zoom - 10).coerceAtLeast(50)
                        view.settings.textZoom = zoom
                    }
                    TextButton(onClick = { zoom = 100; view.settings.textZoom = 100 }) { Text("文字大小  $zoom%") }
                    GlyphButton(SafariIcons.Plus, "放大文字", enabled = zoom < 200) {
                        zoom = (zoom + 10).coerceAtMost(200)
                        view.settings.textZoom = zoom
                    }
                }
            }
            HorizontalDivider()
            if (!privateMode && state.activePage != null) {
                var stay by remember(url) { androidx.compose.runtime.mutableStateOf(model.keepLinksOnWeb(url)) }
                SheetAction(if (stay) "已禁止此网站打开 App" else "打开 App 前询问",
                    if (stay) SafariIcons.Lock else SafariIcons.OpenApp, Modifier.testTag("site_app_links")) {
                    stay = !stay
                    model.setKeepLinksOnWeb(url, stay)
                }
            }
            if (!privateMode && state.pageError == null) {
                SheetAction(if (bookmark == null) "添加到收藏夹" else "已在收藏夹中",
                    if (bookmark == null) SafariIcons.Bookmark else SafariIcons.Check,
                    Modifier.testTag("save_bookmark"), enabled = state.activePage != null && bookmark == null) {
                    model.saveBookmark()
                    afterDismiss { }
                }
            }
        } else if (!privateMode) {
            SheetAction("编辑起始页", SafariIcons.Sliders, Modifier.testTag("menu_edit_start"), onClick = onEditStart)
        }
        SheetAction("下载项目", SafariIcons.Download, Modifier.testTag("menu_downloads"), onClick = model::openDownloads)
        SheetAction("新建标签页", SafariIcons.Plus, Modifier.testTag("new_normal_button")) {
            afterDismiss { model.openNewTab(false) }
        }
        SheetAction("新建无痕标签页", SafariIcons.Private, Modifier.testTag("new_private_button")) {
            afterDismiss { model.openNewTab(true) }
        }
        if (privateMode) {
            SheetAction("新建独立无痕会话", SafariIcons.Lock, Modifier.testTag("new_private_group")) {
                afterDismiss { model.openNewTab(true, newSessionGroup = true) }
            }
        }
    }
}
