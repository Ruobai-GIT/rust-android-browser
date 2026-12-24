package dev.m0browser.test

import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.m0browser.browser.BrowserHost
import dev.m0browser.browser.ProfileController
import dev.m0browser.browser.core.BrowserBridge
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

@RunWith(AndroidJUnit4::class)
class TabRestoreAndRecoveryTest {
    @Test
    fun t01_and_t02_coldStart20Tabs_viewBudget_and_rendererGone_behaviour() {
        val ctx = M0TestSupport.context()
        val db = File(ctx.cacheDir, "t01_db_${System.nanoTime()}.db")
        db.delete()

        run {
            val seed = BrowserBridge(db.absolutePath)
            try {
                for (i in 0 until 20) {
                    val s = seed.openTab(0u, i == 0)
                    val tid = if (i == 0) {
                        s.selectedTabId!!
                    } else {
                        s.tabs.filter { it.mode == 0u }.maxByOrNull { it.ordinal }!!.tabId
                    }
                    val url = "https://appassets.androidplatform.net/test/p$i.html"
                    val vb = seed.bindView(tid)
                    val b2 = seed.beginNavigation(vb, url, "duckduckgo", "address_bar", url)
                    seed.applyPageEvent(b2, "page_started", url, "", 0, false)
                    seed.applyPageEvent(b2, "page_commit_visible", url, "", 0, false)
                    seed.applyPageEvent(b2, "page_finished", url, "", 0, false)
                    seed.saveTabSnapshotNow(tid)
                    seed.unbindView(tid, vb.viewId)
                }
            } finally {
                seed.close()
            }
        }

        // Cold start from SQLite: restores 20 normal tabs' metadata with zero WebViews created.
        val coldBridge = BrowserBridge(db.absolutePath)
        val coldSnap = coldBridge.snapshot()
        assertEquals("20 normal tabs restored from SQLite", 20, coldSnap.tabs.size)
        assertTrue("All 20 tabs restore_url preserved", coldSnap.tabs.all { it.restoreUrl != null })
        assertTrue("Cold start creates 0 WebViews before user selects", coldSnap.tabs.none { it.hasView })

        val pc = ProfileController.createForApp(ctx)
        M0TestSupport.runOnMainSync { pc.cleanupOrphanedProfilesOnStartup() }
        val activity = M0TestSupport.launchReadyActivity()
        val host: BrowserHost = M0TestSupport.runOnMainSyncReturn {
            val container = activity.window.decorView.findViewById<android.view.ViewGroup>(android.R.id.content)
            val frame = android.widget.FrameLayout(ctx)
            container.addView(frame)
            BrowserHost(ctx, coldBridge, pc, frame)
        }

        try {
            val orderedIds = coldSnap.tabs.map { it.tabId }
            val initialSelected = coldSnap.selectedTabId ?: orderedIds.first()
            M0TestSupport.runOnMainSync { host.selectTab(initialSelected) }
            assertEquals("Initially only selected tab gets a WebView", 1, M0TestSupport.runOnMainSyncReturn { host.liveWebViewCount() })

            var maxSeen = 0
            for (round in 0 until 2) {
                for (tid in orderedIds) {
                    M0TestSupport.runOnMainSync { host.selectTab(tid) }
                    val live = M0TestSupport.runOnMainSyncReturn { host.liveWebViewCount() }
                    if (live > maxSeen) maxSeen = live
                    assertTrue("View budget exceeded: $live views alive during switch to $tid", live <= 3)
                }
            }
            assertEquals(20, coldBridge.snapshot().tabs.size)
            assertEquals("Tab order preserved after switching two full rounds", orderedIds, coldBridge.snapshot().tabs.map { it.tabId })

            val currentSel = coldBridge.snapshot().selectedTabId!!
            val otherId = orderedIds.first { it != currentSel && host.getViewInstance(it) != null }
            M0TestSupport.runOnMainSync { host.handleRendererGoneForTest(otherId) }
            assertNull("Background crashed view must be destroyed", M0TestSupport.runOnMainSyncReturn { host.getViewInstance(otherId) })
            assertNotNull("Foreground view must not be destroyed by background crash", M0TestSupport.runOnMainSyncReturn { host.getViewInstance(currentSel) })

            // Foreground renderer crash -> handled (auto reload once or manual retry), never destroys tab list.
            M0TestSupport.runOnMainSync { host.handleRendererGoneForTest(currentSel) }
            assertEquals(20, coldBridge.snapshot().tabs.size)

            M0TestSupport.writeDeviceInfo(
                mapOf(
                    "scenario" to "t01_t02_view_budget",
                    "restored_tab_count" to 20,
                    "max_resident_views" to 3,
                )
            )
        } finally {
            M0TestSupport.runOnMainSync { host.releaseAll() }
            coldBridge.close()
            db.delete()
        }
    }
}
