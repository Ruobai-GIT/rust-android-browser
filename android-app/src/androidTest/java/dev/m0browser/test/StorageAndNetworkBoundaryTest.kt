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
            assertAll4ChannelsPresent("normal initial write", readAllChannels(host, normalId), normalTag)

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

            val readA = readAllChannels(host, a1)
            val readA2 = readAllChannels(host, a2)
            val readB = readAllChannels(host, b1)
            val readN = readAllChannels(host, normalId)

            assertAll4ChannelsPresent("A1 own marker", readA, tagA)
            assertAll4ChannelsPresent("A2 sibling tab in group A sees group A marker", readA2, tagA)
            assertAll4ChannelsPresent("B1 own marker", readB, tagB)
            assertAll4ChannelsPresent("Normal own marker", readN, normalTag)
            assertFalse("A must not see B marker: $readA", readA.contains(tagB))
            assertFalse("A must not see normal marker: $readA", readA.contains(normalTag))
            assertFalse("B must not see A marker: $readB", readB.contains(tagA))
            assertFalse("B must not see normal marker: $readB", readB.contains(normalTag))
            assertFalse("Normal must not see A marker: $readN", readN.contains(tagA))
            assertFalse("Normal must not see B marker: $readN", readN.contains(tagB))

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
            val readBAfterAClosed = readAllChannels(host, b1)
            assertAll4ChannelsPresent("B storage still intact after A closed", readBAfterAClosed, tagB)
            assertFalse(readBAfterAClosed.contains(tagA))
            val readNAfterAClosed = readAllChannels(host, normalId)
            assertAll4ChannelsPresent("Normal storage still intact after A closed", readNAfterAClosed, normalTag)
            assertFalse(readNAfterAClosed.contains(tagA))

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

    private fun assertAll4ChannelsPresent(label: String, blob: String, tag: String) {
        val o = JSONObject(blob)
        assertTrue("$label cookie missing: $o", o.optString("cookie").contains(tag))
        assertTrue("$label localStorage missing: $o", o.optString("ls").contains(tag))
        assertTrue("$label idb missing: $o", o.optString("idb").contains(tag))
        assertTrue("$label cache missing: $o", o.optString("cache").contains(tag))
    }

    private fun readAllChannels(host: dev.m0browser.browser.BrowserHost, tabId: String): String {
        val raw = M0TestSupport.evalJsAsyncBlocking(
            host, tabId,
            """
            const out = { cookie: document.cookie, ls: localStorage.getItem('m0_marker') || '', idb: '', cache: '' };
            try {
              out.idb = await new Promise((resolve) => {
                const req = indexedDB.open('m0test');
                req.onerror = () => resolve('');
                req.onsuccess = () => {
                  const db = req.result;
                  if (!db.objectStoreNames.contains('markers')) { db.close(); resolve(''); return; }
                  const tx = db.transaction('markers', 'readonly');
                  const r = tx.objectStore('markers').get('m0_marker');
                  r.onsuccess = () => { const v = r.result || ''; db.close(); resolve(String(v)); };
                  r.onerror = () => { db.close(); resolve(''); };
                };
              });
            } catch (e) {}
            try {
              const c = await caches.open('m0test-cache');
              const resp = await c.match('/m0-marker');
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
                const db = openDatabase('m0_websql_probe', '1.0', 'probe', 1024 * 1024);
                db.transaction((tx) => {
                  tx.executeSql('CREATE TABLE IF NOT EXISTS kv (k TEXT PRIMARY KEY, v TEXT)', [], () => {}, () => {});
                  tx.executeSql('INSERT OR REPLACE INTO kv (k, v) VALUES (?, ?)', ['probe', '$tagPrefix'], () => {}, () => {});
                }, (err) => resolve('WEBSQL_ERR:' + err.message), () => {
                  db.transaction((tx) => {
                    tx.executeSql('SELECT v FROM kv WHERE k = ?', ['probe'], (t, rs) => {
                      resolve(rs.rows.length > 0 ? ('WRITE_OK:' + rs.rows.item(0).v) : 'WEBSQL_ERR:empty');
                    }, (t, e) => { resolve('WEBSQL_ERR:' + e.message); return true; });
                  });
                });
              } catch (e) { resolve('WEBSQL_ERR:' + e.message); }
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
        val httpServer = LocalHttpServer()
        val httpsServer = LocalSelfSignedHttpsServer()
        httpServer.start()
        httpsServer.start()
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

            // 2. HTTP -> HTTPS redirect: final URL HTTPS and insecure warning cleared.
            M0TestSupport.loadUrlBlocking(host, tabId, "http://127.0.0.1:$httpPort/redir-to-https")
            M0TestSupport.waitUntil("HTTP->HTTPS redirect commits HTTPS", 20_000) {
                M0TestSupport.runOnMainSyncReturn { host.getViewInstance(tabId)?.webView?.url } ==
                    "https://appassets.androidplatform.net/test/p5.html"
            }
            M0TestSupport.waitUntil("HTTP->HTTPS secure status restored", 15_000) {
                val s = host.lastStatusMessage ?: ""
                s.contains("HTTPS") && !s.contains("不安全")
            }
            netReport.put("httpToHttpsRedirectVerified", true)

            // 3. HTTPS -> HTTP redirect via controlled test override (production hook is null otherwise).
            TestPages.setTestResponseOverrideForInstrumentation { rawPath ->
                val clean = rawPath.substringBefore('?').trimStart('/')
                if (clean == "redir-downgrade") {
                    WebResourceResponse(
                        "text/plain", "utf-8", 302, "Found",
                        mapOf("Location" to "http://127.0.0.1:$httpPort/plain", "Cache-Control" to "no-store"),
                        ByteArrayInputStream(ByteArray(0)),
                    )
                } else {
                    null
                }
            }
            try {
                M0TestSupport.loadUrlBlocking(host, tabId, "https://appassets.androidplatform.net/test/redir-downgrade")
                M0TestSupport.waitUntil("HTTPS->HTTP downgrade lands on http URL", 20_000) {
                    M0TestSupport.runOnMainSyncReturn { host.getViewInstance(tabId)?.webView?.url }
                        .orEmpty().startsWith("http://127.0.0.1:$httpPort/plain")
                }
                M0TestSupport.waitUntil("HTTPS->HTTP downgrade shows insecure warning", 15_000) {
                    val s = host.lastStatusMessage ?: ""
                    s.contains("不安全") && s.contains("HTTP") && !s.startsWith("HTTPS 加密连接")
                }
                netReport.put("httpsToHttpDowngradeWarningVerified", host.lastStatusMessage ?: "")
            } finally {
                TestPages.setTestResponseOverrideForInstrumentation(null)
            }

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

    private class LocalHttpServer {
        private var serverSocket: ServerSocket? = null
        private val running = AtomicBoolean(false)
        var port: Int = 0
            private set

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
                val body: String
                val statusLine: String
                val extraHeaders: String
                when {
                    path.startsWith("/plain") -> {
                        statusLine = "HTTP/1.1 200 OK"
                        extraHeaders = "Content-Type: text/html; charset=utf-8\r\nCache-Control: no-store\r\n"
                        body = "<!doctype html><html><head><title>HttpPlain</title></head><body>HTTP_PLAIN_OK</body></html>"
                    }
                    path.startsWith("/redir-to-https") -> {
                        statusLine = "HTTP/1.1 302 Found"
                        extraHeaders = "Location: https://appassets.androidplatform.net/test/p5.html\r\nContent-Type: text/plain\r\nCache-Control: no-store\r\n"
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
