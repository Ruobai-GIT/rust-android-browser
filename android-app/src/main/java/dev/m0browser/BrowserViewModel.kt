package dev.m0browser

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import dev.m0browser.browser.BrowserHost
import dev.m0browser.browser.ProfileController
import dev.m0browser.browser.reconcileAfterClearData
import dev.m0browser.browser.core.BookmarkDto
import dev.m0browser.browser.core.BridgeException
import dev.m0browser.browser.core.BrowserBridge
import dev.m0browser.browser.core.BrowserSnapshotDto
import dev.m0browser.browser.core.VisitRowDto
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
)

class BrowserViewModel(app: Application) : AndroidViewModel(app) {
    private val appRef = app as M0Application
    val profileController: ProfileController = appRef.ensureProfileController()

    private val _bridge = MutableStateFlow<BrowserBridge?>(null)
    val bridge: StateFlow<BrowserBridge?> = _bridge

    private val _uiState = MutableStateFlow(BrowserUiState())
    val uiState: StateFlow<BrowserUiState> = _uiState

    private var host: BrowserHost? = null

    private val hostListener = object : BrowserHost.Listener {
        override fun onStateChanged(snapshot: BrowserSnapshotDto, statusMessage: String?) {
            _uiState.value = _uiState.value.copy(
                snapshot = snapshot,
                statusMessage = statusMessage,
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
            viewModelScope.launch { refreshLibraryInternal(created) }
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
        _uiState.value = _uiState.value.copy(
            snapshot = h.currentSnapshot(),
            statusMessage = h.lastStatusMessage ?: _uiState.value.statusMessage,
        )
        flushPendingInput()
    }

    private var fileChooserListener: BrowserHost.FileChooserListener? = null

    fun handleExternalIntent(action: String?, dataString: String?) {
        val h = host ?: return
        val b = _bridge.value ?: return
        if (action == android.content.Intent.ACTION_VIEW && !dataString.isNullOrBlank()) {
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
        if (h == null || realBridge == null || attachedBridge !== realBridge) {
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
        if (appRef.peekBrowserBridge() === attachedBridge && host != null) {
            submitInput(queued)
        } else {
            pendingUserInput = queued
        }
    }

    fun openNewTab(privateMode: Boolean, newSessionGroup: Boolean = false) {
        val h = host ?: return
        try {
            val groupId = if (newSessionGroup) "group-${java.util.UUID.randomUUID()}" else null
            h.openTab(if (privateMode) 1 else 0, selectNew = true, sessionGroupId = groupId)
        } catch (e: dev.m0browser.browser.PrivateSessionException) {
            _uiState.value = _uiState.value.copy(statusMessage = e.message)
        }
    }

    fun selectTab(tabId: String) {
        host?.selectTab(tabId)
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

    fun reload() {
        host?.reloadSelected()
    }

    fun saveBookmark() {
        val b = _bridge.value ?: return
        val h = host ?: return
        val sel = b.snapshot().selectedTabId ?: return
        try {
            b.saveBookmark(sel)
            _uiState.value = _uiState.value.copy(statusMessage = "书签已保存")
            refreshLibrary()
        } catch (e: BridgeException.PrivateWriteDenied) {
            _uiState.value = _uiState.value.copy(statusMessage = "无痕模式不支持新增书签")
        } catch (e: Throwable) {
            _uiState.value = _uiState.value.copy(statusMessage = "保存书签失败（当前更改未保存）")
        }
    }

    fun toggleTabsPanel(show: Boolean) {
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
        viewModelScope.launch {
            refreshLibraryInternal(b)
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
        val h = host ?: return
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) {
                b.clearData(scope.toUInt(), includeBookmarks)
            }
            withContext(Dispatchers.Main) {
                h.reconcileAfterClearData(result.savedTabsCleared, scope == 2, result.siteDataCleared)
                val msg = when (scope) {
                    0 -> "已清除历史记录；当前打开的普通标签仍然保留"
                    1 -> "已清除已保存的普通标签记录"
                    2 -> if (includeBookmarks) "已清除全部浏览数据与书签（站点配置删除已提交）" else "已清除浏览数据（书签按设置保留）"
                    3 -> "已清除全部书签"
                    else -> "已请求清理站点数据（部分磁盘项可能异步清理）"
                }
                _uiState.value = _uiState.value.copy(
                    snapshot = b.snapshot(),
                    statusMessage = msg,
                )
                refreshLibrary()
            }
        }
    }

    override fun onCleared() {
        removeProfileListener?.invoke()
        host?.removeListener(hostListener)
        fileChooserListener?.let { host?.removeListener(it) }
        fileChooserListener = null
        host = null
        super.onCleared()
    }
}
