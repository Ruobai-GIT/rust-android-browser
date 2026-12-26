package dev.m0browser.test

import android.app.Instrumentation
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.core.content.ContextCompat
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.m0browser.MainActivity
import dev.m0browser.browser.AppLinks
import dev.m0browser.browser.TestPages
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList

private const val ACK = "dev.m0browser.test.APP_LINK_RECEIVED"
private const val CUSTOM = "compassdemo://article/42"
private const val HTTPS = "https://links.example.test/read/42"
private const val SOURCE = TestPages.BASE + "p9801.html"
private const val FALLBACK = TestPages.BASE + "p9802.html"

@RunWith(AndroidJUnit4::class)
class AppLinkTest {
    @get:Rule val rule = createAndroidComposeRule<MainActivity>()
    private val host get() = rule.activity.hostForTest()
    private val context get() = M0TestSupport.context()
    private val received = CopyOnWriteArrayList<String>()
    private val launches = CopyOnWriteArrayList<Intent>()
    private val monitor = object : Instrumentation.ActivityMonitor() {
        override fun onStartActivity(intent: Intent?): Instrumentation.ActivityResult? {
            if (intent?.action == Intent.ACTION_VIEW) launches.add(Intent(intent))
            return super.onStartActivity(intent)
        }
    }
    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            intent.getStringExtra("received")?.let { received.add(it) }
        }
    }
    private lateinit var tab: String
    private fun <T> main(f: () -> T): T = M0TestSupport.runOnMainSyncReturn(f)

    @Before fun setup() {
        InstrumentationRegistry.getInstrumentation().addMonitor(monitor)
        ContextCompat.registerReceiver(context, receiver, IntentFilter(ACK), ContextCompat.RECEIVER_EXPORTED)
        M0TestSupport.waitUntil("browser ready", 30_000) {
            main { rule.activity.isRealBridgeReadyForTest() && rule.activity.hasWindowFocus() }
        }
        tab = main { host.openTab(0, true) }
        main { host.submitAddressInput(tab, SOURCE) }
        awaitPage(SOURCE)
    }

    @After fun cleanup() {
        InstrumentationRegistry.getInstrumentation().removeMonitor(monitor)
        context.unregisterReceiver(receiver)
        if (::tab.isInitialized) main { host.closeTab(tab) }
    }

    private fun awaitPage(url: String) {
        M0TestSupport.waitUntil("committed and focused page $url", 25_000) {
            rule.waitForIdle()
            main {
                val instance = host.getViewInstance(tab)
                instance != null && instance.lastTopUrl == url && instance.webView.isShown &&
                    instance.webView.hasWindowFocus() && host.currentSnapshot().tabs.any {
                        it.tabId == tab && it.isSelected && !it.loading && it.confirmedUrl == url
                    }
            }
        }
    }

    // Tapping a real link drives WebResourceRequest.hasGesture on the system WebView.
    private fun tapLink(link: String) {
        awaitPage(SOURCE)
        val view = main { requireNotNull(host.getViewInstance(tab)).webView }
        M0TestSupport.evalJsBlocking(host, tab, """
            document.body.innerHTML = '<a id="go" style="position:fixed;inset:0;left:0;top:0;width:100%;height:100%;display:block">Open</a>';
            document.getElementById('go').href = ${org.json.JSONObject.quote(link)};
        """.trimIndent())
        M0TestSupport.awaitDraw(view)
        val down = SystemClock.uptimeMillis()
        fun touch(action: Int) = main {
            val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, view.width / 2f, view.width / 4f, 0)
            try {
                event.source = InputDevice.SOURCE_TOUCHSCREEN
                assertTrue(view.dispatchTouchEvent(event))
            } finally { event.recycle() }
        }
        touch(MotionEvent.ACTION_DOWN)
        SystemClock.sleep(70)
        touch(MotionEvent.ACTION_UP)
    }

    private fun prompt() {
        rule.waitUntil(12_000L) { rule.onAllNodesWithTag("app_link_prompt").fetchSemanticsNodes().size == 1 }
        rule.waitForIdle()
        rule.onNodeWithTag("app_link_open_0").assertIsDisplayed()
        assertTrue(received.isEmpty())
        assertTrue(launches.isEmpty())
    }

    @Test fun confirmedGestureReachesOnlyTheChosenBrowsableApp() {
        tapLink("intent://article/42#Intent;scheme=compassdemo;package=dev.m0browser.test;" +
            "S.injected=ignore;S.browser_fallback_url=${Uri.encode(FALLBACK)};end")
        prompt()
        if (InstrumentationRegistry.getArguments().getString("captureMotion") == "true") {
            val dir = File(context.getExternalFilesDir(null), "m0-reports").apply { mkdirs() }
            val image = rule.onNodeWithTag("app_link_prompt").captureToImage().asAndroidBitmap()
            File(dir, "app-link-prompt.png").outputStream().use { check(image.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it)) }
        }
        rule.onNodeWithTag("app_link_open_0").performClick()
        rule.waitForIdle()
        M0TestSupport.waitUntil("test APK received only the sanitized deep link") { received.toList() == listOf(CUSTOM) }
        awaitPage(SOURCE)
        assertEquals(CUSTOM, launches.single().dataString)
        println("appLinkMeasurement type=intent received=1 extrasStripped=true originalPagePreserved=true")
    }

    @Test fun selectedHttpsHandlerReceivesCrossSiteLink() {
        val targets = AppLinks.targets(context, requireNotNull(AppLinks.parse(HTTPS)))
        assertTrue("No host-specific HTTPS receiver: $targets", targets.any { it.packageName == "dev.m0browser.test" })
        tapLink(HTTPS)
        prompt()
        rule.onNodeWithTag("app_link_open_0").performClick()
        rule.waitForIdle()
        M0TestSupport.waitUntil("web handler received the HTTPS link") { received.toList() == listOf(HTTPS) }
        assertEquals(HTTPS, launches.single().dataString)
        awaitPage(SOURCE)
        println("appLinkMeasurement type=https received=1 originalPagePreserved=true")
    }

    @Test fun userMayStayOnTheWebAndMissingAppUsesHttpsFallback() {
        tapLink(CUSTOM)
        prompt()
        rule.onNodeWithTag("app_link_web").performClick()
        rule.waitForIdle()
        awaitPage(SOURCE)
        tapLink("intent://article/42#Intent;scheme=compassdemo;package=invalid.missing.receiver;S.browser_fallback_url=${Uri.encode(FALLBACK)};end")
        awaitPage(FALLBACK)
        assertTrue(received.isEmpty())
        assertTrue(launches.isEmpty())
        rule.onNodeWithTag("app_link_prompt").assertDoesNotExist()
    }

    @Test fun scriptCannotOpenInstalledAppAndTabSwitchInvalidatesPendingOffer() {
        M0TestSupport.evalJsBlocking(host, tab, "location.href = '$CUSTOM'")
        M0TestSupport.waitUntil("script gesture blocked") { host.lastStatusMessage?.contains("拦截") == true }
        rule.onNodeWithTag("app_link_prompt").assertDoesNotExist()
        tapLink(CUSTOM)
        prompt()
        val next = main { host.openTab(0, true) }
        rule.waitForIdle()
        rule.onNodeWithTag("app_link_prompt").assertDoesNotExist()
        main { host.closeTab(next) }
        awaitPage(SOURCE)
        assertTrue(received.isEmpty())
        assertTrue(launches.isEmpty())
    }

    @Test fun keepingLinksOnTheWebForOneSiteCanBeReversed() {
        fun toggle(expected: String) {
            rule.onNodeWithTag("page_menu").performClick()
            rule.onNodeWithTag("site_app_links").assertIsDisplayed().performClick()
            rule.onNodeWithTag("site_app_links").assertTextContains(expected)
            rule.onNode(SemanticsMatcher.keyIsDefined(SemanticsActions.Dismiss), useUnmergedTree = true)
                .performSemanticsAction(SemanticsActions.Dismiss)
            rule.waitForIdle()
        }
        toggle("已禁止此网站打开 App")
        try {
            tapLink("intent://article/42#Intent;scheme=compassdemo;package=dev.m0browser.test;" +
                "S.browser_fallback_url=${Uri.encode(FALLBACK)};end")
            awaitPage(FALLBACK)
            rule.onNodeWithTag("app_link_prompt").assertDoesNotExist()
            assertTrue(launches.isEmpty())
            assertTrue(received.isEmpty())
        } finally {
            toggle("打开 App 前询问")
        }
        main { host.submitAddressInput(tab, SOURCE) }
        tapLink(CUSTOM)
        prompt()
        rule.onNodeWithTag("app_link_web").performClick()
        awaitPage(SOURCE)
        assertTrue(launches.isEmpty())
    }

    @Test fun rejectsUnsafeSchemesAndGeneralBrowsers() {
        listOf("file:///secret", "content://provider/item", "javascript:alert(1)", "tel:*123%23",
            "intent://open#Intent;scheme=file;end", "intent://x#Intent;scheme=compassdemo;component=p/.A;end",
            "intent://x#Intent;scheme=compassdemo;action=android.intent.action.SEND;end",
            "https://user@links.example.test/", "https://user:pass@links.example.test/").forEach { assertNull(it, AppLinks.parse(it)) }
        val safe = requireNotNull(AppLinks.parse("intent://article/42#Intent;scheme=compassdemo;S.browser_fallback_url=javascript%3Abad;end"))
        assertNull(safe.webUrl)
        assertTrue(AppLinks.targets(context, requireNotNull(AppLinks.parse(SOURCE))).isEmpty())
        assertEquals(listOf("dev.m0browser.test"), AppLinks.targets(context, requireNotNull(AppLinks.parse(CUSTOM))).map { it.packageName })
    }
}
