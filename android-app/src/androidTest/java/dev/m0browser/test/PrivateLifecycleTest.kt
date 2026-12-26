package dev.m0browser.test

import android.app.Instrumentation
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.webkit.ProfileStore
import androidx.webkit.WebViewFeature
import dev.m0browser.browser.PrivateSessionException
import dev.m0browser.browser.OwnershipCleanupState
import dev.m0browser.browser.OwnershipLifecycleState
import dev.m0browser.browser.ProfileController
import dev.m0browser.browser.core.BridgeException
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.lang.reflect.InvocationHandler
import java.lang.reflect.Method
import java.lang.reflect.Proxy

/**
 * T04:
 *  - kill process during private browsing, then cold-start verification (two am instrument invocations)
 *  - simulated deleteProfile failure -> queued for retry, name never reused, next startup cleans up
 *  - simulated missing MULTI_PROFILE -> refuse private, normal browsing & default cookies intact, no private footprint
 *  - cleanup must NEVER call getProfile/getOrCreateProfile (only getAllProfileNames + deleteProfile)
 */
@RunWith(AndroidJUnit4::class)
class PrivateLifecycleTest {
    private fun markerFile(): File = File(M0TestSupport.context().filesDir, "t04_kill_phase_marker.txt")
    private fun phase1RecordFile(): File = File(M0TestSupport.context().filesDir, "t04_phase1_complete.txt")
    private fun mappingsFile(): File = File(M0TestSupport.context().filesDir, "t04_kill_mappings.txt")

    /**
     * Phase 1 of T04 process-death test: write default-profile normal marker, open private session,
     * write private markers on test origin, record profile name to private filesDir, then kill process.
     * CI script intentionally ignores non-zero exit code from this invocation.
     */
    fun runPhase1KillProcessForTest() {
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)) {
            writeMarkerFile("SKIPPED_NO_MULTI_PROFILE", "")
            // Kill self anyway so CI behaves identically on API 29.
            android.os.Process.killProcess(android.os.Process.myPid())
            return
        }

        val pc = ProfileController.createForApp(M0TestSupport.context())
        M0TestSupport.runOnMainSync { pc.cleanupOrphanedProfilesOnStartup() }
        val (_, host) = M0TestSupport.createHostOnly(pc)

        val normalId = M0TestSupport.runOnMainSyncReturn { host.openTab(0, true) }
        M0TestSupport.loadUrlBlocking(host, normalId, M0TestSupport.ISOLATION_URL)
        M0TestSupport.writeMarkersJson(host, normalId, "T04_NORMAL_COOKIE_KEEP")

        // Also close an earlier private session A right before killing: on Chromium its loaded
        // instance stays alive until process exit, so closing A records it for cold-start cleanup
        // and persists the pending name synchronously. Phase 2 asserts A is physically removed.
        val closedPrivTab = M0TestSupport.runOnMainSyncReturn { host.openTab(1, true) }
        val closedProfileName = M0TestSupport.runOnMainSyncReturn { pc.profileNameForTab(closedPrivTab) }!!
        M0TestSupport.loadUrlBlocking(host, closedPrivTab, M0TestSupport.ISOLATION_URL)
        M0TestSupport.writeMarkersJson(host, closedPrivTab, "T04_CLOSED_PRIVATE_MARKER")
        M0TestSupport.runOnMainSync { host.closeTab(closedPrivTab) }
        assertFalse("In-use cold-start deferral must not pause new private session", pc.privateSessionPaused)

        val privTab = M0TestSupport.runOnMainSyncReturn { host.openTab(1, true) }
        val profileName = M0TestSupport.runOnMainSyncReturn { pc.profileNameForTab(privTab) }!!
        assertNotEquals(closedProfileName, profileName)
        M0TestSupport.loadUrlBlocking(host, privTab, M0TestSupport.ISOLATION_URL)
        M0TestSupport.writeMarkersJson(host, privTab, "T04_PRIVATE_SECRET_MARKER")

        // Confirm default-profile cookie manager does not have the private cookie.
        val defaultCookies = M0TestSupport.runOnMainSyncReturn {
            val cm = android.webkit.CookieManager.getInstance()
            val c = cm.getCookie(M0TestSupport.ORIGIN) ?: ""
            cm.flush()
            c
        }
        assertFalse("Private cookie must never enter default CookieManager", defaultCookies.contains("T04_PRIVATE_SECRET_MARKER"))
        assertTrue("Normal cookie must be set before killing", defaultCookies.contains("T04_NORMAL_COOKIE_KEEP"))

        // Record orphan profile name + private marker for phase 2 cold-start check.
        writeMarkerFile("KILL_READY", "$closedProfileName,$profileName")
        val closedMappingBeforeKill = pc.ownershipStoreForInspection().getRecord(closedProfileName)?.relativeDirectoryMapping.orEmpty()
        val orphanMappingBeforeKill = pc.ownershipStoreForInspection().getRecord(profileName)?.relativeDirectoryMapping.orEmpty()
        mappingsFile().writeText("$closedMappingBeforeKill,$orphanMappingBeforeKill")
        M0TestSupport.writeDeviceInfo(
            mapOf(
                "scenario" to "t04_kill_phase1",
                "orphan_profile_name" to profileName,
                "closed_deferred_profile_name" to closedProfileName,
                "private_tab_id" to privTab,
            )
        )

        // Give shared preferences / file fsync and profile disk writes a brief moment before SIGKILL-style kill.
        File(M0TestSupport.context().filesDir, "t04_profile_disk_hint.txt").writeText(profileName)
        java.io.FileOutputStream(markerFile(), true).use { fos ->
            fos.fd.sync()
        }
        assertTrue(markerFile().exists())
        android.os.Process.killProcess(android.os.Process.myPid())
    }

    /**
     * Phase 2 of T04: runs in a NEW process after phase 1 killed the app.
     * Verifies Application.onCreate startup cleanup removed orphan private profile, name never reused,
     * new private session starts empty, normal cookies preserved, and SQLite/tabs list has zero private markers.
     */
    fun runPhase2VerifyAfterColdStartForTest() {
        val recorded = readMarkerFile() ?: ""
        if (recorded == "SKIPPED_NO_MULTI_PROFILE") {
            assertFalse(WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE))
            return
        }
        assertTrue("Phase 1 must have run before phase 2 (got: $recorded)", recorded.startsWith("KILL_READY|"))
        val parts = recorded.substringAfter("|").split(",")
        val closedProfileName = parts[0]
        val oldProfileName = parts.last()

        // Ensure Application.onCreate startup cleanup (posted on main handler at process start) has run.
        val app = M0TestSupport.app()
        val pc = app.ensureProfileController()
        M0TestSupport.runOnMainSync {
            pc.cleanupOrphanedProfilesOnStartup()
        }
        M0TestSupport.waitUntil("old orphan and closed-deferred profiles removed from ProfileStore", timeoutMs = 20_000L) {
            val names = M0TestSupport.runOnMainSyncReturn { ProfileStore.getInstance().getAllProfileNames() }
            !names.contains(oldProfileName) && !names.contains(closedProfileName)
        }
        assertTrue("Cold-start cleanup must drain persisted pending names", oldProfileName !in pc.pendingNames && closedProfileName !in pc.pendingNames)
        val oldMappings = if (mappingsFile().exists()) mappingsFile().readText().split(",").map { it.trim() }.filter { it.startsWith("Profile ") } else emptyList()
        for (m in oldMappings) {
            assertFalse(
                "T04 physical orphan directory $m MUST be reclaimed after cold-start cleanup (not left on disk)",
                File(M0TestSupport.context().applicationInfo.dataDir, "app_webview/$m").exists(),
            )
            assertFalse(
                "T04 physical orphan cache directory $m MUST be reclaimed after cold-start cleanup",
                File(M0TestSupport.context().cacheDir, "WebView/$m").exists(),
            )
        }

        // Startup cleanup status must be honest (not "disk physically wiped").
        assertFalse(pc.statusState.label.contains("彻底擦除") || pc.statusState.label.contains("物理擦除"))

        // Normal cookies from before kill survived (default profile persisted).
        val (_, host) = M0TestSupport.createHostOnly(pc)
        try {
            val normalTab = M0TestSupport.runOnMainSyncReturn { host.openTab(0, true) }
            M0TestSupport.loadUrlBlocking(host, normalTab, M0TestSupport.ISOLATION_URL)
            val normalMarkers = M0TestSupport.readMarkersJson(host, normalTab)
            // The same marker also lives in localStorage, IndexedDB and Cache Storage.
            val cookieKept = org.json.JSONObject(normalMarkers).getString("cookie").split(';')
                .any { it.trim() == "m0_marker=T04_NORMAL_COOKIE_KEEP" }
            assertTrue("Default profile lost the normal cookie", cookieKept)

            // New private session B starts fresh and never uses old name.
            val dirsImmediatelyBeforeNewPriv = File(M0TestSupport.context().applicationInfo.dataDir, "app_webview")
                .listFiles { f -> f.name.startsWith("Profile ") }?.map { it.name }?.toSet() ?: emptySet()
            val newPrivTab = M0TestSupport.runOnMainSyncReturn { host.openTab(1, true) }
            val newProfileName = M0TestSupport.runOnMainSyncReturn { pc.profileNameForTab(newPrivTab) }!!
            assertNotEquals("Orphan profile name must NEVER be reused", oldProfileName, newProfileName)
            assertNotEquals("Closed profile name must NEVER be reused", closedProfileName, newProfileName)
            val newMapping = pc.ownershipStoreForInspection().getRecord(newProfileName)?.relativeDirectoryMapping
            assertNotNull("New private session after kill must have confirmed directory mapping", newMapping)
            assertFalse(
                "New private session mapping $newMapping must be newly created by its own setProfile (already on disk right before openTab: $dirsImmediatelyBeforeNewPriv)",
                newMapping in dirsImmediatelyBeforeNewPriv,
            )
            M0TestSupport.loadUrlBlocking(host, newPrivTab, M0TestSupport.ISOLATION_URL)
            val newPrivateMarkers = M0TestSupport.readMarkersJson(host, newPrivTab)
            assertFalse("New private session must NOT inherit orphan private cookies: $newPrivateMarkers", newPrivateMarkers.contains("T04_PRIVATE_SECRET_MARKER"))
            assertFalse("New private session must NOT inherit closed-session markers: $newPrivateMarkers", newPrivateMarkers.contains("T04_CLOSED_PRIVATE_MARKER"))
            assertFalse("New private localStorage/IDB/Cache must be empty: $newPrivateMarkers",
                newPrivateMarkers.contains("T04_NORMAL_COOKIE_KEEP") || newPrivateMarkers.contains("m0_marker=") || newPrivateMarkers.contains("value") || newPrivateMarkers.contains("MARKER"))

            // T04: app database, open normal tabs and SavedTabs contain NO private records.
            val bridge = app.getBrowserBridgeBlocking()
            val visits = bridge.listVisits("", null, 500u).items
            assertTrue("SQLite visit history must contain zero private markers", visits.none { it.url.contains("private") || it.title.contains("T04_PRIVATE_SECRET_MARKER") })
            val tabs = bridge.snapshot().tabs
            // Memory may hold the brand-new private tab we just opened (its live URL is in confirmedUrl),
            // but NO private tab may be restored from SQLite, and private tabs must never carry restore_url
            // or be written to the persistent snapshot store.
            assertTrue("No private tab may be restored from SQLite after process kill",
                tabs.filter { it.mode == 1u }.all { it.tabId == newPrivTab })
            assertTrue("Private tabs must never have a persisted restore_url",
                tabs.filter { it.mode == 1u }.all { it.restoreUrl == null })
            val privPersistErr = try {
                bridge.saveTabSnapshotNow(newPrivTab)
                null
            } catch (e: BridgeException) {
                e
            }
            assertTrue("Saving a private tab snapshot must be denied, got $privPersistErr", privPersistErr is BridgeException.PrivateWriteDenied)

            M0TestSupport.writeDeviceInfo(
                mapOf(
                    "scenario" to "t04_kill_phase2_verified",
                    "old_profile_name" to oldProfileName,
                    "new_profile_name" to newProfileName,
                    "normal_cookie_preserved" to cookieKept,
                    "normal_cookie_field_checked" to true,
                )
            )
        } finally {
            M0TestSupport.runOnMainSync {
                M0TestSupport.teardownHost(host)
            }
            markerFile().delete()
            mappingsFile().delete()
            File(M0TestSupport.context().filesDir, "t04_profile_disk_hint.txt").delete()
        }
    }

    /**
     * Round-2 Fail-Closed contract (replaces the unsafe baseline expectations which deleted untracked
     * Profile N directories, deleted pref_store and wiped non-ledger profiles):
     *  1) Without an ownership ledger, sweepOnColdStart(paths) deletes NOTHING (including untracked Profile 3 and pref_store).
     *  2) With a healthy ownership ledger AND valid verified pref_store:
     *     - owned, closed, mapping-confirmed orphan directory is physically removed;
     *     - Default cookies, non-private named profile (`work_named` -> Profile 7), unledgered Profile 3, and pref_store survive;
     *     - an ownership record without mapping (e.g. SIGKILL rollback mapping lost) is cleaned via ProfileStore.deleteProfile(name),
     *       never by guessing an unlisted Profile N directory.
     */
    @Test
    fun t04_coldStartJanitorRemovesOnlyOwnedProfilesAndNeverPrefStoreOrDefault() {
        val ctx = M0TestSupport.context()
        val root = File(ctx.cacheDir, "janitor_test_${System.nanoTime()}").apply { mkdirs() }
        val orphanLedgerDir = File(ctx.cacheDir, "janitor_ledger_${System.nanoTime()}").apply { mkdirs() }
        try {
            val wvData = File(root, "app_webview").apply { mkdirs() }
            val wvCache = File(root, "cache/WebView").apply { mkdirs() }
            val prefsDir = File(root, "shared_prefs").apply { mkdirs() }
            val paths = dev.m0browser.browser.PrivateProfileJanitor.Paths(wvData, wvCache, prefsDir)

            val defaultDir = File(wvData, "Default").apply { mkdirs() }
            File(defaultDir, "Cookies").writeText("T04_NORMAL_COOKIE_KEEP")
            val defaultCache = File(wvCache, "Default").apply { mkdirs() }
            File(defaultCache, "cache_data").writeText("normal-http-cache")
            File(prefsDir, "WebViewProfilePrefsDefault.xml").writeText("<map/>")
            File(prefsDir, "WebViewProfilePrefsDefault_suffix.xml.bak").writeText("<map/>")

            val ownedName = "private_11111111-1111-4111-8111-111111111111"
            val unknownName = "private_33333333-3333-4333-8333-333333333333"

            File(wvData, "Profile 2/IndexedDB").apply { mkdirs() }.let {
                File(it, "000003.log").writeText("T04_OWNED_ORPHAN_MARKER")
            }
            File(wvCache, "Profile 2").apply { mkdirs() }
            File(prefsDir, "WebViewProfilePrefsProfile 2.xml").writeText("<map/>")

            // Unledgered Profile 3: MUST NOT be deleted by ownership-aware janitor.
            File(wvData, "Profile 3/IndexedDB").apply { mkdirs() }.let {
                File(it, "000004.log").writeText("T04_UNLEDGERED_DIR_DATA")
            }
            File(wvCache, "Profile 3").apply { mkdirs() }

            // Non-private named Profile 7
            File(wvData, "Profile 7").apply { mkdirs() }
            File(wvData, "pref_store").writeText(
                """{"profile":{"counter":7,"list":[{"name":"$ownedName","path":"Profile 2"},{"name":"work_named","path":"Profile 7"}]}}"""
            )
            val prefStoreTextBefore = File(wvData, "pref_store").readText()

            // 1. Path-only API without ledger -> deletes nothing.
            val noLedgerReport = dev.m0browser.browser.PrivateProfileJanitor.sweepOnColdStart(paths)
            assertEquals(0, noLedgerReport.totalRemovedItems)
            assertEquals("ownership_ledger_required", noLedgerReport.skippedReason)
            assertTrue(File(wvData, "Profile 2/IndexedDB/000003.log").exists())
            assertEquals(prefStoreTextBefore, File(wvData, "pref_store").readText())

            // 2. Ownership-aware sweep with verified WebView version (explicitly simulated 124 for fixture).
            val ledger = dev.m0browser.browser.ProfileOwnershipStore(orphanLedgerDir, processInstanceId = "proc-new")
            assertTrue(
                ledger.update { recs, _ ->
                    recs[ownedName] = dev.m0browser.browser.ProfileOwnershipRecord(
                        profileName = ownedName,
                        sessionUuid = "11111111-1111-4111-8111-111111111111",
                        createdAtMs = 1L,
                        relativeDirectoryMapping = "Profile 2",
                        storageDirectories = listOf("Profile 2"),
                        lifecycleState = OwnershipLifecycleState.CLOSED,
                        cleanupState = OwnershipCleanupState.PENDING_COLD_START,
                        ownerProcessInstanceId = "proc-old",
                    )
                    // Record for unknownName with mapping "Profile 3" would claim it, so ALSO test unledgered dir separately:
                    // here unknownName has NO mapping -> must never delete Profile 3.
                    recs[unknownName] = dev.m0browser.browser.ProfileOwnershipRecord(
                        profileName = unknownName,
                        sessionUuid = "33333333-3333-4333-8333-333333333333",
                        createdAtMs = 2L,
                        relativeDirectoryMapping = null,
                        lifecycleState = OwnershipLifecycleState.CLOSED,
                        cleanupState = OwnershipCleanupState.PENDING_DELETE,
                        ownerProcessInstanceId = "proc-old",
                    )
                }
            )
            val report = dev.m0browser.browser.PrivateProfileJanitor.sweepOnColdStart(
                paths, ledger,
                dev.m0browser.browser.PrivateProfileJanitor.SweepOptions(
                    processName = ctx.packageName,
                    expectedPackageName = ctx.packageName,
                    webViewPackage = "com.google.android.webview",
                    webViewVersion = "124.0.6367.219",
                )
            )
            assertEquals("errors=${report.errors}", 0, report.errors.size)
            assertFalse("pref_store must NEVER be deleted", report.removedPrefStore)
            assertEquals("pref_store content must remain byte-identical", prefStoreTextBefore, File(wvData, "pref_store").readText())
            assertFalse("Owned orphan Profile 2 removed", File(wvData, "Profile 2").exists())
            assertFalse("Owned orphan Profile 2 cache removed", File(wvCache, "Profile 2").exists())
            assertFalse("Owned prefs XML removed", File(prefsDir, "WebViewProfilePrefsProfile 2.xml").exists())
            assertTrue("Unmapped Profile 3 dir must NOT be guessed or deleted", File(wvData, "Profile 3/IndexedDB/000004.log").exists())
            assertTrue("Non-private named Profile 7 preserved", File(wvData, "Profile 7").exists())
            assertEquals("Default cookies intact", "T04_NORMAL_COOKIE_KEEP", File(defaultDir, "Cookies").readText())
            assertEquals("Default cache intact", "normal-http-cache", File(defaultCache, "cache_data").readText())
            assertTrue("Default prefs intact", File(prefsDir, "WebViewProfilePrefsDefault.xml").exists())
            assertEquals(dev.m0browser.browser.OwnershipCleanupState.PENDING_DELETE, ledger.getRecord(unknownName)?.cleanupState)
            assertFalse("No verified disk cleanup claimed without mapping", ledger.getRecord(unknownName)!!.diskCleanupVerified)
        } finally {
            root.deleteRecursively()
            orphanLedgerDir.deleteRecursively()
        }
    }

    @Test
    fun t04_inUseIllegalStateDefersToColdStartWithoutPausingOrReusingNames() {
        val ctx = M0TestSupport.context()
        val known = java.util.Collections.synchronizedSet(mutableSetOf("Default"))
        val proxyStore = Proxy.newProxyInstance(
            ProfileStore::class.java.classLoader,
            arrayOf(ProfileStore::class.java),
            InvocationHandler { _: Any?, method: Method, args: Array<Any?>? ->
                when (method.name) {
                    "getAllProfileNames" -> synchronized(known) { known.toList() }
                    "deleteProfile" -> {
                        val n = args?.getOrNull(0) as? String ?: ""
                        throw IllegalStateException("Cannot delete in-use profile $n")
                    }
                    else -> null
                }
            }
        ) as ProfileStore

        val ctor = ProfileController::class.java.declaredConstructors.first { it.parameterCount == 7 }
        ctor.isAccessible = true
        val pc = ctor.newInstance(
            ctx.applicationContext,
            { _: String -> true },
            { proxyStore },
            { s: ProfileStore, n: String -> s.deleteProfile(n) },
            null,
            { System.currentTimeMillis() },
            null,
        ) as ProfileController

        val allocated = mutableSetOf<String>()
        repeat(6) { i ->
            val tabId = "inuse-tab-$i"
            val s = pc.acquireOrCreateSessionForTab(tabId)
            allocated.add(s.profileName)
            pc.markProfileLoadedInThisProcess(s.profileName)
            known.add(s.profileName)
            val out = pc.onTabClosed(tabId, null)
            assertEquals(ProfileController.SessionCloseOutcome.ClosedSessionPendingRetry, out)
            assertFalse("in-use deferral #$i must not pause private sessions", pc.privateSessionPaused)
            assertEquals(dev.m0browser.browser.PrivateCleanupState.PendingColdStart, pc.statusState)
        }
        val ledgerSnap = pc.ownershipStoreForInspection().snapshot()
        assertTrue(ledgerSnap.healthy)
        for (n in allocated) {
            val rec = ledgerSnap.records[n]
            assertNotNull("Ownership record must be durably persisted for $n", rec)
            assertEquals(dev.m0browser.browser.OwnershipCleanupState.PENDING_COLD_START, rec!!.cleanupState)
            assertEquals(pc.ownershipStoreForInspection().processInstanceId, rec.loadedProcessInstanceId)
            assertTrue(pc.pendingNames.contains(n))
        }
    }

    @Test
    fun t04_simulatedDeleteFailureQueuedRetriedAndNeverReused() {
        val ctx = M0TestSupport.context()
        val fakeProfiles = java.util.Collections.synchronizedSet(mutableSetOf("Default"))
        val deletedNames = java.util.Collections.synchronizedList(mutableListOf<String>())
        val failNextDeleteWithIllegalState = java.util.concurrent.atomic.AtomicBoolean(false)
        val contradictoryFalseNext = java.util.concurrent.atomic.AtomicBoolean(false)
        val absentFalseNext = java.util.concurrent.atomic.AtomicBoolean(false)
        var getProfileCalls = 0
        var getOrCreateCalls = 0
        var defaultDeleteAttempts = 0

        val proxyStore = Proxy.newProxyInstance(
            ProfileStore::class.java.classLoader,
            arrayOf(ProfileStore::class.java),
            InvocationHandler { _: Any?, method: Method, args: Array<Any?>? ->
                when (method.name) {
                    "getProfile" -> { getProfileCalls++; null }
                    "getOrCreateProfile" -> { getOrCreateCalls++; throw IllegalStateException("never call getOrCreateProfile during cleanup") }
                    "getAllProfileNames" -> synchronized(fakeProfiles) { fakeProfiles.toList() }
                    "deleteProfile" -> {
                        val name = args?.getOrNull(0) as? String ?: ""
                        if (name == "Default") defaultDeleteAttempts++
                        if (failNextDeleteWithIllegalState.compareAndSet(true, false)) {
                            throw IllegalStateException("Simulated storage failure")
                        }
                        if (contradictoryFalseNext.compareAndSet(true, false)) {
                            return@InvocationHandler false // contradictory: profile still in fakeProfiles!
                        }
                        if (absentFalseNext.compareAndSet(true, false)) {
                            fakeProfiles.remove(name)
                            return@InvocationHandler false
                        }
                        if (name in fakeProfiles) {
                            fakeProfiles.remove(name)
                            deletedNames.add(name)
                            true
                        } else {
                            false
                        }
                    }
                    else -> null
                }
            }
        ) as ProfileStore

        val ctor = ProfileController::class.java.declaredConstructors.first { it.parameterCount == 7 }
        ctor.isAccessible = true
        val pc = ctor.newInstance(
            ctx.applicationContext,
            { _: String -> true },
            { proxyStore },
            { s: ProfileStore, name: String -> s.deleteProfile(name) },
            null,
            { System.currentTimeMillis() },
            null,
        ) as ProfileController

        val lookalike = "private_custom_not_uuid"
        fakeProfiles.add(lookalike)
        // Seed two owned orphan records (from a previous process instance) via ledger directly (never getProfile).
        val orphan1 = "private_11111111-1111-4111-8111-111111111111"
        val orphan2 = "private_22222222-2222-4222-8222-222222222222"
        val otherProc = "prior-process-instance"
        assertTrue(
            pc.ownershipStoreForInspection().update { recs, _ ->
                for ((idx, name) in listOf(orphan1, orphan2).withIndex()) {
                    recs[name] = dev.m0browser.browser.ProfileOwnershipRecord(
                        profileName = name,
                        sessionUuid = listOf("11111111-1111-4111-8111-111111111111", "22222222-2222-4222-8222-222222222222")[idx],
                        createdAtMs = 1L,
                        relativeDirectoryMapping = null,
                        lifecycleState = OwnershipLifecycleState.CLOSED,
                        cleanupState = OwnershipCleanupState.PENDING_DELETE,
                        ownerProcessInstanceId = otherProc,
                    )
                    fakeProfiles.add(name)
                }
            }
        )

        failNextDeleteWithIllegalState.set(true)
        val report1 = M0TestSupport.runOnMainSyncReturn { pc.cleanupOrphanedProfilesOnStartup() }
        assertTrue(report1.multiProfileSupported)
        assertEquals(1, report1.failedNames.size)
        assertTrue(pc.pendingNames.isNotEmpty())
        assertEquals(dev.m0browser.browser.PrivateCleanupState.PendingRetry, pc.statusState)
        assertTrue(fakeProfiles.contains("Default"))
        assertTrue("Non-UUID lookalike must never be touched", fakeProfiles.contains(lookalike))

        val s1 = pc.acquireOrCreateSessionForTab("tab-p1")
        assertTrue("Pending orphans with fresh names get retried via official ProfileStore", pc.pendingNames.isEmpty())
        assertNotEquals(orphan1, s1.profileName)
        assertNotEquals(orphan2, s1.profileName)
        assertEquals(0, getProfileCalls)
        assertEquals(0, getOrCreateCalls)
        assertEquals(0, defaultDeleteAttempts)

        // Real sessions only become present in ProfileStore.getAllProfileNames() once setProfile binds them
        // (via WebView). This state-machine test bypasses WebView creation, so the simulation MUST register
        // s1 in fakeProfiles to model "bound & listed in Chromium registry". Keep loadedProcessInstanceId unset
        // so we exercise the synchronous deleteProfile(false) branch rather than the in-use exception branch.
        fakeProfiles.add(s1.profileName)

        // Contradictory `false` while still in getAllProfileNames() must NOT be treated as AlreadyAbsent.
        contradictoryFalseNext.set(true)
        val outcomeContradictory = pc.onTabClosed("tab-p1", null)
        assertEquals("false while still listed must be DELETE_FAILED/PendingRetry, never confirmed", ProfileController.SessionCloseOutcome.ClosedSessionPendingRetry, outcomeContradictory)
        assertTrue(pc.pendingNames.contains(s1.profileName))
        assertEquals(dev.m0browser.browser.OwnershipCleanupState.DELETE_FAILED, pc.ownershipStoreForInspection().getRecord(s1.profileName)?.cleanupState)

        // Genuine absence (false AND not in getAllProfileNames()) -> verified AlreadyAbsent.
        // Use a fresh unlisted name record in ledger to test the genuine-absence branch:
        val alreadyGone = "private_44444444-4444-4444-8444-444444444444"
        pc.ownershipStoreForInspection().update { recs, _ ->
            recs[alreadyGone] = dev.m0browser.browser.ProfileOwnershipRecord(
                profileName = alreadyGone,
                sessionUuid = "44444444-4444-4444-8444-444444444444",
                createdAtMs = 3L,
                relativeDirectoryMapping = null,
                storageDirectories = emptyList(),
                lifecycleState = OwnershipLifecycleState.CLOSED,
                cleanupState = OwnershipCleanupState.PENDING_DELETE,
                ownerProcessInstanceId = otherProc,
            )
        }
        val rAbsent = M0TestSupport.runOnMainSyncReturn { pc.cleanupOrphanedProfilesOnStartup() }
        assertTrue(rAbsent.alreadyAbsent.contains(alreadyGone))
        assertTrue(!pc.pendingNames.contains(alreadyGone))

        // Sustained IllegalStateException failures on the SAME name (3 attempts) MUST -> PausedNeedsUpdate.
        val stuckName = "private_66666666-6666-4666-8666-666666666666"
        val alwaysFailStore = Proxy.newProxyInstance(
            ProfileStore::class.java.classLoader,
            arrayOf(ProfileStore::class.java),
            InvocationHandler { _: Any?, m: Method, _: Array<Any?>? ->
                when (m.name) {
                    "getAllProfileNames" -> listOf(stuckName)
                    "deleteProfile" -> throw IllegalStateException("simulated non-in-use persistent store fault")
                    else -> null
                }
            }
        ) as ProfileStore
        val stuckPc = ctor.newInstance(
            ctx.applicationContext,
            { _: String -> true },
            { alwaysFailStore },
            { s: ProfileStore, name: String -> s.deleteProfile(name) },
            null,
            { System.currentTimeMillis() },
            null,
        ) as ProfileController
        assertTrue(
            stuckPc.ownershipStoreForInspection().update { recs, _ ->
                recs[stuckName] = dev.m0browser.browser.ProfileOwnershipRecord(
                    profileName = stuckName,
                    sessionUuid = "66666666-6666-4666-8666-666666666666",
                    createdAtMs = 5L,
                    lifecycleState = OwnershipLifecycleState.CLOSED,
                    cleanupState = OwnershipCleanupState.PENDING_DELETE,
                    ownerProcessInstanceId = otherProc,
                )
            }
        )
        stuckPc.retryPendingCleanupNow()
        assertFalse("Not yet at failure threshold after 1 failure", stuckPc.privateSessionPaused)
        stuckPc.retryPendingCleanupNow()
        assertFalse("Not yet at failure threshold after 2 failures", stuckPc.privateSessionPaused)
        stuckPc.retryPendingCleanupNow()
        assertTrue("Exactly 3 consecutive IllegalStateException failures must pause new private sessions", stuckPc.privateSessionPaused)
        assertEquals(dev.m0browser.browser.PrivateCleanupState.PausedNeedsUpdate, stuckPc.statusState)
        assertEquals(dev.m0browser.browser.OwnershipCleanupState.DELETE_FAILED, stuckPc.ownershipStoreForInspection().getRecord(stuckName)?.cleanupState)
        assertTrue(stuckPc.pendingNames.contains(stuckName))

        val pauseEx = try {
            stuckPc.acquireOrCreateSessionForTab("new-tab-during-pause")
            null
        } catch (e: PrivateSessionException) {
            e
        }
        assertNotNull("Paused state must refuse new private session", pauseEx)
        assertEquals("private_session_paused", pauseEx!!.code)
        assertTrue(fakeProfiles.contains(lookalike))
    }

    @Test
    fun t04_simulatedMissingMultiProfileDeniesPrivateAndPreservesNormal() {
        val ctx = M0TestSupport.context()
        // Simulate provider lacking MULTI_PROFILE.
        val pc = ProfileController.createForTest(
            context = ctx,
            featureChecker = { feature -> if (feature == WebViewFeature.MULTI_PROFILE) false else true },
        )

        // Seed normal cookie first through a normal WebView with real feature controller.
        val realPc = ProfileController.createForApp(ctx)
        val (_, hostReal) = M0TestSupport.createHostOnly(realPc)
        var defaultCookieBefore = ""
        try {
            val normalId = M0TestSupport.runOnMainSyncReturn { hostReal.openTab(0, true) }
            M0TestSupport.loadUrlBlocking(hostReal, normalId, M0TestSupport.ISOLATION_URL)
            M0TestSupport.writeMarkersJson(hostReal, normalId, "NORMAL_LOGIN_T04")
            defaultCookieBefore = M0TestSupport.runOnMainSyncReturn {
                android.webkit.CookieManager.getInstance().getCookie(M0TestSupport.ORIGIN) ?: ""
            }
            assertTrue(defaultCookieBefore.contains("NORMAL_LOGIN_T04"))
        } finally {
            M0TestSupport.teardownHost(hostReal)
        }

        // Now run missing-capability controller: startup probe must report unsupported and private open must fail.
        val report = M0TestSupport.runOnMainSyncReturn { pc.cleanupOrphanedProfilesOnStartup() }
        assertFalse(report.multiProfileSupported)
        assertEquals(dev.m0browser.browser.PrivateCleanupState.UnsupportedMultiProfile, pc.statusState)

        val (_, host) = M0TestSupport.createHostOnly(pc)
        try {
            var threw: PrivateSessionException? = null
            try {
                M0TestSupport.runOnMainSyncReturn { host.openTab(1, true) }
            } catch (e: PrivateSessionException) {
                threw = e
            }
            assertNotNull("Private session must be refused when MULTI_PROFILE missing", threw)
            assertEquals("multi_profile_unsupported", threw!!.code)
            assertTrue(threw.message!!.contains("WebView"))
            assertEquals(0, M0TestSupport.runOnMainSyncReturn { host.livePrivateWebViewCount() })
            assertEquals(0, M0TestSupport.runOnMainSyncReturn { host.bridgePrivateCount() })
            assertFalse("Must not pause normal browsing", pc.privateSessionPaused)

            // Normal tab continues to work and keeps normal login cookie.
            val normalTab = M0TestSupport.runOnMainSyncReturn { host.openTab(0, true) }
            M0TestSupport.loadUrlBlocking(host, normalTab, M0TestSupport.ISOLATION_URL)
            val after = M0TestSupport.readMarkersJson(host, normalTab)
            assertTrue("Normal marker must survive private-denial path (no global cookie wipe): $after", after.contains("NORMAL_LOGIN_T04"))

            // Check SQLite contains zero private data: app DB only has normal_tab and visit/bookmark.
            val bridge = M0TestSupport.app().getBrowserBridgeBlocking()
            assertTrue(bridge.snapshot().tabs.none { it.mode == 1u })
            assertFalse(bridge.listVisits("T04_PRIVATE", null, 50u).items.isNotEmpty())
            assertTrue("Logs must not leak secret URLs in app DB: private tab URLs never persisted", bridge.listVisits("appassets", null, 100u).items.none { it.title.contains("PrivateLifecycle") })

            M0TestSupport.writeDeviceInfo(
                mapOf(
                    "scenario" to "t04_missing_multi_profile_simulated",
                    "private_denied" to true,
                    "normal_cookie_preserved" to after.contains("NORMAL_LOGIN_T04"),
                )
            )
        } finally {
            M0TestSupport.teardownHost(host)
            ctx.getSharedPreferences("private_profile_cleanup_v1", android.content.Context.MODE_PRIVATE)
                .edit().remove("pending_profile_names").remove("active_private_profile_names").commit()
            File(ctx.filesDir, "pending_profile_cleanup.txt").writeText("")
            File(ctx.filesDir, "active_private_profiles.txt").writeText("")
            M0TestSupport.app().profileController.pendingNames.clear()
        }
    }

    private fun writeMarkerFile(status: String, profile: String) {
        val text = if (profile.isEmpty()) status else "$status|$profile"
        java.io.FileOutputStream(markerFile(), false).use { fos ->
            fos.write(text.toByteArray(Charsets.UTF_8))
            fos.fd.sync()
        }
        markerFile().setReadable(true, true)
        markerFile().setWritable(true, true)
    }

    private fun readMarkerFile(): String? {
        val f = markerFile()
        return if (f.exists()) f.readText().trim() else null
    }
}
