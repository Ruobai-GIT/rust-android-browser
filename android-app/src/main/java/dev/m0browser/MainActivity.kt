package dev.m0browser

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.res.Configuration
import android.os.Bundle
import android.view.WindowManager
import android.widget.FrameLayout
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.ViewModelProvider
import dev.m0browser.browser.BrowserHost

class MainActivity : ComponentActivity() {
    private lateinit var webContainer: FrameLayout
    private lateinit var host: BrowserHost
    private lateinit var viewModel: BrowserViewModel
    private var pendingFileRequestId: Long? = null
    private var addressEditing by mutableStateOf(false)
    private var addressValue by mutableStateOf(TextFieldValue(""))

    private val filePickerLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val reqId = pendingFileRequestId
        pendingFileRequestId = null
        if (reqId != null && ::host.isInitialized) {
            val uris = mutableListOf<String>()
            if (result.resultCode == Activity.RESULT_OK) {
                result.data?.data?.let { uris.add(it.toString()) }
                val clip = result.data?.clipData
                if (clip != null) {
                    for (i in 0 until clip.itemCount) {
                        uris.add(clip.getItemAt(i).uri.toString())
                    }
                }
            }
            host.deliverFileChooserResult(reqId, if (result.resultCode == Activity.RESULT_OK) uris else null)
        }
    }

    fun launchFileChooserForHost(requestId: Long, intent: Intent) {
        runOnUiThread {
            try {
                pendingFileRequestId = requestId
                filePickerLauncher.launch(intent)
            } catch (e: ActivityNotFoundException) {
                pendingFileRequestId = null
                host.deliverFileChooserResult(requestId, null)
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Standard window inset handling (fitsSystemWindows keeps top status bar / bottom nav clear on API 29–35).
        window.statusBarColor = android.graphics.Color.parseColor("#FFEBEE")
        window.navigationBarColor = android.graphics.Color.WHITE
        (application as M0Application).pendingActivity = this
        viewModel = ViewModelProvider(this)[BrowserViewModel::class.java]

        webContainer = FrameLayout(this).apply {
            id = android.view.View.generateViewId()
        }
        host = createOrReuseHost()
        host.attachActivity(this)
        viewModel.attachHost(host)
        host.addListener(object : BrowserHost.Listener {
            override fun onStateChanged(
                snapshot: dev.m0browser.browser.core.BrowserSnapshotDto,
                statusMessage: String?,
            ) {
                runOnUiThread { updateSecureWindowFlag(snapshot) }
            }
        })

        setContent {
            M0AppTheme {
                Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                    val state by viewModel.uiState.collectAsState()
                    val config = LocalConfiguration.current
                    val isTabletLandscape = config.screenWidthDp >= 600 && config.orientation == Configuration.ORIENTATION_LANDSCAPE
                    val selectedTab = state.snapshot?.tabs?.firstOrNull { it.tabId == state.snapshot?.selectedTabId }
                    val selectedUrl = selectedTab?.confirmedUrl ?: ""
                    // Sync address bar with current tab URL when not editing; when user focuses it,
                    // pre-fill the clean URL and select all so typing immediately replaces it.
                    // NOTE: `addressEditing` is intentionally NOT a key of LaunchedEffect. Losing focus
                    // (e.g. finger touching the "前往" button on touch-down) must never overwrite the text
                    // before the button's onClick runs on touch-up.
                    val editingNow by androidx.compose.runtime.rememberUpdatedState(addressEditing)
                    LaunchedEffect(selectedTab?.tabId, selectedUrl) {
                        if (!editingNow && addressValue.text != selectedUrl) {
                            addressValue = TextFieldValue(selectedUrl, selection = TextRange(0, selectedUrl.length))
                        }
                    }

                    Column(
                        modifier = Modifier
                            .fillMaxSize()
                            .safeDrawingPadding()
                            .imePadding(),
                    ) {
                        AddressBar(
                            value = addressValue,
                            isPrivate = selectedTab?.mode == 1u,
                            isEditing = addressEditing,
                            onValueChange = { addressValue = it },
                            onFocusChange = { focused ->
                                val gainedFocus = focused && !addressEditing
                                addressEditing = focused
                                if (gainedFocus) {
                                    val clean = selectedUrl
                                    addressValue = TextFieldValue(clean, selection = TextRange(0, clean.length))
                                }
                            },
                            onSubmit = {
                                val textToSubmit = addressValue.text
                                addressEditing = false
                                viewModel.submitInput(textToSubmit)
                            },
                        )
                        TopStatusBar(
                            privateSelected = selectedTab?.mode == 1u,
                            privateStatusLabel = state.privateStatusLabel,
                            statusMessage = state.statusMessage,
                            securityBadge = dev.m0browser.browser.NavigationSecurityPolicy.securityBadgeForUrl(selectedTab?.confirmedUrl),
                            isHttp = dev.m0browser.browser.NavigationSecurityPolicy.isHttp(selectedTab?.confirmedUrl),
                        )

                        Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
                            // Native WebView container is attached via AndroidView inside BrowserScreen content.
                            androidx.compose.ui.viewinterop.AndroidView(
                                factory = { webContainer },
                                modifier = Modifier.fillMaxSize(),
                            )

                            val selTab = state.snapshot?.tabs?.firstOrNull { it.tabId == state.snapshot?.selectedTabId }
                            if (selTab != null && !selTab.hasView && selTab.restoreUrl != null) {
                                PlaceholderOverlay(
                                    url = selTab.restoreUrl!!,
                                    onOpen = { host.openSafeRestoreUrlForTab(selTab.tabId) },
                                )
                            }

                            if (state.showTabsPanel) {
                                TabsPanel(
                                    state = state,
                                    onClose = { viewModel.toggleTabsPanel(false) },
                                    onSelect = { tid ->
                                        viewModel.selectTab(tid)
                                        viewModel.toggleTabsPanel(false)
                                    },
                                    onCloseTab = { viewModel.closeTab(it) },
                                    onNewNormal = {
                                        viewModel.openNewTab(false)
                                        viewModel.toggleTabsPanel(false)
                                    },
                                    onNewPrivate = {
                                        viewModel.openNewTab(true)
                                        viewModel.toggleTabsPanel(false)
                                    },
                                    onNewPrivateGroup = {
                                        viewModel.openNewTab(true, newSessionGroup = true)
                                        viewModel.toggleTabsPanel(false)
                                    },
                                    onCloseAllPrivate = {
                                        viewModel.closeAllPrivateTabs()
                                    },
                                )
                            }

                            if (state.showLibraryPanel) {
                                LibraryPanel(
                                    state = state,
                                    onClose = { viewModel.toggleLibraryPanel(false) },
                                    onTabChange = { viewModel.setLibraryTab(it) },
                                    onOpenUrl = { url ->
                                        viewModel.submitInput(url)
                                        viewModel.toggleLibraryPanel(false)
                                    },
                                    onClear = { scope, includeBookmarks ->
                                        viewModel.clearData(scope, includeBookmarks)
                                    },
                                )
                            }
                        }

                        if (isTabletLandscape) {
                            LandscapeTabStrip(
                                state = state,
                                onSelect = { viewModel.selectTab(it) },
                                onNewNormal = { viewModel.openNewTab(false) },
                            )
                        }

                        BottomActionBar(
                            isPrivate = selectedTab?.mode == 1u,
                            tabCount = state.snapshot?.tabs?.size ?: 0,
                            privateCount = state.snapshot?.tabs?.count { it.mode == 1u } ?: 0,
                            onBack = {
                                if (!viewModel.back()) {
                                    finish()
                                }
                            },
                            onReload = { viewModel.reload() },
                            onToggleTabs = { viewModel.toggleTabsPanel(!state.showTabsPanel) },
                            onOpenNormal = { viewModel.openNewTab(false) },
                            onOpenPrivate = { viewModel.openNewTab(true) },
                            onBookmark = { viewModel.saveBookmark() },
                            onMenu = { viewModel.toggleLibraryPanel(!state.showLibraryPanel) },
                            onClosePrivateAll = { viewModel.closeAllPrivateTabs() },
                        )
                    }
                }
            }
        }
    }

    private var placeholderHost: BrowserHost? = null
    private var placeholderBridgeRef: dev.m0browser.browser.core.BrowserBridge? = null
    private var hostReplaced: Boolean = false
    @Volatile
    private var destroyedForHost: Boolean = false

    @Volatile
    private var realBridgeReady = false

    @JvmName("hostForTest")
    fun hostForTest(): BrowserHost = host

    @JvmName("isRealBridgeReadyForTest")
    fun isRealBridgeReadyForTest(): Boolean = realBridgeReady

    @JvmName("setProfileControllerForTest")
    fun setProfileControllerForTest(pc: dev.m0browser.browser.ProfileController) {
        runOnUiThread {
            (application as M0Application).profileControllerOverride = pc
            rebuildHostWithBridge(pc)
        }
    }

    private fun createOrReuseHost(): BrowserHost {
        val app = application as M0Application
        val pc = app.ensureProfileController()
        val memBridge = dev.m0browser.browser.core.BrowserBridge.createInMemory()
        val placeholder = BrowserHost(this, memBridge, pc, webContainer)
        placeholderHost = placeholder
        placeholderBridgeRef = memBridge
        app.getBrowserBridge(onReady = { realBridge ->
            if (destroyedForHost || isFinishing || isDestroyed) return@getBrowserBridge
            switchHost(realBridge, app.ensureProfileController(), clearWebContainer = true)
            consumeAndHandleStoredIntent()
        }, onError = { err ->
            if (!destroyedForHost && !isFinishing && !isDestroyed) {
                toastBridgeError(err)
            }
        })
        // Return whatever is currently attached (realHost if callback ran synchronously, else placeholder).
        return if (::host.isInitialized) host else placeholder
    }

    private fun switchHost(
        realBridge: dev.m0browser.browser.core.BrowserBridge,
        pc: dev.m0browser.browser.ProfileController,
        clearWebContainer: Boolean,
        force: Boolean = false,
    ) {
        if (destroyedForHost || isFinishing || isDestroyed) return
        if (hostReplaced && !force) return
        if (clearWebContainer) {
            webContainer.removeAllViews()
        }
        val oldRealHost: BrowserHost? = if (::host.isInitialized) host else null
        runCatching { oldRealHost?.releaseAll() }
        runCatching { placeholderHost?.releaseAll() }
        placeholderHost = null
        placeholderBridgeRef?.let { pb -> runCatching { pb.close() } }
        placeholderBridgeRef = null

        val realHost = BrowserHost(this, realBridge, pc, webContainer)
        realHost.attachActivity(this)
        realHost.addListener(object : BrowserHost.Listener {
            override fun onStateChanged(
                snapshot: dev.m0browser.browser.core.BrowserSnapshotDto,
                statusMessage: String?,
            ) {
                runOnUiThread { updateSecureWindowFlag(snapshot) }
            }
        })
        host = realHost
        hostReplaced = true
        realBridgeReady = true
        viewModel.attachHost(realHost)

        // Restore selected tab (or open a normal tab) on the new host so the screen is never blank.
        val snap = realBridge.snapshot()
        when {
            snap.selectedTabId != null -> runCatching { realHost.selectTab(snap.selectedTabId!!) }
            snap.tabs.firstOrNull { it.mode == 0u } != null ->
                runCatching { realHost.selectTab(snap.tabs.first { it.mode == 0u }.tabId) }
            else -> runCatching { realHost.openTab(0, selectNew = true) }
        }
        if (realBridge.snapshot().selectedTabId == null) {
            runCatching { realHost.openTab(0, selectNew = true) }
        }
    }

    private fun rebuildHostWithBridge(pc: dev.m0browser.browser.ProfileController) {
        (application as M0Application).getBrowserBridge(onReady = { realBridge ->
            if (destroyedForHost || isFinishing || isDestroyed) return@getBrowserBridge
            switchHost(realBridge, pc, clearWebContainer = true, force = true)
        }, onError = { err ->
            if (!destroyedForHost && !isFinishing && !isDestroyed) toastBridgeError(err)
        })
    }

    private fun consumeAndHandleStoredIntent() {
        val current = intent ?: return
        val action = current.action
        val dataStr = current.dataString
        // Consume data so Activity recreation does not reopen the same ACTION_VIEW URL a second time.
        if (action == Intent.ACTION_VIEW) {
            setIntent(Intent(this, MainActivity::class.java).setAction(Intent.ACTION_MAIN))
        }
        viewModel.handleExternalIntent(action, dataStr)
    }

    private fun toastBridgeError(message: String) {
        android.widget.Toast.makeText(this, message, android.widget.Toast.LENGTH_LONG).show()
    }

    override fun onMultiWindowModeChanged(isInMultiWindowMode: Boolean, newConfig: Configuration) {
        super.onMultiWindowModeChanged(isInMultiWindowMode, newConfig)
        if (::host.isInitialized) updateSecureWindowFlag(host.currentSnapshot())
    }

    private fun updateSecureWindowFlag(snapshot: dev.m0browser.browser.core.BrowserSnapshotDto) {
        val selectedPrivate = snapshot.tabs.any {
            it.tabId == snapshot.selectedTabId && it.mode == 1u
        }
        // Recheck multi-window split-screen visibility.
        val hasVisiblePrivateView = host.instancesSnapshot().values.any { inst ->
            !inst.destroyed && inst.mode == 1 && inst.webView.visibility == android.view.View.VISIBLE
        }
        if (selectedPrivate || hasVisiblePrivateView) {
            window.setFlags(
                WindowManager.LayoutParams.FLAG_SECURE,
                WindowManager.LayoutParams.FLAG_SECURE,
            )
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (intent.action == Intent.ACTION_VIEW) {
            setIntent(Intent(this, MainActivity::class.java).setAction(Intent.ACTION_MAIN))
        } else {
            setIntent(intent)
        }
        viewModel.handleExternalIntent(intent.action, intent.dataString)
    }

    override fun onResume() {
        super.onResume()
        val snap = if (::host.isInitialized) host.currentSnapshot() else return
        updateSecureWindowFlag(snap)
    }

    override fun onPause() {
        if (::host.isInitialized) host.saveNormalTabsNow()
        super.onPause()
    }

    override fun onDestroy() {
        destroyedForHost = true
        if (::host.isInitialized) {
            val app = application as M0Application
            val pc = app.ensureProfileController()
            val realBridge = app.peekBrowserBridge()
            val attachedToRealBridge = realBridge != null && host.bridgeForLifecycleCheck() === realBridge
            if (isFinishing && !isChangingConfigurations && attachedToRealBridge) {
                // User left the browser screen on the real bridge: close private sessions explicitly so they
                // never resurrect from the process-shared Rust core on next launch. Never close on a placeholder bridge.
                runCatching { host.closeAllPrivateTabs() }
            }
            host.detachActivity(this)
            if (attachedToRealBridge) host.saveNormalTabsNow()
            // Release this Activity's WebViews on destroy (including rotation / config change),
            // otherwise they stay attached to the old Activity's container and keep renderer processes alive.
            // Rust unbindView checks viewId, so a newer Activity's bindings are never unbound by this.
            host.releaseAll()
            // Reconcile session openTabIds ONLY against the authoritative real Rust core bridge.
            // If the real bridge is not open yet, skip reconciliation rather than passing an empty set
            // that would wrongly close private sessions owned by the process.
            val survivingPrivate: Set<String>? = realBridge?.let { rb ->
                runCatching { rb.snapshot().tabs.filter { it.mode == 1u }.map { it.tabId }.toSet() }.getOrNull()
            }
            if (survivingPrivate != null) {
                runCatching { pc.reconcileWithOpenTabs(survivingPrivate) }
            }
        }
        runCatching { placeholderHost?.releaseAll() }
        placeholderHost = null
        placeholderBridgeRef?.let { pb -> runCatching { pb.close() } }
        placeholderBridgeRef = null
        if ((application as M0Application).pendingActivity === this) {
            (application as M0Application).pendingActivity = null
        }
        super.onDestroy()
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= android.content.ComponentCallbacks2.TRIM_MEMORY_MODERATE && ::host.isInitialized) {
            host.onTrimMemory()
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        val st = viewModel.uiState.value
        when {
            addressEditing -> {
                dismissAddressEditing()
                return
            }
            st.showTabsPanel -> {
                viewModel.toggleTabsPanel(false)
                return
            }
            st.showLibraryPanel -> {
                viewModel.toggleLibraryPanel(false)
                return
            }
            viewModel.back() -> return
            else -> super.onBackPressed()
        }
    }

    private fun dismissAddressEditing() {
        val st = viewModel.uiState.value.snapshot
        val currentUrl = st?.tabs?.firstOrNull { it.tabId == st.selectedTabId }?.confirmedUrl.orEmpty()
        addressEditing = false
        addressValue = TextFieldValue(currentUrl, selection = TextRange(0, currentUrl.length))
        currentFocus?.clearFocus()
        val imm = getSystemService(android.content.Context.INPUT_METHOD_SERVICE) as? android.view.inputmethod.InputMethodManager
        imm?.hideSoftInputFromWindow(window.decorView.windowToken, 0)
    }
}

@Composable
private fun M0AppTheme(content: @Composable () -> Unit) {
    val dark = isSystemInDarkTheme()
    MaterialTheme(colorScheme = if (dark) darkColorScheme() else lightColorScheme(), content = content)
}

@Composable
private fun TopStatusBar(privateSelected: Boolean, privateStatusLabel: String, statusMessage: String?, securityBadge: String = "", isHttp: Boolean = false) {
    Surface(color = if (isHttp) MaterialTheme.colorScheme.errorContainer else if (privateSelected) MaterialTheme.colorScheme.tertiaryContainer else MaterialTheme.colorScheme.surfaceVariant) {
        Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp)) {
            if (securityBadge.isNotEmpty()) {
                Text(
                    text = if (isHttp) "⚠ $securityBadge" else "🔒 $securityBadge",
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Bold,
                    color = if (isHttp) MaterialTheme.colorScheme.onErrorContainer else MaterialTheme.colorScheme.primary,
                    modifier = Modifier.semantics { contentDescription = if (isHttp) "connection_http_warning" else "connection_https_secure" },
                )
            }
            if (privateSelected || privateStatusLabel.isNotEmpty()) {
                Text(
                    text = if (privateSelected) "🕶 无痕模式 · 独立站点状态 · $privateStatusLabel" else "无痕状态：$privateStatusLabel",
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (!statusMessage.isNullOrBlank()) {
                Text(text = statusMessage, fontSize = 11.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

@Composable
private fun PlaceholderOverlay(url: String, onOpen: () -> Unit) {
    Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Column(
            modifier = Modifier.fillMaxSize().padding(24.dp),
            verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text("后台标签处于占位状态（按需加载）", fontWeight = FontWeight.Medium)
            Spacer(modifier = Modifier.height(8.dp))
            Text(url, fontSize = 13.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
            Spacer(modifier = Modifier.height(16.dp))
            Button(onClick = onOpen) { Text("重新打开此页") }
        }
    }
}

@Composable
private fun AddressBar(
    value: TextFieldValue,
    isPrivate: Boolean,
    isEditing: Boolean,
    onValueChange: (TextFieldValue) -> Unit,
    onFocusChange: (Boolean) -> Unit,
    onSubmit: () -> Unit,
) {
    val keyboardController = LocalSoftwareKeyboardController.current
    val focusManager = androidx.compose.ui.platform.LocalFocusManager.current
    val focusRequester = remember { FocusRequester() }
    Surface(shadowElevation = 4.dp) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 6.dp),
        ) {
            OutlinedTextField(
                // TextFieldValue (not String) preserves IME composing text and cursor position,
                // which is essential for Chinese Pinyin input and paste-then-edit.
                value = value,
                onValueChange = { onValueChange(it) },
                modifier = Modifier
                    .weight(1f)
                    .focusRequester(focusRequester)
                    .semantics { contentDescription = "address_bar" }
                    .onFocusChanged { focus -> onFocusChange(focus.isFocused) },
                singleLine = true,
                label = null,
                placeholder = { Text(if (isPrivate) "无痕搜索或输入网址" else "搜索或输入网址") },
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Go),
                keyboardActions = KeyboardActions(onGo = {
                    onSubmit()
                    focusManager.clearFocus(force = true)
                    keyboardController?.hide()
                }),
            )
            Spacer(modifier = Modifier.width(4.dp))
            Button(
                onClick = {
                    onSubmit()
                    focusManager.clearFocus(force = true)
                    keyboardController?.hide()
                },
                modifier = Modifier.semantics { contentDescription = "address_go" },
            ) { Text("前往") }
        }
    }
}

@Composable
private fun BottomActionBar(
    isPrivate: Boolean,
    tabCount: Int,
    privateCount: Int,
    onBack: () -> Unit,
    onReload: () -> Unit,
    onToggleTabs: () -> Unit,
    onOpenNormal: () -> Unit,
    onOpenPrivate: () -> Unit,
    onBookmark: () -> Unit,
    onMenu: () -> Unit,
    onClosePrivateAll: () -> Unit,
) {
    Surface(shadowElevation = 6.dp) {
        Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(2.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                TextButton(onClick = onBack) { Text("后退") }
                TextButton(onClick = onReload) { Text("刷新") }
                TextButton(onClick = onToggleTabs, modifier = Modifier.semantics { contentDescription = "tabs_button" }) {
                    Text("标签($tabCount|无痕$privateCount)")
                }
                TextButton(
                    onClick = {
                        onOpenNormal()
                    },
                    modifier = Modifier.semantics { contentDescription = "new_normal_button" },
                ) { Text("普通+") }
                TextButton(onClick = onOpenPrivate, modifier = Modifier.semantics { contentDescription = "new_private_button" }) {
                    Text("🕶 无痕+")
                }
                if (privateCount > 0) {
                    TextButton(onClick = onClosePrivateAll) { Text("关闭全部无痕") }
                }
                TextButton(onClick = onBookmark, enabled = !isPrivate) { Text("☆") }
                TextButton(onClick = onMenu) { Text("书签/历史") }
            }
        }
    }
}

@Composable
private fun LandscapeTabStrip(
    state: BrowserUiState,
    onSelect: (String) -> Unit,
    onNewNormal: () -> Unit,
) {
    Surface(color = MaterialTheme.colorScheme.surfaceVariant) {
        Row(modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(4.dp)) {
            state.snapshot?.tabs?.forEach { t ->
                val prefix = if (t.mode == 1u) "🕶 " else ""
                Text(
                    text = "$prefix${t.title.ifBlank { t.confirmedUrl.ifBlank { "新标签" } }}",
                    maxLines = 1,
                    modifier = Modifier
                        .background(if (t.isSelected) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceVariant)
                        .clickable { onSelect(t.tabId) }
                        .padding(horizontal = 10.dp, vertical = 6.dp),
                )
                Spacer(modifier = Modifier.width(4.dp))
            }
            TextButton(onClick = onNewNormal) { Text("+") }
        }
    }
}

@Composable
private fun TabsPanel(
    state: BrowserUiState,
    onClose: () -> Unit,
    onSelect: (String) -> Unit,
    onCloseTab: (String) -> Unit,
    onNewNormal: () -> Unit,
    onNewPrivate: () -> Unit,
    onNewPrivateGroup: () -> Unit,
    onCloseAllPrivate: () -> Unit,
) {
    val tabs = state.snapshot?.tabs ?: emptyList()
    val normalTabs = tabs.filter { it.mode == 0u }
    val privateTabs = tabs.filter { it.mode == 1u }
    Card(modifier = Modifier.fillMaxWidth().fillMaxSize(0.92f).padding(8.dp)) {
        Column(modifier = Modifier.fillMaxSize().padding(12.dp)) {
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text("标签列表", fontWeight = FontWeight.Bold, fontSize = 18.sp)
                TextButton(onClick = onClose) { Text("关闭面板") }
            }
            LazyColumn(modifier = Modifier.weight(1f)) {
                item {
                    Text("普通标签（${normalTabs.size}）", fontWeight = FontWeight.Bold, modifier = Modifier.padding(vertical = 6.dp))
                }
                items(normalTabs, key = { it.tabId }) { t ->
                    TabRowItem(t.tabId, t.title.ifBlank { t.confirmedUrl.ifBlank { "新普通标签" } }, t.isSelected, onSelect, onCloseTab)
                }
                item {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text("🕶 无痕标签（${privateTabs.size}）", fontWeight = FontWeight.Bold)
                        OutlinedButton(onClick = onCloseAllPrivate) { Text("一键关闭全部无痕标签") }
                    }
                    Text(
                        "无痕状态：${state.privateStatusLabel}" + if (state.pendingCleanupCount > 0) "（${state.pendingCleanupCount} 项待清理）" else "",
                        fontSize = 12.sp,
                    )
                }
                items(privateTabs, key = { it.tabId }) { t ->
                    TabRowItem(t.tabId, "🕶 " + t.title.ifBlank { t.confirmedUrl.ifBlank { "无痕标签" } }, t.isSelected, onSelect, onCloseTab)
                }
            }
            Column {
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Button(onClick = onNewNormal) { Text("新建普通标签") }
                    Button(onClick = onNewPrivate) { Text("新建无痕标签") }
                }
                TextButton(onClick = onNewPrivateGroup) { Text("新建独立无痕会话（独立 Profile）") }
            }
        }
    }
}

@Composable
private fun TabRowItem(
    tabId: String,
    label: String,
    selected: Boolean,
    onSelect: (String) -> Unit,
    onClose: (String) -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth().clickable { onSelect(tabId) }.padding(vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(
            text = (if (selected) "▶ " else "") + label,
            modifier = Modifier.weight(1f),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        TextButton(onClick = { onClose(tabId) }) { Text("关闭") }
    }
}

@Composable
private fun LibraryPanel(
    state: BrowserUiState,
    onClose: () -> Unit,
    onTabChange: (String) -> Unit,
    onOpenUrl: (String) -> Unit,
    onClear: (Int, Boolean) -> Unit,
) {
    Card(modifier = Modifier.fillMaxWidth().fillMaxSize(0.9f).padding(8.dp)) {
        Column(modifier = Modifier.fillMaxSize().padding(12.dp)) {
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text("书签与历史（本地 SQLite）", fontWeight = FontWeight.Bold, fontSize = 18.sp)
                TextButton(onClick = onClose) { Text("关闭") }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton(onClick = { onTabChange("bookmarks") }) {
                    Text(if (state.libraryTab == "bookmarks") "▶ 书签" else "书签")
                }
                TextButton(onClick = { onTabChange("history") }) {
                    Text(if (state.libraryTab == "history") "▶ 历史" else "历史")
                }
            }
            LazyColumn(modifier = Modifier.weight(1f)) {
                if (state.libraryTab == "bookmarks") {
                    items(state.bookmarks, key = { it.id }) { b ->
                        Column(modifier = Modifier.fillMaxWidth().clickable { onOpenUrl(b.url) }.padding(vertical = 6.dp)) {
                            Text(b.title.ifBlank { b.url }, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(b.url, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                        HorizontalDivider()
                    }
                } else {
                    items(state.visits, key = { it.navId }) { v ->
                        Column(modifier = Modifier.fillMaxWidth().clickable { onOpenUrl(v.url) }.padding(vertical = 6.dp)) {
                            Text(v.title.ifBlank { v.url }, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(v.url, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                        HorizontalDivider()
                    }
                }
            }
            Text("清除浏览数据（书签需显式选择）", fontWeight = FontWeight.Medium, fontSize = 13.sp)
            Row(modifier = Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                OutlinedButton(onClick = { onClear(0, false) }) { Text("仅清历史") }
                OutlinedButton(onClick = { onClear(1, false) }) { Text("清已存标签") }
                OutlinedButton(onClick = { onClear(2, false) }) { Text("清全部浏览数据") }
                OutlinedButton(onClick = { onClear(2, true) }) { Text("含书签全清") }
            }
        }
    }
}
