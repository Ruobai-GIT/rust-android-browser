package dev.m0browser

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Color
import android.os.Bundle
import android.view.WindowManager
import android.widget.FrameLayout
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelProvider
import dev.m0browser.browser.BrowserHost
import dev.m0browser.browser.core.BrowserBridge
import dev.m0browser.browser.download.DownloadService
import dev.m0browser.ui.SafariBrowser

private const val PENDING_VIEW_URLS = "pending_view_urls"

class MainActivity : ComponentActivity() {
    private lateinit var webContainer: FrameLayout
    private lateinit var host: BrowserHost
    private lateinit var viewModel: BrowserViewModel
    private var pendingFileRequestId: Long? = null
    private var privatePreviewVisible = false
    private val pendingViewUrls = ArrayDeque<String>()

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
        enableEdgeToEdge(navigationBarStyle = SystemBarStyle.auto(Color.TRANSPARENT, Color.TRANSPARENT))
        window.isNavigationBarContrastEnforced = false
        (application as M0Application).pendingActivity = this
        viewModel = ViewModelProvider(this)[BrowserViewModel::class.java]
        receiveIntent(intent, savedInstanceState?.getStringArrayList(PENDING_VIEW_URLS))

        webContainer = FrameLayout(this).apply {
            id = android.view.View.generateViewId()
        }
        initializeHost()
        setContent {
            val state by viewModel.uiState.collectAsState()
            SafariBrowser(state, viewModel, webContainer) { visible ->
                privatePreviewVisible = visible
                updateSecureWindowFlag(host.currentSnapshot())
            }
        }
    }

    private var placeholderBridgeRef: BrowserBridge? = null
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

    private fun initializeHost() {
        val app = application as M0Application
        app.getBrowserBridge(onReady = { realBridge ->
            if (destroyedForHost || isFinishing || isDestroyed) return@getBrowserBridge
            switchHost(realBridge, app.ensureProfileController(), clearWebContainer = true)
        }, onError = { err ->
            if (!destroyedForHost && !isFinishing && !isDestroyed) {
                toastBridgeError(err)
            }
        })
        // Only the Activity needs a placeholder while SQLite opens. Never route input to it.
        if (!::host.isInitialized) {
            val temporary = BrowserBridge.createInMemory()
            placeholderBridgeRef = temporary
            host = BrowserHost(this, temporary, app.ensureProfileController(), webContainer)
            host.attachActivity(this)
        }
    }

    private fun switchHost(
        realBridge: BrowserBridge,
        pc: dev.m0browser.browser.ProfileController,
        clearWebContainer: Boolean,
        force: Boolean = false,
    ) {
        if (destroyedForHost || isFinishing || isDestroyed) return
        if (realBridgeReady && !force) return
        if (clearWebContainer) {
            webContainer.removeAllViews()
        }
        if (::host.isInitialized) runCatching { host.releaseAll() }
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
        viewModel.attachHost(realHost)
        realBridgeReady = true
        openPendingUrls()
    }

    private fun rebuildHostWithBridge(pc: dev.m0browser.browser.ProfileController) {
        (application as M0Application).getBrowserBridge(onReady = { realBridge ->
            if (destroyedForHost || isFinishing || isDestroyed) return@getBrowserBridge
            switchHost(realBridge, pc, clearWebContainer = true, force = true)
        }, onError = { err ->
            if (!destroyedForHost && !isFinishing && !isDestroyed) toastBridgeError(err)
        })
    }

    private fun receiveIntent(incoming: Intent, restoredUrls: List<String>? = null) {
        val isView = incoming.action == Intent.ACTION_VIEW
        val isDownloads = incoming.action == DownloadService.SHOW_DOWNLOADS
        setIntent(if (isView || isDownloads) Intent(this, MainActivity::class.java).setAction(Intent.ACTION_MAIN) else incoming)
        // The launch intent can be replayed on recreation. Even an empty queue means it
        // was consumed. The retained ViewModel already knows if Downloads is still open.
        if (restoredUrls != null) {
            pendingViewUrls.addAll(restoredUrls)
        } else if (isDownloads) {
            viewModel.openDownloads()
        } else if (isView) {
            incoming.dataString?.takeIf { it.isNotBlank() }?.let(pendingViewUrls::addLast)
        }
    }

    private fun openPendingUrls() {
        if (!realBridgeReady || !lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) return
        while (pendingViewUrls.isNotEmpty()) {
            viewModel.openExternalUrl(pendingViewUrls.removeFirst())
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putStringArrayList(PENDING_VIEW_URLS, ArrayList(pendingViewUrls))
        super.onSaveInstanceState(outState)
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
        if (selectedPrivate || hasVisiblePrivateView || privatePreviewVisible) {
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
        receiveIntent(intent)
        openPendingUrls()
    }

    override fun onResume() {
        super.onResume()
        openPendingUrls()
        val snap = if (::host.isInitialized) host.currentSnapshot() else return
        updateSecureWindowFlag(snap)
    }

    override fun onPause() {
        viewModel.dismissAppLink()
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
            if (isChangingConfigurations && attachedToRealBridge) {
                viewModel.retainInitialNavigation(host)
            }
            if (isFinishing && !isChangingConfigurations && attachedToRealBridge) {
                // User left the browser screen on the real bridge: close private sessions explicitly so they
                // never resurrect from the process-shared Rust core on next launch. Never close on a placeholder bridge.
                app.downloads.endAllPrivateSessions()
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
            viewModel.previews.clear()
            host.onTrimMemory()
        }
    }
}
