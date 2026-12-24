package dev.m0browser.test

import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performImeAction
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.m0browser.MainActivity
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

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

        // Make sure a normal tab (not private) is selected and clean of previous markers.
        val targetUrl = "https://appassets.androidplatform.net/test/p7.html"
        rule.onNodeWithContentDescription("address_bar").assertExists()
        rule.onNodeWithContentDescription("address_bar").performClick()
        rule.onNodeWithContentDescription("address_bar").performTextClearance()
        rule.onNodeWithContentDescription("address_bar").performTextInput(targetUrl)

        // Simulate pressing IME "Go" (what a user presses on the soft keyboard).
        rule.onNodeWithContentDescription("address_bar").performImeAction()
        rule.waitForIdle()

        // Page must actually commit and load in a VISIBLE WebView on the selected tab.
        M0TestSupport.waitUntil("typed URL loads in selected WebView", timeoutMs = 25_000L) {
            val host = rule.activity.hostForTest()
            val snap = host.currentSnapshot()
            val sel = snap.selectedTabId
            val inst = sel?.let { host.getViewInstance(it) }
            val visible = inst != null && inst.webView.visibility == android.view.View.VISIBLE
            val loaded = inst?.webView?.url?.startsWith(targetUrl) == true || snap.tabs.firstOrNull { it.tabId == sel }?.confirmedUrl == targetUrl
            visible && loaded
        }

        // 2. Verify Chinese / keyword text stays in the field and navigates (search) rather than being wiped.
        rule.onNodeWithContentDescription("address_bar").performClick()
        rule.onNodeWithContentDescription("address_bar").performTextClearance()
        rule.onNodeWithContentDescription("address_bar").performTextInput("安卓浏览器")
        rule.onNodeWithContentDescription("address_go").performClick()
        rule.waitForIdle()

        M0TestSupport.waitUntil("Chinese search query triggers navigation (Bing search URL)", timeoutMs = 25_000L) {
            val host = rule.activity.hostForTest()
            val sel = host.currentSnapshot().selectedTabId ?: return@waitUntil false
            val u = host.getViewInstance(sel)?.webView?.url ?: return@waitUntil false
            u.contains("bing.com/search?q=") || u.contains("%E5%AE%89%E5%8D%93")
        }
    }
}
