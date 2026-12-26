package dev.m0browser.test

import android.animation.ValueAnimator
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.drawable.AdaptiveIconDrawable
import android.os.Handler
import android.os.Looper
import android.util.TypedValue
import android.view.PixelCopy
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import android.webkit.WebView
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.click as tap
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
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
        rule.onNodeWithTag(tag).performScrollTo()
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

    private val captureMotion get() = InstrumentationRegistry.getArguments().getString("captureMotion") == "true"
    private val reports get() = File(M0TestSupport.context().getExternalFilesDir(null), "m0-reports").apply { mkdirs() }

    // Only enabled on a fresh GitHub emulator. Capture this app window, never the display or a private tab.
    private fun frame(name: String, inspect: (Bitmap) -> Unit = {}) {
        if (!captureMotion) return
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
            File(reports, "motion-$name.png").outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
            inspect(bitmap)
        } finally {
            bitmap.recycle()
        }
    }

    // PixelCopy reads one settled window frame at a time. These are animation samples, not FPS.
    private fun sampleFlight(direction: String, frames: IntRange) {
        if (!captureMotion || !ValueAnimator.areAnimatorsEnabled()) {
            rule.mainClock.advanceTimeBy(frames.count() * 16L)
            return
        }
        for (index in frames) {
            rule.mainClock.advanceTimeByFrame()
            frame(direction + "-" + (index * 16).toString().padStart(3, '0'))
        }
    }

    @Test
    fun launchResourcesMatchTheDayAndNightBrowser() {
        val app = M0TestSupport.context()
        val icon = app.applicationInfo.loadIcon(app.packageManager)
        assertTrue("launcher must resolve the packaged adaptive icon", icon is AdaptiveIconDrawable)
        fun color(mode: Int): Int {
            val config = Configuration(app.resources.configuration)
            config.uiMode = (config.uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or mode
            val theme = app.createConfigurationContext(config).resources.newTheme()
            theme.applyStyle(app.applicationInfo.theme, true)
            val background = TypedValue()
            assertTrue(theme.resolveAttribute(android.R.attr.windowBackground, background, true))
            return background.data
        }
        assertEquals(0xFFF2F2F7.toInt(), color(Configuration.UI_MODE_NIGHT_NO))
        assertEquals(0xFF1A1A1C.toInt(), color(Configuration.UI_MODE_NIGHT_YES))
        if (captureMotion) {
            val image = Bitmap.createBitmap(288, 288, Bitmap.Config.ARGB_8888)
            try {
                icon.setBounds(0, 0, image.width, image.height)
                icon.draw(Canvas(image))
                File(reports, "launcher-icon.png").outputStream().use { check(image.compress(Bitmap.CompressFormat.PNG, 100, it)) }
            } finally { image.recycle() }
        }
    }

    @Test
    fun startSectionsNavigateInPlaceAndRestoreScrollAndFocus() {
        val sections = listOf("start_home", "library", "reading", "history")
        // Compare actual window positions across Activity recreation. A new Compose
        // root may have a different origin on devices with a display cutout.
        fun bounds(tag: String) = rule.onNodeWithTag(tag, useUnmergedTree = true).fetchSemanticsNode().boundsInWindow
        fun firstFavoriteY() = rule.onAllNodesWithTag("favorite_tile").fetchSemanticsNodes().first().positionInWindow.y
        fun geometry(): String {
            val root = rule.onRoot().fetchSemanticsNode()
            val top = bounds("start_sections")
            val bottom = bounds("address_capsule")
            return rule.runOnIdle {
                val decor = rule.activity.window.decorView
                val origin = IntArray(2)
                decor.findViewById<View>(android.R.id.content).getLocationInWindow(origin)
                "window=${decor.width}x${decor.height} content=${origin.contentToString()} " +
                    "root=${root.boundsInWindow} sections=$top address=$bottom"
            }
        }
        rule.awaitAddressControl("tabs_button")
        val bar = bounds("address_capsule")
        val top = bounds("start_sections")
        val initial = geometry()
        fun selected(tag: String) {
            rule.waitForIdle()
            sections.forEach {
                val action = rule.onNodeWithTag(it).assertIsDisplayed()
                if (it == tag) action.assertIsSelected() else action.assertIsNotSelected()
            }
            rule.onNodeWithTag(if (tag == "start_home") "start_content" else "content_" + tag).assertIsDisplayed()
            rule.onNodeWithTag("library_sheet").assertDoesNotExist()
            rule.onNodeWithText("完成").assertDoesNotExist()
            val actualBar = bounds("address_capsule")
            val actualTop = bounds("start_sections")
            if (bar != actualBar || top != actualTop) throw AssertionError("$tag before $initial after ${geometry()}")
            assertEquals(tabId, host.currentSnapshot().selectedTabId)
        }
        selected("start_home")
        val before = firstFavoriteY()
        val density = rule.activity.resources.displayMetrics.density
        rule.onNodeWithTag("start_content").performSemanticsAction(SemanticsActions.ScrollBy) { it(0f, 92f * density) }
        rule.waitForIdle()
        val scrolled = firstFavoriteY()
        assertTrue(scrolled < before)
        frame("36-section-000")
        rule.mainClock.autoAdvance = false
        try {
            rule.onNodeWithTag("library").performSemanticsAction(SemanticsActions.OnClick)
            sampleFlight("36-section", 1..18)
        } finally { rule.mainClock.autoAdvance = true }
        selected("library")
        click("add_bookmark")
        rule.onNodeWithTag("favorite_url").assertIsDisplayed()
        rule.onNodeWithText("取消").performClick()
        selected("library")
        click("reading")
        selected("reading")
        click("address_bar")
        rule.onNodeWithTag("address_bar").assertIsFocused()
        click("cancel_edit")
        rule.awaitAddressControl("tabs_button")
        selected("reading")
        click("history")
        selected("history")
        click("clear_data")
        rule.onNodeWithText("确认清除").assertIsDisplayed()
        rule.onNodeWithText("取消").performClick()
        selected("history")
        click("back")
        selected("start_home")
        assertEquals(scrolled, firstFavoriteY(), 1f)
        // Reverse twice before the first slide has landed, then recreate the activity.
        rule.mainClock.autoAdvance = false
        try {
            for (tag in listOf("history", "library", "reading")) {
                rule.onNodeWithTag(tag).performSemanticsAction(SemanticsActions.OnClick)
                rule.mainClock.advanceTimeBy(64)
                rule.onNodeWithTag(tag).assertIsSelected()
                assertEquals(top, bounds("start_sections"))
                rule.onNodeWithTag("library_sheet").assertDoesNotExist()
                if (ValueAnimator.areAnimatorsEnabled()) frame("37-interrupt-" + tag)
            }
        } finally { rule.mainClock.autoAdvance = true }
        selected("reading")
        rule.activityRule.scenario.recreate()
        M0TestSupport.waitUntil("start section reattached") {
            rule.activity.isRealBridgeReadyForTest() && host.currentSnapshot().selectedTabId == tabId
        }
        rule.awaitAddressControl("tabs_button")
        if (captureMotion) {
            frame("47-section-restored")
            File(reports, "section-window.txt").writeText("before $initial\nafter ${geometry()}\n")
        }
        selected("reading")
        M0TestSupport.runOnMainSync { rule.activity.onBackPressedDispatcher.onBackPressed() }
        selected("start_home")
        click("start_home")
        selected("start_home")
        rule.onNodeWithTag("new_normal_button").assertDoesNotExist()
        click("history")
        pageAction("new_normal_button")
        rule.onNodeWithTag("start_home").assertIsSelected()
        click("tabs_button")
        rule.onNodeWithTag("start_preview_" + tabId, useUnmergedTree = true).assertIsDisplayed()
        rule.onNodeWithTag("tab_card_" + tabId).assertTextContains("历史记录")
        frame("41-section-grid")
        click("tab_card_" + tabId)
        selected("history")
        click("back")
        selected("start_home")
        assertEquals(scrolled, firstFavoriteY(), 1f)
    }

    private fun touchPair(midpoint: Offset, halfSpan: Float, start: Boolean = false, duration: Long = 60L) {
        val delta = Offset(halfSpan, 0f)
        rule.onRoot().performTouchInput {
            if (start) {
                down(0, midpoint - delta)
                down(1, midpoint + delta)
            } else {
                updatePointerTo(0, midpoint - delta)
                updatePointerTo(1, midpoint + delta)
                move(duration)
            }
        }
    }

    private fun releasePair(cancelled: Boolean = false) {
        rule.onRoot().performTouchInput {
            if (cancelled) cancel() else {
                up(1)
                up(0)
            }
        }
        rule.waitForIdle()
    }

    @Test
    fun pinchAndSpreadDriveTheLiveWebViewAndCancelWithoutNavigation() {
        val url = TestPages.BASE + "p9721.html"
        visit(url)
        val view = M0TestSupport.runOnMainSyncReturn { requireNotNull(host.getViewInstance(tabId)?.webView) }
        M0TestSupport.evalJsBlocking(host, tabId, """
            document.body.style='margin:0;background:#ebf2ef;color:#113337;font-family:sans-serif';
            document.body.innerHTML='<div style="background:#16495a;color:#fff;padding:7vw;font-size:4vw">'+
              'FIELD NOTES &nbsp; / &nbsp; 08<h1 style="font-size:11vw;margin:20vw 0 0">Tide pools</h1></div>'+
              '<div style="height:44vw;background:linear-gradient(23deg,#28686c 32%,#74aca7 32% 51%,#c9d9bb 51%)"></div>';
        """.trimIndent())
        awaitDraw(view)
        val window = rule.onRoot().fetchSemanticsNode().boundsInRoot
        val middle = window.center
        val step = window.width / 100f
        val ids = host.currentSnapshot().tabs.map { it.tabId }
        val sequence = host.currentSnapshot().tabs.single { it.isSelected }.navSeq
        frame("38-pinch-00")
        touchPair(middle, 36 * step, start = true)
        touchPair(middle, 31 * step, duration = 230)
        releasePair()
        rule.onNodeWithTag("tab_overview").assertDoesNotExist()
        touchPair(middle, 36 * step, start = true)
        touchPair(middle, 19 * step)
        rule.onNodeWithTag("tab_overview").assertExists()
        releasePair(cancelled = true)
        rule.onNodeWithTag("tab_overview").assertDoesNotExist()
        // Back in the same frame as the first drag must not leave the Activity.
        rule.mainClock.autoAdvance = false
        try {
            touchPair(middle, 36 * step, start = true)
            touchPair(middle, 18 * step)
            M0TestSupport.runOnMainSync {
                val back = rule.activity.onBackPressedDispatcher
                assertTrue(back.hasEnabledCallbacks())
                back.onBackPressed()
            }
        } finally { rule.mainClock.autoAdvance = true }
        releasePair()
        rule.onNodeWithTag("tab_overview").assertDoesNotExist()
        awaitPage(url)
        touchPair(middle, 36 * step, start = true)
        touchPair(middle, 15 * step)
        rule.onRoot().performTouchInput {
            down(2, middle + Offset(0f, 8 * step))
            up(2)
        }
        releasePair()
        rule.onNodeWithTag("tab_overview").assertDoesNotExist()
        touchPair(middle, 36 * step, start = true)
        try {
            for (i in 1..10) {
                touchPair(middle, (36 - 2 * i) * step, duration = 24)
                if (i == 6) {
                    rule.onNodeWithTag("tab_overview").assertExists()
                    rule.onNodeWithTag("close_tab_" + tabId).assertDoesNotExist()
                    assertTrue(M0TestSupport.runOnMainSyncReturn { view.isShown })
                }
                frame("38-pinch-" + i.toString().padStart(2, '0'))
            }
        } finally { releasePair() }
        rule.onNodeWithTag("tab_overview").assertIsDisplayed()
        val tile = rule.onNodeWithTag("preview_" + tabId, useUnmergedTree = true).assertIsDisplayed()
            .fetchSemanticsNode().boundsInRoot
        frame("38-pinch-11")
        val point = tile.center
        val unit = tile.width * .01f
        touchPair(point, 16 * unit, start = true)
        touchPair(point, 42 * unit)
        touchPair(point, 18 * unit, duration = 145)
        releasePair()
        rule.onNodeWithTag("tab_overview").assertIsDisplayed()
        touchPair(point, 16 * unit, start = true)
        try {
            for (i in 1..10) {
                touchPair(point, (16 + 2 * i) * unit, duration = 24)
                if (i == 6) assertTrue(M0TestSupport.runOnMainSyncReturn { view.isShown })
                frame("39-spread-" + i.toString().padStart(2, '0'))
            }
        } finally { releasePair() }
        awaitPage(url)
        rule.onNodeWithTag("tab_overview").assertDoesNotExist()
        frame("39-spread-11")
        assertEquals(sequence, host.currentSnapshot().tabs.single { it.isSelected }.navSeq)
        assertEquals(ids, host.currentSnapshot().tabs.map { it.tabId })
        assertTrue(M0TestSupport.runOnMainSyncReturn { host.getViewInstance(tabId)?.webView === view })
    }

    @Test
    fun spreadSelectsOnlyTheTouchedCardAfterRelease() {
        val url = TestPages.BASE + "p9722.html"
        visit(url)
        val view = M0TestSupport.runOnMainSyncReturn { requireNotNull(host.getViewInstance(tabId)?.webView) }
        M0TestSupport.evalJsBlocking(host, tabId, """
            document.body.style='margin:0;background:#f0ede2';
            document.body.innerHTML='<div style="background:#16495a;color:#fff;padding:6vw;font:8vw sans-serif;height:38vw">'+
              'Harbour &nbsp; / &nbsp; 09</div><div style="height:33vw;background:#d0945a"></div>';
        """.trimIndent())
        awaitDraw(view)
        click("tabs_button")
        click("overview_add")
        val other = requireNotNull(host.currentSnapshot().selectedTabId)
        val ids = host.currentSnapshot().tabs.map { it.tabId }
        val window = rule.onRoot().fetchSemanticsNode().boundsInRoot
        touchPair(window.center, window.width * .35f, start = true)
        touchPair(window.center, window.width * .12f, duration = 160)
        releasePair()
        rule.onNodeWithTag("tab_overview").assertIsDisplayed()
        val target = rule.onNodeWithTag("tab_card_" + tabId).assertIsDisplayed()
            .fetchSemanticsNode().boundsInRoot
        val point = target.center + Offset(0f, target.height * .10f)
        val radius = target.width * .15f
        frame("40-other-00")
        touchPair(point, radius, start = true)
        touchPair(point, radius * 1.24f)
        rule.onNodeWithTag("expanding_" + tabId, useUnmergedTree = true).assertIsDisplayed()
        frame("40-other-01")
        touchPair(point, radius * 2.6f)
        assertEquals(other, host.currentSnapshot().selectedTabId)
        frame("40-other-02")
        releasePair(cancelled = true)
        rule.onNodeWithTag("tab_card_" + tabId).assertIsDisplayed()
        assertEquals(other, host.currentSnapshot().selectedTabId)
        touchPair(point, radius, start = true)
        touchPair(point, radius * 2.6f)
        rule.onNodeWithTag("expanding_" + tabId, useUnmergedTree = true).assertIsDisplayed()
        M0TestSupport.runOnMainSync { rule.activity.onBackPressedDispatcher.onBackPressed() }
        releasePair()
        rule.onNodeWithTag("tab_card_" + tabId).assertIsDisplayed()
        assertEquals(other, host.currentSnapshot().selectedTabId)
        touchPair(point, radius, start = true)
        touchPair(point, radius * 2.3f)
        touchPair(point, radius * 1.05f)
        touchPair(point, radius * 2.6f)
        assertEquals(other, host.currentSnapshot().selectedTabId)
        releasePair()
        awaitPage(url)
        frame("40-other-03")
        assertEquals(ids, host.currentSnapshot().tabs.map { it.tabId })
    }

    @Suppress("DEPRECATION")
    @Test
    fun zoomedPageKeepsItsOwnTwoFingerGesture() {
        visit(TestPages.BASE + "p9723.html")
        val view = M0TestSupport.runOnMainSyncReturn { requireNotNull(host.getViewInstance(tabId)?.webView) }
        val initialScale = M0TestSupport.runOnMainSyncReturn { view.scale }
        M0TestSupport.runOnMainSync { view.zoomBy(1.6f) }
        rule.waitUntil(5_000L) { M0TestSupport.runOnMainSyncReturn { view.canZoomOut() && view.scale > initialScale * 1.4f } }
        val window = rule.onRoot().fetchSemanticsNode().boundsInRoot
        touchPair(window.center, window.width * .35f, start = true)
        for (step in 1..10) touchPair(window.center, window.width * (.35f - .026f * step), duration = 24L)
        releasePair()
        rule.waitUntil(5_000L) { M0TestSupport.runOnMainSyncReturn { view.scale < initialScale * 1.2f } }
        rule.onNodeWithTag("tab_overview").assertDoesNotExist()
        assertTrue(M0TestSupport.runOnMainSyncReturn { view.isShown })
    }

    private fun awaitDraw(view: WebView) = M0TestSupport.awaitDraw(view)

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
        awaitDraw(view)
        frame("01-page")
        rule.mainClock.autoAdvance = false
        try {
            rule.onNodeWithTag("tabs_button").performSemanticsAction(SemanticsActions.OnClick)
            sampleFlight("02-enter", 1..7)
            rule.waitForIdle()
            rule.onNodeWithTag("tab_overview").assertExists()
            if (ValueAnimator.areAnimatorsEnabled()) assertTrue(M0TestSupport.runOnMainSyncReturn { view.isShown })
            sampleFlight("02-enter", 8..21)
        } finally { rule.mainClock.autoAdvance = true }
        rule.waitForIdle()
        assertFalse(M0TestSupport.runOnMainSyncReturn { view.isShown })
        rule.onNodeWithTag("preview_$tabId", useUnmergedTree = true).assertIsDisplayed()
        rule.onNodeWithTag("address_bar").assertDoesNotExist()
        frame("04-grid")
        rule.mainClock.autoAdvance = false
        try {
            rule.onNodeWithTag("tab_card_$tabId").performSemanticsAction(SemanticsActions.OnClick)
            sampleFlight("05-return", 1..20)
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
        val touch = rule.onNodeWithTag("address_bar").fetchSemanticsNode().boundsInRoot
        val capsule = rule.onNodeWithTag("address_capsule", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        val density = rule.activity.resources.displayMetrics.density
        assertTrue("compact control must retain a 48dp target: $touch", touch.height >= 48f * density - 1f)
        assertTrue("compact pill should be smaller than touch area: $capsule", capsule.height < touch.height)
        frame("08-compact")
        click("address_bar")
        rule.onNodeWithTag("tabs_button").assertIsDisplayed()
        rule.onNodeWithTag("address_go").assertDoesNotExist()
    }

    @Test
    fun partiallyVisibleCardUnfoldsWithoutCoveringTheHeader() {
        val url = TestPages.BASE + "p9714.html"
        M0TestSupport.runOnMainSync {
            repeat(8) { host.openTab(0, selectNew = false) }
            host.submitAddressInput(tabId, url, "duckduckgo")
        }
        awaitPage(url)
        val view = M0TestSupport.runOnMainSyncReturn { requireNotNull(host.getViewInstance(tabId)?.webView) }
        M0TestSupport.evalJsBlocking(host, tabId, "document.body.style.background='#087862'")
        awaitDraw(view)
        click("tabs_button")
        val grid = rule.onNodeWithTag("tab_grid")
        val card = rule.onNodeWithTag("tab_card_$tabId")
        // A lazy grid can recycle semantics nodes as it scrolls. Re-query until the card is
        // placed, then read its coordinates on the layout owner thread.
        fun bounds(tag: String): androidx.compose.ui.geometry.Rect {
            var result: androidx.compose.ui.geometry.Rect? = null
            rule.waitUntil(5_000L) {
                val node = rule.onAllNodesWithTag(tag).fetchSemanticsNodes().singleOrNull()
                result = if (node != null) rule.runOnIdle { node.boundsInRoot.takeUnless { it.isEmpty } } else null
                result != null
            }
            return requireNotNull(result)
        }
        val top = bounds("tab_grid").top
        val full = bounds("tab_card_$tabId")
        grid.performSemanticsAction(SemanticsActions.ScrollBy) { it(0f, full.center.y - top) }
        rule.waitForIdle()
        val slice = bounds("tab_card_$tabId")
        assertTrue("expected half a card: $full -> $slice", slice.height / full.height in 0.4f..0.6f)
        frame("10-partial-grid")
        rule.mainClock.autoAdvance = false
        try {
            card.performSemanticsAction(SemanticsActions.OnClick)
            rule.mainClock.advanceTimeBy(64)
            if (ValueAnimator.areAnimatorsEnabled()) frame("11-partial-open") { bitmap ->
                val x = slice.center.x.toInt()
                fun pageAt(y: Float): Boolean {
                    val rgb = bitmap.getPixel(x, y.toInt())
                    return Color.red(rgb) in 5..11 && Color.green(rgb) in 117..123 && Color.blue(rgb) in 95..101
                }
                assertTrue("page missing within the card", pageAt(slice.center.y))
                assertFalse("page over the header", pageAt(top - full.height * .12f))
            }
        } finally { rule.mainClock.autoAdvance = true }
        awaitPage(url)
        assertTrue(M0TestSupport.runOnMainSyncReturn { host.getViewInstance(tabId)?.webView === view })
    }

    @Test
    fun landscapeShowsTheSelectedCardWhileThePageDissolves() {
        fun rotate(request: Int, orientation: Int) {
            rule.activityRule.scenario.onActivity { it.requestedOrientation = request }
            M0TestSupport.waitUntil("rotated host and bounds", 20_000L) {
                M0TestSupport.runOnMainSyncReturn {
                    val activity = rule.activity
                    val decor = activity.window.decorView
                    activity.resources.configuration.orientation == orientation &&
                        decor.height > 0 && (decor.width > decor.height) == (orientation == Configuration.ORIENTATION_LANDSCAPE) &&
                        activity.isRealBridgeReadyForTest() && host.currentSnapshot().selectedTabId == tabId
                }
            }
            rule.waitForIdle()
        }
        val url = TestPages.BASE + "p9715.html"
        try {
            rotate(ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE, Configuration.ORIENTATION_LANDSCAPE)
            M0TestSupport.runOnMainSync { host.submitAddressInput(tabId, url, "duckduckgo") }
            awaitPage(url)
            val view = M0TestSupport.runOnMainSyncReturn { requireNotNull(host.getViewInstance(tabId)?.webView) }
            M0TestSupport.evalJsBlocking(host, tabId, """
                document.body.style='margin:0;background:#087862;color:white;font:5vw sans-serif';
                document.body.innerHTML='<div style="padding:3vw">Coastline</div>';
            """.trimIndent())
            awaitDraw(view)
            frame("18-wide-web")
            val pageRatio = M0TestSupport.runOnMainSyncReturn { view.width.toFloat() / view.height }
            rule.mainClock.autoAdvance = false
            try {
                rule.onNodeWithTag("tabs_button").performSemanticsAction(SemanticsActions.OnClick)
                rule.mainClock.advanceTimeBy(208)
                if (ValueAnimator.areAnimatorsEnabled()) {
                    val preview = rule.onNodeWithTag("preview_$tabId", useUnmergedTree = true)
                        .fetchSemanticsNode().boundsInRoot
                    assertTrue("test needs a wider page than its preview", pageRatio > preview.width / preview.height)
                    frame("19-wide-enter") { bitmap ->
                        val green = (1..5).count { i ->
                            val x = preview.left + preview.width * i / 6f
                            val y = preview.top + preview.height * .73f
                            val rgb = bitmap.getPixel(x.toInt(), y.toInt())
                            Color.green(rgb) - Color.red(rgb) > 50 && Color.blue(rgb) - Color.red(rgb) > 40
                        }
                        assertTrue("selected preview is missing during dissolve", green >= 3)
                    }
                }
            } finally { rule.mainClock.autoAdvance = true }
            rule.waitForIdle()
            rule.onNodeWithTag("tab_card_$tabId").assertIsDisplayed()
            frame("20-wide-grid")
            click("tab_card_$tabId")
            awaitPage(url)
        } finally {
            rotate(ActivityInfo.SCREEN_ORIENTATION_PORTRAIT, Configuration.ORIENTATION_PORTRAIT)
        }
        awaitPage(url)
    }

    @Test
    fun openingOverviewInterruptsNewTabAndSwitchingGroupsBlocksHiddenCards() {
        rule.mainClock.autoAdvance = false
        try {
            rule.onNodeWithTag("tabs_button").performSemanticsAction(SemanticsActions.OnLongClick)
            rule.mainClock.advanceTimeBy(64)
            assertNotEquals(tabId, host.currentSnapshot().selectedTabId)
            rule.onNodeWithTag("tabs_button").performSemanticsAction(SemanticsActions.OnClick)
            rule.mainClock.advanceTimeBy(112)
            if (ValueAnimator.areAnimatorsEnabled()) frame("12-new-overview")
        } finally { rule.mainClock.autoAdvance = true }
        rule.waitForIdle()
        val current = requireNotNull(host.currentSnapshot().selectedTabId)
        rule.onNodeWithTag("start_preview_$current", useUnmergedTree = true).assertIsDisplayed()
        rule.onNodeWithTag("customize_start").assertDoesNotExist()
        val centerBeforeSwitch = rule.onNodeWithTag("tab_card_$current").assertIsDisplayed()
            .fetchSemanticsNode().boundsInRoot.center
        rule.onNodeWithText("无痕").performClick()
        rule.waitForIdle()
        rule.mainClock.autoAdvance = false
        try {
            rule.onNodeWithText("普通 (", substring = true).performSemanticsAction(SemanticsActions.OnClick)
            rule.mainClock.advanceTimeBy(64)
            if (ValueAnimator.areAnimatorsEnabled()) {
                rule.onNodeWithTag("tab_card_$current").assertDoesNotExist()
                rule.onRoot().performTouchInput { tap(centerBeforeSwitch) }
            }
        } finally { rule.mainClock.autoAdvance = true }
        rule.waitForIdle()
        rule.onNodeWithTag("tab_overview").assertIsDisplayed()
        click("tab_card_$current")
        assertEquals(current, host.currentSnapshot().selectedTabId)
        rule.onNodeWithTag("start_page").assertIsDisplayed()
    }

    @Test
    fun shortDragReboundsAndCloseButtonRemovesOnlyItsOwnCard() {
        click("tabs_button")
        click("overview_add")
        val other = requireNotNull(host.currentSnapshot().selectedTabId)
        click("tabs_button")
        val before = host.currentSnapshot().tabs.map { it.tabId }
        val card = rule.onNodeWithTag("tab_card_$other")
        rule.mainClock.autoAdvance = false
        try {
            card.performTouchInput {
                swipe(center, center - Offset(width * .24f, 0f), durationMillis = 420L)
            }
            if (ValueAnimator.areAnimatorsEnabled()) {
                rule.mainClock.advanceTimeByFrame()
                frame("13-swipe-release")
                rule.mainClock.advanceTimeBy(80)
                frame("14-swipe-rebound")
            }
        } finally { rule.mainClock.autoAdvance = true }
        rule.waitForIdle()
        card.assertIsDisplayed()
        assertEquals(before, host.currentSnapshot().tabs.map { it.tabId })
        frame("15-swipe-rest")
        rule.mainClock.autoAdvance = false
        try {
            rule.onNodeWithTag("close_tab_$other").performSemanticsAction(SemanticsActions.OnClick)
            rule.mainClock.advanceTimeBy(64)
            if (ValueAnimator.areAnimatorsEnabled()) frame("16-card-close")
        } finally { rule.mainClock.autoAdvance = true }
        rule.waitForIdle()
        assertEquals(before - other, host.currentSnapshot().tabs.map { it.tabId })
        frame("17-card-gone")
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
    fun addressAcceptsTypingDuringTheOpeningTransition() {
        val input = "北岸 Safari 27"
        val address = rule.onNodeWithTag("address_bar")
        rule.mainClock.autoAdvance = false
        try {
            address.performSemanticsAction(SemanticsActions.OnClick)
            rule.mainClock.advanceTimeBy(64)
            // Text injection can focus a field itself, so check focus before sending the first key.
            address.assertIsFocused()
            address.performTextInput(input)
            rule.mainClock.advanceTimeBy(32)
            address.assertIsFocused().assertTextEquals(input)
        } finally { rule.mainClock.autoAdvance = true }
        rule.waitForIdle()
        address.assertIsFocused().assertTextEquals(input)
        rule.onNodeWithTag("address_clear").assertIsEnabled()
        rule.onNodeWithTag("address_go").assertIsEnabled()
        rule.onNodeWithTag("start_search_hint", useUnmergedTree = true).assertDoesNotExist()
        rule.awaitAddressControl("address_clear")
        click("address_clear")
        address.assertIsFocused()
        rule.onNodeWithTag("start_search_hint", useUnmergedTree = true).assertIsDisplayed()
        click("cancel_edit")
        rule.onNodeWithTag("voice_search").assertIsDisplayed()
        rule.onNodeWithTag("address_go").assertDoesNotExist()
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
        rule.onNodeWithTag("library").assertIsSelected()
        click("history")
        rule.onNodeWithTag("history").assertIsSelected()
        click("start_home")
        rule.onNodeWithTag("library_sheet").assertDoesNotExist()
        // A panel opened through the page menu must release the dialog and its input focus too.
        pageAction("menu_library")
        rule.onNodeWithTag("library_sheet").assertIsDisplayed()
        rule.onNodeWithText("历史记录").performClick().assertIsSelected()
        rule.onNodeWithText("书签").performClick().assertIsSelected()
        rule.onNodeWithText("完成").performClick()
        rule.waitForIdle()
        rule.onNodeWithTag("library_sheet").assertDoesNotExist()
        pageAction("menu_downloads")
        rule.onNodeWithTag("downloads_panel").assertIsDisplayed()
        click("download_done")
        rule.onNodeWithTag("downloads_panel").assertDoesNotExist()
        rule.onNodeWithTag("new_normal_button").assertDoesNotExist()
        click("tabs_button")
        rule.onNodeWithTag("tab_overview").assertIsDisplayed()
        click("tabs_done")
        rule.onNodeWithTag("address_bar").assertIsDisplayed()
    }

    @Test
    fun dismissingLibraryWithASwipeDoesNotReopenItOnRotation() {
        pageAction("menu_library")
        rule.onNodeWithTag("library_sheet").assertIsDisplayed()
        rule.mainClock.autoAdvance = false
        try {
            rule.onNodeWithTag("library_sheet").performTouchInput {
                swipe(Offset(center.x, height * .025f), Offset(center.x, height * .78f), durationMillis = 260L)
            }
            rule.mainClock.advanceTimeBy(48)
            rule.activityRule.scenario.recreate()
        } finally { rule.mainClock.autoAdvance = true }
        M0TestSupport.waitUntil("real host after library swipe") {
            rule.activity.isRealBridgeReadyForTest() && host.currentSnapshot().selectedTabId == tabId
        }
        rule.waitForIdle()
        rule.onNodeWithTag("library_sheet").assertDoesNotExist()
        click("tabs_button")
        rule.onNodeWithTag("tab_overview").assertIsDisplayed()
        click("tabs_done")
    }

    @Test
    fun confirmedPanelActionsSurviveRecreationDuringDismissal() {
        fun tapAndRotate(tag: String) {
            if (tag == "new_normal_button") rule.onNodeWithTag(tag).performScrollTo()
            rule.onNodeWithTag(tag).assertIsDisplayed()
            rule.mainClock.autoAdvance = false
            try {
                rule.onNodeWithTag(tag).performSemanticsAction(SemanticsActions.OnClick)
                rule.mainClock.advanceTimeBy(48)
                rule.activityRule.scenario.recreate()
            } finally { rule.mainClock.autoAdvance = true }
            M0TestSupport.waitUntil("real host after panel dismissal") {
                rule.activity.isRealBridgeReadyForTest() && host.currentSnapshot().selectedTabId != null
            }
            rule.waitForIdle()
            rule.onNodeWithTag("downloads_panel").assertDoesNotExist()
            rule.onNodeWithTag("new_normal_button").assertDoesNotExist()
            rule.onNodeWithTag("tabs_button").assertIsDisplayed()
        }
        val before = host.currentSnapshot().tabs.map { it.tabId }
        pageAction("menu_downloads")
        tapAndRotate("download_done")
        assertEquals(before, host.currentSnapshot().tabs.map { it.tabId })
        click("page_menu")
        tapAndRotate("new_normal_button")
        val after = host.currentSnapshot()
        val next = requireNotNull(after.selectedTabId)
        assertFalse(next in before)
        assertEquals(before.size + 1, after.tabs.size)
        assertEquals(before, after.tabs.map { it.tabId } - next)
        rule.onNodeWithTag("start_page").assertIsDisplayed()
    }

    @Test
    fun historyAndBookmarksFollowTheDisplayedPage() {
        val first = TestPages.BASE + "p9701.html"
        val second = TestPages.BASE + "p" + System.currentTimeMillis() + ".html"
        visit(first)
        visit(second)
        click("back")
        awaitPage(first)
        pageAction("forward")
        awaitPage(second)

        pageAction("save_bookmark")
        val bridge = M0TestSupport.app().getBrowserBridgeBlocking(timeoutMs = 10_000L)
        val item = bridge.listBookmarks(second, null, 10u).items.single { it.url == second }
        pageAction("menu_library")
        rule.onNodeWithTag("library_sheet").assertIsDisplayed()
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
    fun floatingBarShowsDocumentToTheEdgeAndLetsFixedAndLastButtonsReceiveTaps() {
        visit(TestPages.BASE + "p9724.html")
        rule.awaitAddressControl("tabs_button")
        val view = M0TestSupport.runOnMainSyncReturn { requireNotNull(host.getViewInstance(tabId)?.webView) }
        val window = rule.activity.window
        val screen = rule.onRoot().fetchSemanticsNode().boundsInRoot
        val density = rule.activity.resources.displayMetrics.density
        val full = M0TestSupport.runOnMainSyncReturn {
            assertFalse(window.isNavigationBarContrastEnforced)
            window.decorView.height
        }
        fun pageBottom() = M0TestSupport.runOnMainSyncReturn {
            val xy = IntArray(2)
            view.getLocationInWindow(xy)
            xy[1] + view.height
        }
        fun bar() = rule.onNodeWithTag("floating_bar", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        fun assertDocument(image: Bitmap, y: Int) {
            val left = image.getPixel(image.width / 50, y)
            val right = image.getPixel(image.width * 49 / 50, y)
            assertTrue("missing teal at $y: $left", Color.green(left) - Color.red(left) > 85 && Color.blue(left) > 105)
            assertTrue("missing coral at $y: $right", Color.red(right) - Color.blue(right) > 95 && Color.red(right) > 160)
        }
        fun checkEdge(label: String) {
            rule.waitForIdle()
            assertEquals(full, pageBottom())
            val middle = bar().center.y.toInt()
            frame(label) { image ->
                for (y in listOf(image.height / 4, middle, image.height - 5)) assertDocument(image, y)
            }
        }
        fun touchWeb(point: Offset, flag: String) {
            rule.onRoot().performTouchInput { down(point); advanceEventTime(64L); up() }
            try {
                M0TestSupport.waitForJsTrue(host, tabId, "window.$flag", "tapped $flag at $point", 5_000L)
            } catch (e: AssertionError) {
                val details = M0TestSupport.evalJsBlocking(host, tabId,
                    "[scrollY,innerHeight,document.body.scrollHeight,window.events," +
                        "document.getElementById('last') && document.getElementById('last').getBoundingClientRect().bottom]")
                throw AssertionError("tap=$flag point=$point bottom=${pageBottom()} DOM=$details", e)
            }
        }
        fun touchGaps() {
            M0TestSupport.evalJsBlocking(host, tabId, "window.leftTap=window.rightTap=false")
            val middle = bar().center.y
            touchWeb(Offset(screen.width * .02f, middle), "leftTap")
            touchWeb(Offset(screen.width * .98f, middle), "rightTap")
        }
        fun swipePage(up: Boolean) {
            val distance = Offset(0f, (if (up) -96f else 96f) * density)
            val origin = Offset(screen.center.x, screen.height * .70f)
            rule.onRoot().performTouchInput { swipe(origin, origin + distance, durationMillis = 340L) }
            rule.waitForIdle()
            awaitDraw(view)
        }
        M0TestSupport.evalJsBlocking(host, tabId, """
            document.documentElement.style='background:linear-gradient(90deg,#238f99 50%,#ea9760 50%)';
            document.body.style='margin:0;min-height:100vh;font-family:sans-serif';
            window.events=[];
            ['touchstart','touchend','touchcancel','click'].forEach(function(type){
                document.addEventListener(type,function(e){
                    var x=e.changedTouches ? e.changedTouches[0].clientX : e.clientX;
                    var y=e.changedTouches ? e.changedTouches[0].clientY : e.clientY;
                    window.events.push([type,e.target.id,Math.round(x),Math.round(y)]);
                    if(type==='click' && x<innerWidth*.05) window.leftTap=true;
                    if(type==='click' && x>innerWidth*.95) window.rightTap=true;
                }, {passive:true});
            });
            document.body.innerHTML='<div style="padding:12vw 7vw 0;color:white;font-size:5vw">ESTUARY &nbsp; / &nbsp; 04</div>'+
                '<div style="height:400vh"></div>';
        """.trimIndent())
        awaitDraw(view)
        val height = M0TestSupport.runOnMainSyncReturn { view.height }
        checkEdge("42-edge-full")
        touchGaps()
        M0TestSupport.evalJsBlocking(host, tabId, "window.scrollTo(0, innerHeight)")
        rule.waitUntil(10_000L) { rule.onAllNodesWithTag("tabs_button").fetchSemanticsNodes().isEmpty() }
        rule.waitForIdle()
        checkEdge("43-edge-compact")
        touchGaps()
        M0TestSupport.evalJsBlocking(host, tabId, """
            document.body.insertAdjacentHTML('beforeend',
                '<button id="last" style="display:block;background:#cef0e8;color:#174556;width:50vw;height:13vw;border:0;font-size:4vw">Last row</button>'+
                '<button id="fixed" style="position:fixed;bottom:0;right:0;background:#fce6b9;color:#553617;width:50vw;height:13vw;border:0;font-size:4vw">Fixed action</button>');
            document.querySelector('#last').onclick=()=>window.lastTapped=true;
            document.querySelector('#fixed').onclick=()=>window.fixedTapped=true;
            window.scrollTo(0,document.body.scrollHeight);
        """.trimIndent())
        awaitDraw(view)
        M0TestSupport.waitUntil("reached document end") {
            M0TestSupport.runOnMainSyncReturn { view.scrollY > 0 && !view.canScrollVertically(1) }
        }
        swipePage(true)
        val raised = bar().top
        assertEquals(raised, pageBottom().toFloat(), 2f)
        assertEquals(height, M0TestSupport.runOnMainSyncReturn { view.height })
        assertFalse("lift scrolled away from last row", M0TestSupport.runOnMainSyncReturn { view.canScrollVertically(1) })
        frame("44-edge-lifted") { image ->
            assertDocument(image, image.height / 4)
            assertDocument(image, image.height / 2)
            for (x in listOf(image.width / 50, image.width * 49 / 50)) {
                val row = image.getPixel(x, raised.toInt() - 6)
                val edge = image.getPixel(x, image.height - 6)
                assertTrue("row at $x: $row", Color.red(row) > 170 && Color.green(row) > 180 && Color.blue(row) > 140)
                assertEquals("missing footer extension at $x", row, edge)
            }
        }
        val line = raised - screen.width * .062f
        M0TestSupport.waitForJsTrue(host, tabId,
            "document.elementFromPoint(innerWidth*.25,innerHeight-innerWidth*.062).id==='last' && " +
                "document.elementFromPoint(innerWidth*.75,innerHeight-innerWidth*.062).id==='fixed'", "visible footer hit targets")
        touchWeb(Offset(screen.width * .25f, line), "lastTapped")
        touchWeb(Offset(screen.width * .75f, line), "fixedTapped")
        touchPair(screen.center, screen.width * .35f, start = true)
        touchPair(screen.center, screen.width * .11f)
        rule.waitForIdle()
        assertEquals(full, pageBottom())
        releasePair()
        rule.onNodeWithTag("preview_" + tabId, useUnmergedTree = true).assertIsDisplayed()
        click("tabs_done")
        assertEquals(raised, pageBottom().toFloat(), 2f)
        swipePage(false)
        assertEquals(full, pageBottom())
        M0TestSupport.evalJsBlocking(host, tabId, "document.body.innerHTML='';window.scrollTo(0,0)")
        awaitDraw(view)
        rule.awaitAddressControl("tabs_button")
        swipePage(true)
        assertEquals(bar().top, pageBottom().toFloat(), 2f)
        M0TestSupport.runOnMainSync { rule.activity.onBackPressedDispatcher.onBackPressed() }
        rule.waitForIdle()
        checkEdge("45-edge-return")
        pageAction("toggle_page_bottom")
        assertEquals(bar().top, pageBottom().toFloat(), 2f)
        pageAction("toggle_page_bottom")
        assertEquals(full, pageBottom())
        awaitPage(TestPages.BASE + "p9724.html")
        if (captureMotion) File(reports, "page-edge.txt").writeText(
            "window=$full\nviewport=$height\nraisedBottom=$raised\nlastTapped=true\nfixedTapped=true\n" +
                "fullGaps=true\ncompactGaps=true\npinchRestored=true\n")
    }

    @Test
    fun floatingControlsNeverResizeChromiumDuringScrollOrReversal() {
        val url = TestPages.BASE + "p9713.html"
        M0TestSupport.runOnMainSync { host.submitAddressInput(tabId, url, "duckduckgo") }
        awaitPage(url)
        val view = M0TestSupport.runOnMainSyncReturn { requireNotNull(host.getViewInstance(tabId)?.webView) }
        val heights = mutableListOf<Int>()
        val measure = View.OnLayoutChangeListener { _, _, top, _, bottom, _, oldTop, _, oldBottom ->
            if (bottom - top != oldBottom - oldTop) heights.add(bottom - top)
        }
        val normal = M0TestSupport.runOnMainSyncReturn {
            view.addOnLayoutChangeListener(measure)
            view.height
        }
        try {
            M0TestSupport.evalJsBlocking(host, tabId, "document.body.style.height='6000px'; window.scrollTo(0, 500)")
            rule.waitUntil(10_000L) { rule.onAllNodesWithTag("tabs_button").fetchSemanticsNodes().isEmpty() }
            rule.waitForIdle()
            val compact = M0TestSupport.runOnMainSyncReturn { view.height }
            assertEquals("the WebView stays full height when controls collapse", normal, compact)
            M0TestSupport.evalJsBlocking(host, tabId, "window.scrollTo(0, 0)")
            rule.waitUntil(10_000L) { rule.onAllNodesWithTag("tabs_button").fetchSemanticsNodes().isNotEmpty() }
            rule.waitForIdle()
            val changes = M0TestSupport.runOnMainSyncReturn {
                assertEquals(normal, view.height)
                heights.toList()
            }
            assertTrue("unexpected WebView resizes: $changes", changes.isEmpty())
            if (captureMotion) {
                File(reports, "viewport-heights.txt").writeText((listOf(normal) + changes).joinToString(","))
            }
            // A programmatic jump to the bottom alone must never move or resize the view.
            M0TestSupport.evalJsBlocking(host, tabId, "window.scrollTo(0, document.body.scrollHeight)")
            M0TestSupport.waitUntil("bottom reached with controls compact") {
                rule.waitForIdle()
                M0TestSupport.runOnMainSyncReturn {
                    view.height == compact && view.scrollY > 0 && !view.canScrollVertically(1)
                }
            }
            rule.onNodeWithTag("tabs_button").assertDoesNotExist()
            M0TestSupport.runOnMainSync { heights.clear() }
            rule.mainClock.autoAdvance = false
            try {
                M0TestSupport.runOnMainSync { view.scrollTo(0, 0) }
                rule.mainClock.advanceTimeBy(80)
                if (ValueAnimator.areAnimatorsEnabled()) rule.onNodeWithTag("tabs_button").assertDoesNotExist()
                M0TestSupport.runOnMainSync { view.scrollTo(0, 500) }
                rule.mainClock.advanceTimeBy(80)
                M0TestSupport.runOnMainSync { view.scrollTo(0, 0) }
            } finally { rule.mainClock.autoAdvance = true }
            rule.waitForIdle()
            rule.onNodeWithTag("tabs_button").assertIsDisplayed()
            M0TestSupport.runOnMainSync {
                assertEquals(normal, view.height)
                assertEquals(0, view.scrollY)
                assertTrue("interrupted resizes: $heights", heights.isEmpty())
            }
            awaitPage(url)
            if (captureMotion && ValueAnimator.areAnimatorsEnabled()) {
                // Sample after recording the uninterrupted and reversed resize counts above.
                fun sampleControls(direction: String, y: Int) {
                    rule.mainClock.autoAdvance = false
                    try {
                        M0TestSupport.runOnMainSync { view.scrollTo(0, y) }
                        for (index in 1..7) {
                            rule.mainClock.advanceTimeBy(32)
                            frame(direction + "-" + (index * 32).toString().padStart(3, '0'))
                        }
                    } finally { rule.mainClock.autoAdvance = true }
                    rule.waitForIdle()
                }
                sampleControls("21-collapse", 500)
                rule.onNodeWithTag("tabs_button").assertDoesNotExist()
                sampleControls("22-expand", 0)
                rule.onNodeWithTag("tabs_button").assertIsDisplayed()
            }
        } finally {
            M0TestSupport.runOnMainSync { view.removeOnLayoutChangeListener(measure) }
        }
    }

    @Test
    fun toolbarCollapsesOnScrollAndManualRetryRestoresAQueryPage() {
        val url = TestPages.BASE + "p9703.html?q=one"
        visit(url)
        fun assertPaused() {
            rule.onNodeWithText("重新打开").assertIsDisplayed()
            rule.onNodeWithTag("connection_https_secure", useUnmergedTree = true).assertDoesNotExist()
            click("page_menu")
            rule.onNodeWithTag("share").assertIsNotEnabled()
            rule.onNode(SemanticsMatcher.keyIsDefined(SemanticsActions.Dismiss), useUnmergedTree = true)
                .performSemanticsAction(SemanticsActions.Dismiss)
            rule.waitForIdle()
            val tab = host.currentSnapshot().tabs.single { it.isSelected }
            assertEquals(tabId, tab.tabId)
            assertEquals(url, tab.confirmedUrl)
            assertTrue(tab.needsManualRetry)
            assertFalse(tab.hasView)
        }
        fun scrollAndCheck(down: Boolean): Boolean {
            // Wait on the real viewport and controls, not a JS callback which will never
            // arrive if the sandbox exits. Only a lost view can take the recovery path.
            M0TestSupport.runOnMainSync {
                host.getViewInstance(tabId)?.webView?.evaluateJavascript(
                    if (down) "document.body.style.height='6000px'; window.scrollTo(0, 900)"
                    else "window.scrollTo(0, 0)", null
                )
            }
            rule.waitUntil(10_000L) {
                val y = M0TestSupport.runOnMainSyncReturn { host.getViewInstance(tabId)?.webView?.scrollY }
                y == null || ((if (down) y > 0 else y == 0) &&
                    rule.onAllNodesWithTag("tabs_button").fetchSemanticsNodes().isEmpty() == down)
            }
            val y = M0TestSupport.runOnMainSyncReturn { host.getViewInstance(tabId)?.webView?.scrollY } ?: return false
            if (down) {
                assertTrue(y > 0)
                rule.onNodeWithTag("tabs_button").assertDoesNotExist()
            } else {
                assertEquals(0, y)
                rule.onNodeWithTag("tabs_button").assertIsDisplayed()
            }
            return true
        }
        fun scrollCycle() = scrollAndCheck(true) && scrollAndCheck(false)
        // Some API 36 images lose the first WebView process while the page is scrolling.
        // Exercise the same manual recovery in that case, then require a complete scroll cycle.
        if (!scrollCycle()) {
            val version = WebView.getCurrentWebViewPackage()?.versionName
            assertTrue("unexpected WebView loss on API ${android.os.Build.VERSION.SDK_INT}, WebView $version",
                android.os.Build.VERSION.SDK_INT == 36 && version == "133.0.6943.137")
            assertPaused()
            File(reports, "scroll-renderer-recovery.txt").writeText("WebView $version exited during scroll\n")
            rule.onNodeWithText("重新打开").performClick()
            awaitPage(url)
            assertTrue("scroll cycle after a confirmed renderer exit", scrollCycle())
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
    fun startControlsStayPinnedWhileThePageScrollsAndTheEditorExpands() {
        fun bounds(tag: String) = rule.onNodeWithTag(tag, useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        if (InstrumentationRegistry.getArguments().getString("nightPreview") == "true") {
            val mode = rule.activity.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK
            assertEquals(Configuration.UI_MODE_NIGHT_YES, mode)
            // The API 35 runner enables the real soft keyboard for this case only. PixelCopy
            // deliberately omits the IME window, so verify its actual edge via WindowInsets.
            check(android.os.Build.VERSION.SDK_INT >= 30)
            fun keyboardHeight(): Int = M0TestSupport.runOnMainSyncReturn {
                val insets = rule.activity.window.decorView.rootWindowInsets ?: return@runOnMainSyncReturn -1
                if (insets.isVisible(WindowInsets.Type.ime())) insets.getInsets(WindowInsets.Type.ime()).bottom else 0
            }
            rule.waitUntil(10_000L) { keyboardHeight() == 0 }
            val resting = bounds("address_capsule")
            val windowHeight = M0TestSupport.runOnMainSyncReturn { rule.activity.window.decorView.height }
            val density = rule.activity.resources.displayMetrics.density
            frame("29-dark-start")
            for (tag in listOf("library", "reading", "history", "start_home")) {
                click(tag)
                rule.onNodeWithTag(tag).assertIsSelected()
                rule.onNodeWithTag("library_sheet").assertDoesNotExist()
                assertEquals(resting, bounds("address_capsule"))
                frame("35-dark-" + tag)
            }
            pageAction("menu_edit_start")
            rule.onNodeWithText("山湖").performScrollTo().performClick()
            rule.onNodeWithText("完成").performClick()
            rule.waitForIdle()
            try {
                frame("46-dark-wallpaper") { image ->
                    val water = image.getPixel(image.width / 50, image.height - 6)
                    assertTrue("wallpaper masked at bottom: $water", Color.blue(water) - Color.red(water) >= 20)
                }
            } finally {
                pageAction("menu_edit_start")
                rule.onNodeWithText("纯色").performScrollTo().performClick()
                rule.onNodeWithText("完成").performClick()
                rule.waitForIdle()
            }
            rule.onNodeWithTag("address_bar").performTouchInput { tap() }
            rule.onNodeWithTag("address_bar").assertIsFocused()
            rule.waitUntil(15_000L) { keyboardHeight() > 80 * density }
            rule.awaitAddressControl("cancel_edit")
            val height = keyboardHeight()
            val editor = bounds("address_capsule")
            val gap = windowHeight - height - editor.bottom
            assertTrue("ime=$height window=$windowHeight editor=$editor", gap in 0f..(16f * density))
            assertTrue(editor.bottom < resting.bottom && editor.width > resting.width)
            frame("30-dark-edit")
            rule.onNodeWithTag("cancel_edit").performTouchInput { tap() }
            rule.waitUntil(10_000L) { keyboardHeight() == 0 }
            rule.awaitAddressControl("tabs_button")
            val returned = bounds("address_capsule")
            assertEquals(resting, returned)
            File(reports, "keyboard-insets.txt").writeText(
                "windowHeight=$windowHeight\nkeyboardHeight=$height\ngap=$gap\n" +
                    "initialBottom=${resting.bottom}\neditorBottom=${editor.bottom}\nfinalBottom=${returned.bottom}\n"
            )
            visit(TestPages.BASE + "p9718.html")
            rule.waitUntil(10_000L) { keyboardHeight() == 0 }
            rule.awaitAddressControl("tabs_button")
            M0TestSupport.evalJsBlocking(host, tabId, """
                document.body.style='margin:0;background:#131c29;color:#e7f4ff;font-family:sans-serif';
                document.body.innerHTML='<div style="padding:9vw 7vw;font-size:4vw">夜航日志 &nbsp; / &nbsp; 07'+
                  '<h1 style="font-size:10vw;margin:22vw 0 5vw">海岸线</h1></div>'+
                  '<div style="height:50vw;background:radial-gradient(circle at 73% 34%,#ecdbb1 0 6%,transparent 6.5%),linear-gradient(158deg,#2f5373 47%,#417076 47% 63%,#214658 63%)"></div>'+
                  '<div style="padding:7vw;font-size:5vw">海风停在灯塔下</div>';
            """.trimIndent())
            awaitDraw(M0TestSupport.runOnMainSyncReturn { requireNotNull(host.getViewInstance(tabId)?.webView) })
            frame("31-dark-web") { image ->
                val bottom = image.getPixel(image.width / 40, image.height - 6)
                assertTrue("night document must extend beneath navigation: $bottom", Color.blue(bottom) - Color.red(bottom) > 15)
            }
            click("tabs_button")
            frame("32-dark-tabs")
            click("tabs_done")
            rule.awaitAddressControl("tabs_button")
            val web = M0TestSupport.runOnMainSyncReturn { requireNotNull(host.getViewInstance(tabId)?.webView) }
            fun webTop() = M0TestSupport.runOnMainSyncReturn {
                val location = IntArray(2)
                web.getLocationInWindow(location)
                location[1]
            }
            val webOrigin = webTop()
            M0TestSupport.evalJsBlocking(host, tabId, """
                document.body.insertAdjacentHTML('afterbegin',
                    '<input id="title" value="航行日志" style="position:fixed;top:0;left:0;width:100%;height:15vw;font-size:5vw;background:#265276;color:white;border:none">');
            """.trimIndent())
            awaitDraw(web)
            val root = rule.onRoot().fetchSemanticsNode().boundsInWindow
            rule.onRoot().performTouchInput { tap(Offset(root.width * .32f, webOrigin - root.top + root.width * .075f)) }
            M0TestSupport.waitForJsTrue(host, tabId, "document.activeElement.id==='title'", "top field focused")
            rule.waitUntil(15_000L) { keyboardHeight() > 80 * density }
            rule.awaitAddressControl("tabs_button")
            val webKeyboard = keyboardHeight()
            val webBottom = webTop() + M0TestSupport.runOnMainSyncReturn { web.height }
            val barTop = rule.onNodeWithTag("floating_bar", useUnmergedTree = true).fetchSemanticsNode().boundsInWindow.top
            assertEquals("keyboard must leave the first input in view", webOrigin, webTop())
            assertEquals(barTop, webBottom.toFloat(), 2f)
            assertTrue(webBottom < windowHeight - webKeyboard)
            frame("48-web-keyboard")
            M0TestSupport.runOnMainSync {
                web.clearFocus()
                web.windowInsetsController?.hide(WindowInsets.Type.ime())
            }
            rule.waitUntil(10_000L) { keyboardHeight() == 0 }
            rule.awaitAddressControl("tabs_button")
            assertEquals(webOrigin, webTop())
            assertEquals(windowHeight, webTop() + M0TestSupport.runOnMainSyncReturn { web.height })
            File(reports, "web-keyboard.txt").writeText(
                "top=$webOrigin\nbottom=$webBottom\nbarTop=$barTop\nkeyboard=$webKeyboard\nrestored=$windowHeight\n")
            return
        }
        val bar = bounds("address_capsule")
        val back = bounds("back")
        val tabs = bounds("tabs_button")
        val top = bounds("start_sections")
        val density = rule.activity.resources.displayMetrics.density
        val rtl = rule.activity.resources.configuration.layoutDirection == View.LAYOUT_DIRECTION_RTL
        if (rtl) assertTrue(tabs.right < bar.left && back.left > bar.right)
        else assertTrue(back.right < bar.left && tabs.left > bar.right)
        assertTrue(kotlin.math.abs(back.center.y - bar.center.y) < 2f)
        assertTrue(kotlin.math.abs(tabs.center.y - bar.center.y) < 2f)
        assertTrue(bar.width > back.width * 2.4f)
        assertTrue(back.height >= 48f * density - 1f && tabs.height >= 48f * density - 1f)
        rule.onNodeWithTag("voice_search").assertIsDisplayed()
        rule.onNodeWithTag("customize_start").assertIsDisplayed()
        val favorites = rule.onAllNodesWithTag("favorite_tile").fetchSemanticsNodes()
        assertTrue(favorites.size >= 4)
        val firstLine = favorites.first().boundsInRoot.top
        assertEquals(4, favorites.count { it.boundsInRoot.top == firstLine })
        rule.onNodeWithTag("start_content").performSemanticsAction(SemanticsActions.ScrollBy) { it(0f, 112f * density) }
        rule.waitForIdle()
        assertTrue(rule.onAllNodesWithTag("favorite_tile").fetchSemanticsNodes().first().boundsInRoot.top < firstLine)
        assertEquals(top, bounds("start_sections"))
        assertEquals(bar, bounds("address_capsule"))
        frame("23-scrolled")
        val restingHint = bounds("start_search_hint")
        val geometry = StringBuilder("phase,ms,left,width,bottom,hintLeft,hintCenterY\n")
        val sampling = captureMotion && ValueAnimator.areAnimatorsEnabled()
        fun sampleEditor(tag: String, direction: String) {
            if (!sampling) return click(tag)
            rule.mainClock.autoAdvance = false
            try {
                var elapsed = 0
                var lastHint = bounds("start_search_hint")
                rule.onNodeWithTag(tag).performSemanticsAction(SemanticsActions.OnClick)
                for (ms in listOf(32, 48, 64, 80, 96, 112, 128, 160, 192, 224, 256, 288)) {
                    rule.mainClock.advanceTimeBy((ms - elapsed).toLong())
                    elapsed = ms
                    frame(direction + "-" + ms.toString().padStart(3, '0'))
                    val pill = bounds("address_capsule")
                    val hint = bounds("start_search_hint")
                    assertEquals(bar.bottom, pill.bottom, 1f)
                    assertEquals(pill.center.y, hint.center.y, 2f)
                    assertTrue(hint.left >= pill.left && hint.right < pill.right)
                    val change = if (rtl) lastHint.right - hint.right else hint.left - lastHint.left
                    val expected = if (tag == "address_bar") -change else change
                    assertTrue("$direction at $ms ms moved $change px", expected >= -2f)
                    lastHint = hint
                    geometry.appendLine("$direction,$ms,${pill.left},${pill.width},${pill.bottom},${hint.left},${hint.center.y}")
                }
            } finally {
                rule.mainClock.autoAdvance = true
            }
            rule.waitForIdle()
        }
        // Isolate the width transition from IME motion only while sampling. The dedicated
        // night run above verifies the live keyboard using its actual window insets.
        val window = rule.activity.window
        val flag = WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM
        val setFlag = sampling && M0TestSupport.runOnMainSyncReturn { window.attributes.flags and flag == 0 }
        try {
            if (setFlag) {
                M0TestSupport.runOnMainSync { window.addFlags(flag) }
                rule.waitForIdle()
            }
            sampleEditor("address_bar", "33-focus")
            rule.awaitAddressControl("cancel_edit")
            rule.onNodeWithTag("address_bar").assertIsFocused()
            val expanded = bounds("address_capsule")
            assertTrue(expanded.width > bar.width)
            val hint = bounds("start_search_hint")
            assertTrue(if (rtl) expanded.right > bar.right else expanded.left < bar.left)
            assertEquals(15 * density, if (rtl) expanded.right - hint.right else hint.left - expanded.left, 1f)
            rule.onNodeWithTag("address_go").assertIsDisplayed()
            rule.onNodeWithTag("voice_search").assertDoesNotExist()
            assertTrue(expanded.top <= bar.top + 1f)
            rule.onNodeWithTag("back").assertDoesNotExist()
            rule.onNodeWithTag("tabs_button").assertDoesNotExist()
            frame("24-edit-start")
            sampleEditor("cancel_edit", "34-cancel")
            rule.awaitAddressControl("tabs_button")
            assertEquals(bar, bounds("address_capsule"))
            assertEquals(restingHint, bounds("start_search_hint"))
            rule.onNodeWithTag("address_go").assertDoesNotExist()
            rule.onNodeWithTag("voice_search").assertIsDisplayed()
            if (sampling) File(reports, "edit-geometry.csv").writeText(geometry.toString())
        } finally {
            if (setFlag) M0TestSupport.runOnMainSync { window.clearFlags(flag) }
        }
    }

    @Test
    fun shortAddressDragReboundsAndUpwardSwipeKeepsTheLiveTab() {
        val url = TestPages.BASE + "p9716.html"
        visit(url)
        rule.awaitAddressControl("tabs_button")
        val view = M0TestSupport.runOnMainSyncReturn { requireNotNull(host.getViewInstance(tabId)?.webView) }
        val origin = rule.onNodeWithTag("address_bar").fetchSemanticsNode().boundsInRoot.center
        val density = rule.activity.resources.displayMetrics.density
        rule.onRoot().performTouchInput { swipe(origin, origin - Offset(0f, 40f * density), durationMillis = 500L) }
        rule.waitForIdle()
        rule.onNodeWithTag("tab_overview").assertDoesNotExist()
        rule.onNodeWithTag("address_go").assertDoesNotExist()
        assertEquals(origin, rule.onNodeWithTag("address_bar").fetchSemanticsNode().boundsInRoot.center)
        rule.onRoot().performTouchInput {
            down(origin)
            moveTo(origin - Offset(0f, 31f * density), 80L)
            moveTo(origin - Offset(0f, 121f * density), 150L)
        }
        rule.waitForIdle()
        try {
            rule.onNodeWithTag("tab_overview").assertExists()
            assertTrue(M0TestSupport.runOnMainSyncReturn { view.isShown })
            rule.onNodeWithTag("close_tab_$tabId").assertDoesNotExist()
            rule.onNodeWithTag("tabs_button").assertDoesNotExist()
            frame("25-lifting")
        } finally { rule.onRoot().performTouchInput { up() } }
        rule.waitForIdle()
        rule.onNodeWithTag("tab_card_$tabId").assertIsDisplayed()
        assertFalse(M0TestSupport.runOnMainSyncReturn { view.isShown })
        frame("26-lifted")
        click("tabs_done")
        awaitPage(url)
        assertTrue(M0TestSupport.runOnMainSyncReturn { host.getViewInstance(tabId)?.webView === view })
    }

    @Test
    fun readingQueueSurvivesRecreationWithoutChangingFavorites() {
        val url = TestPages.BASE + "p9717.html"
        click("history")
        rule.onNodeWithTag("history").assertIsSelected()
        rule.onNodeWithTag("library_sheet").assertDoesNotExist()
        click("start_home")
        val bridge = M0TestSupport.app().getBrowserBridgeBlocking(timeoutMs = 10_000L)
        val before = bridge.listBookmarks("", null, 100u).items.map { it.id }
        visit(url)
        pageAction("save_reading")
        val store = M0TestSupport.context().getSharedPreferences("reading_list", android.content.Context.MODE_PRIVATE)
        val saved = org.json.JSONObject(requireNotNull(store.getString(url, null)))
        assertTrue(saved.getLong("added") > 0L)
        assertEquals(host.currentSnapshot().tabs.single { it.isSelected }.title.take(512), saved.getString("title"))
        assertEquals(before, bridge.listBookmarks("", null, 100u).items.map { it.id })
        pageAction("new_normal_button")
        val fresh = host.currentSnapshot().selectedTabId
        rule.activityRule.scenario.recreate()
        M0TestSupport.waitUntil("normal tab reattached") {
            rule.activity.isRealBridgeReadyForTest() && host.currentSnapshot().selectedTabId == fresh
        }
        click("reading")
        rule.onNodeWithTag("reading").assertIsSelected()
        rule.onNodeWithTag("reading_row").assertIsDisplayed()
        rule.onNodeWithTag("library_sheet").assertDoesNotExist()
        frame("27-reading")
        click("remove_reading")
        assertFalse(store.contains(url))
        rule.onNodeWithTag("reading_row").assertDoesNotExist()
        click("start_home")
        click("reading")
        rule.onNodeWithTag("reading_row").assertDoesNotExist()
        click("start_home")
        assertEquals(before, bridge.listBookmarks("", null, 100u).items.map { it.id })
    }

    @Test
    fun startCardCanBeClosedAndRestoredInSettings() {
        click("customize_start")
        rule.onNodeWithText("自定起始页提示").assertIsDisplayed()
        rule.onNodeWithText("完成").performClick()
        rule.waitForIdle()
        click("dismiss_intro")
        rule.onNodeWithTag("start_intro").assertDoesNotExist()
        try {
            rule.activityRule.scenario.recreate()
            M0TestSupport.waitUntil("start after dismissing card") {
                rule.activity.isRealBridgeReadyForTest() && host.currentSnapshot().selectedTabId == tabId
            }
            rule.onNodeWithTag("start_intro").assertDoesNotExist()
            frame("28-personalized")
        } finally {
            pageAction("menu_edit_start")
            rule.onNodeWithText("自定起始页提示").performClick()
            rule.onNodeWithText("完成").performClick()
            rule.waitForIdle()
        }
        rule.onNodeWithTag("customize_start").assertIsDisplayed()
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
        rule.onNodeWithTag("start_preview_$tabId", useUnmergedTree = true).assertDoesNotExist()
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
        click("page_menu")
        rule.onNodeWithTag("save_reading").assertDoesNotExist()
        click("menu_library")
        rule.onNodeWithTag("library_sheet").assertIsDisplayed()
        rule.onNodeWithTag("new_private_button").assertDoesNotExist()
        rule.onNodeWithText("阅读列表").performClick().assertIsSelected()
        rule.onNodeWithTag("remove_reading").assertDoesNotExist()
        rule.onNodeWithText("加入阅读列表").assertDoesNotExist()
        rule.onNodeWithText("完成").performClick()
        rule.waitForIdle()
        rule.onNodeWithTag("library_sheet").assertDoesNotExist()
        rule.onNodeWithTag("new_private_button").assertDoesNotExist()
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
