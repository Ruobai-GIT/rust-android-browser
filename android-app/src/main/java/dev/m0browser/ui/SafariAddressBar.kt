package dev.m0browser.ui

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.speech.RecognizerIntent
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.m0browser.BrowserUiState
import dev.m0browser.browser.NavigationSecurityPolicy

internal val CompactAddressHeight = 34.dp
internal val CompactTouchHeight = 48.dp
internal val CompactPadding = 3.dp

internal fun siteName(url: String): String {
    val uri = Uri.parse(url)
    val host = uri.host?.removePrefix("www.") ?: return ""
    return if (uri.port == -1) host else "$host:${uri.port}"
}

@Composable
private fun VoiceSearch(onText: (String) -> Unit, onEdit: () -> Unit, modifier: Modifier) {
    val context = LocalContext.current
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            result.data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)?.firstOrNull()
                ?.takeIf { it.isNotBlank() }?.let(onText)
        }
    }
    fun keyboard() {
        Toast.makeText(context, "语音服务不可用，请用键盘输入", Toast.LENGTH_SHORT).show()
        onEdit()
    }
    GlyphButton(SafariIcons.Mic, "语音搜索", modifier.testTag("voice_search"), size = 21.dp) {
        try {
            launcher.launch(Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                .putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1))
        } catch (_: ActivityNotFoundException) { keyboard() }
        catch (_: SecurityException) { keyboard() }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun SafariAddressBar(
    state: BrowserUiState,
    draft: TextFieldValue?,
    onDraft: (TextFieldValue?) -> Unit,
    onSubmit: (String) -> Unit,
    onEdit: () -> Unit,
    onVoice: (String) -> Unit,
    onPageMenu: () -> Unit,
    downloadAction: @Composable (Modifier, @Composable () -> Unit) -> Unit,
    onReload: () -> Unit,
    onNew: () -> Unit,
    onTabs: () -> Unit,
    onBack: () -> Unit,
    start: Boolean,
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
    val compression = compactProgress.value.coerceIn(0f, 1f)
    val editing = editProgress.value.coerceIn(0f, 1f)
    val visible = (1f - compression / .72f).coerceIn(0f, 1f)
    val count = state.tabs.count { it.mode == tab?.mode }
    val press = remember { MutableInteractionSource() }
    BoxWithConstraints(Modifier.widthIn(max = 650.dp).fillMaxWidth().testTag("floating_bar")) {
        val side = if (maxWidth >= 395.dp) 52.dp else 48.dp
        val gap = if (maxWidth < 340.dp) 5.dp else 8.dp
        val inset = if (maxWidth < 350.dp) 10.dp else (maxWidth * .075f).coerceAtMost(36.dp)
        // Keep the domain centered as both button slots recede, even on a narrow phone.
        val compactWidth = (maxWidth * .65f).coerceIn(164.dp, 308.dp)
        val compactInset = ((maxWidth - compactWidth) / 2 - side - gap).coerceAtLeast(0.dp)
        val restMargin = inset + (compactInset - inset) * compression
        val margin = restMargin + (9.dp - restMargin) * editing
        val height = side + (CompactAddressHeight - side) * compression
        val buttonHeight = side + (CompactTouchHeight - side) * compression
        val outer = CompactPadding + 5.dp * (1f - compression)
        val action = Modifier.width(48.dp * (1f - compression)).height(height.coerceAtMost(48.dp))
            .blockWhen(!controlsReady).graphicsLayer { alpha = visible * (1f - editing) }
        Row(Modifier.fillMaxWidth().padding(horizontal = margin, vertical = outer),
            verticalAlignment = Alignment.CenterVertically) {
            // The two circles fade in place while the compact URL retains a 48 dp target.
            Box(Modifier.width((side + gap) * (1f - editing)).height(buttonHeight), contentAlignment = Alignment.CenterStart) {
                if (visible > 0f && editing < 1f) {
                    Box(Modifier.requiredSize(side).graphicsLayer {
                        // The glass shadow extends beyond the circle while it recedes.
                        compositingStrategy = CompositingStrategy.ModulateAlpha
                        alpha = visible * (1f - editing)
                        scaleX = 1f - .34f * compression - .24f * editing
                        scaleY = scaleX
                        translationY = 9.dp.toPx() * compression
                    }.glass().blockWhen(!controlsReady), contentAlignment = Alignment.Center) {
                        GlyphButton(SafariIcons.Back, "后退", Modifier.testTag("back"), state.canGoBack, 23.dp, onBack)
                    }
                }
            }
            val compactAction = if (compact) Modifier.testTag("address_bar").safariTap("展开地址栏", onExpand) else Modifier
            Box(Modifier.weight(1f).heightIn(min = CompactTouchHeight).then(compactAction), contentAlignment = Alignment.Center) {
                Row(Modifier.fillMaxWidth().glass(4.dp - 1.5.dp * compression, editing)
                    .heightIn(min = height).testTag("address_capsule"), verticalAlignment = Alignment.CenterVertically) {
                    if (draft != null) {
                        AddressEditor(draft, onDraft, onSubmit, editProgress)
                    } else {
                        if (visible > 0f && (!start || privateMode)) {
                            GlyphButton(SafariIcons.Page, "页面设置", action.testTag("page_menu"), size = 20.dp, onClick = onPageMenu)
                        } else if (!start || privateMode) Spacer(Modifier.width(48.dp * (1f - compression)))
                        val tap = if (compact) Modifier else Modifier.blockWhen(!controlsReady).testTag("address_bar").safariTap("编辑地址", onEdit)
                        Row(Modifier.weight(1f).heightIn(min = height).then(tap)
                            .graphicsLayer { alpha = 1f - .50f * editing }
                            .padding(horizontal = 2.dp + 10.dp * compression)
                            .padding(start = if (start && !privateMode) 10.dp else 0.dp),
                            horizontalArrangement = Arrangement.spacedBy(5.dp, Alignment.CenterHorizontally),
                            verticalAlignment = Alignment.CenterVertically) {
                            if (privateMode) Icon(SafariIcons.Private, "无痕浏览", Modifier.size(17.dp), colors.onSurface)
                            when {
                                state.pageError != null -> Icon(SafariIcons.Warning, "连接异常", Modifier.size(16.dp), colors.error)
                                NavigationSecurityPolicy.isHttp(url) -> Icon(SafariIcons.Warning, "HTTP 明文连接，不安全",
                                    Modifier.size(16.dp).testTag("connection_http_warning"), colors.error)
                                state.showSecureConnection -> Icon(SafariIcons.Lock, "HTTPS 加密连接",
                                    Modifier.size(13.dp).testTag("connection_https_secure"), colors.onSurfaceVariant)
                                !privateMode && start -> Icon(SafariIcons.Search, null, Modifier.size(20.dp), colors.onSurface)
                            }
                            Text(when {
                                url.isNotBlank() -> siteName(url).ifBlank { url }
                                loading -> "正在加载…"
                                privateMode -> "无痕搜索或输入网址"
                                else -> "搜索或输入网址"
                            }, color = if (url.isBlank()) colors.onSurfaceVariant else colors.onSurface,
                                maxLines = 1, overflow = TextOverflow.Ellipsis, fontSize = (15f - 2f * compression).sp)
                        }
                        when {
                            visible == 0f -> Spacer(Modifier.width(48.dp * (1f - compression)))
                            else -> downloadAction(action) {
                                when {
                                    start && !privateMode -> VoiceSearch(onVoice, onEdit, Modifier.fillMaxSize())
                                    start -> GlyphButton(SafariIcons.Plus, "新建无痕标签页", onClick = onNew)
                                    else -> GlyphButton(SafariIcons.Reload, "重新加载", Modifier.testTag("reload"),
                                        enabled = url.isNotEmpty() && !loading, size = 20.dp, onClick = onReload)
                                }
                            }
                        }
                    }
                }
            }
            Spacer(Modifier.width(gap))
            Box(Modifier.width(side).height(buttonHeight).graphicsLayer {
                compositingStrategy = CompositingStrategy.ModulateAlpha
                alpha = visible
                scaleX = 1f - .34f * compression
                scaleY = scaleX
                translationY = 9.dp.toPx() * compression
            }, contentAlignment = Alignment.Center) {
                if (visible > 0f) {
                    val cancel = draft != null
                    val label = if (cancel) "取消编辑" else if (privateMode) "$count 个无痕标签页" else "$count 个标签页"
                    Box(Modifier.fillMaxSize().glass().blockWhen(!cancel && !controlsReady)
                        .then(when {
                            cancel -> Modifier.testTag("cancel_edit")
                            controlsReady -> Modifier.testTag("tabs_button")
                            else -> Modifier
                        }).semantics { contentDescription = label }
                        .combinedClickable(interactionSource = press, indication = null, role = Role.Button,
                            onLongClickLabel = if (cancel) null else "新建标签页", onLongClick = if (cancel) null else onNew,
                            onClick = { if (cancel) onDraft(null) else onTabs() }), contentAlignment = Alignment.Center) {
                        Box(Modifier.pressFeedback(press, .84f), contentAlignment = Alignment.Center) {
                            Icon(SafariIcons.Tabs, null, Modifier.size(25.dp).graphicsLayer {
                                alpha = (1f - editing * 2f).coerceAtLeast(0f)
                                rotationZ = -30f * editing
                                scaleX = 1f - editing * .4f; scaleY = scaleX
                            })
                            Icon(SafariIcons.Close, null, Modifier.size(21.dp).graphicsLayer {
                                alpha = (editing * 2f - .65f).coerceIn(0f, 1f)
                                rotationZ = (1f - editing) * 45f
                            })
                        }
                    }
                }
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
        modifier = Modifier.weight(1f).padding(start = 15.dp).graphicsLayer {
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
