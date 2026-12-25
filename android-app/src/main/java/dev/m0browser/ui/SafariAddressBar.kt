package dev.m0browser.ui

import android.net.Uri
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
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
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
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
    onReload: () -> Unit,
    onNew: () -> Unit,
    compact: Boolean,
    onExpand: () -> Unit,
) {
    val tab = state.selectedTab
    val privateMode = tab?.mode == 1u
    val url = tab?.confirmedUrl.orEmpty()
    val loading = tab?.loading == true
    val colors = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(50)
    Row(
        Modifier.fillMaxWidth().padding(horizontal = if (compact) 26.dp else 14.dp, vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Row(
            Modifier.weight(1f).shadow(if (compact) 2.dp else 6.dp, shape)
                .clip(shape).background(colors.surface.copy(alpha = .94f))
                .border(.7.dp, Color.White.copy(alpha = if (privateMode) .14f else .32f), shape)
                .heightIn(min = if (compact) 40.dp else 50.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (draft != null) {
                AddressEditor(draft, onDraft, onSubmit)
            } else {
                if (!compact) {
                    Box(
                        Modifier.size(48.dp).clip(CircleShape).testTag("page_menu")
                            .clickable(role = Role.Button, onClickLabel = "页面设置", onClick = onPageMenu),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(buildAnnotatedString {
                            withStyle(SpanStyle(fontSize = 14.sp)) { append("A") }
                            append("A")
                        }, fontSize = 20.sp, fontWeight = FontWeight.Medium, color = colors.onSurface)
                    }
                }
                Row(
                    Modifier.weight(1f).heightIn(min = if (compact) 40.dp else 50.dp)
                        .testTag("address_bar").clickable(role = Role.Button) { if (compact) onExpand() else onEdit() }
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
                        fontSize = if (compact) 14.sp else 16.sp,
                    )
                }
                if (!compact) {
                    if (url.isEmpty() && !loading) {
                        GlyphButton(SafariIcons.Plus, if (privateMode) "新建无痕标签页" else "新建标签页",
                            enabled = tab != null, size = 20.dp, onClick = onNew)
                    } else {
                        GlyphButton(SafariIcons.Reload, "重新加载", Modifier.testTag("reload"),
                            enabled = url.isNotEmpty() && !loading, size = 21.dp, onClick = onReload)
                    }
                }
            }
        }
        if (draft != null) TextButton(onClick = { onDraft(null) }) { Text("取消", fontSize = 16.sp) }
    }
}

@Composable
private fun androidx.compose.foundation.layout.RowScope.AddressEditor(
    draft: TextFieldValue,
    onDraft: (TextFieldValue) -> Unit,
    onSubmit: (String) -> Unit,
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
        modifier = Modifier.weight(1f).padding(start = 17.dp).focusRequester(requester)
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
        Modifier.size(48.dp).clip(CircleShape).testTag("address_go").clickable(role = Role.Button) { onSubmit(draft.text) },
        contentAlignment = Alignment.Center,
    ) {
        Box(Modifier.size(34.dp).background(colors.primary, CircleShape), contentAlignment = Alignment.Center) {
            Icon(SafariIcons.Enter, "前往", Modifier.size(21.dp), colors.onPrimary)
        }
    }
}
