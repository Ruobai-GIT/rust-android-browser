package dev.m0browser.test

import android.app.Application
import android.os.Bundle
import androidx.test.runner.AndroidJUnitRunner
import dev.m0browser.browser.OwnershipCleanupState
import androidx.webkit.ProfileStore
import androidx.webkit.WebViewCompat
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import java.io.File
import java.io.FileOutputStream

/**
 * Harness invoked ONLY via `adb shell am instrument ... dev.m0browser.test/dev.m0browser.test.Round2RealDeathRunner`.
 * Phase 1 prepares state and BLOCKS; the external shell script (adb shell) kills the real host PID with `kill -9`.
 * Phase 2 runs in a brand-new OS process and verifies recovery and isolation.
 */
class Round2RealDeathRunner : AndroidJUnitRunner() {
    private var argsBundle: Bundle? = null

    override fun onCreate(arguments: Bundle?) {
        argsBundle = arguments
        super.onCreate(arguments)
    }

    override fun onStart() {
        val args = argsBundle ?: return super.onStart()
        val phase = args.getString("phase")
        if (phase != "1" && phase != "2" && phase != "renderer_prep" && phase != "renderer_hold" && phase != "renderer_verify" && phase != "renderer_verify_live") {
            return super.onStart()
        }
        Thread {
            val out = Bundle()
            try {
                val t = Round2ProcessDeathTest()
                when (phase) {
                    "1" -> {
                        t.runMainKillPhase1Prepare()
                        out.putString("stream", "PHASE1_READY_FOR_EXTERNAL_SIGKILL\n")
                        sendStatus(2, out)
                        Thread.sleep(90_000L)
                        val err = Bundle().apply { putString("stream", "FAIL: external SIGKILL did not arrive within 90s\n") }
                        finish(-1, err)
                    }
                    "2" -> {
                        t.runMainKillPhase2Verify()
                        out.putString("stream", "\nOK (round2_external_sigkill_phase2_verified)\n")
                        finish(0, out)
                    }
                    "renderer_prep" -> {
                        t.runRendererKillPhasePrepare()
                        out.putString("stream", "\nOK (renderer_prep_window_completed_without_host_death)\n")
                        finish(0, out)
                    }
                    "renderer_hold" -> {
                        t.runRendererKillPhasePrepare()
                        out.putString("stream", "RENDERER_HOLD_READY_FOR_EXTERNAL_KILL\n")
                        sendStatus(2, out)
                        val evFile = java.io.File(
                            // Same targetContext external dir as reportDir() and scripts/run_external_death_tests.sh.
                            androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().targetContext.getExternalFilesDir(null),
                            "m0-reports/round2_renderer_kill_result.json"
                        )
                        val deadline = System.currentTimeMillis() + 60_000L
                        var ready = false
                        while (System.currentTimeMillis() < deadline) {
                            if (evFile.exists()) {
                                val txt = try { evFile.readText() } catch (_: Throwable) { "" }
                                if (txt.contains("externalVerdict") && txt.contains("killedRendererPids")) {
                                    ready = true
                                    break
                                }
                            }
                            Thread.sleep(250L)
                        }
                        if (!ready) {
                            val err = Bundle().apply { putString("stream", "FAIL: external renderer kill evidence did not arrive within 60s\n") }
                            finish(-1, err)
                        } else {
                            Thread.sleep(500L) // Let OS reap zombie renderer entries before checking /proc.
                            t.runRendererKillPhaseVerifyLive()
                            out.putString("stream", "\nOK (round2_renderer_kill_isolated_from_host)\n")
                            finish(0, out)
                        }
                    }
                    "renderer_verify_live" -> {
                        t.runRendererKillPhaseVerifyLive()
                        out.putString("stream", "\nOK (round2_renderer_kill_isolated_from_host)\n")
                        // finish(0) stops the target process, so it runs strictly AFTER live-host assertions passed.
                        finish(0, out)
                    }
                    "renderer_verify" -> {
                        t.runRendererKillPhaseVerify()
                        out.putString("stream", "\nOK (round2_renderer_kill_isolated_from_host)\n")
                        finish(0, out)
                    }
                }
            } catch (t: Throwable) {
                val sw = java.io.StringWriter()
                t.printStackTrace(java.io.PrintWriter(sw))
                out.putString("stream", "\nFAIL: ${t.javaClass.simpleName}: ${t.message}\n$sw\n")
                finish(-1, out)
            }
        }.start()
    }
}

class Round2ProcessDeathTest {
    private fun reportDir(): File = File(
        // MUST match scripts/run_external_death_tests.sh DEVICE_REPORTS:
        // targetContext == dev.m0browser -> /sdcard/Android/data/dev.m0browser/files/m0-reports
        androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().targetContext.getExternalFilesDir(null),
        "m0-reports",
    ).apply { mkdirs() }

    private fun writeExternalReport(name: String, json: String) {
        val f = File(reportDir(), name)
        val tmp = File(f.parentFile, "$name.tmp")
        FileOutputStream(tmp, false).use { fos ->
            fos.write(json.toByteArray(Charsets.UTF_8))
            fos.fd.sync()
        }
        if (!tmp.renameTo(f)) {
            f.writeText(json)
        }
        android.util.Log.i("M0DeviceInfo", json.replace("\n", ""))
    }

    private fun listWebViewDirsSnapshot(): JSONObject {
        val ctx = M0TestSupport.context()
        val dataDir = File(ctx.applicationInfo.dataDir)
        val appWebview = File(dataDir, "app_webview")
        val arr = JSONArray()
        val children = appWebview.listFiles()?.sortedBy { it.name }.orEmpty()
        // Also report root-level entries because WebView 74 (no MULTI_PROFILE) stores Default directly
        // inside app_webview/ without a "Default/" subdirectory.
        val rootEntries = children.map { it.name }
        children.forEach { f ->
            if (f.isDirectory && (f.name == "Default" || f.name.startsWith("Profile "))) {
                val sub = f.list()?.sorted()?.take(30) ?: emptyList()
                arr.put(JSONObject().put("name", f.name).put("entriesCount", f.list()?.size ?: 0).put("sampleEntries", JSONArray(sub)))
            }
        }
        return JSONObject()
            .put("rootEntriesCount", children.size)
            .put("rootEntries", JSONArray(rootEntries))
            .put("dirs", arr)
    }

    private fun processNameOfSelf(): String = Application.getProcessName() ?: "unknown"

    fun runMainKillPhase1Prepare() {
        val pcApp = M0TestSupport.app().ensureProfileController()
        val multiSupported = pcApp.isFeatureSupportedNow()
        if (multiSupported) {
            M0TestSupport.runOnMainSync {
                pcApp.closeAllPrivateSessions({}, {})
            }
        }

        val (activity, host) = M0TestSupport.createHostOnly(pcApp)
        val normalId = M0TestSupport.runOnMainSyncReturn { host.openTab(0, true) }
        M0TestSupport.loadUrlBlocking(host, normalId, M0TestSupport.ISOLATION_URL)
        assertTrue("Normal durable marker write must complete", writeDurableMarkers(host, normalId, "MAIN_KILL_NORMAL_KEEP"))

        val pid = android.os.Process.myPid()
        val procName = processNameOfSelf()
        assertEquals("M0Application process must be main package process", activity.packageName, procName)

        if (!multiSupported) {
            M0TestSupport.runOnMainSync { host.selectTab(normalId) }
            val bridge = M0TestSupport.app().getBrowserBridgeBlocking()
            bridge.saveBookmark(normalId)
            // Allow Chromium async DOM storage / cookie / pref persistence workers to drain to disk BEFORE
            // publishing readyForExternalKill=true so the external shell kills a fully-persisted state.
            Thread.sleep(3_000L)
            val report = JSONObject().apply {
                put("scenario", "round2_main_kill_phase1_prepared")
                put("pid", pid)
                put("processName", procName)
                put("multiProfileSupported", false)
                put("dirsBeforeKill", listWebViewDirsSnapshot())
                put("readyForExternalKill", true)
            }
            writeExternalReport("round2_main_kill_phase1.json", report.toString(2))
            return
        }

        val secretTokenA = "PRIV_URL_SECRET_${java.util.UUID.randomUUID().toString().replace("-", "")}"
        val secretTokenB = "PRIV_URL_SECRET_${java.util.UUID.randomUUID().toString().replace("-", "")}"
        val privA = M0TestSupport.runOnMainSyncReturn { host.openTab(1, selectNew = true, sessionGroupId = "kill-group-A") }
        val profA = M0TestSupport.runOnMainSyncReturn { pcApp.profileNameForTab(privA) }!!
        M0TestSupport.loadUrlBlocking(host, privA, "${M0TestSupport.ORIGIN}/test/p6.html?secret=$secretTokenA")
        assertTrue("Private A durable write", writeDurableMarkers(host, privA, "SECRET_PRIVATE_A_MAIN_KILL"))

        val privB = M0TestSupport.runOnMainSyncReturn { host.openTab(1, selectNew = true, sessionGroupId = "kill-group-B") }
        val profB = M0TestSupport.runOnMainSyncReturn { pcApp.profileNameForTab(privB) }!!
        assertNotEquals(profA, profB)
        M0TestSupport.loadUrlBlocking(host, privB, "${M0TestSupport.ORIGIN}/test/p7.html?secret=$secretTokenB")
        assertTrue("Private B durable write", writeDurableMarkers(host, privB, "SECRET_PRIVATE_B_MAIN_KILL"))

        M0TestSupport.runOnMainSync { host.selectTab(normalId) }
        val bridge = M0TestSupport.app().getBrowserBridgeBlocking()
        bridge.saveBookmark(normalId)

        // Let Chromium DOM storage / cookie / pref_store background writers commit to disk before we signal
        // readiness to the external kill harness. SIGKILL itself is still delivered by the external shell.
        Thread.sleep(3_000L)

        val recA = pcApp.ownershipStoreForInspection().getRecord(profA)
        val recB = pcApp.ownershipStoreForInspection().getRecord(profB)
        assertNotNull(recA)
        assertNotNull(recB)

        val report = JSONObject().apply {
            put("scenario", "round2_main_kill_phase1_prepared")
            put("multiProfileSupported", true)
            put("pid", pid)
            put("processName", procName)
            put("orphanProfileNameA", profA)
            put("orphanProfileNameB", profB)
            put("sessionUuidA", recA!!.sessionUuid)
            put("sessionUuidB", recB!!.sessionUuid)
            put("secretUrlTokenA", secretTokenA)
            put("secretUrlTokenB", secretTokenB)
            put("mappingA", recA.relativeDirectoryMapping ?: JSONObject.NULL)
            put("mappingB", recB.relativeDirectoryMapping ?: JSONObject.NULL)
            put("cleanupStateABeforeKill", recA.cleanupState.name)
            put("cleanupStateBBeforeKill", recB.cleanupState.name)
            put("dirsBeforeKill", listWebViewDirsSnapshot())
            put("readyForExternalKill", true)
        }
        writeExternalReport("round2_main_kill_phase1.json", report.toString(2))
        M0TestSupport.writeDeviceInfo(
            mapOf("scenario" to "round2_main_kill_phase1_ready", "recordedPid" to pid, "processName" to procName)
        )
    }

    fun runMainKillPhase2Verify() {
        val phase1File = File(reportDir(), "round2_main_kill_phase1.json")
        assertTrue("Phase 1 report must exist on external storage", phase1File.exists())
        val p1 = JSONObject(phase1File.readText())
        val multiSupportedPhase1 = p1.optBoolean("multiProfileSupported", true)
        val oldPid = p1.getInt("pid")
        val oldProcName = p1.getString("processName")
        val profA = p1.optString("orphanProfileNameA", "")
        val profB = p1.optString("orphanProfileNameB", "")
        val secretTokenA = p1.optString("secretUrlTokenA", "SECRET_PRIVATE_A_NEVER_IN_URL")
        val secretTokenB = p1.optString("secretUrlTokenB", "SECRET_PRIVATE_B_NEVER_IN_URL")

        val newPid = android.os.Process.myPid()
        assertNotEquals("Cold start must be a new OS process PID", oldPid, newPid)
        assertFalse("Old PID must not exist in /proc anymore", File("/proc/$oldPid").exists())
        assertEquals(oldProcName, processNameOfSelf())

        val pc = M0TestSupport.app().ensureProfileController()
        M0TestSupport.runOnMainSync { pc.cleanupOrphanedProfilesOnStartup() }

        if (multiSupportedPhase1 && pc.isFeatureSupportedNow()) {
            M0TestSupport.waitUntil("old orphan profiles removed from ProfileStore registry", 20_000) {
                val names = M0TestSupport.runOnMainSyncReturn { ProfileStore.getInstance().getAllProfileNames() }
                !names.contains(profA) && !names.contains(profB)
            }
        }
        val recA = if (multiSupportedPhase1) pc.ownershipStoreForInspection().getRecord(profA) else null
        val recB = if (multiSupportedPhase1) pc.ownershipStoreForInspection().getRecord(profB) else null
        val p1DirsObj = p1.optJSONObject("dirsBeforeKill")
        val preExistingDirNames = mutableSetOf<String>()
        if (p1DirsObj != null) {
            val rArr = p1DirsObj.optJSONArray("rootEntries")
            if (rArr != null) for (i in 0 until rArr.length()) preExistingDirNames.add(rArr.getString(i))
            val dArr = p1DirsObj.optJSONArray("dirs")
            if (dArr != null) for (i in 0 until dArr.length()) preExistingDirNames.add(dArr.getJSONObject(i).getString("name"))
        }
        val mappingA = p1.optString("mappingA", "").takeIf { it.isNotBlank() && it != "null" && it != "Default" }
        val mappingB = p1.optString("mappingB", "").takeIf { it.isNotBlank() && it != "null" && it != "Default" }
        val dataDirRoot = File(M0TestSupport.context().applicationInfo.dataDir)
        val appWebViewRoot = File(dataDirRoot, "app_webview")
        val wvCacheRoot = File(M0TestSupport.context().cacheDir, "WebView")

        if (multiSupportedPhase1) {
            assertNotNull("Ownership record for A must be preserved for audit/recovery", recA)
            assertNotNull("Ownership record for B must be preserved for audit/recovery", recB)
            assertNotEquals("Ownership record A must not remain ACTIVE after process death", OwnershipCleanupState.ACTIVE, recA!!.cleanupState)
            assertNotEquals("Ownership record B must not remain ACTIVE after process death", OwnershipCleanupState.ACTIVE, recB!!.cleanupState)
        }
        // HARD physical assertions BEFORE any new private session is opened:
        // any orphan directory whose ownership is NOT sticky OWNERSHIP_UNKNOWN and whose mapping was
        // proven at creation time MUST be physically absent from both app_webview and cache/WebView.
        if (multiSupportedPhase1) {
            val curA = pc.ownershipStoreForInspection().getRecord(profA)
            val curB = pc.ownershipStoreForInspection().getRecord(profB)
            for ((label, mapping, rec) in listOf(Triple("A", mappingA, curA), Triple("B", mappingB, curB))) {
                if (mapping != null && rec != null && rec.cleanupState != OwnershipCleanupState.OWNERSHIP_UNKNOWN) {
                    assertFalse(
                        "Physical orphan storage dir $mapping for orphan $label MUST be reclaimed before new private session (state=${rec.cleanupState}, last=${rec.lastCleanupResult})",
                        File(appWebViewRoot, mapping).exists(),
                    )
                    assertFalse(
                        "Physical orphan cache dir $mapping for orphan $label MUST be reclaimed before new private session",
                        File(wvCacheRoot, mapping).exists(),
                    )
                    assertTrue(
                        "Ledger must record diskCleanupVerified=true after physical orphan $label cleanup",
                        rec.diskCleanupVerified,
                    )
                }
            }
        }
        // Capture ownership ledger states AND WebView directory inventory AFTER cleanup ran, but BEFORE
        // any new private session is opened in this cold-started process.
        val freshRecA = if (multiSupportedPhase1) pc.ownershipStoreForInspection().getRecord(profA) else null
        val freshRecB = if (multiSupportedPhase1) pc.ownershipStoreForInspection().getRecord(profB) else null
        val ledgerStatesAfterCleanup = JSONObject().apply {
            put("prefStoreStatusBeforeNewSession", dev.m0browser.browser.PrivateProfileJanitor.inspectPrefStore(appWebViewRoot).status)
            put("prefStoreInvalidReasonBeforeNewSession", dev.m0browser.browser.PrivateProfileJanitor.inspectPrefStore(appWebViewRoot).invalidReason ?: JSONObject.NULL)
            for ((label, name) in listOf("A" to profA, "B" to profB)) {
                if (name.isNotEmpty()) {
                    val r = pc.ownershipStoreForInspection().getRecord(name)
                    put("record$label", JSONObject().apply {
                        put("profileName", name)
                        put("cleanupState", r?.cleanupState?.name ?: "ABSENT")
                        put("lifecycleState", r?.lifecycleState?.name ?: "ABSENT")
                        put("mapping", r?.relativeDirectoryMapping ?: JSONObject.NULL)
                        put("historicalMapping", r?.historicalDirectoryMapping ?: JSONObject.NULL)
                        put("diskCleanupVerified", r?.diskCleanupVerified ?: false)
                        put("lastCleanupResult", r?.lastCleanupResult ?: "")
                    })
                }
            }
            put("phase1MappingA", mappingA ?: JSONObject.NULL)
            put("phase1MappingB", mappingB ?: JSONObject.NULL)
            put("phase1MappingAExistsAfterCleanup", mappingA?.let { File(appWebViewRoot, it).exists() } ?: JSONObject.NULL)
            put("phase1MappingBExistsAfterCleanup", mappingB?.let { File(appWebViewRoot, it).exists() } ?: JSONObject.NULL)
            put("webViewDirsAfterCleanupBeforeNewPrivate", listWebViewDirsSnapshot())
            put("orphanARegistryAbsentAtCapture", if (multiSupportedPhase1) M0TestSupport.runOnMainSyncReturn {
                !ProfileStore.getInstance().getAllProfileNames().contains(profA)
            } else JSONObject.NULL)
            put("orphanBRegistryAbsentAtCapture", if (multiSupportedPhase1) M0TestSupport.runOnMainSyncReturn {
                !ProfileStore.getInstance().getAllProfileNames().contains(profB)
            } else JSONObject.NULL)
        }

        val (_, host) = M0TestSupport.createHostOnly(pc)
        try {
            val normalTab = M0TestSupport.runOnMainSyncReturn { host.openTab(0, true) }
            M0TestSupport.loadUrlBlocking(host, normalTab, M0TestSupport.ISOLATION_URL)
            val normalMarkers = M0TestSupport.readMarkersJson(host, normalTab)
            assertTrue("Normal cookie/ls/idb/cache must survive SIGKILL: $normalMarkers", normalMarkers.contains("MAIN_KILL_NORMAL_KEEP"))
            val bridge = M0TestSupport.app().getBrowserBridgeBlocking()
            assertTrue("Normal bookmark persisted in SQLite", bridge.listBookmarks("isolation.html", null, 50u).items.isNotEmpty())

            if (multiSupportedPhase1 && pc.isFeatureSupportedNow()) {
                val dirsImmediatelyBeforeNewSession = appWebViewRoot.listFiles { f -> f.name.startsWith("Profile ") }?.map { it.name }?.toSet() ?: emptySet()
                val privC = M0TestSupport.runOnMainSyncReturn { host.openTab(1, true, sessionGroupId = "kill-group-C") }
                val profC = M0TestSupport.runOnMainSyncReturn { pc.profileNameForTab(privC) }!!
                assertTrue(profC != profA && profC != profB)
                val recC = pc.ownershipStoreForInspection().getRecord(profC)
                assertNotNull("New private session C must have ledger record", recC)
                val mappingC = recC!!.relativeDirectoryMapping
                assertNotNull("New private session C must have confirmed directory mapping", mappingC)
                assertFalse(
                    "New private session C directory $mappingC must be newly created by its own setProfile (already on disk right before openTab: $dirsImmediatelyBeforeNewSession)",
                    mappingC in dirsImmediatelyBeforeNewSession,
                )
                ledgerStatesAfterCleanup.put("phase1DirsBeforeKill", JSONArray(preExistingDirNames.sorted()))
                ledgerStatesAfterCleanup.put("dirsImmediatelyBeforeSessionC", JSONArray(dirsImmediatelyBeforeNewSession.sorted()))
                val nativeProfC = M0TestSupport.runOnMainSyncReturn {
                    val wv = host.getViewInstance(privC)!!.webView
                    WebViewCompat.getProfile(wv).name
                }
                assertEquals("WebView native profile must match session C profile name", profC, nativeProfC)
                M0TestSupport.loadUrlBlocking(host, privC, M0TestSupport.ISOLATION_URL)
                val mC = M0TestSupport.readMarkersJson(host, privC)
                for (tok in listOf("SECRET_PRIVATE_A_MAIN_KILL", "SECRET_PRIVATE_B_MAIN_KILL", "MAIN_KILL_NORMAL_KEEP")) {
                    assertFalse("New private session must not inherit marker $tok: $mC", mC.contains(tok))
                }
                ledgerStatesAfterCleanup.put("sessionCMapping", mappingC)
                ledgerStatesAfterCleanup.put("sessionCNativeProfileVerified", nativeProfC == profC)
            }

            val bridge2 = M0TestSupport.app().getBrowserBridgeBlocking()
            val visits = bridge2.listVisits("", null, 500u).items
            assertTrue(
                "SQLite visits must never contain private secret URL tokens",
                visits.none {
                    it.url.contains(secretTokenA) || it.url.contains(secretTokenB) ||
                        it.title.contains("SECRET_PRIVATE") || it.url.contains("SECRET_PRIVATE")
                }
            )
            assertTrue(
                "Explicit query for private URL secret token must return zero rows",
                bridge2.listVisits(secretTokenA, null, 50u).items.isEmpty() &&
                    bridge2.listVisits(secretTokenB, null, 50u).items.isEmpty()
            )

            val report = JSONObject().apply {
                put("scenario", "round2_main_kill_phase2_verified")
                put("oldPid", oldPid)
                put("newPid", newPid)
                put("processName", processNameOfSelf())
                put("normalDataSurvived", true)
                put("oldPrivateAbsent", true)
                put("orphanProfileNameA", profA)
                put("orphanProfileNameB", profB)
                put("cleanupStateAAfter", freshRecA?.cleanupState?.name ?: "N/A_NO_MULTI_PROFILE")
                put("cleanupStateBAfter", freshRecB?.cleanupState?.name ?: "N/A_NO_MULTI_PROFILE")
                put("multiProfileSupported", multiSupportedPhase1)
                put("dirsBeforeKillFromPhase1", p1.optJSONObject("dirsBeforeKill") ?: JSONObject())
                put("postCleanupPreNewSessionSnapshot", ledgerStatesAfterCleanup)
                put("dirsAfterColdStartIncludingNewPrivateTab", listWebViewDirsSnapshot())
                put("result", "PASS")
            }
            writeExternalReport("round2_main_kill_phase2_result.json", report.toString(2))
        } finally {
            M0TestSupport.runOnMainSync { M0TestSupport.teardownHost(host) }
        }
    }

    fun runRendererKillPhasePrepare() {
        val pc = M0TestSupport.app().ensureProfileController()
        val (_, host) = M0TestSupport.createHostOnly(pc)
        val normalTab = M0TestSupport.runOnMainSyncReturn { host.openTab(0, true) }
        M0TestSupport.loadUrlBlocking(host, normalTab, "https://appassets.androidplatform.net/test/p9.html")
        M0TestSupport.writeMarkersJson(host, normalTab, "RENDERER_KILL_NORMAL")
        M0TestSupport.runOnMainSync {
            try { android.webkit.CookieManager.getInstance().flush() } catch (_: Throwable) {}
        }
        val pid = android.os.Process.myPid()
        M0TestSupport.runOnMainSync { host.selectTab(normalTab) }
        Thread.sleep(800L) // Allow renderer process to be spawned and stay warm with a visible active tab.
        writeExternalReport(
            "round2_renderer_kill_prep.json",
            JSONObject().put("scenario", "round2_renderer_kill_prep")
                .put("hostPid", pid).put("processName", processNameOfSelf())
                .put("tabId", normalTab)
                .put("normalMarker", "RENDERER_KILL_NORMAL")
                .put("windowReady", true)
                .put("rendererPidsFromActivityManager", org.json.JSONArray(discoverRendererPids(pid)))
                .toString()
        )
    }

    private fun discoverRendererPids(hostPid: Int): List<Int> {
        val am = M0TestSupport.context().getSystemService(android.app.ActivityManager::class.java)
        val out = sortedSetOf<Int>()
        runCatching {
            for (p in am.runningAppProcesses.orEmpty()) {
                if (p.pid != hostPid && p.pid > 0 && (p.processName.contains("sandboxed_process") || p.processName.contains("SandboxedProcess"))) {
                    out.add(p.pid)
                }
            }
        }
        return out.toList()
    }

    fun runRendererKillPhaseVerifyLive() {
        val prepFile = File(reportDir(), "round2_renderer_kill_prep.json")
        assertTrue("Renderer prep JSON must exist", prepFile.exists())
        val prep = JSONObject(prepFile.readText())
        val expectedHostPid = prep.getInt("hostPid")
        val tabId = prep.getString("tabId")
        val normalCookieMarker = prep.optString("normalMarker", "RENDERER_KILL_NORMAL")
        val selfPidNow = android.os.Process.myPid()
        assertEquals("Host PID must be identical before and after renderer SIGKILL", expectedHostPid, selfPidNow)
        assertEquals(prep.getString("processName"), processNameOfSelf())

        val evFile = File(reportDir(), "round2_renderer_kill_result.json")
        assertTrue("External kill evidence must exist before live verify", evFile.exists())
        val ev = JSONObject(evFile.readText())
        assertEquals("PASS", ev.getString("externalVerdict"))
        assertEquals(expectedHostPid, ev.getInt("hostPid"))
        val arr = ev.getJSONArray("killedRendererPids")
        assertTrue("At least one renderer PID must have been killed", arr.length() >= 1)
        for (i in 0 until arr.length()) {
            val rpid = arr.getInt(i)
            assertTrue("Killed renderer PID must not be host PID", rpid != selfPidNow)
            assertFalse("Killed renderer /proc/$rpid must be gone (verified from live host process)", File("/proc/$rpid").exists())
        }

        // Normal storage in surviving host process must still hold the marker written before renderer kill.
        // Chromium <= M80-ish / WebView 74 (no MULTI_PROFILE) stores Default Profile directly under app_webview/,
        // whereas newer WebView versions use app_webview/Default/. Accept either real layout, require Cookies file,
        // AND verify through a brand-new WebView + renderer in the surviving host process that normal data is readable.
        val rootWvDir = File(M0TestSupport.context().applicationInfo.dataDir, "app_webview")
        val defaultDir = File(rootWvDir, "Default").takeIf { it.isDirectory } ?: rootWvDir
        assertTrue("WebView Default data root directory must still exist after renderer kill", defaultDir.isDirectory)
        assertTrue("Default Cookies database file must still exist after renderer kill", File(defaultDir, "Cookies").exists())
        val box = arrayOfNulls<String>(1)
        val verifyActivity = M0TestSupport.app().pendingActivity ?: M0TestSupport.launchReadyActivity()
        val verifyWv = M0TestSupport.runOnMainSyncReturn {
            val act = verifyActivity
            val w = android.webkit.WebView(act)
            w.settings.javaScriptEnabled = true
            w.settings.domStorageEnabled = true
            w.settings.databaseEnabled = true
            val assetLoader = androidx.webkit.WebViewAssetLoader.Builder()
                .addPathHandler("/test/", androidx.webkit.WebViewAssetLoader.PathHandler { path ->
                    dev.m0browser.browser.TestPages.response(path)
                })
                .build()
            w.webViewClient = object : android.webkit.WebViewClient() {
                override fun shouldInterceptRequest(
                    view: android.webkit.WebView,
                    request: android.webkit.WebResourceRequest,
                ): android.webkit.WebResourceResponse? = assetLoader.shouldInterceptRequest(request.url)
            }
            val rootView = act.window.decorView.findViewById(android.R.id.content) as android.view.ViewGroup
            rootView.addView(w)
            w.loadUrl("https://appassets.androidplatform.net/test/p9.html")
            w
        }
        try {
            val readDeadline = android.os.SystemClock.uptimeMillis() + 15_000L
            var jsVal = ""
            while (android.os.SystemClock.uptimeMillis() < readDeadline) {
                val latch = java.util.concurrent.CountDownLatch(1)
                M0TestSupport.runOnMainSync {
                    verifyWv.evaluateJavascript(
                        "JSON.stringify({origin: location.origin, url: location.href, cookie: document.cookie, ls: localStorage.getItem('m0_marker')})"
                    ) { v -> jsVal = v.orEmpty(); latch.countDown() }
                }
                latch.await(2, java.util.concurrent.TimeUnit.SECONDS)
                val raw = runCatching { org.json.JSONTokener(jsVal).nextValue() as? String }.getOrNull().orEmpty()
                val parsed = runCatching { JSONObject(raw) }.getOrNull()
                if (parsed != null && parsed.optString("origin") == "https://appassets.androidplatform.net" &&
                    parsed.optString("cookie").contains(normalCookieMarker) &&
                    parsed.optString("ls") == normalCookieMarker
                ) {
                    box[0] = jsVal
                    break
                }
                Thread.sleep(250L)
            }
            assertTrue("Fresh WebView in surviving host must read normal cookie AND localStorage after renderer SIGKILL (got $jsVal)",
                box[0] != null)
        } finally {
            M0TestSupport.runOnMainSync {
                (verifyWv.parent as? android.view.ViewGroup)?.removeView(verifyWv)
                verifyWv.destroy()
            }
        }
        val dirsNow = listWebViewDirsSnapshot()

        writeExternalReport(
            "round2_renderer_live_verify_result.json",
            JSONObject().apply {
                put("scenario", "round2_renderer_live_verify_result")
                put("hostPid", selfPidNow)
                put("processName", processNameOfSelf())
                put("rendererPidsVerifiedDeadInProc", arr.length())
                put("hostPidUnchanged", true)
                put("normalMarkerExpected", normalCookieMarker)
                put("defaultCookiesAtVerify", android.webkit.CookieManager.getInstance().getCookie(M0TestSupport.ORIGIN) ?: "")
                put("dirsAfterRendererKill", dirsNow)
                put("tabIdOriginallyOpened", tabId)
                put("result", "PASS")
            }.toString(2)
        )
        assertTrue("Normal cookie must survive renderer process death",
            (android.webkit.CookieManager.getInstance().getCookie(M0TestSupport.ORIGIN) ?: "").contains(normalCookieMarker))
    }

    fun runRendererKillPhaseVerify() {
        val f = File(reportDir(), "round2_renderer_kill_result.json")
        assertTrue("External shell must write renderer kill evidence", f.exists())
        val ev = JSONObject(f.readText())
        assertEquals("PASS", ev.getString("externalVerdict"))
        assertTrue("Host PID must be unchanged (renderer-only death)", ev.getBoolean("hostPidUnchanged"))
        assertTrue("At least one renderer PID was verified dead", ev.getInt("killedRendererCount") >= 1)
    }

    private fun pcSupported(): Boolean = M0TestSupport.app().ensureProfileController().isFeatureSupportedNow()

    /**
     * Distinguishes API call success vs write completion vs re-opened persistence:
     * IndexedDB waits for tx.oncomplete, closes DB, reopens and reads back;
     * Cache API writes and re-opens cache handle to match; localStorage read back; cookie is persistent + profile flush.
     */
    private fun writeDurableMarkers(host: dev.m0browser.browser.BrowserHost, tabId: String, value: String): Boolean {
        val res = M0TestSupport.evalJsAsyncBlocking(
            host, tabId,
            """
            const val = ${JSONObject.quote(value)};
            document.cookie = "m0_marker=" + val + "; path=/; max-age=3600; SameSite=Lax";
            localStorage.setItem("m0_marker", val);
            await new Promise((resolve, reject) => {
              const req = indexedDB.open("m0db", 1);
              req.onupgradeneeded = () => {
                const db = req.result;
                if (!db.objectStoreNames.contains("kv")) db.createObjectStore("kv");
              };
              req.onerror = () => reject(req.error);
              req.onsuccess = () => {
                const db = req.result;
                const tx = db.transaction("kv", "readwrite");
                tx.objectStore("kv").put(val, "m0");
                tx.oncomplete = () => {
                  db.close();
                  const req2 = indexedDB.open("m0db", 1);
                  req2.onsuccess = () => {
                    const db2 = req2.result;
                    const r = db2.transaction("kv", "readonly").objectStore("kv").get("m0");
                    r.onsuccess = () => {
                      db2.close();
                      if (r.result === val) resolve("idb_committed_and_reopened"); else reject("idb_mismatch");
                    };
                    r.onerror = () => reject("idb_reopen_get_err");
                  };
                  req2.onerror = () => reject("idb_reopen_err");
                };
                tx.onerror = () => reject(tx.error);
              };
            });
            const c = await caches.open("m0cache");
            await c.put("/cache-marker.txt", new Response(val));
            const c2 = await caches.open("m0cache");
            const hit = await c2.match("/cache-marker.txt");
            const txt = hit ? await hit.text() : "";
            if (txt !== val) throw new Error("cache_readback_mismatch");
            if (localStorage.getItem("m0_marker") !== val) throw new Error("ls_readback_mismatch");
            if (!document.cookie.includes("m0_marker=" + val)) throw new Error("cookie_readback_mismatch");
            return "committed_verified";
            """
        )
        M0TestSupport.runOnMainSync {
            val wv = host.getViewInstance(tabId)?.webView
            if (wv != null) {
                try { WebViewCompat.getProfile(wv).cookieManager.flush() } catch (_: Throwable) {}
            }
        }
        val decoded = M0TestSupport.decodeJsStringLiteral(res ?: "")
        return decoded == "committed_verified"
    }
}
