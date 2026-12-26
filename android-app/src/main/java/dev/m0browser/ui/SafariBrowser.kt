package dev.m0browser.ui

import android.view.View
import android.widget.FrameLayout
import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalOnBackPressedDispatcherOwner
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
import androidx.compose.foundation.background
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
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
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.sp
import androidx.compose.ui.unit.toSize
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import dev.m0browser.BrowserPanel
import dev.m0browser.BrowserUiState
import dev.m0browser.BrowserViewModel
import dev.m0browser.browser.NavigationSecurityPolicy
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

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
    val sections = rememberSaveable(saver = StartSections.Saver) { StartSections() }
    val startLists = rememberSaveableStateHolder()
    // A section tap can precede the first selected tab during cold start. Never
    // restore an early tap into a web page, a private tab or another session.
    var pendingSection by remember { mutableStateOf<StartSection?>(null) }
    val section = if (start && !privateMode) pendingSection ?: sections[tab] else StartSection.Home
    fun selectSection(next: StartSection) {
        if (tab == null) pendingSection = next else sections.select(tab, next)
    }
    if (tab != null && pendingSection != null) SideEffect {
        if (start && !privateMode) pendingSection?.let { sections.select(tab, it) }
        pendingSection = null
    }
    val inLibrary = start && section != StartSection.Home
    if (state.snapshot != null) LaunchedEffect(state.tabs) {
        sections.prune(state.tabs) { startLists.removeState(it) }
    }
    fun goBack() {
        if (inLibrary) selectSection(StartSection.Home) else model.back()
    }
    val configuration = LocalConfiguration.current
    val wide = configuration.screenWidthDp >= 700 && configuration.screenWidthDp > configuration.screenHeightDp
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
    val page = model.selectedView()
    val motion = remember { OverviewMotion(state.showTabsPanel) }
    val progress = motion.progress
    val parked by remember(progress) { derivedStateOf { progress.value >= 1f } }
    val atRest by remember(progress) { derivedStateOf { progress.value == 0f } }
    val active = state.showTabsPanel || motion.dragging || !atRest
    LaunchedEffect(state.showTabsPanel, motion.dragging, motion.release) {
        motion.settle(state.showTabsPanel)
    }
    val viewport = remember { mutableStateOf(Rect.Zero) }
    val addressTarget = remember { mutableStateOf(Rect.Zero) }
    val session = if (active) remember { OverviewSession(privateMode, viewport, motion) } else null
    val reservedHeight = remember { mutableIntStateOf(0) }
    val controlsHeight = remember { mutableIntStateOf(0) }
    val imeInsets = WindowInsets.ime
    val navigationInsets = WindowInsets.navigationBars
    val density = LocalDensity.current
    val keyboardOpen by remember(imeInsets, navigationInsets, density) { derivedStateOf {
        imeInsets.getBottom(density) > navigationInsets.getBottom(density)
    } }
    var footerRaised by remember(page, tab?.navSeq) { mutableStateOf(false) }
    val chrome = updateTransition(draft != null, label = "browser controls")
    val webIme = !start && !restore && draft == null && !chrome.currentState && keyboardOpen
    val collapse = rememberBarCollapse(page?.webView, url, !start && !restore && !wide, active || draft != null || webIme)
    val edit = chrome.animateFloat(transitionSpec = {
        tween(if (targetState) 255 else 225, easing = SafariMotion.edit)
    }, label = "address edit") { if (it) 1f else 0f }
    val shrink = animateFloatAsState(collapse.floatValue, tween(210, easing = SafariMotion.collapse), label = "address collapse")
    val compact = collapse.floatValue > 0f && draft == null
    val moving by remember(shrink, collapse) { derivedStateOf {
        shrink.value != collapse.floatValue || (shrink.value > 0f && shrink.value < 1f)
    } }
    val controlsReady = !compact && !moving && !chrome.isRunning && !chrome.currentState && draft == null
    BackHandler(enabled = !state.showTabsPanel && (active || draft != null || footerRaised || inLibrary || state.canGoBack || compact)) {
        when {
            active -> motion.finish()
            draft != null -> endEdit()
            footerRaised -> footerRaised = false
            inLibrary || state.canGoBack -> goBack()
            else -> collapse.floatValue = 0f
        }
    }
    val backOwner = checkNotNull(LocalOnBackPressedDispatcherOwner.current)
    DisposableEffect(backOwner, motion) {
        backOwner.onBackPressedDispatcher.addCallback(backOwner, motion.gestureBack)
        onDispose { motion.gestureBack.remove() }
    }
    val previewing = session?.privateGroup == true && state.showTabsPanel
    val wallpaper = rememberWallpaper(prefs.wallpaper, (start && !privateMode) ||
        (session != null && !session.privateGroup && state.tabs.any { it.mode == 0u && it.confirmedUrl.isEmpty() }))
    SafariSystemBars(if (state.showTabsPanel) previewing else privateMode)
    SafariTheme(privateMode) {
        val colors = MaterialTheme.colorScheme
        val canGesture = draft == null && !chrome.isRunning && !chrome.currentState &&
            state.panel == null && state.appLink == null && state.downloadOffer == null
        Box(Modifier.fillMaxSize().background(colors.background)
            .liftToOverview(motion, addressTarget, canGesture && !state.showTabsPanel && (atRest || motion.dragging)) {
                model.toggleTabsPanel(true)
            }
            .overviewPinch(motion, model, session, viewport, reservedHeight, canGesture, start || restore)) {
            // Never leave an outgoing private grid underneath a normal page (or vice versa).
            val sameGroup = session?.privateGroup == privateMode
            if (session != null && (state.showTabsPanel || sameGroup)) {
                SafariTabOverview(state, model, prefs, sections, wallpaper, session, progress, onPrivatePreview)
            }
            val otherCard = motion.spreadId != null && motion.spreadId != tab?.tabId
            val hidden = parked || (state.showTabsPanel && (!sameGroup || otherCard))
            val surface = if (session == null) Modifier else Modifier
                .zIndex(if (hidden) -1f else 0f)
                .graphicsLayer { alpha = if (hidden) 0f else 1f }
                .then(if (motion.dragging) Modifier.clearAndSetSemantics { } else Modifier.blockWhen(true))
            Box(Modifier.fillMaxSize().then(surface)) {
                if (start && !privateMode) {
                    val background = if (session == null) Modifier else Modifier
                        .pageToTile(session, tab?.tabId, progress, wallpaper = true, placeholder = true)
                    StartBackground(prefs.wallpaper, wallpaper, Modifier.fillMaxSize().then(background))
                }
                Column(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing.only(
                    WindowInsetsSides.Horizontal + WindowInsetsSides.Top))) {
                    if (wide) Box(Modifier.graphicsLayer { alpha = 1f - SafariMotion.hideControls(progress.value) }) {
                        WideTabStrip(state, model, sections)
                    }
                    Box(Modifier.weight(1f).fillMaxWidth()) {
                        // Chrome floats above the entire viewport, including the system gesture inset.
                        Box(Modifier.matchParentSize().onGloballyPositioned {
                            viewport.value = Rect(it.positionInRoot(), it.size.toSize())
                        }.footerGesture(page?.webView, !start && !restore && canGesture && !active && !webIme, footerRaised) {
                            footerRaised = it
                        }) {
                            val flight = if (session == null) Modifier else Modifier
                                .pageToTile(session, tab?.tabId, progress, placeholder = start || restore)
                            Box(Modifier.fillMaxSize().then(flight).arrivingTab(tab?.tabId, active)
                                .then(if (start && !privateMode) Modifier else Modifier.background(colors.background)),
                                contentAlignment = Alignment.Center) {
                                val document = key(page, tab?.navSeq) {
                                    Modifier.fillMaxSize().then(if (webIme) Modifier.imePadding() else Modifier)
                                        .floatingPage(footerRaised && draft == null && !chrome.currentState, webIme,
                                            if (webIme || draft != null || chrome.currentState) controlsHeight else reservedHeight, progress)
                                }
                                AndroidView(factory = { webContainer }, modifier = document, update = {
                                    it.importantForAccessibility = if (active || draft != null) View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
                                        else View.IMPORTANT_FOR_ACCESSIBILITY_AUTO
                                    it.visibility = if (start || restore || hidden) View.INVISIBLE else View.VISIBLE
                                })
                                when {
                                    restore -> Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                        Text("页面已暂停", color = colors.onBackground)
                                        TextButton(onClick = model::reopen) { Text("重新打开") }
                                    }
                                    start && privateMode -> Box(Modifier.verticalScroll(rememberScrollState())
                                        .navigationBarsPadding().padding(bottom = 80.dp)) {
                                        SafariPrivatePage { model.openNewTab(true, newSessionGroup = true) }
                                    }
                                    start -> startLists.SaveableStateProvider(tab?.tabId ?: "initial") {
                                        if (tab != null) LaunchedEffect(tab.tabId) {
                                            sections.track(tab)
                                            startLists.removeState("initial")
                                        }
                                        SafariStartPage(state, model, prefs, section, onSelect = ::selectSection) {
                                            model.showPanel(BrowserPanel.Start)
                                        }
                                    }
                                }
                                val aboveBar = Modifier.align(Alignment.BottomCenter).offset { IntOffset(0, -reservedHeight.intValue) }
                                PageFeedback(state, if (footerRaised || webIme) Modifier.align(Alignment.TopCenter) else aboveBar)
                                if (page != null && !hidden) key(page, tab?.navSeq) {
                                    NavigationProgress(page.loadProgress, tab?.loading == true, state.pageError != null,
                                        aboveBar)
                                }
                                if (draft != null || chrome.currentState) {
                                    Box(Modifier.fillMaxSize().graphicsLayer { alpha = edit.value }
                                        .background(colors.background.copy(if (start) .13f else .40f))
                                        .clickable(interactionSource = null, indication = null, onClickLabel = "取消编辑") { endEdit() })
                                }
                            }
                        }
                        Box(Modifier.align(Alignment.BottomCenter).fillMaxWidth().onSizeChanged { reservedHeight.intValue = it.height }
                            .navigationBarsPadding().imePadding().onSizeChanged { controlsHeight.intValue = it.height }
                            .glassLayer {
                                val hide = SafariMotion.hideControls(progress.value)
                                alpha = 1f - hide
                                translationY = 16.dp.toPx() * hide
                                scaleX = 1f - .06f * hide
                                scaleY = scaleX
                            }, contentAlignment = Alignment.BottomCenter) {
                            // A finishing IME can send one last composing update after Cancel or Go.
                            SafariAddressBar(state, draft, onDraft = { if (it == null) endEdit() else if (draft != null) draft = it },
                                onSubmit = { text ->
                                    val result = model.submitInput(text)
                                    if (result != "noop" && result != "error" && !result.startsWith("reject")) endEdit()
                                },
                                onEdit = { draft = TextFieldValue(url, TextRange(0, url.length)) },
                                onVoice = { text ->
                                    val current = model.uiState.value
                                    val target = current.selectedTab
                                    if (target != null && tab != null && target.tabId == tab.tabId && target.mode == 0u &&
                                        target.navSeq == tab.navSeq && target.confirmedUrl.isEmpty() && !target.loading &&
                                        !current.showTabsPanel && current.panel == null && draft == null) {
                                        draft = TextFieldValue(text, TextRange(text.length))
                                    }
                                },
                                onPageMenu = { model.showPanel(BrowserPanel.Page) }, onReload = model::reload,
                                downloadAction = { modifier, fallback -> key(tab?.tabId) { DownloadShortcut(state, model, modifier, fallback) } },
                                onNew = { model.openNewTab(privateMode) }, onTabs = { model.toggleTabsPanel(true) },
                                onBack = ::goBack, canGoBack = inLibrary || state.canGoBack,
                                start = start, compact = compact, onExpand = { collapse.floatValue = 0f },
                                editProgress = edit, compactProgress = shrink, controlsReady = controlsReady,
                                addressTarget = Modifier.onGloballyPositioned {
                                    addressTarget.value = Rect(it.positionInRoot(), it.size.toSize())
                                })
                        }
                    }
                }
            }
            // Alpha and clipping alone do not prevent taps reaching a moving WebView or toolbar.
            if (active && (!parked || !state.showTabsPanel)) Box(Modifier.matchParentSize().blockWhen(true))
            val shown = state.panel
            val offer = state.downloadOffer
            val appLink = state.appLink
            if (appLink != null && !active) key(appLink) {
                AppLinkPrompt(appLink, model)
            } else if (offer != null && !active) key(offer) {
                DownloadPrompt(offer, model)
            } else if (shown != null && !active && (shown != BrowserPanel.Downloads || tab != null)) key(tab?.tabId) {
                BrowserSheet(shown, state, model, prefs, footerRaised) { footerRaised = !footerRaised }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun BrowserSheet(
    shown: BrowserPanel, state: BrowserUiState, model: BrowserViewModel, prefs: StartPreferences,
    footerRaised: Boolean, toggleFooter: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val scope = rememberCoroutineScope()
    var pending by remember { mutableStateOf<(() -> Unit)?>(null) }
    fun completeClose() {
        val commit = pending ?: return
        pending = null
        commit()
    }
    // The Activity can lose its frame clock before hide() returns. Consume an explicit
    // tap once, while the originating host is still attached, even on rotation.
    LifecycleEventEffect(Lifecycle.Event.ON_PAUSE) {
        if (pending != null) completeClose()
        else if (sheetState.isVisible && sheetState.targetValue == SheetValue.Hidden &&
            model.uiState.value.panel == shown && model.uiState.value.snapshot?.selectedTabId == state.snapshot?.selectedTabId) {
            model.dismissPanel()
        }
    }
    fun finish(page: BrowserPanel, action: () -> Unit = {}) {
        if (pending != null) return
        val origin = model.uiState.value
        if (origin.snapshot?.selectedTabId != state.snapshot?.selectedTabId || origin.panel != page) return
        pending = {
            val current = model.uiState.value
            if (current.snapshot?.selectedTabId == origin.snapshot?.selectedTabId && current.panel == origin.panel) {
                model.dismissPanel()
                action()
            }
        }
        scope.launch {
            try {
                sheetState.hide()
            } finally {
                // A gesture may interrupt Material's animation. It must not strand a hidden dialog.
                if (scope.isActive) completeClose()
            }
            if (model.uiState.value.panel != null && !sheetState.isVisible) {
                sheetState.show()
            }
        }
    }
    ModalBottomSheet(onDismissRequest = { if (pending == null) model.dismissPanel() }, sheetState = sheetState,
        containerColor = colors.surfaceContainer, contentColor = colors.onSurface,
        shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp)) {
        val settings = updateTransition(shown, label = "page settings")
        val moving = settings.isRunning || settings.currentState != settings.targetState
        settings.AnimatedContent(modifier = Modifier.blockWhen(moving || pending != null), transitionSpec = {
            (slideInHorizontally(tween(SafariMotion.chromeMs, easing = SafariMotion.settle)) { it / 8 } +
                fadeIn(tween(155, delayMillis = 40))) togetherWith fadeOut(tween(95))
        }) { page ->
            when (page) {
                BrowserPanel.Library -> SafariLibrary(state, model, { finish(page) }) { finish(page, it) }
                BrowserPanel.Downloads -> DownloadPanel(state, model) { finish(page) }
                BrowserPanel.Page, BrowserPanel.Start -> Column(Modifier.verticalScroll(rememberScrollState())) {
                    if (page == BrowserPanel.Page) PageMenu(state, model, { finish(page, it) }, footerRaised, toggleFooter) {
                        model.showPanel(BrowserPanel.Start)
                    }
                    else StartSettings(prefs) { finish(page) }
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
