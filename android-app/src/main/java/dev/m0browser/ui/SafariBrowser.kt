package dev.m0browser.ui

import android.view.View
import android.widget.FrameLayout
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.updateTransition
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.Canvas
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
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.zIndex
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
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.sp
import androidx.compose.ui.unit.toSize
import androidx.compose.ui.viewinterop.AndroidView
import dev.m0browser.BrowserUiState
import dev.m0browser.BrowserViewModel
import dev.m0browser.browser.NavigationSecurityPolicy
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

private enum class Sheet { Page, Start, Library, Downloads }
private enum class Chrome { Browsing, Compact, Editing }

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
        focus.clearFocus()
        ime?.hide()
        draft = null
    }
    fun dismissSheet() {
        sheet = null
        if (state.showLibraryPanel) model.toggleLibraryPanel(false)
        if (state.showDownloads) model.dismissDownloads()
    }
    var collapsed by remember(tab?.tabId, url) { mutableStateOf(false) }
    val page = model.selectedView()
    val view = page?.webView
    val threshold = with(LocalDensity.current) { 36.dp.roundToPx() }
    DisposableEffect(view, threshold, url, start, state.showTabsPanel, wide) {
        if (!start && !state.showTabsPanel && !wide) {
            var anchor = view?.scrollY ?: 0
            var previousHeight = view?.height ?: 0
            view?.setOnScrollChangeListener { page, _, y, _, old ->
                val gain = page.height - previousHeight
                previousHeight = page.height
                // At the end of a document Chromium clamps scrollY as the viewport gets taller.
                // Do not interpret that correction as a swipe in the opposite direction.
                if (collapsed && gain > 0 && y > 0 && old - y in 1..(gain + 1) && !page.canScrollVertically(1)) {
                    anchor = y
                    return@setOnScrollChangeListener
                }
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
    BackHandler(enabled = !state.showTabsPanel && (draft != null || state.canGoBack || compact)) {
        when {
            draft != null -> endEdit()
            state.canGoBack -> model.back()
            else -> collapsed = false
        }
    }
    val overview = updateTransition(state.showTabsPanel, label = "overview")
    val progress = overview.animateFloat(transitionSpec = {
        tween(if (targetState) SafariMotion.overviewMs else 285, easing = SafariMotion.travel)
    }, label = "page bounds") { if (it) 1f else 0f }
    // Keep the same AndroidView mounted. Only change its visibility at the end of the flight.
    val parked by remember { derivedStateOf { progress.value == 1f } }
    val active = state.showTabsPanel || overview.currentState || overview.isRunning
    val viewport = remember { mutableStateOf(Rect.Zero) }
    val session = if (active) remember { OverviewSession(privateMode, viewport) } else null
    val controlsHeight = remember { mutableIntStateOf(0) }
    val chrome = updateTransition(when {
        draft != null -> Chrome.Editing
        compact -> Chrome.Compact
        else -> Chrome.Browsing
    }, label = "browser controls")
    val edit = chrome.animateFloat(transitionSpec = { tween(SafariMotion.chromeMs, easing = SafariMotion.settle) },
        label = "address edit") { if (it == Chrome.Editing) 1f else 0f }
    val shrink = chrome.animateFloat(transitionSpec = { tween(SafariMotion.chromeMs, easing = SafariMotion.settle) },
        label = "address collapse") { if (it == Chrome.Compact) 1f else 0f }
    val changingControls = chrome.isRunning || chrome.currentState != chrome.targetState
    val resizing = changingControls && chrome.currentState != Chrome.Editing && chrome.targetState != Chrome.Editing
    val controlsReady = !changingControls && chrome.targetState == Chrome.Browsing
    val previewing = session?.privateGroup == true && state.showTabsPanel
    val wallpaper = rememberWallpaper(prefs.wallpaper, (start && !privateMode) ||
        (session != null && !session.privateGroup && state.tabs.any { it.mode == 0u && it.confirmedUrl.isEmpty() }))
    SafariSystemBars(if (state.showTabsPanel) previewing else privateMode)
    SafariTheme(privateMode) {
        val colors = MaterialTheme.colorScheme
        Box(Modifier.fillMaxSize().background(colors.background)) {
            // Never leave an outgoing private grid underneath a normal page (or vice versa).
            val sameGroup = session?.privateGroup == privateMode
            if (session != null && (state.showTabsPanel || sameGroup)) {
                SafariTabOverview(state, model, prefs, wallpaper, session, progress, onPrivatePreview)
            }
            val hidden = parked || (state.showTabsPanel && !sameGroup)
            val surface = if (session == null) Modifier else Modifier
                .zIndex(if (hidden) -1f else 0f).blockWhen(true)
            Box(Modifier.fillMaxSize().then(surface)) {
                if (start && !privateMode) {
                    val background = if (session == null) Modifier else Modifier
                        .pageToTile(session, tab?.tabId, progress, wallpaper = true, placeholder = true)
                    StartBackground(prefs.wallpaper, wallpaper, Modifier.fillMaxSize().then(background))
                }
                Column(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing.only(
                    WindowInsetsSides.Horizontal + WindowInsetsSides.Top))) {
                    if (wide) Box(Modifier.graphicsLayer { alpha = 1f - SafariMotion.hideControls(progress.value) }) {
                        WideTabStrip(state, model)
                    }
                    // The parent stays fixed, so its reported position does not follow its animated child.
                    Box(Modifier.weight(1f).fillMaxWidth().onGloballyPositioned {
                        viewport.value = Rect(it.positionInRoot(), it.size.toSize())
                    }) {
                        val flight = if (session == null) Modifier else Modifier
                            .pageToTile(session, tab?.tabId, progress, placeholder = start || restore)
                        Box(Modifier.fillMaxSize().then(flight).arrivingTab(tab?.tabId, active)
                            .then(if (start && !privateMode) Modifier else Modifier.background(colors.background)),
                            contentAlignment = Alignment.Center) {
                            AndroidView(factory = { webContainer }, modifier = Modifier.fillMaxSize()
                                .stableWebViewport(controlsHeight, resizing), update = {
                                it.importantForAccessibility = if (active || draft != null) View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
                                    else View.IMPORTANT_FOR_ACCESSIBILITY_AUTO
                                it.visibility = if (start || restore || hidden) View.INVISIBLE else View.VISIBLE
                            })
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
                            PageFeedback(state, Modifier.align(Alignment.BottomCenter))
                            if (page != null && !hidden) key(page, tab?.navSeq) {
                                NavigationProgress(page.loadProgress, tab?.loading == true, state.pageError != null,
                                    Modifier.align(Alignment.BottomCenter))
                            }
                            if (draft != null || chrome.currentState == Chrome.Editing) {
                                Box(Modifier.fillMaxSize().graphicsLayer { alpha = edit.value }
                                    .background(colors.background.copy(.60f))
                                    .clickable(interactionSource = null, indication = null, onClickLabel = "取消编辑") { endEdit() })
                            }
                        }
                    }
                    val glass = colors.surfaceContainer.copy(if (start && !privateMode) .64f else .96f)
                    Column(Modifier.fillMaxWidth().graphicsLayer {
                        val hide = SafariMotion.hideControls(progress.value)
                        alpha = 1f - hide
                        translationY = 24.dp.toPx() * hide
                    }.background(Brush.verticalGradient(listOf(glass, colors.surfaceContainer.copy(.94f))))
                        .navigationBarsPadding().imePadding().padding(top = 3.dp)
                        .onSizeChanged { controlsHeight.intValue = it.height }, horizontalAlignment = Alignment.CenterHorizontally) {
                        // A finishing IME can send one last composing update after Cancel or Go.
                        SafariAddressBar(state, draft, onDraft = { if (it == null) endEdit() else if (draft != null) draft = it },
                            onSubmit = { text ->
                                val result = model.submitInput(text)
                                if (result != "noop" && result != "error" && !result.startsWith("reject")) endEdit()
                            },
                            onEdit = { draft = TextFieldValue(url, TextRange(0, url.length)) },
                            onPageMenu = { sheet = Sheet.Page }, onReload = model::reload,
                            downloads = { action -> key(tab?.tabId) { DownloadShortcut(state, model, action) } },
                            onNew = { model.openNewTab(privateMode) }, compact = compact, onExpand = { collapsed = false },
                            editProgress = edit, compactProgress = shrink, controlsReady = controlsReady)
                        chrome.AnimatedVisibility(visible = { it == Chrome.Browsing },
                            enter = expandVertically(tween(SafariMotion.chromeMs, easing = SafariMotion.settle),
                                expandFrom = Alignment.Top) + fadeIn(tween(150, delayMillis = 45)),
                            // Let the icons disappear before the shrinking row can cut through them.
                            exit = shrinkVertically(tween(SafariMotion.chromeMs, easing = SafariMotion.travel),
                                shrinkTowards = Alignment.Top) + fadeOut(tween(65))) {
                            Box(Modifier.blockWhen(!controlsReady)) { SafariToolbar(state, model) }
                        }
                    }
                }
            }
            // Alpha and clipping alone do not prevent taps reaching a moving WebView or toolbar.
            if (active && (!parked || !state.showTabsPanel)) Box(Modifier.matchParentSize().blockWhen(true))
            val shown = when {
                state.showDownloads && tab != null -> Sheet.Downloads
                state.showLibraryPanel -> Sheet.Library
                else -> sheet
            }
            val offer = state.downloadOffer
            val appLink = state.appLink
            if (appLink != null && !active) key(appLink) {
                AppLinkPrompt(appLink, model)
            } else if (offer != null && !active) key(offer) {
                DownloadPrompt(offer, model)
            } else if (shown != null && !active) key(tab?.tabId) {
                BrowserSheet(shown, state, model, prefs, ::dismissSheet) { sheet = Sheet.Start }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun BrowserSheet(
    shown: Sheet, state: BrowserUiState, model: BrowserViewModel, prefs: StartPreferences,
    onDismiss: () -> Unit, editStart: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val scope = rememberCoroutineScope()
    var closing by remember { mutableStateOf(false) }
    val dismiss by rememberUpdatedState(onDismiss)
    fun finish(action: () -> Unit = {}) {
        if (closing) return
        closing = true
        scope.launch {
            try {
                sheetState.hide()
                if (!sheetState.isVisible && model.uiState.value.snapshot?.selectedTabId == state.snapshot?.selectedTabId) {
                    dismiss()
                    action()
                }
            } finally {
                closing = false
            }
        }
    }
    ModalBottomSheet(onDismissRequest = { if (!closing) dismiss() }, sheetState = sheetState,
        containerColor = colors.surfaceContainer, contentColor = colors.onSurface,
        shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp)) {
        if (shown == Sheet.Library) SafariLibrary(state, model, { finish() }, ::finish)
        else {
            val settings = updateTransition(shown, label = "page settings")
            val moving = settings.isRunning || settings.currentState != settings.targetState
            settings.AnimatedContent(modifier = Modifier.blockWhen(moving), transitionSpec = {
                (slideInHorizontally(tween(SafariMotion.chromeMs, easing = SafariMotion.settle)) { it / 8 } +
                    fadeIn(tween(155, delayMillis = 40))) togetherWith fadeOut(tween(95))
            }) { page ->
                if (page == Sheet.Downloads) DownloadPanel(state, model) { finish() }
                else Column(Modifier.verticalScroll(rememberScrollState())) {
                    if (page == Sheet.Page) PageMenu(state, model, ::finish, editStart)
                    else StartSettings(prefs) { finish() }
                }
            }
        }
    }
}

@Composable
private fun NavigationProgress(percent: StateFlow<Int>, loading: Boolean, failed: Boolean, modifier: Modifier) {
    val tint = MaterialTheme.colorScheme.primary
    AnimatedVisibility(visible = loading && !failed, modifier = modifier,
        enter = fadeIn(tween(85)), exit = fadeOut(tween(125, delayMillis = if (failed) 0 else 95))) {
        val actual by percent.collectAsState()
        val length = animateFloatAsState(when {
            failed -> actual / 100f
            !loading -> 1f
            else -> (actual / 100f).coerceIn(.04f, .96f)
        }, tween(if (loading) 180 else 95, easing = SafariMotion.settle), label = "page load")
        Canvas(Modifier.fillMaxWidth().height(2.dp).testTag("navigation_progress")) {
            val width = size.width * length.value
            val left = if (layoutDirection == LayoutDirection.Ltr) 0f else size.width - width
            drawRoundRect(tint, Offset(left, 0f), Size(width, size.height), CornerRadius(size.height / 2f))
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
