package dev.m0browser

import android.app.Application
import android.net.Uri
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import dev.m0browser.browser.BrowserHost
import dev.m0browser.browser.AppLinkOffer
import dev.m0browser.browser.AppLinks
import dev.m0browser.browser.AppTarget
import dev.m0browser.browser.NavigationSecurityPolicy
import dev.m0browser.browser.ProfileController
import dev.m0browser.browser.reconcileAfterClearData
import dev.m0browser.browser.core.BookmarkDto
import dev.m0browser.browser.core.BridgeException
import dev.m0browser.browser.core.BrowserBridge
import dev.m0browser.browser.core.BrowserSnapshotDto
import dev.m0browser.browser.core.ViewBindingDto
import dev.m0browser.browser.core.VisitRowDto
import dev.m0browser.browser.download.DownloadRequest
import dev.m0browser.ui.TabPreviews
import kotlinx.coroutines.Job
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

class DownloadOffer(val binding: ViewBindingDto, val request: DownloadRequest) {
    internal fun stillCurrent(snapshot: BrowserSnapshotDto, page: BrowserHost.ViewInstance?): Boolean {
        if (snapshot.selectedTabId != binding.tabId) return false
        if (page != null) return page.binding == binding && page.sessionId == request.session &&
            (page.mode == 1) == (request.session != null)
        // A native, uncredentialed download can still be confirmed after losing the renderer.
        // Never carry an offer across navigation, a replacement WebView or a private session.
        return request.session == null && snapshot.tabs.any {
            it.tabId == binding.tabId && it.mode == 0u && it.navSeq == binding.navSeq && !it.hasView && !it.loading
        }
    }
}

data class ReadingEntry(val url: String, val title: String, val added: Long)

enum class BrowserPanel { Page, Start, Library, Downloads }

data class BrowserUiState(
    val snapshot: BrowserSnapshotDto? = null,
    val statusMessage: String? = null,
    val showTabsPanel: Boolean = false,
    val panel: BrowserPanel? = null,
    val appLink: AppLinkOffer? = null,
    val downloadOffer: DownloadOffer? = null,
    val libraryTab: String = "bookmarks", // bookmarks | reading | history
    val readingList: List<ReadingEntry> = emptyList(),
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
    val downloads = appRef.downloads

    private val _bridge = MutableStateFlow<BrowserBridge?>(null)
    val bridge: StateFlow<BrowserBridge?> = _bridge

    // The reading queue is independent of Rust bookmarks. A single entry can be updated
    // without rewriting the rest, and normal schema upgrades leave both collections intact.
    private val reading = app.getSharedPreferences("reading_list", Application.MODE_PRIVATE)
    private val _uiState = MutableStateFlow(BrowserUiState(readingList = reading.all.mapNotNull { (url, value) ->
        if (value !is String || !NavigationSecurityPolicy.isAllowedExternalViewUri(url)) return@mapNotNull null
        runCatching {
            val row = JSONObject(value)
            ReadingEntry(url, row.getString("title"), row.getLong("added"))
        }.getOrNull()
    }.sortedByDescending { it.added }))
    val uiState: StateFlow<BrowserUiState> = _uiState

    private var host: BrowserHost? = null
    private val linkSettings = app.getSharedPreferences("app_links", Application.MODE_PRIVATE)
    private data class PendingInput(val text: String, val previousBinding: ViewBindingDto? = null)
    private var pendingInput: PendingInput? = null
    private var libraryJob: Job? = null
    internal val previews = TabPreviews()

    // The UI already has a snapshot. Avoid another Rust round trip on each recomposition.
    internal fun selectedView(): BrowserHost.ViewInstance? = uiState.value.snapshot?.selectedTabId?.let { host?.getViewInstance(it) }

    private fun capturePreview() {
        val tab = uiState.value.selectedTab ?: return
        val view = host?.getViewInstance(tab.tabId)?.webView ?: return
        previews.capture(tab, view)
    }

    private val hostListener = object : BrowserHost.Listener {
        override fun onVisitRecorded() = refreshLibrary()

        override fun onDownloadRequested(binding: ViewBindingDto, request: DownloadRequest) {
            val state = uiState.value
            if (state.showTabsPanel || state.panel != null || state.downloadOffer != null || state.appLink != null) return
            if (selectedView()?.binding != binding) return
            _uiState.value = state.copy(downloadOffer = DownloadOffer(binding, request), statusMessage = null)
        }

        override fun onAppLinkRequested(offer: AppLinkOffer): Boolean {
            val state = uiState.value
            if (state.showTabsPanel || state.panel != null || state.downloadOffer != null ||
                state.appLink != null || state.activePage?.confirmedUrl != offer.source ||
                selectedView()?.binding != offer.binding || appRef.pendingActivity?.lifecycle?.currentState != Lifecycle.State.RESUMED) return false
            if (!offer.privateMode && keepLinksOnWeb(offer.source)) {
                host?.continueOnWeb(offer)
                if (offer.link.webUrl == null) _uiState.value = state.copy(statusMessage = "此网站已设置为留在浏览器中")
                return true
            }
            _uiState.value = state.copy(appLink = offer, statusMessage = null)
            return true
        }

        override fun onStateChanged(snapshot: BrowserSnapshotDto, statusMessage: String?) {
            val page = snapshot.selectedTabId?.let { host?.getViewInstance(it) }
            previews.retain(snapshot.tabs)
            _uiState.value = _uiState.value.copy(
                snapshot = snapshot,
                appLink = uiState.value.appLink?.takeIf {
                    page != null && it.binding == page.binding && it.source == page.lastTopUrl && page.lastManualError == null
                },
                downloadOffer = uiState.value.downloadOffer?.takeIf { it.stillCurrent(snapshot, page) },
                panel = uiState.value.panel?.takeIf { uiState.value.selectedTab == null ||
                    uiState.value.snapshot?.selectedTabId == snapshot.selectedTabId },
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

    private val removeProfileListener = profileController.addListener(profileListener)

    fun attachHost(h: BrowserHost) {
        if (host === h) return
        host?.let { old ->
            old.removeListener(hostListener)
            fileChooserListener?.let { old.removeListener(it) }
        }
        host = h
        // The Activity attaches only its real host. A separate database callback could arrive
        // after a synchronous Activity callback and lose the first external navigation.
        _bridge.value = h.bridgeForLifecycleCheck()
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
        refreshLibrary()
    }

    private var fileChooserListener: BrowserHost.FileChooserListener? = null

    private fun siteKey(url: String): String? {
        val uri = Uri.parse(url)
        val host = uri.host?.lowercase() ?: return null
        return "${uri.scheme}://$host:${uri.port}"
    }

    fun keepLinksOnWeb(url: String): Boolean = siteKey(url)?.let { linkSettings.getBoolean(it, false) } == true

    fun setKeepLinksOnWeb(url: String, enabled: Boolean) {
        val tab = uiState.value.activePage ?: return
        if (tab.mode != 0u || tab.confirmedUrl != url) return
        val key = siteKey(url) ?: return
        val edit = linkSettings.edit()
        if (enabled) edit.putBoolean(key, true) else edit.remove(key)
        edit.apply()
    }

    fun dismissAppLink() {
        if (uiState.value.appLink != null) _uiState.value = uiState.value.copy(appLink = null)
    }

    fun resolveAppLink(offer: AppLinkOffer, app: AppTarget?) {
        val h = host ?: return
        if (uiState.value.appLink !== offer) return
        dismissAppLink()
        val activity = appRef.pendingActivity ?: return
        if (activity.lifecycle.currentState != Lifecycle.State.RESUMED || !h.isCurrentLink(offer)) return
        if (app == null) {
            h.continueOnWeb(offer)
            return
        }
        if (app !in offer.targets) return
        if (app in AppLinks.targets(activity, offer.link)) {
            try {
                activity.startActivity(offer.link.intent(app.packageName))
                return
            } catch (_: android.content.ActivityNotFoundException) {
                // The app might have been removed since the user saw the prompt.
            } catch (_: SecurityException) {
                // Respect Android's restrictions and stay on the web.
            }
        }
        _uiState.value = uiState.value.copy(statusMessage = "无法打开此应用，已留在浏览器中")
        h.continueOnWeb(offer)
    }

    fun openExternalUrl(url: String) {
        val h = checkNotNull(host)
        capturePreview()
        _uiState.value = uiState.value.copy(panel = null, showTabsPanel = false, downloadOffer = null, appLink = null)
        h.openExternalViewUrl(url)
    }

    fun showPanel(panel: BrowserPanel, section: String = uiState.value.libraryTab) {
        _uiState.value = uiState.value.copy(panel = panel, libraryTab = section, showTabsPanel = false,
            downloadOffer = null, appLink = null)
        if (panel == BrowserPanel.Library) refreshLibrary()
    }

    fun openDownloads() = showPanel(BrowserPanel.Downloads)
    fun openLibrary(tab: String) = showPanel(BrowserPanel.Library, tab)

    fun dismissPanel() {
        _uiState.value = uiState.value.copy(panel = null)
    }

    fun dismissDownloadOffer() {
        _uiState.value = uiState.value.copy(downloadOffer = null)
    }

    fun confirmDownload(offer: DownloadOffer, count: Int): Boolean {
        val current = host ?: return false
        if (uiState.value.downloadOffer !== offer ||
            !offer.stillCurrent(current.currentSnapshot(), current.getViewInstance(offer.binding.tabId))) return false
        downloads.enqueue(offer.request, count)
        dismissDownloadOffer()
        return true
    }

    fun submitInput(text: String): String {
        if (text.isBlank()) {
            _uiState.value = _uiState.value.copy(statusMessage = "请输入网址或搜索内容")
            return "noop"
        }
        val h = host
        if (h == null) {
            // Only the real host is attached, so the UI never waits on the database lock.
            pendingInput = PendingInput(text.trim())
            _uiState.value = _uiState.value.copy(statusMessage = "浏览器内核初始化中，马上为你打开…")
            return "queued"
        }
        val sel = h.currentSnapshot().selectedTabId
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

    fun retainInitialNavigation(current: BrowserHost) {
        if (current !== host || pendingInput != null) return
        // Unbinding the old WebView discards its navigation round. Ask Rust while that
        // binding is still current, and keep the approved first load only in this ViewModel.
        val binding = current.getSelectedViewInstance()?.binding ?: return
        val url = current.bridgeForLifecycleCheck().initialUrlForRecreation(binding) ?: return
        pendingInput = PendingInput(url, binding)
    }

    private fun flushPendingInput() {
        val queued = pendingInput ?: return
        pendingInput = null
        val previous = queued.previousBinding
        if (previous != null) {
            val tab = uiState.value.selectedTab ?: return
            if (tab.tabId != previous.tabId || tab.navSeq != previous.navSeq || tab.mode != 0u ||
                tab.loading || tab.confirmedUrl.isNotEmpty() || tab.needsManualRetry) return
        }
        submitInput(queued.text)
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
        val current = host ?: return
        try {
            current.closeTab(tabId)
        } catch (_: BridgeException) {
            // The delete and the selection of a neighbour are distinct storage operations.
            // Reconcile once with the core instead of replaying a close on lifecycle changes.
            hostListener.onStateChanged(current.currentSnapshot(), "未能保存标签页更改")
        }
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

    fun saveForReading(expectedUrl: String) {
        val state = uiState.value
        val page = state.activePage ?: return
        val url = page.confirmedUrl
        if (page.mode != 0u || url != expectedUrl || state.readingList.any { it.url == url }) return
        if (!NavigationSecurityPolicy.isAllowedExternalViewUri(url) || url.length > 8192) {
            _uiState.value = state.copy(statusMessage = "此网址无法加入阅读列表")
            return
        }
        val item = ReadingEntry(url, page.title.take(512), System.currentTimeMillis())
        reading.edit().putString(url, JSONObject().put("title", item.title).put("added", item.added).toString()).apply()
        _uiState.value = state.copy(readingList = listOf(item) + state.readingList, statusMessage = "已加入阅读列表")
    }

    fun removeFromReading(url: String) {
        val state = uiState.value
        if (state.selectedTab?.mode != 0u) return
        reading.edit().remove(url).apply()
        _uiState.value = state.copy(readingList = state.readingList.filterNot { it.url == url }, statusMessage = "已从阅读列表移除")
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
        if (show) dismissAppLink()
        if (show) capturePreview()
        _uiState.value = uiState.value.copy(showTabsPanel = show, panel = if (show) null else uiState.value.panel)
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
                if (result.siteDataCleared || scope == 2 || scope == 0) linkSettings.edit().clear().apply()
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
        removeProfileListener()
        host?.removeListener(hostListener)
        fileChooserListener?.let { host?.removeListener(it) }
        fileChooserListener = null
        host = null
        super.onCleared()
    }
}
