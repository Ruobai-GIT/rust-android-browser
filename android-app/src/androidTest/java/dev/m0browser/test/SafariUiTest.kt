package dev.m0browser.test

import android.animation.ValueAnimator
import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import android.view.PixelCopy
import android.view.View
import android.view.WindowManager
import android.webkit.WebView
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performImeAction
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipe
import androidx.compose.ui.test.swipeLeft
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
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
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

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
        if (tag == "cancel_edit") rule.awaitAddressControl(tag)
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

    // Only enabled on a fresh GitHub emulator. Capture this app window, never the display or a private tab.
    private fun frame(name: String) {
        if (InstrumentationRegistry.getArguments().getString("captureMotion") != "true") return
        rule.waitForIdle()
        val window = rule.activity.window
        val ready = CountDownLatch(1)
        var status = -1
        val bitmap = M0TestSupport.runOnMainSyncReturn {
            check(window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE == 0)
            check(host.currentSnapshot().tabs.none { it.mode == 1u })
            val decor = window.decorView
            val image = Bitmap.createBitmap(decor.width, decor.height, Bitmap.Config.ARGB_8888)
            decor.postOnAnimation {
                decor.postOnAnimation {
                    PixelCopy.request(window, image, { status = it; ready.countDown() }, Handler(Looper.getMainLooper()))
                }
            }
            image
        }
        try {
            assertTrue(ready.await(8, TimeUnit.SECONDS))
            assertEquals(PixelCopy.SUCCESS, status)
            val reports = File(M0TestSupport.context().getExternalFilesDir(null), "m0-reports").apply { mkdirs() }
            File(reports, "motion-$name.png").outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        } finally {
            bitmap.recycle()
        }
    }

    @Test
    fun overviewMovesTheLivePageAndReturnsToTheSameWebView() {
        val url = TestPages.BASE + "p9710.html"
        frame("00-start")
        visit(url)
        val view = M0TestSupport.runOnMainSyncReturn { requireNotNull(host.getViewInstance(tabId)?.webView) }
        // Distinct bands give the frame samples visible edges without loading any remote assets.
        M0TestSupport.evalJsBlocking(host, tabId, """
            document.body.style='margin:0;background:#f8f5eb;color:#123947;font-family:sans-serif';
            document.body.innerHTML='<div style="background:#16495a;color:#fff;padding:7vw;font-size:4vw">'+
              'FIELD NOTES &nbsp; / &nbsp; 07<h1 style="font-size:11vw;margin:20vw 0 0">Coastline</h1></div>'+
              '<div style="height:38vw;background:linear-gradient(150deg,#bedfd1 36%,#65afa4 36% 63%,#297482 63%)"></div>'+
              '<div style="padding:7vw;font-size:5vw">A morning by the sea</div>';
        """.trimIndent())
        // JS completion precedes Chromium's visual commit. Do not sample the previous document.
        val drawn = CountDownLatch(1)
        M0TestSupport.runOnMainSync {
            view.postVisualStateCallback(1L, object : WebView.VisualStateCallback() {
                override fun onComplete(requestId: Long) { drawn.countDown() }
            })
        }
        assertTrue(drawn.await(10, TimeUnit.SECONDS))
        frame("01-page")
        rule.mainClock.autoAdvance = false
        try {
            rule.onNodeWithTag("tabs_button").performSemanticsAction(SemanticsActions.OnClick)
            rule.mainClock.advanceTimeBy(64)
            frame("01b-lift")
            rule.mainClock.advanceTimeBy(48)
            rule.waitForIdle()
            rule.onNodeWithTag("tab_overview").assertExists()
            if (ValueAnimator.areAnimatorsEnabled()) assertTrue(M0TestSupport.runOnMainSyncReturn { view.isShown })
            frame("02-shrink")
            rule.mainClock.advanceTimeBy(32)
            frame("02b-shrink")
            rule.mainClock.advanceTimeBy(48)
            frame("03-handoff")
            rule.mainClock.advanceTimeBy(48)
            frame("03b-handoff")
        } finally { rule.mainClock.autoAdvance = true }
        rule.waitForIdle()
        assertFalse(M0TestSupport.runOnMainSyncReturn { view.isShown })
        rule.onNodeWithTag("preview_$tabId", useUnmergedTree = true).assertIsDisplayed()
        rule.onNodeWithTag("address_bar").assertDoesNotExist()
        frame("04-grid")
        rule.mainClock.autoAdvance = false
        try {
            rule.onNodeWithTag("tab_card_$tabId").performSemanticsAction(SemanticsActions.OnClick)
            rule.mainClock.advanceTimeBy(64)
            frame("04b-open")
            rule.mainClock.advanceTimeBy(48)
            frame("05-expand")
            rule.mainClock.advanceTimeBy(64)
            frame("05b-expand")
        } finally { rule.mainClock.autoAdvance = true }
        awaitPage(url)
        rule.onNodeWithTag("tab_overview").assertDoesNotExist()
        assertTrue(M0TestSupport.runOnMainSyncReturn { host.getViewInstance(tabId)?.webView === view })
        frame("06-return")
        click("address_bar")
        rule.awaitAddressControl("address_go")
        frame("07-edit")
        click("cancel_edit")
        M0TestSupport.evalJsBlocking(host, tabId, "document.body.style.height='6000px'; window.scrollTo(0, 300)")
        rule.waitUntil(10_000L) { rule.onAllNodesWithTag("tabs_button").fetchSemanticsNodes().isEmpty() }
        frame("08-compact")
        click("address_bar")
        rule.onNodeWithTag("tabs_button").assertIsDisplayed()
        rule.onNodeWithTag("address_go").assertDoesNotExist()
    }

    @Test
    fun shortDragReboundsAndCloseButtonRemovesOnlyItsOwnCard() {
        click("tabs_button")
        click("overview_add")
        val other = requireNotNull(host.currentSnapshot().selectedTabId)
        click("tabs_button")
        val before = host.currentSnapshot().tabs.map { it.tabId }
        val card = rule.onNodeWithTag("tab_card_$other")
        card.performTouchInput {
            swipe(center, center - Offset(width * .24f, 0f), durationMillis = 420L)
        }
        rule.waitForIdle()
        card.assertIsDisplayed()
        assertEquals(before, host.currentSnapshot().tabs.map { it.tabId })
        click("close_tab_$other")
        assertEquals(before - other, host.currentSnapshot().tabs.map { it.tabId })
        click("tabs_done")
        assertEquals(tabId, host.currentSnapshot().selectedTabId)
    }

    @Test
    fun closingDuringRotationAndReversingOverviewPreserveTheSurvivor() {
        val url = TestPages.BASE + "p9712.html"
        visit(url)
        click("tabs_button")
        click("overview_add")
        val other = requireNotNull(host.currentSnapshot().selectedTabId)
        click("tabs_button")
        val survivors = host.currentSnapshot().tabs.map { it.tabId } - other
        rule.mainClock.autoAdvance = false
        try {
            rule.onNodeWithTag("close_tab_$other").performSemanticsAction(SemanticsActions.OnClick)
            rule.mainClock.advanceTimeBy(48)
            if (ValueAnimator.areAnimatorsEnabled()) assertTrue(host.currentSnapshot().tabs.any { it.tabId == other })
            rule.activityRule.scenario.recreate()
        } finally { rule.mainClock.autoAdvance = true }
        M0TestSupport.waitUntil("new host attached after closing a card") {
            rule.activity.isRealBridgeReadyForTest() && host.currentSnapshot().selectedTabId == tabId
        }
        assertEquals(survivors, host.currentSnapshot().tabs.map { it.tabId })
        click("tabs_done")
        awaitPage(url)
        rule.mainClock.autoAdvance = false
        try {
            rule.onNodeWithTag("tabs_button").performSemanticsAction(SemanticsActions.OnClick)
            rule.mainClock.advanceTimeBy(96)
            rule.waitForIdle()
            M0TestSupport.runOnMainSync { rule.activity.onBackPressedDispatcher.onBackPressed() }
        } finally { rule.mainClock.autoAdvance = true }
        rule.waitForIdle()
        rule.onNodeWithTag("tab_overview").assertDoesNotExist()
        rule.onNodeWithTag("tabs_button").assertIsDisplayed()
        awaitPage(url)
    }

    @Test
    fun cancellingEditRestoresTheFullUrlAndKeepsOneFocusedEditor() {
        val url = TestPages.BASE + "p9711.html?draft=first"
        visit(url)
        click("address_bar")
        rule.onNodeWithTag("address_bar").assertIsFocused().assertTextEquals(url).performTextClearance()
        rule.onNodeWithTag("address_bar").performTextInput("未提交的内容")
        click("cancel_edit")
        rule.onNodeWithTag("address_go").assertDoesNotExist()
        rule.onNodeWithTag("tabs_button").assertIsDisplayed()
        click("address_bar")
        rule.onAllNodesWithTag("address_bar", useUnmergedTree = true).assertCountEquals(1)
        rule.onNodeWithTag("address_bar").assertIsFocused().assertTextEquals(url)
        click("cancel_edit")
        frame("09-cancel")
        rule.onNodeWithTag("cancel_edit").assertDoesNotExist()
        rule.onNodeWithTag("address_go").assertDoesNotExist()
        rule.onNodeWithTag("tabs_button").assertIsDisplayed()
        awaitPage(url)
    }

    @Test
    fun settingsAndLibraryDismissBackToAnInteractivePage() {
        click("page_menu")
        click("menu_edit_start")
        rule.onNodeWithText("完成").performClick()
        rule.waitForIdle()
        click("library")
        rule.onNodeWithText("历史记录").performClick().assertIsSelected()
        rule.onNodeWithText("书签").performClick().assertIsSelected()
        rule.onNodeWithText("完成").performClick()
        rule.waitForIdle()
        rule.onNodeWithTag("library_sheet").assertDoesNotExist()
        click("tabs_button")
        rule.onNodeWithTag("tab_overview").assertIsDisplayed()
        click("tabs_done")
        rule.onNodeWithTag("address_bar").assertIsDisplayed()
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
        rule.onNodeWithText("普通 (", substring = true).performClick()
        rule.waitForIdle()
        assertFalse(secure())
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
