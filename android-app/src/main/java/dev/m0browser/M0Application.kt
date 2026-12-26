package dev.m0browser

import android.app.Application
import android.os.Handler
import android.os.Looper
import android.webkit.WebView
import dev.m0browser.browser.ProfileController
import dev.m0browser.browser.PrivateProfileJanitor
import dev.m0browser.browser.core.BrowserBridge
import dev.m0browser.browser.download.BrowserDownloads
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

class M0Application : Application() {
    val downloads by lazy { BrowserDownloads(this) }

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
    @Volatile
    private var bridgeInitError: String? = null
    private val bridgeErrorListeners = mutableListOf<(String) -> Unit>()
    private val bridgeListeners = mutableListOf<(BrowserBridge) -> Unit>()

    override fun onCreate() {
        super.onCreate()
        instance = this
        // Fail-Closed disk sweep MUST run BEFORE any WebView / WebViewFeature / ProfileStore call:
        // Chromium's JsonPrefStore and AwBrowserContextStore are loaded on first WebView provider init.
        if (PrivateProfileJanitor.isMainAppProcess(this)) {
            try {
                PrivateProfileJanitor.sweepForApp(this)
            } catch (t: Throwable) {
                android.util.Log.w("M0Application", "cold-start private janitor failed closed", t)
            }
        }
        if (PrivateProfileJanitor.isMainAppProcess(this)) {
            mainHandler.post {
                try {
                    ensureProfileController().cleanupOrphanedProfilesOnStartup()
                } catch (t: Throwable) {
                    android.util.Log.w("M0Application", "startup orphan cleanup deferred", t)
                }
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

    /**
     * Initializes BrowserBridge on background executor. Always invokes callback on main thread.
     * On failure, recovers a corrupt database ONLY by quarantining it (renaming, never deleting user data)
     * and retrying once; if still failing, invokes onError so UI never silently runs on a placeholder forever.
     */
    fun getBrowserBridge(
        onError: ((String) -> Unit)? = null,
        onReady: (BrowserBridge) -> Unit,
    ) {
        synchronized(bridgeLock) {
            val existing = sharedBridge
            if (existing != null) {
                if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) {
                    onReady(existing)
                } else {
                    mainHandler.post { onReady(existing) }
                }
                return
            }
            bridgeListeners.add(onReady)
            if (onError != null) bridgeErrorListeners.add(onError)
            if (bridgeInitError != null && onError != null) {
                // A previous attempt already failed permanently in this process; notify immediately.
            }
            bridgeExecutor.execute {
                val outcome = openBridgeWithQuarantineRecovery()
                val callbacks: List<(BrowserBridge) -> Unit>
                val errCallbacks: List<(String) -> Unit>
                synchronized(bridgeLock) {
                    callbacks = if (outcome.first != null) bridgeListeners.toList() else emptyList()
                    errCallbacks = if (outcome.first == null) bridgeErrorListeners.toList() else emptyList()
                    if (outcome.first != null) {
                        bridgeListeners.clear()
                        bridgeErrorListeners.clear()
                        bridgeInitError = null
                    } else {
                        bridgeListeners.clear()
                        bridgeErrorListeners.clear()
                        bridgeInitError = outcome.second
                    }
                }
                mainHandler.post {
                    if (outcome.first != null) {
                        for (cb in callbacks) runCatching { cb(outcome.first!!) }
                    } else {
                        val msg = outcome.second ?: "数据库初始化失败"
                        for (cb in errCallbacks) runCatching { cb(msg) }
                        if (errCallbacks.isEmpty()) {
                            android.util.Log.e("M0Application", "BrowserBridge init failed without error listener: $msg")
                        }
                    }
                }
            }
        }
    }

    @Volatile
    private var bridgeOpenAttempts: Int = 0

    private fun openBridgeWithQuarantineRecovery(): Pair<BrowserBridge?, String?> {
        val dbFile = File(filesDir, "browser.db")
        bridgeOpenAttempts++
        try {
            val b = synchronized(bridgeLock) {
                sharedBridge ?: BrowserBridge(dbFile.absolutePath).also { sharedBridge = it }
            }
            return Pair(b, null)
        } catch (t: Throwable) {
            val firstMsg = t.javaClass.simpleName + ": " + (t.message ?: "")
            android.util.Log.e("M0Application", "Initial BrowserBridge open failed: $firstMsg", t)
        }
        // Attempt controlled recovery: quarantine corrupt db files to a non-deleted timestamped folder and reopen once.
        return try {
            val quarantineDir = File(filesDir, "quarantined_dbs_${System.currentTimeMillis()}").apply { mkdirs() }
            val moved = mutableListOf<String>()
            for (suffix in listOf("", "-wal", "-shm", "-journal")) {
                val src = File(dbFile.parentFile, dbFile.name + suffix)
                if (src.exists() && src.isFile) {
                    val dst = File(quarantineDir, src.name)
                    if (src.renameTo(dst)) moved.add(src.name)
                }
            }
            val recovered = synchronized(bridgeLock) {
                sharedBridge ?: BrowserBridge(dbFile.absolutePath).also { sharedBridge = it }
            }
            Pair(recovered, null)
        } catch (t: Throwable) {
            Pair(null, "本地数据库无法打开，已保留原文件在隔离目录供恢复；原因：" + t.javaClass.simpleName)
        }
    }

    fun peekBrowserBridge(): BrowserBridge? = synchronized(bridgeLock) { sharedBridge }

    fun getBrowserBridgeBlocking(timeoutMs: Long = 20_000L): BrowserBridge {
        synchronized(bridgeLock) {
            sharedBridge?.let { return it }
        }
        val ref = AtomicReference<BrowserBridge>()
        val errRef = AtomicReference<Throwable?>()
        val latch = CountDownLatch(1)
        bridgeExecutor.execute {
            try {
                val b = synchronized(bridgeLock) {
                    sharedBridge ?: BrowserBridge(File(filesDir, "browser.db").absolutePath).also {
                        sharedBridge = it
                    }
                }
                ref.set(b)
            } catch (t: Throwable) {
                errRef.set(t)
            } finally {
                latch.countDown()
            }
        }
        if (!latch.await(timeoutMs, TimeUnit.MILLISECONDS)) {
            throw IllegalStateException("BrowserBridge init timed out")
        }
        errRef.get()?.let { throw IllegalStateException("BrowserBridge init failed: ${it.message}", it) }
        return ref.get() ?: throw IllegalStateException("BrowserBridge init failed")
    }

    companion object {
        @Volatile
        var instance: M0Application? = null
            private set
    }
}
