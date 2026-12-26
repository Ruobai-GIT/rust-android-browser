package dev.m0browser.test

import android.content.Intent
import android.net.Uri
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.lifecycle.Lifecycle
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.m0browser.MainActivity
import dev.m0browser.browser.TestPages
import dev.m0browser.browser.core.BrowserSnapshotDto
import dev.m0browser.browser.download.DownloadService
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

private fun activity() = requireNotNull(M0TestSupport.app().pendingActivity)

private fun recreate() {
    val old = M0TestSupport.runOnMainSyncReturn { activity().also { it.recreate() } }
    M0TestSupport.waitUntil("replacement Activity resumed on the real bridge", 30_000L) {
        M0TestSupport.runOnMainSyncReturn {
            val next = activity()
            old.isDestroyed && next !== old && next.lifecycle.currentState == Lifecycle.State.RESUMED &&
                next.isRealBridgeReadyForTest()
        }
    }
}

// Notification controls use the Compose test clock. Launch external URLs with the real
// Activity clock, without a test scheduler driving a WebView while it is being recreated.
@RunWith(AndroidJUnit4::class)
class DownloadNotificationTest {
    @get:Rule val compose = createEmptyComposeRule()

    @Test
    fun downloadNotificationIsConsumedOnceEvenAfterRotation() {
        val notice = Intent(M0TestSupport.context(), MainActivity::class.java)
            .setAction(DownloadService.SHOW_DOWNLOADS)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        fun expectDownloads() {
            M0TestSupport.waitUntil("downloads opened by the notification") {
                compose.onNodeWithTag("downloads_panel").assertIsDisplayed()
                true
            }
        }
        try {
            InstrumentationRegistry.getInstrumentation().startActivitySync(
                Intent(notice).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TASK)
            )
            expectDownloads()
            recreate()
            expectDownloads()
            compose.onNodeWithTag("download_done").performClick()
            compose.onNodeWithTag("downloads_panel").assertDoesNotExist()
            recreate()
            compose.onNodeWithTag("address_bar").assertIsDisplayed()
            compose.onNodeWithTag("downloads_panel").assertDoesNotExist()
            M0TestSupport.runOnMainSync { activity().startActivity(notice) }
            expectDownloads()
        } finally {
            M0TestSupport.runOnMainSync { M0TestSupport.app().pendingActivity?.finish() }
        }
    }
}

@RunWith(AndroidJUnit4::class)
class ExternalViewIntentTest {
    private fun viewIntent(url: String) =
        Intent(Intent.ACTION_VIEW, Uri.parse(url), M0TestSupport.context(), MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    private fun awaitPage(url: String, expectedCopies: Int): BrowserSnapshotDto {
        lateinit var snap: BrowserSnapshotDto
        M0TestSupport.waitUntil("$expectedCopies external tab(s) with visible $url", 30_000L) {
            M0TestSupport.runOnMainSyncReturn {
                val current = activity()
                if (!current.isRealBridgeReadyForTest() || current.lifecycle.currentState != Lifecycle.State.RESUMED) {
                    return@runOnMainSyncReturn false
                }
                snap = requireNotNull(M0TestSupport.app().peekBrowserBridge()).snapshot()
                val tab = snap.tabs.single { it.isSelected }
                val view = current.hostForTest().getViewInstance(tab.tabId)?.webView
                assertEquals(snap.selectedTabId, tab.tabId)
                assertEquals(0u, tab.mode)
                assertFalse("still loading", tab.loading)
                assertEquals(url, tab.confirmedUrl)
                assertEquals(url, view?.url)
                assertTrue("selected WebView shown", view?.isShown == true)
                assertEquals(expectedCopies, snap.tabs.count { it.confirmedUrl == url })
                true
            }
        }
        return snap
    }

    private fun BrowserSnapshotDto.tabIds() = tabs.map { it.tabId }.toSet()

    private fun assertOneNewTab(before: BrowserSnapshotDto, after: BrowserSnapshotDto) {
        val newId = requireNotNull(after.selectedTabId)
        assertFalse(newId in before.tabIds())
        assertEquals(before.tabIds() + newId, after.tabIds())
    }

    private fun verifyRecreation(before: BrowserSnapshotDto, url: String, expectedCopies: Int) {
        recreate()
        val after = awaitPage(url, expectedCopies)
        assertEquals(before.tabIds(), after.tabIds())
        assertEquals(before.selectedTabId, after.selectedTabId)
    }

    @Test
    fun eachViewIntentOpensOneNormalTabEvenAcrossRecreation() {
        val seed = System.currentTimeMillis()
        val url = TestPages.BASE + "p$seed.html"
        val slowPath = "p${seed + 1}.html"
        val slowUrl = TestPages.BASE + slowPath
        val requestReceived = CountDownLatch(1)
        val allowResponse = CountDownLatch(1)
        var slowTabId: String? = null
        try {
            // The app consumes VIEW by replacing the launch intent. Track the live Activity by identity.
            InstrumentationRegistry.getInstrumentation().startActivitySync(
                viewIntent(url).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TASK)
            )
            val cold = awaitPage(url, 1)
            verifyRecreation(cold, url, 1)

            M0TestSupport.runOnMainSync { activity().startActivity(viewIntent(url)) }
            val warm = awaitPage(url, 2)
            assertOneNewTab(cold, warm)
            verifyRecreation(warm, url, 2)

            TestPages.setTestResponseOverrideForInstrumentation { path ->
                if (path.trimStart('/') == slowPath) {
                    requestReceived.countDown()
                    allowResponse.await(60, TimeUnit.SECONDS)
                }
                null // Use the normal TestPages response after the gate opens.
            }
            M0TestSupport.runOnMainSync { activity().startActivity(viewIntent(slowUrl)) }
            assertTrue("slow page requested", requestReceived.await(20, TimeUnit.SECONDS))
            val pending = M0TestSupport.runOnMainSyncReturn { activity().hostForTest().currentSnapshot() }
            assertOneNewTab(warm, pending)
            slowTabId = pending.selectedTabId
            val loading = pending.tabs.single { it.isSelected }
            assertEquals(slowTabId, loading.tabId)
            assertEquals(0u, loading.mode)
            assertTrue(loading.loading)
            assertTrue(loading.confirmedUrl.isBlank())

            recreate()
            allowResponse.countDown()
            val loaded = awaitPage(slowUrl, 1)
            assertEquals(slowTabId, loaded.selectedTabId)
            assertEquals(pending.tabIds(), loaded.tabIds())
        } finally {
            allowResponse.countDown()
            TestPages.setTestResponseOverrideForInstrumentation(null)
            M0TestSupport.runOnMainSync {
                val current = M0TestSupport.app().pendingActivity ?: return@runOnMainSync
                try {
                    val host = current.hostForTest()
                    host.currentSnapshot().tabs.filter {
                        it.confirmedUrl == url || it.confirmedUrl == slowUrl || it.tabId == slowTabId
                    }.forEach { host.closeTab(it.tabId) }
                } finally {
                    current.finish()
                }
            }
        }
    }
}
