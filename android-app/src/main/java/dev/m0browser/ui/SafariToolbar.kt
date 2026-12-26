package dev.m0browser.ui

import android.content.ActivityNotFoundException
import android.content.Intent
import android.widget.Toast
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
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
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import dev.m0browser.BrowserUiState
import dev.m0browser.BrowserViewModel
import dev.m0browser.browser.NavigationSecurityPolicy

@Composable
internal fun PageActions(state: BrowserUiState, model: BrowserViewModel, afterDismiss: (() -> Unit) -> Unit) {
    val url = state.activePage?.confirmedUrl
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val colors = MaterialTheme.colorScheme
    CompositionLocalProvider(LocalContentColor provides colors.primary) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 6.dp, vertical = 3.dp),
            horizontalArrangement = Arrangement.SpaceEvenly, verticalAlignment = Alignment.CenterVertically) {
            GlyphButton(SafariIcons.Forward, "前进", Modifier.testTag("forward"), state.canGoForward) {
                afterDismiss { model.forward() }
            }
            GlyphButton(SafariIcons.Share, "分享网页", Modifier.testTag("share"), enabled = url != null) {
                val send = Intent(Intent.ACTION_SEND).apply {
                    type = "text/plain"
                    putExtra(Intent.EXTRA_TEXT, url)
                }
                afterDismiss {
                    if (!lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) return@afterDismiss
                    try {
                        context.startActivity(Intent.createChooser(send, "分享网页"))
                    } catch (_: ActivityNotFoundException) {
                        Toast.makeText(context, "找不到可分享的应用", Toast.LENGTH_SHORT).show()
                    }
                }
            }
            GlyphButton(SafariIcons.Book, "书签与历史记录", Modifier.testTag("menu_library")) {
                model.openLibrary("bookmarks")
            }
            GlyphButton(SafariIcons.Reload, "重新加载", Modifier.testTag("menu_reload"),
                enabled = state.selectedTab?.confirmedUrl?.isNotBlank() == true && state.selectedTab?.loading == false) {
                afterDismiss { model.reload() }
            }
        }
    }
}

@Composable
internal fun WideTabStrip(state: BrowserUiState, model: BrowserViewModel, sections: StartSections) {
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
                    Text(sections.title(tab),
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
internal fun PageMenu(state: BrowserUiState, model: BrowserViewModel, afterDismiss: (() -> Unit) -> Unit,
    footerRaised: Boolean, toggleFooter: () -> Unit, onEditStart: () -> Unit) {
    val tab = state.selectedTab
    val url = tab?.confirmedUrl.orEmpty()
    val privateMode = tab?.mode == 1u
    val view = model.selectedView()?.webView
    val colors = MaterialTheme.colorScheme
    val bookmark = state.bookmarks.firstOrNull { it.url == url }
    Column(Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 8.dp)) {
        PageActions(state, model, afterDismiss)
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
            if (view != null && state.activePage != null) {
                SheetAction(if (footerRaised) "恢复网页位置" else "显示网页底部", SafariIcons.Page,
                    Modifier.testTag("toggle_page_bottom")) { afterDismiss(toggleFooter) }
            }
            if (!privateMode && state.activePage != null) {
                var stay by remember(url) { androidx.compose.runtime.mutableStateOf(model.keepLinksOnWeb(url)) }
                SheetAction(if (stay) "已禁止此网站打开 App" else "打开 App 前询问",
                    if (stay) SafariIcons.Lock else SafariIcons.OpenApp, Modifier.testTag("site_app_links")) {
                    stay = !stay
                    model.setKeepLinksOnWeb(url, stay)
                }
            }
            if (!privateMode && state.pageError == null) {
                val saved = state.readingList.any { it.url == url }
                SheetAction(if (saved) "从阅读列表移除" else "加入阅读列表", SafariIcons.Reading,
                    Modifier.testTag("save_reading"), enabled = state.activePage != null) {
                    if (saved) model.removeFromReading(url) else model.saveForReading(url)
                    afterDismiss { }
                }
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
