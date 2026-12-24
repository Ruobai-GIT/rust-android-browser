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
import dev.m0browser.browser.core.BridgeException
import dev.m0browser.browser.core.BrowserBridge
import dev.m0browser.browser.core.BrowserSnapshotDto
import dev.m0browser.browser.core.TabInfoDto
import dev.m0browser.browser.core.ViewBindingDto
import java.lang.ref.WeakReference
import java.util.LinkedHashMap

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
        var binding: ViewBindingDto,
        val webView: WebView,
        var profileName: String? = null,
        var sessionId: String? = null,
        var lastTopUrl: String = "",
        var destroyed: Boolean = false,
        val redirectUrls: MutableSet<String> = mutableSetOf(),
        var lastManualError: String? = null,
    )

    interface Listener {
        fun onStateChanged(snapshot: BrowserSnapshotDto, statusMessage: String?)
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

    private fun emitState(status: String? = lastStatusMessage) {
        if (status != null) lastStatusMessage = status
        val snap = bridge.snapshot()
        val copy = synchronized(listeners) { listeners.toList() }
        for (l in copy) {
            try {
                l.onStateChanged(snap, lastStatusMessage)
            } catch (_: Throwable) {
            }
        }
    }

    fun currentSnapshot(): BrowserSnapshotDto = bridge.snapshot()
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
    fun openTab(mode: Int, selectNew: Boolean = true, initialInput: String? = null): String {
        ensureMainThread()
        if (mode == 1 && !profileController.isFeatureSupportedNow()) {
            // Reuses ProfileController's typed PrivateSessionException with clear user message.
            profileController.acquireOrCreateSessionForTab("__capability_probe__")
        }
        val beforeIds = bridge.snapshot().tabs.map { it.tabId }.toSet()
        val snap = bridge.openTab(mode.toUInt(), selectNew)
        val newTab = snap.tabs.firstOrNull { it.tabId !in beforeIds }
            ?: snap.tabs.firstOrNull { it.tabId == snap.selectedTabId }
            ?: throw BridgeException.TabNotFound("tab not found")
        val tabId = newTab.tabId

        if (mode == 1) {
            try {
                // Reserve session BEFORE view creation; if view creation fails we roll back tab too.
                val session = profileController.acquireOrCreateSessionForTab(tabId)
                if (selectNew) {
                    bridge.selectTab(tabId)
                    try {
                        ensureViewForTab(tabId, initialUrl = initialInput)
                    } catch (e: PrivateSessionException) {
                        bridge.closeTab(tabId)
                        throw e
                    }
                    applyViewBudget()
                    renderSelectedTab()
                } else {
                    pendingPrivateTabIds.add(tabId)
                }
            } catch (e: PrivateSessionException) {
                if (bridge.snapshot().tabs.any { it.tabId == tabId }) {
                    bridge.closeTab(tabId)
                }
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
        cancelPendingFileChooser()
        bridge.selectTab(tabId)
        val tab = bridge.snapshot().tabs.firstOrNull { it.tabId == tabId } ?: return
        if (!tab.hasView || getViewInstance(tabId) == null) {
            try {
                ensureViewForTab(tabId, allowRestoreUrl = true)
            } catch (e: PrivateSessionException) {
                emitState(e.message)
                return
            }
        }
        applyViewBudget()
        renderSelectedTab()
        emitState()
    }

    fun closeTab(tabId: String) {
        ensureMainThread()
        val mode = bridge.snapshot().tabs.firstOrNull { it.tabId == tabId }?.mode ?: return
        if (mode == 1u) {
            bridge.closeTab(tabId)
            pendingPrivateTabIds.remove(tabId)
            destroyViewForTab(tabId, saveBundle = false)
            val outcome = profileController.onTabClosed(
                tabId,
                destroyViewsHook = { ids -> ids.forEach { destroyViewForTab(it, saveBundle = false) } },
            )
            lastStatusMessage = when (outcome) {
                ProfileController.SessionCloseOutcome.ClosedSessionAndCleanupAccepted ->
                    PrivateCleanupState.CleanupAccepted.label
                ProfileController.SessionCloseOutcome.ClosedSessionAlreadyAbsent ->
                    PrivateCleanupState.AlreadyAbsent.label
                ProfileController.SessionCloseOutcome.ClosedSessionPendingRetry ->
                    if (profileController.statusState == PrivateCleanupState.PendingColdStart)
                        PrivateCleanupState.PendingColdStart.label
                    else
                        PrivateCleanupState.PendingRetry.label
                else -> lastStatusMessage
            }
        } else {
            bridge.closeTab(tabId)
            destroyViewForTab(tabId, saveBundle = false)
        }
        ensureSelectedViewAlive()
        applyViewBudget()
        renderSelectedTab()
        emitState()
    }

    private fun ensureSelectedViewAlive() {
        val snap = bridge.snapshot()
        val sel = snap.selectedTabId ?: return
        val selTab = snap.tabs.firstOrNull { it.tabId == sel } ?: return
        if (getViewInstance(sel) == null) {
            try {
                ensureViewForTab(sel, allowRestoreUrl = true)
            } catch (e: PrivateSessionException) {
                lastStatusMessage = e.message
            }
        }
    }

    fun closeAllPrivateTabs() {
        ensureMainThread()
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
        val inst = getViewInstance(tabId) ?: ensureViewForTab(tabId)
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
                emitState(msg)
                "reject:${decision.reasonCode}"
            }
            "load", "search" -> {
                val url = decision.url ?: return "noop"
                val newBinding = bridge.beginNavigation(
                    inst.binding, input, engineId, "address_bar", url
                )
                inst.binding = newBinding
                inst.redirectUrls.clear()
                inst.lastTopUrl = url
                inst.lastManualError = null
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
                emitState(msg)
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

    fun openSafeRestoreUrlForTab(tabId: String) {
        ensureMainThread()
        val tab = bridge.snapshot().tabs.firstOrNull { it.tabId == tabId } ?: return
        val restoreUrl = tab.restoreUrl ?: return
        getViewInstance(tabId) ?: ensureViewForTab(tabId, allowRestoreUrl = false)
        submitAddressInput(tabId, restoreUrl)
        val inst = getViewInstance(tabId)
        inst?.lastManualError = null
        lastStatusMessage = null
    }

    private fun ensureViewForTab(
        tabId: String,
        allowRestoreUrl: Boolean = true,
        initialUrl: String? = null,
    ): ViewInstance {
        ensureMainThread()
        getViewInstance(tabId)?.let { return it }

        val tab = bridge.snapshot().tabs.firstOrNull { it.tabId == tabId }
            ?: throw BridgeException.TabNotFound("tab not found")
        val isPrivate = tab.mode == 1u

        val session: PrivateSession? = if (isPrivate) {
            pendingPrivateTabIds.remove(tabId)
            profileController.acquireOrCreateSessionForTab(tabId)
        } else {
            null
        }

        // STEP 1: WebViewCompat.setProfile must be called before anything else on the new WebView
        // (other than attaching to hierarchy): before settings, clients, loadUrl or evaluateJavascript.
        val webView = WebView(appContext)
        if (isPrivate && session != null) {
            try {
                WebViewCompat.setProfile(webView, session.profileName)
            } catch (t: Throwable) {
                try {
                    webView.destroy()
                } catch (_: Throwable) {
                }
                profileController.rollbackTabRegistration(tabId)
                lastStatusMessage = "无法绑定独立无痕配置，已销毁该视图并阻止开启无痕"
                throw PrivateSessionException("bind_profile_failed", lastStatusMessage!!)
            }
        }

        // STEP 2: Configure settings and clients AFTER profile binding.
        configureWebView(webView, tab)

        // STEP 3: Bind view in Rust and attach to hierarchy.
        val binding = bridge.bindView(tabId)
        val inst = ViewInstance(
            tabId = tabId,
            mode = tab.mode.toInt(),
            viewId = binding.viewId,
            binding = binding,
            webView = webView,
            profileName = session?.profileName,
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
                allowRestoreUrl && tab.confirmedUrl.isNotBlank() -> tab.confirmedUrl
                else -> null
            }
            if (!targetUrl.isNullOrBlank()) {
                val decision = bridge.resolveInput(targetUrl, "duckduckgo", "restore")
                val resolvedUrl = decision.url
                if (decision.action == "load" && resolvedUrl != null) {
                    val nb = bridge.beginNavigation(inst.binding, resolvedUrl, "duckduckgo", "restore", resolvedUrl)
                    inst.binding = nb
                    inst.lastTopUrl = resolvedUrl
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
            if (!request.isForMainFrame) return false
            val url = request.url.toString()
            val decision = bridge.resolveInput(url, "duckduckgo", "bookmark")
            if (decision.action != "load") {
                lastStatusMessage = "页面跳转已被安全策略拦截"
                return true
            }
            if (request.isRedirect) {
                inst.redirectUrls.add(url)
                return false
            }
            return try {
                val nb = bridge.beginNavigation(inst.binding, url, "duckduckgo", "bookmark", url)
                inst.binding = nb
                inst.lastTopUrl = url
                cancelPendingFileChooser()
                false
            } catch (_: Throwable) {
                true
            }
        }

        override fun onPageStarted(view: WebView, url: String?, favicon: Bitmap?) {
            val inst = liveInstance(view) ?: return
            if (url.isNullOrBlank()) return
            val isRedir = inst.redirectUrls.remove(url)
            try {
                val delta = bridge.applyPageEvent(inst.binding, "page_started", url, "", 0, isRedir)
                inst.binding = inst.binding.copy(navSeq = delta.activeNavSeq)
                inst.lastManualError = null
                emitState()
            } catch (_: BridgeException) {
            }
        }

        override fun onPageCommitVisible(view: WebView, url: String?) {
            val inst = liveInstance(view) ?: return
            if (url.isNullOrBlank()) return
            try {
                val delta = bridge.applyPageEvent(inst.binding, "page_commit_visible", url, "", 0, false)
                inst.binding = inst.binding.copy(navSeq = delta.activeNavSeq)
                inst.lastTopUrl = delta.confirmedUrl.ifBlank { url }
                lastSelectedFirstPaintMs = System.currentTimeMillis() - lastSelectedLoadStartedMs
                emitState()
            } catch (_: BridgeException) {
            }
        }

        override fun onPageFinished(view: WebView, url: String?) {
            val inst = liveInstance(view) ?: return
            val topUrl = if (!url.isNullOrBlank()) url else view.url ?: return
            try {
                val delta = bridge.applyPageEvent(inst.binding, "page_finished", topUrl, "", 0, false)
                inst.binding = inst.binding.copy(navSeq = delta.activeNavSeq)
                if (inst.lastManualError == null) {
                    inst.lastTopUrl = topUrl
                }
                if (delta.toastCode == "ssl_error_cancelled") {
                    lastStatusMessage = "证书验证失败，已中止连接"
                }
                emitState()
            } catch (_: BridgeException) {
            }
        }

        override fun onReceivedError(view: WebView, errorRequest: WebResourceRequest, error: WebResourceError) {
            val inst = liveInstance(view) ?: return
            val u = errorRequest.url.toString()
            try {
                if (errorRequest.isForMainFrame) {
                    val desc = error.description?.toString().orEmpty()
                    inst.lastManualError = "页面加载失败（错误码 ${error.errorCode}${if (desc.isNotBlank()) "：$desc" else ""}）"
                    val delta = bridge.applyPageEvent(inst.binding, "main_frame_error", u, "", error.errorCode, false)
                    inst.binding = inst.binding.copy(navSeq = delta.activeNavSeq)
                    emitState("${inst.lastManualError}，可检查网络或换用其他网址")
                    return
                } else {
                    bridge.applyPageEvent(inst.binding, "subresource_error", u, "", error.errorCode, false)
                }
                emitState()
            } catch (_: BridgeException) {
            }
        }

        override fun onReceivedHttpError(view: WebView, request: WebResourceRequest, errorResponse: WebResourceResponse) {
            val inst = liveInstance(view) ?: return
            val u = request.url.toString()
            try {
                if (request.isForMainFrame) {
                    inst.lastManualError = "服务器返回 HTTP ${errorResponse.statusCode}"
                    val delta = bridge.applyPageEvent(inst.binding, "main_frame_http_error", u, "", errorResponse.statusCode, false)
                    inst.binding = inst.binding.copy(navSeq = delta.activeNavSeq)
                    emitState("${inst.lastManualError}：$u")
                    return
                } else {
                    bridge.applyPageEvent(inst.binding, "subresource_error", u, "", errorResponse.statusCode, false)
                }
                emitState()
            } catch (_: BridgeException) {
            }
        }

        override fun onReceivedSslError(view: WebView, handler: SslErrorHandler, error: SslError) {
            handler.cancel()
            val inst = liveInstance(view) ?: return
            try {
                val delta = bridge.applyPageEvent(inst.binding, "ssl_error", error.url, "", error.primaryError, false)
                inst.binding = inst.binding.copy(navSeq = delta.activeNavSeq)
                lastStatusMessage = "SSL 证书错误，已取消加载"
                emitState(lastStatusMessage)
            } catch (_: BridgeException) {
            }
        }

        override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
            return handleRendererGone(view)
        }
    }

    private inner class M0WebChromeClient(private val expectedTabId: String) : WebChromeClient() {
        override fun onReceivedTitle(view: WebView, title: String?) {
            val inst = viewInstanceByWebView[view] ?: return
            if (inst.destroyed || title.isNullOrBlank()) return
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
            lastStatusMessage = if (isUserGesture) {
                "弹窗窗口未在 M0 打开，请在当前标签继续操作"
            } else {
                "已拦截非用户手势触发的弹窗"
            }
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

    fun goBackSelected(): Boolean {
        val inst = getSelectedViewInstance() ?: return false
        if (inst.webView.canGoBack()) {
            inst.webView.goBack()
            return true
        }
        return false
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
        emitState(msg)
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
