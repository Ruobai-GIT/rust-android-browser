package dev.m0browser.test

import android.net.Uri
import android.provider.MediaStore
import android.view.WindowManager
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeLeft
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.webkit.WebViewFeature
import dev.m0browser.MainActivity
import dev.m0browser.browser.download.BrowserDownloads
import dev.m0browser.browser.download.DownloadItem
import dev.m0browser.browser.download.DownloadRequest
import dev.m0browser.browser.download.DownloadState
import dev.m0browser.browser.download.DownloadState.*
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class DownloadTest {
    @get:Rule val rule = createAndroidComposeRule<MainActivity>()
    private val ctx get() = M0TestSupport.context()
    private val resolver get() = ctx.contentResolver
    private val manager get() = M0TestSupport.app().downloads
    private val host get() = rule.activity.hostForTest()
    private lateinit var origin: DownloadOrigin
    private val created = mutableSetOf<String>()
    private val published = mutableSetOf<Uri>()
    private val tabs = mutableSetOf<String>()
    private fun directory(id: String) = File(ctx.noBackupFilesDir, "downloads/$id")
    private fun <T> main(block: () -> T): T = M0TestSupport.runOnMainSyncReturn(block)

    @Before fun setup() {
        origin = DownloadOrigin()
        M0TestSupport.waitUntil("main window", 30_000L) {
            main { rule.activity.isRealBridgeReadyForTest() && rule.activity.hasWindowFocus() && host.currentSnapshot().selectedTabId != null }
        }
    }

    @After fun cleanup() {
        origin.close()
        main {
            tabs.toList().forEach { id -> if (host.currentSnapshot().tabs.any { it.tabId == id }) host.closeTab(id) }
            created.forEach { id ->
                manager.items.value.find { it.id == id }?.uri?.let(published::add)
                manager.remove(id)
            }
        }
        // Only remove rows created by this fixture on the disposable GitHub emulator.
        published.forEach { resolver.delete(it, null, null) }
    }

    private fun start(path: String, threads: Int = 4, session: String? = null): String {
        val req = requireNotNull(DownloadRequest.create(origin.url(path), "attachment; filename=\"Coastline.bin\"",
            "application/octet-stream", session = session))
        return main { manager.enqueue(req, threads) }.also(created::add)
    }

    private fun await(id: String, state: DownloadState, queue: BrowserDownloads = manager): DownloadItem {
        M0TestSupport.waitUntil("$id to be $state", 30_000) {
            val item = queue.items.value.single { it.id == id }
            if (item.state != state) throw AssertionError("observed $item")
            true
        }
        return queue.items.value.single { it.id == id }.also { it.uri?.let(published::add) }
    }

    private fun complete(id: String, lanes: Int, queue: BrowserDownloads = manager): DownloadItem {
        val item = await(id, Completed, queue)
        assertEquals(lanes, item.progress.lanes)
        assertEquals(origin.file.size.toLong(), item.progress.bytes)
        val uri = requireNotNull(item.uri)
        assertTrue(uri.toString().startsWith(MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY).toString() + "/"))
        resolver.query(uri, arrayOf(MediaStore.MediaColumns.IS_PENDING, MediaStore.MediaColumns.RELATIVE_PATH), null, null, null)!!.use {
            assertTrue(it.moveToFirst())
            assertEquals(0, it.getInt(0))
            assertEquals("Download/", it.getString(1))
        }
        assertArrayEquals(origin.file, resolver.openInputStream(uri)!!.use { it.readBytes() })
        return item
    }

    private fun partial(id: String) {
        M0TestSupport.waitUntil("progress on disk", 20_000L) {
            val item = manager.items.value.single { it.id == id }
            if (item.state != Running || item.progress.bytes !in 1L until origin.file.size.toLong()) {
                throw AssertionError("observed $item")
            }
            true
        }
    }

    private fun click(tag: String) {
        rule.waitUntil(12_000L) { rule.onAllNodesWithTag(tag).fetchSemanticsNodes().size == 1 }
        if (tag == "cancel_edit" || tag == "download_shortcut") rule.awaitAddressControl(tag)
        rule.onNodeWithTag(tag).performClick()
        rule.waitForIdle()
    }

    private fun evidence(line: String) {
        android.os.Bundle().apply {
            putString("downloadMeasurement", line)
            InstrumentationRegistry.getInstrumentation().sendStatus(0, this)
        }
    }

    private fun capture(tag: String, file: String) {
        if (InstrumentationRegistry.getArguments().getString("captureDownloads") != "true") return
        rule.waitForIdle()
        main {
            check(rule.activity.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE == 0)
            check(host.currentSnapshot().tabs.none { it.mode == 1u })
        }
        val image = rule.onNodeWithTag(tag).captureToImage().asAndroidBitmap()
        val reports = File(ctx.getExternalFilesDir(null), "m0-reports").apply { mkdirs() }
        File(reports, "download-$file.png").outputStream().use {
            check(image.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it))
        }
    }

    @Test
    fun fourRealRequestsCoverAllBytesAndDuplicatesDoNotOverwrite() {
        val item = complete(start("redirect"), 4)
        assertEquals(4, origin.peak.get())
        assertEquals(4, origin.conditional.get())
        assertEquals(0, origin.single.get())
        val ranges = origin.requests.sortedBy { it.first }
        assertEquals(0L, ranges.first().first)
        assertEquals(origin.file.lastIndex.toLong(), ranges.last().second)
        ranges.zipWithNext().forEach { (a, b) -> assertEquals(a.second + 1, b.first) }
        evidence("DOWNLOAD verified bytes=${item.progress.bytes} parallel=${origin.peak.get()} slices=$ranges")
        assertFalse(File(directory(item.id), "task.json").readText().contains("127.0.0.1"))
        val second = complete(start("simple", 1), 1)
        assertNotEquals(item.uri, second.uri)
        assertNotEquals(item.name, second.name)
        main { manager.remove(item.id) }
        assertArrayEquals(origin.file, resolver.openInputStream(item.uri!!)!!.use { it.readBytes() })
    }

    @Test
    fun singleStreamUnknownLengthAndInconsistentRangesNeverPublishMixedBytes() {
        for (path in listOf("single", "unknown", "ignore", "wrong", "weak", "reject")) {
            val item = complete(start(path), 1)
            assertFalse("$path must not be resumable", item.progress.resumable)
        }
    }

    @Test
    fun truncatedResponsesAndLoginPagesDoNotBecomeCompletedFiles() {
        for (path in listOf("truncated", "login")) {
            val item = await(start(path), Failed)
            assertNull(item.uri)
            assertEquals(0L, item.progress.bytes)
            assertTrue(directory(item.id).listFiles().orEmpty().none { it.name.startsWith("segment-") })
            if (path == "login") assertTrue(item.error.orEmpty().contains("网页"))
        }
    }

    @Test
    fun pausedRangesResumeOnlyFromSavedOffsets() {
        origin.slow = true
        val id = start("resume")
        partial(id)
        main { manager.pause(id) }
        val paused = await(id, Paused)
        assertTrue(paused.progress.resumable)
        assertTrue(paused.progress.bytes in 1L until origin.file.size.toLong())
        origin.unavailable = true
        main { manager.resume(id) }
        val failed = await(id, Failed)
        assertTrue(failed.error.orEmpty().contains("503"))
        assertEquals(paused.progress.bytes, failed.progress.bytes)
        origin.unavailable = false
        origin.requests.clear()
        origin.slow = false
        main { manager.resume(id) }
        complete(id, 4)
        val resumed = origin.requests.sumOf { it.second - it.first + 1 }
        assertEquals(origin.file.size.toLong(), paused.progress.bytes + resumed)
        evidence("DOWNLOAD resumed=${paused.progress.bytes} remaining=$resumed")
    }

    @Test
    fun coldQueueReadsOnlyNormalCheckpointsWithoutRestartingNetwork() {
        origin.slow = true
        val id = start("checkpoint")
        partial(id)
        val record = File(directory(id), "task.json")
        val plan = org.json.JSONObject(record.readText())
        assertEquals(4, plan.getInt("lanes"))
        assertEquals(origin.file.size.toLong(), plan.getLong("size"))
        main { manager.pause(id) }
        val paused = await(id, Paused)
        val privateId = start("no-history", session = UUID.randomUUID().toString())
        partial(privateId)
        main { manager.pause(privateId) }
        await(privateId, Paused)
        val before = origin.probes.get()
        val cold = main { BrowserDownloads(ctx) }
        val recovered = await(id, Paused, cold)
        assertEquals(paused.progress.bytes, recovered.progress.bytes)
        assertEquals(paused.progress.lanes, recovered.progress.lanes)
        assertEquals(before, origin.probes.get())
        assertFalse(cold.items.value.any { it.id == privateId })
        assertFalse(File(directory(privateId), "task.json").exists())
    }

    @Test
    fun changedResourceAfterPauseRestartsAndCancellationDiscardsParts() {
        origin.slow = true
        val id = start("changed")
        partial(id)
        main { manager.pause(id) }
        await(id, Paused)
        origin.file.fill(71.toByte())
        origin.version++
        origin.slow = false
        main { manager.resume(id) }
        complete(id, 4)
        origin.slow = true
        val cancelled = start("stopped")
        partial(cancelled)
        val waiting = start("waiting")
        assertEquals(Queued, manager.items.value.single { it.id == waiting }.state)
        main { manager.remove(waiting); manager.remove(cancelled) }
        M0TestSupport.waitUntil("parts and records removed") { !directory(cancelled).exists() && !directory(waiting).exists() }
        assertTrue(manager.items.value.none { it.id in setOf(cancelled, waiting) })
    }

    @Test
    fun failureIsRetryableAndInvalidNamesNeverEscapeDownloads() {
        val offered = DownloadRequest.create(origin.url("data.bin"), "attachment; filename*=UTF-8''..%2F%E6%B5%B7%E5%B2%B8.bin")
        assertEquals("海岸.bin", offered?.name)
        assertEquals("file.bin", DownloadRequest.create(origin.url("x"), "attachment; filename=\"..\\file.bin\"")?.name)
        for (url in listOf("file:///data/example", "content://example", "blob:http://example/1", "https://user@example.test/file", "http:///file")) {
            assertNull(DownloadRequest.create(url))
        }
        origin.unavailable = true
        val id = start("retry")
        val failed = await(id, Failed)
        assertNull(failed.uri)
        assertTrue(failed.error.orEmpty().contains("503"))
        origin.unavailable = false
        main { manager.resume(id) }
        complete(id, 4)
    }

    @Test
    fun privateTransfersAreSessionScopedAndOnlyFinishedFilesSurvive() {
        val session = UUID.randomUUID().toString()
        val delivered = complete(start("private", session = session), 4)
        assertFalse(File(directory(delivered.id), "task.json").exists())
        origin.slow = true
        val id = start("private-again", session = session)
        partial(id)
        assertTrue(directory(id).listFiles().isNullOrEmpty())
        assertFalse(manager.items.value.filter { it.session == null }.any { it.id == id })
        main { manager.endPrivateSession(session) }
        M0TestSupport.waitUntil("private queue removed") { !directory(id).exists() && !directory(delivered.id).exists() }
        assertTrue(manager.items.value.none { it.session == session })
        assertArrayEquals(origin.file, resolver.openInputStream(delivered.uri!!)!!.use { it.readBytes() })
    }

    @Test
    fun recreationKeepsPrivateCheckpointAndFinishingDiscardsOnlyPrivateWork() {
        val session = UUID.randomUUID().toString()
        origin.slow = true
        val id = start("private-recreation", session = session)
        partial(id)
        main { manager.pause(id) }
        val saved = await(id, Paused).progress.bytes
        val normal = start("normal-recreation")
        partial(normal)
        main { manager.pause(normal) }
        await(normal, Paused)
        rule.activityRule.scenario.recreate()
        M0TestSupport.waitUntil("reattached to the real browser") {
            main { rule.activity.isRealBridgeReadyForTest() && rule.activity.hasWindowFocus() }
        }
        assertEquals(saved, await(id, Paused).progress.bytes)
        rule.activityRule.scenario.close()
        M0TestSupport.waitUntil("private checkpoint discarded on exit") {
            manager.items.value.none { it.id == id } && !directory(id).exists()
        }
        assertTrue(await(normal, Paused).progress.bytes > 0L)
        assertTrue(File(directory(normal), "task.json").exists())
    }

    @Test
    fun closingLastPrivateTabCancelsOnlyItsOwnSession() {
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)) return
        val tab = main { host.openTab(1, true) }.also(tabs::add)
        val session = main { requireNotNull(host.getViewInstance(tab)?.sessionId) }
        origin.slow = true
        val id = start("private-tab", session = session)
        partial(id)
        val normal = start("other")
        origin.slow = false
        main { host.closeTab(tab) }
        M0TestSupport.waitUntil("private task gone") { manager.items.value.none { it.id == id } && !directory(id).exists() }
        complete(normal, 4)
    }

    @Test
    fun normalDownloadSurvivesRendererLossOnlyUntilTheTabOrNavigationChanges() {
        val before = manager.items.value.map { it.id }.toSet()
        fun offerAndLoseRenderer(): String {
            val tab = main { host.openTab(0, true) }.also(tabs::add)
            main { host.submitAddressInput(tab, origin.url("renderer.bin")) }
            rule.waitUntil(15_000L) { rule.onAllNodesWithTag("download_prompt").fetchSemanticsNodes().size == 1 }
            click("download_minus")
            main {
                if (host.getViewInstance(tab) != null) host.handleRendererGoneForTest(tab)
                assertNull(host.getViewInstance(tab))
            }
            rule.onNodeWithTag("download_count").assertIsDisplayed().assertTextEquals("3")
            assertEquals(0, origin.probes.get())
            assertEquals(before, manager.items.value.map { it.id }.toSet())
            return tab
        }
        val first = offerAndLoseRenderer()
        main { host.submitAddressInput(first, origin.url("login")) }
        rule.onNodeWithTag("download_prompt").assertDoesNotExist()
        offerAndLoseRenderer()
        main { host.selectTab(first) }
        rule.onNodeWithTag("download_prompt").assertDoesNotExist()
        offerAndLoseRenderer()
        click("download_confirm")
        M0TestSupport.waitUntil("explicitly confirmed attachment") { manager.items.value.any { it.id !in before } }
        val id = manager.items.value.single { it.id !in before }.id.also(created::add)
        complete(id, 3)
    }

    @Test
    fun webViewRequiresExplicitConsentAndExposesWorkingControls() {
        val tab = main { host.openTab(0, true) }.also(tabs::add)
        fun offer(path: String) {
            main { host.submitAddressInput(tab, origin.url(path)) }
            rule.waitUntil(15_000L) { rule.onAllNodesWithTag("download_prompt").fetchSemanticsNodes().size == 1 }
            rule.onNodeWithTag("download_prompt").assertIsDisplayed()
            assertFalse(host.currentSnapshot().tabs.single { it.tabId == tab }.loading)
        }
        val before = manager.items.value.map { it.id }.toSet()
        offer("decline")
        click("download_decline")
        assertEquals(before, manager.items.value.map { it.id }.toSet())
        assertEquals(0, origin.probes.get())
        offer("confirm")
        capture("download_prompt", "01-confirm")
        click("download_minus")
        rule.onNodeWithTag("download_count").assertTextEquals("3")
        origin.slow = true
        click("download_confirm")
        M0TestSupport.waitUntil("download started") { manager.items.value.any { it.id !in before } }
        val id = manager.items.value.single { it.id !in before }.id.also(created::add)
        partial(id)
        click("download_shortcut")
        rule.onNodeWithTag("download_pause").assertIsDisplayed()
        capture("downloads_panel", "02-progress")
        click("download_pause")
        await(id, Paused)
        capture("downloads_panel", "03-paused")
        origin.slow = false
        click("download_resume")
        val item = complete(id, 3)
        rule.waitForIdle()
        capture("downloads_panel", "04-completed")
        click("download_done")
        click("address_bar")
        rule.onNodeWithTag("download_shortcut").assertDoesNotExist()
        click("cancel_edit")
        click("download_shortcut")
        rule.onNodeWithTag("download_row").performTouchInput { swipeLeft() }
        rule.waitUntil(8_000L) { manager.items.value.none { it.id == id } }
        assertArrayEquals(origin.file, resolver.openInputStream(item.uri!!)!!.use { it.readBytes() })
        click("download_done")
        click("page_menu")
        click("menu_downloads")
        click("download_settings")
        capture("downloads_panel", "05-settings")
        click("download_done")
    }
}
