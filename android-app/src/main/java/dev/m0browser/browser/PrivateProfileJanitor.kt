package dev.m0browser.browser

import android.app.Application
import android.content.Context
import android.util.Log
import androidx.webkit.WebViewCompat
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path

/**
 * Fail-Closed cold-start janitor (M0 round 2).
 *
 * Contract (verified against Chromium 124.0.6367.219 and 133 sources):
 * - Chromium stores named profiles in <app_webview>/pref_store via SetByDottedPath, i.e. nested JSON:
 *     {"profile": {"list": [{"name": ..., "path": "Profile N"}], "counter": K}, ...}
 *   "Default" is implicit and is never written into profile.list.
 * - profile.counter is monotonically increasing. Deleting pref_store resets counter to 0 and causes
 *   "Profile 1..N" directory number reuse. This janitor NEVER deletes or modifies pref_store (or .bak/.bad).
 * - AwBrowserContextStore's constructor CHECK()-crashes on duplicate names/paths, empty fields or path
 *   separators. Janitor therefore never edits pref_store and strictly validates any parsed list.
 * - Physical directory deletion requires ALL of:
 *     1) confirmed main process name (non-null and equal to packageName);
 *     2) cross-process exclusive sweep lock acquired;
 *     3) healthy ownership ledger (both checksum and schema valid; OWNERSHIP_UNKNOWN is never deleted);
 *     4) record profileType == PRIVATE, cleanupState in {PENDING_DELETE, PENDING_COLD_START, DELETE_FAILED},
 *        and loadedProcessInstanceId != current process instance;
 *     5) current WebView major version in verified set;
 *     6) pref_store present and VALID under strict inspection;
 *     7) target Profile N's pref_store entry (if present) is referenced only by THIS record's exact
 *        profileName. Physical directory deletion is NOT aborted when pref_store's async list lagged
 *        behind the ledger (SIGKILL rollback): ownership comes from our durable ledger, not from
 *        Chromium's unflushed list. Ambiguous ownership is sticky OWNERSHIP_UNKNOWN:
 *        (a) pref_store maps this mapping to a DIFFERENT profile name;
 *        (b) another ledger record also claims the same mapping;
 *        (c) the record itself carries extra conflicting storage directories;
 *        (d) the directory mapping itself is malformed or unsafe;
 *        (e) record.cleanupState == DELETE_CONFIRMED but physical disk cleanup was never verified:
 *            the ProfileStore registry entry is already gone, so only our ledger knows the directory
 *            still belonged to a closed private session — re-queue it for disk-only verification instead
 *            of abandoning unverified physical directories forever;
 *     8) target is not Default, is a direct child of its root, symlinks are unlinked without traversal.
 * - Ownership ledger healthy check runs before any disk write; failed ledger updates abort the sweep.
 */
object PrivateProfileJanitor {
    private const val TAG = "PrivateJanitor"
    private val PROFILE_DIR_REGEX = Regex("^Profile ([1-9][0-9]*)$")

    /** WebView major versions whose pref_store schema & AwBrowserContextStore were source-verified. */
    val DEFAULT_VERIFIED_WEBVIEW_MAJOR_VERSIONS: Set<Int> = setOf(124, 133)

    data class Paths(
        val webViewDataDir: File,      // <dataDir>/app_webview
        val webViewCacheDir: File,     // <cacheDir>/WebView
        val sharedPrefsDir: File,      // <dataDir>/shared_prefs
    )

    data class SweepOptions(
        val processName: String?,
        val expectedPackageName: String,
        val webViewPackage: String = "",
        val webViewVersion: String = "",
        val enforceVerifiedWebViewVersion: Boolean = true,
        val verifiedWebViewMajorVersions: Set<Int> = DEFAULT_VERIFIED_WEBVIEW_MAJOR_VERSIONS,
        val clockMs: () -> Long = { System.currentTimeMillis() },
    )

    data class PrefStoreEntry(val name: String, val path: String)

    data class PrefStoreInspection(
        val status: String, // VALID, MISSING, INVALID
        val invalidReason: String? = null,
        val counter: Int? = null,
        val entries: List<PrefStoreEntry> = emptyList(),
        val badBackupPresent: Boolean = false,
    ) {
        val isValid: Boolean get() = status == "VALID"
        val nonPrivatePaths: Set<String>
            get() = entries.filter { it.name == "Default" || !ProfileController.isPrivateProfileName(it.name) }
                .map { it.path }.toSet()
    }

    data class Report(
        val removedStorageDirs: Int,
        val removedCacheDirs: Int,
        val removedPrefsFiles: Int,
        val removedPrefStore: Boolean = false, // Always false: pref_store is never deleted.
        val errors: List<String>,
        val skippedReason: String? = null,
        val ledgerHealthy: Boolean = true,
        val manualDiskSweepAllowed: Boolean = false,
        val prefStoreStatus: String = "",
        val protectedPaths: List<String> = emptyList(),
        val markedOwnershipUnknown: List<String> = emptyList(),
        val removedPaths: List<String> = emptyList(),
        val recordsPersisted: Boolean = true,
    ) {
        val totalRemovedItems: Int
            get() = removedStorageDirs + removedCacheDirs + removedPrefsFiles

        val deletedAnyFile: Boolean get() = totalRemovedItems > 0

        fun toJson(): JSONObject = JSONObject().apply {
            put("removedStorageDirs", removedStorageDirs)
            put("removedCacheDirs", removedCacheDirs)
            put("removedPrefsFiles", removedPrefsFiles)
            put("removedPrefStore", removedPrefStore)
            put("totalRemovedItems", totalRemovedItems)
            put("errors", JSONArray(errors))
            put("skippedReason", skippedReason ?: JSONObject.NULL)
            put("ledgerHealthy", ledgerHealthy)
            put("manualDiskSweepAllowed", manualDiskSweepAllowed)
            put("prefStoreStatus", prefStoreStatus)
            put("protectedPaths", JSONArray(protectedPaths))
            put("markedOwnershipUnknown", JSONArray(markedOwnershipUnknown))
            put("removedPaths", JSONArray(removedPaths))
            put("recordsPersisted", recordsPersisted)
        }
    }

    fun currentProcessNameStrict(): String? {
        val fromApi = try { Application.getProcessName() } catch (_: Throwable) { null }
        if (!fromApi.isNullOrBlank()) return fromApi
        return try {
            File("/proc/self/cmdline").readBytes()
                .takeWhile { it.toInt() != 0 }
                .toByteArray()
                .toString(Charsets.UTF_8)
                .trim()
                .ifEmpty { null }
        } catch (_: Throwable) {
            null
        }
    }

    fun isMainAppProcess(context: Context): Boolean {
        val proc = currentProcessNameStrict()
        return proc != null && proc == context.packageName
    }

    fun defaultPaths(context: Context): Paths {
        val ctx = context.applicationContext
        val dataDir = ctx.applicationInfo.dataDir?.let { File(it) } ?: ctx.filesDir.parentFile!!
        return Paths(
            webViewDataDir = File(dataDir, "app_webview"),
            webViewCacheDir = File(ctx.cacheDir, "WebView"),
            sharedPrefsDir = File(dataDir, "shared_prefs"),
        )
    }

    fun queryWebViewPackageInfoWithoutInit(context: Context): Pair<String, String> {
        return try {
            val info = WebViewCompat.getCurrentWebViewPackage(context.applicationContext)
            if (info != null) Pair(info.packageName.orEmpty(), info.versionName.orEmpty()) else Pair("", "")
        } catch (_: Throwable) {
            Pair("", "")
        }
    }

    fun webViewMajorVersion(versionName: String): Int? {
        val major = versionName.trim().substringBefore('.').toIntOrNull() ?: return null
        return major.takeIf { it > 0 }
    }

    /**
     * Strict pref_store reader. Never coerces strings to numbers, never skips malformed list items.
     */
    fun inspectPrefStore(webViewDataDir: File): PrefStoreInspection {
        val file = File(webViewDataDir, "pref_store")
        val badBackup = File(webViewDataDir, "pref_store.bad").exists()
        if (!file.exists()) {
            return PrefStoreInspection("MISSING", invalidReason = "pref_store_missing", badBackupPresent = badBackup)
        }
        if (!file.isFile) {
            return PrefStoreInspection("INVALID", invalidReason = "pref_store_not_regular_file", badBackupPresent = badBackup)
        }
        return try {
            val text = file.readText(Charsets.UTF_8)
            val tokener = JSONTokener(text)
            val parsed = tokener.nextValue()
            if (tokener.nextClean() != '\u0000') {
                return PrefStoreInspection("INVALID", invalidReason = "trailing_content", badBackupPresent = badBackup)
            }
            if (parsed !is JSONObject) {
                return PrefStoreInspection("INVALID", invalidReason = "root_not_object", badBackupPresent = badBackup)
            }
            val root = parsed
            val hasFlatList = root.has("profile.list")
            val hasFlatCounter = root.has("profile.counter")
            var nestedProfile: JSONObject? = null
            if (root.has("profile")) {
                val p = root.opt("profile")
                if (p !is JSONObject) {
                    return PrefStoreInspection("INVALID", invalidReason = "profile_key_not_object", badBackupPresent = badBackup)
                }
                nestedProfile = p
            }
            if (hasFlatList && nestedProfile?.has("list") == true) {
                return PrefStoreInspection("INVALID", invalidReason = "ambiguous_profile_list_keys", badBackupPresent = badBackup)
            }
            if (hasFlatCounter && nestedProfile?.has("counter") == true) {
                return PrefStoreInspection("INVALID", invalidReason = "ambiguous_profile_counter_keys", badBackupPresent = badBackup)
            }
            val listContainer = if (hasFlatList) root else nestedProfile
            val counterContainer = if (hasFlatCounter) root else nestedProfile
            val listKey = if (hasFlatList) "profile.list" else "list"
            val counterKey = if (hasFlatCounter) "profile.counter" else "counter"

            if (listContainer == null || !listContainer.has(listKey)) {
                return PrefStoreInspection("INVALID", invalidReason = "profile_list_field_missing", badBackupPresent = badBackup)
            }
            if (counterContainer == null || !counterContainer.has(counterKey)) {
                return PrefStoreInspection("INVALID", invalidReason = "profile_counter_field_missing", badBackupPresent = badBackup)
            }
            val rawCounter = counterContainer.opt(counterKey)
            val counter: Int = when (rawCounter) {
                is Int -> rawCounter
                is Long -> if (rawCounter in 0L..Int.MAX_VALUE.toLong()) rawCounter.toInt() else {
                    return PrefStoreInspection("INVALID", invalidReason = "counter_out_of_range", badBackupPresent = badBackup)
                }
                else -> {
                    return PrefStoreInspection("INVALID", invalidReason = "counter_not_integer", badBackupPresent = badBackup)
                }
            }
            if (counter < 0) {
                return PrefStoreInspection("INVALID", invalidReason = "counter_negative", badBackupPresent = badBackup)
            }
            val listObj = listContainer.opt(listKey)
            if (listObj !is JSONArray) {
                return PrefStoreInspection("INVALID", invalidReason = "profile_list_not_array", badBackupPresent = badBackup)
            }
            val entries = ArrayList<PrefStoreEntry>(listObj.length())
            val seenNames = HashSet<String>()
            val seenPaths = HashSet<String>()
            for (i in 0 until listObj.length()) {
                val item = listObj.opt(i)
                if (item !is JSONObject) {
                    return PrefStoreInspection("INVALID", invalidReason = "list_item_${i}_not_object", badBackupPresent = badBackup)
                }
                if (!item.has("name") || !item.has("path")) {
                    return PrefStoreInspection("INVALID", invalidReason = "list_item_${i}_missing_name_or_path", badBackupPresent = badBackup)
                }
                val rawName = item.opt("name")
                val rawPath = item.opt("path")
                if (rawName !is String || rawName.isEmpty()) {
                    return PrefStoreInspection("INVALID", invalidReason = "list_item_${i}_invalid_name", badBackupPresent = badBackup)
                }
                if (rawPath !is String || rawPath.isEmpty() || !ProfileOwnershipStore.isSafeSingleSegment(rawPath) || rawPath == "Default") {
                    return PrefStoreInspection("INVALID", invalidReason = "list_item_${i}_unsafe_path", badBackupPresent = badBackup)
                }
                if (!seenNames.add(rawName)) {
                    return PrefStoreInspection("INVALID", invalidReason = "duplicate_profile_name", badBackupPresent = badBackup)
                }
                if (!seenPaths.add(rawPath)) {
                    return PrefStoreInspection("INVALID", invalidReason = "duplicate_profile_path", badBackupPresent = badBackup)
                }
                entries.add(PrefStoreEntry(rawName, rawPath))
            }
            PrefStoreInspection("VALID", counter = counter, entries = entries, badBackupPresent = badBackup)
        } catch (t: Throwable) {
            PrefStoreInspection("INVALID", invalidReason = "json_exception:${t.javaClass.simpleName}", badBackupPresent = badBackup)
        }
    }

    /**
     * Path-only overload kept for source compatibility. Without an ownership ledger ownership cannot
     * be proven, so Fail-Closed policy forbids deleting any directory, prefs file or pref_store.
     */
    fun sweepOnColdStart(paths: Paths): Report {
        val inspection = inspectPrefStore(paths.webViewDataDir)
        val protected = (listOf("Default") + inspection.entries.map { it.path }).toSortedSet().toList()
        return Report(
            removedStorageDirs = 0,
            removedCacheDirs = 0,
            removedPrefsFiles = 0,
            removedPrefStore = false,
            errors = emptyList(),
            skippedReason = "ownership_ledger_required",
            ledgerHealthy = true,
            manualDiskSweepAllowed = false,
            prefStoreStatus = inspection.status,
            protectedPaths = protected,
        )
    }

    fun sweepOnColdStart(
        paths: Paths,
        ownership: ProfileOwnershipStore,
        options: SweepOptions,
    ): Report {
        if (options.processName.isNullOrBlank() || options.processName != options.expectedPackageName) {
            return report(
                Report(0, 0, 0, false, emptyList(), skippedReason = "process_name_unconfirmed", manualDiskSweepAllowed = false)
            )
        }

        val lockDir = File(ownership.directory, "locks").apply { mkdirs() }
        val lockFile = File(lockDir, "cold_start_sweep.lock")
        return try {
            RandomAccessFile(lockFile, "rw").use { raf ->
                val ch = raf.channel
                val lock = try { ch.tryLock() } catch (_: Throwable) { null }
                if (lock == null) {
                    return report(
                        Report(0, 0, 0, false, emptyList(), skippedReason = "sweep_lock_busy", manualDiskSweepAllowed = false)
                    )
                }
                try {
                    sweepLocked(paths, ownership, options)
                } finally {
                    try { lock.release() } catch (_: Throwable) {}
                }
            }
        } catch (t: Throwable) {
            report(
                Report(0, 0, 0, false, listOf("sweep_exception:${t.javaClass.simpleName}"), skippedReason = "sweep_exception", manualDiskSweepAllowed = false)
            )
        }
    }

    private fun sweepLocked(
        paths: Paths,
        ownership: ProfileOwnershipStore,
        options: SweepOptions,
    ): Report {
        var snap = ownership.snapshot()
        if (!snap.healthy) {
            return report(
                Report(
                    0, 0, 0, false,
                    listOf("ownership_ledger_unhealthy:${snap.errorDetail}"),
                    skippedReason = "ownership_ledger_unhealthy",
                    ledgerHealthy = false,
                    manualDiskSweepAllowed = false,
                    prefStoreStatus = inspectPrefStore(paths.webViewDataDir).status,
                )
            )
        }

        val currentPidInstance = ownership.processInstanceId
        val now = options.clockMs()
        val staleOwnedNames = snap.records.values.filter { r ->
            r.ownerProcessInstanceId != currentPidInstance &&
                r.profileType == "PRIVATE" &&
                r.cleanupState != OwnershipCleanupState.OWNERSHIP_UNKNOWN &&
                (r.cleanupState == OwnershipCleanupState.ACTIVE ||
                    r.cleanupState == OwnershipCleanupState.CLOSING ||
                    r.lifecycleState == OwnershipLifecycleState.ACTIVE ||
                    r.lifecycleState == OwnershipLifecycleState.CLOSING)
        }.map { it.profileName }

        if (staleOwnedNames.isNotEmpty()) {
            val persisted = ownership.update { recs, _ ->
                for (n in staleOwnedNames) {
                    val r = recs[n] ?: continue
                    if (r.cleanupState != OwnershipCleanupState.OWNERSHIP_UNKNOWN) {
                        recs[n] = r.copy(
                            lifecycleState = OwnershipLifecycleState.CLOSED,
                            cleanupState = OwnershipCleanupState.PENDING_COLD_START,
                            lastCleanupResult = "prior_process_orphan_transitioned_to_pending_cold_start",
                        )
                    }
                }
            }
            if (!persisted) {
                return report(
                    Report(0, 0, 0, false, listOf("ledger_transition_persist_failed"), skippedReason = "ledger_persist_failed", ledgerHealthy = false, manualDiskSweepAllowed = false)
                )
            }
            snap = ownership.snapshot()
            if (!snap.healthy) {
                return report(
                    Report(0, 0, 0, false, listOf("ledger_unhealthy_after_transition"), skippedReason = "ownership_ledger_unhealthy", ledgerHealthy = false, manualDiskSweepAllowed = false)
                )
            }
        }

        val inspection = inspectPrefStore(paths.webViewDataDir)
        val versionOk = !options.enforceVerifiedWebViewVersion ||
            (webViewMajorVersion(options.webViewVersion)?.let { it in options.verifiedWebViewMajorVersions } == true)

        val protectedPaths = mutableSetOf("Default")
        if (inspection.isValid) {
            protectedPaths.addAll(inspection.nonPrivatePaths)
        }

        val errors = mutableListOf<String>()
        val markedUnknown = mutableListOf<String>()
        val removedPaths = mutableListOf<String>()
        var removedStorage = 0
        var removedCache = 0
        var removedPrefs = 0

        val cleanableStates = setOf(
            OwnershipCleanupState.PENDING_DELETE,
            OwnershipCleanupState.PENDING_COLD_START,
            OwnershipCleanupState.DELETE_FAILED,
        )
        fun isDiskCleanableRecord(r: ProfileOwnershipRecord): Boolean {
            if (r.profileType != "PRIVATE") return false
            if (r.cleanupState == OwnershipCleanupState.OWNERSHIP_UNKNOWN) return false
            if (r.loadedProcessInstanceId == currentPidInstance) return false
            return r.cleanupState in cleanableStates ||
                (r.cleanupState == OwnershipCleanupState.DELETE_CONFIRMED && !r.diskCleanupVerified)
        }

        if (inspection.isValid) {
            for (entry in inspection.entries) {
                val rec = snap.records[entry.name]
                if (rec == null) {
                    protectedPaths.add(entry.path)
                    continue
                }
            if (rec.profileType != "PRIVATE" || rec.cleanupState == OwnershipCleanupState.OWNERSHIP_UNKNOWN || rec.diskCleanupVerified) {
                    protectedPaths.add(entry.path)
                    continue
                }
                val mappingKnown = rec.relativeDirectoryMapping ?: rec.storageDirectories.singleOrNull()
                if (mappingKnown != null && mappingKnown != entry.path) {
                    protectedPaths.add(entry.path)
                    protectedPaths.add(mappingKnown)
                    val ok = ownership.update { recs, _ ->
                        val cur = recs[entry.name] ?: return@update
                        recs[entry.name] = cur.copy(
                            cleanupState = OwnershipCleanupState.OWNERSHIP_UNKNOWN,
                            lastCleanupResult = "mapping_mismatch_with_pref_store",
                        )
                    }
                    if (ok) markedUnknown.add(entry.name) else errors.add("ledger_mark_unknown_failed:${entry.name}")
                } else if (!isDiskCleanableRecord(rec)) {
                    protectedPaths.add(entry.path)
                }
            }
        }

        // Protect EVERY mapping owned by a non-disk-cleanable record (ACTIVE/CLOSING/OWNERSHIP_UNKNOWN,
        // already disk-verified, or loaded in this process), EVEN IF pref_store's async writer has not
        // flushed it to disk yet.
        for (rec in snap.records.values) {
            if (!isDiskCleanableRecord(rec) && !rec.diskCleanupVerified) {
                rec.storageDirectories.forEach { protectedPaths.add(it) }
                rec.cacheDirectories.forEach { protectedPaths.add(it) }
                rec.relativeDirectoryMapping?.let { protectedPaths.add(it) }
            }
        }

        // Ambiguity detection & sticky OWNERSHIP_UNKNOWN transition (runs BEFORE any disk deletion,
        // regardless of whether `mapping in protectedPaths` would otherwise skip it silently).
        for ((name, rec) in snap.records.toSortedMap()) {
            if (rec.profileType != "PRIVATE" || rec.cleanupState == OwnershipCleanupState.OWNERSHIP_UNKNOWN) continue
            if (rec.diskCleanupVerified) continue
            val mapping = rec.relativeDirectoryMapping ?: continue
            if (rec.loadedProcessInstanceId == currentPidInstance) continue
            val extraStorage = rec.storageDirectories.filter { it != mapping }
            if (extraStorage.isNotEmpty() || !PROFILE_DIR_REGEX.matches(mapping) || mapping == "Default") {
                if (markOwnershipUnknown(ownership, name, "unsafe_or_conflicting_storage_mapping")) {
                    markedUnknown.add(name)
                } else {
                    errors.add("ledger_mark_unknown_failed:$name")
                }
                protectedPaths.add(mapping)
                continue
            }
            if (inspection.isValid) {
                val refs = inspection.entries.filter { it.path == mapping }
                // pref_store maps this exact directory to a different profile name -> true ownership conflict.
                if (refs.size > 1 || refs.any { it.name != name }) {
                    protectedPaths.add(mapping)
                    protectedPaths.addAll(refs.map { it.path })
                    if (markOwnershipUnknown(ownership, name, "mapping_owned_by_other_profile_in_pref_store")) {
                        markedUnknown.add(name)
                    } else {
                        errors.add("ledger_mark_unknown_failed:$name")
                    }
                }
            }
        }

        snap = ownership.snapshot()
        if (!snap.healthy) {
            return report(
                Report(0, 0, 0, false, listOf("ledger_unhealthy_during_sweep"), skippedReason = "ownership_ledger_unhealthy", ledgerHealthy = false, manualDiskSweepAllowed = false, prefStoreStatus = inspection.status)
            )
        }

        val manualDiskGateOpen = inspection.isValid && versionOk
        val prefsDirFiles = paths.sharedPrefsDir.listFiles()?.map { it.name }.orEmpty()

        for ((name, rec) in snap.records.toSortedMap()) {
            if (!isDiskCleanableRecord(rec)) {
                continue
            }
            if (!manualDiskGateOpen) {
                continue
            }
            val mapping = rec.relativeDirectoryMapping ?: continue
            if (mapping in protectedPaths) {
                // Protected by a live/unknown record's claim or non-private mapping: never touch disk.
                // (pref_store path conflicts and malformed mappings were already marked OWNERSHIP_UNKNOWN above.)
                continue
            }
            val refs = inspection.entries.filter { it.path == mapping }
            if (refs.size > 1 || refs.any { it.name != name }) {
                protectedPaths.add(mapping)
                continue
            }
            // Cross-record uniqueness: any other non-OWNERSHIP_UNKNOWN ledger record claiming this mapping
            // creates ownership ambiguity -> never delete it under either name's authority.
            val claimedByOtherRecord = snap.records.values.any { other ->
                other.profileName != name &&
                    other.cleanupState != OwnershipCleanupState.OWNERSHIP_UNKNOWN &&
                    !other.diskCleanupVerified &&
                    (other.relativeDirectoryMapping == mapping || other.storageDirectories.contains(mapping))
            }
            if (claimedByOtherRecord) {
                protectedPaths.add(mapping)
                val ok = markOwnershipUnknown(ownership, name, "ambiguous_shared_mapping_refused")
                if (ok) markedUnknown.add(name) else errors.add("ledger_mark_unknown_failed:$name")
                continue
            }

            var anyFailure = false
            val storageTarget = File(paths.webViewDataDir, mapping)
            if (pathEntryExists(storageTarget)) {
                if (!verifyDirectChild(storageTarget, paths.webViewDataDir)) {
                    errors.add("unsafe_storage_target:$mapping")
                    anyFailure = true
                } else if (deleteTreeNoFollow(storageTarget)) {
                    removedStorage++
                    removedPaths.add("webview_data/$mapping")
                } else {
                    errors.add("storage_dir_delete_failed:$mapping")
                    anyFailure = true
                }
            }

            val cacheTarget = File(paths.webViewCacheDir, mapping)
            if (pathEntryExists(cacheTarget)) {
                if (verifyDirectChild(cacheTarget, paths.webViewCacheDir) && deleteTreeNoFollow(cacheTarget)) {
                    removedCache++
                    removedPaths.add("webview_cache/$mapping")
                } else {
                    errors.add("cache_dir_delete_failed:$mapping")
                    anyFailure = true
                }
            }

            // Exact prefs XMLs matching ONLY this mapping and never referenced by any other record.
            val otherOwnedPaths = mutableSetOf("Default")
            otherOwnedPaths.addAll(inspection.nonPrivatePaths)
            otherOwnedPaths.addAll(inspection.entries.filter { it.name != name }.map { it.path })
            for (otherRec in snap.records.values) {
                if (otherRec.profileName == name) continue
                if (!otherRec.diskCleanupVerified &&
                    (otherRec.cleanupState !in cleanableStates || otherRec.loadedProcessInstanceId == currentPidInstance || otherRec.cleanupState == OwnershipCleanupState.OWNERSHIP_UNKNOWN)
                ) {
                    otherRec.relativeDirectoryMapping?.let { otherOwnedPaths.add(it) }
                }
            }
            val otherLeafNames = otherOwnedPaths.map { it.substringAfterLast('/') }.toSet()
            val allowedPrefs = mutableSetOf<String>()
            if (mapping !in otherOwnedPaths && mapping.substringAfterLast('/') !in otherLeafNames) {
                val base = "WebViewProfilePrefs$mapping"
                for (fn in prefsDirFiles) {
                    if (fn == "$base.xml" || fn == "$base.xml.bak" ||
                        (fn.startsWith("${base}_") && (fn.endsWith(".xml") || fn.endsWith(".xml.bak")))
                    ) {
                        if (ProfileOwnershipStore.isSafePrefsFileName(fn)) allowedPrefs.add(fn)
                    }
                }
            }
            for (prefsName in allowedPrefs.sorted()) {
                val f = File(paths.sharedPrefsDir, prefsName)
                if (f.exists() && !Files.isSymbolicLink(f.toPath()) && f.isFile) {
                    if (f.delete() || !f.exists()) {
                        removedPrefs++
                        removedPaths.add("shared_prefs/$prefsName")
                    } else {
                        errors.add("prefs_delete_failed:$prefsName")
                        anyFailure = true
                    }
                }
            }

            val remainingOwned = listOf(storageTarget, cacheTarget).any { dir ->
                val protectedNow = mapping in protectedPaths || protectedPaths.any { it == mapping }
                !protectedNow && pathEntryExists(dir)
            }
            val wasRegistryConfirmed = rec.cleanupState == OwnershipCleanupState.DELETE_CONFIRMED
            val ledgerOk = ownership.update { recs, _ ->
                val cur = recs[name] ?: return@update
                if (cur.cleanupState == OwnershipCleanupState.OWNERSHIP_UNKNOWN) return@update
                recs[name] = if (anyFailure || remainingOwned) {
                    cur.copy(
                        cleanupState = if (wasRegistryConfirmed || cur.cleanupState == OwnershipCleanupState.PENDING_COLD_START)
                            OwnershipCleanupState.PENDING_COLD_START else OwnershipCleanupState.DELETE_FAILED,
                        cleanupAttemptCount = cur.cleanupAttemptCount + 1,
                        lastCleanupAttemptAtMs = now,
                        lastCleanupResult = "disk_sweep_incomplete_or_failed",
                        diskCleanupVerified = false,
                    )
                } else {
                    cur.copy(
                        // Release live mapping claim once physical disk removal is verified so a future
                        // recycled "Profile N" number is never falsely contested by this historical record.
                        historicalDirectoryMapping = cur.historicalDirectoryMapping ?: cur.relativeDirectoryMapping,
                        relativeDirectoryMapping = null,
                        storageDirectories = emptyList(),
                        cacheDirectories = emptyList(),
                        prefsFileNames = emptyList(),
                        cleanupAttemptCount = cur.cleanupAttemptCount + 1,
                        lastCleanupAttemptAtMs = now,
                        lastCleanupResult = "disk_directories_verified_absent",
                        diskCleanupVerified = true,
                    )
                }
            }
            if (!ledgerOk) errors.add("ledger_update_failed:$name")
        }

        val finalSnap = ownership.snapshot()
        return report(
            Report(
                removedStorageDirs = removedStorage,
                removedCacheDirs = removedCache,
                removedPrefsFiles = removedPrefs,
                removedPrefStore = false,
                errors = errors,
                skippedReason = null,
                ledgerHealthy = finalSnap.healthy,
                manualDiskSweepAllowed = manualDiskGateOpen,
                prefStoreStatus = inspection.status,
                protectedPaths = protectedPaths.filter { it != "Default" }.sorted(),
                markedOwnershipUnknown = markedUnknown.sorted(),
                removedPaths = removedPaths.sorted(),
                recordsPersisted = finalSnap.healthy,
            )
        )
    }

    /**
     * Strict list-only parser used ONLY by [sweepReconciledDisk] when the sole `pref_store` defect is an
     * omitted default `profile.counter` key (JsonPrefStore does not serialize default values).
     * Returns null for any structural/list defect (so those stay 100% Fail-Closed).
     */
    private fun readEntriesWhenCounterMissing(webViewDataDir: File): List<PrefStoreEntry>? {
        return try {
            val file = File(webViewDataDir, "pref_store")
            if (!file.isFile) return null
            val tokener = JSONTokener(file.readText(Charsets.UTF_8))
            val root = tokener.nextValue() as? JSONObject ?: return null
            if (tokener.nextClean() != '\u0000') return null
            val hasFlatList = root.has("profile.list")
            val hasFlatCounter = root.has("profile.counter")
            val nestedProfile = if (root.has("profile")) root.opt("profile") as? JSONObject ?: return null else null
            if (hasFlatList && nestedProfile?.has("list") == true) return null
            if (hasFlatCounter || nestedProfile?.has("counter") == true) return null // Counter present -> must pass inspectPrefStore.
            val listContainer = if (hasFlatList) root else nestedProfile ?: return null
            val listKey = if (hasFlatList) "profile.list" else "list"
            val listObj = listContainer.opt(listKey) as? JSONArray ?: return null
            val entries = ArrayList<PrefStoreEntry>(listObj.length())
            val seenNames = HashSet<String>()
            val seenPaths = HashSet<String>()
            for (i in 0 until listObj.length()) {
                val item = listObj.opt(i) as? JSONObject ?: return null
                if (!item.has("name") || !item.has("path")) return null
                val rawName = item.opt("name") as? String ?: return null
                val rawPath = item.opt("path") as? String ?: return null
                if (rawName.isEmpty() || rawPath.isEmpty() || rawPath == "Default" || !ProfileOwnershipStore.isSafeSingleSegment(rawPath)) return null
                if (!seenNames.add(rawName) || !seenPaths.add(rawPath)) return null
                entries.add(PrefStoreEntry(rawName, rawPath))
            }
            entries
        } catch (_: Throwable) {
            null
        }
    }

    /**
     * Post-ProfileStore reconciliation sweep (runs on main thread AFTER Chromium ProfileStore registry init,
     * and always BEFORE any new private setProfile call in this process).
     *
     * Unlike pre-init [sweepOnColdStart], this path additionally requires the caller to pass the LIVE
     * `ProfileStore.getAllProfileNames()` snapshot and only deletes physical directories for records whose
     * profileName is verified ABSENT from that live registry AND absent from Chromium's loaded-in-this-process
     * set. Because Chromium only performs async physical deletion for AwBrowserContext instances instantiated
     * in the CURRENT process, a directory belonging to a prior-process orphan that is absent from live
     * ProfileStore has no in-flight Chromium disk writer.
     *
     * Fail-Closed guarantees preserved:
     * - Missing/corrupt `pref_store` still deletes NOTHING except the exact Chromium JsonPrefStore default
     *   omission shape: either the file is absent (never written) or it ONLY omits the default `counter`
     *   key (counter==0 is not serialized by JsonPrefStore) while `list` is strictly valid with no
     *   conflicting owners. This tolerance lives ONLY inside sweepReconciledDisk and CANNOT be enabled
     *   on pre-init sweepOnColdStart via any option.
     * - Never touches Default, non-private paths, unledgered directories, paths referenced by any other name
     *   in pref_store, paths claimed by any other non-disk-verified ledger record, or active/unknown records.
     * - Never modifies `pref_store` or the ledger's OWNERSHIP_UNKNOWN stickiness.
     */
    fun sweepReconciledDisk(
        paths: Paths,
        ownership: ProfileOwnershipStore,
        options: SweepOptions,
        liveRegistryNames: Set<String>,
    ): Report {
        if (options.processName.isNullOrBlank() || options.processName != options.expectedPackageName) {
            return report(
                Report(0, 0, 0, false, emptyList(), skippedReason = "process_name_unconfirmed", manualDiskSweepAllowed = false, prefStoreStatus = inspectPrefStore(paths.webViewDataDir).status)
            )
        }
        val lockDir = File(ownership.directory, "locks").apply { mkdirs() }
        val lockFile = File(lockDir, "cold_start_sweep.lock")
        return try {
            RandomAccessFile(lockFile, "rw").use { raf ->
                val lock = try { raf.channel.tryLock() } catch (_: Throwable) { null }
                if (lock == null) {
                    return report(
                        Report(0, 0, 0, false, emptyList(), skippedReason = "sweep_lock_busy", manualDiskSweepAllowed = false, prefStoreStatus = inspectPrefStore(paths.webViewDataDir).status)
                    )
                }
                try {
                    reconcileLocked(paths, ownership, options, liveRegistryNames)
                } finally {
                    try { lock.release() } catch (_: Throwable) {}
                }
            }
        } catch (t: Throwable) {
            report(
                Report(0, 0, 0, false, listOf("reconcile_exception:${t.javaClass.simpleName}"), skippedReason = "reconcile_exception", manualDiskSweepAllowed = false)
            )
        }
    }

    private fun reconcileLocked(
        paths: Paths,
        ownership: ProfileOwnershipStore,
        options: SweepOptions,
        liveRegistryNames: Set<String>,
    ): Report {
        var snap = ownership.snapshot()
        if (!snap.healthy) {
            return report(
                Report(0, 0, 0, false, listOf("ownership_ledger_unhealthy"), skippedReason = "ownership_ledger_unhealthy", ledgerHealthy = false, manualDiskSweepAllowed = false, prefStoreStatus = inspectPrefStore(paths.webViewDataDir).status)
            )
        }
        val versionOk = !options.enforceVerifiedWebViewVersion ||
            (webViewMajorVersion(options.webViewVersion)?.let { it in options.verifiedWebViewMajorVersions } == true)
        val inspection = inspectPrefStore(paths.webViewDataDir)
        var effectiveEntries = inspection.entries
        val gateOpen = when {
            !versionOk -> false
            inspection.isValid -> true
            inspection.status == "MISSING" -> {
                effectiveEntries = emptyList()
                true
            }
            inspection.status == "INVALID" && inspection.invalidReason == "profile_counter_field_missing" -> {
                val parsed = readEntriesWhenCounterMissing(paths.webViewDataDir)
                if (parsed != null) {
                    effectiveEntries = parsed
                    true
                } else false
            }
            else -> false
        }
        if (!gateOpen) {
            return report(
                Report(
                    0, 0, 0, false, emptyList(),
                    skippedReason = "pref_store_or_version_gate_closed",
                    manualDiskSweepAllowed = false,
                    prefStoreStatus = inspection.status,
                    protectedPaths = (listOf("Default") + inspection.entries.map { it.path }).sorted(),
                    ledgerHealthy = snap.healthy,
                )
            )
        }

        val currentPidInstance = ownership.processInstanceId
        val now = options.clockMs()
        val cleanableStates = setOf(
            OwnershipCleanupState.PENDING_DELETE,
            OwnershipCleanupState.PENDING_COLD_START,
            OwnershipCleanupState.DELETE_FAILED,
        )
        fun isReconcilable(r: ProfileOwnershipRecord): Boolean {
            if (r.profileType != "PRIVATE" || r.cleanupState == OwnershipCleanupState.OWNERSHIP_UNKNOWN || r.diskCleanupVerified) return false
            if (r.profileName in liveRegistryNames) return false
            if (r.loadedProcessInstanceId == currentPidInstance) return false
            if (r.lifecycleState == OwnershipLifecycleState.ACTIVE || r.lifecycleState == OwnershipLifecycleState.CLOSING) {
                if (r.ownerProcessInstanceId == currentPidInstance) return false
            }
            return r.cleanupState in cleanableStates ||
                (r.cleanupState == OwnershipCleanupState.DELETE_CONFIRMED && !r.diskCleanupVerified)
        }

        val nonPrivatePaths = effectiveEntries.filter {
            it.name == "Default" || !ProfileController.isPrivateProfileName(it.name)
        }.map { it.path }.toSet()

        val protectedPaths = mutableSetOf("Default")
        protectedPaths.addAll(nonPrivatePaths)
        val errors = mutableListOf<String>()
        val markedUnknown = mutableListOf<String>()
        val removedPaths = mutableListOf<String>()
        var removedStorage = 0
        var removedCache = 0
        var removedPrefs = 0
        val prefsDirFiles = paths.sharedPrefsDir.listFiles()?.map { it.name }.orEmpty()

        for (rec in snap.records.values) {
            if (!isReconcilable(rec) && !rec.diskCleanupVerified) {
                rec.storageDirectories.forEach { protectedPaths.add(it) }
                rec.cacheDirectories.forEach { protectedPaths.add(it) }
                rec.relativeDirectoryMapping?.let { protectedPaths.add(it) }
            }
        }

        // Mark true mapping conflicts OWNERSHIP_UNKNOWN before touching any disk bytes.
        for ((name, rec) in snap.records.toSortedMap()) {
            if (!isReconcilable(rec)) continue
            val mapping = rec.relativeDirectoryMapping ?: continue
            val extraStorage = rec.storageDirectories.filter { it != mapping }
            if (extraStorage.isNotEmpty() || !PROFILE_DIR_REGEX.matches(mapping) || mapping == "Default") {
                protectedPaths.add(mapping)
                if (markOwnershipUnknown(ownership, name, "unsafe_or_conflicting_storage_mapping")) markedUnknown.add(name)
                continue
            }
            val refs = effectiveEntries.filter { it.path == mapping }
            if (refs.size > 1 || refs.any { it.name != name }) {
                protectedPaths.add(mapping)
                protectedPaths.addAll(refs.map { it.path })
                if (markOwnershipUnknown(ownership, name, "mapping_owned_by_other_profile_in_pref_store")) markedUnknown.add(name)
            }
        }

        snap = ownership.snapshot()
        if (!snap.healthy) {
            return report(
                Report(0, 0, 0, false, listOf("ledger_unhealthy_during_reconcile"), skippedReason = "ownership_ledger_unhealthy", ledgerHealthy = false, manualDiskSweepAllowed = false, prefStoreStatus = inspection.status)
            )
        }

        for ((name, rec) in snap.records.toSortedMap()) {
            if (!isReconcilable(rec)) continue
            val mapping = rec.relativeDirectoryMapping ?: continue
            if (mapping in protectedPaths) continue
            val refs = effectiveEntries.filter { it.path == mapping }
            if (refs.size > 1 || refs.any { it.name != name }) {
                protectedPaths.add(mapping)
                continue
            }
            val claimedByOtherRecord = snap.records.values.any { other ->
                other.profileName != name &&
                    other.cleanupState != OwnershipCleanupState.OWNERSHIP_UNKNOWN &&
                    !other.diskCleanupVerified &&
                    (other.relativeDirectoryMapping == mapping || other.storageDirectories.contains(mapping))
            }
            if (claimedByOtherRecord) {
                protectedPaths.add(mapping)
                if (markOwnershipUnknown(ownership, name, "ambiguous_shared_mapping_refused")) markedUnknown.add(name)
                else errors.add("ledger_mark_unknown_failed:$name")
                continue
            }

            var anyFailure = false
            val storageTarget = File(paths.webViewDataDir, mapping)
            if (pathEntryExists(storageTarget)) {
                if (!verifyDirectChild(storageTarget, paths.webViewDataDir)) {
                    errors.add("unsafe_storage_target:$mapping")
                    anyFailure = true
                } else if (deleteTreeNoFollow(storageTarget)) {
                    removedStorage++
                    removedPaths.add("webview_data/$mapping")
                } else {
                    errors.add("storage_dir_delete_failed:$mapping")
                    anyFailure = true
                }
            }
            val cacheTarget = File(paths.webViewCacheDir, mapping)
            if (pathEntryExists(cacheTarget)) {
                if (verifyDirectChild(cacheTarget, paths.webViewCacheDir) && deleteTreeNoFollow(cacheTarget)) {
                    removedCache++
                    removedPaths.add("webview_cache/$mapping")
                } else {
                    errors.add("cache_dir_delete_failed:$mapping")
                    anyFailure = true
                }
            }

            val otherOwnedPaths = mutableSetOf("Default")
            otherOwnedPaths.addAll(nonPrivatePaths)
            otherOwnedPaths.addAll(effectiveEntries.filter { it.name != name }.map { it.path })
            for (otherRec in snap.records.values) {
                if (otherRec.profileName == name || otherRec.diskCleanupVerified) continue
                if (!isReconcilable(otherRec) || otherRec.cleanupState == OwnershipCleanupState.OWNERSHIP_UNKNOWN) {
                    otherRec.relativeDirectoryMapping?.let { otherOwnedPaths.add(it) }
                }
            }
            val otherLeafNames = otherOwnedPaths.map { it.substringAfterLast('/') }.toSet()
            val allowedPrefs = mutableSetOf<String>()
            if (mapping !in otherOwnedPaths && mapping.substringAfterLast('/') !in otherLeafNames) {
                val base = "WebViewProfilePrefs$mapping"
                for (fn in prefsDirFiles) {
                    if (fn == "$base.xml" || fn == "$base.xml.bak" ||
                        (fn.startsWith("${base}_") && (fn.endsWith(".xml") || fn.endsWith(".xml.bak")))
                    ) {
                        if (ProfileOwnershipStore.isSafePrefsFileName(fn)) allowedPrefs.add(fn)
                    }
                }
            }
            for (prefsName in allowedPrefs.sorted()) {
                val f = File(paths.sharedPrefsDir, prefsName)
                if (f.exists() && !Files.isSymbolicLink(f.toPath()) && f.isFile) {
                    if (f.delete() || !f.exists()) {
                        removedPrefs++
                        removedPaths.add("shared_prefs/$prefsName")
                    } else {
                        errors.add("prefs_delete_failed:$prefsName")
                        anyFailure = true
                    }
                }
            }

            val remainingOwned = listOf(storageTarget, cacheTarget).any { pathEntryExists(it) }
            val ledgerOk = ownership.update { recs, _ ->
                val cur = recs[name] ?: return@update
                if (cur.cleanupState == OwnershipCleanupState.OWNERSHIP_UNKNOWN) return@update
                recs[name] = if (anyFailure || remainingOwned) {
                    cur.copy(
                        lifecycleState = OwnershipLifecycleState.CLOSED,
                        cleanupState = cur.cleanupState,
                        cleanupAttemptCount = cur.cleanupAttemptCount + 1,
                        lastCleanupAttemptAtMs = now,
                        lastCleanupResult = "reconcile_disk_sweep_incomplete_or_failed",
                        diskCleanupVerified = false,
                    )
                } else {
                    cur.copy(
                        lifecycleState = OwnershipLifecycleState.CLOSED,
                        cleanupState = OwnershipCleanupState.DELETE_CONFIRMED,
                        historicalDirectoryMapping = cur.historicalDirectoryMapping ?: cur.relativeDirectoryMapping,
                        relativeDirectoryMapping = null,
                        storageDirectories = emptyList(),
                        cacheDirectories = emptyList(),
                        prefsFileNames = emptyList(),
                        cleanupAttemptCount = cur.cleanupAttemptCount + 1,
                        lastCleanupAttemptAtMs = now,
                        lastCleanupResult = "reconcile_disk_directories_verified_absent",
                        diskCleanupVerified = true,
                    )
                }
            }
            if (!ledgerOk) errors.add("ledger_update_failed:$name")
        }

        val finalSnap = ownership.snapshot()
        return report(
            Report(
                removedStorageDirs = removedStorage,
                removedCacheDirs = removedCache,
                removedPrefsFiles = removedPrefs,
                removedPrefStore = false,
                errors = errors,
                skippedReason = null,
                ledgerHealthy = finalSnap.healthy,
                manualDiskSweepAllowed = true,
                prefStoreStatus = inspection.status,
                protectedPaths = protectedPaths.filter { it != "Default" }.sorted(),
                markedOwnershipUnknown = markedUnknown.sorted(),
                removedPaths = removedPaths.sorted(),
                recordsPersisted = finalSnap.healthy,
            )
        )
    }

    private fun markOwnershipUnknown(ownership: ProfileOwnershipStore, name: String, reason: String): Boolean {
        return ownership.update { recs, _ ->
            val cur = recs[name] ?: return@update
            if (cur.cleanupState == OwnershipCleanupState.OWNERSHIP_UNKNOWN) return@update
            recs[name] = cur.copy(
                lifecycleState = OwnershipLifecycleState.CLOSED,
                cleanupState = OwnershipCleanupState.OWNERSHIP_UNKNOWN,
                lastCleanupAttemptAtMs = System.currentTimeMillis(),
                lastCleanupResult = reason,
                diskCleanupVerified = false,
            )
        }
    }

    private fun verifyDirectChild(target: File, root: File): Boolean {
        return try {
            if (Files.isSymbolicLink(root.toPath())) return false
            val rootNorm = root.absoluteFile.toPath().normalize()
            val parentNorm = target.absoluteFile.toPath().normalize().parent
            parentNorm == rootNorm && target.name != "Default" && PROFILE_DIR_REGEX.matches(target.name)
        } catch (_: Throwable) {
            false
        }
    }

    private fun pathEntryExists(f: File): Boolean = f.exists() || Files.isSymbolicLink(f.toPath())

    fun deleteTreeNoFollow(rootFile: File): Boolean {
        val rootPath = rootFile.toPath()
        if (!pathEntryExists(rootFile)) return true
        return try {
            deletePathInternal(rootPath, 0)
            !pathEntryExists(rootFile)
        } catch (_: Throwable) {
            !pathEntryExists(rootFile)
        }
    }

    private fun deletePathInternal(path: Path, depth: Int): Boolean {
        if (depth > 64) return false
        if (Files.isSymbolicLink(path)) {
            return try {
                Files.deleteIfExists(path)
                true
            } catch (_: Throwable) {
                false
            }
        }
        val isDir = try { Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS) } catch (_: Throwable) { false }
        if (isDir) {
            val children = try {
                Files.newDirectoryStream(path).use { ds -> ds.toList() }
            } catch (_: Throwable) {
                return false
            }
            var ok = true
            for (child in children) {
                if (!deletePathInternal(child, depth + 1)) ok = false
            }
            return try {
                Files.deleteIfExists(path)
                ok && !Files.exists(path, LinkOption.NOFOLLOW_LINKS)
            } catch (_: Throwable) {
                false
            }
        }
        return try {
            Files.deleteIfExists(path) || !Files.exists(path, LinkOption.NOFOLLOW_LINKS)
        } catch (_: Throwable) {
            false
        }
    }

    fun sweepForApp(context: Context): Report {
        val ctx = context.applicationContext
        val proc = currentProcessNameStrict()
        if (proc == null || proc != ctx.packageName) {
            val r = Report(0, 0, 0, false, emptyList(), skippedReason = "non_main_or_unknown_process", manualDiskSweepAllowed = false)
            writeSummary(ctx, r)
            return r
        }
        val ownership = ProfileOwnershipStore.defaultForContext(ctx)
        val (wvPkg, wvVer) = queryWebViewPackageInfoWithoutInit(ctx)
        val opts = SweepOptions(
            processName = proc,
            expectedPackageName = ctx.packageName,
            webViewPackage = wvPkg,
            webViewVersion = wvVer,
        )
        val report = try {
            sweepOnColdStart(defaultPaths(ctx), ownership, opts)
        } catch (t: Throwable) {
            Report(0, 0, 0, false, listOf("sweep_for_app_exception:${t.javaClass.simpleName}"), skippedReason = "sweep_exception")
        }
        writeSummary(ctx, report)
        return report
    }

    private fun report(report: Report): Report {
        if (report.errors.isNotEmpty() || report.totalRemovedItems > 0 || report.skippedReason != null || report.markedOwnershipUnknown.isNotEmpty()) {
            Log.i(
                TAG,
                "cold_start_sweep status=${report.prefStoreStatus} manualGate=${report.manualDiskSweepAllowed} " +
                    "storage=${report.removedStorageDirs} cache=${report.removedCacheDirs} prefs=${report.removedPrefsFiles} " +
                    "unknown=${report.markedOwnershipUnknown.size} skipped=${report.skippedReason} errors=${report.errors.size}"
            )
        }
        return report
    }

    private fun writeSummary(context: Context, report: Report) {
        try {
            val dir = File(context.filesDir, "profile_ownership").apply { mkdirs() }
            val out = File(dir, "last_janitor_report.json")
            val tmp = File(dir, "last_janitor_report.json.tmp")
            FileOutputStream(tmp, false).use { fos ->
                fos.write(report.toJson().toString(2).toByteArray(Charsets.UTF_8))
                fos.fd.sync()
            }
            android.system.Os.rename(tmp.absolutePath, out.absolutePath)
        } catch (_: Throwable) {
            // Diagnostics only; never affect safety decisions.
        }
    }
}
