package dev.m0browser.test

import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.m0browser.browser.ProfileController
import dev.m0browser.browser.PrivateSessionException
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class PrivateIsolationTest {
    @Test
    fun t03_normal_privateA_sameRound_privateB_isolationMatrix() {
        val pc = ProfileController.createForApp(M0TestSupport.context())
        M0TestSupport.writeDeviceInfo(mapOf("scenario" to "t03_isolation_matrix", "multiProfile" to pc.isFeatureSupportedNow()))

        if (!pc.isFeatureSupportedNow()) {
            // Capability-absent device: must refuse private explicitly while normal browsing works.
            val (_, host) = M0TestSupport.createHostOnly(pc)
            try {
                val normalId = M0TestSupport.runOnMainSyncReturn { host.openTab(0, true) }
                M0TestSupport.loadUrlBlocking(host, normalId, M0TestSupport.ISOLATION_URL)
                M0TestSupport.writeMarkersJson(host, normalId, "NORMAL_ONLY_T03")
                val err = try {
                    M0TestSupport.runOnMainSyncReturn { host.openTab(1, true) }
                    null
                } catch (e: PrivateSessionException) {
                    e
                }
                assertNotNull("private tab must be refused when MULTI_PROFILE unsupported", err)
                assertEquals("multi_profile_unsupported", err!!.code)
                assertEquals(0, M0TestSupport.runOnMainSyncReturn { host.livePrivateWebViewCount() })
                val after = M0TestSupport.readMarkersJson(host, normalId)
                assertTrue(after.contains("NORMAL_ONLY_T03"))
            } finally {
                M0TestSupport.teardownHost(host)
            }
            return
        }

        val initialCleanup = M0TestSupport.runOnMainSyncReturn { pc.cleanupOrphanedProfilesOnStartup() }
        assertTrue(initialCleanup.multiProfileSupported)

        val (_, host) = M0TestSupport.createHostOnly(pc)
        var profileAName: String? = null
        var profileBName: String? = null
        try {
            // 1. Normal window writes markers on controlled HTTPS origin.
            val normalId = M0TestSupport.runOnMainSyncReturn { host.openTab(0, true) }
            M0TestSupport.loadUrlBlocking(host, normalId, M0TestSupport.ISOLATION_URL)
            M0TestSupport.writeMarkersJson(host, normalId, "NORMAL_T03_VALUE")
            val normalRead1 = M0TestSupport.readMarkersJson(host, normalId)
            assertAllChannelsContain("normal initial", normalRead1, "NORMAL_T03_VALUE")

            // 2. Private session A, tab A1: READ BEFORE WRITE -> must not see normal markers.
            val privateA1 = M0TestSupport.runOnMainSyncReturn { host.openTab(1, true) }
            profileAName = M0TestSupport.runOnMainSyncReturn { pc.profileNameForTab(privateA1) }
            assertNotNull(profileAName)
            assertTrue(ProfileController.isPrivateProfileName(profileAName!!))
            assertEquals("live private view must run in session A profile", profileAName, M0TestSupport.runOnMainSyncReturn { host.getViewInstance(privateA1)?.profileName })

            M0TestSupport.loadUrlBlocking(host, privateA1, M0TestSupport.ISOLATION_URL)
            val privateBeforeWrite = M0TestSupport.readMarkersJson(host, privateA1)
            assertAllChannelsDoNotContain("private A before write (must not see normal)", privateBeforeWrite, "NORMAL_T03_VALUE")
            assertAllChannelsEmpty("private A before any write", privateBeforeWrite)

            // Write private A markers.
            M0TestSupport.writeMarkersJson(host, privateA1, "PRIVATE_A_T03")
            val privateAReadAfterWrite = M0TestSupport.readMarkersJson(host, privateA1)
            assertAllChannelsContain("private A after write", privateAReadAfterWrite, "PRIVATE_A_T03")
            assertAllChannelsDoNotContain("private A must not contain normal", privateAReadAfterWrite, "NORMAL_T03_VALUE")

            // 3. Second tab in SAME private session shares profile & markers (does not switch to A? both A tabs must share).
            val privateA2 = M0TestSupport.runOnMainSyncReturn { host.openTab(1, true) }
            val profileA2Name = M0TestSupport.runOnMainSyncReturn { pc.profileNameForTab(privateA2) }
            assertEquals("same private session must share profile", profileAName, profileA2Name)
            M0TestSupport.loadUrlBlocking(host, privateA2, M0TestSupport.ISOLATION_URL)
            val a2Read = M0TestSupport.readMarkersJson(host, privateA2)
            assertAllChannelsContain("second tab in session A must share A markers", a2Read, "PRIVATE_A_T03")
            assertAllChannelsDoNotContain("A2 must not see normal markers", a2Read, "NORMAL_T03_VALUE")

            // Meanwhile normal window still keeps its own marker.
            M0TestSupport.runOnMainSync { host.selectTab(normalId) }
            val normalDuringPrivate = M0TestSupport.readMarkersJson(host, normalId)
            assertAllChannelsContain("normal marker intact while private open", normalDuringPrivate, "NORMAL_T03_VALUE")
            assertAllChannelsDoNotContain("normal must NOT see private A marker", normalDuringPrivate, "PRIVATE_A_T03")

            // 4. Close ALL private tabs -> sessions closed, WebViews destroyed, deleteProfile called.
            // On Chromium, AwBrowserContextStore keeps the loaded instance alive for the entire
            // process: deleteProfile throws IllegalStateException("Cannot delete in-use profile ...").
            // Per design §5.5, that name is marked pending and cleaned on next cold start; what MUST
            // hold immediately in-process is: 0 private WebViews, name never reused, no session pause.
            M0TestSupport.runOnMainSync { host.closeAllPrivateTabs() }
            assertEquals(0, M0TestSupport.runOnMainSyncReturn { host.livePrivateWebViewCount() })
            assertFalse("Expected in-use deferral must NEVER pause new private sessions", pc.privateSessionPaused)
            assertNotEquals(dev.m0browser.browser.PrivateCleanupState.PausedNeedsUpdate, pc.statusState)

            // 5. Open brand-new private session B -> read BEFORE write -> must see neither A nor normal markers.
            val privateB = M0TestSupport.runOnMainSyncReturn { host.openTab(1, true) }
            profileBName = M0TestSupport.runOnMainSyncReturn { pc.profileNameForTab(privateB) }
            assertNotNull(profileBName)
            assertNotEquals("B must never reuse A's profile name", profileAName, profileBName)
            assertTrue(ProfileController.isPrivateProfileName(profileBName!!))
            assertEquals(profileBName, M0TestSupport.runOnMainSyncReturn { host.getViewInstance(privateB)?.profileName })
            M0TestSupport.loadUrlBlocking(host, privateB, M0TestSupport.ISOLATION_URL)
            val bBeforeWrite = M0TestSupport.readMarkersJson(host, privateB)
            assertAllChannelsDoNotContain("B before write must not contain A marker", bBeforeWrite, "PRIVATE_A_T03")
            assertAllChannelsDoNotContain("B before write must not contain normal marker", bBeforeWrite, "NORMAL_T03_VALUE")
            assertAllChannelsEmpty("B before write must be completely empty across all 4 storage APIs", bBeforeWrite)

            M0TestSupport.writeMarkersJson(host, privateB, "PRIVATE_B_T03")

            // 6. Return to normal window -> normal markers intact, neither A nor B leaked.
            M0TestSupport.runOnMainSync { host.selectTab(normalId) }
            val normalFinal = M0TestSupport.readMarkersJson(host, normalId)
            assertAllChannelsContain("normal marker still intact at end", normalFinal, "NORMAL_T03_VALUE")
            assertAllChannelsDoNotContain("normal end must not have A", normalFinal, "PRIVATE_A_T03")
            assertAllChannelsDoNotContain("normal end must not have B", normalFinal, "PRIVATE_B_T03")

            // 7. Close B as well -> clean teardown. Repeat rapid open/close cycles to prove that
            // Chromium's in-process in-use IllegalStateException never trips the pause breaker.
            M0TestSupport.runOnMainSync { host.closeAllPrivateTabs() }
            val previouslyUsedNames = mutableSetOf(profileAName, profileBName)
            repeat(4) { round ->
                val tid = M0TestSupport.runOnMainSyncReturn { host.openTab(1, true) }
                val pname = M0TestSupport.runOnMainSyncReturn { pc.profileNameForTab(tid) }!!
                assertFalse("profile name must never be reused in process", pname in previouslyUsedNames)
                previouslyUsedNames.add(pname)
                M0TestSupport.loadUrlBlocking(host, tid, M0TestSupport.ISOLATION_URL)
                val m = M0TestSupport.readMarkersJson(host, tid)
                assertAllChannelsEmpty("cycle $round fresh profile empty before write", m)
                M0TestSupport.runOnMainSync { host.closeAllPrivateTabs() }
                assertEquals(0, M0TestSupport.runOnMainSyncReturn { host.livePrivateWebViewCount() })
                assertFalse("cycle $round must not pause private sessions", pc.privateSessionPaused)
            }
        } finally {
            M0TestSupport.runOnMainSync {
                M0TestSupport.teardownHost(host)
                host.releaseAll()
                pc.closeAllPrivateSessions({}, {})
            }
        }
    }


    private fun fieldsOf(jsonStr: String): Map<String, String> {
        val out = mutableMapOf<String, String>()
        val re = Regex("\"(cookie|ls|idb|cacheMarker)\":\"([^\"]*)\"")
        for (m in re.findAll(jsonStr)) {
            out[m.groupValues[1]] = m.groupValues[2]
        }
        return out
    }

    private fun assertAllChannelsContain(label: String, jsonStr: String, token: String) {
        val map = fieldsOf(jsonStr)
        assertEquals("expected 4 storage channels in $label, raw=$jsonStr", setOf("cookie", "ls", "idb", "cacheMarker"), map.keys)
        for ((k, v) in map) {
            assertTrue("[$label] channel $k='$v' should contain '$token' (full=$jsonStr)", v.contains(token))
        }
    }

    private fun assertAllChannelsDoNotContain(label: String, jsonStr: String, token: String) {
        val map = fieldsOf(jsonStr)
        assertEquals("expected 4 storage channels in $label, raw=$jsonStr", setOf("cookie", "ls", "idb", "cacheMarker"), map.keys)
        for ((k, v) in map) {
            assertFalse("[$label] channel $k='$v' must NOT contain '$token' (full=$jsonStr)", v.contains(token))
        }
    }

    private fun assertAllChannelsEmpty(label: String, jsonStr: String) {
        val map = fieldsOf(jsonStr)
        assertEquals("expected 4 storage channels in $label, raw=$jsonStr", setOf("cookie", "ls", "idb", "cacheMarker"), map.keys)
        for ((k, v) in map) {
            assertEquals("[$label] channel $k must be empty before write, got '$v' (full=$jsonStr)", "", v)
        }
    }
}
