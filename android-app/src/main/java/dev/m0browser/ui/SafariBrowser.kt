package dev.m0browser.ui

import android.view.View
import android.widget.FrameLayout
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import dev.m0browser.BrowserUiState
import dev.m0browser.BrowserViewModel
import dev.m0browser.browser.NavigationSecurityPolicy
import kotlinx.coroutines.delay

private enum class Sheet { Page, Start, Library }

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun SafariBrowser(
    state: BrowserUiState,
    model: BrowserViewModel,
    webContainer: FrameLayout,
    onPrivatePreview: (Boolean) -> Unit,
) {
    val context = LocalContext.current.applicationContext
    val prefs = remember { StartPreferences(context) }
    val tab = state.selectedTab
    val privateMode = tab?.mode == 1u
    val url = tab?.confirmedUrl.orEmpty()
    val restore = state.paused
    val start = !restore && url.isBlank() && tab?.loading != true && state.pageError == null
    val configuration = LocalConfiguration.current
    val wide = configuration.screenWidthDp >= 700 && configuration.screenWidthDp > configuration.screenHeightDp
    var sheet by remember(tab?.tabId) { mutableStateOf<Sheet?>(null) }
    // A user can begin typing before SQLite has selected the first normal tab. Transfer
    // the complete IME state once, then isolate edits by tab as usual.
    val startupDraft = remember { mutableStateOf<TextFieldValue?>(null) }
    var draft by remember(tab?.tabId) {
        if (tab == null) startupDraft else mutableStateOf(startupDraft.value.takeUnless { privateMode })
    }
    if (tab != null && startupDraft.value != null) SideEffect { startupDraft.value = null }
    val focus = LocalFocusManager.current
    val ime = LocalSoftwareKeyboardController.current
    fun endEdit() {
        draft = null
        focus.clearFocus()
        ime?.hide()
    }
    fun dismissSheet() {
        sheet = null
        if (state.showLibraryPanel) model.toggleLibraryPanel(false)
    }
    var collapsed by remember(tab?.tabId, url) { mutableStateOf(false) }
    val view = model.selectedWebView()
    val threshold = with(LocalDensity.current) { 36.dp.roundToPx() }
    DisposableEffect(view, threshold, url, start, state.showTabsPanel, wide) {
        if (!start && !state.showTabsPanel && !wide) {
            var anchor = view?.scrollY ?: 0
            view?.setOnScrollChangeListener { _, _, y, _, old ->
                if (y <= 0 || y < anchor - threshold / 2) {
                    collapsed = false
                    anchor = y
                } else if (y > anchor + threshold && y > threshold) {
                    collapsed = true
                    anchor = y
                } else if ((collapsed && y > old) || (!collapsed && y < old)) anchor = y
            }
        }
        onDispose { view?.setOnScrollChangeListener(null) }
    }
    val compact = collapsed && !start && !wide && draft == null
    BackHandler(enabled = draft != null || state.canGoBack || compact) {
        when {
            draft != null -> endEdit()
            state.canGoBack -> model.back()
            else -> collapsed = false
        }
    }
    val pageScale = remember { Animatable(1f) }
    LaunchedEffect(state.showTabsPanel, tab?.tabId) {
        // Animate only the incoming content so a private page never crossfades into a normal one.
        if (state.showTabsPanel) pageScale.snapTo(.88f)
        else if (tab != null) {
            if (pageScale.value == 1f) pageScale.snapTo(.972f)
            pageScale.animateTo(1f, spring(dampingRatio = .88f, stiffness = 340f))
        }
    }
    SafariTheme(privateMode) {
        val colors = MaterialTheme.colorScheme
        Box(Modifier.fillMaxSize().background(colors.background)) {
            if (start && !privateMode && !state.showTabsPanel) StartBackground(prefs.wallpaper, Modifier.fillMaxSize())
            Column(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing.only(
                WindowInsetsSides.Horizontal + WindowInsetsSides.Top))) {
                if (wide && !state.showTabsPanel) WideTabStrip(state, model)
                Box(Modifier.weight(1f).fillMaxWidth().graphicsLayer {
                    scaleX = pageScale.value
                    scaleY = pageScale.value
                }, contentAlignment = Alignment.Center) {
                    // Keep the same parent across edits and switches. A hidden WebView must not
                    // receive touches through the start page or the tab grid.
                    AndroidView(factory = { webContainer }, modifier = Modifier.fillMaxSize(), update = {
                        it.visibility = if (start || restore || state.showTabsPanel) View.INVISIBLE else View.VISIBLE
                    })
                    if (!state.showTabsPanel) {
                        when {
                            restore -> Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                Text("页面已暂停", color = colors.onBackground)
                                TextButton(onClick = model::reopen) { Text("重新打开") }
                            }
                            start && privateMode -> Box(Modifier.verticalScroll(rememberScrollState())) {
                                SafariPrivatePage { model.openNewTab(true, newSessionGroup = true) }
                            }
                            start -> SafariStartPage(state, model, prefs) { sheet = Sheet.Start }
                        }
                        if (draft != null) Box(Modifier.fillMaxSize().background(colors.background.copy(.42f))
                            .clickable(interactionSource = null, indication = null) { endEdit() })
                        PageFeedback(state, Modifier.align(Alignment.BottomCenter))
                        if (tab?.loading == true) LinearProgressIndicator(
                            modifier = Modifier.align(Alignment.BottomCenter).fillMaxWidth().height(2.dp))
                    }
                }
                if (!state.showTabsPanel) {
                    val glass = colors.surfaceContainer.copy(if (start && !privateMode) .64f else .96f)
                    Column(Modifier.fillMaxWidth().background(Brush.verticalGradient(listOf(glass, colors.surfaceContainer.copy(.94f))))
                        .navigationBarsPadding().imePadding().padding(top = 3.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                        SafariAddressBar(state, draft, onDraft = { if (it == null) endEdit() else draft = it },
                            onSubmit = { text ->
                                val result = model.submitInput(text)
                                if (result != "noop" && result != "error" && !result.startsWith("reject")) endEdit()
                            },
                            onEdit = { draft = TextFieldValue(url, TextRange(0, url.length)) },
                            onPageMenu = { sheet = Sheet.Page }, onReload = model::reload,
                            onNew = { model.openNewTab(privateMode) }, compact = compact, onExpand = { collapsed = false })
                        AnimatedVisibility(visible = !compact && draft == null,
                            enter = expandVertically(tween(175)), exit = shrinkVertically(tween(145))) {
                            SafariToolbar(state, model)
                        }
                    }
                }
            }
            if (state.showTabsPanel) SafariTabOverview(state, model, prefs, onPrivatePreview)
            val shown = if (state.showLibraryPanel) Sheet.Library else sheet
            if (shown != null && !state.showTabsPanel) {
                ModalBottomSheet(onDismissRequest = ::dismissSheet,
                    sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
                    containerColor = colors.surfaceContainer, contentColor = colors.onSurface,
                    shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp)) {
                    if (shown == Sheet.Library) SafariLibrary(state, model, ::dismissSheet)
                    else Column(Modifier.verticalScroll(rememberScrollState())) {
                        if (shown == Sheet.Page) PageMenu(state, model, ::dismissSheet) { sheet = Sheet.Start }
                        else StartSettings(prefs, ::dismissSheet)
                    }
                }
            }
        }
    }
}

@Composable
private fun PageFeedback(state: BrowserUiState, modifier: Modifier) {
    val status = state.statusMessage.orEmpty()
    val http = NavigationSecurityPolicy.isHttp(state.selectedTab?.confirmedUrl)
    val warning = when {
        state.pageError != null -> state.pageError
        status.contains("安全降级") || status.startsWith("SSL ") -> status
        http || status.contains("HTTP 明文连接") -> "HTTP 明文连接（不安全）"
        else -> null
    }
    var visible by remember(status) { mutableStateOf(true) }
    LaunchedEffect(status) { delay(3500); visible = false }
    val message = warning ?: status.takeIf {
        visible && it.isNotBlank() && !it.startsWith("正在") && !it.startsWith("HTTPS 加密连接")
    } ?: return
    val colors = MaterialTheme.colorScheme
    Surface(modifier.padding(horizontal = 14.dp, vertical = 6.dp).testTag("page_feedback"),
        shape = RoundedCornerShape(16.dp), shadowElevation = 2.dp,
        color = if (warning != null) colors.errorContainer else colors.surface,
        contentColor = if (warning != null) colors.onErrorContainer else colors.onSurface) {
        Text(message, fontSize = 14.sp, textAlign = TextAlign.Center,
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 7.dp))
    }
}
