package dev.m0browser

import android.app.Application
import android.os.Handler
import android.os.Looper
import android.webkit.WebView
import dev.m0browser.browser.ProfileController
import dev.m0browser.browser.PrivateProfileJanitor
import dev.m0browser.browser.core.BrowserBridge
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

class M0Application : Application() {
    @Volatile
    var pendingActivity: MainActivity? = null

    @Volatile
    var profileControllerOverride: ProfileController? = null

    @Volatile
    private var cachedProfileController: ProfileController? = null

    val profileController: ProfileController
        get() = ensureProfileController()

    private val mainHandler = Handler(Looper.getMainLooper())
    private val bridgeExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "browser-db-io").apply { isDaemon = true }
    }
    private val bridgeLock = Any()
    private var sharedBridge: BrowserBridge? = null
    private val bridgeListeners = mutableListOf<(BrowserBridge) -> Unit>()

    override fun onCreate() {
        super.onCreate()
        instance = this
        // Cold-start disk sweep MUST run BEFORE any WebView / WebViewFeature / ProfileStore call:
        // Chromium's JsonPrefStore is loaded on first WebView init and would overwrite disk edits.
        if (PrivateProfileJanitor.isMainAppProcess(this)) {
            try {
                PrivateProfileJanitor.sweepForApp(this)
            } catch (t: Throwable) {
                android.util.Log.w("M0Application", "cold-start private janitor failed", t)
            }
        }
        // Multi-profile startup cleanup runs on the main thread before any new private WebView.
        if (PrivateProfileJanitor.isMainAppProcess(this)) {
            mainHandler.post {
                ensureProfileController().cleanupOrphanedProfilesOnStartup()
            }
        }
        WebView.setWebContentsDebuggingEnabled(false)
    }

    fun ensureProfileController(): ProfileController {
        profileControllerOverride?.let { return it }
        cachedProfileController?.let { return it }
        if (cachedProfileController == null) {
            synchronized(this) {
                if (cachedProfileController == null) {
                    cachedProfileController = ProfileController.createForApp(this)
                }
            }
        }
        return cachedProfileController!!
    }

    fun getBrowserBridge(onReady: (BrowserBridge) -> Unit) {
        synchronized(bridgeLock) {
            val existing = sharedBridge
            if (existing != null) {
                // Already initialized: invoke synchronously so callers on the main thread never deadlock
                // waiting on a mainHandler.post callback.
                onReady(existing)
                return
            }
            bridgeListeners.add(onReady)
            bridgeExecutor.execute {
                val b = synchronized(bridgeLock) {
                    sharedBridge ?: BrowserBridge(File(filesDir, "browser.db").absolutePath).also {
                        sharedBridge = it
                    }
                }
                val callbacks: List<(BrowserBridge) -> Unit>
                synchronized(bridgeLock) {
                    callbacks = bridgeListeners.toList()
                    bridgeListeners.clear()
                }
                mainHandler.post {
                    for (cb in callbacks) {
                        cb(b)
                    }
                }
            }
        }
    }

    fun peekBrowserBridge(): BrowserBridge? = synchronized(bridgeLock) { sharedBridge }

    fun getBrowserBridgeBlocking(timeoutMs: Long = 20_000L): BrowserBridge {
        synchronized(bridgeLock) {
            sharedBridge?.let { return it }
        }
        val ref = AtomicReference<BrowserBridge>()
        val latch = CountDownLatch(1)
        // Complete via executor thread + latch rather than mainHandler.post so callers on the
        // main thread also never self-deadlock.
        bridgeExecutor.execute {
            try {
                val b = synchronized(bridgeLock) {
                    sharedBridge ?: BrowserBridge(File(filesDir, "browser.db").absolutePath).also {
                        sharedBridge = it
                    }
                }
                ref.set(b)
                latch.countDown()
            } catch (t: Throwable) {
                ref.set(null)
                latch.countDown()
            }
        }
        if (!latch.await(timeoutMs, TimeUnit.MILLISECONDS)) {
            throw IllegalStateException("BrowserBridge init timed out")
        }
        return ref.get() ?: throw IllegalStateException("BrowserBridge init failed")
    }

    companion object {
        @Volatile
        var instance: M0Application? = null
            private set
    }
}
