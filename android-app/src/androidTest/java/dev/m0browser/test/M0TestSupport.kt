package dev.m0browser.test

import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.system.Os
import android.system.OsConstants
import androidx.test.core.app.ApplicationProvider
import androidx.test.platform.app.InstrumentationRegistry
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import dev.m0browser.M0Application
import dev.m0browser.MainActivity
import dev.m0browser.browser.BrowserHost
import dev.m0browser.browser.ProfileController
import dev.m0browser.browser.TestPages
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicReference

object M0TestSupport {
    const val ORIGIN = TestPages.ORIGIN
    const val ISOLATION_URL = TestPages.BASE + "isolation.html"

    fun context(): Context = ApplicationProvider.getApplicationContext<Context>()
    fun app(): M0Application = ApplicationProvider.getApplicationContext<M0Application>()

    fun runOnMainSync(r: () -> Unit) {
        val main = Handler(Looper.getMainLooper())
        if (Looper.myLooper() == Looper.getMainLooper()) {
            r()
            return
        }
        val latch = CountDownLatch(1)
        val error = AtomicReference<Throwable?>()
        main.post {
            try {
                r()
            } catch (t: Throwable) {
                error.set(t)
            } finally {
                latch.countDown()
            }
        }
        if (!latch.await(25, TimeUnit.SECONDS)) throw TimeoutException("runOnMainSync timed out")
        // Preserve original exception types (e.g. PrivateSessionException) so callers' catch blocks work.
        error.get()?.let { t ->
            when (t) {
                is Exception -> throw t
                is Error -> throw t
                else -> throw RuntimeException("main thread action failed", t)
            }
        }
    }

    fun <T> runOnMainSyncReturn(r: () -> T): T {
        val box = arrayOfNulls<Any>(1)
        runOnMainSync { box[0] = r() }
        @Suppress("UNCHECKED_CAST")
        return box[0] as T
    }

    fun launchReadyActivity(): MainActivity {
        val instr = InstrumentationRegistry.getInstrumentation()
        // Reuse an already running MainActivity when available to avoid repeatedly destroying/creating
        // activities (and leaking extra FrameLayouts into the content view across test classes).
        val existing = app().pendingActivity
        val activity = if (existing != null && !existing.isFinishing && !existing.isDestroyed) {
            existing
        } else {
            instr.startActivitySync(
                android.content.Intent(context(), MainActivity::class.java).apply {
                    addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK or android.content.Intent.FLAG_ACTIVITY_CLEAR_TASK)
                }
            ) as MainActivity
        }
        waitUntil("real bridge ready", timeoutMs = 30_000L) {
            app().pendingActivity?.isRealBridgeReadyForTest() == true
        }
        return app().pendingActivity ?: activity
    }

    private val hostContainers = java.util.Collections.synchronizedMap(
        java.util.IdentityHashMap<BrowserHost, android.widget.FrameLayout>()
    )

    fun createHostOnly(pc: ProfileController): Pair<MainActivity, BrowserHost> {
        // Initialize bridge on caller (instrumentation) thread, NEVER inside runOnMainSync,
        // and clean up stale tabs/views from previous test cases on the shared app bridge.
        val bridge = app().getBrowserBridgeBlocking(timeoutMs = 30_000L)
        val activity = launchReadyActivity()
        runOnMainSync {
            pc.cleanupOrphanedProfilesOnStartup()
            // Release views on MainActivity's own host so our test host is the sole visible WebView host.
            runCatching { activity.hostForTest().releaseAll() }
            for (t in bridge.snapshot().tabs) {
                runCatching { bridge.closeTab(t.tabId) }
            }
        }
        val (host, frame) = runOnMainSyncReturn {
            val container = activity.window.decorView.findViewById<android.view.ViewGroup>(android.R.id.content)
            val frame = android.widget.FrameLayout(context())
            container.addView(frame)
            val h = BrowserHost(context(), bridge, pc, frame)
            h.attachActivity(activity)
            Pair(h, frame)
        }
        hostContainers[host] = frame
        return Pair(activity, host)
    }

    /** Closes tabs in Rust core (including private session cleanup) before releasing views. */
    fun teardownHost(host: BrowserHost) {
        runOnMainSync {
            val ids = host.currentSnapshot().tabs.map { it.tabId }
            for (tid in ids) {
                try {
                    host.closeTab(tid)
                } catch (_: Throwable) {
                }
            }
            host.releaseAll()
            hostContainers.remove(host)?.let { frame ->
                (frame.parent as? android.view.ViewGroup)?.removeView(frame)
            }
        }
    }

    fun waitUntil(label: String, timeoutMs: Long = 15_000L, predicate: () -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + timeoutMs
        var lastErr: Throwable? = null
        while (SystemClock.uptimeMillis() < deadline) {
            try {
                if (predicate()) return
            } catch (t: Throwable) {
                lastErr = t
            }
            Thread.sleep(120)
        }
        throw AssertionError("Timed out waiting for $label", lastErr)
    }

    // JS completion precedes Chromium's visual commit. Do not sample the previous document.
    fun awaitDraw(view: android.webkit.WebView) {
        val drawn = CountDownLatch(1)
        runOnMainSync {
            view.postVisualStateCallback(1L, object : android.webkit.WebView.VisualStateCallback() {
                override fun onComplete(requestId: Long) { drawn.countDown() }
            })
        }
        if (!drawn.await(10, TimeUnit.SECONDS)) throw AssertionError("WebView did not commit the document for drawing")
    }

    fun loadUrlBlocking(host: BrowserHost, tabId: String, url: String) {
        runOnMainSync {
            host.selectTab(tabId)
            host.submitAddressInput(tabId, url, "duckduckgo")
        }
        waitForJsTrue(host, tabId, "location.href.startsWith('$url')", "page load $url")
    }

    fun evalJsBlocking(host: BrowserHost, tabId: String, script: String): String? {
        // evaluateJavascript must be CALLED on the main thread, but its callback is ALSO dispatched
        // on the main thread. Never await the latch on the main thread: call on main, await on caller.
        val callerIsMain = Looper.myLooper() == Looper.getMainLooper()
        if (callerIsMain) {
            throw IllegalStateException("evalJsBlocking must be called from a background/test thread, not main")
        }
        val box = arrayOfNulls<String>(1)
        val latch = CountDownLatch(1)
        runOnMainSync {
            val inst = host.getViewInstance(tabId) ?: throw AssertionError("view not alive for $tabId")
            inst.webView.evaluateJavascript(script) { value ->
                box[0] = value
                latch.countDown()
            }
        }
        val ok = latch.await(15, TimeUnit.SECONDS)
        if (!ok) throw TimeoutException("evaluateJavascript timed out for tab $tabId")
        return box[0]
    }

    fun evalJsAsyncBlocking(host: BrowserHost, tabId: String, asyncBody: String): String? {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            throw IllegalStateException("evalJsAsyncBlocking must run on a background/test thread")
        }
        // Chromium's evaluateJavascript does NOT await returned Promises. Store the resolved string
        // into a temporary window property, then poll that property with a plain string expression.
        val key = "__m0AsyncResult" + System.nanoTime()
        val escapedKey = org.json.JSONObject.quote(key)
        val wrapped = """
            (function() {
              window[$escapedKey] = undefined;
              (async function() {
                try {
                  return String(await (async () => { $asyncBody })());
                } catch (e) {
                  return "JSERR:" + (e && e.name ? e.name : "") + ":" + (e && e.message ? e.message : String(e));
                }
              })().then(function(v) { window[$escapedKey] = v; }, function(e) { window[$escapedKey] = "JSREJECT:" + e; });
              return "started";
            })();
        """.trimIndent()
        val startRaw = evalJsBlocking(host, tabId, wrapped)
        if (startRaw == null || !startRaw.contains("started")) {
            throw AssertionError("Failed to start async JS harness: $startRaw")
        }
        val deadline = SystemClock.uptimeMillis() + 20_000L
        val pollScript = """
            (function() {
              var v = window[$escapedKey];
              return typeof v === "string" ? JSON.stringify({ done: true, val: v }) : JSON.stringify({ done: false });
            })()
        """.trimIndent()
        while (SystemClock.uptimeMillis() < deadline) {
            val raw = evalJsBlocking(host, tabId, pollScript)
            if (raw != null && raw.contains("\\\"done\\\":true")) {
                val inner = decodeJsStringLiteral(raw)
                val obj = org.json.JSONObject(inner)
                if (obj.optBoolean("done")) {
                    return obj.optString("val", "")
                }
            }
            Thread.sleep(120)
        }
        throw TimeoutException("async js timed out for tab $tabId (key=$key)")
    }

    fun waitForJsTrue(host: BrowserHost, tabId: String, expr: String, label: String, timeoutMs: Long = 20_000L) {
        var last: String? = null
        val deadline = SystemClock.uptimeMillis() + timeoutMs
        while (SystemClock.uptimeMillis() < deadline) {
            try {
                last = evalJsBlocking(host, tabId, "Boolean($expr)")
                if (last == "true" || last == "\"true\"") return
            } catch (_: Throwable) {
            }
            Thread.sleep(150)
        }
        val pageUrl = runOnMainSyncReturn { host.getViewInstance(tabId)?.webView?.url }
        throw AssertionError("JS condition not true within $timeoutMs ms for $label: last=$last url=$pageUrl expr=$expr")
    }

    /** Reads Cookie, localStorage, IndexedDB and Cache API markers for the current origin. */
    fun readMarkersJson(host: BrowserHost, tabId: String): String {
        val result = evalJsAsyncBlocking(
            host, tabId,
            """
            const cookie = document.cookie || "";
            const ls = localStorage.getItem("m0_marker") || "";
            let idb = "";
            try {
              idb = await new Promise((resolve) => {
                const req = indexedDB.open("m0db", 1);
                req.onupgradeneeded = () => {
                  const db = req.result;
                  if (!db.objectStoreNames.contains("kv")) db.createObjectStore("kv");
                };
                req.onerror = () => resolve("IDBERR:" + req.error);
                req.onsuccess = () => {
                  const db = req.result;
                  const tx = db.transaction("kv", "readonly");
                  const getReq = tx.objectStore("kv").get("m0");
                  getReq.onsuccess = () => { db.close(); resolve(getReq.result || ""); };
                  getReq.onerror = () => { db.close(); resolve("IDBERR:get"); };
                };
              });
            } catch (e) { idb = "IDBERR:" + e; }
            let cacheMarker = "";
            try {
              if (typeof caches !== "undefined") {
                const c = await caches.open("m0cache");
                const resp = await c.match("/cache-marker.txt");
                cacheMarker = resp ? await resp.text() : "";
              } else {
                cacheMarker = "NOCACHEAPI";
              }
            } catch (e) { cacheMarker = "CACHEERR:" + e; }
            return JSON.stringify({ cookie, ls, idb, cacheMarker });
            """
        ) ?: "null"
        return decodeJsStringLiteral(result)
    }

    fun writeMarkersJson(host: BrowserHost, tabId: String, value: String): String {
        val safe = value.replace("\\", "\\\\").replace("\"", "\\\"")
        val result = evalJsAsyncBlocking(
            host, tabId,
            """
            const val = "$safe";
            document.cookie = "m0_marker=" + val + "; path=/; SameSite=Lax; max-age=3600";
            localStorage.setItem("m0_marker", val);
            await new Promise((resolve, reject) => {
              const req = indexedDB.open("m0db", 1);
              req.onupgradeneeded = () => {
                const db = req.result;
                if (!db.objectStoreNames.contains("kv")) db.createObjectStore("kv");
              };
              req.onerror = () => reject(req.error);
              req.onsuccess = () => {
                const db = req.result;
                const tx = db.transaction("kv", "readwrite");
                tx.objectStore("kv").put(val, "m0");
                tx.oncomplete = () => { db.close(); resolve("ok"); };
                tx.onerror = () => reject(tx.error);
              };
            });
            let cacheStatus = "skipped";
            try {
              if (typeof caches !== "undefined") {
                const c = await caches.open("m0cache");
                await c.put("/cache-marker.txt", new Response(val));
                cacheStatus = "written";
              }
            } catch (e) { cacheStatus = "err:" + e; }
            return "ok:" + cacheStatus;
            """
        )
        val decoded = decodeJsStringLiteral(result ?: "")
        if (!decoded.startsWith("ok")) {
            throw AssertionError("Failed to write markers ($value): $decoded")
        }
        waitForJsTrue(host, tabId, "document.cookie.includes('m0_marker=$safe')", "cookie write $safe")
        return decoded
    }

    fun decodeJsStringLiteral(raw: String): String {
        if (raw.length >= 2 && raw.startsWith("\"") && raw.endsWith("\"")) {
            val sb = StringBuilder()
            var i = 1
            while (i < raw.length - 1) {
                val c = raw[i]
                if (c == '\\' && i + 1 < raw.length - 1) {
                    val n = raw[i + 1]
                    when (n) {
                        'n' -> sb.append('\n')
                        'r' -> sb.append('\r')
                        't' -> sb.append('\t')
                        'u' -> {
                            if (i + 5 < raw.length - 1) {
                                val hex = raw.substring(i + 2, i + 6)
                                sb.append(hex.toInt(16).toChar())
                                i += 4
                            }
                        }
                        else -> sb.append(n)
                    }
                    i += 2
                } else {
                    sb.append(c)
                    i++
                }
            }
            return sb.toString()
        }
        return raw
    }

    fun writeDeviceInfo(extra: Map<String, Any?> = emptyMap()): File {
        val context = context()
        val pkg = try {
            WebViewCompat.getCurrentWebViewPackage(context)?.let { "${it.packageName} ${it.versionName}" } ?: "unknown"
        } catch (t: Throwable) {
            "error:${t.javaClass.simpleName}"
        }
        val pageSize = try {
            Os.sysconf(OsConstants._SC_PAGESIZE)
        } catch (t: Throwable) {
            -1L
        }
        val multiProfile = WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)
        val appInfo = context.applicationInfo
        val debuggable = (appInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0
        val abis = Build.SUPPORTED_ABIS.joinToString(",")
        val file = File(context.filesDir, "m0_device_info_${System.currentTimeMillis()}.json")
        val body = buildString {
            append("{\n")
            append("  \"manufacturer\": \"").append(Build.MANUFACTURER).append("\",\n")
            append("  \"model\": \"").append(Build.MODEL).append("\",\n")
            append("  \"device\": \"").append(Build.DEVICE).append("\",\n")
            append("  \"sdkInt\": ").append(Build.VERSION.SDK_INT).append(",\n")
            append("  \"release\": \"").append(Build.VERSION.RELEASE).append("\",\n")
            append("  \"supportedAbis\": \"").append(abis).append("\",\n")
            append("  \"osArch\": \"").append(System.getProperty("os.arch")).append("\",\n")
            append("  \"pageSizeBytes\": ").append(pageSize).append(",\n")
            append("  \"webViewPackage\": \"").append(pkg).append("\",\n")
            append("  \"multiProfileSupported\": ").append(multiProfile).append(",\n")
            append("  \"appDebuggable\": ").append(debuggable)
            for ((k, v) in extra) {
                append(",\n  \"").append(k).append("\": ")
                when (v) {
                    is Number, is Boolean -> append(v)
                    null -> append("null")
                    else -> append("\"").append(v.toString().replace("\\", "\\\\").replace("\"", "\\\"")).append("\"")
                }
            }
            append("\n}\n")
        }
        file.writeText(body)
        val targetCtx = InstrumentationRegistry.getInstrumentation().targetContext
        val outDir = File(targetCtx.getExternalFilesDir(null), "m0-reports")
        outDir.mkdirs()
        val outFile = File(outDir, file.name)
        outFile.writeText(body)
        try {
            val b = android.os.Bundle()
            b.putString("deviceInfoJson", body)
            InstrumentationRegistry.getInstrumentation().sendStatus(0, b)
        } catch (_: Throwable) {
        }
        try {
            // Also emit via logcat: readable on non-debuggable release APKs without run-as.
            android.util.Log.i("M0DeviceInfo", body.replace("\n", ""))
        } catch (_: Throwable) {
        }
        return outFile
    }
}
