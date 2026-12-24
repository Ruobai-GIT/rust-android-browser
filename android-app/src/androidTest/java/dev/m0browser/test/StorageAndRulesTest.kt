package dev.m0browser.test

import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.m0browser.browser.FileChooserRules
import dev.m0browser.browser.core.BridgeException
import dev.m0browser.browser.core.BrowserBridge
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

@RunWith(AndroidJUnit4::class)
class StorageAndRulesTest {
    @Test
    fun sharedNavigationFixtures_matchRustAndKotlinResults() {
        val ctx = M0TestSupport.context()
        val tsv = ctx.assets.open("navigation.tsv").bufferedReader(Charsets.UTF_8).use { it.readText() }
        val bridge = BrowserBridge.createInMemory()
        try {
            val results = bridge.runNavigationFixtures(tsv)
            assertTrue(results.size >= 25)
            for (rawLine in tsv.lines()) {
                val line = rawLine.trimEnd('\r')
                if (line.isBlank() || line.startsWith('#')) continue
                val cols = line.split('\t')
                assertEquals(6, cols.size)
                val input = cols[3]
                    .replace("\\n", "\n")
                    .replace("\\t", "\t")
                val dec = bridge.resolveInput(input, cols[2], cols[1])
                val matched = results.first { it.caseId == cols[0] }
                assertEquals("TSV action match for ${cols[0]}", cols[4], dec.action)
                assertEquals(cols[4], matched.action)
                if (cols[4] == "load" || cols[4] == "search") {
                    assertEquals("URL match for ${cols[0]}", cols[5], dec.url)
                } else if (cols[4] == "reject") {
                    assertEquals("reason match for ${cols[0]}", cols[5], dec.reasonCode)
                }
            }
        } finally {
            bridge.close()
        }
    }

    @Test
    fun t05_oldRevisionEpochAndClosedTabWritesRejectedOverUniffi() {
        val db = File(M0TestSupport.context().cacheDir, "t05_db_${System.nanoTime()}.db")
        db.delete()
        val bridge = BrowserBridge(db.absolutePath)
        try {
            val s1 = bridge.openTab(0u, true)
            val tabId = s1.selectedTabId!!
            val epoch = bridge.currentEpoch()
            bridge.saveTabSnapshotRaw(tabId, 2uL, epoch, "rev-2-title")
            assertFalse("Revision 1 after revision 2 must be rejected", bridge.saveTabSnapshotRaw(tabId, 1uL, epoch, "rev-1-rollback"))

            val clearRes = bridge.clearData(0u, false)
            assertTrue(clearRes.epoch > epoch)
            assertFalse(bridge.saveTabSnapshotRaw(tabId, 99uL, epoch, "old-epoch-zombie"))
            bridge.closeTab(tabId)
            assertFalse(bridge.saveTabSnapshotRaw(tabId, 100uL, clearRes.epoch, "after-close"))
            assertTrue(bridge.snapshot().tabs.none { it.tabId == tabId })
        } finally {
            bridge.close()
            db.delete()
        }
    }

    @Test
    fun t07_and_t08_redirect_subresource404_idempotent_bookmark_and_storage_errors() {
        val db = File(M0TestSupport.context().cacheDir, "t07_db_${System.nanoTime()}.db")
        db.delete()
        val bridge = BrowserBridge(db.absolutePath)
        try {
            val tabId = bridge.openTab(0u, true).selectedTabId!!
            val b0 = bridge.bindView(tabId)

            val b1 = bridge.beginNavigation(b0, "https://a.test/start", "duckduckgo", "address_bar", "https://a.test/start")
            bridge.applyPageEvent(b1, "page_started", "https://a.test/start", "", 0, false)
            bridge.applyPageEvent(b1, "page_started", "https://b.test/mid", "", 0, true)
            bridge.applyPageEvent(b1, "page_started", "https://c.test/final", "", 0, true)
            bridge.applyPageEvent(b1, "page_started", "https://c.test/final", "", 0, false)
            bridge.applyPageEvent(b1, "page_commit_visible", "https://c.test/final", "", 0, false)
            val fin1 = bridge.applyPageEvent(b1, "page_finished", "https://c.test/final", "", 0, false)
            assertEquals(1, fin1.persistedVisitCount.toInt())
            assertEquals("https://c.test/final", fin1.confirmedUrl)

            val b2 = bridge.beginNavigation(b1, "https://sub404.test", "duckduckgo", "address_bar", "https://sub404.test")
            bridge.applyPageEvent(b2, "page_started", "https://sub404.test", "", 0, false)
            bridge.applyPageEvent(b2, "subresource_error", "https://sub404.test/a.png", "", 404, false)
            bridge.applyPageEvent(b2, "page_commit_visible", "https://sub404.test", "", 0, false)
            val fin2 = bridge.applyPageEvent(b2, "page_finished", "https://sub404.test", "", 0, false)
            assertEquals(1, fin2.persistedVisitCount.toInt())

            val b3 = bridge.beginNavigation(b2, "https://notfound.test/404", "duckduckgo", "address_bar", "https://notfound.test/404")
            bridge.applyPageEvent(b3, "page_started", "https://notfound.test/404", "", 0, false)
            bridge.applyPageEvent(b3, "main_frame_http_error", "https://notfound.test/404", "", 404, false)
            val fin404 = bridge.applyPageEvent(b3, "page_finished", "https://notfound.test/404", "", 0, false)
            assertEquals(0, fin404.persistedVisitCount.toInt())

            val b4 = bridge.beginNavigation(b3, "https://badssl.test/", "duckduckgo", "address_bar", "https://badssl.test/")
            val dSsl = bridge.applyPageEvent(b4, "ssl_error", "https://badssl.test/", "", -200, false)
            assertEquals("ssl_error_cancelled", dSsl.toastCode)
            assertEquals(0, bridge.applyPageEvent(b4, "page_finished", "https://badssl.test/", "", 0, false).persistedVisitCount.toInt())

            bridge.saveBookmark(tabId)
            bridge.saveBookmark(tabId)
            assertEquals(1, bridge.listBookmarks("", null, 20u).items.size)

            // Transaction failure injection surfaces typed error without partial write.
            bridge.injectTransactionFailureForTest()
            val txErr = try {
                bridge.saveBookmark(tabId)
                null
            } catch (e: BridgeException) {
                e
            }
            assertNotNull(txErr)
            assertTrue(txErr is BridgeException.StorageWriteFailed)
            assertEquals("Transaction failure must NOT partially write", 1, bridge.listBookmarks("", null, 20u).items.size)

            // Real SQLITE_FULL via max_page_count.
            bridge.setMaxPageCountForTest(10L)
            val tab2 = bridge.openTab(0u, true).selectedTabId!!
            val tb = bridge.bindView(tab2)
            val tb2 = bridge.beginNavigation(tb, "https://diskfull.test/", "duckduckgo", "address_bar", "https://diskfull.test/")
            bridge.applyPageEvent(tb2, "page_commit_visible", "https://diskfull.test/", "", 0, false)
            val huge = "X".repeat(512 * 1024)
            // title_changed is the write that exceeds max_page_count=10 and must surface StorageFull cleanly.
            val fullErr = try {
                bridge.applyPageEvent(tb2, "title_changed", "", huge, 0, false)
                null
            } catch (e: BridgeException) {
                e
            }
            assertTrue("Expected StorageFull from full DB during write, got $fullErr", fullErr is BridgeException.StorageFull)
        } finally {
            bridge.close()
            db.delete()
        }
    }

    @Test
    fun t06_fileChooserCallbacks_completeOnceAndNeverLeakAcrossTabsOrNavigations() {
        val rules = FileChooserRules()
        val ctxA = FileChooserRules.ContextBinding("tab-A", 1L, 1L, "https://a.test")
        val ctxB = FileChooserRules.ContextBinding("tab-B", 2L, 1L, "https://b.test")
        val callbacks = mutableListOf<String>()
        val complete: (Array<String>?) -> Unit = { arr -> callbacks.add(arr?.joinToString(",") ?: "NULL") }

        // 1. Switch A -> B cancels A callback with null once; late A result dropped.
        val req1 = rules.beginRequest(ctxA, listOf("image/*"), false, complete)
        rules.cancelPending(complete)
        assertEquals(listOf("NULL"), callbacks)
        assertNull(rules.deliverResult(req1.requestId, ctxB, listOf("content://media/a.jpg"), { true }, complete))
        assertEquals(listOf("NULL"), callbacks)

        // 2. Two consecutive chooser requests: first completed once with null, late result dropped.
        val req2 = rules.beginRequest(ctxA, listOf("image/*"), false, complete)
        val req3 = rules.beginRequest(ctxA, listOf("image/*"), false, complete)
        assertEquals(2, callbacks.count { it == "NULL" })
        assertNull(rules.deliverResult(req2.requestId, ctxA, listOf("content://media/old.jpg"), { true }, complete))
        assertEquals(2, callbacks.count { it == "NULL" })

        // 3. Navigation on A (navSeq changed) before returning from picker -> result rejected with null once.
        rules.deliverResult(req3.requestId, ctxA.copy(navSeq = 2L), listOf("content://media/after_nav.jpg"), { true }, complete)
        assertEquals("NULL", callbacks.last())

        // 4. Rotation / view recreation -> old viewId result dropped.
        val beforeRot = callbacks.size
        val req4 = rules.beginRequest(ctxA, emptyList(), false, complete)
        rules.cancelPending(complete)
        assertNull(rules.deliverResult(req4.requestId, ctxA.copy(viewId = 99L), listOf("content://media/rot.jpg"), { true }, complete))
        assertEquals(beforeRot + 1, callbacks.size)

        // 5. Valid matching result delivered once; duplicate ignored.
        val req5 = rules.beginRequest(ctxA, listOf("text/*"), false, complete)
        assertEquals(listOf("content://media/ok.txt"), rules.deliverResult(req5.requestId, ctxA, listOf("content://media/ok.txt"), { true }, complete))
        val afterOk = callbacks.size
        assertNull(rules.deliverResult(req5.requestId, ctxA, listOf("content://media/dup.txt"), { true }, complete))
        assertEquals(afterOk, callbacks.size)

        // 6. Unsafe URIs rejected.
        assertFalse(FileChooserRules.isSafeNonPrivateUri("file:///data/data/dev.m0browser/files/browser.db"))
        assertTrue(FileChooserRules.isSafeNonPrivateUri("content://com.android.providers.media.documents/document/image%3A1"))
    }
}
