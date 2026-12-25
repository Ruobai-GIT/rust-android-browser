package dev.m0browser.test

import android.view.View
import android.view.WindowManager
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performImeAction
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeLeft
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.webkit.WebViewFeature
import dev.m0browser.MainActivity
import dev.m0browser.browser.TestPages
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SafariUiTest {
    @get:Rule
    val rule = createAndroidComposeRule<MainActivity>()

    private val host get() = rule.activity.hostForTest()
    private val initialIds = mutableSetOf<String>()
    private lateinit var tabId: String

    @Before
    fun newNormalTab() {
        M0TestSupport.waitUntil("SQLite bridge ready", 30_000L) {
            rule.activity.isRealBridgeReadyForTest() && host.currentSnapshot().selectedTabId != null
        }
        initialIds.addAll(host.currentSnapshot().tabs.map { it.tabId })
        pageAction("new_normal_button")
        tabId = requireNotNull(host.currentSnapshot().selectedTabId)
        assertFalse(tabId in initialIds)
        rule.onNodeWithTag("start_page").assertIsDisplayed()
    }

    @After
    fun closeCreatedTabs() {
        if (!::tabId.isInitialized) return
        M0TestSupport.runOnMainSync {
            host.currentSnapshot().tabs.filterNot { it.tabId in initialIds }.forEach { host.closeTab(it.tabId) }
        }
    }

    private fun click(tag: String) {
        rule.onNodeWithTag(tag).assertIsEnabled().performClick()
        rule.waitForIdle()
    }

    private fun pageAction(tag: String) {
        click("page_menu")
        click(tag)
    }

    private fun visit(url: String, expectedId: String = tabId) {
        click("address_bar")
        val address = rule.onNodeWithTag("address_bar")
        address.performTextClearance()
        address.performTextInput(url)
        rule.waitForIdle()
        address.assertTextEquals(url)
        address.performImeAction()
        awaitPage(url, expectedId)
    }

    private fun awaitPage(url: String, expectedId: String = tabId) {
        M0TestSupport.waitUntil("visible, committed page $url", 25_000L) {
            // The start page hides the WebView's parent. Pump Compose frames while waiting
            // for native navigation callbacks so AndroidView.update can reveal it.
            rule.waitForIdle()
            M0TestSupport.runOnMainSyncReturn {
                val snapshot = host.currentSnapshot()
                val tab = snapshot.tabs.singleOrNull { it.isSelected }
                val view = host.getViewInstance(expectedId)?.webView
                val ready = snapshot.selectedTabId == expectedId && tab?.tabId == expectedId &&
                    !tab.loading && tab.confirmedUrl == url && view?.url == url && view.isShown
                if (!ready) throw AssertionError(
                    "expectedTab=$expectedId selected=${snapshot.selectedTabId} marked=${tab?.tabId} " +
                        "loading=${tab?.loading} confirmed=${tab?.confirmedUrl} webUrl=${view?.url} " +
                        "shown=${view?.isShown} attached=${view?.isAttachedToWindow} visibility=${view?.visibility} " +
                        "parent=${(view?.parent as? View)?.visibility} status=${host.lastStatusMessage}"
                )
                true
            }
        }
        rule.waitForIdle()
        rule.onNodeWithTag("connection_https_secure", useUnmergedTree = true).assertIsDisplayed()
    }

    @Test
    fun historyAndBookmarksFollowTheDisplayedPage() {
        val first = TestPages.BASE + "p9701.html"
        val second = TestPages.BASE + "p" + System.currentTimeMillis() + ".html"
        visit(first)
        visit(second)
        click("back")
        awaitPage(first)
        click("forward")
        awaitPage(second)

        pageAction("save_bookmark")
        val bridge = M0TestSupport.app().getBrowserBridgeBlocking(timeoutMs = 10_000L)
        val item = bridge.listBookmarks(second, null, 10u).items.single { it.url == second }
        click("library")
        val remove = "remove_" + item.id
        rule.waitUntil(10_000L) { rule.onAllNodesWithTag(remove).fetchSemanticsNodes().isNotEmpty() }
        click(remove)
        rule.onNodeWithText("删除").performClick()
        rule.waitForIdle()
        assertTrue(bridge.listBookmarks(second, null, 10u).items.isEmpty())
        rule.onNodeWithText("完成").performClick()
        awaitPage(second)
    }

    @Test
    fun overviewCapturesPageAndSwipingClosesOnlyTheNewCard() {
        val url = TestPages.BASE + "p9702.html"
        visit(url)
        click("tabs_button")
        rule.onNodeWithTag("preview_$tabId", useUnmergedTree = true).assertIsDisplayed()
        click("overview_add")
        val other = requireNotNull(host.currentSnapshot().selectedTabId)
        assertNotEquals(tabId, other)
        click("tabs_button")
        rule.onNodeWithTag("tab_card_$other").performTouchInput { swipeLeft() }
        rule.waitForIdle()
        assertFalse(host.currentSnapshot().tabs.any { it.tabId == other })
        click("tab_card_$tabId")
        awaitPage(url)
    }

    @Test
    fun toolbarCollapsesOnScrollAndManualRetryRestoresAQueryPage() {
        val url = TestPages.BASE + "p9703.html?q=one"
        visit(url)
        M0TestSupport.evalJsBlocking(host, tabId, "document.body.style.height='6000px'; window.scrollTo(0, 900)")
        rule.waitUntil(10_000L) { rule.onAllNodesWithTag("tabs_button").fetchSemanticsNodes().isEmpty() }
        M0TestSupport.evalJsBlocking(host, tabId, "window.scrollTo(0, 0)")
        rule.waitUntil(10_000L) { rule.onAllNodesWithTag("tabs_button").fetchSemanticsNodes().isNotEmpty() }

        fun assertPaused() {
            rule.onNodeWithText("重新打开").assertIsDisplayed()
            rule.onNodeWithTag("connection_https_secure", useUnmergedTree = true).assertDoesNotExist()
            rule.onNodeWithTag("share").assertIsNotEnabled()
            val tab = host.currentSnapshot().tabs.single { it.isSelected }
            assertEquals(tabId, tab.tabId)
            assertEquals(url, tab.confirmedUrl)
            assertTrue(tab.needsManualRetry)
            assertFalse(tab.hasView)
        }
        M0TestSupport.runOnMainSync { host.handleRendererGoneForTest(tabId) }
        assertPaused()
        pageAction("new_normal_button")
        click("tabs_button")
        click("tab_card_$tabId")
        assertPaused()
        rule.activityRule.scenario.recreate()
        M0TestSupport.waitUntil("real bridge reattached to paused tab") {
            rule.activity.isRealBridgeReadyForTest() && host.currentSnapshot().selectedTabId == tabId
        }
        assertPaused()
        rule.onNodeWithText("重新打开").performClick()
        awaitPage(url)
        assertFalse(host.currentSnapshot().tabs.single { it.isSelected }.needsManualRetry)
    }

    @Test
    fun privatePreviewAndSeparateSessionGroups() {
        fun secure() = M0TestSupport.runOnMainSyncReturn {
            rule.activity.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE != 0
        }
        fun profile() = M0TestSupport.runOnMainSyncReturn {
            requireNotNull(host.getSelectedViewInstance()?.profileName)
        }
        assertFalse(secure())
        click("tabs_button")
        rule.onNodeWithText("无痕").performClick()
        rule.waitForIdle()
        assertTrue(secure())
        val supported = WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)
        if (!supported) rule.onNodeWithTag("overview_add").assertIsNotEnabled()
        click("tabs_done")
        assertFalse(secure())
        if (!supported) return

        pageAction("new_private_button")
        val first = profile()
        assertTrue(secure())
        pageAction("new_private_group")
        val second = profile()
        assertNotEquals(first, second)
        val previous = requireNotNull(host.currentSnapshot().selectedTabId)
        visit(TestPages.BASE + "p9705.html", previous)
        M0TestSupport.runOnMainSync { host.handleRendererGoneForTest(previous) }
        rule.onNodeWithText("重新打开").assertIsDisplayed()
        assertTrue(secure())
        pageAction("new_private_button")
        assertNotEquals(previous, host.currentSnapshot().selectedTabId)
        assertEquals(second, profile())
        pageAction("new_private_button")
        assertEquals(second, profile())
        pageAction("new_normal_button")
        assertFalse(secure())
    }
}
