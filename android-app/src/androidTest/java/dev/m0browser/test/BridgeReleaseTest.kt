package dev.m0browser.test

import android.content.pm.ApplicationInfo
import android.system.Os
import android.system.OsConstants
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.m0browser.browser.core.BridgeException
import dev.m0browser.browser.core.BrowserBridge
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * T10: Runs against the minified, non-debuggable Release APK (testBuildType=release).
 * Validates native .so loading via JNA, UniFFI Kotlin bindings after R8 obfuscation, and SQLite read/write
 * persisting across close/reopen. Also verifies ELF PT_LOAD alignment on the installed native library.
 */
@RunWith(AndroidJUnit4::class)
class BridgeReleaseTest {
    @Test
    fun t10_minifiedReleaseLoadsNativeAndPersistsSqlite() {
        val context = M0TestSupport.context()
        val flags = context.applicationInfo.flags
        val debuggable = (flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0

        val pageSize = try {
            Os.sysconf(OsConstants._SC_PAGESIZE)
        } catch (t: Throwable) {
            -1L
        }
        val abi = android.os.Build.SUPPORTED_ABIS.firstOrNull() ?: "unknown"

        // 1. UniFFI round-trip on isolated database file.
        val dbFile = File(context.cacheDir, "t10_bridge_test_${System.nanoTime()}.db")
        dbFile.delete()
        run {
            val bridge = BrowserBridge(dbFile.absolutePath)
            try {
                val d1 = bridge.resolveInput("example.org/a", "duckduckgo", "address_bar")
                assertEquals("load", d1.action)
                assertEquals("https://example.org/a", d1.url)

                val d2 = bridge.resolveInput("安卓 Rust 浏览器", "duckduckgo", "address_bar")
                assertEquals("search", d2.action)
                assertEquals("https://duckduckgo.com/?q=%E5%AE%89%E5%8D%93%20Rust%20%E6%B5%8F%E8%A7%88%E5%99%A8", d2.url)

                val snap = bridge.openTab(0u, true)
                val tabId = snap.selectedTabId ?: throw AssertionError("selected tab id null")

                // Typed UniFFI error contract on minified release (regression: BufferUnderflowException
                // when BridgeError was derived as uniffi::Enum with EnumShape::Enum).
                val notFound = try {
                    bridge.saveBookmark("nonexistent-tab-id")
                    null
                } catch (e: BridgeException) {
                    e
                }
                assertTrue("Missing tab must throw typed BridgeException.TabNotFound, got $notFound", notFound is BridgeException.TabNotFound)
                assertEquals("TabNotFound", notFound?.message)

                // Simulate confirmed navigation via applyPageEvent -> persists visit into SQLite
                val binding = bridge.bindView(tabId)
                val b2 = bridge.beginNavigation(binding, "https://release.test/page", "duckduckgo", "address_bar", "https://release.test/page")
                bridge.applyPageEvent(b2, "page_started", "https://release.test/page", "", 0, false)
                bridge.applyPageEvent(b2, "page_commit_visible", "https://release.test/page", "", 0, false)
                val fin = bridge.applyPageEvent(b2, "page_finished", "https://release.test/page", "", 0, false)
                assertEquals(1, fin.persistedVisitCount.toInt())

                val bmId = bridge.saveBookmark(tabId)
                assertTrue(bmId.startsWith("bm-"))
                assertEquals(1, bridge.listBookmarks("release.test", null, 10u).items.size)

                // Save normal snapshot to test file persistence
                assertTrue(bridge.saveTabSnapshotNow(tabId) || bridge.saveTabSnapshotNow(tabId))
            } finally {
                bridge.close()
            }
        }

        // 2. Reopen SQLite file in a fresh bridge instance -> data persisted.
        run {
            val reopened = BrowserBridge(dbFile.absolutePath)
            try {
                val bms = reopened.listBookmarks("", null, 10u)
                assertEquals("SQLite bookmark must survive reopen", 1, bms.items.size)
                assertEquals("https://release.test/page", bms.items[0].url)
                val visits = reopened.listVisits("", null, 10u)
                assertEquals("SQLite visit must survive reopen", 1, visits.items.size)
                assertEquals("https://release.test/page", visits.items[0].url)
            } finally {
                reopened.close()
            }
        }
        dbFile.delete()

        // 3. Inspect bundled native library inside the APK (lib/arm64-v8a/libbrowser_bridge.so or x86_64) for 16KB ELF align.
        val apkNativeAlignment = verifyNativeLibrariesFromSourceDir()
        val nativeLibOk = apkNativeAlignment
        val infoFile = M0TestSupport.writeDeviceInfo(
            mapOf(
                "scenario" to "t10_release_minified",
                "testBuildDebuggableFlag" to debuggable,
                "isMinifiedReleaseExpected" to true,
                "nativeElfAlignmentVerified" to nativeLibOk,
            )
        )

        // T10 requirement: test runs on non-debuggable Release.
        assertFalse("Release APK must NOT have FLAG_DEBUGGABLE set (got debuggable=$debuggable, abi=$abi, pageSize=$pageSize)", debuggable)
        assertTrue("Native ELF PT_LOAD segments must be aligned >= 16384", nativeLibOk)
        assertTrue("info written: ${infoFile.absolutePath}", infoFile.exists())

        // Optional strict environment assertions supplied by CI matrix via `am instrument -e ...`.
        val arguments = InstrumentationRegistry.getArguments()
        arguments.getString("expectPageSize")?.let { expectedStr ->
            assertEquals("Device page size must match expected emulator configuration", expectedStr.toLong(), pageSize)
        }
        arguments.getString("expectAbi")?.let { expectedAbi ->
            assertEquals("Runtime ABI must match matrix target", expectedAbi, android.os.Build.SUPPORTED_ABIS[0])
        }
    }

    private fun verifyNativeLibrariesFromSourceDir(): Boolean {
        val context = M0TestSupport.context()
        val sourceDir = context.applicationInfo.sourceDir
        // Parse APK zip entries for lib/<abi>/*.so and inspect PT_LOAD p_align of arm64-v8a / x86_64.
        java.util.zip.ZipFile(sourceDir).use { zip ->
            val entries = zip.entries()
            var found = 0
            while (entries.hasMoreElements()) {
                val e = entries.nextElement()
                if (e.name.startsWith("lib/") && e.name.endsWith(".so") &&
                    (e.name.startsWith("lib/arm64-v8a/") || e.name.startsWith("lib/x86_64/"))
                ) {
                    val bytes = zip.getInputStream(e).readBytes()
                    if (!elfHas16kLoadAlignment(bytes)) {
                        throw AssertionError("ELF PT_LOAD alignment < 16K for ${e.name}")
                    }
                    found++
                }
            }
            return found > 0
        }
    }

    private fun elfHas16kLoadAlignment(bytes: ByteArray): Boolean {
        if (bytes.size < 64 || bytes[0] != 0x7f.toByte() || bytes[1] != 'E'.code.toByte()) return false
        val littleEndian = bytes[5] == 1.toByte()
        fun read16(off: Int): Int {
            val b0 = bytes[off].toInt() and 0xFF
            val b1 = bytes[off + 1].toInt() and 0xFF
            return if (littleEndian) b0 or (b1 shl 8) else (b0 shl 8) or b1
        }
        fun read64(off: Int): Long {
            var r = 0L
            if (littleEndian) {
                for (i in 7 downTo 0) r = (r shl 8) or (bytes[off + i].toLong() and 0xFF)
            } else {
                for (i in 0 until 8) r = (r shl 8) or (bytes[off + i].toLong() and 0xFF)
            }
            return r
        }
        val is64 = bytes[4] == 2.toByte()
        val phOff: Long
        val phEntSize: Int
        val phNum: Int
        if (is64) {
            phOff = read64(32)
            phEntSize = read16(54)
            phNum = read16(56)
        } else {
            phOff = read16(28).toLong()
            phEntSize = read16(42)
            phNum = read16(44)
        }
        var sawLoad = false
        for (i in 0 until phNum) {
            val off = (phOff + i * phEntSize).toInt()
            val pType = if (littleEndian) {
                (bytes[off].toInt() and 0xFF) or ((bytes[off + 1].toInt() and 0xFF) shl 8) or
                    ((bytes[off + 2].toInt() and 0xFF) shl 16) or ((bytes[off + 3].toInt() and 0xFF) shl 24)
            } else {
                ((bytes[off].toInt() and 0xFF) shl 24) or ((bytes[off + 1].toInt() and 0xFF) shl 16) or
                    ((bytes[off + 2].toInt() and 0xFF) shl 8) or (bytes[off + 3].toInt() and 0xFF)
            }
            if (pType == 1) { // PT_LOAD
                sawLoad = true
                val align = if (is64) read64(off + 48) else read16(off + 28).toLong()
                if (align < 16384L) return false
            }
        }
        return sawLoad
    }
}
