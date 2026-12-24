package dev.m0browser.test

import android.app.Instrumentation
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.webkit.ProfileStore
import androidx.webkit.WebViewFeature
import dev.m0browser.browser.PrivateSessionException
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

        // Startup cleanup status must be honest (not "disk physically wiped").
        assertFalse(pc.statusState.label.contains("彻底擦除") || pc.statusState.label.contains("物理擦除"))

        // Normal cookies from before kill survived (default profile persisted).
        val (_, host) = M0TestSupport.createHostOnly(pc)
        try {
            val normalTab = M0TestSupport.runOnMainSyncReturn { host.openTab(0, true) }
            M0TestSupport.loadUrlBlocking(host, normalTab, M0TestSupport.ISOLATION_URL)
            val normalMarkers = M0TestSupport.readMarkersJson(host, normalTab)
            assertTrue("Normal login/cookie must survive process kill: $normalMarkers", normalMarkers.contains("T04_NORMAL_COOKIE_KEEP"))

            // New private session B starts fresh and never uses old name.
            val newPrivTab = M0TestSupport.runOnMainSyncReturn { host.openTab(1, true) }
            val newProfileName = M0TestSupport.runOnMainSyncReturn { pc.profileNameForTab(newPrivTab) }!!
            assertNotEquals("Orphan profile name must NEVER be reused", oldProfileName, newProfileName)
            assertNotEquals("Closed profile name must NEVER be reused", closedProfileName, newProfileName)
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
                    "normal_cookie_preserved" to true,
                )
            )
        } finally {
            M0TestSupport.runOnMainSync {
                M0TestSupport.teardownHost(host)
            }
            markerFile().delete()
            File(M0TestSupport.context().filesDir, "t04_profile_disk_hint.txt").delete()
        }
    }

    /**
     * Regression for T04 cold-start directory rollback:
     * Even when Chromium's `pref_store` lost the `profile.list` entry and rolled `profile.counter`
     * back (SIGKILL before JsonPrefStore async commit), a leftover `app_webview/Profile <N>` directory
     * must be removed at cold start, while `Default` (normal browsing data) is never touched.
     */
    @Test
    fun t04_coldStartJanitorRemovesUntrackedProfileDirsAndPreservesDefault() {
        val ctx = M0TestSupport.context()
        val root = File(ctx.cacheDir, "janitor_test_${System.nanoTime()}").apply { mkdirs() }
        try {
            val wvData = File(root, "app_webview").apply { mkdirs() }
            val wvCache = File(root, "cache/WebView").apply { mkdirs() }
            val prefsDir = File(root, "shared_prefs").apply { mkdirs() }
            val paths = dev.m0browser.browser.PrivateProfileJanitor.Paths(wvData, wvCache, prefsDir)

            // Default profile data (normal cookies, cache, shared prefs) must survive untouched.
            val defaultDir = File(wvData, "Default").apply { mkdirs() }
            File(defaultDir, "Cookies").writeText("T04_NORMAL_COOKIE_KEEP")
            val defaultCache = File(wvCache, "Default").apply { mkdirs() }
            File(defaultCache, "cache_data").writeText("normal-http-cache")
            File(prefsDir, "WebViewProfilePrefsDefault.xml").writeText("<map/>")
            File(prefsDir, "WebViewProfilePrefsDefault_suffix.xml.bak").writeText("<map/>")

            // Profile 2: still listed in pref_store for a private_<uuid> name.
            File(wvData, "Profile 2/IndexedDB").apply { mkdirs() }.let {
                File(it, "000003.log").writeText("T04_CLOSED_PRIVATE_MARKER")
            }
            File(wvCache, "Profile 2").apply { mkdirs() }
            File(prefsDir, "WebViewProfilePrefsProfile 2.xml").writeText("<map/>")

            // Profile 3: UNTRACKED on disk (pref_store counter rolled back to 2, no list entry),
            // which previously caused new profiles to reuse dirty Profile 3 IndexedDB files.
            File(wvData, "Profile 3/IndexedDB").apply { mkdirs() }.let {
                File(it, "000004.log").writeText("T04_PRIVATE_SECRET_MARKER")
            }
            File(wvCache, "Profile 3").apply { mkdirs() }
            File(prefsDir, "WebViewProfilePrefsProfile 3.xml").writeText("<map/>")
            File(prefsDir, "WebViewProfilePrefsProfile 3.xml.bak").writeText("<map/>")

            // Profile 7: non-private named profile (defensive protection, even though app doesn't create these).
            File(wvData, "Profile 7").apply { mkdirs() }
            File(wvData, "pref_store").writeText(
                """{"profile":{"counter":7,"list":[{"name":"private_11111111-1111-4111-8111-111111111111","path":"Profile 2"},{"name":"work_named","path":"Profile 7"}]}}"""
            )

            val report = dev.m0browser.browser.PrivateProfileJanitor.sweepOnColdStart(paths)
            assertEquals(0, report.errors.size)
            assertFalse("Profile 2 must be removed", File(wvData, "Profile 2").exists())
            assertFalse("Untracked Profile 3 must be removed from storage", File(wvData, "Profile 3").exists())
            assertFalse("Untracked Profile 3 must be removed from cache", File(wvCache, "Profile 3").exists())
            assertFalse("Profile 2 cache must be removed", File(wvCache, "Profile 2").exists())
            assertFalse("Profile prefs XML must be removed", File(prefsDir, "WebViewProfilePrefsProfile 2.xml").exists())
            assertFalse("Profile prefs .bak must be removed", File(prefsDir, "WebViewProfilePrefsProfile 3.xml.bak").exists())
            assertTrue("pref_store kept when non-private named mapping exists", File(wvData, "pref_store").exists())

            assertEquals("Default cookies must survive", "T04_NORMAL_COOKIE_KEEP", File(defaultDir, "Cookies").readText())
            assertEquals("Default cache must survive", "normal-http-cache", File(defaultCache, "cache_data").readText())
            assertTrue("Default shared prefs must survive", File(prefsDir, "WebViewProfilePrefsDefault.xml").exists())
            assertTrue("Default shared prefs backup must survive", File(prefsDir, "WebViewProfilePrefsDefault_suffix.xml.bak").exists())
            assertTrue("Non-private named profile must be preserved", File(wvData, "Profile 7").exists())

            // Pure private-profile leftover state (the real app case): stale pref_store is reset
            // completely so neither profile.list nor profile.counter can resurrect stale mappings.
            File(wvData, "Profile 7").deleteRecursively()
            File(wvData, "Profile 5/IndexedDB").apply { mkdirs() }
            File(wvData, "pref_store").writeText(
                """{"profile":{"counter":5,"list":[{"name":"private_22222222-2222-4222-8222-222222222222","path":"Profile 5"}]}}"""
            )
            val report2 = dev.m0browser.browser.PrivateProfileJanitor.sweepOnColdStart(paths)
            assertEquals(0, report2.errors.size)
            assertTrue(report2.removedPrefStore)
            assertFalse(File(wvData, "pref_store").exists())
            assertFalse(File(wvData, "Profile 5").exists())
            assertEquals("T04_NORMAL_COOKIE_KEEP", File(defaultDir, "Cookies").readText())
        } finally {
            root.deleteRecursively()
        }
    }

    /**
     * Simulates Chromium's exact `IllegalStateException("Cannot delete in-use profile <name>")`
     * thrown on every in-process delete of an instantiated profile. Per design §5.5 this defers
     * physical deletion to cold start WITHOUT counting toward the pause threshold, persists the
     * pending names durably, and never blocks new private sessions.
     */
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
        try {
            repeat(6) { i ->
                val tabId = "inuse-tab-$i"
                val s = pc.acquireOrCreateSessionForTab(tabId)
                allocated.add(s.profileName)
                val out = pc.onTabClosed(tabId, null)
                assertEquals(ProfileController.SessionCloseOutcome.ClosedSessionPendingRetry, out)
                assertFalse("in-use deferral #$i must not pause private sessions", pc.privateSessionPaused)
                assertEquals(dev.m0browser.browser.PrivateCleanupState.PendingColdStart, pc.statusState)
            }
            // Persisted synchronously so a brand-new controller instance in this process recovers them.
            val pendingFile = File(ctx.filesDir, "pending_profile_cleanup.txt")
            val persistedLines = pendingFile.readLines().filter { it.isNotBlank() }.toSet()
            assertTrue("All deferred names must survive synchronous file persistence", persistedLines.containsAll(allocated))
        } finally {
            // Clean persistence state written by this simulation.
            pc.pendingNames.clear()
            pc.closeAllPrivateSessions({}, {})
            ctx.getSharedPreferences("private_profile_cleanup_v1", android.content.Context.MODE_PRIVATE)
                .edit().remove("pending_profile_names").remove("active_private_profile_names").commit()
            File(ctx.filesDir, "pending_profile_cleanup.txt").writeText("")
            File(ctx.filesDir, "active_private_profiles.txt").writeText("")
        }
    }

    /**
     * Simulated deleteProfile failure using an in-memory ProfileStore proxy and featureChecker=true.
     * Deterministic on ALL devices (even those whose real WebView lacks MULTI_PROFILE).
     * Verifies:
     *  - deleteProfile returning true vs false vs throwing IllegalStateException handling
     *  - failed names queued in pendingNames, retried before new private session
     *  - names NEVER reused; `Default` never deleted; getProfile/getOrCreateProfile NEVER called
     *  - sustained failures pause new private sessions; recovery never reuses old names
     */
    @Test
    fun t04_simulatedDeleteFailureQueuedRetriedAndNeverReused() {
        val ctx = M0TestSupport.context()
        // Ensure clean persisted pending state for deterministic simulation.
        ctx.getSharedPreferences("private_profile_cleanup_v1", android.content.Context.MODE_PRIVATE)
            .edit().remove("pending_profile_names").remove("active_private_profile_names").commit()
        File(ctx.filesDir, "pending_profile_cleanup.txt").writeText("")
        File(ctx.filesDir, "active_private_profiles.txt").writeText("")
        M0TestSupport.app().profileController.pendingNames.clear()

        val fakeProfiles = java.util.Collections.synchronizedSet(mutableSetOf("Default"))
        val deletedNames = java.util.Collections.synchronizedList(mutableListOf<String>())
        val failNextDeleteWithIllegalState = java.util.concurrent.atomic.AtomicBoolean(false)
        val returnFalseOnDelete = java.util.concurrent.atomic.AtomicBoolean(false)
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
                            throw IllegalStateException("Simulated active instance still attached")
                        }
                        if (returnFalseOnDelete.compareAndSet(true, false)) {
                            // ProfileStore contract: false means name doesn't exist (already absent).
                            false
                        } else if (name in fakeProfiles) {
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
            { _: String -> true }, // simulate provider supporting MULTI_PROFILE
            { proxyStore },
            { s: ProfileStore, name: String -> s.deleteProfile(name) },
            null,
            { System.currentTimeMillis() },
            null,
        ) as ProfileController

        // Seed two orphaned private profiles from a "previous process" on disk.
        val orphan1 = "private_11111111-1111-4111-8111-111111111111"
        val orphan2 = "private_22222222-2222-4222-8222-222222222222"
        fakeProfiles.add(orphan1)
        fakeProfiles.add(orphan2)
        // Non-matching name that merely looks similar must NEVER be deleted:
        val lookalike = "private_custom_not_uuid"
        fakeProfiles.add(lookalike)

        // First orphan cleanup: simulate first deleteProfile throwing IllegalStateException.
        failNextDeleteWithIllegalState.set(true)
        val report1 = M0TestSupport.runOnMainSyncReturn { pc.cleanupOrphanedProfilesOnStartup() }
        assertTrue(report1.multiProfileSupported)
        assertEquals(1, report1.failedNames.size)
        assertTrue(pc.pendingNames.isNotEmpty())
        assertEquals(dev.m0browser.browser.PrivateCleanupState.PendingRetry, pc.statusState)
        assertTrue(fakeProfiles.contains("Default"))
        assertTrue("Non-UUID lookalike name must never be touched", fakeProfiles.contains(lookalike))

        // Opening a new private session triggers retry of pending BEFORE allocating new name:
        val s1 = pc.acquireOrCreateSessionForTab("tab-p1")
        assertTrue("Pending orphan from failed deletion must be retried and cleaned", pc.pendingNames.isEmpty())
        assertNotEquals(orphan1, s1.profileName)
        assertNotEquals(orphan2, s1.profileName)
        assertFalse("Failed old name must not be reused", s1.profileName == report1.failedNames.first())
        assertEquals(0, getProfileCalls)
        assertEquals(0, getOrCreateCalls)
        assertEquals(0, defaultDeleteAttempts)

        // Simulate false return from deleteProfile -> treated as already absent, pending cleared.
        val tabId = "tab-p1"
        returnFalseOnDelete.set(true)
        val outcomeFalse = pc.onTabClosed(tabId, null)
        assertEquals(ProfileController.SessionCloseOutcome.ClosedSessionAlreadyAbsent, outcomeFalse)
        assertTrue(pc.pendingNames.isEmpty())
        assertTrue("Never display deleteProfile return value as physical disk wipe", !pc.statusState.label.contains("彻底擦除"))

        // Sustained failures (3 attempts) -> PausedNeedsUpdate, refuses new private sessions.
        failNextDeleteWithIllegalState.set(false)
        val ctor2 = ProfileController::class.java.declaredConstructors.first { it.parameterCount == 7 }
        ctor2.isAccessible = true
        var alwaysFailCount = 0
        var stuckProfileName: String? = null
        val alwaysFailStore = Proxy.newProxyInstance(
            ProfileStore::class.java.classLoader,
            arrayOf(ProfileStore::class.java),
            InvocationHandler { _: Any?, m: Method, a: Array<Any?>? ->
                when (m.name) {
                    "getAllProfileNames" -> listOfNotNull(stuckProfileName)
                    "deleteProfile" -> { alwaysFailCount++; throw IllegalStateException("always failing") }
                    else -> null
                }
            }
        ) as ProfileStore
        val stuckPc = ctor2.newInstance(
            ctx.applicationContext,
            { _: String -> true },
            { alwaysFailStore },
            { s: ProfileStore, name: String -> s.deleteProfile(name) },
            null,
            { System.currentTimeMillis() },
            null,
        ) as ProfileController

        val stuckSession = stuckPc.acquireOrCreateSessionForTab("stuck-tab")
        val stuckName = stuckSession.profileName
        stuckProfileName = stuckName
        try {
            stuckPc.onTabClosed("stuck-tab", null)
            assertFalse("Not yet at failure threshold after 1 failure", stuckPc.privateSessionPaused)
            M0TestSupport.runOnMainSync { stuckPc.cleanupOrphanedProfilesOnStartup() }
            assertFalse("Not yet at failure threshold after 2 failures", stuckPc.privateSessionPaused)
            M0TestSupport.runOnMainSync { stuckPc.cleanupOrphanedProfilesOnStartup() }
        } finally {
            // Do not leak simulated pending names into real app SharedPreferences / pending file.
            ctx.getSharedPreferences("private_profile_cleanup_v1", android.content.Context.MODE_PRIVATE)
                .edit().remove("pending_profile_names").remove("active_private_profile_names").commit()
            File(ctx.filesDir, "pending_profile_cleanup.txt").writeText("")
            File(ctx.filesDir, "active_private_profiles.txt").writeText("")
        }
        assertTrue(alwaysFailCount >= 3)
        assertTrue(stuckPc.pendingNames.contains(stuckName))
        assertTrue(stuckPc.privateSessionPaused)
        assertEquals(dev.m0browser.browser.PrivateCleanupState.PausedNeedsUpdate, stuckPc.statusState)

        val pauseEx = try {
            stuckPc.acquireOrCreateSessionForTab("new-tab-during-pause")
            null
        } catch (e: PrivateSessionException) {
            e
        }
        assertNotNull("Paused state must refuse new private session", pauseEx)
        assertEquals("private_session_paused", pauseEx!!.code)

        // Never reopen old name even after reset.
        stuckPc.resetPauseStateForTest()
        assertTrue(stuckPc.pendingNames.contains(stuckName))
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
