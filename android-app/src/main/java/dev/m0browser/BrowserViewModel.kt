package dev.m0browser

import android.app.Application
import android.webkit.WebView
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import dev.m0browser.browser.BrowserHost
import dev.m0browser.browser.NavigationSecurityPolicy
import dev.m0browser.browser.ProfileController
import dev.m0browser.browser.reconcileAfterClearData
import dev.m0browser.browser.core.BookmarkDto
import dev.m0browser.browser.core.BridgeException
import dev.m0browser.browser.core.BrowserBridge
import dev.m0browser.browser.core.BrowserSnapshotDto
import dev.m0browser.browser.core.VisitRowDto
import dev.m0browser.ui.TabPreviews
import kotlinx.coroutines.Job
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class BrowserUiState(
    val snapshot: BrowserSnapshotDto? = null,
    val statusMessage: String? = null,
    val showTabsPanel: Boolean = false,
    val showLibraryPanel: Boolean = false,
    val libraryTab: String = "bookmarks", // bookmarks | history
    val bookmarks: List<BookmarkDto> = emptyList(),
    val visits: List<VisitRowDto> = emptyList(),
    val privateStatusLabel: String = "",
    val privateSupported: Boolean = true,
    val pendingCleanupCount: Int = 0,
    val canGoBack: Boolean = false,
    val canGoForward: Boolean = false,
    val pageError: String? = null,
) {
    val tabs get() = snapshot?.tabs.orEmpty()
    val selectedTab get() = tabs.firstOrNull { it.tabId == snapshot?.selectedTabId }
    val paused get() = selectedTab?.let { !it.hasView && (it.confirmedUrl.isNotBlank() || !it.restoreUrl.isNullOrBlank()) } == true
    // During navigation confirmedUrl still describes the previous document.
    val activePage get() = selectedTab?.takeIf {
        it.hasView && !it.loading && pageError == null && NavigationSecurityPolicy.isWebUrl(it.confirmedUrl)
    }
    val showSecureConnection get() = NavigationSecurityPolicy.isHttps(activePage?.confirmedUrl)
}

class BrowserViewModel(app: Application) : AndroidViewModel(app) {
    private val appRef = app as M0Application
    val profileController: ProfileController = appRef.ensureProfileController()

    private val _bridge = MutableStateFlow<BrowserBridge?>(null)
    val bridge: StateFlow<BrowserBridge?> = _bridge

    private val _uiState = MutableStateFlow(BrowserUiState())
    val uiState: StateFlow<BrowserUiState> = _uiState

    private var host: BrowserHost? = null
    private var libraryJob: Job? = null
    internal val previews = TabPreviews()

    fun selectedWebView(): WebView? = host?.getSelectedViewInstance()?.webView

    private fun capturePreview() {
        val tab = uiState.value.selectedTab ?: return
        val view = host?.getViewInstance(tab.tabId)?.webView ?: return
        previews.capture(tab, view)
    }

    private val hostListener = object : BrowserHost.Listener {
        override fun onVisitRecorded() = refreshLibrary()

        override fun onStateChanged(snapshot: BrowserSnapshotDto, statusMessage: String?) {
            val page = snapshot.selectedTabId?.let { host?.getViewInstance(it) }
            previews.retain(snapshot.tabs)
            _uiState.value = _uiState.value.copy(
                snapshot = snapshot,
                statusMessage = statusMessage,
                canGoBack = page?.webView?.canGoBack() == true,
                canGoForward = page?.webView?.canGoForward() == true,
                pageError = page?.lastManualError,
                privateStatusLabel = profileController.statusState.label,
                privateSupported = profileController.multiProfileSupported,
                pendingCleanupCount = profileController.pendingNames.size,
            )
        }
    }

    private val profileListener = {
        _uiState.value = _uiState.value.copy(
            privateStatusLabel = profileController.statusState.label,
            privateSupported = profileController.multiProfileSupported,
            pendingCleanupCount = profileController.pendingNames.size,
        )
    }

    private var removeProfileListener: (() -> Unit)? = null

    init {
        appRef.getBrowserBridge(onReady = { created ->
            _bridge.value = created
            flushPendingInput()
            _uiState.value = _uiState.value.copy(
                snapshot = created.snapshot(),
                privateSupported = profileController.isFeatureSupportedNow(),
                privateStatusLabel = profileController.statusState.label,
            )
            removeProfileListener = profileController.addListener(profileListener)
            refreshLibrary()
        })
    }

    fun attachHost(h: BrowserHost) {
        if (host === h) return
        host?.let { old ->
            old.removeListener(hostListener)
            fileChooserListener?.let { old.removeListener(it) }
        }
        host = h
        h.addListener(hostListener)
        val fcl = object : BrowserHost.FileChooserListener {
            override fun onStateChanged(snapshot: BrowserSnapshotDto, statusMessage: String?) = Unit
            override fun onFileChooserRequested(requestId: Long, intent: android.content.Intent) {
                (getApplication<Application>() as M0Application).pendingActivity?.launchFileChooserForHost(requestId, intent)
            }
        }
        fileChooserListener = fcl
        h.addListener(fcl)
        // Emit current snapshot immediately when switching hosts (e.g. after Activity recreation),
        // so UI never stays on a stale/empty snapshot while waiting for the next event.
        hostListener.onStateChanged(h.currentSnapshot(), h.lastStatusMessage)
        flushPendingInput()
    }

    private var fileChooserListener: BrowserHost.FileChooserListener? = null

    fun handleExternalIntent(action: String?, dataString: String?) {
        val h = host ?: return
        val b = _bridge.value ?: return
        if (action == android.content.Intent.ACTION_VIEW && !dataString.isNullOrBlank()) {
            capturePreview()
            toggleLibraryPanel(false)
            h.openExternalViewUrl(dataString)
            return
        }
        val snap = b.snapshot()
        if (snap.selectedTabId == null) {
            h.openTab(0, selectNew = true)
        }
    }

    fun submitInput(text: String): String {
        if (text.isBlank()) {
            _uiState.value = _uiState.value.copy(statusMessage = "请输入网址或搜索内容")
            return "noop"
        }
        val h = host
        val realBridge = appRef.peekBrowserBridge()
        val attachedBridge = _bridge.value
        if (h == null || realBridge == null || attachedBridge !== realBridge || h.bridgeForLifecycleCheck() !== realBridge) {
            // Bridge is still initializing on its background thread: queue the input and run it
            // immediately once ready instead of silently dropping what the user typed.
            pendingUserInput = text.trim()
            _uiState.value = _uiState.value.copy(statusMessage = "浏览器内核初始化中，马上为你打开…")
            flushPendingInput()
            return "queued"
        }
        val sel = _bridge.value?.snapshot()?.selectedTabId
            ?: try {
                h.openTab(0, selectNew = true)
            } catch (t: Throwable) {
                _uiState.value = _uiState.value.copy(statusMessage = "无法创建标签页：${t.message}")
                return "error"
            }
        return try {
            h.submitAddressInput(sel, text.trim(), BrowserHost.DEFAULT_SEARCH_ENGINE_ID)
        } catch (e: dev.m0browser.browser.PrivateSessionException) {
            _uiState.value = _uiState.value.copy(statusMessage = e.message)
            "error"
        }
    }

    @Volatile
    private var pendingUserInput: String? = null

    private fun flushPendingInput() {
        if (_bridge.value == null) return
        val queued = pendingUserInput ?: return
        pendingUserInput = null
        val attachedBridge = _bridge.value
        if (appRef.peekBrowserBridge() === attachedBridge && host?.bridgeForLifecycleCheck() === attachedBridge) {
            submitInput(queued)
        } else {
            pendingUserInput = queued
        }
    }

    fun openNewTab(privateMode: Boolean, newSessionGroup: Boolean = false): Boolean {
        val h = host ?: return false
        if (h.bridgeForLifecycleCheck() !== _bridge.value) return false
        if (!uiState.value.showTabsPanel) capturePreview()
        return try {
            val groupId = when {
                !privateMode -> null
                newSessionGroup -> "group-${java.util.UUID.randomUUID()}"
                else -> uiState.value.selectedTab?.tabId?.let(profileController::groupIdForTab)
            }
            h.openTab(if (privateMode) 1 else 0, selectNew = true, sessionGroupId = groupId)
            true
        } catch (e: dev.m0browser.browser.PrivateSessionException) {
            _uiState.value = _uiState.value.copy(statusMessage = e.message)
            false
        } catch (_: BridgeException) {
            _uiState.value = _uiState.value.copy(statusMessage = "无法创建标签页")
            false
        }
    }

    fun selectTab(tabId: String): Boolean {
        if (!uiState.value.showTabsPanel) capturePreview()
        val h = host ?: return false
        h.selectTab(tabId)
        val state = uiState.value
        return state.selectedTab?.tabId == tabId && (state.paused || h.getViewInstance(tabId) != null)
    }

    fun closeTab(tabId: String) {
        host?.closeTab(tabId)
    }

    fun closeAllPrivateTabs() {
        host?.closeAllPrivateTabs()
    }

    fun back(): Boolean {
        return host?.goBackSelected() ?: false
    }

    fun forward() {
        host?.goForwardSelected()
    }

    fun reopen() {
        val tab = uiState.value.selectedTab ?: return
        // Only a user gesture can retry a confirmed URL excluded from automatic restoration.
        val target = tab.restoreUrl ?: tab.confirmedUrl
        if (NavigationSecurityPolicy.isAllowedExternalViewUri(target)) submitInput(target)
    }

    fun reload() {
        host?.reloadSelected()
    }

    fun saveBookmark() {
        val selected = uiState.value.activePage ?: return
        editBookmark("已添加到收藏夹") { it.saveBookmark(selected.tabId) }
    }

    fun addFavorite(address: String, title: String): Boolean =
        editBookmark("已添加到收藏夹") { it.addFavorite(address, title) }

    fun removeBookmark(id: String) {
        editBookmark("已删除书签") { it.removeBookmark(id) }
    }

    private fun editBookmark(success: String, action: (BrowserBridge) -> Unit): Boolean {
        val b = _bridge.value ?: return false
        val message = try {
            action(b)
            refreshLibrary()
            success
        } catch (_: BridgeException.PrivateWriteDenied) {
            "无痕模式不支持修改书签"
        } catch (_: BridgeException.InvalidInput) {
            "请输入有效的网址"
        } catch (_: BridgeException) {
            "保存书签失败（当前更改未保存）"
        }
        _uiState.value = _uiState.value.copy(statusMessage = message)
        return message == success
    }

    fun toggleTabsPanel(show: Boolean) {
        if (show) capturePreview()
        _uiState.value = _uiState.value.copy(showTabsPanel = show, showLibraryPanel = if (show) false else _uiState.value.showLibraryPanel)
    }

    fun toggleLibraryPanel(show: Boolean) {
        _uiState.value = _uiState.value.copy(
            showLibraryPanel = show,
            showTabsPanel = false,
        )
        if (show) refreshLibrary()
    }

    fun setLibraryTab(tab: String) {
        _uiState.value = _uiState.value.copy(libraryTab = tab)
        refreshLibrary()
    }

    fun refreshLibrary() {
        val b = _bridge.value ?: return
        libraryJob?.cancel()
        libraryJob = viewModelScope.launch {
            try {
                refreshLibraryInternal(b)
            } catch (_: BridgeException) {
                _uiState.value = _uiState.value.copy(statusMessage = "无法读取书签和历史记录")
            }
        }
    }

    private suspend fun refreshLibraryInternal(b: BrowserBridge) {
        val (bms, vs) = withContext(Dispatchers.IO) {
            val bPage = b.listBookmarks("", null, 100u)
            val vPage = b.listVisits("", null, 100u)
            Pair(bPage.items, vPage.items)
        }
        _uiState.value = _uiState.value.copy(bookmarks = bms, visits = vs)
    }

    fun clearData(scope: Int, includeBookmarks: Boolean = false) {
        val b = _bridge.value ?: return
        viewModelScope.launch {
            try {
                val result = withContext(Dispatchers.IO) { b.clearData(scope.toUInt(), includeBookmarks) }
                host?.reconcileAfterClearData(result.savedTabsCleared, scope == 2, result.siteDataCleared)
                if (result.savedTabsCleared || result.siteDataCleared) previews.clear()
                // A saved-tab clear can leave only a hidden private WebView. Stay in normal mode.
                if (result.savedTabsCleared && b.snapshot().tabs.none { it.mode == 0u }) openNewTab(false)
                val msg = when (scope) {
                    0 -> "已清除历史记录，保留当前标签页"
                    1 -> "已关闭普通标签页并清除保存的标签记录"
                    2 -> if (includeBookmarks) "已关闭全部标签页并清除历史记录和书签" else "已关闭全部标签页并清除历史记录"
                    3 -> "已清除全部书签"
                    else -> "已请求清理站点数据（部分磁盘项可能异步清理）"
                }
                _uiState.value = _uiState.value.copy(
                    snapshot = b.snapshot(),
                    statusMessage = msg,
                )
                refreshLibrary()
            } catch (_: BridgeException) {
                _uiState.value = _uiState.value.copy(statusMessage = "清除失败，请重试")
            }
        }
    }

    override fun onCleared() {
        previews.clear()
        removeProfileListener?.invoke()
        host?.removeListener(hostListener)
        fileChooserListener?.let { host?.removeListener(it) }
        fileChooserListener = null
        host = null
        super.onCleared()
    }
}
