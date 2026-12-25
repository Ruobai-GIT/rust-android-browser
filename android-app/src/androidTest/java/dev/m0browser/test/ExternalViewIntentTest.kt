package dev.m0browser.test

import android.content.Intent
import android.net.Uri
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.m0browser.MainActivity
import dev.m0browser.browser.TestPages
import dev.m0browser.browser.core.BrowserSnapshotDto
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ExternalViewIntentTest {
    @Test
    fun eachViewIntentOpensOneNormalTabEvenAcrossRecreation() {
        val url = TestPages.BASE + "p${System.currentTimeMillis()}.html"
        fun viewIntent() = Intent(Intent.ACTION_VIEW, Uri.parse(url), M0TestSupport.context(), MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

        // Launch directly into VIEW so the real bridge has to initialize during the first request.
        ActivityScenario.launch<MainActivity>(viewIntent()).use { scenario ->
            fun awaitPage(expectedCopies: Int): BrowserSnapshotDto {
                var ready: BrowserSnapshotDto? = null
                M0TestSupport.waitUntil("$expectedCopies external tab(s) with visible $url", 30_000L) {
                    scenario.onActivity { activity ->
                        if (!activity.isRealBridgeReadyForTest()) return@onActivity
                        val snap = M0TestSupport.app().peekBrowserBridge()?.snapshot() ?: return@onActivity
                        val tab = snap.tabs.singleOrNull { it.isSelected } ?: return@onActivity
                        val view = activity.hostForTest().getViewInstance(tab.tabId)?.webView
                        if (tab.tabId == snap.selectedTabId && tab.mode == 0u && !tab.loading &&
                            tab.confirmedUrl == url && view?.url == url && view.isShown &&
                            snap.tabs.count { it.confirmedUrl == url } == expectedCopies
                        ) ready = snap
                    }
                    ready != null
                }
                return requireNotNull(ready)
            }

            fun BrowserSnapshotDto.tabIds() = tabs.map { it.tabId }.toSet()
            fun verifyRecreation(expectedCopies: Int): BrowserSnapshotDto {
                val before = awaitPage(expectedCopies)
                scenario.recreate()
                val after = awaitPage(expectedCopies)
                assertEquals(before.tabIds(), after.tabIds())
                assertEquals(before.selectedTabId, after.selectedTabId)
                return after
            }

            try {
                val cold = verifyRecreation(1)
                scenario.onActivity { it.startActivity(viewIntent()) }
                val warm = verifyRecreation(2)
                val newId = requireNotNull(warm.selectedTabId)
                assertFalse(newId in cold.tabIds())
                assertEquals(cold.tabIds() + newId, warm.tabIds())
            } finally {
                scenario.onActivity { activity ->
                    val host = activity.hostForTest()
                    host.currentSnapshot().tabs.filter { it.confirmedUrl == url }.forEach { host.closeTab(it.tabId) }
                }
            }
        }
    }
}
