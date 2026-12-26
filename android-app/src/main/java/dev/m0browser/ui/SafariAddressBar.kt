package dev.m0browser.ui

import android.net.Uri
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandHorizontally
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkHorizontally
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.State
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.m0browser.BrowserUiState
import dev.m0browser.browser.NavigationSecurityPolicy

internal val CompactAddressHeight = 40.dp
internal val AddressVerticalPadding = 5.dp

internal fun siteName(url: String): String {
    val uri = Uri.parse(url)
    val host = uri.host?.removePrefix("www.") ?: return ""
    return if (uri.port == -1) host else "$host:${uri.port}"
}

@Composable
internal fun SafariAddressBar(
    state: BrowserUiState,
    draft: TextFieldValue?,
    onDraft: (TextFieldValue?) -> Unit,
    onSubmit: (String) -> Unit,
    onEdit: () -> Unit,
    onPageMenu: () -> Unit,
    downloads: @Composable (Modifier) -> Unit,
    onReload: () -> Unit,
    onNew: () -> Unit,
    compact: Boolean,
    onExpand: () -> Unit,
    editProgress: State<Float>,
    compactProgress: State<Float>,
    controlsReady: Boolean,
) {
    val tab = state.selectedTab
    val privateMode = tab?.mode == 1u
    val url = tab?.confirmedUrl.orEmpty()
    val loading = tab?.loading == true
    val colors = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(50)
    val compression = compactProgress.value.coerceIn(0f, 1f)
    val editing = editProgress.value.coerceIn(0f, 1f)
    val height = CompactAddressHeight + 10.dp * (1f - compression)
    val margin = 14.dp + 12.dp * compression - 4.dp * editing
    val edge = lerp(Color.White.copy(alpha = if (privateMode) .14f else .32f), colors.primary.copy(.36f), editing)
    fun slot(collapse: Float) = Modifier.blockWhen(!controlsReady)
        .width(48.dp * (1f - collapse)).height(48.dp - 8.dp * compression)
        .graphicsLayer {
            // Fade the glyphs while their slots can still fit the entire icon or AA label.
            alpha = (1f - collapse * 2.6f).coerceIn(0f, 1f) * (1f - editing)
            scaleX = 1f - .18f * editing
            scaleY = scaleX
        }
    val action = slot(compression)
    Row(
        Modifier.fillMaxWidth().padding(horizontal = margin, vertical = AddressVerticalPadding),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // Give the leading shortcut its space back gradually as the trailing Cancel button enters.
        val hideDownload = (compression + editing).coerceAtMost(1f)
        if (hideDownload < 1f) downloads(slot(hideDownload))
        Row(
            Modifier.weight(1f).shadow(3.5.dp - 2.dp * compression, shape,
                ambientColor = Color(0xFF384459), spotColor = Color(0xFF384459))
                .clip(shape).background(colors.surface.copy(alpha = .94f))
                .border(.7.dp + .6.dp * editing, edge, shape)
                .heightIn(min = height),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (draft != null) {
                AddressEditor(draft, onDraft, onSubmit, editProgress)
            } else {
                if (compression < 1f) {
                    Box(
                        action.clip(CircleShape).testTag("page_menu")
                            .safariTap("页面设置", onPageMenu),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(buildAnnotatedString {
                            withStyle(SpanStyle(fontSize = 14.sp)) { append("A") }
                            append("A")
                        }, maxLines = 1, softWrap = false, fontSize = 20.sp,
                            fontWeight = FontWeight.Medium, color = colors.onSurface)
                    }
                }
                Row(
                    Modifier.weight(1f).heightIn(min = height)
                        .testTag("address_bar").safariTap { if (compact) onExpand() else onEdit() }
                        .graphicsLayer { alpha = 1f - .48f * editProgress.value }
                        .padding(horizontal = 4.dp, vertical = 5.dp),
                    horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterHorizontally),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (privateMode) Icon(SafariIcons.Private, "无痕浏览", Modifier.size(20.dp), colors.onSurface)
                    when {
                        state.pageError != null -> Icon(SafariIcons.Warning, "连接异常", Modifier.size(17.dp), colors.error)
                        NavigationSecurityPolicy.isHttp(url) -> Icon(SafariIcons.Warning, "HTTP 明文连接，不安全",
                            Modifier.size(17.dp).testTag("connection_http_warning"), colors.error)
                        state.showSecureConnection -> Icon(SafariIcons.Lock, "HTTPS 加密连接",
                            Modifier.size(15.dp).testTag("connection_https_secure"), colors.onSurfaceVariant)
                        !privateMode && !loading && url.isBlank() -> Icon(SafariIcons.Search, null, Modifier.size(18.dp), colors.onSurfaceVariant)
                    }
                    Text(
                        when {
                            url.isNotBlank() -> siteName(url).ifBlank { url }
                            loading -> "正在加载…"
                            privateMode -> "无痕搜索或输入网址"
                            else -> "搜索或输入网站名称"
                        },
                        color = if (url.isBlank()) colors.onSurfaceVariant else colors.onSurface,
                        maxLines = 1, overflow = TextOverflow.Ellipsis,
                        fontSize = (16f - 2f * compression).sp,
                    )
                }
                if (compression < 1f) {
                    if (url.isEmpty() && !loading) {
                        GlyphButton(SafariIcons.Plus, if (privateMode) "新建无痕标签页" else "新建标签页",
                            modifier = action, enabled = tab != null, size = 20.dp, onClick = onNew)
                    } else {
                        GlyphButton(SafariIcons.Reload, "重新加载", action.testTag("reload"),
                            enabled = url.isNotEmpty() && !loading, size = 21.dp, onClick = onReload)
                    }
                }
            }
        }
        AnimatedVisibility(visible = draft != null,
            enter = expandHorizontally(tween(SafariMotion.chromeMs, easing = SafariMotion.settle),
                expandFrom = Alignment.End) + fadeIn(tween(150)),
            exit = shrinkHorizontally(tween(185, easing = SafariMotion.settle),
                shrinkTowards = Alignment.End) + fadeOut(tween(95))) {
            TextButton(enabled = draft != null, onClick = { onDraft(null) }, modifier = Modifier.testTag("cancel_edit")) {
                Text("取消", fontSize = 16.sp)
            }
        }
    }
}

@Composable
private fun androidx.compose.foundation.layout.RowScope.AddressEditor(
    draft: TextFieldValue,
    onDraft: (TextFieldValue) -> Unit,
    onSubmit: (String) -> Unit,
    editProgress: State<Float>,
) {
    val requester = remember { FocusRequester() }
    val keyboard = LocalSoftwareKeyboardController.current
    val colors = MaterialTheme.colorScheme
    LaunchedEffect(Unit) {
        requester.requestFocus()
        keyboard?.show()
    }
    // Retain the TextFieldValue (including the IME composing range) until the actual click/IME
    // action. A touch down, a late title callback or a new commit must not erase the draft.
    BasicTextField(
        value = draft, onValueChange = onDraft,
        modifier = Modifier.weight(1f).padding(start = 17.dp).graphicsLayer {
            alpha = .65f + .35f * editProgress.value
            translationX = 9.dp.toPx() * (1f - editProgress.value)
        }.focusRequester(requester)
            .testTag("address_bar").semantics { contentDescription = "地址栏" },
        singleLine = true,
        textStyle = TextStyle(fontSize = 17.sp, color = colors.onSurface, textDirection = TextDirection.Ltr),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, autoCorrectEnabled = false, imeAction = ImeAction.Go),
        keyboardActions = KeyboardActions(onGo = { onSubmit(draft.text) }),
        cursorBrush = SolidColor(colors.primary),
        decorationBox = { field ->
            Box(Modifier.heightIn(min = 48.dp), contentAlignment = Alignment.CenterStart) {
                if (draft.text.isEmpty()) Text("搜索或输入网址", color = colors.onSurfaceVariant, maxLines = 1,
                    overflow = TextOverflow.Ellipsis, fontSize = 16.sp)
                field()
            }
        },
    )
    if (draft.text.isNotEmpty()) {
        GlyphButton(SafariIcons.Close, "清除输入", size = 16.dp) {
            onDraft(TextFieldValue())
            requester.requestFocus()
            keyboard?.show()
        }
    }
    Box(
        Modifier.size(48.dp).clip(CircleShape).testTag("address_go").safariTap { onSubmit(draft.text) },
        contentAlignment = Alignment.Center,
    ) {
        Box(Modifier.size(34.dp).graphicsLayer {
            val t = editProgress.value.coerceIn(0f, 1f)
            scaleX = .74f + .26f * t
            scaleY = scaleX
            alpha = .30f + .70f * t
        }.background(colors.primary, CircleShape), contentAlignment = Alignment.Center) {
            Icon(SafariIcons.Enter, "前往", Modifier.size(21.dp), colors.onPrimary)
        }
    }
}
