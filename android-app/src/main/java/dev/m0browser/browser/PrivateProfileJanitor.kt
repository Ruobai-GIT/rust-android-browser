package dev.m0browser.browser

import android.app.Application
import android.content.Context
import android.util.Log
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream

/**
 * Cold-start disk sweep for leftover named (private) Chromium profiles.
 *
 * Why this exists (verified against Chromium 124 sources):
 * - Chromium maps profile names to relative directories `Profile <N>` under `app_webview` (storage)
 *   and `cache/WebView` (HTTP cache), recorded in `app_webview/pref_store` under
 *   `{"profile": {"list": [{"name": ..., "path": ...}], "counter": N}}`.
 * - `JsonPrefStore` flushes asynchronously (batched writer / foreground-loss commit). When the
 *   process is killed with SIGKILL (`Process.killProcess`), `pref_store` on disk can still contain a
 *   rolled-back `profile.counter` and lack the newest `profile.list` entry, while IndexedDB LevelDB
 *   files inside `app_webview/Profile <N>` HAVE already hit disk.
 * - A later cold start can then hand the same `Profile <N>` directory to a brand-new profile name,
 *   exposing stale IndexedDB data. Also, `ProfileStore.getAllProfileNames()` only lists what
 *   `pref_store` knew about, so such an untracked directory would never be enumerated.
 *
 * Contract:
 * - MUST run synchronously at the start of `Application.onCreate()` in the MAIN process only,
 *   BEFORE any `android.webkit` / `androidx.webkit` / `ProfileStore` call initializes Chromium's
 *   `PrefService` (otherwise Chromium holds stale prefs in memory and overwrites `pref_store`).
 * - NEVER touches the `Default` profile (`app_webview/Default`, `cache/WebView/Default`,
 *   `WebViewProfilePrefsDefault*`) or non-private named profiles.
 */
object PrivateProfileJanitor {
    private const val TAG = "PrivateJanitor"
    private val PROFILE_DIR_REGEX = Regex("^Profile ([1-9][0-9]*)$")

    data class Paths(
        val webViewDataDir: File,      // <dataDir>/app_webview
        val webViewCacheDir: File,     // <cacheDir>/WebView
        val sharedPrefsDir: File,      // <dataDir>/shared_prefs
    )

    data class Report(
        val removedStorageDirs: Int,
        val removedCacheDirs: Int,
        val removedPrefsFiles: Int,
        val removedPrefStore: Boolean,
        val errors: List<String>,
    ) {
        val totalRemovedItems: Int
            get() = removedStorageDirs + removedCacheDirs + removedPrefsFiles + (if (removedPrefStore) 1 else 0)
    }

    fun isMainAppProcess(context: Context): Boolean {
        val pkg = context.packageName
        val proc = try {
            Application.getProcessName()
        } catch (_: Throwable) {
            null
        } ?: readProcessNameFallback()
        // Unknown process name: only run when confident (null on very old OEM builds -> allow main).
        return proc == null || proc == pkg
    }

    private fun readProcessNameFallback(): String? = try {
        File("/proc/self/cmdline").readBytes()
            .takeWhile { it.toInt() != 0 }
            .toByteArray()
            .toString(Charsets.UTF_8)
            .trim()
            .ifEmpty { null }
    } catch (_: Throwable) {
        null
    }

    fun defaultPaths(context: Context): Paths {
        val dataDir = context.applicationInfo.dataDir?.let { File(it) } ?: context.filesDir.parentFile!!
        return Paths(
            webViewDataDir = File(dataDir, "app_webview"),
            webViewCacheDir = File(context.cacheDir, "WebView"),
            sharedPrefsDir = File(dataDir, "shared_prefs"),
        )
    }

    /**
     * Sweeps leftover named profile directories and stale profile-list mappings on disk.
     * Safe to call when nothing is left over (becomes a no-op that does not delete `pref_store`).
     */
    fun sweepOnColdStart(paths: Paths): Report {
        val errors = mutableListOf<String>()
        var removedStorage = 0
        var removedCache = 0
        var removedPrefs = 0
        var removedPrefStore = false

        val prefStoreFile = File(paths.webViewDataDir, "pref_store")
        val prefStoreJson = readPrefStoreJson(prefStoreFile, errors)

        // Paths owned by non-private named profiles (never expected in this app, but protect them).
        val protectedPaths = mutableSetOf<String>()
        protectedPaths.add("Default")
        var hasAnyProfileListEntry = false

        if (prefStoreJson != null) {
            val list = prefStoreJson.optJSONObject("profile")?.optJSONArray("list")
                ?: prefStoreJson.optJSONArray("profile.list")
            if (list != null) {
                for (i in 0 until list.length()) {
                    val obj = list.optJSONObject(i) ?: continue
                    val name = obj.optString("name", "")
                    val path = obj.optString("path", "")
                    if (name.isEmpty() || path.isEmpty()) continue
                    hasAnyProfileListEntry = true
                    if (!isSafeRelativeSegment(path)) {
                        errors.add("skip_unsafe_pref_path")
                        continue
                    }
                    if (name == "Default" || !ProfileController.isPrivateProfileName(name)) {
                        protectedPaths.add(path)
                    }
                }
            }
        }

        // 1. Remove non-protected Profile <N> directories under app_webview and cache/WebView.
        paths.webViewDataDir.listFiles()?.forEach { f ->
            if (f.isDirectory && PROFILE_DIR_REGEX.matches(f.name) && f.name !in protectedPaths) {
                if (deleteRecursively(f)) removedStorage++ else errors.add("storage_dir_delete_failed:${f.name}")
            }
        }
        paths.webViewCacheDir.listFiles()?.forEach { f ->
            if (f.isDirectory && PROFILE_DIR_REGEX.matches(f.name) && f.name !in protectedPaths) {
                if (deleteRecursively(f)) removedCache++ else errors.add("cache_dir_delete_failed:${f.name}")
            }
        }

        // Also remove any non-standard relative path explicitly mapped to a private_<uuid> profile.
        if (prefStoreJson != null) {
            val list = prefStoreJson.optJSONObject("profile")?.optJSONArray("list")
                ?: prefStoreJson.optJSONArray("profile.list")
            if (list != null) {
                for (i in 0 until list.length()) {
                    val obj = list.optJSONObject(i) ?: continue
                    val name = obj.optString("name", "")
                    val path = obj.optString("path", "")
                    if (ProfileController.isPrivateProfileName(name) && isSafeRelativeSegment(path) && path !in protectedPaths && path != "Default") {
                        val sf = File(paths.webViewDataDir, path)
                        val cf = File(paths.webViewCacheDir, path)
                        if (sf.exists() && deleteRecursively(sf)) removedStorage++
                        if (cf.exists() && deleteRecursively(cf)) removedCache++
                        deleteProfilePrefsFiles(paths.sharedPrefsDir, path, errors).also { removedPrefs += it }
                    }
                }
            }
        }

        // 2. Remove SharedPreferences XML and .bak files belonging to removed Profile <N> profiles.
        paths.sharedPrefsDir.listFiles()?.forEach { f ->
            if (f.isFile && isRemovableProfilePrefsName(f.name)) {
                // Extract "Profile N" portion to check protectedPaths (e.g. WebViewProfilePrefsProfile 3_suffix.xml).
                if (!isProtectedPrefsName(f.name, protectedPaths)) {
                    if (deleteFileStrict(f)) removedPrefs++ else errors.add("prefs_delete_failed:${f.name}")
                }
            }
        }

        // 3. Drop stale pref_store (profile.list / profile.counter) ONLY when we cleaned leftover
        //    named profiles and there are no non-private named profile mappings to preserve.
        //    Chromium's PrefService has NOT loaded pref_store yet at this point.
        val nonPrivateNamedProtected = protectedPaths.any { it != "Default" }
        if (!nonPrivateNamedProtected) {
            val shouldResetPrefStore = removedStorage > 0 || removedCache > 0 || hasAnyProfileListEntry ||
                prefStoreFile.exists() && hasLeftoverPrivatePrefInList(prefStoreJson)
            if (shouldResetPrefStore) {
                for (f in paths.webViewDataDir.listFiles().orEmpty()) {
                    if (f.isFile && (f.name == "pref_store" || f.name == "pref_store.bak" || f.name.startsWith("pref_store.tmp"))) {
                        if (deleteFileStrict(f)) {
                            if (f.name == "pref_store") removedPrefStore = true
                        } else {
                            errors.add("pref_store_delete_failed:${f.name}")
                        }
                    }
                }
            }
        }

        val report = Report(removedStorage, removedCache, removedPrefs, removedPrefStore, errors)
        if (report.totalRemovedItems > 0 || errors.isNotEmpty()) {
            Log.i(TAG, "cold_start_sweep storage=$removedStorage cache=$removedCache prefs=$removedPrefs prefStore=$removedPrefStore errors=${errors.size}")
        }
        return report
    }

    fun sweepForApp(context: Context): Report {
        val report = sweepOnColdStart(defaultPaths(context.applicationContext))
        persistJanitorSummary(context.applicationContext, report)
        return report
    }

    private fun persistJanitorSummary(context: Context, report: Report) {
        try {
            val f = File(context.filesDir, "private_janitor_last_report.txt")
            val text = "storage=${report.removedStorageDirs},cache=${report.removedCacheDirs}," +
                "prefs=${report.removedPrefsFiles},prefStore=${report.removedPrefStore}," +
                "errors=${report.errors.joinToString("|")}\n"
            FileOutputStream(f, false).use { fos ->
                fos.write(text.toByteArray(Charsets.UTF_8))
                fos.fd.sync()
            }
        } catch (_: Throwable) {
            // Diagnostics only; never block startup.
        }
    }

    private fun hasLeftoverPrivatePrefInList(prefStoreJson: JSONObject?): Boolean {
        if (prefStoreJson == null) return false
        val list = prefStoreJson.optJSONObject("profile")?.optJSONArray("list")
            ?: prefStoreJson.optJSONArray("profile.list") ?: return false
        for (i in 0 until list.length()) {
            val obj = list.optJSONObject(i) ?: continue
            if (ProfileController.isPrivateProfileName(obj.optString("name", ""))) return true
        }
        return false
    }

    private fun isSafeRelativeSegment(path: String): Boolean {
        if (path.isEmpty() || path == "." || path == "..") return false
        if (path.contains('/') || path.contains('\\')) return false
        return true
    }

    private fun isRemovableProfilePrefsName(name: String): Boolean {
        // Covers WebViewProfilePrefsProfile <N>.xml, optional _suffix, and SharedPreferences .bak files.
        if (!name.startsWith("WebViewProfilePrefsProfile ")) return false
        if (name.startsWith("WebViewProfilePrefsDefault")) return false
        val rest = name.removePrefix("WebViewProfilePrefsProfile ")
        val digits = rest.takeWhile { it.isDigit() }
        if (digits.isEmpty() || digits == "0") return false
        val tail = rest.removePrefix(digits)
        return tail.matches(Regex("^(_[^.]+)?\\.xml(\\.bak)?$"))
    }

    private fun isProtectedPrefsName(fileName: String, protectedPaths: Set<String>): Boolean {
        for (p in protectedPaths) {
            if (p != "Default" && fileName.startsWith("WebViewProfilePrefs$p")) return true
        }
        return false
    }

    private fun deleteProfilePrefsFiles(dir: File, relativePath: String, errors: MutableList<String>): Int {
        var count = 0
        val base = "WebViewProfilePrefs$relativePath"
        dir.listFiles()?.forEach { f ->
            if (f.isFile && f.name.startsWith(base) && (f.name == "$base.xml" || f.name == "$base.xml.bak" || f.name.matches(Regex("^${Regex.escape(base)}_[^.]+\\.xml(\\.bak)?$")))) {
                if (deleteFileStrict(f)) count++ else errors.add("prefs_delete_failed:${f.name}")
            }
        }
        return count
    }

    private fun readPrefStoreJson(file: File, errors: MutableList<String>): JSONObject? {
        if (!file.exists() || !file.isFile) return null
        return try {
            JSONObject(file.readText(Charsets.UTF_8))
        } catch (t: Throwable) {
            errors.add("pref_store_parse_failed:${t.javaClass.simpleName}")
            null
        }
    }

    private fun deleteFileStrict(f: File): Boolean {
        if (!f.exists()) return true
        return f.delete() || !f.exists()
    }

    private fun deleteRecursively(f: File): Boolean {
        if (!f.exists()) return true
        if (f.isDirectory && !isSymlinkSafe(f)) {
            f.listFiles()?.forEach { child -> deleteRecursively(child) }
        }
        return f.delete() || !f.exists()
    }

    private fun isSymlinkSafe(f: File): Boolean {
        return try {
            f.canonicalFile == f.absoluteFile
        } catch (_: Throwable) {
            false
        }
    }
}
