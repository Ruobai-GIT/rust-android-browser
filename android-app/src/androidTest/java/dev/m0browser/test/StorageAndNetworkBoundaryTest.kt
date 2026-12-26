package dev.m0browser.test

import android.app.Instrumentation
import android.content.Intent
import android.net.Uri
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.webkit.Profile
import androidx.webkit.ServiceWorkerClientCompat
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import dev.m0browser.browser.NavigationSecurityPolicy
import dev.m0browser.browser.PrivateSessionException
import dev.m0browser.browser.TestPages
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.security.KeyStore
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLServerSocket
import java.lang.reflect.InvocationHandler
import java.lang.reflect.Method
import java.lang.reflect.Proxy

/**
 * Round-2 T03 extended storage channels (WebSQL, Service Worker, concurrent session groups)
 * and A14 real network boundary tests (real loopback HTTP + self-signed HTTPS sockets,
 * HTTP->HTTPS and HTTPS->HTTP redirects, external scheme interception with zero external Intents).
 */
@RunWith(AndroidJUnit4::class)
class StorageAndNetworkBoundaryTest {

    @Test
    fun t03_extended_storage_channels_websql_serviceworker_concurrent_isolation() {
        val pc = M0TestSupport.app().ensureProfileController()
        val swBasicSupported = WebViewFeature.isFeatureSupported(WebViewFeature.SERVICE_WORKER_BASIC_USAGE)
        val swInterceptSupported = WebViewFeature.isFeatureSupported(WebViewFeature.SERVICE_WORKER_SHOULD_INTERCEPT_REQUEST)
        val report = JSONObject().put("scenario", "t03_extended_storage_and_sw")
            .put("swBasicSupported", swBasicSupported)
            .put("swInterceptSupported", swInterceptSupported)

        val swJs = "self.addEventListener('install', e => self.skipWaiting()); self.addEventListener('activate', e => e.waitUntil(self.clients.claim()));"
        val swClient = object : ServiceWorkerClientCompat() {
            override fun shouldInterceptRequest(request: WebResourceRequest): WebResourceResponse? {
                val u = request.url
                if (u.path == "/test/sw.js" || u.toString().endsWith("/sw.js")) {
                    return WebResourceResponse(
                        "application/javascript", "utf-8", 200, "OK",
                        mapOf("Service-Worker-Allowed" to "/test/", "Cache-Control" to "no-store"),
                        ByteArrayInputStream(swJs.toByteArray(Charsets.UTF_8)),
                    )
                }
                return null
            }
        }

        val installedControllers = mutableListOf<androidx.webkit.ServiceWorkerControllerCompat>()
        if (swInterceptSupported) {
            runCatching {
                val ctrl = androidx.webkit.ServiceWorkerControllerCompat.getInstance()
                ctrl.setServiceWorkerClient(swClient)
                installedControllers.add(ctrl)
            }
        }

        val profileControllers = mutableListOf<android.webkit.ServiceWorkerController>()
        val fwSwClient = object : android.webkit.ServiceWorkerClient() {
            override fun shouldInterceptRequest(request: WebResourceRequest?): WebResourceResponse? {
                val u = request?.url ?: return null
                if (u.path == "/test/sw.js" || u.toString().endsWith("/sw.js")) {
                    return WebResourceResponse(
                        "application/javascript", "utf-8", 200, "OK",
                        mapOf("Service-Worker-Allowed" to "/test/", "Cache-Control" to "no-store"),
                        ByteArrayInputStream(swJs.toByteArray(Charsets.UTF_8)),
                    )
                }
                return null
            }
        }
        val (_, host) = M0TestSupport.createHostOnly(pc)
        try {
            val normalId = M0TestSupport.runOnMainSyncReturn { host.openTab(0, true) }
            M0TestSupport.loadUrlBlocking(host, normalId, M0TestSupport.ISOLATION_URL)
            val normalTag = "NORMAL_EXT_${System.nanoTime()}"
            M0TestSupport.writeMarkersJson(host, normalId, normalTag)
            assertAll4ChannelsAwaiting("normal initial write", host, normalId, normalTag)

            if (!pc.isFeatureSupportedNow()) {
                val ex = try {
                    M0TestSupport.runOnMainSyncReturn { host.openTab(1, true, sessionGroupId = "g-a") }
                    null
                } catch (e: PrivateSessionException) { e }
                assertNotNull(ex)
                assertEquals("multi_profile_unsupported", ex!!.code)
                report.put("multiProfileSupported", false)
                report.put("webSqlStatusNormal", probeWebSql(host, normalId, "normal"))
                assertTrue(normalTag in M0TestSupport.readMarkersJson(host, normalId))
                M0TestSupport.writeDeviceInfo(mapOf("t03_extended_report" to report.toString()))
                return
            }

            val a1 = M0TestSupport.runOnMainSyncReturn { host.openTab(1, true, sessionGroupId = "ext-group-A") }
            val a2 = M0TestSupport.runOnMainSyncReturn { host.openTab(1, true, sessionGroupId = "ext-group-A") }
            val b1 = M0TestSupport.runOnMainSyncReturn { host.openTab(1, true, sessionGroupId = "ext-group-B") }
            val profA = M0TestSupport.runOnMainSyncReturn { pc.profileNameForTab(a1) }!!
            val profA2 = M0TestSupport.runOnMainSyncReturn { pc.profileNameForTab(a2) }!!
            val profB = M0TestSupport.runOnMainSyncReturn { pc.profileNameForTab(b1) }!!
            assertEquals("same group shares one session profile", profA, profA2)
            assertNotEquals("distinct concurrent groups must have distinct profiles", profA, profB)

            M0TestSupport.loadUrlBlocking(host, a1, M0TestSupport.ISOLATION_URL)
            M0TestSupport.loadUrlBlocking(host, a2, M0TestSupport.ISOLATION_URL)
            M0TestSupport.loadUrlBlocking(host, b1, M0TestSupport.ISOLATION_URL)

            val tagA = "PRIVATE_GROUP_A_EXT"
            val tagB = "PRIVATE_GROUP_B_EXT"
            M0TestSupport.writeMarkersJson(host, a1, tagA)
            M0TestSupport.writeMarkersJson(host, b1, tagB)

            if (swInterceptSupported) {
                M0TestSupport.runOnMainSync {
                    for (tid in listOf(normalId, a1, b1)) {
                        val wv = host.getViewInstance(tid)?.webView ?: continue
                        runCatching {
                            val p: Profile = WebViewCompat.getProfile(wv)
                            val ctrl = p.serviceWorkerController
                            ctrl.setServiceWorkerClient(fwSwClient)
                            profileControllers.add(ctrl)
                        }
                    }
                }
            }

            assertAll4ChannelsAwaiting("A1 own marker", host, a1, tagA, listOf(tagB, normalTag))
            assertAll4ChannelsAwaiting("A2 sibling tab in group A sees group A marker", host, a2, tagA, listOf(tagB, normalTag))
            assertAll4ChannelsAwaiting("B1 own marker", host, b1, tagB, listOf(tagA, normalTag))
            assertAll4ChannelsAwaiting("Normal own marker", host, normalId, normalTag, listOf(tagA, tagB))

            val webSqlN = probeWebSql(host, normalId, "normal")
            val webSqlA = probeWebSql(host, a1, "privateA")
            probeWebSql(host, b1, "privateB")
            report.put("webSqlNormal", webSqlN)
            report.put("webSqlA", webSqlA)
            val readSqlA = readSingleWebSql(host, a1)
            if (webSqlA.startsWith("WRITE_OK:")) {
                val valA = webSqlA.removePrefix("WRITE_OK:")
                assertEquals("WebSQL value re-read after transaction commit must match", valA, readSqlA)
                assertFalse("B WebSQL must not contain A WebSQL value", readSingleWebSql(host, b1).contains(valA))
                assertFalse("Normal WebSQL must not contain A WebSQL value", readSingleWebSql(host, normalId).contains(valA))
                report.put("webSqlIsolationVerified", true)
            } else {
                assertEquals("WEBSQL_UNSUPPORTED_ON_PROVIDER", webSqlA)
                report.put("webSqlIsolationVerified", false)
                report.put("webSqlSkipReason", "WEBSQL_UNSUPPORTED_ON_PROVIDER")
            }

            if (swBasicSupported) {
                val swResA = registerServiceWorker(host, a1, "A")
                val swResB = registerServiceWorker(host, b1, "B")
                val swResN = registerServiceWorker(host, normalId, "N")
                val parsedA = JSONObject(M0TestSupport.decodeJsStringLiteral(swResA ?: "\"{}\"") ?: "{}")
                val parsedB = JSONObject(M0TestSupport.decodeJsStringLiteral(swResB ?: "\"{}\"") ?: "{}")
                val parsedN = JSONObject(M0TestSupport.decodeJsStringLiteral(swResN ?: "\"{}\"") ?: "{}")
                report.put("swRegA", parsedA.toString())
                report.put("swRegB", parsedB.toString())
                report.put("swRegNormal", parsedN.toString())
                assertTrue("Profile A SW register/getRegistrations should succeed on supported provider: $parsedA",
                    parsedA.optInt("count", 0) >= 1)
                assertTrue("Profile B SW register/getRegistrations should succeed on supported provider: $parsedB",
                    parsedB.optInt("count", 0) >= 1)
                // Cross-profile SW registration storage must be isolated: unregistering A leaves B's SW registration intact.
                val unregA = M0TestSupport.evalJsAsyncBlocking(
                    host, a1,
                    "const rs = await navigator.serviceWorker.getRegistrations(); for (const r of rs) await r.unregister(); return 'done';"
                )
                assertNotNull(unregA)
                Thread.sleep(500L)
                val regCountBAfterAUnregister = M0TestSupport.evalJsAsyncBlocking(
                    host, b1,
                    "return String((await navigator.serviceWorker.getRegistrations()).length);"
                )
                assertEquals("Unregistering A's ServiceWorker must not touch B's ServiceWorker registrations", "1", M0TestSupport.decodeJsStringLiteral(regCountBAfterAUnregister ?: "\"0\""))
                report.put("serviceWorkerStorageVerified", true)
            } else {
                report.put("serviceWorkerStorageVerified", false)
                report.put("serviceWorkerSkipReason", "SERVICE_WORKER_BASIC_USAGE_UNSUPPORTED")
            }

            M0TestSupport.runOnMainSync { host.closeTab(a1) }
            M0TestSupport.runOnMainSync { host.closeTab(a2) }
            assertNull("Closed group A must release its session mapping", M0TestSupport.runOnMainSyncReturn { pc.profileNameForTab(a1) })
            assertEquals("Concurrent group B must still keep its original profile", profB, M0TestSupport.runOnMainSyncReturn { pc.profileNameForTab(b1) })
            assertAll4ChannelsAwaiting("B storage still intact after A closed", host, b1, tagB, listOf(tagA))
            assertAll4ChannelsAwaiting("Normal storage still intact after A closed", host, normalId, normalTag, listOf(tagA))

            report.put("multiProfileSupported", true)
            report.put("concurrentGroupIsolationVerified", true)
            M0TestSupport.writeDeviceInfo(mapOf("t03_extended_report" to report.toString()))
        } finally {
            M0TestSupport.teardownHost(host)
            if (swInterceptSupported) {
                val noopCompat = object : ServiceWorkerClientCompat() {
                    override fun shouldInterceptRequest(request: WebResourceRequest): WebResourceResponse? = null
                }
                val noopFw = object : android.webkit.ServiceWorkerClient() {
                    override fun shouldInterceptRequest(request: WebResourceRequest?): WebResourceResponse? = null
                }
                M0TestSupport.runOnMainSync {
                    for (c in installedControllers) runCatching { c.setServiceWorkerClient(noopCompat) }
                    for (c in profileControllers) runCatching { c.setServiceWorkerClient(noopFw) }
                }
            }
        }
    }

    private fun assertAll4ChannelsPresent(label: String, blob: String, tag: String, forbiddenTags: List<String> = emptyList()) {
        val o = JSONObject(blob)
        assertTrue("$label cookie missing: $o", o.optString("cookie").contains(tag))
        assertTrue("$label localStorage missing: $o", o.optString("ls").contains(tag))
        assertTrue("$label idb missing: $o", o.optString("idb").contains(tag))
        assertTrue("$label cache missing: $o", o.optString("cache").contains(tag))
        for (bad in forbiddenTags) {
            for (field in listOf("cookie", "ls", "idb", "cache")) {
                assertFalse("$label cross-profile leak of '$bad' in $field: $o", o.optString(field).contains(bad))
            }
        }
    }

    private fun assertAll4ChannelsAwaiting(
        label: String,
        host: dev.m0browser.browser.BrowserHost,
        tabId: String,
        tag: String,
        forbiddenTags: List<String> = emptyList(),
    ) {
        ensureViewReadyOnTestOrigin(host, tabId)
        var lastBlob = ""
        var lastErr: Throwable? = null
        val deadline = android.os.SystemClock.uptimeMillis() + 15_000L
        while (android.os.SystemClock.uptimeMillis() < deadline) {
            try {
                ensureViewReadyOnTestOrigin(host, tabId)
                lastBlob = readAllChannels(host, tabId)
                assertAll4ChannelsPresent(label, lastBlob, tag, forbiddenTags)
                return
            } catch (t: Throwable) {
                lastErr = t
            }
            Thread.sleep(200)
        }
        assertAll4ChannelsPresent("$label (timed out; lastBlob=$lastBlob; lastErr=$lastErr)", lastBlob, tag, forbiddenTags)
    }

    /**
     * applyViewBudget may evict background NORMAL WebViews to save memory (that is expected product behavior).
     * Selecting the tab recreates its WebView bound to Default Profile and reloads confirmedUrl (ISOLATION_URL);
     * any subsequent marker read must still succeed from persistent storage, proving durability.
     */
    private fun ensureViewReadyOnTestOrigin(host: dev.m0browser.browser.BrowserHost, tabId: String) {
        val needsLoad = M0TestSupport.runOnMainSyncReturn {
            val tab = host.currentSnapshot().tabs.firstOrNull { it.tabId == tabId } ?: return@runOnMainSyncReturn true
            val inst = host.getViewInstance(tabId)
            if (inst == null || inst.destroyed) {
                host.selectTab(tabId)
                true
            } else {
                val wvUrl = inst.webView.url.orEmpty()
                !wvUrl.startsWith(M0TestSupport.ORIGIN)
            }
        }
        if (needsLoad) {
            M0TestSupport.loadUrlBlocking(host, tabId, M0TestSupport.ISOLATION_URL)
        }
    }

    private fun readAllChannels(host: dev.m0browser.browser.BrowserHost, tabId: String): String {
        val raw = M0TestSupport.evalJsAsyncBlocking(
            host, tabId,
            """
            const out = { cookie: document.cookie, ls: localStorage.getItem('m0_marker') || '', idb: '', cache: '' };
            try {
              out.idb = await new Promise((resolve) => {
                const req = indexedDB.open('m0db', 1);
                req.onerror = () => resolve('');
                req.onsuccess = () => {
                  const db = req.result;
                  if (!db.objectStoreNames.contains('kv')) { db.close(); resolve(''); return; }
                  const tx = db.transaction('kv', 'readonly');
                  const r = tx.objectStore('kv').get('m0');
                  r.onsuccess = () => { const v = r.result || ''; db.close(); resolve(String(v)); };
                  r.onerror = () => { db.close(); resolve(''); };
                };
              });
            } catch (e) {}
            try {
              const c = await caches.open('m0cache');
              const resp = await c.match('/cache-marker.txt');
              if (resp) out.cache = await resp.text();
            } catch (e) {}
            return JSON.stringify(out);
            """.trimIndent()
        )
        return M0TestSupport.decodeJsStringLiteral(raw ?: "\"{}\"") ?: "{}"
    }

    private fun probeWebSql(host: dev.m0browser.browser.BrowserHost, tabId: String, tagPrefix: String): String {
        val raw = M0TestSupport.evalJsAsyncBlocking(
            host, tabId,
            """
            if (typeof openDatabase !== 'function') return 'WEBSQL_UNSUPPORTED_ON_PROVIDER';
            return await new Promise((resolve) => {
              try {
                let db = null;
                try {
                  db = openDatabase('m0_websql_probe', '1.0', 'probe', 1024 * 1024);
                } catch (openErr) {
                  // Modern WebView ships openDatabase symbol but disables WebSQL storage by default
                  // (databaseEnabled=false) or removed it entirely; throw -> SecurityError / NotSupportedError.
                  resolve('WEBSQL_UNSUPPORTED_ON_PROVIDER');
                  return;
                }
                db.transaction((tx) => {
                  tx.executeSql('CREATE TABLE IF NOT EXISTS kv (k TEXT PRIMARY KEY, v TEXT)', [], () => {}, () => {});
                  tx.executeSql('INSERT OR REPLACE INTO kv (k, v) VALUES (?, ?)', ['probe', '$tagPrefix'], () => {}, () => {});
                }, (err) => resolve('WEBSQL_UNSUPPORTED_ON_PROVIDER'), () => {
                  db.transaction((tx) => {
                    tx.executeSql('SELECT v FROM kv WHERE k = ?', ['probe'], (t, rs) => {
                      resolve(rs.rows.length > 0 ? ('WRITE_OK:' + rs.rows.item(0).v) : 'WEBSQL_ERR:empty');
                    }, (t, e) => { resolve('WEBSQL_ERR:' + e.message); return true; });
                  });
                });
              } catch (e) { resolve('WEBSQL_UNSUPPORTED_ON_PROVIDER'); }
            });
            """.trimIndent()
        )
        return M0TestSupport.decodeJsStringLiteral(raw ?: "") ?: "WEBSQL_ERR:null_result"
    }

    private fun readSingleWebSql(host: dev.m0browser.browser.BrowserHost, tabId: String): String {
        val raw = M0TestSupport.evalJsAsyncBlocking(
            host, tabId,
            """
            if (typeof openDatabase !== 'function') return 'WEBSQL_UNSUPPORTED_ON_PROVIDER';
            return await new Promise((resolve) => {
              try {
                const db = openDatabase('m0_websql_probe', '1.0', 'probe', 1024 * 1024);
                db.transaction((tx) => {
                  tx.executeSql('CREATE TABLE IF NOT EXISTS kv (k TEXT PRIMARY KEY, v TEXT)');
                  tx.executeSql('SELECT v FROM kv WHERE k = ?', ['probe'], (t, rs) => {
                    resolve(rs.rows.length > 0 ? String(rs.rows.item(0).v) : '');
                  }, (t, e) => { resolve(''); return true; });
                }, (e) => resolve(''));
              } catch (e) { resolve(''); }
            });
            """.trimIndent()
        )
        return M0TestSupport.decodeJsStringLiteral(raw ?: "") ?: ""
    }

    private fun registerServiceWorker(host: dev.m0browser.browser.BrowserHost, tabId: String, label: String): String? {
        return M0TestSupport.evalJsAsyncBlocking(
            host, tabId,
            """
            if (!('serviceWorker' in navigator)) return JSON.stringify({ supported: false, count: 0 });
            try {
              await navigator.serviceWorker.register('/test/sw.js', { scope: '/test/' });
              const regs = await navigator.serviceWorker.getRegistrations();
              return JSON.stringify({ supported: true, count: regs.length, label: '$label' });
            } catch (e) {
              return JSON.stringify({ supported: true, count: 0, error: String(e) });
            }
            """.trimIndent()
        )
    }

    @Test
    fun a14_real_network_boundaries_ssl_selfsigned_https_redirect_external_intents_and_js_nav() {
        val httpsServer = LocalSelfSignedHttpsServer()
        httpsServer.start()
        val httpServer = LocalHttpServer(targetHttpsSslUrl = "https://127.0.0.1:${httpsServer.port}/ssl")
        httpServer.start()
        val httpPort = httpServer.port
        val httpsPort = httpsServer.port
        assertTrue(httpPort > 0 && httpsPort > 0)

        val pc = M0TestSupport.app().ensureProfileController()
        val (_, host) = M0TestSupport.createHostOnly(pc)
        val monitorHits = java.util.Collections.synchronizedList(mutableListOf<String>())
        val monitor = object : Instrumentation.ActivityMonitor() {
            override fun onStartActivity(intent: Intent?): Instrumentation.ActivityResult? {
                if (intent != null) monitorHits.add(intent.toString())
                return super.onStartActivity(intent)
            }
        }
        InstrumentationRegistry.getInstrumentation().addMonitor(monitor)
        val netReport = JSONObject().put("scenario", "a14_real_network_boundary")
        try {
            val tabId = M0TestSupport.runOnMainSyncReturn { host.openTab(0, true) }

            // 1. Direct HTTP page: must load AND be flagged insecure in status bar and security policy.
            val httpUrl = "http://127.0.0.1:$httpPort/plain"
            M0TestSupport.loadUrlBlocking(host, tabId, httpUrl)
            M0TestSupport.waitUntil("HTTP plain status warning", 15_000) {
                val s = host.lastStatusMessage ?: ""
                s.contains("明文") && s.contains("不安全")
            }
            val httpBody = M0TestSupport.evalJsBlocking(host, tabId, "document.body ? document.body.innerText : ''")
            assertTrue("HTTP page body must actually render: $httpBody", httpBody?.contains("HTTP_PLAIN_OK") == true)
            assertEquals("HTTP 明文（不安全）", NavigationSecurityPolicy.securityBadgeForUrl(httpUrl))
            netReport.put("directHttpInsecureShown", true)

            // 2a. HTTP -> HTTPS upgrade from a real user-gesture link click on an HTTP page to valid HTTPS.
            // Platform note: Chromium 74 WebView (API 29) hardcodes `ShouldNotInterceptRequest() = true` when
            // `request_was_redirected_` (aw_proxying_url_loader_factory.cc), so a server-side 302 destination
            // on API 29 bypasses shouldInterceptRequest/WebViewAssetLoader and hits real DNS. A link click
            // runs through shouldOverrideUrlLoading and loads the final HTTPS URL directly on ALL versions.
            M0TestSupport.loadUrlBlocking(host, tabId, "http://127.0.0.1:$httpPort/upgrade-link")
            M0TestSupport.waitForJsTrue(host, tabId,
                "document.readyState === 'complete' && document.getElementById('go-https') != null", "upgrade link ready")
            val upgradeView = M0TestSupport.runOnMainSyncReturn { host.getViewInstance(tabId)!!.webView }
            M0TestSupport.awaitDraw(upgradeView)
            // DOM rectangles are in CSS pixels. Map the visible viewport to WebView-local pixels
            // after Chromium has committed the new document, before sending a genuine touch pair.
            val link = M0TestSupport.evalJsBlocking(host, tabId, """
                (function() {
                    var a = document.getElementById('go-https'), r = a.getBoundingClientRect();
                    var v = window.visualViewport, width = v ? v.width : window.innerWidth;
                    var x = r.left + r.width / 2, y = r.top + r.height / 2;
                    if (document.elementFromPoint(x, y) !== a) return null;
                    return [(x - (v ? v.offsetLeft : 0)) / width, (y - (v ? v.offsetTop : 0)) / width];
                })()
            """.trimIndent())
            val normalized = org.json.JSONArray(link ?: "[]")
            val coords = M0TestSupport.runOnMainSyncReturn {
                assertTrue(upgradeView.isShown && upgradeView.hasWindowFocus())
                val x = normalized.getDouble(0).toFloat() * upgradeView.width
                val y = normalized.getDouble(1).toFloat() * upgradeView.width
                assertTrue("Upgrade tap must land inside the WebView: $x,$y", x > 0 && x < upgradeView.width && y > 0 && y < upgradeView.height)
                x to y
            }
            val downTime = android.os.SystemClock.uptimeMillis()
            fun touch(action: Int) = M0TestSupport.runOnMainSync {
                val event = android.view.MotionEvent.obtain(downTime, android.os.SystemClock.uptimeMillis(), action, coords.first, coords.second, 0)
                try {
                    event.source = android.view.InputDevice.SOURCE_TOUCHSCREEN
                    assertTrue("WebView rejected touch $action", upgradeView.dispatchTouchEvent(event))
                } finally { event.recycle() }
            }
            touch(android.view.MotionEvent.ACTION_DOWN)
            android.os.SystemClock.sleep(60) // Leave the main thread free to deliver Chromium input.
            touch(android.view.MotionEvent.ACTION_UP)
            try {
                M0TestSupport.waitUntil("HTTP->HTTPS redirect commits HTTPS", 20_000) {
                    M0TestSupport.runOnMainSyncReturn { host.getViewInstance(tabId)?.webView?.url } ==
                        "https://appassets.androidplatform.net/test/p5.html"
                }
            } catch (e: AssertionError) {
                val diag = M0TestSupport.runOnMainSyncReturn {
                    val inst = host.getViewInstance(tabId)
                    "wvUrl=${inst?.webView?.url} progress=${inst?.webView?.progress} committedTop=${inst?.lastTopUrl} " +
                        "status=${host.lastStatusMessage} selected=${host.currentSnapshot().selectedTabId} " +
                        "confirmed=${host.currentSnapshot().tabs.firstOrNull { it.tabId == tabId }?.confirmedUrl} " +
                        "liveViews=${host.instancesSnapshot().keys} serverLog=${httpServer.requestLog}"
                }
                val body = runCatching {
                    M0TestSupport.evalJsBlocking(host, tabId, "document.documentElement ? document.documentElement.outerHTML : 'no-doc'")
                }.getOrNull()
                throw AssertionError("HTTP->HTTPS failed: $diag body=$body", e)
            }
            M0TestSupport.waitUntil("HTTP->HTTPS core confirmedUrl commits final HTTPS URL", 15_000) {
                val snap = host.currentSnapshot()
                snap.tabs.firstOrNull { it.tabId == tabId }?.confirmedUrl ==
                    "https://appassets.androidplatform.net/test/p5.html"
            }
            M0TestSupport.waitUntil("HTTP->HTTPS secure status restored", 15_000) {
                val s = host.lastStatusMessage ?: ""
                s.contains("HTTPS 加密连接") && !s.contains("不安全")
            }
            netReport.put("httpToHttpsUpgradeVerified", true)

            // 2b. Real server-side HTTP 302 redirect hop to HTTPS (self-signed test target): verify 302 is
            // followed to an https:// URL AND SSL policy still hard-blocks the invalid cert with no secure badge.
            M0TestSupport.runOnMainSync {
                host.selectTab(tabId)
                host.submitAddressInput(tabId, "http://127.0.0.1:$httpPort/redir-to-https")
            }
            M0TestSupport.waitUntil("server 302 reaches HTTPS target and SSL check runs", 20_000) {
                val s = host.lastStatusMessage ?: ""
                s.contains("SSL") || s.contains("证书")
            }
            Thread.sleep(1_000L)
            val after302Body = M0TestSupport.evalJsBlocking(host, tabId, "document.body ? document.body.innerText : ''") ?: ""
            assertFalse("After 302->self-signed HTTPS, SSL content must NEVER render: $after302Body",
                after302Body.contains("SSL_SHOULD_NEVER_RENDER"))
            assertFalse("After 302->self-signed HTTPS, status must NEVER claim secure HTTPS: ${host.lastStatusMessage}",
                (host.lastStatusMessage ?: "").startsWith("HTTPS 加密连接"))
            netReport.put("http302ToHttpsSslEnforced", true)

            // 3. HTTPS -> HTTP navigation downgrade: navigate from a real HTTPS origin page to HTTP 127.0.0.1.
            // (WebResourceResponse forbids 3xx status codes per Android framework API contract — throws
            // IllegalArgumentException on main thread if you construct one — so server redirects over HTTPS
            // cannot be synthesized via shouldInterceptRequest; a real navigation exercises the same
            // onPageStarted/commit security-state recompute path.)
            M0TestSupport.loadUrlBlocking(host, tabId, "https://appassets.androidplatform.net/test/p5.html")
            M0TestSupport.runOnMainSync { host.selectTab(tabId) }
            M0TestSupport.evalJsBlocking(
                host, tabId,
                "window.location.href = 'http://127.0.0.1:$httpPort/plain?from=https'; 'navigating'",
            )
            M0TestSupport.waitUntil("HTTPS->HTTP navigation lands on http URL", 20_000) {
                M0TestSupport.runOnMainSyncReturn { host.getViewInstance(tabId)?.webView?.url }
                    .orEmpty().startsWith("http://127.0.0.1:$httpPort/plain")
            }
            M0TestSupport.waitUntil("HTTPS->HTTP core confirmedUrl commits downgraded HTTP URL", 15_000) {
                val snap = host.currentSnapshot()
                snap.tabs.firstOrNull { it.tabId == tabId }?.confirmedUrl
                    ?.startsWith("http://127.0.0.1:$httpPort/plain") == true
            }
            M0TestSupport.waitUntil("HTTPS->HTTP downgrade shows explicit downgrade warning", 15_000) {
                val s = host.lastStatusMessage ?: ""
                s.contains("降级") && s.contains("不安全") && s.contains("HTTP") && !s.startsWith("HTTPS 加密连接")
            }
            assertEquals("Downgraded HTTP URL must carry HTTP security badge",
                "HTTP 明文（不安全）",
                NavigationSecurityPolicy.securityBadgeForUrl(M0TestSupport.runOnMainSyncReturn { host.getViewInstance(tabId)?.webView?.url }))
            netReport.put("httpsToHttpDowngradeWarningVerified", host.lastStatusMessage ?: "")

            // 4. Self-signed HTTPS: SSL error must cancel load, SSL content must never render, status bar warns.
            M0TestSupport.runOnMainSync { host.submitAddressInput(tabId, "https://127.0.0.1:$httpsPort/ssl") }
            M0TestSupport.waitUntil("self-signed SSL error status", 20_000) {
                val s = host.lastStatusMessage ?: ""
                (s.contains("SSL") || s.contains("证书")) && !s.startsWith("HTTPS 加密连接")
            }
            Thread.sleep(1_500L)
            val sslBody = M0TestSupport.evalJsBlocking(host, tabId, "document.body ? document.body.innerText : ''") ?: ""
            assertFalse("Self-signed HTTPS page content must NEVER render: $sslBody", sslBody.contains("SSL_SHOULD_NEVER_RENDER"))
            assertFalse("Status bar must never claim secure HTTPS after SSL failure", (host.lastStatusMessage ?: "").startsWith("HTTPS 加密连接"))
            netReport.put("selfSignedSslBlockedAndNotRendered", true)
            netReport.put("sslStatusText", host.lastStatusMessage ?: "")

            // 5. shouldOverrideUrlLoading returns true for all non-http(s) schemes on main frame.
            val wv = M0TestSupport.runOnMainSyncReturn { host.getViewInstance(tabId)!!.webView }
            val client = M0TestSupport.runOnMainSyncReturn { wv.webViewClient }
            for (schemeUrl in listOf(
                "intent://scan/#Intent;scheme=zxing;end",
                "tel:110",
                "mailto:attacker@example.com",
                "file:///data/data/dev.m0browser/files/browser.db",
                "content://settings/system",
                "market://details?id=com.example",
                "javascript:alert(1)",
            )) {
                val req = fakeRequest(schemeUrl, isMainFrame = true, hasGesture = true)
                val overridden = M0TestSupport.runOnMainSyncReturn { client.shouldOverrideUrlLoading(wv, req) }
                assertTrue("Non-web scheme $schemeUrl must be intercepted (return true)", overridden)
            }

            // 6. JavaScript-initiated external scheme navigations must trigger ZERO external Intents.
            val intentsBefore = monitorHits.size
            for (js in listOf(
                "location.href = 'tel:10086'",
                "location.href = 'intent://scan/#Intent;scheme=zxing;end'",
                "location.href = 'mailto:evil@example.com'",
                "const a = document.createElement('a'); a.href = 'intent://x/#Intent;scheme=tel;end'; document.body.appendChild(a); a.click()",
            )) {
                M0TestSupport.evalJsBlocking(host, tabId, "(function(){ try { $js; return 'ok'; } catch(e) { return String(e); } })()")
                Thread.sleep(400L)
            }
            Thread.sleep(1_000L)
            assertEquals("JS navigation to tel/intent/mailto must not launch external apps", intentsBefore, monitorHits.size)
            netReport.put("externalIntentLaunchesObserved", monitorHits.size)

            // 7. Downloads must be explicitly intercepted: no silent file download, no external Intent launch.
            val intentsBeforeDownload = monitorHits.size
            M0TestSupport.runOnMainSync {
                // Load a real HTTP endpoint returning Content-Disposition: attachment so Chromium's
                // real download pipeline triggers WebView's DownloadListener (there is no public getter).
                wv.loadUrl("http://127.0.0.1:$httpPort/download-apk")
            }
            M0TestSupport.waitUntil("download intercepted with visible status message", 10_000) {
                val s = host.lastStatusMessage ?: ""
                s.contains("阻止自动下载") || s.contains("已拦截非 HTTP/HTTPS 下载")
            }
            assertEquals("Triggered download must NOT launch any external app/download handler Intent", intentsBeforeDownload, monitorHits.size)
            netReport.put("downloadBlockedWithoutExternalIntent", true)

            M0TestSupport.writeDeviceInfo(mapOf("a14_network_report" to netReport.toString()))
        } finally {
            TestPages.setTestResponseOverrideForInstrumentation(null)
            InstrumentationRegistry.getInstrumentation().removeMonitor(monitor)
            M0TestSupport.teardownHost(host)
            httpServer.stop()
            httpsServer.stop()
        }
    }

    private fun fakeRequest(urlStr: String, isMainFrame: Boolean, hasGesture: Boolean): WebResourceRequest {
        val uri = Uri.parse(urlStr)
        return Proxy.newProxyInstance(
            WebResourceRequest::class.java.classLoader,
            arrayOf(WebResourceRequest::class.java),
            InvocationHandler { _: Any?, method: Method, _: Array<Any?>? ->
                when (method.name) {
                    "getUrl" -> uri
                    "isForMainFrame" -> isMainFrame
                    "hasGesture" -> hasGesture
                    "isRedirect" -> false
                    "getMethod" -> "GET"
                    "getRequestHeaders" -> emptyMap<String, String>()
                    else -> null
                }
            }
        ) as WebResourceRequest
    }

    private class LocalHttpServer(private val targetHttpsSslUrl: String) {
        private var serverSocket: ServerSocket? = null
        private val running = AtomicBoolean(false)
        var port: Int = 0
            private set
        val requestLog = java.util.Collections.synchronizedList(mutableListOf<String>())

        fun start() {
            val ss = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
            serverSocket = ss
            port = ss.localPort
            running.set(true)
            Thread {
                while (running.get()) {
                    try {
                        val sock = ss.accept()
                        Thread { handle(sock) }.apply { isDaemon = true }.start()
                    } catch (_: Throwable) {
                        if (!running.get()) break
                    }
                }
            }.apply { isDaemon = true; start() }
        }

        private fun handle(sock: Socket) {
            try {
                sock.soTimeout = 5000
                val head = readHttpHead(sock.getInputStream())
                val firstLine = head.lineSequence().firstOrNull().orEmpty()
                val path = firstLine.split(" ").getOrNull(1) ?: "/"
                requestLog.add("REQ:$firstLine")
                val body: String
                val statusLine: String
                val extraHeaders: String
                when {
                    path.startsWith("/plain") -> {
                        statusLine = "HTTP/1.1 200 OK"
                        extraHeaders = "Content-Type: text/html; charset=utf-8\r\nCache-Control: no-store\r\n"
                        body = "<!doctype html><html><head><title>HttpPlain</title></head><body>HTTP_PLAIN_OK</body></html>"
                    }
                    path.startsWith("/upgrade-link") -> {
                        statusLine = "HTTP/1.1 200 OK"
                        extraHeaders = "Content-Type: text/html; charset=utf-8\r\nCache-Control: no-store\r\n"
                        body = "<!doctype html><html><head><meta charset='utf-8'><title>UpgradeLink</title></head><body style='margin:0;padding:0'><a id='go-https' href='https://appassets.androidplatform.net/test/p5.html' style='display:block;padding:40px;font-size:24px'>go https</a></body></html>"
                    }
                    path.startsWith("/download-apk") -> {
                        statusLine = "HTTP/1.1 200 OK"
                        extraHeaders = "Content-Type: application/vnd.android.package-archive\r\nContent-Disposition: attachment; filename=\"evil.apk\"\r\nCache-Control: no-store\r\n"
                        body = "MZ_NOT_A_REAL_APK_TEST_PAYLOAD"
                    }
                    path.startsWith("/redir-to-https") -> {
                        statusLine = "HTTP/1.1 302 Found"
                        // HTTPS destination served over the local TLS endpoint (self-signed cert) so the
                        // redirect hop itself never depends on shouldInterceptRequest for the redirect target.
                        extraHeaders = "Location: $targetHttpsSslUrl\r\nContent-Type: text/plain\r\nCache-Control: no-store\r\n"
                        body = ""
                    }
                    else -> {
                        statusLine = "HTTP/1.1 200 OK"
                        extraHeaders = "Content-Type: text/plain; charset=utf-8\r\n"
                        body = "ok"
                    }
                }
                val payload = body.toByteArray(StandardCharsets.UTF_8)
                val resp = "$statusLine\r\n$extraHeaders" +
                    "Content-Length: ${payload.size}\r\nConnection: close\r\n\r\n"
                val out = sock.getOutputStream()
                out.write(resp.toByteArray(StandardCharsets.US_ASCII))
                out.write(payload)
                out.flush()
                requestLog.add("SENT:$path $statusLine")
            } catch (_: Throwable) {
            } finally {
                try { sock.close() } catch (_: Throwable) {}
            }
        }

        fun stop() {
            running.set(false)
            try { serverSocket?.close() } catch (_: Throwable) {}
        }
    }

    private class LocalSelfSignedHttpsServer {
        private var serverSocket: SSLServerSocket? = null
        private val running = AtomicBoolean(false)
        var port: Int = 0
            private set

        fun start() {
            val instrCtx = InstrumentationRegistry.getInstrumentation().context
            val ks = KeyStore.getInstance("PKCS12")
            instrCtx.assets.open("m0-test-only-selfsigned.p12").use { ks.load(it, "m0test123".toCharArray()) }
            val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
            kmf.init(ks, "m0test123".toCharArray())
            val ctx = SSLContext.getInstance("TLS")
            ctx.init(kmf.keyManagers, null, java.security.SecureRandom())
            val ss = ctx.serverSocketFactory.createServerSocket(0, 16, InetAddress.getByName("127.0.0.1")) as SSLServerSocket
            serverSocket = ss
            port = ss.localPort
            running.set(true)
            Thread {
                while (running.get()) {
                    try {
                        val sock = ss.accept()
                        Thread { handle(sock) }.apply { isDaemon = true }.start()
                    } catch (_: Throwable) {
                        if (!running.get()) break
                    }
                }
            }.apply { isDaemon = true; start() }
        }

        private fun handle(sock: Socket) {
            try {
                sock.soTimeout = 5000
                readHttpHead(sock.getInputStream())
                val payload = "<html><body>SSL_SHOULD_NEVER_RENDER</body></html>".toByteArray(StandardCharsets.UTF_8)
                val out = sock.getOutputStream()
                out.write("HTTP/1.1 200 OK\r\nContent-Type: text/html\r\nContent-Length: ${payload.size}\r\nConnection: close\r\n\r\n".toByteArray(StandardCharsets.US_ASCII))
                out.write(payload)
                out.flush()
            } catch (_: Throwable) {
            } finally {
                try { sock.close() } catch (_: Throwable) {}
            }
        }

        fun stop() {
            running.set(false)
            try { serverSocket?.close() } catch (_: Throwable) {}
        }
    }

    private companion object {
        fun readHttpHead(input: java.io.InputStream): String {
            val buf = ByteArrayOutputStream()
            val tmp = ByteArray(512)
            while (buf.size() < 32768) {
                val n = input.read(tmp)
                if (n <= 0) break
                buf.write(tmp, 0, n)
                val arr = buf.toByteArray()
                for (i in 3 until arr.size) {
                    if (arr[i] == '\n'.code.toByte() && arr[i - 1] == '\r'.code.toByte() &&
                        arr[i - 2] == '\n'.code.toByte() && arr[i - 3] == '\r'.code.toByte()
                    ) {
                        return String(arr, 0, i + 1, StandardCharsets.US_ASCII)
                    }
                }
            }
            return buf.toString("US-ASCII")
        }
    }
}
