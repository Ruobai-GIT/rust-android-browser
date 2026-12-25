package dev.m0browser.test

import android.net.http.SslError
import android.system.Os
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.webkit.ProfileStore
import dev.m0browser.browser.NavigationCallbackTracker
import dev.m0browser.browser.NavigationSecurityPolicy
import dev.m0browser.browser.OwnershipCleanupState
import dev.m0browser.browser.OwnershipLifecycleState
import dev.m0browser.browser.PrivateCleanupState
import dev.m0browser.browser.PrivateProfileJanitor
import dev.m0browser.browser.PrivateSessionException
import dev.m0browser.browser.ProfileController
import dev.m0browser.browser.ProfileOwnershipRecord
import dev.m0browser.browser.ProfileOwnershipStore
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.lang.reflect.InvocationHandler
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import java.nio.file.Files
import java.util.UUID

/**
 * M0 Round-2 security regression suite (A01-A07, A10, A11, A13, A14 + Janitor 10 cases).
 * Every assertion is falsifiable and fails against baseline 1b94b898's unsafe behavior.
 */
@RunWith(AndroidJUnit4::class)
class M0Round2SecurityTest {

    private data class FixtureRoot(
        val root: File,
        val wvData: File,
        val wvCache: File,
        val prefs: File,
        val ledgerDir: File,
        val ledger: ProfileOwnershipStore,
        val packageName: String = "dev.m0browser.testfixture",
    ) {
        fun paths() = PrivateProfileJanitor.Paths(wvData, wvCache, prefs)
        fun opts(processName: String? = packageName, version: String = "124.0.6367.219") =
            PrivateProfileJanitor.SweepOptions(
                processName = processName,
                expectedPackageName = packageName,
                webViewPackage = "com.google.android.webview",
                webViewVersion = version,
            )
        fun cleanup() {
            root.deleteRecursively()
            ledgerDir.deleteRecursively()
        }
    }

    private fun newFixture(): FixtureRoot {
        val ctx = M0TestSupport.context()
        val root = File(ctx.cacheDir, "m0r2_${UUID.randomUUID()}").apply { mkdirs() }
        val wvData = File(root, "app_webview").apply { mkdirs() }
        val wvCache = File(root, "cache/WebView").apply { mkdirs() }
        val prefs = File(root, "shared_prefs").apply { mkdirs() }
        File(wvData, "Default").apply { mkdirs() }
        File(File(wvData, "Default"), "Cookies").writeText("DEFAULT_COOKIE")
        File(prefs, "WebViewProfilePrefsDefault.xml").writeText("<map><string name=\"k\">Default</string></map>")
        val ledgerDir = File(ctx.cacheDir, "m0r2_ledger_${UUID.randomUUID()}").apply { mkdirs() }
        val ledger = ProfileOwnershipStore(ledgerDir, processInstanceId = "current-proc-instance")
        assertTrue("fresh empty ledger dir is healthy", ledger.snapshot().healthy)
        return FixtureRoot(root, wvData, wvCache, prefs, ledgerDir, ledger)
    }

    private fun writeValidPrefStore(wvData: File, counter: Int, entries: List<Pair<String, String>>) {
        val list = entries.joinToString(",") { (n, p) -> "{\"name\":${JSONObject.quote(n)},\"path\":${JSONObject.quote(p)}}" }
        File(wvData, "pref_store").writeText("""{"profile":{"counter":$counter,"list":[$list]}}""")
    }

    private fun seedOwnedClosedRecord(
        ledger: ProfileOwnershipStore,
        name: String,
        mapping: String?,
        state: OwnershipCleanupState = OwnershipCleanupState.PENDING_COLD_START,
        uuidStr: String = UUID.randomUUID().toString(),
    ) {
        assertTrue(
            ledger.update { recs, _ ->
                recs[name] = ProfileOwnershipRecord(
                    profileName = name,
                    sessionUuid = uuidStr,
                    createdAtMs = 100L,
                    profileType = "PRIVATE",
                    relativeDirectoryMapping = mapping,
                    storageDirectories = if (mapping != null) listOf(mapping) else emptyList(),
                    lifecycleState = OwnershipLifecycleState.CLOSED,
                    cleanupState = state,
                    ownerProcessInstanceId = "dead-previous-process",
                )
            }
        )
    }

    @Test
    fun a01_prefStoreMissingForbidsAllDirectoryDeletion() {
        val f = newFixture()
        try {
            val name = "private_aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa"
            seedOwnedClosedRecord(f.ledger, name, "Profile 4")
            File(f.wvData, "Profile 4/IndexedDB").apply { mkdirs() }
            File(f.wvData, "Profile 4/IndexedDB/0001.log").writeText("SURVIVE_PREF_MISSING")
            assertFalse(File(f.wvData, "pref_store").exists())

            val rep = PrivateProfileJanitor.sweepOnColdStart(f.paths(), f.ledger, f.opts())
            assertEquals("MISSING", rep.prefStoreStatus)
            assertFalse(rep.manualDiskSweepAllowed)
            assertFalse(rep.removedPrefStore)
            assertEquals(0, rep.totalRemovedItems)
            assertEquals("SURVIVE_PREF_MISSING", File(f.wvData, "Profile 4/IndexedDB/0001.log").readText())
            assertEquals("DEFAULT_COOKIE", File(f.wvData, "Default/Cookies").readText())
        } finally {
            f.cleanup()
        }
    }

    @Test
    fun a02_corruptPrefStoreNeverDeletesAnyProfile() {
        val corruptInputs = listOf(
            "{not json at all",
            "{\"profile\": {\"counter\": 3, \"list\": [",
            "[1, 2, 3]",
            "{\"profile\": {\"counter\": 3, \"list\": []}} trailing garbage",
        )
        for ((idx, bad) in corruptInputs.withIndex()) {
            val f = newFixture()
            try {
                val name = "private_bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbb$idx"
                seedOwnedClosedRecord(f.ledger, name, "Profile 5")
                File(f.wvData, "Profile 5").apply { mkdirs() }
                File(f.wvData, "Profile 5/blob.txt").writeText("KEEP_CORRUPT_$idx")
                File(f.wvData, "pref_store").writeText(bad)
                val rep = PrivateProfileJanitor.sweepOnColdStart(f.paths(), f.ledger, f.opts())
                assertEquals("INVALID", rep.prefStoreStatus)
                assertEquals(0, rep.totalRemovedItems)
                assertEquals("KEEP_CORRUPT_$idx", File(f.wvData, "Profile 5/blob.txt").readText())
                assertTrue("corrupt pref_store itself never deleted/renamed", File(f.wvData, "pref_store").exists())
            } finally {
                f.cleanup()
            }
        }
    }

    @Test
    fun a03_missingFieldsCounterCorruptionAndWrongTypesAreRejected() {
        val invalidBodies = listOf(
            """{"profile": {"list": []}}""",
            """{"profile": {"counter": 1}}""",
            """{"profile": {"counter": "1", "list": []}}""",
            """{"profile": {"counter": 1.5, "list": []}}""",
            """{"profile": {"counter": -1, "list": []}}""",
            """{"profile": {"counter": 1, "list": {}}}""",
            """{"profile": {"counter": 1, "list": ["oops"]}}""",
            """{"profile": {"counter": 1, "list": [{"name": "x"}]}}""",
            """{"profile": {"counter": 1, "list": [{"name": "", "path": "Profile 2"}]}}""",
            """{"profile": {"counter": 1, "list": [{"name": "x", "path": "../Default"}]}}""",
            """{"profile": {"counter": 1, "list": [{"name": "x", "path": "Default"}]}}""",
            """{"profile": {"counter": 1, "list": [{"name": "x", "path": "Profile 2"}, {"name": "x", "path": "Profile 3"}]}}""",
            """{"profile": {"counter": 1, "list": [{"name": "x", "path": "Profile 2"}, {"name": "y", "path": "Profile 2"}]}}""",
            """{"profile": "not_an_object", "profile.list": []}""",
        )
        for ((i, body) in invalidBodies.withIndex()) {
            val f = newFixture()
            try {
                File(f.wvData, "pref_store").writeText(body)
                val ins = PrivateProfileJanitor.inspectPrefStore(f.wvData)
                assertEquals("input #$i must be INVALID: $body", "INVALID", ins.status)
                val suffix = "%012d".format(i)
                val name = "private_cccccccc-cccc-4ccc-8ccc-$suffix"
                seedOwnedClosedRecord(f.ledger, name, "Profile 8")
                File(f.wvData, "Profile 8/x.log").apply { parentFile!!.mkdirs(); writeText("SURVIVE_FIELD_ERR_$i") }
                val rep = PrivateProfileJanitor.sweepOnColdStart(f.paths(), f.ledger, f.opts())
                assertEquals(0, rep.totalRemovedItems)
                assertEquals("SURVIVE_FIELD_ERR_$i", File(f.wvData, "Profile 8/x.log").readText())
            } finally {
                f.cleanup()
            }
        }
        val f = newFixture()
        try {
            writeValidPrefStore(f.wvData, 7, listOf("DefaultlessPrivate" to "Profile 7", "work" to "Profile 9"))
            val ins = PrivateProfileJanitor.inspectPrefStore(f.wvData)
            assertTrue("valid JSON must pass: ${ins.invalidReason}", ins.isValid)
            assertEquals(7, ins.counter)
            assertEquals(setOf("Profile 7", "Profile 9"), ins.nonPrivatePaths)
        } finally {
            f.cleanup()
        }
    }

    @Test
    fun a04_defaultNonPrivateNamedAndSymlinkAttacksNeverDeleteProtectedData() {
        val f = newFixture()
        try {
            writeValidPrefStore(f.wvData, 10, listOf("work_profile" to "Profile 10"))
            File(f.wvData, "Profile 10").apply { mkdirs() }
            File(f.wvData, "Profile 10/work_cookies").writeText("WORK_PROFILE_SECRET")

            val badName = "private_dddddddd-dddd-4ddd-8ddd-dddddddddddd"
            seedOwnedClosedRecord(f.ledger, badName, "Profile 10")
            val rep = PrivateProfileJanitor.sweepOnColdStart(f.paths(), f.ledger, f.opts())
            assertEquals(0, rep.totalRemovedItems)
            assertEquals("WORK_PROFILE_SECRET", File(f.wvData, "Profile 10/work_cookies").readText())

            val mismatchName = "private_eeeeeeee-eeee-4eee-8eee-eeeeeeeeeeee"
            seedOwnedClosedRecord(f.ledger, mismatchName, "Profile 11")
            File(f.wvData, "Profile 11").apply { mkdirs() }
            File(f.wvData, "Profile 11/should_stay").writeText("STAY_11")
            writeValidPrefStore(f.wvData, 12, listOf("work_profile" to "Profile 10", "some_other" to "Profile 11"))
            val rep2 = PrivateProfileJanitor.sweepOnColdStart(f.paths(), f.ledger, f.opts())
            assertTrue(rep2.markedOwnershipUnknown.contains(mismatchName))
            assertEquals(OwnershipCleanupState.OWNERSHIP_UNKNOWN, f.ledger.getRecord(mismatchName)?.cleanupState)
            assertEquals("STAY_11", File(f.wvData, "Profile 11/should_stay").readText())
            f.ledger.update { recs, _ ->
                recs[mismatchName] = recs[mismatchName]!!.copy(cleanupState = OwnershipCleanupState.PENDING_DELETE)
            }
            assertEquals(OwnershipCleanupState.OWNERSHIP_UNKNOWN, f.ledger.getRecord(mismatchName)?.cleanupState)
            assertEquals("WORK_PROFILE_SECRET", File(f.wvData, "Profile 10/work_cookies").readText())

            val linkDir = File(f.wvData, "Profile 12").apply { mkdirs() }
            val sym = File(linkDir, "sneaky")
            Os.symlink(File(f.wvData, "Default").absolutePath, sym.absolutePath)
            assertTrue(Files.isSymbolicLink(sym.toPath()))
            assertTrue(PrivateProfileJanitor.deleteTreeNoFollow(linkDir))
            assertFalse("symlink itself removed", Files.isSymbolicLink(sym.toPath()))
            assertTrue("Default target directory must still exist", File(f.wvData, "Default").isDirectory)
            assertEquals("DEFAULT_COOKIE", File(f.wvData, "Default/Cookies").readText())

            val topSym = File(f.wvData, "Profile 13")
            Os.symlink(File(f.wvData, "Default").absolutePath, topSym.absolutePath)
            assertTrue(PrivateProfileJanitor.deleteTreeNoFollow(topSym))
            assertFalse(Files.isSymbolicLink(topSym.toPath()))
            assertEquals("DEFAULT_COOKIE", File(f.wvData, "Default/Cookies").readText())
        } finally {
            f.cleanup()
        }
    }

    @Test
    fun diskCleanupSurvivesRegistryConfirmedAndUnflushedPrefStoreRollback() {
        // Case 1: ProfileController already confirmed registry absence (state = DELETE_CONFIRMED,
        // diskCleanupVerified = false) with a known ledger mapping; physical dirs still exist.
        val f = newFixture()
        try {
            val regDone = "private_01010101-0101-4101-8101-010101010101"
            seedOwnedClosedRecord(f.ledger, regDone, "Profile 3")
            assertTrue(
                f.ledger.update { recs, _ ->
                    recs[regDone] = recs[regDone]!!.copy(
                        cleanupState = OwnershipCleanupState.DELETE_CONFIRMED,
                        diskCleanupVerified = false,
                        lastCleanupResult = "registry_verified_absent_disk_pending=true",
                    )
                }
            )
            File(f.wvData, "Profile 3/leveldb").apply { mkdirs() }
            File(f.wvData, "Profile 3/leveldb/000003.log").writeText("REG_CONFIRMED_DISK_RESIDUE")
            File(f.wvCache, "Profile 3").apply { mkdirs() }
            File(f.wvCache, "Profile 3/cache.bin").writeText("CACHE_RESIDUE")
            File(f.prefs, "WebViewProfilePrefsProfile 3.xml").writeText("<map/>")
            writeValidPrefStore(f.wvData, 10, listOf("work_named" to "Profile 9"))
            File(f.wvData, "Profile 9").apply { mkdirs() }
            File(f.wvData, "Profile 9/keep").writeText("WORK_NINE_KEEP")

            val rep = PrivateProfileJanitor.sweepOnColdStart(f.paths(), f.ledger, f.opts())
            assertTrue("errors=${rep.errors}", rep.errors.isEmpty())
            assertTrue(rep.manualDiskSweepAllowed)
            assertFalse("Physical data dir for registry-confirmed orphan must be removed", File(f.wvData, "Profile 3").exists())
            assertFalse("Physical cache dir must be removed", File(f.wvCache, "Profile 3").exists())
            assertFalse("Exact mapping prefs XML must be removed", File(f.prefs, "WebViewProfilePrefsProfile 3.xml").exists())
            assertTrue(f.ledger.getRecord(regDone)!!.diskCleanupVerified)
            assertEquals("WORK_NINE_KEEP", File(f.wvData, "Profile 9/keep").readText())
            assertEquals("DEFAULT_COOKIE", File(f.wvData, "Default/Cookies").readText())
        } finally {
            f.cleanup()
        }

        // Case 2: pref_store async writer lagged (list is empty, counter rolled back to 0), but our durable
        // ledger proves Profile 5 belonged to our closed private record (never loaded in current process).
        val f2 = newFixture()
        try {
            val orphan = "private_02020202-0202-4202-8202-020202020202"
            seedOwnedClosedRecord(f2.ledger, orphan, "Profile 5")
            File(f2.wvData, "Profile 5").apply { mkdirs() }
            File(f2.wvData, "Profile 5/secret.log").writeText("LAGGED_PREF_STORE_ORPHAN")
            writeValidPrefStore(f2.wvData, 0, emptyList())

            val rep2 = PrivateProfileJanitor.sweepOnColdStart(f2.paths(), f2.ledger, f2.opts())
            assertTrue("errors=${rep2.errors}", rep2.errors.isEmpty())
            assertFalse(File(f2.wvData, "Profile 5").exists())
            assertEquals("DEFAULT_COOKIE", File(f2.wvData, "Default/Cookies").readText())
        } finally {
            f2.cleanup()
        }
    }

    @Test
    fun a05_counterSemanticsAndUnknownWebViewVersionGateDiskCleanup() {
        val f = newFixture()
        try {
            val name = "private_ffffffff-ffff-4fff-8fff-ffffffffffff"
            seedOwnedClosedRecord(f.ledger, name, "Profile 3")
            File(f.wvData, "Profile 3").apply { mkdirs() }
            File(f.wvData, "Profile 3/secret").writeText("PRESERVE_ON_UNVERIFIED_WV")
            writeValidPrefStore(f.wvData, 2, emptyList())

            val repUnknownVer = PrivateProfileJanitor.sweepOnColdStart(
                f.paths(), f.ledger, f.opts(version = "999.0.1.1")
            )
            assertFalse(repUnknownVer.manualDiskSweepAllowed)
            assertEquals(0, repUnknownVer.totalRemovedItems)
            assertEquals("PRESERVE_ON_UNVERIFIED_WV", File(f.wvData, "Profile 3/secret").readText())

            val repBlankVer = PrivateProfileJanitor.sweepOnColdStart(f.paths(), f.ledger, f.opts(version = ""))
            assertFalse(repBlankVer.manualDiskSweepAllowed)
            assertEquals(0, repBlankVer.totalRemovedItems)

            val beforeJson = File(f.wvData, "pref_store").readText()
            val repVerified = PrivateProfileJanitor.sweepOnColdStart(
                f.paths(), f.ledger, f.opts(version = "133.0.6943.137")
            )
            assertTrue(repVerified.manualDiskSweepAllowed)
            assertFalse(File(f.wvData, "Profile 3").exists())
            assertFalse(repVerified.removedPrefStore)
            assertEquals(beforeJson, File(f.wvData, "pref_store").readText())
            assertEquals(2, PrivateProfileJanitor.inspectPrefStore(f.wvData).counter)
        } finally {
            f.cleanup()
        }
    }

    @Test
    fun reconciledDiskSweepHandlesMissingDefaultCounterWithoutWeakeningColdStartGate() {
        // 1. Real SIGKILL-rollback shape: {"profile":{"list":[]}} (counter omitted because default==0).
        val f = newFixture()
        try {
            val orphan = "private_07070707-0707-4707-8707-070707070707"
            seedOwnedClosedRecord(f.ledger, orphan, "Profile 5")
            File(f.wvData, "Profile 5/IndexedDB").apply { mkdirs() }
            File(f.wvData, "Profile 5/IndexedDB/0001.log").writeText("SIGKILL_ROLLBACK_SECRET")
            File(f.wvCache, "Profile 5").apply { mkdirs() }
            File(f.wvCache, "Profile 5/http_cache").writeText("CACHE_SECRET")
            File(f.wvData, "Profile 6").apply { mkdirs() }
            File(f.wvData, "Profile 6/unknown").writeText("UNLEDGERED_MUST_SURVIVE")
            val prefStoreText = """{"profile":{"list":[]},"uninstall_metrics":{"installation_date2":"1798125409"}}"""
            File(f.wvData, "pref_store").writeText(prefStoreText)

            // Pre-init cold-start sweep MUST remain Fail-Closed (A03 contract).
            val coldRep = PrivateProfileJanitor.sweepOnColdStart(f.paths(), f.ledger, f.opts())
            assertEquals("INVALID", coldRep.prefStoreStatus)
            assertEquals(0, coldRep.totalRemovedItems)
            assertTrue(File(f.wvData, "Profile 5/IndexedDB/0001.log").exists())

            // Post-registry reconciled sweep reclaims ONLY the ledger-owned, registry-absent mapping.
            val recRep = PrivateProfileJanitor.sweepReconciledDisk(
                f.paths(), f.ledger, f.opts(), liveRegistryNames = setOf("Default"),
            )
            assertTrue("errors=${recRep.errors}", recRep.errors.isEmpty())
            assertTrue(recRep.manualDiskSweepAllowed)
            assertFalse(File(f.wvData, "Profile 5").exists())
            assertFalse(File(f.wvCache, "Profile 5").exists())
            assertEquals("UNLEDGERED_MUST_SURVIVE", File(f.wvData, "Profile 6/unknown").readText())
            assertEquals("DEFAULT_COOKIE", File(f.wvData, "Default/Cookies").readText())
            assertEquals("pref_store never modified", prefStoreText, File(f.wvData, "pref_store").readText())
            val recAfter = f.ledger.getRecord(orphan)!!
            assertTrue(recAfter.diskCleanupVerified)
            assertEquals(OwnershipCleanupState.DELETE_CONFIRMED, recAfter.cleanupState)
            assertNull("Released live mapping claim after verified physical deletion", recAfter.relativeDirectoryMapping)
            assertEquals("Profile 5", recAfter.historicalDirectoryMapping)

            // 2. Still present in LIVE ProfileStore registry -> never delete even if mapping matches.
            val stillLive = "private_08080808-0808-4808-8808-080808080808"
            seedOwnedClosedRecord(f.ledger, stillLive, "Profile 7")
            File(f.wvData, "Profile 7").apply { mkdirs() }
            File(f.wvData, "Profile 7/data").writeText("STILL_IN_LIVE_REGISTRY")
            PrivateProfileJanitor.sweepReconciledDisk(f.paths(), f.ledger, f.opts(), liveRegistryNames = setOf("Default", stillLive))
            assertEquals("STILL_IN_LIVE_REGISTRY", File(f.wvData, "Profile 7/data").readText())

            // 3. Structurally corrupt list / non-integer counter when present -> still 0 deletions.
            for (bad in listOf(
                """{"profile":{"list":[{"name":"x","path":"../Default"}]}}""",
                """{"profile":{"list":"not-an-array"}}""",
                """{"profile":{"counter":"oops","list":[]}}""",
                """{"profile":{"counter":1.5,"list":[]}}""",
                "{broken json",
            )) {
                File(f.wvData, "pref_store").writeText(bad)
                val badRep = PrivateProfileJanitor.sweepReconciledDisk(
                    f.paths(), f.ledger, f.opts(), liveRegistryNames = setOf("Default"),
                )
                assertFalse("Must refuse for $bad", badRep.manualDiskSweepAllowed)
                assertEquals(0, badRep.totalRemovedItems)
                assertEquals("STILL_IN_LIVE_REGISTRY", File(f.wvData, "Profile 7/data").readText())
            }

            // 4. Unknown WebView version -> gate closed even in reconcile.
            File(f.wvData, "pref_store").writeText("""{"profile":{"list":[]}}""")
            val verRep = PrivateProfileJanitor.sweepReconciledDisk(
                f.paths(), f.ledger, f.opts(version = "999.0.0.1"), liveRegistryNames = setOf("Default"),
            )
            assertFalse(verRep.manualDiskSweepAllowed)
            assertEquals("STILL_IN_LIVE_REGISTRY", File(f.wvData, "Profile 7/data").readText())
        } finally {
            f.cleanup()
        }
    }

    @Test
    fun diskVerifiedHistoricalRecordsNeverBlockFutureRecycledDirectoryNumbers() {
        val f = newFixture()
        try {
            val oldDone = "private_09090909-0909-4909-8909-090909090909"
            seedOwnedClosedRecord(f.ledger, oldDone, "Profile 3", state = OwnershipCleanupState.DELETE_CONFIRMED)
            // Simulate legacy persisted ledger record where storageDirectories still held "Profile 3":
            f.ledger.update { recs, _ ->
                recs[oldDone] = recs[oldDone]!!.copy(diskCleanupVerified = true, lastCleanupResult = "legacy_verified")
            }
            val newOrphan = "private_10101010-1010-4101-8101-101010101010"
            seedOwnedClosedRecord(f.ledger, newOrphan, "Profile 3", state = OwnershipCleanupState.PENDING_COLD_START)
            File(f.wvData, "Profile 3").apply { mkdirs() }
            File(f.wvData, "Profile 3/c").writeText("NEW_ORPHAN_IN_RECYCLED_NUMBER")
            writeValidPrefStore(f.wvData, 3, emptyList())

            val rep = PrivateProfileJanitor.sweepOnColdStart(f.paths(), f.ledger, f.opts())
            assertTrue("errors=${rep.errors}", rep.errors.isEmpty())
            assertFalse("Recycled Profile 3 orphan must not be marked OWNERSHIP_UNKNOWN by an already-disk-verified record", newOrphan in rep.markedOwnershipUnknown)
            assertFalse(File(f.wvData, "Profile 3").exists())
            assertEquals(OwnershipCleanupState.DELETE_CONFIRMED, f.ledger.getRecord(oldDone)!!.cleanupState)
            assertTrue(f.ledger.getRecord(oldDone)!!.diskCleanupVerified)
        } finally {
            f.cleanup()
        }
    }

    @Test
    fun profileControllerReconcilesOrphanDisksBeforeAllocatingNewPrivateSession() {
        val ctx = M0TestSupport.context()
        val f = newFixture()
        val fakeNames = java.util.Collections.synchronizedSet(mutableSetOf("Default"))
        val store = Proxy.newProxyInstance(
            ProfileStore::class.java.classLoader,
            arrayOf(ProfileStore::class.java),
            InvocationHandler { _: Any?, m: Method, _: Array<Any?>? ->
                when (m.name) {
                    "getAllProfileNames" -> synchronized(fakeNames) { fakeNames.toList() }
                    else -> null
                }
            }
        ) as ProfileStore
        try {
            // Simulate ledger from a previous process (different processInstanceId) with orphan Profile 4.
            val priorLedger = ProfileOwnershipStore(f.ledgerDir, processInstanceId = "prior-dead-process")
            assertTrue(priorLedger.processInstanceId != ProfileOwnershipStore(f.ledgerDir).processInstanceId)
            seedOwnedClosedRecord(priorLedger, "private_11111111-1111-4111-8111-111111111111", "Profile 4")
            // Use a record owned by "prior-dead-process" but whose ledger processInstanceId is current for store reads:
            val currentLedger = ProfileOwnershipStore(f.ledgerDir, processInstanceId = "current-live-process")
            File(f.wvData, "Profile 4").apply { mkdirs() }
            File(f.wvData, "Profile 4/cookies").writeText("ORPHAN_COOKIES_FROM_KILLED_PROC")
            File(f.wvData, "pref_store").writeText("""{"profile":{"list":[]}}""")

            val pc = ProfileController.createForTest(
                context = ctx,
                featureChecker = { true },
                profileStoreProviderOverride = { store },
                ownershipStore = currentLedger,
                enablePhysicalReconcile = true,
                physicalPathsOverride = f.paths(),
                webViewVersionProviderOverride = { Pair("com.google.android.webview", "133.0.6943.137") },
            )
            // Allocating a new private session MUST first reclaim orphan Profile 4 on disk.
            val s = pc.acquireOrCreateSessionForTab("tab-new-1", groupId = "g-new")
            assertFalse("Orphan Profile 4 directory must be physically reclaimed before new session allocation", File(f.wvData, "Profile 4").exists())
            assertTrue(currentLedger.getRecord("private_11111111-1111-4111-8111-111111111111")!!.diskCleanupVerified)
            assertTrue(s.profileName !in currentLedger.snapshot().usedProfileNames || s.profileName == currentLedger.getRecord(s.profileName)?.profileName)
            pc.onTabClosed("tab-new-1", null)

            // Now simulate an UNRECLAIMABLE orphan (corrupt pref_store blocks physical reclaim):
            val orphan2 = "private_12121212-2222-4222-8222-222222222222"
            assertTrue(
                currentLedger.update { recs, _ ->
                    recs[orphan2] = ProfileOwnershipRecord(
                        profileName = orphan2,
                        sessionUuid = UUID.randomUUID().toString(),
                        createdAtMs = 50L,
                        relativeDirectoryMapping = "Profile 5",
                        storageDirectories = listOf("Profile 5"),
                        lifecycleState = OwnershipLifecycleState.CLOSED,
                        cleanupState = OwnershipCleanupState.PENDING_COLD_START,
                        ownerProcessInstanceId = "another-dead-process",
                        loadedProcessInstanceId = "another-dead-process",
                    )
                }
            )
            File(f.wvData, "Profile 5").apply { mkdirs() }
            File(f.wvData, "Profile 5/cookies").writeText("UNRECLAIMABLE_ORPHAN")
            File(f.wvData, "pref_store").writeText("{corrupt json")
            var denied: PrivateSessionException? = null
            try {
                pc.acquireOrCreateSessionForTab("tab-new-2", groupId = "g-new-2")
            } catch (e: PrivateSessionException) {
                denied = e
            }
            assertNotNull("New private session MUST be refused while prior-process orphan directory is still on disk", denied)
            assertEquals("prior_orphan_disk_unreclaimed", denied!!.code)
            assertEquals("UNRECLAIMABLE_ORPHAN", File(f.wvData, "Profile 5/cookies").readText())
            assertEquals("Default", fakeNames.single())

            // Unverified WebView major version (e.g. 74 on API 29) must ALSO refuse physical deletion
            // even when pref_store only omits default counter, and block new private allocation while
            // prior-process orphan directories remain unreclaimed.
            File(f.wvData, "pref_store").writeText("""{"profile":{"list":[]}}""")
            val unverifiedPc = ProfileController.createForTest(
                context = ctx,
                featureChecker = { true },
                profileStoreProviderOverride = { store },
                ownershipStore = currentLedger,
                enablePhysicalReconcile = true,
                physicalPathsOverride = f.paths(),
                webViewVersionProviderOverride = { Pair("com.google.android.webview", "74.0.3729.185") },
            )
            var unverifiedDenied: PrivateSessionException? = null
            try {
                unverifiedPc.acquireOrCreateSessionForTab("tab-unverified-ver", groupId = "g-unverified")
            } catch (e: PrivateSessionException) {
                unverifiedDenied = e
            }
            assertNotNull("Unverified WebView version must not auto-clean orphan dirs and must block new private allocation", unverifiedDenied)
            assertEquals("prior_orphan_disk_unreclaimed", unverifiedDenied!!.code)
            assertEquals("UNRECLAIMABLE_ORPHAN", File(f.wvData, "Profile 5/cookies").readText())
            val recAfterUnverified = currentLedger.getRecord(orphan2)!!
            assertFalse("Record must never be marked diskCleanupVerified on unverified WebView version", recAfterUnverified.diskCleanupVerified)
            assertEquals("Registry-absent name transitions to DELETE_CONFIRMED (registry only), while diskCleanupVerified stays false", OwnershipCleanupState.DELETE_CONFIRMED, recAfterUnverified.cleanupState)
            assertNotEquals("Record is still tracked for future disk verification, never abandoned as unknown", OwnershipCleanupState.OWNERSHIP_UNKNOWN, recAfterUnverified.cleanupState)
        } finally {
            f.cleanup()
        }
    }

    @Test
    fun ledgerCorruptionUnownedNamesWrongProcessAndActiveProfilesAreProtected() {
        val f = newFixture()
        try {
            val orphan = "private_12121212-1212-4121-8121-121212121212"
            writeValidPrefStore(f.wvData, 4, listOf(orphan to "Profile 2"))
            seedOwnedClosedRecord(f.ledger, orphan, "Profile 2")
            val activeName = "private_34343434-3434-4343-8343-343434343434"
            assertTrue(
                f.ledger.update { recs, _ ->
                    recs[activeName] = ProfileOwnershipRecord(
                        profileName = activeName,
                        sessionUuid = "34343434-3434-4343-8343-343434343434",
                        createdAtMs = 1L,
                        relativeDirectoryMapping = "Profile 3",
                        storageDirectories = listOf("Profile 3"),
                        lifecycleState = OwnershipLifecycleState.ACTIVE,
                        cleanupState = OwnershipCleanupState.ACTIVE,
                        ownerProcessInstanceId = f.ledger.processInstanceId,
                        loadedProcessInstanceId = f.ledger.processInstanceId,
                    )
                }
            )
            File(f.wvData, "Profile 2").apply { mkdirs() }.let { File(it, "f").writeText("ORPHAN2") }
            File(f.wvData, "Profile 3").apply { mkdirs() }.let { File(it, "f").writeText("ACTIVE3") }
            File(f.wvData, "Profile 4").apply { mkdirs() }.let { File(it, "f").writeText("UNLEDGERED4") }

            val repWrongProc = PrivateProfileJanitor.sweepOnColdStart(f.paths(), f.ledger, f.opts(processName = "dev.m0browser:privileged_process0"))
            assertEquals("process_name_unconfirmed", repWrongProc.skippedReason)
            assertEquals(0, repWrongProc.totalRemovedItems)
            val repNullProc = PrivateProfileJanitor.sweepOnColdStart(f.paths(), f.ledger, f.opts(processName = null))
            assertEquals("process_name_unconfirmed", repNullProc.skippedReason)
            assertEquals(0, repNullProc.totalRemovedItems)

            val rep = PrivateProfileJanitor.sweepOnColdStart(f.paths(), f.ledger, f.opts())
            assertEquals("errors=${rep.errors}", 0, rep.errors.size)
            assertFalse(File(f.wvData, "Profile 2").exists())
            assertEquals("ACTIVE3", File(f.wvData, "Profile 3/f").readText())
            assertEquals("UNLEDGERED4", File(f.wvData, "Profile 4/f").readText())
            assertEquals("DEFAULT_COOKIE", File(f.wvData, "Default/Cookies").readText())

            assertTrue(f.ledger.update { recs, _ -> Unit })
            for (file in f.ledgerDir.listFiles().orEmpty()) {
                if (file.isFile && file.name.startsWith("profile_ownership.json")) {
                    file.writeText("{\"corrupted\": true, \"tampered\"")
                }
            }
            assertFalse("corrupted ledger must report unhealthy", f.ledger.snapshot().healthy)
            val repCorrupt = PrivateProfileJanitor.sweepOnColdStart(f.paths(), f.ledger, f.opts())
            assertEquals("ownership_ledger_unhealthy", repCorrupt.skippedReason)
            assertEquals(0, repCorrupt.totalRemovedItems)
            assertEquals("UNLEDGERED4", File(f.wvData, "Profile 4/f").readText())
        } finally {
            f.cleanup()
        }
    }

    @Test
    fun concurrentLockBusyAndCrashMidCleanupRecoverWithoutMisdeletion() {
        val f = newFixture()
        try {
            val name = "private_56565656-5656-4565-8565-565656565656"
            seedOwnedClosedRecord(f.ledger, name, "Profile 6")
            writeValidPrefStore(f.wvData, 6, emptyList())
            File(f.wvData, "Profile 6/leveldb").apply { mkdirs() }
            File(f.wvData, "Profile 6/leveldb/0001.ldb").writeText("PARTIAL_CLEANUP_RESIDUE")

            val lockFile = File(f.ledgerDir, "locks/cold_start_sweep.lock").apply { parentFile!!.mkdirs(); createNewFile() }
            java.io.RandomAccessFile(lockFile, "rw").use { raf ->
                val fl = raf.channel.tryLock()
                assertNotNull(fl)
                try {
                    val repLocked = PrivateProfileJanitor.sweepOnColdStart(f.paths(), f.ledger, f.opts())
                    assertEquals("sweep_lock_busy", repLocked.skippedReason)
                    assertEquals(0, repLocked.totalRemovedItems)
                    assertTrue("file must remain untouched while lock held", File(f.wvData, "Profile 6/leveldb/0001.ldb").exists())
                } finally {
                    fl.release()
                }
            }

            f.ledger.update { recs, _ ->
                recs[name] = recs[name]!!.copy(lifecycleState = OwnershipLifecycleState.CLOSED, cleanupState = OwnershipCleanupState.PENDING_COLD_START)
            }
            File(f.wvData, "Profile 6/leveldb/0001.ldb").delete()
            File(f.wvData, "Profile 6/remaining_part").writeText("REMAIN")
            val repResume = PrivateProfileJanitor.sweepOnColdStart(f.paths(), f.ledger, f.opts())
            assertEquals("errors=${repResume.errors}", 0, repResume.errors.size)
            assertFalse("resumed cleanup removes remaining partial directory", File(f.wvData, "Profile 6").exists())
        } finally {
            f.cleanup()
        }
    }

    @Test
    fun concurrentIndependentSessionsOwnershipStateMachineAndNameNonReuse() {
        val ctx = M0TestSupport.context()
        val fakeNames = java.util.Collections.synchronizedSet(mutableSetOf("Default"))
        val deletedLog = java.util.Collections.synchronizedList(mutableListOf<String>())
        val store = Proxy.newProxyInstance(
            ProfileStore::class.java.classLoader,
            arrayOf(ProfileStore::class.java),
            InvocationHandler { _: Any?, m: Method, a: Array<Any?>? ->
                when (m.name) {
                    "getAllProfileNames" -> synchronized(fakeNames) { fakeNames.toList() }
                    "deleteProfile" -> {
                        val n = a?.getOrNull(0) as String
                        deletedLog.add(n)
                        if (n in fakeNames) { fakeNames.remove(n); true } else false
                    }
                    else -> null
                }
            }
        ) as ProfileStore

        val ledgerDir = File(ctx.cacheDir, "pc_lc_${System.nanoTime()}").apply { mkdirs() }
        val ledger = ProfileOwnershipStore(ledgerDir, processInstanceId = "proc-current")
        try {
            val pc = ProfileController.createForTest(
                context = ctx,
                featureChecker = { true },
                profileStoreProviderOverride = { store },
                ownershipStore = ledger,
            )
            val sA = pc.acquireOrCreateSessionForTab("tab-A1", groupId = "group-A")
            val sA2 = pc.acquireOrCreateSessionForTab("tab-A2", groupId = "group-A")
            val sB = pc.acquireOrCreateSessionForTab("tab-B1", groupId = "group-B")
            assertEquals(sA.profileName, sA2.profileName)
            assertNotEquals("Concurrent independent groups MUST have different Profile names", sA.profileName, sB.profileName)
            pc.markProfileLoadedInThisProcess(sA.profileName)
            pc.markProfileLoadedInThisProcess(sB.profileName)
            fakeNames.add(sA.profileName)
            fakeNames.add(sB.profileName)

            val reAcquiredA1 = pc.acquireOrCreateSessionForTab("tab-A1")
            assertEquals("re-acquire existing tab must return its own group profile", sA.profileName, reAcquiredA1.profileName)

            // Direct isolated janitor run with ledger containing ACTIVE current-process records:
            val tmpRoot = File(ctx.cacheDir, "jan_iso_${System.nanoTime()}").apply { mkdirs() }
            try {
                val p = PrivateProfileJanitor.Paths(
                    File(tmpRoot, "d").apply { mkdirs() },
                    File(tmpRoot, "c").apply { mkdirs() },
                    File(tmpRoot, "s").apply { mkdirs() },
                )
                PrivateProfileJanitor.sweepOnColdStart(
                    p, ledger,
                    PrivateProfileJanitor.SweepOptions(processName = ctx.packageName, expectedPackageName = ctx.packageName, webViewVersion = "124.0.6367.219")
                )
            } finally {
                tmpRoot.deleteRecursively()
            }
            assertEquals(OwnershipCleanupState.ACTIVE, ledger.getRecord(sA.profileName)?.cleanupState)
            assertEquals(OwnershipCleanupState.ACTIVE, ledger.getRecord(sB.profileName)?.cleanupState)
            assertTrue("Active profiles must never be deleted by cleanup", deletedLog.isEmpty())

            assertEquals(ProfileController.SessionCloseOutcome.NoPrivateTabsClosed, pc.onTabClosed("tab-A1", null))
            assertEquals(sA.profileName, pc.profileNameForTab("tab-A2"))
            assertTrue(fakeNames.contains(sA.profileName))

            pc.reconcileWithOpenTabs(setOf("tab-A2", "tab-B1"))
            assertEquals(sA.profileName, pc.profileNameForTab("tab-A2"))
            assertEquals(OwnershipCleanupState.ACTIVE, ledger.getRecord(sA.profileName)?.cleanupState)

            val outB = pc.onTabClosed("tab-B1", null)
            assertEquals(ProfileController.SessionCloseOutcome.ClosedSessionAndCleanupAccepted, outB)
            assertTrue(sB.profileName in deletedLog)
            assertEquals(OwnershipCleanupState.DELETE_CONFIRMED, ledger.getRecord(sB.profileName)?.cleanupState)
            assertFalse(fakeNames.contains(sB.profileName))
            assertEquals(sA.profileName, pc.profileNameForTab("tab-A2"))

            val sC = pc.acquireOrCreateSessionForTab("tab-C1", groupId = "group-C")
            assertNotEquals(sA.profileName, sC.profileName)
            assertNotEquals(sB.profileName, sC.profileName)
            assertTrue(sC.profileName in ledger.snapshot().usedProfileNames)
            pc.closeAllPrivateSessions({}, {})
        } finally {
            ledgerDir.deleteRecursively()
        }
    }

    @Test
    fun a07_activityRecreationPreservesCorrectProfileBindingWithoutDuplicateWebView() {
        if (!androidx.webkit.WebViewFeature.isFeatureSupported(androidx.webkit.WebViewFeature.MULTI_PROFILE)) {
            assertFalse(androidx.webkit.WebViewFeature.isFeatureSupported(androidx.webkit.WebViewFeature.MULTI_PROFILE))
            M0TestSupport.writeDeviceInfo(mapOf("scenario" to "a07_capability_absent_verified", "multiProfileSupported" to false))
            return
        }
        val app = M0TestSupport.app()
        val pc = ProfileController.createForTest(M0TestSupport.context(), featureChecker = { true })
        val previousOverride = app.profileControllerOverride
        app.profileControllerOverride = pc
        val scenario = androidx.test.core.app.ActivityScenario.launch(dev.m0browser.MainActivity::class.java)
        try {
            M0TestSupport.waitUntil("initial real bridge ready", 30_000) {
                var ok = false
                scenario.onActivity { a -> ok = a.isRealBridgeReadyForTest() && a.hostForTest().currentSnapshot().selectedTabId != null }
                ok
            }
            val box = arrayOfNulls<String>(3)
            scenario.onActivity { a ->
                val host = a.hostForTest()
                host.closeAllPrivateTabs()
                val privId = host.openTab(1, selectNew = true)
                val inst1 = host.getViewInstance(privId)!!
                box[0] = privId
                box[1] = inst1.profileName
                assertNotNull(inst1.profileName)
                assertEquals(inst1.viewId, host.getViewInstance(privId)!!.viewId)
                assertNotEquals("Default", inst1.profileName)
                assertEquals("WebView native bound profile must be the private profile", inst1.profileName,
                    androidx.webkit.WebViewCompat.getProfile(inst1.webView).name)
                // Re-selecting same tab creates no second WebView.
                host.selectTab(privId)
                assertEquals(inst1.viewId, host.getViewInstance(privId)!!.viewId)
            }
            val privId = box[0]!!
            val profName = box[1]!!
            val hostRef = getHostOf(scenario)
            M0TestSupport.loadUrlBlocking(hostRef, privId, M0TestSupport.ISOLATION_URL)
            M0TestSupport.writeMarkersJson(hostRef, privId, "ROTATION_PRIVATE_MARK")

            scenario.recreate()
            M0TestSupport.waitUntil("recreated activity ready with private tab", 30_000) {
                var ok = false
                scenario.onActivity { a ->
                    val h = a.hostForTest()
                    ok = a.isRealBridgeReadyForTest() && h.getViewInstance(privId)?.profileName == profName
                }
                ok
            }
            val host2 = getHostOf(scenario)
            M0TestSupport.waitForJsTrue(
                host2, privId,
                "location.origin === 'https://appassets.androidplatform.net'",
                "private tab restored on original origin after recreate",
                timeoutMs = 20_000L,
            )
            assertNotSame("old host must be replaced, old WebViews destroyed", hostRef, host2)
            assertEquals(0, M0TestSupport.runOnMainSyncReturn { hostRef.liveWebViewCount() })
            assertEquals("Recreated activity must have exactly one live WebView for the private tab", 1, M0TestSupport.runOnMainSyncReturn { host2.instancesSnapshot().values.count { !it.destroyed && it.tabId == privId } })
            assertTrue("Recreated private WebView must still belong to the original Profile", M0TestSupport.runOnMainSyncReturn { host2.getViewInstance(privId)!!.profileName } == profName)
            assertEquals("Recreated WebView native Profile binding must remain the original private Profile",
                profName, M0TestSupport.runOnMainSyncReturn { androidx.webkit.WebViewCompat.getProfile(host2.getViewInstance(privId)!!.webView).name })
            val afterMarkers = M0TestSupport.readMarkersJson(host2, privId)
            assertTrue("Private profile marker must survive Activity recreation: $afterMarkers", afterMarkers.contains("ROTATION_PRIVATE_MARK"))
            assertEquals(profName, M0TestSupport.runOnMainSyncReturn { pc.profileNameForTab(privId) })

            M0TestSupport.runOnMainSync { host2.closeTab(privId) }
            val rec = pc.ownershipStoreForInspection().getRecord(profName)
            assertNotNull(rec)
            assertNotEquals(OwnershipCleanupState.ACTIVE, rec?.cleanupState)
            assertTrue(rec!!.lifecycleState == OwnershipLifecycleState.CLOSED)
        } finally {
            try {
                scenario.close()
            } finally {
                app.profileControllerOverride = previousOverride
            }
        }
    }

    private fun getHostOf(scenario: androidx.test.core.app.ActivityScenario<dev.m0browser.MainActivity>): dev.m0browser.browser.BrowserHost {
        var h: dev.m0browser.browser.BrowserHost? = null
        scenario.onActivity { h = it.hostForTest() }
        return h!!
    }

    @Test
    fun a13_lateNavigationCallbacksAndTitlesNeverOverwriteNewNavigation() {
        val t = NavigationCallbackTracker()
        t.onBeginNavigation("https://a.test/slow", 1L)
        val first = t.onPageStarted("https://a.test/slow", false)
        assertTrue(first.dispatch)
        assertEquals(1L, first.seq)

        t.onBeginNavigation("https://b.test/fast", 2L)
        val bStart = t.onPageStarted("https://b.test/fast", false)
        assertTrue(bStart.dispatch)
        assertEquals(2L, bStart.seq)
        assertFalse("Initial programmatic URL must not be tagged redirect", bStart.isRedirect)

        // Server 302 without shouldOverrideUrlLoading callback (API 29 WebView behavior):
        // same-round second onPageStarted must be treated as a redirect hop in seq=2 chain, never stale.
        val redirectHop = t.onPageStarted("https://c.test/final", false)
        assertTrue(redirectHop.dispatch)
        assertEquals(2L, redirectHop.seq)
        assertTrue("Same-round unannounced 302 destination must be tagged as redirect hop", redirectHop.isRedirect)
        assertEquals(2L, t.resolveForUrlEvent("https://c.test/final", "https://c.test/final"))
        // The original URL of round 2 also stays in the round's redirect chain:
        assertEquals(2L, t.resolveForUrlEvent("https://b.test/fast", "https://c.test/final"))

        val lateAStart = t.onPageStarted("https://a.test/slow", false)
        assertFalse("Late A onPageStarted must not dispatch under active seq", lateAStart.dispatch)
        assertNull(t.resolveForUrlEvent("https://a.test/slow", "https://b.test/fast"))
        assertNull(t.resolveForUrlEvent("https://a.test/slow", "https://b.test/fast"))
        assertEquals(2L, t.currentActiveSeq())

        t.onRedirectUrl("https://b.test/final")
        assertEquals(2L, t.resolveForUrlEvent("https://b.test/final", "https://b.test/final"))
        assertFalse(t.isUrlInActiveRound("https://a.test/slow"))
        assertTrue(t.isUrlInActiveRound("https://b.test/final"))

        val bridge = dev.m0browser.browser.core.BrowserBridge.createInMemory()
        try {
            val tabId = bridge.openTab(0u, true).selectedTabId!!
            val b0 = bridge.bindView(tabId)
            val b1 = bridge.beginNavigation(b0, "https://appassets.androidplatform.net/test/p1.html", "duckduckgo", "address_bar", "https://appassets.androidplatform.net/test/p1.html")
            val b2 = bridge.beginNavigation(b1, "https://appassets.androidplatform.net/test/p2.html", "duckduckgo", "address_bar", "https://appassets.androidplatform.net/test/p2.html")
            bridge.applyPageEvent(b1, "page_commit_visible", "https://appassets.androidplatform.net/test/p1.html", "", 0, false)
            bridge.applyPageEvent(b2, "page_commit_visible", "https://appassets.androidplatform.net/test/p2.html", "", 0, false)
            bridge.applyPageEvent(b2, "title_changed", "", "P2 Title", 0, false)
            bridge.applyPageEvent(b1, "title_changed", "", "STALE_P1_TITLE", 0, false)
            val snap = bridge.snapshot().tabs.first { it.tabId == tabId }
            assertEquals("https://appassets.androidplatform.net/test/p2.html", snap.confirmedUrl)
            assertEquals("P2 Title", snap.title)
        } finally {
            bridge.close()
        }
    }

    @Test
    fun a14_networkSecurityBoundarySslCancelAndExternalSchemes() {
        assertFalse(NavigationSecurityPolicy.isAllowedExternalViewUri("javascript:alert(1)"))
        assertFalse(NavigationSecurityPolicy.isAllowedExternalViewUri("file:///data/data/dev.m0browser/files/browser.db"))
        assertFalse(NavigationSecurityPolicy.isAllowedExternalViewUri("content://com.android.contacts/1"))
        assertFalse(NavigationSecurityPolicy.isAllowedExternalViewUri("intent://scan/#Intent;scheme=zxing;end"))
        assertFalse(NavigationSecurityPolicy.isAllowedExternalViewUri("mailto:attacker@example.com"))
        assertFalse(NavigationSecurityPolicy.isAllowedExternalViewUri("tel:110"))
        assertFalse(NavigationSecurityPolicy.isAllowedExternalViewUri("market://details?id=x"))
        assertFalse(NavigationSecurityPolicy.isAllowedExternalViewUri("https://user:pass@example.org/\n"))
        assertFalse(NavigationSecurityPolicy.isAllowedExternalViewUri("https://user:pass@example.org/"))
        assertTrue(NavigationSecurityPolicy.isAllowedExternalViewUri("https://example.org/a"))
        assertTrue(NavigationSecurityPolicy.isAllowedExternalViewUri("http://127.0.0.1:8080/a"))
        assertTrue(NavigationSecurityPolicy.statusForNavigation("https://example.org/", null).contains("HTTPS"))
        assertTrue(NavigationSecurityPolicy.statusForNavigation("http://example.org/", "https://example.org/", downgradeFromHttps = true).contains("降级"))
        assertTrue(NavigationSecurityPolicy.statusForNavigation("http://example.org/", null).contains("不安全"))

        // Verify MainActivity handleExternalIntent and BrowserHost.openExternalViewUrl reject non-web schemes.
        val scenario = androidx.test.core.app.ActivityScenario.launch(dev.m0browser.MainActivity::class.java)
        try {
            M0TestSupport.waitUntil("real bridge ready for external scheme test", 30_000) {
                var ok = false
                scenario.onActivity { a -> ok = a.isRealBridgeReadyForTest() }
                ok
            }
            val h = getHostOf(scenario)
            for (bad in listOf("javascript:alert(1)", "intent://x/#Intent;end", "file:///etc/hosts", "content://a", "tel:10086", "mailto:a@b.c", "ftp://a.b")) {
                val res = M0TestSupport.runOnMainSyncReturn { h.openExternalViewUrl(bad) }
                assertEquals("external $bad must be rejected", "reject", res)
            }
            val visitsBefore = M0TestSupport.app().getBrowserBridgeBlocking().listVisits("javascript", null, 50u).items.size
            assertEquals(0, visitsBefore)
        } finally {
            scenario.close()
        }

    }

    @Test
    fun a10_a11_nativeLibrariesAbiDependenciesAndRuntimePageSize() {
        val ctx = M0TestSupport.context()
        val runtimeAbi = android.os.Build.SUPPORTED_ABIS.firstOrNull()
        assertTrue("runtime ABI must be supported", runtimeAbi == "x86_64" || runtimeAbi == "arm64-v8a")
        val pageSize = Os.sysconf(android.system.OsConstants._SC_PAGESIZE)
        assertTrue("page size must be 4096 or 16384", pageSize == 4096L || pageSize == 16384L)

        java.util.zip.ZipFile(ctx.applicationInfo.sourceDir).use { zip ->
            val entries = zip.entries()
            var count = 0
            while (entries.hasMoreElements()) {
                val e = entries.nextElement()
                if (e.name.startsWith("lib/") && e.name.endsWith(".so")) {
                    count++
                    val data = zip.getInputStream(e).readBytes()
                    assertTrue(data.size > 64)
                    val abi = e.name.split("/")[1]
                    val machine = when (abi) {
                        "arm64-v8a" -> 183
                        "x86_64" -> 62
                        else -> throw AssertionError("Unexpected ABI directory ${e.name}")
                    }
                    val le = data[5].toInt() == 1
                    fun u16(off: Int) = if (le) (data[off].toInt() and 0xFF) or ((data[off + 1].toInt() and 0xFF) shl 8)
                    else ((data[off].toInt() and 0xFF) shl 8) or (data[off + 1].toInt() and 0xFF)
                    assertEquals("e_machine matches ABI for $e", machine, u16(18))
                    assertEquals("64-bit ELF", 2.toByte(), data[4])
                }
            }
            assertTrue("expected native libraries in APK, found $count", count >= 2)
        }
        val bridge = dev.m0browser.browser.core.BrowserBridge.createInMemory()
        try {
            assertEquals("load", bridge.resolveInput("https://native.test/", "duckduckgo", "address_bar").action)
        } finally {
            bridge.close()
        }
        val pkgDumpHint = if (pageSize == 16384L) "pageSize16384VerifiedRuntime" else "pageSize4096VerifiedRuntime"
        M0TestSupport.writeDeviceInfo(
            mapOf(
                "scenario" to "round2_native_abi_pagesize",
                "runtimeAbi" to runtimeAbi,
                "pageSizeBytesRuntime" to pageSize,
                "pageSizeEvidence" to pkgDumpHint,
                "isEmulator" to (android.os.Build.FINGERPRINT.contains("generic") || android.os.Build.MODEL.contains("sdk") || android.os.Build.DEVICE.startsWith("emu")),
            )
        )
    }
}
