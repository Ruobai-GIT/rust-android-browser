package dev.m0browser.browser

import android.annotation.SuppressLint
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.net.http.SslError
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.webkit.GeolocationPermissions
import android.webkit.PermissionRequest
import android.webkit.RenderProcessGoneDetail
import android.webkit.SslErrorHandler
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import androidx.webkit.WebViewAssetLoader
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import dev.m0browser.browser.core.BridgeException
import dev.m0browser.browser.core.BrowserBridge
import dev.m0browser.browser.core.BrowserSnapshotDto
import dev.m0browser.browser.core.TabInfoDto
import dev.m0browser.browser.core.ViewBindingDto
import dev.m0browser.browser.download.DownloadRequest
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.lang.ref.WeakReference
import java.util.LinkedHashMap

// Bounded retry only for transient mapping anomalies. With pre-allocation orphan disk reconciliation
// in ProfileController, genuine prior-process orphan dirs are reclaimed BEFORE setProfile, so normal
// allocation gets a fresh Profile N on attempt 1. Never loop 64 times creating polluted Entry records.
private const val MAX_BINDING_ATTEMPTS: Int = 3

class BrowserHost(
    context: Context,
    private val bridge: BrowserBridge,
    private val profileController: ProfileController,
    private val container: FrameLayout,
    private val lowMemoryDevice: Boolean = false,
) {
    class ViewInstance(
        val tabId: String,
        val mode: Int,
        val viewId: Long,
        binding: ViewBindingDto,
        val webView: WebView,
        var profileName: String? = null,
        var sessionId: String? = null,
        // Last COMMITTED top-level document URL (only advanced on commit/finish, never on an
        // uncommitted load start). Used for HTTPS->HTTP downgrade warnings AND file-chooser topOrigin,
        // so a pending or SSL-blocked navigation can never spoof the displayed document's origin.
        var lastTopUrl: String = "",
        // Snapshot of lastTopUrl at the start of the current navigation round (used to preserve
        // HTTPS->HTTP downgrade warning across onPageStarted / onPageCommitVisible / onPageFinished).
        var navStartTopUrl: String = "",
        var destroyed: Boolean = false,
        val redirectUrls: MutableSet<String> = mutableSetOf(),
        var lastManualError: String? = null,
        val callbackTracker: NavigationCallbackTracker = NavigationCallbackTracker(),
        var sslErrorPending: Boolean = false,
        var pageStatus: String? = null,
    ) {
        // Keep high-frequency visual progress out of browser snapshots and security decisions.
        private val progress = MutableStateFlow(0)
        var binding: ViewBindingDto = binding
            set(value) {
                if (field.navSeq != value.navSeq) progress.value = 0
                field = value
            }
        val loadProgress: StateFlow<Int> get() = progress
        internal fun reportProgress(percent: Int) { progress.value = percent.coerceIn(0, 100) }
    }

    interface Listener {
        fun onStateChanged(snapshot: BrowserSnapshotDto, statusMessage: String?)
        fun onVisitRecorded() = Unit
        fun onDownloadRequested(binding: ViewBindingDto, request: DownloadRequest) = Unit
        fun onAppLinkRequested(offer: AppLinkOffer): Boolean = false
    }

    fun interface FileChooserListener : Listener {
        fun onFileChooserRequested(requestId: Long, intent: Intent)
        override fun onStateChanged(snapshot: BrowserSnapshotDto, statusMessage: String?) = Unit
    }

    private val appContext: Context = context.applicationContext
    private val fileChooserRules = FileChooserRules()
    private val savedBundles = object : LinkedHashMap<String, Pair<Long, Bundle>>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Pair<Long, Bundle>>?): Boolean =
            size > MAX_SAVED_BUNDLES
    }

    private val instances = LinkedHashMap<String, ViewInstance>()
    private val viewInstanceByWebView = java.util.IdentityHashMap<WebView, ViewInstance>()
    private val protectedTabIds = mutableSetOf<String>()
    private val listeners = mutableListOf<Listener>()
    private var activityRef: WeakReference<Activity>? = null
    private val pendingPrivateTabIds = mutableSetOf<String>()
    private var pendingFileChooserCallback: ValueCallback<Array<Uri>>? = null
    private var pendingFileChooserRequestId: Long? = null

    @Volatile
    var lastStatusMessage: String? = null
        private set

    @Volatile
    var lastSelectedLoadStartedMs: Long = 0L
        private set

    @Volatile
    var lastSelectedFirstPaintMs: Long? = null
        private set

    val assetLoader: WebViewAssetLoader by lazy {
        WebViewAssetLoader.Builder()
            .addPathHandler("/test/", WebViewAssetLoader.PathHandler { path -> TestPages.response(path) })
            .build()
    }

    fun attachActivity(activity: Activity) {
        activityRef = WeakReference(activity)
    }

    fun detachActivity(activity: Activity) {
        if (activityRef?.get() === activity) {
            activityRef?.clear()
        }
        cancelPendingFileChooser()
    }

    fun addListener(listener: Listener) {
        synchronized(listeners) { listeners.add(listener) }
    }

    fun removeListener(listener: Listener) {
        synchronized(listeners) { listeners.remove(listener) }
    }

    // Background WebViews can finish after a tab switch. Never carry their URLs, queries or
    // security messages into the selected tab, particularly across a private/normal switch.
    private var lastSelectedId: String? = null

    private fun emitPageState(inst: ViewInstance, status: String) {
        inst.pageStatus = status
        emitState(source = inst)
    }

    private fun emitState(status: String? = null, source: ViewInstance? = null) {
        val snap = bridge.snapshot()
        val selectedId = snap.selectedTabId
        lastStatusMessage = when {
            status != null -> status
            selectedId != lastSelectedId || source?.tabId == selectedId -> instances[selectedId]?.pageStatus
            else -> lastStatusMessage
        }
        lastSelectedId = selectedId
        val copy = synchronized(listeners) { listeners.toList() }
        for (l in copy) {
            try {
                l.onStateChanged(snap, lastStatusMessage)
            } catch (_: Throwable) {
            }
        }
    }

    fun currentSnapshot(): BrowserSnapshotDto = bridge.snapshot()
    internal fun bridgeForLifecycleCheck(): BrowserBridge = bridge
    fun bridgePrivateCount(): Int = bridge.snapshot().tabs.count { it.mode == 1u }
    fun instancesSnapshot(): Map<String, ViewInstance> = instances.toMap()
    fun liveWebViewCount(): Int = instances.values.count { !it.destroyed }
    fun livePrivateWebViewCount(): Int = instances.values.count { !it.destroyed && it.mode == 1 }
    fun liveNormalWebViewCount(): Int = instances.values.count { !it.destroyed && it.mode == 0 }

    fun liveProfileNames(): List<String> = instances.values
        .filter { !it.destroyed && it.profileName != null }
        .mapNotNull { it.profileName }

    fun getViewInstance(tabId: String): ViewInstance? = instances[tabId]?.takeIf { !it.destroyed }
    fun getSelectedViewInstance(): ViewInstance? {
        val sel = bridge.snapshot().selectedTabId ?: return null
        return instances[sel]?.takeIf { !it.destroyed }
    }

    @Throws(PrivateSessionException::class, BridgeException::class)
    fun openTab(mode: Int, selectNew: Boolean = true, initialInput: String? = null, sessionGroupId: String? = null): String {
        ensureMainThread()
        if (mode == 1 && !profileController.isFeatureSupportedNow()) {
            profileController.acquireOrCreateSessionForTab("__capability_probe__")
        }
        val before = bridge.snapshot()
        val beforeIds = before.tabs.map { it.tabId }.toSet()
        val snap = bridge.openTab(mode.toUInt(), selectNew)
        val newTab = snap.tabs.firstOrNull { it.tabId !in beforeIds }
            ?: snap.tabs.firstOrNull { it.tabId == snap.selectedTabId }
            ?: throw BridgeException.TabNotFound("tab not found")
        val tabId = newTab.tabId

        if (mode == 1) {
            try {
                profileController.acquireOrCreateSessionForTab(tabId, sessionGroupId)
                if (selectNew) {
                    bridge.selectTab(tabId)
                    try {
                        ensureViewForTab(tabId, initialUrl = initialInput, sessionGroupId = sessionGroupId)
                    } catch (e: PrivateSessionException) {
                        profileController.releaseTabRegistrationOnly(tabId)
                        bridge.closeTab(tabId)
                        throw e
                    }
                    applyViewBudget()
                    renderSelectedTab()
                } else {
                    pendingPrivateTabIds.add(tabId)
                }
            } catch (e: PrivateSessionException) {
                profileController.releaseTabRegistrationOnly(tabId)
                if (bridge.snapshot().tabs.any { it.tabId == tabId }) {
                    bridge.closeTab(tabId)
                }
                before.selectedTabId?.let { bridge.selectTab(it) }
                renderSelectedTab()
                emitState(e.message)
                throw e
            }
        } else if (selectNew) {
            ensureViewForTab(tabId, initialUrl = initialInput)
            applyViewBudget()
            renderSelectedTab()
        }

        emitState()
        return tabId
    }

    fun selectTab(tabId: String) {
        ensureMainThread()
        val previous = bridge.snapshot().selectedTabId
        cancelPendingFileChooser()
        bridge.selectTab(tabId)
        val tab = bridge.snapshot().tabs.firstOrNull { it.tabId == tabId } ?: return
        try {
            restoreSelectedView(tab)
        } catch (e: PrivateSessionException) {
            previous?.let { bridge.selectTab(it) }
            renderSelectedTab()
            emitState(e.message)
            return
        }
        applyViewBudget()
        renderSelectedTab()
        emitState()
    }

    fun closeTab(tabId: String) {
        ensureMainThread()
        val before = bridge.snapshot()
        val mode = before.tabs.firstOrNull { it.tabId == tabId }?.mode ?: return
        val neighbor = before.tabs.lastOrNull { it.mode == mode && it.tabId != tabId }
        var cleanupMessage: String? = null
        if (mode == 1u) {
            val session = profileController.sessionIdForTab(tabId)
            bridge.closeTab(tabId)
            pendingPrivateTabIds.remove(tabId)
            destroyViewForTab(tabId, saveBundle = false)
            val outcome = profileController.onTabClosed(
                tabId,
                destroyViewsHook = { ids -> ids.forEach { destroyViewForTab(it, saveBundle = false) } },
            )
            if (session != null && profileController.openTabIdsForSession(session).isEmpty()) {
                (appContext as? dev.m0browser.M0Application)?.downloads?.endPrivateSession(session)
            }
            cleanupMessage = when (outcome) {
                ProfileController.SessionCloseOutcome.ClosedSessionAndCleanupAccepted ->
                    PrivateCleanupState.CleanupAccepted.label
                ProfileController.SessionCloseOutcome.ClosedSessionAlreadyAbsent ->
                    PrivateCleanupState.AlreadyAbsent.label
                ProfileController.SessionCloseOutcome.ClosedSessionPendingRetry ->
                    if (profileController.statusState == PrivateCleanupState.PendingColdStart)
                        PrivateCleanupState.PendingColdStart.label
                    else
                        PrivateCleanupState.PendingRetry.label
                else -> null
            }
        } else {
            bridge.closeTab(tabId)
            destroyViewForTab(tabId, saveBundle = false)
        }
        if (before.selectedTabId == tabId && neighbor != null) bridge.selectTab(neighbor.tabId)
        ensureSelectedViewAlive()
        applyViewBudget()
        renderSelectedTab()
        emitState(cleanupMessage)
    }

    private fun ensureSelectedViewAlive() {
        val snap = bridge.snapshot()
        val sel = snap.selectedTabId ?: return
        val selTab = snap.tabs.firstOrNull { it.tabId == sel } ?: return
        try {
            restoreSelectedView(selTab)
        } catch (e: PrivateSessionException) {
            lastStatusMessage = e.message
        }
    }

    private fun restoreSelectedView(tab: TabInfoDto) {
        if (getViewInstance(tab.tabId) != null || tab.needsManualRetry) return
        // Only Rust-approved URLs may auto-load after a normal tab loses its WebView.
        if (tab.mode == 0u && tab.confirmedUrl.isNotBlank() && tab.restoreUrl.isNullOrBlank()) return
        ensureViewForTab(tab.tabId, allowRestoreUrl = true)
    }

    fun closeAllPrivateTabs() {
        ensureMainThread()
        (appContext as? dev.m0browser.M0Application)?.downloads?.endAllPrivateSessions()
        val outcome = profileController.closeAllPrivateSessions(
            closeTabsInCore = { bridge.closePrivateTabs() },
            destroyViewsHook = { ids -> ids.forEach { destroyViewForTab(it, saveBundle = false) } },
        )
        pendingPrivateTabIds.clear()
        bridge.snapshot().tabs.filter { it.mode == 1u }.forEach {
            bridge.closeTab(it.tabId)
            destroyViewForTab(it.tabId, saveBundle = false)
        }
        bridge.closePrivateTabs()
        ensureSelectedViewAlive()
        applyViewBudget()
        renderSelectedTab()
        val msg = when (outcome) {
            ProfileController.SessionCloseOutcome.ClosedSessionAndCleanupAccepted ->
                "已全部关闭无痕标签并提交配置删除（磁盘部分数据可能异步清理，非立即物理擦除）"
            ProfileController.SessionCloseOutcome.ClosedSessionPendingRetry ->
                "无痕标签已关闭；部分配置待下次冷启动重试清理，旧名称不会再使用"
            else -> "无痕标签已全部关闭"
        }
        emitState(msg)
    }

    fun submitAddressInput(tabId: String, input: String, engineId: String = DEFAULT_SEARCH_ENGINE_ID): String {
        ensureMainThread()
        cancelPendingFileChooser()

        val decision = bridge.resolveInput(input, engineId, "address_bar")
        return when (decision.action) {
            "noop" -> {
                emitState("请输入网址或搜索内容")
                "noop"
            }
            "reject" -> {
                val reasonText = when (decision.reasonCode) {
                    "unsupported_scheme" -> "不支持该协议（仅支持 http/https 或普通域名/关键词）"
                    "embedded_credentials" -> "网址包含用户名密码，已拒绝"
                    "control_characters" -> "包含非法控制字符"
                    else -> decision.reasonCode ?: "rejected"
                }
                val msg = "已拒绝：$reasonText"
                val inst = getViewInstance(tabId)
                if (inst == null) emitState(msg) else emitPageState(inst, msg)
                "reject:${decision.reasonCode}"
            }
            "load", "search" -> {
                val url = decision.url ?: return "noop"
                val inst = getViewInstance(tabId) ?: ensureViewForTab(tabId, allowRestoreUrl = false)
                val newBinding = bridge.beginNavigation(
                    inst.binding, input, engineId, "address_bar", url
                )
                inst.binding = newBinding
                inst.redirectUrls.clear()
                inst.callbackTracker.onBeginNavigation(url, newBinding.navSeq.toLong())
                inst.lastManualError = null
                inst.navStartTopUrl = inst.lastTopUrl
                lastSelectedLoadStartedMs = System.currentTimeMillis()
                lastSelectedFirstPaintMs = null
                if (bridge.snapshot().selectedTabId != tabId) {
                    bridge.selectTab(tabId)
                }
                applyViewBudget()
                renderSelectedTab()
                inst.webView.requestFocus()
                inst.webView.loadUrl(url)
                val msg = when {
                    decision.isHttp -> "当前页面使用 HTTP 明文连接（不安全）"
                    decision.action == "search" -> "正在搜索：${input.trim()}"
                    else -> "正在打开：$url"
                }
                emitPageState(inst, msg)
                "${decision.action}:$url"
            }
            else -> "noop"
        }
    }

    fun openExternalViewUrl(rawUrl: String): String {
        ensureMainThread()
        val decision = bridge.resolveInput(rawUrl, "duckduckgo", "external_view")
        val externalUrl = decision.url
        if (decision.action != "load" || externalUrl == null) {
            emitState("外部链接已拒绝：仅允许合规 HTTP/HTTPS 网址")
            return "reject"
        }
        val tabId = openTab(0, selectNew = true)
        return submitAddressInput(tabId, externalUrl, "duckduckgo")
    }

    private fun ensureViewForTab(
        tabId: String,
        allowRestoreUrl: Boolean = true,
        initialUrl: String? = null,
        sessionGroupId: String? = null,
    ): ViewInstance {
        ensureMainThread()
        getViewInstance(tabId)?.let { existing ->
            // Reuse only a view that already belongs to the same profile/session requested.
            if (!isPrivateRequestedProfileMatches(existing)) {
                destroyViewForTab(tabId, saveBundle = false)
            } else {
                return existing
            }
        }

        val tab = bridge.snapshot().tabs.firstOrNull { it.tabId == tabId }
            ?: throw BridgeException.TabNotFound("tab not found")
        val isPrivate = tab.mode == 1u

        val session: PrivateSession? = if (isPrivate) {
            pendingPrivateTabIds.remove(tabId)
            profileController.acquireOrCreateSessionForTab(tabId, sessionGroupId)
        } else {
            null
        }

        // STEP 1: WebViewCompat.setProfile before settings/clients/loadUrl/evaluateJavascript.
        // Confirm directory mapping via before/after directory-set difference so a rolled-back profile.counter
        // can never hand a dirty Profile N directory to a brand-new private session.
        val dataDir = appContext.applicationInfo.dataDir?.let { java.io.File(it) } ?: appContext.filesDir.parentFile!!
        val appWebViewDir = java.io.File(dataDir, "app_webview")
        fun snapshotProfileDirs(): Set<String> = try {
            appWebViewDir.listFiles { f -> f.name.startsWith("Profile ") }?.map { it.name }?.toSet() ?: emptySet()
        } catch (_: Throwable) { emptySet() }

        var bindingAttempt = 0
        var boundSession: PrivateSession? = session
        var confirmedProfileName: String? = session?.profileName
        while (isPrivate && boundSession != null && bindingAttempt < MAX_BINDING_ATTEMPTS) {
            bindingAttempt++
            val pname = boundSession!!.profileName
            if (pname == "Default" || !ProfileController.isPrivateProfileName(pname)) {
                throw PrivateSessionException("invalid_private_profile_name", "拒绝绑定非法无痕 Profile 名称")
            }
            val beforeDirs = snapshotProfileDirs()
            val webView = WebView(appContext)
            try {
                WebViewCompat.setProfile(webView, pname)
            } catch (t: Throwable) {
                try { webView.destroy() } catch (_: Throwable) {}
                profileController.markProfileLoadedInThisProcess(pname)
                profileController.rollbackTabRegistration(tabId)
                lastStatusMessage = "无法绑定独立无痕配置，已销毁该视图并阻止开启无痕"
                throw PrivateSessionException("bind_profile_failed", lastStatusMessage!!)
            }
            val afterDirs = snapshotProfileDirs()
            val confirmedMapping = profileController.confirmProfileBindingAndRecordMapping(tabId, beforeDirs, afterDirs)
            profileController.markProfileLoadedInThisProcess(pname)
            if (confirmedMapping != null || allowBindingWithoutDirDiffForTest()) {
                return finalizePrivateWebView(webView, tab, pname, boundSession, initialUrl, allowRestoreUrl)
            }
            // Dirty directory reuse or ambiguous mapping detected: NEVER load any page in this WebView.
            try {
                webView.stopLoading()
                webView.destroy()
            } catch (_: Throwable) {}
            val leftoverProfileDir = afterDirs - beforeDirs
            android.util.Log.w("BrowserHost", "Rejected ambiguous/reused profile directory on bind attempt=$bindingAttempt leftover=${leftoverProfileDir.size}")
            // Abandon this tab's current allocation and request a fresh profile name in a dedicated retry group
            // so an unrelated active session sharing the default group is never closed or reused.
            profileController.releaseTabRegistrationOnly(tabId)
            boundSession = profileController.acquireOrCreateSessionForTab(
                tabId,
                groupId = sessionGroupId ?: "private-bind-retry-${java.util.UUID.randomUUID()}",
            )
            confirmedProfileName = boundSession.profileName
        }
        if (isPrivate) {
            profileController.rollbackTabRegistration(tabId)
            lastStatusMessage = "当前设备目录映射无法确认，已阻止无痕页面加载以避免读取残留数据"
            throw PrivateSessionException("directory_mapping_unconfirmed", lastStatusMessage!!)
        }
        val webView = WebView(appContext)

        return finalizeBoundWebView(webView, tab, confirmedProfileName, boundSession, initialUrl, allowRestoreUrl)
    }

    private fun isPrivateRequestedProfileMatches(existing: ViewInstance): Boolean {
        if (existing.mode != 1) return true
        val expected = profileController.profileNameForTab(existing.tabId)
        return expected != null && existing.profileName == expected
    }

    private fun allowBindingWithoutDirDiffForTest(): Boolean = false

    private fun finalizePrivateWebView(
        webView: WebView,
        tab: TabInfoDto,
        profileName: String,
        session: PrivateSession?,
        initialUrl: String?,
        allowRestoreUrl: Boolean,
    ): ViewInstance = finalizeBoundWebView(webView, tab, profileName, session, initialUrl, allowRestoreUrl)

    private fun finalizeBoundWebView(
        webView: WebView,
        tab: TabInfoDto,
        sessionProfileName: String?,
        session: PrivateSession?,
        initialUrl: String?,
        allowRestoreUrl: Boolean,
    ): ViewInstance {
        val isPrivate = tab.mode == 1u
        val tabId = tab.tabId
        configureWebView(webView, tab)

        // STEP 3: Bind view in Rust and attach to hierarchy.
        val binding = bridge.bindView(tabId)
        val inst = ViewInstance(
            tabId = tabId,
            mode = tab.mode.toInt(),
            viewId = binding.viewId,
            binding = binding,
            webView = webView,
            profileName = sessionProfileName,
            sessionId = session?.sessionId,
            lastTopUrl = tab.confirmedUrl,
        )
        instances[tabId] = inst
        viewInstanceByWebView[webView] = inst

        container.addView(
            webView,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            ),
        )
        webView.visibility = android.view.View.GONE

        // STEP 4: Restore or navigate.
        val restored = if (!isPrivate && allowRestoreUrl) tryRestoreState(tabId, inst) else false
        if (!restored) {
            val targetUrl = when {
                !initialUrl.isNullOrBlank() -> initialUrl
                allowRestoreUrl && !tab.restoreUrl.isNullOrBlank() -> tab.restoreUrl
                isPrivate && allowRestoreUrl && tab.confirmedUrl.isNotBlank() -> tab.confirmedUrl
                else -> null
            }
            if (!targetUrl.isNullOrBlank()) {
                val decision = bridge.resolveInput(targetUrl, "duckduckgo", "restore")
                val resolvedUrl = decision.url
                if (decision.action == "load" && resolvedUrl != null) {
                    val nb = bridge.beginNavigation(inst.binding, resolvedUrl, "duckduckgo", "restore", resolvedUrl)
                    inst.binding = nb
                    inst.callbackTracker.onBeginNavigation(resolvedUrl, nb.navSeq.toLong())
                    lastSelectedLoadStartedMs = System.currentTimeMillis()
                    lastSelectedFirstPaintMs = null
                    webView.loadUrl(resolvedUrl)
                }
            }
        }
        return inst
    }

    private fun tryRestoreState(tabId: String, inst: ViewInstance): Boolean {
        val entry = savedBundles[tabId] ?: return false
        val tab = bridge.snapshot().tabs.firstOrNull { it.tabId == tabId } ?: return false
        if (tab.mode != 0u) {
            savedBundles.remove(tabId)
            return false
        }
        return try {
            val result = inst.webView.restoreState(entry.second)
            val historyCount = inst.webView.copyBackForwardList().size
            val restoredUrl = inst.webView.url
            val valid = result != null && historyCount > 0 && !restoredUrl.isNullOrBlank() &&
                (restoredUrl.startsWith("https://") || restoredUrl.startsWith("http://"))
            if (valid) {
                val restored = restoredUrl ?: return false
                val delta = bridge.applyPageEvent(inst.binding, "page_commit_visible", restored, "", 0, false)
                inst.binding = inst.binding.copy(navSeq = delta.activeNavSeq)
                true
            } else {
                savedBundles.remove(tabId)
                false
            }
        } catch (t: Throwable) {
            savedBundles.remove(tabId)
            false
        }
    }

    @SuppressLint("SetJavaScriptEnabled", "WebViewClientOnReceivedSslError")
    private fun configureWebView(webView: WebView, tab: TabInfoDto) {
        val isPrivate = tab.mode == 1u
        val s = webView.settings
        s.javaScriptEnabled = true
        try { WebViewCompat.getProfile(webView).cookieManager.setAcceptThirdPartyCookies(webView, false) } catch (_: Throwable) {}
        if (WebViewFeature.isFeatureSupported(WebViewFeature.SAFE_BROWSING_ENABLE)) {
            try { s.safeBrowsingEnabled = true } catch (_: Throwable) {}
        }
        s.domStorageEnabled = true
        s.allowFileAccess = false
        s.allowContentAccess = false
        s.allowFileAccessFromFileURLs = false
        s.allowUniversalAccessFromFileURLs = false
        s.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
        s.loadsImagesAutomatically = true
        s.javaScriptCanOpenWindowsAutomatically = false
        s.setSupportMultipleWindows(true)
        s.builtInZoomControls = true
        s.displayZoomControls = false
        s.setSupportZoom(true)
        s.setSaveFormData(false)
        webView.isSaveEnabled = false
        webView.setSaveFromParentEnabled(false)

        webView.webViewClient = M0WebViewClient(tab.tabId)
        webView.webChromeClient = M0WebChromeClient(tab.tabId)
        webView.setDownloadListener { url, agent, disposition, mime, length ->
            val inst = viewInstanceByWebView[webView] ?: return@setDownloadListener
            if (inst.destroyed || url.isNullOrBlank()) return@setDownloadListener
            // A main-frame attachment doesn't commit a document. Settle only the matching
            // navigation, keeping the prior page, its address and history intact.
            if (inst.callbackTracker.isUrlInActiveRound(url) && inst.binding.navSeq.toLong() == inst.callbackTracker.currentActiveSeq()) {
                runCatching { bridge.applyPageEvent(inst.binding, "cancel_loading", "", "", 0, false) }
            }
            if (getSelectedViewInstance() !== inst || (isPrivate && inst.sessionId == null)) {
                emitPageState(inst, "已阻止后台标签页自动下载")
                return@setDownloadListener
            }
            val request = DownloadRequest.create(url, disposition, mime, length, inst.sessionId, agent)
            if (request == null) {
                emitPageState(inst, "已拦截非 HTTP/HTTPS 下载请求或无效链接")
                return@setDownloadListener
            }
            // No external intent, public file, or second request until a user confirms this offer.
            emitPageState(inst, "已阻止自动下载，确认后才会保存文件")
            synchronized(listeners) { listeners.toList() }.forEach { it.onDownloadRequested(inst.binding, request) }
        }
    }

    fun isCurrentLink(offer: AppLinkOffer): Boolean {
        val inst = getSelectedViewInstance() ?: return false
        return inst.binding == offer.binding && inst.lastTopUrl == offer.source &&
            inst.webView.url == offer.source && inst.lastManualError == null && !inst.sslErrorPending &&
            inst.webView.isShown && inst.webView.isAttachedToWindow && (inst.mode == 1) == offer.privateMode &&
            bridge.snapshot().tabs.any { it.tabId == inst.tabId && it.isSelected && !it.loading && it.confirmedUrl == offer.source }
    }

    private fun offerAppLink(inst: ViewInstance, request: WebResourceRequest, url: String): Boolean {
        if (!AppLinks.eligible(request) || !inst.webView.hasWindowFocus() || inst.lastTopUrl.isEmpty()) return false
        val link = AppLinks.parse(url) ?: return false
        val web = NavigationSecurityPolicy.isWebUrl(url)
        // Following ordinary links within a website must not interrupt reading or jump out to a browser.
        if (web && link.uri.host.equals(Uri.parse(inst.lastTopUrl).host, ignoreCase = true)) return false
        val offer = AppLinkOffer(inst.binding, inst.lastTopUrl, link, AppLinks.targets(appContext, link), inst.mode == 1)
        if (!isCurrentLink(offer)) return false
        if (offer.targets.isEmpty()) {
            if (web) return false
            if (link.webUrl != null) continueOnWeb(offer)
            else emitPageState(inst, "没有可打开此链接的应用，已保留当前网页")
            return true
        }
        return synchronized(listeners) { listeners.toList() }.any { it.onAppLinkRequested(offer) }
    }

    fun continueOnWeb(offer: AppLinkOffer) {
        val target = offer.link.webUrl ?: return
        val view = getSelectedViewInstance()?.webView ?: return
        // Avoid re-entering shouldOverrideUrlLoading. Resolve the web URL through the regular Rust path.
        view.post {
            val activity = activityRef?.get() ?: return@post
            if (isCurrentLink(offer) && !activity.isFinishing && !activity.isDestroyed &&
                (activity as? androidx.lifecycle.LifecycleOwner)?.lifecycle?.currentState == androidx.lifecycle.Lifecycle.State.RESUMED) {
                submitAddressInput(offer.binding.tabId, target)
            }
        }
    }

    private inner class M0WebViewClient(private val expectedTabId: String) : WebViewClient() {
        private fun liveInstance(view: WebView): ViewInstance? {
            val inst = viewInstanceByWebView[view] ?: return null
            if (inst.destroyed || inst.tabId != expectedTabId) return null
            return inst
        }

        override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
            return assetLoader.shouldInterceptRequest(request.url)
        }

        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
            val inst = liveInstance(view) ?: return true
            val url = request.url.toString()
            // Non-web schemes are always consumed here. A visible user gesture may present an offer.
            if (!NavigationSecurityPolicy.isWebUrl(url)) {
                if (!offerAppLink(inst, request, url)) emitPageState(inst, "已拦截非网页协议跳转")
                return true
            }
            if (!request.isForMainFrame) {
                // Subframes may only load http/https; mixed content policy remains NEVER_ALLOW.
                return false
            }
            val sourceTag = if (request.hasGesture()) "address_bar" else "in_page"
            val decision = bridge.resolveInput(url, "duckduckgo", sourceTag)
            if (decision.action != "load" && decision.action != "search") {
                emitPageState(inst, "页面跳转已被安全策略拦截")
                return true
            }
            val target = decision.url ?: url
            if (offerAppLink(inst, request, target)) return true
            if (request.isRedirect) {
                inst.redirectUrls.add(target)
                inst.callbackTracker.onRedirectUrl(target)
                if (NavigationSecurityPolicy.isHttp(target) && NavigationSecurityPolicy.isHttps(inst.navStartTopUrl.ifBlank { inst.lastTopUrl })) {
                    emitPageState(inst, NavigationSecurityPolicy.statusForNavigation(target, inst.navStartTopUrl.ifBlank { inst.lastTopUrl }, downgradeFromHttps = true))
                }
                return false
            }
            return try {
                val nb = bridge.beginNavigation(inst.binding, target, "duckduckgo", sourceTag, target)
                inst.binding = nb
                inst.callbackTracker.onBeginNavigation(target, nb.navSeq.toLong())
                inst.redirectUrls.clear()
                inst.lastManualError = null
                inst.navStartTopUrl = inst.lastTopUrl
                cancelPendingFileChooser()
                emitPageState(inst, NavigationSecurityPolicy.statusForNavigation(target, inst.navStartTopUrl))
                false
            } catch (_: Throwable) {
                true
            }
        }

        override fun onPageStarted(view: WebView, url: String?, favicon: Bitmap?) {
            val inst = liveInstance(view) ?: return
            if (url.isNullOrBlank()) return
            if (!NavigationSecurityPolicy.isWebUrl(url)) {
                // Non-web scheme attempt slipped through: stop and refuse to treat as secure content.
                try { view.stopLoading() } catch (_: Throwable) {}
                emitPageState(inst, "已拦截非网页协议加载")
                return
            }
            val platformIsRedir = inst.redirectUrls.remove(url)
            val decision = inst.callbackTracker.onPageStarted(url, platformIsRedir)
            if (decision.needsImplicitBegin && NavigationSecurityPolicy.isWebUrl(url)) {
                try {
                    val nb = bridge.beginNavigation(inst.binding, url, "duckduckgo", "restore", url)
                    inst.binding = nb
                    inst.callbackTracker.onImplicitLoadStarting(url, nb.navSeq.toLong())
                        inst.navStartTopUrl = inst.lastTopUrl
                } catch (_: Throwable) {
                    return
                }
            }
            if (!decision.dispatch) {
                // Stale callback from an earlier navigation round: do not touch core or status bar.
                return
            }
            try {
                val cbBinding = inst.binding.copy(navSeq = decision.seq.toULong())
                val delta = bridge.applyPageEvent(cbBinding, "page_started", url, "", 0, decision.isRedirect)
                // Only advance local binding seq if core sequence matches current active round.
                if (delta.activeNavSeq.toLong() >= inst.binding.navSeq.toLong()) {
                    inst.binding = inst.binding.copy(navSeq = delta.activeNavSeq)
                }
                inst.lastManualError = null
                inst.sslErrorPending = false
                val prevTop = (inst.navStartTopUrl.ifBlank { inst.lastTopUrl }).takeIf {
                    NavigationSecurityPolicy.isHttps(it) || NavigationSecurityPolicy.isHttp(it)
                }
                emitPageState(inst, NavigationSecurityPolicy.statusForNavigation(url, prevTop))
            } catch (_: BridgeException) {
            }
        }

        override fun onPageCommitVisible(view: WebView, url: String?) {
            val inst = liveInstance(view) ?: return
            if (url.isNullOrBlank() || !NavigationSecurityPolicy.isWebUrl(url)) return
            val seq = inst.callbackTracker.resolveForUrlEvent(url, view.url) ?: return
            try {
                val delta = bridge.applyPageEvent(inst.binding.copy(navSeq = seq.toULong()), "page_commit_visible", url, "", 0, false)
                if (delta.activeNavSeq == inst.binding.navSeq) {
                    inst.lastTopUrl = delta.confirmedUrl.ifBlank { url }
                    inst.lastManualError = null
                    inst.sslErrorPending = false
                    lastSelectedFirstPaintMs = System.currentTimeMillis() - lastSelectedLoadStartedMs
                    emitPageState(inst, NavigationSecurityPolicy.statusForNavigation(delta.confirmedUrl.ifBlank { url }, inst.navStartTopUrl))
                }
            } catch (_: BridgeException) {
            }
        }

        override fun onPageFinished(view: WebView, url: String?) {
            val inst = liveInstance(view) ?: return
            val topUrl = if (!url.isNullOrBlank()) url else view.url ?: return
            if (!NavigationSecurityPolicy.isWebUrl(topUrl)) return
            val seq = inst.callbackTracker.resolveForUrlEvent(topUrl, view.url) ?: return
            try {
                val delta = bridge.applyPageEvent(inst.binding.copy(navSeq = seq.toULong()), "page_finished", topUrl, "", 0, false)
                if (delta.persistedVisitCount > 0u) {
                    synchronized(listeners) { listeners.toList() }.forEach { it.onVisitRecorded() }
                }
                if (delta.activeNavSeq != inst.binding.navSeq) return
                if (inst.lastManualError == null) {
                    inst.lastTopUrl = topUrl
                    val statusText = if (delta.toastCode == "ssl_error_cancelled") {
                        "证书验证失败，已中止连接"
                    } else {
                        NavigationSecurityPolicy.statusForNavigation(topUrl, inst.navStartTopUrl)
                    }
                    emitPageState(inst, statusText)
                }
            } catch (_: BridgeException) {
            }
        }

        override fun onReceivedError(view: WebView, errorRequest: WebResourceRequest, error: WebResourceError) {
            val inst = liveInstance(view) ?: return
            val u = errorRequest.url.toString()
            try {
                if (errorRequest.isForMainFrame) {
                    val seq = inst.callbackTracker.resolveForUrlEvent(u, view.url)
                    val desc = error.description?.toString().orEmpty()
                    inst.lastManualError = if (error.errorCode == WebViewClient.ERROR_FAILED_SSL_HANDSHAKE || inst.sslErrorPending) {
                        "SSL 证书错误，已中止连接"
                    } else {
                        "页面加载失败（错误码 ${error.errorCode}${if (desc.isNotBlank()) "：$desc" else ""}）"
                    }
                    if (seq != null && !(error.errorCode == WebViewClient.ERROR_FAILED_SSL_HANDSHAKE || inst.sslErrorPending)) {
                        bridge.applyPageEvent(inst.binding.copy(navSeq = seq.toULong()), "main_frame_error", u, "", error.errorCode, false)
                    }
                    val secureHint = if (NavigationSecurityPolicy.isHttp(view.url ?: u)) "（当前为 HTTP 明文页面）" else ""
                    emitPageState(inst, "${inst.lastManualError}$secureHint，可检查网络或换用其他网址")
                    return
                }
                bridge.applyPageEvent(inst.binding, "subresource_error", u, "", error.errorCode, false)
            } catch (_: BridgeException) {
            }
        }

        override fun onReceivedHttpError(view: WebView, request: WebResourceRequest, errorResponse: WebResourceResponse) {
            val inst = liveInstance(view) ?: return
            val u = request.url.toString()
            try {
                if (request.isForMainFrame) {
                    val seq = inst.callbackTracker.resolveForUrlEvent(u, view.url)
                    inst.lastManualError = "服务器返回 HTTP ${errorResponse.statusCode}"
                    if (seq != null) {
                        bridge.applyPageEvent(inst.binding.copy(navSeq = seq.toULong()), "main_frame_http_error", u, "", errorResponse.statusCode, false)
                    }
                    val extra = NavigationSecurityPolicy.securityBadgeForUrl(u)
                    emitPageState(inst, "${inst.lastManualError}：$u" + if (extra.isNotEmpty()) "（$extra）" else "")
                    return
                } else {
                    bridge.applyPageEvent(inst.binding, "subresource_error", u, "", errorResponse.statusCode, false)
                }
            } catch (_: BridgeException) {
            }
        }

        override fun onReceivedSslError(view: WebView, handler: SslErrorHandler, error: SslError) {
            // Never ignore SSL errors under any circumstance.
            handler.cancel()
            val inst = liveInstance(view) ?: return
            inst.sslErrorPending = true
            try {
                bridge.applyPageEvent(inst.binding, "ssl_error", error.url, "", error.primaryError, false)
                inst.lastManualError = "SSL 证书错误，已中止连接"
                emitPageState(inst, "SSL 证书错误，已取消加载（HTTP/HTTPS 证书无效均不会继续）")
            } catch (_: BridgeException) {
                emitPageState(inst, "SSL 证书错误，已取消加载")
            }
        }

        override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
            return handleRendererGone(view)
        }
    }

    private inner class M0WebChromeClient(private val expectedTabId: String) : WebChromeClient() {
        override fun onProgressChanged(view: WebView, newProgress: Int) {
            val inst = viewInstanceByWebView[view] ?: return
            if (!inst.destroyed && inst.tabId == expectedTabId) inst.reportProgress(newProgress)
        }

        override fun onReceivedTitle(view: WebView, title: String?) {
            val inst = viewInstanceByWebView[view] ?: return
            if (inst.destroyed || title.isNullOrBlank()) return
            val currentUrl = view.url
            if (currentUrl != null && !inst.callbackTracker.isUrlInActiveRound(currentUrl) && currentUrl != inst.lastTopUrl) return
            if (NavigationSecurityPolicy.isHttp(currentUrl)) {
                // Keep HTTP warning visible even if a page title contains lock/secure text.
            }
            try {
                val delta = bridge.applyPageEvent(inst.binding, "title_changed", "", title, 0, false)
                inst.binding = inst.binding.copy(navSeq = delta.activeNavSeq)
                emitState()
            } catch (_: BridgeException) {
            }
        }

        override fun onCreateWindow(
            view: WebView,
            isDialog: Boolean,
            isUserGesture: Boolean,
            resultMsg: android.os.Message?,
        ): Boolean {
            val message = if (isUserGesture) {
                "弹窗窗口未在 M0 打开，请在当前标签继续操作"
            } else {
                "已拦截非用户手势触发的弹窗"
            }
            viewInstanceByWebView[view]?.let { emitPageState(it, message) }
            return false
        }

        override fun onGeolocationPermissionsShowPrompt(
            origin: String?,
            callback: GeolocationPermissions.Callback,
        ) {
            callback?.invoke(origin, false, false)
        }

        override fun onPermissionRequest(request: PermissionRequest?) {
            request?.deny()
        }

        override fun onShowFileChooser(
            view: WebView,
            filePathCallback: ValueCallback<Array<Uri>>,
            fileChooserParams: FileChooserParams,
        ): Boolean {
            val inst = viewInstanceByWebView[view] ?: return false
            if (inst.destroyed) return false

            // Capture the previous callback before overwriting.
            val previousCallback = pendingFileChooserCallback
            val topOrigin = originOf(inst.lastTopUrl)
            val binding = FileChooserRules.ContextBinding(
                tabId = inst.tabId,
                viewId = inst.viewId,
                navSeq = inst.binding.navSeq.toLong(),
                topOrigin = topOrigin,
            )
            val mimeTypes = fileChooserParams.acceptTypes
                ?.flatMap { it.split(',') }
                ?.map { it.trim() }
                ?.filter { it.isNotEmpty() }
                ?: emptyList()

            pendingFileChooserCallback = null
            val req = fileChooserRules.beginRequest(
                binding, mimeTypes, fileChooserParams.mode == FileChooserParams.MODE_OPEN_MULTIPLE,
            ) { _ ->
                previousCallback?.onReceiveValue(null)
            }

            pendingFileChooserCallback = filePathCallback
            pendingFileChooserRequestId = req.requestId

            val intent = try {
                fileChooserParams.createIntent()
            } catch (_: Throwable) {
                deliverFileChooserResult(req.requestId, null)
                return true
            }

            val targetActivity = activityRef?.get()
            if (targetActivity != null && targetActivity is dev.m0browser.MainActivity) {
                targetActivity.launchFileChooserForHost(req.requestId, intent)
            } else {
                val openListeners = synchronized(listeners) {
                    listeners.filterIsInstance<FileChooserListener>()
                }
                if (openListeners.isNotEmpty()) {
                    openListeners.forEach { it.onFileChooserRequested(req.requestId, intent) }
                } else {
                    deliverFileChooserResult(req.requestId, null)
                }
            }
            return true
        }
    }

    fun deliverFileChooserResult(requestId: Long, results: List<String>?) {
        ensureMainThread()
        if (pendingFileChooserRequestId != requestId || pendingFileChooserCallback == null) {
            // Stale result for an already-cancelled/superseded request: drop silently, never deliver.
            return
        }
        val cb = pendingFileChooserCallback ?: return
        val reqBinding = fileChooserRules.currentPending()?.binding
        val inst = reqBinding?.let { getViewInstance(it.tabId) }
        val currentBinding = inst?.let {
            FileChooserRules.ContextBinding(
                tabId = it.tabId,
                viewId = it.viewId,
                navSeq = it.binding.navSeq.toLong(),
                topOrigin = originOf(it.lastTopUrl),
            )
        }
        pendingFileChooserCallback = null
        pendingFileChooserRequestId = null
        fileChooserRules.deliverResult(
            requestId = requestId,
            current = currentBinding,
            results = results,
            isReadableUri = { uriStr -> isContentUriReadable(uriStr) },
            complete = { uris: Array<String>? ->
                cb.onReceiveValue(uris?.map { Uri.parse(it) }?.toTypedArray())
            },
        )
    }

    private fun isContentUriReadable(uriStr: String): Boolean {
        if (!FileChooserRules.isSafeNonPrivateUri(uriStr)) return false
        return try {
            val uri = Uri.parse(uriStr)
            val pfd = appContext.contentResolver.openFileDescriptor(uri, "r")
            pfd?.close()
            pfd != null
        } catch (_: Throwable) {
            false
        }
    }

    fun cancelPendingFileChooser() {
        val cb = pendingFileChooserCallback
        pendingFileChooserCallback = null
        pendingFileChooserRequestId = null
        fileChooserRules.cancelPending { _ ->
            cb?.onReceiveValue(null)
        }
    }

    fun markProtected(tabId: String, protectedNow: Boolean) {
        if (protectedNow) protectedTabIds.add(tabId) else protectedTabIds.remove(tabId)
    }

    fun applyViewBudget() {
        ensureMainThread()
        val snap = bridge.snapshot()
        val selected = snap.selectedTabId ?: return
        val decision = bridge.planViewBudget(selected, lowMemoryDevice, protectedTabIds.toList())
        val liveIds = instances.values.filter { !it.destroyed }.map { it.tabId }.toSet()
        val toEvict = decision.evictTabIds.filter { it in liveIds && it != selected }.filter { id ->
            instances[id]?.mode == 0
        }
        for (id in toEvict) {
            destroyViewForTab(id, saveBundle = true)
        }
        bridge.notifyViewsEvicted(toEvict)
        renderSelectedTab()
    }

    private fun destroyViewForTab(tabId: String, saveBundle: Boolean) {
        val inst = instances.remove(tabId) ?: return
        viewInstanceByWebView.remove(inst.webView)
        if (pendingFileChooserRequestId != null &&
            fileChooserRules.currentPending()?.binding?.tabId == tabId
        ) {
            cancelPendingFileChooser()
        }
        try {
            bridge.unbindView(tabId, inst.binding.viewId)
        } catch (_: Throwable) {
        }
        if (saveBundle && inst.mode == 0) {
            try {
                val b = Bundle()
                inst.webView.saveState(b)
                savedBundles[tabId] = System.currentTimeMillis() to b
            } catch (_: Throwable) {
            }
        } else {
            savedBundles.remove(tabId)
        }
        inst.destroyed = true
        try {
            container.removeView(inst.webView)
        } catch (_: Throwable) {
        }
        try {
            inst.webView.stopLoading()
            inst.webView.webViewClient = WebViewClient()
            inst.webView.webChromeClient = WebChromeClient()
            inst.webView.clearHistory()
            inst.webView.destroy()
        } catch (_: Throwable) {
        }
    }

    private fun renderSelectedTab() {
        val selected = bridge.snapshot().selectedTabId
        for ((tid, inst) in instances) {
            if (inst.destroyed) continue
            val shouldShow = tid == selected
            try {
                if (shouldShow) {
                    if (inst.webView.parent == null) {
                        container.addView(
                            inst.webView,
                            FrameLayout.LayoutParams(
                                FrameLayout.LayoutParams.MATCH_PARENT,
                                FrameLayout.LayoutParams.MATCH_PARENT,
                            ),
                        )
                    }
                    inst.webView.visibility = android.view.View.VISIBLE
                    inst.webView.bringToFront()
                } else {
                    inst.webView.visibility = android.view.View.GONE
                }
            } catch (_: Throwable) {
            }
        }
    }

    fun onTrimMemory() {
        ensureMainThread()
        applyViewBudget()
    }

    fun canGoBackSelected(): Boolean = getSelectedViewInstance()?.webView?.canGoBack() == true

    fun goBackSelected(): Boolean = stepHistory(-1)

    fun goForwardSelected(): Boolean = stepHistory(1)

    private fun stepHistory(offset: Int): Boolean {
        ensureMainThread()
        val inst = getSelectedViewInstance() ?: return false
        val view = inst.webView
        if (!view.canGoBackOrForward(offset)) return false
        val history = view.copyBackForwardList()
        val target = history.getItemAtIndex(history.currentIndex + offset)?.url ?: return false
        if (!NavigationSecurityPolicy.isAllowedExternalViewUri(target)) return false
        // Explicitly own this history traversal. Otherwise the tracker correctly rejects a URL
        // from a previous round as a stale callback and the address bar stays on the old page.
        val binding = bridge.beginNavigation(inst.binding, target, DEFAULT_SEARCH_ENGINE_ID, "restore", target)
        cancelPendingFileChooser()
        inst.binding = binding
        inst.callbackTracker.onBeginNavigation(target, binding.navSeq.toLong())
        inst.redirectUrls.clear()
        inst.navStartTopUrl = inst.lastTopUrl
        inst.lastManualError = null
        view.goBackOrForward(offset)
        emitPageState(inst, NavigationSecurityPolicy.statusForNavigation(target, inst.navStartTopUrl))
        return true
    }

    fun reloadSelected(): String {
        ensureMainThread()
        val snap = bridge.snapshot()
        val sel = snap.selectedTabId ?: return "no_tab"
        val tab = snap.tabs.firstOrNull { it.tabId == sel } ?: return "no_tab"
        val target = tab.confirmedUrl.ifBlank { tab.restoreUrl ?: "" }
        if (target.isBlank()) return "noop"
        return submitAddressInput(sel, target)
    }

    fun saveNormalTabsNow() {
        val normalIds = bridge.snapshot().tabs.filter { it.mode == 0u }.map { it.tabId }
        for (id in normalIds) {
            try {
                bridge.saveTabSnapshotNow(id)
            } catch (_: Throwable) {
            }
        }
    }

    fun releaseAll() {
        ensureMainThread()
        cancelPendingFileChooser()
        val ids = instances.keys.toList()
        for (id in ids) {
            destroyViewForTab(id, saveBundle = false)
        }
        savedBundles.clear()
    }

    private fun ensureMainThread() {
        check(Looper.myLooper() == Looper.getMainLooper()) {
            "BrowserHost view operations must run on the main thread"
        }
    }

    private fun originOf(url: String): String {
        return try {
            val u = Uri.parse(url)
            if (u.scheme.isNullOrBlank() || u.host.isNullOrBlank()) {
                ""
            } else if (u.port == -1) {
                "${u.scheme}://${u.host}"
            } else {
                "${u.scheme}://${u.host}:${u.port}"
            }
        } catch (_: Throwable) {
            ""
        }
    }


    fun forceDestroyViewForTab(tabId: String) {
        ensureMainThread()
        destroyViewForTab(tabId, saveBundle = false)
    }


    fun handleRendererGoneForTest(tabId: String): Boolean {
        val inst = getViewInstance(tabId) ?: throw IllegalStateException("no live view for $tabId")
        return handleRendererGone(inst.webView)
    }

    private fun handleRendererGone(view: WebView): Boolean {
        val inst = viewInstanceByWebView[view] ?: return true
        val binding = inst.binding
        val wasSelected = bridge.snapshot().selectedTabId == inst.tabId
        val action = try {
            bridge.onRendererGone(binding, System.currentTimeMillis())
        } catch (_: Throwable) {
            "show_manual_retry"
        }

        viewInstanceByWebView.remove(view)
        inst.destroyed = true
        instances.remove(inst.tabId)
        savedBundles.remove(inst.tabId)
        try { container.removeView(view) } catch (_: Throwable) {}
        try {
            view.stopLoading()
            view.destroy()
        } catch (_: Throwable) {}
        try { bridge.unbindView(inst.tabId, binding.viewId) } catch (_: Throwable) {}

        if (action == "auto_reload_once" && inst.mode == 0 && wasSelected) {
            try {
                ensureViewForTab(inst.tabId, allowRestoreUrl = true)
                renderSelectedTab()
                emitState("页面渲染进程异常退出，已自动恢复一次")
                return true
            } catch (_: Throwable) {}
        }
        renderSelectedTab()
        val msg = if (action == "return_to_placeholder") {
            "后台标签已回到占位状态"
        } else {
            "页面渲染进程已退出，请点击重新打开"
        }
        emitState(if (wasSelected) msg else null)
        return true
    }

    companion object {
        // DuckDuckGo is unreachable on many mainland-China networks; Bing serves search queries
        // directly for both Chinese and English queries while explicit URLs still load directly.
        const val DEFAULT_SEARCH_ENGINE_ID = "bing"
        private const val MAX_SAVED_BUNDLES = 10
        const val TEST_ASSET_ORIGIN = "https://appassets.androidplatform.net/test/"
    }
}


// Extension kept inside package for ViewModel clean reconciliation.
fun BrowserHost.reconcileAfterClearData(savedTabsCleared: Boolean, clearAllData: Boolean, siteDataCleared: Boolean) {
    val b = this
    val snap = b.currentSnapshot()
    val keepIds = snap.tabs.map { it.tabId }.toSet()
    if (savedTabsCleared || clearAllData) {
        for (id in b.instancesSnapshot().keys.toList()) {
            if (id !in keepIds) {
                b.forceDestroyViewForTab(id)
            }
        }
    }
    if (siteDataCleared || clearAllData) {
        b.closeAllPrivateTabs()
    }
}
