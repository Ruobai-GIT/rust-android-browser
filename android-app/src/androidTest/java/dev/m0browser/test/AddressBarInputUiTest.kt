package dev.m0browser.test

import android.os.SystemClock
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.ComposeTestRule
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performImeAction
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.click
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.m0browser.MainActivity
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

// Android drives the IME insets separately from Compose's test clock. Inject a real tap only
// once the target has stopped moving. A permanently missing or moving target fails the test.
internal fun ComposeTestRule.awaitAddressControl(tag: String) {
    var previous = Rect.Zero
    var since = SystemClock.uptimeMillis()
    waitUntil(5_000L) {
        val node = onAllNodesWithTag(tag).fetchSemanticsNodes().singleOrNull()
        val bounds = if (node == null) Rect.Zero else runOnIdle { node.boundsInRoot }
        if (bounds != previous) {
            previous = bounds
            since = SystemClock.uptimeMillis()
        }
        !bounds.isEmpty && SystemClock.uptimeMillis() - since >= 180L
    }
    onNodeWithTag(tag).assertIsDisplayed()
}

/**
 * End-to-end address bar UI verification (regression for "网址输不了"):
 * Exercises the REAL Compose address bar + keyboard IME action + ViewModel + BrowserHost + WebView
 * on the minified release APK, rather than calling host methods directly.
 */
@RunWith(AndroidJUnit4::class)
class AddressBarInputUiTest {
    @get:Rule
    val rule = createAndroidComposeRule<MainActivity>()

    @Test
    fun userTypesUrlIntoAddressBarAndPageLoadsInVisibleWebView() {
        // Wait for real async SQLite bridge + first normal tab to be ready.
        M0TestSupport.waitUntil("real bridge ready and initial tab present", timeoutMs = 30_000L) {
            rule.activity.isRealBridgeReadyForTest() &&
                rule.activity.hostForTest().currentSnapshot().selectedTabId != null
        }
        assertSelectedTabIsInRealSqliteBridge()

        // Make sure a normal tab (not private) is selected and clean of previous markers.
        val targetUrl = "https://appassets.androidplatform.net/test/p7.html"
        rule.onNodeWithTag("address_bar").assertExists()
        rule.onNodeWithTag("address_bar").performClick()
        rule.onNodeWithTag("address_bar").performTextClearance()
        rule.onNodeWithTag("address_bar").performTextInput(targetUrl)
        rule.waitForIdle()
        rule.onNodeWithTag("address_bar").assertTextEquals(targetUrl)

        // Simulate pressing IME "Go" (what a user presses on the soft keyboard).
        rule.onNodeWithTag("address_bar").performImeAction()
        rule.waitForIdle()

        // Page must actually commit and load in a VISIBLE WebView on the selected tab.
        // WebView APIs must only be touched on the main thread.
        M0TestSupport.waitUntil("typed URL loads in selected WebView", timeoutMs = 25_000L) {
            M0TestSupport.runOnMainSyncReturn {
                val host = rule.activity.hostForTest()
                val snap = host.currentSnapshot()
                val sel = snap.selectedTabId
                val inst = sel?.let { host.getViewInstance(it) }
                val visible = inst != null && inst.webView.visibility == android.view.View.VISIBLE
                val webUrl = inst?.webView?.url
                val confirmed = snap.tabs.firstOrNull { it.tabId == sel }?.confirmedUrl
                (visible && (webUrl?.startsWith(targetUrl) == true || confirmed == targetUrl)) ||
                    throw AssertionError("visible=$visible webUrl=$webUrl confirmed=$confirmed status=${host.lastStatusMessage}")
            }
        }

        // 2. Verify Chinese / keyword text stays in the field and navigates (search) rather than being wiped.
        // Use a normal tab (private tabs are intentionally rejected on WebViews without MULTI_PROFILE, e.g. API 29).
        // Also test tapping the on-screen "前往" button here (previous test used IME action), with keyboard visible.
        rule.onNodeWithTag("page_menu").performClick()
        rule.onNodeWithTag("new_normal_button").assertExists()
        rule.onNodeWithTag("new_normal_button").performClick()
        rule.waitForIdle()
        rule.onNodeWithTag("address_bar").performClick()
        rule.onNodeWithTag("address_bar").performTextClearance()
        rule.onNodeWithTag("address_bar").performTextInput("安卓浏览器")
        rule.waitForIdle()
        rule.onNodeWithTag("address_bar").assertTextEquals("安卓浏览器")
        // Real touch injection (down + up through Android view hierarchy): touch-down moves focus to the
        // button and hides IME, touch-up triggers onClick. Guards against losing typed text on touch-down focus loss.
        rule.awaitAddressControl("address_go")
        rule.onNodeWithTag("address_go").performTouchInput { click() }
        rule.waitForIdle()
        rule.onNodeWithTag("address_go").assertDoesNotExist()

        M0TestSupport.waitUntil("Chinese search query triggers navigation (Bing search URL)", timeoutMs = 25_000L) {
            M0TestSupport.runOnMainSyncReturn {
                val host = rule.activity.hostForTest()
                val sel = host.currentSnapshot().selectedTabId ?: return@runOnMainSyncReturn false
                val u = host.getViewInstance(sel)?.webView?.url.orEmpty()
                u.contains("bing.com/search?q=") || u.contains("%E5%AE%89%E5%8D%93")
            }
        }
    }

    @Test
    fun cleartextHttpUrlTypedInAddressBarLoadsAndShowsInsecureWarning() {
        val body = "<!doctype html><html><head><meta charset='utf-8'><title>M0HttpCleartext</title></head><body><h1 id='http-ok'>cleartext-ok</h1></body></html>"
            .toByteArray(Charsets.UTF_8)
        val running = AtomicBoolean(true)
        val requestReceived = CountDownLatch(1)
        val allowResponse = CountDownLatch(1)
        val server = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
        val acceptThread = Thread {
            while (running.get()) {
                try {
                    val socket = server.accept()
                    Thread {
                        try {
                            socket.soTimeout = 3000
                            val input = socket.getInputStream()
                            val header = StringBuilder()
                            val buf = ByteArray(1024)
                            while (!header.toString().contains("\r\n\r\n")) {
                                val n = input.read(buf)
                                if (n <= 0) break
                                header.append(String(buf, 0, n, Charsets.ISO_8859_1))
                                if (header.length > 16384) break
                            }
                            requestReceived.countDown()
                            check(allowResponse.await(30, TimeUnit.SECONDS))
                            val out = socket.getOutputStream()
                            out.write(
                                (
                                    "HTTP/1.1 200 OK\r\n" +
                                        "Content-Type: text/html; charset=utf-8\r\n" +
                                        "Content-Length: ${body.size}\r\n" +
                                        "Connection: close\r\n\r\n"
                                    ).toByteArray(Charsets.US_ASCII)
                            )
                            out.write(body)
                            out.flush()
                        } catch (_: Throwable) {
                        } finally {
                            try {
                                socket.close()
                            } catch (_: Throwable) {
                            }
                        }
                    }.apply { isDaemon = true }.start()
                } catch (_: Throwable) {
                    if (!running.get()) break
                }
            }
        }.apply { isDaemon = true }

        try {
            acceptThread.start()
            val httpUrl = "http://127.0.0.1:${server.localPort}/plain"
            M0TestSupport.waitUntil("real bridge ready for HTTP test", timeoutMs = 30_000L) {
                rule.activity.isRealBridgeReadyForTest() &&
                    rule.activity.hostForTest().currentSnapshot().selectedTabId != null
            }

            val host = rule.activity.hostForTest()
            val id = requireNotNull(host.currentSnapshot().selectedTabId)
            val httpsUrl = "https://appassets.androidplatform.net/test/p9704.html"
            M0TestSupport.loadUrlBlocking(host, id, httpsUrl)
            M0TestSupport.waitUntil("HTTPS page finished") {
                host.currentSnapshot().tabs.any { it.tabId == id && it.confirmedUrl == httpsUrl && !it.loading }
            }
            rule.onNodeWithTag("connection_https_secure", useUnmergedTree = true).assertIsDisplayed()
            rule.onNodeWithTag("address_bar").performClick()
            rule.onNodeWithTag("address_bar").performTextClearance()
            rule.onNodeWithTag("address_bar").performTextInput(httpUrl)
            rule.waitForIdle()
            rule.onNodeWithTag("address_bar").assertTextEquals(httpUrl)
            rule.onNodeWithTag("address_bar").performImeAction()
            rule.waitForIdle()

            // Before the HTTP response commits, the old HTTPS URL must not be shared or bookmarked.
            assertTrue("server received HTTP navigation", requestReceived.await(15, TimeUnit.SECONDS))
            rule.onNodeWithTag("navigation_progress").assertIsDisplayed()
            rule.onNodeWithTag("connection_https_secure", useUnmergedTree = true).assertDoesNotExist()
            rule.onNodeWithTag("page_menu").performClick()
            rule.onNodeWithTag("share").assertIsNotEnabled()
            rule.onNodeWithTag("save_reading").assertIsNotEnabled()
            rule.onNodeWithTag("save_bookmark").assertIsNotEnabled()
            allowResponse.countDown()
            rule.onNode(SemanticsMatcher.keyIsDefined(SemanticsActions.Dismiss), useUnmergedTree = true)
                .performSemanticsAction(SemanticsActions.Dismiss)
            rule.waitForIdle()
            rule.onNodeWithTag("save_bookmark").assertDoesNotExist()
            M0TestSupport.waitUntil("cleartext HTTP page loads in visible WebView", timeoutMs = 25_000L) {
                M0TestSupport.runOnMainSyncReturn {
                    val sel = host.currentSnapshot().selectedTabId ?: return@runOnMainSyncReturn false
                    val inst = host.getViewInstance(sel) ?: return@runOnMainSyncReturn false
                    if (inst.webView.url?.startsWith(httpUrl) != true || inst.webView.visibility != android.view.View.VISIBLE) {
                        throw AssertionError("http not loaded: url=${inst.webView.url} vis=${inst.webView.visibility} status=${host.lastStatusMessage}")
                    }
                    true
                }
            }

            // Verify the cleartext warning remains visible to the user after page load (design doc: "对 HTTP 明示不安全").
            M0TestSupport.waitUntil("HTTP response committed") {
                host.currentSnapshot().tabs.any { it.tabId == id && it.confirmedUrl == httpUrl && !it.loading }
            }
            rule.onNodeWithTag("connection_http_warning", useUnmergedTree = true).assertIsDisplayed()
            rule.onNodeWithTag("navigation_progress").assertDoesNotExist()
            rule.onNodeWithTag("page_menu").performClick()
            rule.onNodeWithTag("share").assertIsEnabled()
            rule.onNodeWithTag("save_reading").assertIsEnabled()
            rule.onNode(SemanticsMatcher.keyIsDefined(SemanticsActions.Dismiss), useUnmergedTree = true)
                .performSemanticsAction(SemanticsActions.Dismiss)
            rule.waitForIdle()
            M0TestSupport.waitUntil("HTTP insecure warning shown in status bar", timeoutMs = 10_000L) {
                M0TestSupport.runOnMainSyncReturn {
                    rule.activity.hostForTest().lastStatusMessage.orEmpty()
                }.contains("HTTP 明文连接")
            }
        } finally {
            allowResponse.countDown()
            running.set(false)
            try {
                server.close()
            } catch (_: Throwable) {
            }
        }
    }

    @Test
    fun addressBarStillWorksAfterActivityRecreation() {
        M0TestSupport.waitUntil("real bridge ready before recreate", timeoutMs = 30_000L) {
            rule.activity.isRealBridgeReadyForTest() &&
                rule.activity.hostForTest().currentSnapshot().selectedTabId != null
        }
        assertSelectedTabIsInRealSqliteBridge()

        // Simulate Activity recreation (screen rotation / dark mode toggle / locale change).
        val scenario = rule.activityRule.scenario
        scenario.recreate()
        rule.waitForIdle()

        M0TestSupport.waitUntil("host attached to real bridge with selected tab after recreate", timeoutMs = 20_000L) {
            var ok = false
            scenario.onActivity { a ->
                ok = a.isRealBridgeReadyForTest() &&
                    a.hostForTest().currentSnapshot().selectedTabId != null
            }
            ok
        }
        assertSelectedTabIsInRealSqliteBridge()

        val targetUrl = "https://appassets.androidplatform.net/test/p6.html"
        rule.onNodeWithTag("address_bar").assertExists()
        rule.onNodeWithTag("address_bar").performClick()
        rule.onNodeWithTag("address_bar").performTextClearance()
        rule.onNodeWithTag("address_bar").performTextInput(targetUrl)
        rule.waitForIdle()
        rule.onNodeWithTag("address_bar").assertTextEquals(targetUrl)
        rule.onNodeWithTag("address_bar").performImeAction()
        rule.waitForIdle()

        M0TestSupport.waitUntil("typed URL after recreate loads in visible WebView on real bridge", timeoutMs = 25_000L) {
            val snapBox = arrayOfNulls<dev.m0browser.browser.core.BrowserSnapshotDto>(1)
            val urlBox = arrayOfNulls<String>(1)
            val visBox = BooleanArray(1)
            scenario.onActivity { a ->
                val host = a.hostForTest()
                val snap = host.currentSnapshot()
                val sel = snap.selectedTabId
                val inst = sel?.let { host.getViewInstance(it) }
                urlBox[0] = inst?.webView?.url
                visBox[0] = inst != null && inst.webView.visibility == android.view.View.VISIBLE
                snapBox[0] = snap
            }
            val realBridge = M0TestSupport.app().getBrowserBridgeBlocking(timeoutMs = 10_000L)
            val sel = snapBox[0]?.selectedTabId
            val inRealBridge = sel != null && realBridge.snapshot().tabs.any { it.tabId == sel }
            val loaded = urlBox[0]?.startsWith(targetUrl) == true ||
                snapBox[0]?.tabs?.firstOrNull { it.tabId == sel }?.confirmedUrl == targetUrl
            (visBox[0] && inRealBridge && loaded) ||
                throw AssertionError("after recreate: sel=$sel vis=${visBox[0]} url=${urlBox[0]} inRealBridge=$inRealBridge")
        }
    }

    /** Fails if MainActivity is bound to an in-memory placeholder bridge instead of the shared SQLite bridge. */
    private fun assertSelectedTabIsInRealSqliteBridge() {
        val hostSnap = M0TestSupport.runOnMainSyncReturn { rule.activity.hostForTest().currentSnapshot() }
        val sel = hostSnap.selectedTabId ?: throw AssertionError("host has no selected tab")
        val realBridge = M0TestSupport.app().getBrowserBridgeBlocking(timeoutMs = 20_000L)
        val realTabIds = realBridge.snapshot().tabs.map { it.tabId }.toSet()
        assertTrue(
            "UI host must use the real SQLite bridge (selected tab $sel not found in real bridge tabs $realTabIds)",
            realTabIds.contains(sel),
        )
    }
}
