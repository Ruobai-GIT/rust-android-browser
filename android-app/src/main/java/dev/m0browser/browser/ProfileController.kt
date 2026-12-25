package dev.m0browser.browser

import android.content.Context
import androidx.webkit.ProfileStore
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import java.io.File
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList

enum class PrivateCleanupState(val label: String) {
    Idle("未开启无痕"),
    Active("无痕会话进行中"),
    CleanupAccepted("无痕已关闭，Profile 注册表删除已确认（部分磁盘写入可能异步完成）"),
    AlreadyAbsent("无痕已关闭（该配置在注册表中已不存在）"),
    PendingColdStart("无痕已关闭，配置数据将在下次冷启动清理"),
    PendingRetry("旧无痕配置待清理，将重试清理"),
    PausedNeedsUpdate("无痕清理持续失败，已暂停新无痕会话，请更新系统 WebView"),
    UnsupportedMultiProfile("当前系统 WebView 不支持多 Profile，请更新系统 WebView 后使用无痕"),
}

data class PrivateSession(
    val sessionId: String,
    val profileName: String,
    val groupId: String = sessionId,
    val openTabIds: MutableSet<String> = mutableSetOf(),
    var closed: Boolean = false,
    var profileDirectoryMapping: String? = null,
)

class PrivateSessionException(val code: String, message: String) : Exception(message)

/**
 * Owns private profile lifecycle backed by ProfileOwnershipStore (main-thread only for ProfileStore calls).
 *
 * Core invariants:
 *  - Ownership record is persisted BEFORE a session name can ever be bound to a WebView. If persistence fails,
 *    session creation is refused (Fail-Closed).
 *  - A Profile instance becomes loaded in this process once WebViewCompat.setProfile succeeds. That sets
 *    loadedProcessInstanceId = current processInstanceId in the ledger: janitor NEVER touches its disk dirs
 *    during this process lifetime, and it never enters OwnershipCleanupState.DELETE_CONFIRMED until process exit
 *    or verified deletion. (Chromium keeps AwBrowserContext instances alive until process exit.)
 *  - Directory binding verification: before calling setProfile, snapshot existing Profile N directories under
 *    app_webview; after setProfile, diff the directory set. Exactly ONE new "Profile N" directory confirms the
 *    mapping; ZERO new directories means Chromium's rolled-back counter reused a pre-existing directory -> the
 *    WebView is destroyed immediately WITHOUT loading any page, the dirty directory is recorded under its
 *    ORIGINAL owner (or marked OWNERSHIP_UNKNOWN), and allocation retries with a fresh name.
 *  - Concurrent independent sessions are supported via groupId: tabs with the same groupId share a session;
 *    explicit openPrivateSessionGroup / newGroupForTab starts an independent concurrent group with its own Profile.
 *  - Unknown throwables and unverified deleteProfile(false) are NEVER treated as confirmed success.
 */
class ProfileController private constructor(
    private val appContext: Context,
    private val featureChecker: (String) -> Boolean,
    private val profileStoreProvider: () -> ProfileStore,
    private val deleteProfileFn: (ProfileStore, String) -> Boolean = { store, name -> store.deleteProfile(name) },
    private val allProfileNamesFn: ((ProfileStore) -> List<String>)? = null,
    private val nowMs: () -> Long = System::currentTimeMillis,
    private val sessionDestroyHook: ((Set<String>) -> Unit)? = null,
    private val ownershipStore: ProfileOwnershipStore,
    private val webViewVersionProvider: () -> Pair<String, String> = {
        PrivateProfileJanitor.queryWebViewPackageInfoWithoutInit(appContext)
    },
    private val physicalReconcilePathsProvider: (() -> PrivateProfileJanitor.Paths?)? = null,
) {
    /** 7-arg constructor for simulations: isolated ownership ledger per instance to avoid test pollution. */
    constructor(
        appContext: Context,
        featureChecker: (String) -> Boolean,
        profileStoreProvider: () -> ProfileStore,
        deleteProfileFn: (ProfileStore, String) -> Boolean,
        allProfileNamesFn: ((ProfileStore) -> List<String>)?,
        nowMs: () -> Long,
        sessionDestroyHook: ((Set<String>) -> Unit)?,
    ) : this(
        appContext.applicationContext,
        featureChecker,
        profileStoreProvider,
        deleteProfileFn,
        allProfileNamesFn,
        nowMs,
        sessionDestroyHook,
        ProfileOwnershipStore(
            File(appContext.cacheDir, "pc_sim_ledger_${UUID.randomUUID()}")
        ),
        {
            PrivateProfileJanitor.queryWebViewPackageInfoWithoutInit(appContext)
        },
    )

    /** Constructor with explicit ownership store for deterministic tests. */
    constructor(
        appContext: Context,
        featureChecker: (String) -> Boolean,
        profileStoreProvider: () -> ProfileStore,
        deleteProfileFn: (ProfileStore, String) -> Boolean,
        allProfileNamesFn: ((ProfileStore) -> List<String>)?,
        nowMs: () -> Long,
        sessionDestroyHook: ((Set<String>) -> Unit)?,
        ownershipStore: ProfileOwnershipStore,
    ) : this(
        appContext.applicationContext,
        featureChecker,
        profileStoreProvider,
        deleteProfileFn,
        allProfileNamesFn,
        nowMs,
        sessionDestroyHook,
        ownershipStore,
        {
            PrivateProfileJanitor.queryWebViewPackageInfoWithoutInit(appContext)
        },
    )

    enum class SessionCloseOutcome {
        NoPrivateTabsClosed,
        ClosedSessionAndCleanupAccepted,
        ClosedSessionAlreadyAbsent,
        ClosedSessionPendingRetry,
    }

    data class OrphanCleanupReport(
        val multiProfileSupported: Boolean,
        val foundPrivateNames: List<String>,
        val deletedAccepted: List<String>,
        val alreadyAbsent: List<String>,
        val failedNames: List<String>,
        val pendingRetryNames: List<String>,
        val ownershipUnknownNames: List<String> = emptyList(),
        val ownershipLedgerHealthy: Boolean = true,
    )

    /** Live view of pending profile names tracked in the ownership ledger (read-only copy per access). */
    val pendingNames: MutableSet<String>
        get() = ownershipStore.snapshot().records.values
            .filter { r -> isPendingLedgerState(r) }
            .map { it.profileName }
            .toCollection(linkedSetOf())

    private val consecutiveFailedAttempts = linkedMapOf<String, Int>()
    private val loadedInThisProcessNames: MutableSet<String> = mutableSetOf()
    private val verifiedDeletedThisProcessNames: MutableSet<String> = mutableSetOf()

    @Volatile
    var multiProfileSupported: Boolean = false
        private set

    @Volatile
    var privateSessionPaused: Boolean = false
        private set

    @Volatile
    var statusState: PrivateCleanupState = PrivateCleanupState.Idle
        private set

    @Volatile
    var lastDiagnostic: String = ""
        private set

    @Volatile
    var autoRetryEnabled: Boolean = false

    private val mainHandler by lazy { android.os.Handler(android.os.Looper.getMainLooper()) }
    private val retryRunnable = Runnable {
        if (!autoRetryEnabled || privateSessionPaused || !hasRetryablePendingNames()) return@Runnable
        if (isMainThread()) retryPendingCleanupSafely()
    }

    private fun isMainThread(): Boolean = android.os.Looper.myLooper() == android.os.Looper.getMainLooper()

    private fun retryPendingCleanupSafely() {
        try {
            retryPendingCleanupInternal()
            notifyChanged()
        } catch (t: Throwable) {
            lastDiagnostic = "auto_retry_error:${t.javaClass.simpleName}"
        }
        scheduleRetryIfNeeded()
    }

    private fun scheduleRetryIfNeeded() {
        if (!autoRetryEnabled) return
        mainHandler.removeCallbacks(retryRunnable)
        if (privateSessionPaused || !hasRetryablePendingNames()) return
        mainHandler.postDelayed(retryRunnable, 5_000L)
    }

    private val stateLock = Any()
    private val groupActiveSessionId = linkedMapOf<String, String>()
    private val allSessions = linkedMapOf<String, PrivateSession>()
    private val sessionIdByTab = mutableMapOf<String, String>()
    private var defaultGroupId = "default-group"

    private val listeners = CopyOnWriteArrayList<() -> Unit>()

    fun addListener(listener: () -> Unit): () -> Unit {
        listeners.add(listener)
        return { listeners.remove(listener) }
    }

    private fun notifyChanged() {
        listeners.forEach { it() }
    }

    private fun isPendingLedgerState(r: ProfileOwnershipRecord): Boolean {
        return r.cleanupState == OwnershipCleanupState.PENDING_DELETE ||
            r.cleanupState == OwnershipCleanupState.PENDING_COLD_START ||
            r.cleanupState == OwnershipCleanupState.DELETE_FAILED
    }

    private fun hasRetryablePendingNames(): Boolean = synchronized(stateLock) {
        ownershipStore.snapshot().records.values.any { r ->
            isPendingLedgerState(r) &&
                r.cleanupState != OwnershipCleanupState.PENDING_COLD_START &&
                r.cleanupState != OwnershipCleanupState.OWNERSHIP_UNKNOWN &&
                r.profileName !in loadedInThisProcessNames &&
                r.loadedProcessInstanceId != ownershipStore.processInstanceId
        }
    }

    private fun isProfileInUseError(t: Throwable): Boolean {
        return t is IllegalStateException &&
            (t.message?.contains("Cannot delete in-use profile", ignoreCase = true) == true)
    }

    fun isFeatureSupportedNow(): Boolean = try { featureChecker(WebViewFeature.MULTI_PROFILE) } catch (_: Throwable) { false }

    fun activePrivateSession(): PrivateSession? = synchronized(stateLock) {
        groupActiveSessionId.values.toList().asReversed().firstNotNullOfOrNull { sid ->
            allSessions[sid]?.takeIf { !it.closed }?.let { s -> s.copy(openTabIds = s.openTabIds.toMutableSet()) }
        }
    }

    fun activePrivateSessionForGroup(groupId: String): PrivateSession? = synchronized(stateLock) {
        val sid = groupActiveSessionId[groupId] ?: return@synchronized null
        allSessions[sid]?.takeIf { !it.closed }?.let { s -> s.copy(openTabIds = s.openTabIds.toMutableSet()) }
    }

    fun allActivePrivateSessionsSnapshot(): List<PrivateSession> = synchronized(stateLock) {
        allSessions.values.filter { !it.closed }.map { s -> s.copy(openTabIds = s.openTabIds.toMutableSet()) }
    }

    fun allPrivateProfileNamesSnapshot(): List<String> = synchronized(stateLock) {
        allSessions.values.map { it.profileName }
    }

    fun openTabIdsForSession(sessionId: String): Set<String> = synchronized(stateLock) {
        allSessions[sessionId]?.openTabIds?.toSet() ?: emptySet()
    }

    fun sessionIdForTab(tabId: String): String? = synchronized(stateLock) { sessionIdByTab[tabId] }

    // A paused private tab still belongs to its session even when its renderer is gone.
    fun groupIdForTab(tabId: String): String? = synchronized(stateLock) {
        val sid = sessionIdByTab[tabId] ?: return@synchronized null
        allSessions[sid]?.takeIf { !it.closed }?.groupId
    }

    fun profileNameForTab(tabId: String): String? = synchronized(stateLock) {
        val sid = sessionIdByTab[tabId] ?: return@synchronized null
        allSessions[sid]?.takeIf { !it.closed }?.profileName
    }

    fun privateTabIdsSnapshot(): List<String> = synchronized(stateLock) { sessionIdByTab.keys.toList() }

    /** Marks a profile as loaded into Chromium AwBrowserContextStore in this process. Never unset until process exit. */
    fun markProfileLoadedInThisProcess(profileName: String) {
        synchronized(stateLock) {
            loadedInThisProcessNames.add(profileName)
            ownershipStore.update { recs, _ ->
                val cur = recs[profileName] ?: return@update
                recs[profileName] = cur.copy(loadedProcessInstanceId = ownershipStore.processInstanceId)
            }
        }
    }

    /**
     * Allocates (or joins an existing group session) a private session BEFORE WebView creation.
     * Does NOT call WebViewCompat.setProfile itself; BrowserHost binds profile and then confirms mapping.
     */
    @Throws(PrivateSessionException::class)
    fun acquireOrCreateSessionForTab(tabId: String, groupId: String? = null): PrivateSession {
        if (hasRetryablePendingNames()) {
            runCatching { cleanupOrphanedProfilesOnStartup() }
        }
        // Hard gate before allocating ANY new private session name: if a prior process's private
        // orphan left ledger-mapped physical directories on disk (e.g. SIGKILL rolled back pref_store
        // counter/list), reconcile them FIRST. Never proceed to setProfile while dirty prior-process
        // orphan directories remain on disk, because Chromium's rolled-back counter would otherwise
        // hand those exact Profile N paths to the new private profile name.
        ensurePriorProcessOrphanDisksReconciledBeforeAllocate()
        synchronized(stateLock) {
            // Already registered tab (e.g. Activity recreation or selecting a background private tab):
            // ALWAYS return its existing session, never join the current active session (prevents cross-session merge).
            val existingSid = sessionIdByTab[tabId]
            if (existingSid != null) {
                val s = allSessions[existingSid]
                if (s != null && !s.closed) {
                    s.openTabIds.add(tabId)
                    return s.copy(openTabIds = s.openTabIds.toMutableSet())
                }
            }

            val effectiveGroup = groupId ?: defaultGroupId
            if (!isFeatureSupportedNow()) {
                multiProfileSupported = false
                statusState = PrivateCleanupState.UnsupportedMultiProfile
                lastDiagnostic = "create_private_denied_missing_multi_profile"
                notifyChanged()
                throw PrivateSessionException(
                    "multi_profile_unsupported",
                    "当前系统 WebView 不支持独立多 Profile，暂无法开启无痕浏览；普通浏览不受影响。请更新系统 WebView。",
                )
            }
            multiProfileSupported = true
            if (privateSessionPaused) {
                statusState = PrivateCleanupState.PausedNeedsUpdate
                notifyChanged()
                throw PrivateSessionException(
                    "private_session_paused",
                    "此前无痕数据清理持续失败，已暂停新无痕会话；请更新系统 WebView 或稍后重试。",
                )
            }

            val ledger = ownershipStore.snapshot()
            if (!ledger.healthy) {
                statusState = PrivateCleanupState.PausedNeedsUpdate
                lastDiagnostic = "ownership_ledger_unhealthy:${ledger.errorDetail}"
                notifyChanged()
                throw PrivateSessionException(
                    "ownership_ledger_unhealthy",
                    "无痕所有权记录校验未通过，为防止误删或数据串用已暂停新建无痕会话。请重启应用或更新 WebView。",
                )
            }

            val activeForGroup = groupActiveSessionId[effectiveGroup]?.let { allSessions[it] }
            if (activeForGroup != null && !activeForGroup.closed) {
                activeForGroup.openTabIds.add(tabId)
                sessionIdByTab[tabId] = activeForGroup.sessionId
                statusState = PrivateCleanupState.Active
                notifyChanged()
                return activeForGroup.copy(openTabIds = activeForGroup.openTabIds.toMutableSet())
            }

            var profileName: String
            var candidateSession: PrivateSession
            var guard = 0
            do {
                guard++
                if (guard > 50) {
                    throw PrivateSessionException("profile_name_allocation_exhausted", "无法分配未使用过的无痕 Profile 名称")
                }
                profileName = "private_${UUID.randomUUID()}"
            } while (profileName in ledger.usedProfileNames)

            val sid = UUID.randomUUID().toString()
            candidateSession = PrivateSession(sessionId = sid, profileName = profileName, groupId = effectiveGroup, openTabIds = mutableSetOf(tabId))
            val (wvPkg, wvVer) = webViewVersionProvider()
            val rec = ProfileOwnershipRecord(
                profileName = profileName,
                sessionUuid = sid,
                createdAtMs = nowMs(),
                profileType = "PRIVATE",
                lifecycleState = OwnershipLifecycleState.ACTIVE,
                cleanupState = OwnershipCleanupState.ACTIVE,
                ownerProcessInstanceId = ownershipStore.processInstanceId,
                webViewPackage = wvPkg,
                webViewVersion = wvVer,
                lastCleanupResult = "allocated_before_webview",
            )
            val saved = ownershipStore.update { recs, used ->
                if (recs.containsKey(profileName) || used.contains(profileName)) {
                    throw IllegalStateException("profile name reuse prevented")
                }
                recs[profileName] = rec
                used.add(profileName)
            }
            if (!saved) {
                lastDiagnostic = "ownership_persist_failed_on_allocate"
                throw PrivateSessionException("ownership_persist_failed", "无法持久化无痕所有权记录，已拒绝开启无痕以保护数据安全")
            }
            allSessions[sid] = candidateSession
            groupActiveSessionId[effectiveGroup] = sid
            sessionIdByTab[tabId] = sid
            statusState = PrivateCleanupState.Active
            notifyChanged()
            return candidateSession.copy(openTabIds = candidateSession.openTabIds.toMutableSet())
        }
    }

    /**
     * Called by BrowserHost immediately after WebViewCompat.setProfile succeeds, passing the set of
     * Profile N directories present in app_webview BEFORE and AFTER setProfile.
     * Returns confirmed relative directory mapping, or null if mapping could not be safely proven.
     */
    fun confirmProfileBindingAndRecordMapping(tabId: String, beforeDirs: Set<String>, afterDirs: Set<String>): String? {
        val profileName = profileNameForTab(tabId) ?: return null
        val added = (afterDirs - beforeDirs).filter { Regex("^Profile [1-9][0-9]*$").matches(it) }
        val removed = (beforeDirs - afterDirs).filter { Regex("^Profile [1-9][0-9]*$").matches(it) }
        markProfileLoadedInThisProcess(profileName)
        // Re-binding a profile whose AwBrowserContext is ALREADY instantiated in this process
        // (e.g. Activity recreation) returns the same in-memory Entry in AwBrowserContextStore and
        // therefore creates NO new directory (added is empty). Our ledger already holds its confirmed
        // mapping from the first setProfile in this process: reuse it after verifying the directory exists.
        val priorMapping = ownershipStore.getRecord(profileName)?.relativeDirectoryMapping
        if (added.isEmpty() && priorMapping != null && priorMapping in afterDirs && removed.isEmpty()) {
            ownershipStore.update { recs, _ ->
                val cur = recs[profileName] ?: return@update
                recs[profileName] = cur.copy(
                    relativeDirectoryMapping = priorMapping,
                    storageDirectories = (cur.storageDirectories + priorMapping).distinct(),
                    loadedProcessInstanceId = ownershipStore.processInstanceId,
                    lastCleanupResult = "binding_reused_existing_in_process_context_mapping",
                )
            }
            synchronized(stateLock) {
                for ((_, s) in allSessions) {
                    if (s.profileName == profileName && !s.closed) s.profileDirectoryMapping = priorMapping
                }
            }
            return priorMapping
        }
        if (added.size != 1 || removed.isNotEmpty()) {
            // Ambiguous directory mapping: do NOT persist any unproven path. Keep ownership at the name level,
            // allow ProfileStore official cleanup by name later (once process exits), block page load now.
            ownershipStore.update { recs, _ ->
                val cur = recs[profileName] ?: return@update
                recs[profileName] = cur.copy(
                    lastCleanupResult = "directory_mapping_ambiguous_added=${added.size}_removed=${removed.size}",
                    loadedProcessInstanceId = ownershipStore.processInstanceId,
                )
            }
            lastDiagnostic = "binding_dir_diff_ambiguous added=$added removed=$removed"
            return null
        }
        val mapping = added.single()
        val ok = ownershipStore.update { recs, _ ->
            val cur = recs[profileName] ?: return@update
            recs[profileName] = cur.copy(
                relativeDirectoryMapping = mapping,
                storageDirectories = (cur.storageDirectories + mapping).distinct(),
                loadedProcessInstanceId = ownershipStore.processInstanceId,
                lastCleanupResult = "binding_dir_confirmed",
            )
        }
        if (ok) {
            synchronized(stateLock) {
                for ((_, s) in allSessions) {
                    if (s.profileName == profileName && !s.closed) {
                        s.profileDirectoryMapping = mapping
                    }
                }
            }
            return mapping
        }
        return null
    }

    /** Rolls back a newly created session whose WebView failed binding, or whose directory diff proved dirty reuse. */
    fun rollbackTabRegistration(tabId: String) {
        val sid = sessionIdForTab(tabId)
        onTabClosed(tabId, destroyViewsHook = null)
        if (sid != null) {
            synchronized(stateLock) {
                // If rollback left no live tabs and session already closed, ensure group active pointer cleared.
                if (allSessions[sid]?.closed == true) {
                    groupActiveSessionId.entries.removeAll { it.value == sid }
                }
            }
        }
    }

    fun cleanupOrphanedProfilesOnStartup(): OrphanCleanupReport {
        val supported = isFeatureSupportedNow()
        multiProfileSupported = supported
        if (!supported) {
            statusState = PrivateCleanupState.UnsupportedMultiProfile
            lastDiagnostic = "multi_profile_unsupported_provider"
            notifyChanged()
            return OrphanCleanupReport(false, emptyList(), emptyList(), emptyList(), emptyList(), pendingNames.toList())
        }

        // Never adopt arbitrary enumerated private_<uuid> names into deletion without an ownership record.
        // Enumerate ONLY for diagnostics and to cross-check ledger consistency.
        val store = try {
            profileStoreProvider()
        } catch (t: Throwable) {
            lastDiagnostic = "profile_store_unavailable:${t.javaClass.simpleName}"
            statusState = PrivateCleanupState.PendingRetry
            notifyChanged()
            return OrphanCleanupReport(true, emptyList(), emptyList(), emptyList(), listOf("profile_store"), pendingNames.toList())
        }

        val enumerated: List<String> = try {
            allProfileNamesFn?.invoke(store) ?: store.getAllProfileNames()
        } catch (t: Throwable) {
            lastDiagnostic = "enumerate_profiles_failed:${t.javaClass.simpleName}"
            statusState = PrivateCleanupState.PendingRetry
            notifyChanged()
            return OrphanCleanupReport(true, emptyList(), emptyList(), emptyList(), listOf("enumerate"), pendingNames.toList())
        }

        val snap = ownershipStore.snapshot()
        val unknownFound = enumerated.filter { name ->
            isPrivateProfileName(name) && snap.records[name] == null
        }.sorted()
        lastDiagnostic = "startup_cleanup enumeratedPrivate=${enumerated.count { isPrivateProfileName(it) }} untrackedUnknown=${unknownFound.size} ledgerHealthy=${snap.healthy}"

        val report = if (!snap.healthy) {
            OrphanCleanupReport(
                multiProfileSupported = true,
                foundPrivateNames = emptyList(),
                deletedAccepted = emptyList(),
                alreadyAbsent = emptyList(),
                failedNames = listOf("ownership_ledger_unhealthy"),
                pendingRetryNames = emptyList(),
                ownershipUnknownNames = unknownFound,
                ownershipLedgerHealthy = false,
            )
        } else {
            val r1 = retryPendingCleanupInternal(enumerated.toSet())
            reconcileOrphanDisksAfterRegistryInit()
            val stillPendingDisk = pendingPhysicalOrphanDirectories()
            val r2 = if (stillPendingDisk.isNotEmpty() && r1.failedNames.isEmpty()) {
                // Surface disk-reclaim failure honestly instead of reporting silent success.
                r1.copy(failedNames = (r1.failedNames + "disk_orphan_reconcile_pending").distinct())
            } else r1
            r2.copy(ownershipUnknownNames = unknownFound, ownershipLedgerHealthy = true)
        }
        if (!report.ownershipLedgerHealthy) {
            statusState = PrivateCleanupState.PausedNeedsUpdate
        }
        scheduleRetryIfNeeded()
        notifyChanged()
        return report
    }

    /**
     * True only for the real application controller (createForApp), which owns the single app-wide
     * ownership ledger. Isolated test/simulation controllers never touch real Profile directories.
     */
    fun hasPhysicalReconcileEnabled(): Boolean = physicalReconcilePathsProvider != null

    private fun reconcileOptions(): PrivateProfileJanitor.SweepOptions {
        val (wvPkg, wvVer) = webViewVersionProvider()
        return PrivateProfileJanitor.SweepOptions(
            processName = PrivateProfileJanitor.currentProcessNameStrict(),
            expectedPackageName = appContext.packageName,
            webViewPackage = wvPkg,
            webViewVersion = wvVer,
        )
    }

    /**
     * Runs AFTER Chromium ProfileStore registry is initialized and before any new setProfile in this process.
     * Only deletes physical directories for ledger-owned PRIVATE records that:
     *  - were NOT loaded in this process (loadedProcessInstanceId != current process instance), and
     *  - are NOT currently registered in Chromium's live ProfileStore.getAllProfileNames(), and
     *  - carry an exact creation-time-confirmed Profile N mapping (never inferred from Profile N numbers).
     */
    fun reconcileOrphanDisksAfterRegistryInit(): PrivateProfileJanitor.Report? {
        val pathsProvider = physicalReconcilePathsProvider ?: return null
        if (!isFeatureSupportedNow()) return null
        val paths = try { pathsProvider() } catch (_: Throwable) { null } ?: return null
        if (!ownershipStore.snapshot().healthy) return null
        // Fast path: nothing in ledger claims a live directory mapping that isn't disk-verified and isn't loaded here.
        val snap = ownershipStore.snapshot()
        val candidates = snap.records.values.filter { r ->
            r.profileType == "PRIVATE" &&
                !r.diskCleanupVerified &&
                r.cleanupState != OwnershipCleanupState.OWNERSHIP_UNKNOWN &&
                r.relativeDirectoryMapping != null &&
                r.loadedProcessInstanceId != ownershipStore.processInstanceId
        }
        if (candidates.isEmpty()) return null
        val liveNames = try {
            (allProfileNamesFn?.invoke(profileStoreProvider()) ?: profileStoreProvider().getAllProfileNames()).toSet()
        } catch (_: Throwable) {
            return null // Cannot verify live registry -> Fail-Closed, do not touch disk.
        }
        // Only consider records that are also absent from live registry (or closed pending states being reconciled).
        val relevant = candidates.filter { r ->
            r.profileName !in liveNames &&
                (r.cleanupState in setOf(
                    OwnershipCleanupState.PENDING_DELETE,
                    OwnershipCleanupState.PENDING_COLD_START,
                    OwnershipCleanupState.DELETE_FAILED,
                ) || (r.cleanupState == OwnershipCleanupState.DELETE_CONFIRMED && !r.diskCleanupVerified))
        }
        if (relevant.isEmpty()) return null
        val report = try {
            PrivateProfileJanitor.sweepReconciledDisk(paths, ownershipStore, reconcileOptions(), liveNames)
        } catch (t: Throwable) {
            lastDiagnostic = "reconcile_disk_exception:${t.javaClass.simpleName}"
            return null
        }
        lastDiagnostic = "reconcile_disk status=${report.prefStoreStatus} gate=${report.manualDiskSweepAllowed} removedStorage=${report.removedStorageDirs} removedCache=${report.removedCacheDirs} unknown=${report.markedOwnershipUnknown.size} errors=${report.errors.size}"
        android.util.Log.i("ProfileController", lastDiagnostic)
        return report
    }

    private fun pendingPhysicalOrphanDirectories(): List<String> {
        val pathsProvider = physicalReconcilePathsProvider ?: return emptyList()
        val paths = try { pathsProvider() } catch (_: Throwable) { null } ?: return emptyList()
        val snap = ownershipStore.snapshot()
        if (!snap.healthy) return listOf("ownership_ledger_unhealthy")
        val liveNames = try {
            (allProfileNamesFn?.invoke(profileStoreProvider()) ?: profileStoreProvider().getAllProfileNames()).toSet()
        } catch (_: Throwable) {
            return listOf("live_registry_unavailable")
        }
        val dataDir = paths.webViewDataDir.canonicalFile
        val out = mutableListOf<String>()
        for (r in snap.records.values) {
            if (r.profileType != "PRIVATE" || r.diskCleanupVerified) continue
            if (r.cleanupState == OwnershipCleanupState.OWNERSHIP_UNKNOWN) continue
            if (r.loadedProcessInstanceId == ownershipStore.processInstanceId) continue
            if (r.profileName in liveNames) continue
            val mapping = r.relativeDirectoryMapping ?: continue
            val f = File(dataDir, mapping)
            val canonicalOk = try { f.canonicalFile.parentFile == dataDir } catch (_: Throwable) { false }
            if (canonicalOk && (f.exists() || java.nio.file.Files.isSymbolicLink(f.toPath()))) {
                out.add(mapping)
            }
        }
        return out.distinct().sorted()
    }

    @Throws(PrivateSessionException::class)
    private fun ensurePriorProcessOrphanDisksReconciledBeforeAllocate() {
        if (physicalReconcilePathsProvider == null) return
        if (!isFeatureSupportedNow()) return
        if (!ownershipStore.snapshot().healthy) return // Ledger-unhealthy path below reports precise error.
        // Always reconcile prior-process orphans before a new private session when candidates exist.
        reconcileOrphanDisksAfterRegistryInit()
        val remaining = pendingPhysicalOrphanDirectories()
        if (remaining.isNotEmpty()) {
            statusState = PrivateCleanupState.PendingColdStart
            lastDiagnostic = "prior_orphan_disk_unreclaimed:$remaining"
            notifyChanged()
            throw PrivateSessionException(
                "prior_orphan_disk_unreclaimed",
                "检测到上次进程异常退出留下的无痕目录尚未完成安全清理（${remaining.joinToString("、")}），为保护数据隔离已暂缓开启新无痕会话；请重试或重启应用。",
            )
        }
    }

    private fun retryPendingCleanupInternal(existingNamesArg: Set<String>? = null): OrphanCleanupReport {
        val supported = isFeatureSupportedNow()
        multiProfileSupported = supported
        if (!supported) {
            val p = pendingNames.toList()
            return OrphanCleanupReport(false, p, emptyList(), emptyList(), p, p)
        }
        val store = try {
            profileStoreProvider()
        } catch (_: Throwable) {
            statusState = PrivateCleanupState.PendingRetry
            val p = pendingNames.toList()
            return OrphanCleanupReport(true, p, emptyList(), emptyList(), p, p)
        }

        val activeNames: Set<String>
        val targets: List<String>
        synchronized(stateLock) {
            activeNames = allSessions.values.filter { !it.closed }.map { it.profileName }.toSet()
            targets = ownershipStore.snapshot().records.values
                .filter { isPendingLedgerState(it) && it.cleanupState != OwnershipCleanupState.OWNERSHIP_UNKNOWN }
                .map { it.profileName }
                .filter {
                    it !in activeNames &&
                        it !in loadedInThisProcessNames &&
                        // Never retry-delete a profile loaded in this process instance, even if another
                        // ProfileController instance sharing this ledger owns that record.
                        ownershipStore.getRecord(it)?.loadedProcessInstanceId != ownershipStore.processInstanceId
                }
                .sorted()
        }

        val found = mutableListOf<String>()
        val accepted = mutableListOf<String>()
        val absent = mutableListOf<String>()
        val failed = mutableListOf<String>()
        val deferred = mutableListOf<String>()

        val existingNames: Set<String>? = try {
            existingNamesArg ?: (allProfileNamesFn?.invoke(store) ?: store.getAllProfileNames()).toSet()
        } catch (_: Throwable) {
            null
        }

        for (name in targets) {
            if (!isPrivateProfileName(name)) continue // Ledger schema forbids non-private names anyway.
            if (name in loadedInThisProcessNames) {
                deferred.add(name)
                continue
            }
            val rec = ownershipStore.getRecord(name) ?: continue
            if (rec.cleanupState == OwnershipCleanupState.OWNERSHIP_UNKNOWN) continue
            if (rec.loadedProcessInstanceId == ownershipStore.processInstanceId) {
                deferred.add(name)
                continue
            }

            if (existingNames != null && name !in existingNames) {
                // Verified absent from Chromium's registry: registry cleanup is confirmed, but physical disk
                // cleanup is NOT yet proven. Preserve any already-known directory mapping in storageDirectories so
                // the cold-start disk janitor (which runs before WebView init on the next launch) can verify and
                // remove physical directories instead of abandoning them once state becomes DELETE_CONFIRMED.
                // Do NOT touch disk here: on fresh process start we have no proven directory mapping, and on
                // in-process close Chromium's AwBrowserContext is still loaded in memory.
                val ok = ownershipStore.update { recs, _ ->
                    val cur = recs[name] ?: return@update
                    recs[name] = cur.copy(
                        cleanupState = OwnershipCleanupState.DELETE_CONFIRMED,
                        lifecycleState = OwnershipLifecycleState.CLOSED,
                        cleanupAttemptCount = cur.cleanupAttemptCount + 1,
                        lastCleanupAttemptAtMs = nowMs(),
                        lastCleanupResult = "registry_verified_absent_disk_pending=${cur.relativeDirectoryMapping != null}",
                    )
                }
                if (ok) {
                    synchronized(stateLock) { consecutiveFailedAttempts.remove(name) }
                    absent.add(name)
                    continue
                } else {
                    failed.add(name)
                    continue
                }
            }

            found.add(name)
            // Persist attempt state BEFORE invoking external API so mid-call process death recovers safely.
            ownershipStore.update { recs, _ ->
                val cur = recs[name] ?: return@update
                recs[name] = cur.copy(
                    lifecycleState = OwnershipLifecycleState.CLOSED,
                    cleanupState = OwnershipCleanupState.PENDING_DELETE,
                    lastCleanupResult = "attempting_profile_store_delete",
                    lastCleanupAttemptAtMs = nowMs(),
                )
            }

            try {
                val okFlag = deleteProfileFn(store, name)
                val postNames: Set<String>? = try {
                    (allProfileNamesFn?.invoke(store) ?: store.getAllProfileNames()).toSet()
                } catch (_: Throwable) {
                    null
                }
                when {
                    okFlag && (postNames == null || name !in postNames) -> {
                        ownershipStore.update { recs, _ ->
                            val cur = recs[name] ?: return@update
                            recs[name] = cur.copy(
                                cleanupState = OwnershipCleanupState.DELETE_CONFIRMED,
                                lifecycleState = OwnershipLifecycleState.CLOSED,
                                cleanupAttemptCount = cur.cleanupAttemptCount + 1,
                                lastCleanupAttemptAtMs = nowMs(),
                                lastCleanupResult = "delete_profile_accepted",
                            )
                        }
                        synchronized(stateLock) { consecutiveFailedAttempts.remove(name) }
                        accepted.add(name)
                    }
                    !okFlag && postNames != null && name !in postNames -> {
                        ownershipStore.update { recs, _ ->
                            val cur = recs[name] ?: return@update
                            recs[name] = cur.copy(
                                cleanupState = OwnershipCleanupState.DELETE_CONFIRMED,
                                lifecycleState = OwnershipLifecycleState.CLOSED,
                                cleanupAttemptCount = cur.cleanupAttemptCount + 1,
                                lastCleanupAttemptAtMs = nowMs(),
                                lastCleanupResult = "delete_profile_false_verified_absent",
                            )
                        }
                        synchronized(stateLock) { consecutiveFailedAttempts.remove(name) }
                        absent.add(name)
                    }
                    else -> {
                        // false but name still present OR true with contradictory presence: unknown/failed, never success.
                        recordDeleteFailure(name, "inconsistent_delete_result_true=${okFlag}_present=${postNames?.contains(name)}", countedAsException = false)
                        failed.add(name)
                    }
                }
            } catch (t: Throwable) {
                if (isProfileInUseError(t)) {
                    deferred.add(name)
                    ownershipStore.update { recs, _ ->
                        val cur = recs[name] ?: return@update
                        recs[name] = cur.copy(
                            cleanupState = OwnershipCleanupState.PENDING_COLD_START,
                            lifecycleState = OwnershipLifecycleState.CLOSED,
                            cleanupAttemptCount = cur.cleanupAttemptCount + 1,
                            lastCleanupAttemptAtMs = nowMs(),
                            lastCleanupResult = "in_use_deferred_to_cold_start",
                        )
                    }
                    synchronized(stateLock) {
                        loadedInThisProcessNames.add(name)
                        if (!privateSessionPaused) statusState = PrivateCleanupState.PendingColdStart
                    }
                } else {
                    failed.add(name)
                    recordDeleteFailure(name, "exception:${t.javaClass.simpleName}", countedAsException = true, throwable = t)
                }
            }
        }

        synchronized(stateLock) {
            if (!privateSessionPaused) {
                when {
                    activeSessionsExistLocked() -> statusState = PrivateCleanupState.Active
                    pendingNames.any { it !in loadedInThisProcessNames } -> statusState = PrivateCleanupState.PendingRetry
                    pendingNames.isNotEmpty() -> statusState = PrivateCleanupState.PendingColdStart
                    else -> statusState = if (failed.isEmpty()) PrivateCleanupState.Idle else PrivateCleanupState.PendingRetry
                }
            }
        }
        lastDiagnostic = "orphan_cleanup found=${found.size} accepted=${accepted.size} absent=${absent.size} deferred=${deferred.size} failed=${failed.size} pending=${pendingNames.size}"
        return OrphanCleanupReport(supported, found, accepted, absent, failed, pendingNames.toList())
    }

    private fun recordDeleteFailure(name: String, reason: String, countedAsException: Boolean, throwable: Throwable? = null) {
        val persistOk = ownershipStore.update { recs, _ ->
            val cur = recs[name] ?: return@update
            recs[name] = cur.copy(
                lifecycleState = OwnershipLifecycleState.CLOSED,
                cleanupState = OwnershipCleanupState.DELETE_FAILED,
                cleanupAttemptCount = cur.cleanupAttemptCount + 1,
                lastCleanupAttemptAtMs = nowMs(),
                lastCleanupResult = reason,
            )
        }
        synchronized(stateLock) {
            val count = (consecutiveFailedAttempts[name] ?: 0) + (if (countedAsException) 1 else 0)
            consecutiveFailedAttempts[name] = count
            if (countedAsException && throwable is IllegalStateException && count >= PAUSE_THRESHOLD_FAILURES) {
                privateSessionPaused = true
                statusState = PrivateCleanupState.PausedNeedsUpdate
            } else if (!privateSessionPaused) {
                statusState = PrivateCleanupState.PendingRetry
            }
            lastDiagnostic = "delete_profile_failed:$name:$reason:ledgerSaved=$persistOk"
        }
    }

    private fun activeSessionsExistLocked(): Boolean = allSessions.values.any { !it.closed }

    /** Removes a tab from its current session and closes that session if it now has no tabs. */
    fun releaseTabRegistrationOnly(tabId: String): String? {
        val profileToClose: String?
        synchronized(stateLock) {
            val sid = sessionIdByTab.remove(tabId)
            val s = sid?.let { allSessions[it] }
            if (s != null) {
                s.openTabIds.remove(tabId)
                if (s.openTabIds.isEmpty() && !s.closed) {
                    s.closed = true
                    profileToClose = s.profileName
                } else {
                    profileToClose = null
                }
                groupActiveSessionId.entries.removeAll { it.value == sid }
            } else {
                profileToClose = null
            }
        }
        if (profileToClose != null) {
            ownershipStore.update { recs, _ ->
                val cur = recs[profileToClose] ?: return@update
                if (cur.cleanupState != OwnershipCleanupState.OWNERSHIP_UNKNOWN) {
                    recs[profileToClose] = cur.copy(
                        lifecycleState = OwnershipLifecycleState.CLOSED,
                        cleanupState = OwnershipCleanupState.PENDING_COLD_START,
                        lastCleanupResult = "binding_rejected_reused_dir_pending_cold_start",
                    )
                }
            }
        }
        return profileToClose
    }

    /** Reconciles session openTabIds against the authoritative Rust core tab set after Activity recreation. */
    fun reconcileWithOpenTabs(openTabIdsInCore: Set<String>) {
        val emptyProfileNames = mutableListOf<String>()
        synchronized(stateLock) {
            for (t in sessionIdByTab.keys.toList()) {
                if (t !in openTabIdsInCore) {
                    val sid = sessionIdByTab.remove(t)
                    val s = sid?.let { allSessions[it] }
                    s?.openTabIds?.remove(t)
                }
            }
            for (s in allSessions.values.filter { !it.closed }.toList()) {
                s.openTabIds.retainAll { it in openTabIdsInCore }
                if (s.openTabIds.isEmpty()) {
                    s.closed = true
                    groupActiveSessionId.entries.removeAll { it.value == s.sessionId }
                    emptyProfileNames.add(s.profileName)
                }
            }
        }
        for (profile in emptyProfileNames) {
            ownershipStore.update { recs, _ ->
                val cur = recs[profile] ?: return@update
                if (cur.cleanupState != OwnershipCleanupState.OWNERSHIP_UNKNOWN) {
                    recs[profile] = cur.copy(
                        lifecycleState = OwnershipLifecycleState.CLOSED,
                        cleanupState = OwnershipCleanupState.PENDING_COLD_START,
                        lastCleanupResult = "reconciled_no_open_core_tabs",
                    )
                }
            }
            synchronized(stateLock) { allSessions.values.removeAll { it.profileName == profile } }
        }
        notifyChanged()
    }

    fun onTabClosed(
        tabId: String,
        destroyViewsHook: ((Set<String>) -> Unit)?,
        destroyExtraHook: ((Set<String>) -> Unit)? = null,
    ): SessionCloseOutcome {
        val closingSessionId: String?
        val idsToDestroy = mutableSetOf(tabId)
        synchronized(stateLock) {
            val sid = sessionIdByTab.remove(tabId) ?: return SessionCloseOutcome.NoPrivateTabsClosed
            val session = allSessions[sid] ?: return SessionCloseOutcome.NoPrivateTabsClosed
            session.openTabIds.remove(tabId)
            closingSessionId = if (session.openTabIds.isEmpty() && !session.closed) {
                session.closed = true
                groupActiveSessionId.entries.removeAll { it.value == sid }
                sid
            } else {
                null
            }
        }
        if (closingSessionId == null) {
            notifyChanged()
            return SessionCloseOutcome.NoPrivateTabsClosed
        }
        return finishClosingSession(closingSessionId, idsToDestroy, destroyViewsHook, destroyExtraHook)
    }

    private fun closeSessionByProfileName(profileName: String): SessionCloseOutcome {
        val sid: String
        val idsToDestroy: Set<String>
        synchronized(stateLock) {
            val s = allSessions.values.firstOrNull { it.profileName == profileName && !it.closed } ?: return SessionCloseOutcome.NoPrivateTabsClosed
            s.closed = true
            s.openTabIds.forEach { sessionIdByTab.remove(it) }
            idsToDestroy = s.openTabIds.toSet()
            groupActiveSessionId.entries.removeAll { it.value == s.sessionId }
            sid = s.sessionId
        }
        return finishClosingSession(sid, idsToDestroy, null, null)
    }

    private fun finishClosingSession(
        sessionId: String,
        idsToDestroy: Set<String>,
        destroyViewsHook: ((Set<String>) -> Unit)?,
        destroyExtraHook: ((Set<String>) -> Unit)?,
    ): SessionCloseOutcome {
        val closing = synchronized(stateLock) { allSessions[sessionId] } ?: return SessionCloseOutcome.NoPrivateTabsClosed

        // Persist CLOSING before destroying views.
        ownershipStore.update { recs, _ ->
            val cur = recs[closing.profileName] ?: return@update
            recs[closing.profileName] = cur.copy(lifecycleState = OwnershipLifecycleState.CLOSING, cleanupState = OwnershipCleanupState.CLOSING)
        }

        try { sessionDestroyHook?.invoke(idsToDestroy) } catch (_: Throwable) {}
        try { destroyViewsHook?.invoke(idsToDestroy) } catch (_: Throwable) {}
        try { destroyExtraHook?.invoke(idsToDestroy) } catch (_: Throwable) {}

        // Persist PENDING_DELETE (closed, not confirmed) BEFORE calling deleteProfile.
        val closedPersisted = ownershipStore.update { recs, _ ->
            val cur = recs[closing.profileName] ?: return@update
            recs[closing.profileName] = cur.copy(
                lifecycleState = OwnershipLifecycleState.CLOSED,
                cleanupState = OwnershipCleanupState.PENDING_DELETE,
                lastCleanupResult = "session_closed_views_destroyed_pending_profile_store_delete",
            )
        }

        val outcome: SessionCloseOutcome = if (!closedPersisted) {
            // Ledger persistence failed: never call deleteProfile or claim success.
            lastDiagnostic = "ledger_persist_failed_before_delete:${closing.profileName}"
            SessionCloseOutcome.ClosedSessionPendingRetry
        } else {
            attemptDeleteClosedProfile(closing.profileName)
        }

        synchronized(stateLock) {
            allSessions.remove(closing.sessionId)
            for (t in idsToDestroy) {
                if (sessionIdByTab[t] == closing.sessionId) sessionIdByTab.remove(t)
            }
        }
        scheduleRetryIfNeeded()
        notifyChanged()
        return outcome
    }

    private fun attemptDeleteClosedProfile(profileName: String): SessionCloseOutcome {
        if (!isFeatureSupportedNow()) {
            ownershipStore.update { recs, _ ->
                val cur = recs[profileName] ?: return@update
                recs[profileName] = cur.copy(cleanupState = OwnershipCleanupState.PENDING_COLD_START, lastCleanupResult = "multi_profile_unsupported_now")
            }
            synchronized(stateLock) { statusState = PrivateCleanupState.PendingRetry }
            return SessionCloseOutcome.ClosedSessionPendingRetry
        }
        val store = try {
            profileStoreProvider()
        } catch (t: Throwable) {
            recordDeleteFailure(profileName, "store_unavailable:${t.javaClass.simpleName}", countedAsException = false)
            return SessionCloseOutcome.ClosedSessionPendingRetry
        }

        return try {
            val accepted = deleteProfileFn(store, profileName)
            val postNames: Set<String>? = try {
                (allProfileNamesFn?.invoke(store) ?: store.getAllProfileNames()).toSet()
            } catch (_: Throwable) {
                null
            }
            when {
                accepted && (postNames == null || profileName !in postNames) -> {
                    val persisted = ownershipStore.update { recs, _ ->
                        val cur = recs[profileName] ?: return@update
                        recs[profileName] = cur.copy(
                            cleanupState = OwnershipCleanupState.DELETE_CONFIRMED,
                            lifecycleState = OwnershipLifecycleState.CLOSED,
                            cleanupAttemptCount = cur.cleanupAttemptCount + 1,
                            lastCleanupAttemptAtMs = nowMs(),
                            lastCleanupResult = "delete_profile_accepted",
                        )
                    }
                    synchronized(stateLock) {
                        consecutiveFailedAttempts.remove(profileName)
                        if (persisted) {
                            verifiedDeletedThisProcessNames.add(profileName)
                            statusState = PrivateCleanupState.CleanupAccepted
                            SessionCloseOutcome.ClosedSessionAndCleanupAccepted
                        } else {
                            statusState = PrivateCleanupState.PendingRetry
                            SessionCloseOutcome.ClosedSessionPendingRetry
                        }
                    }
                }
                !accepted && postNames != null && profileName !in postNames -> {
                    ownershipStore.update { recs, _ ->
                        val cur = recs[profileName] ?: return@update
                        recs[profileName] = cur.copy(
                            cleanupState = OwnershipCleanupState.DELETE_CONFIRMED,
                            lifecycleState = OwnershipLifecycleState.CLOSED,
                            cleanupAttemptCount = cur.cleanupAttemptCount + 1,
                            lastCleanupAttemptAtMs = nowMs(),
                            lastCleanupResult = "delete_profile_false_verified_absent",
                        )
                    }
                    synchronized(stateLock) {
                        verifiedDeletedThisProcessNames.add(profileName)
                        statusState = PrivateCleanupState.AlreadyAbsent
                    }
                    SessionCloseOutcome.ClosedSessionAlreadyAbsent
                }
                else -> {
                    // false with unknown presence, or true with name still listed -> unknown/failed, NEVER confirmed.
                    recordDeleteFailure(
                        profileName,
                        "unverified_delete_false_or_still_listed_post=$postNames",
                        countedAsException = false,
                    )
                    SessionCloseOutcome.ClosedSessionPendingRetry
                }
            }
        } catch (t: Throwable) {
            if (isProfileInUseError(t)) {
                loadedInThisProcessNames.add(profileName)
                ownershipStore.update { recs, _ ->
                    val cur = recs[profileName] ?: return@update
                    recs[profileName] = cur.copy(
                        cleanupState = OwnershipCleanupState.PENDING_COLD_START,
                        lifecycleState = OwnershipLifecycleState.CLOSED,
                        cleanupAttemptCount = cur.cleanupAttemptCount + 1,
                        lastCleanupAttemptAtMs = nowMs(),
                        loadedProcessInstanceId = ownershipStore.processInstanceId,
                        lastCleanupResult = "in_use_deferred_to_cold_start",
                    )
                }
                synchronized(stateLock) {
                    if (!privateSessionPaused) statusState = PrivateCleanupState.PendingColdStart
                }
                lastDiagnostic = "delete_profile_in_use_deferred_to_cold_start"
                SessionCloseOutcome.ClosedSessionPendingRetry
            } else {
                recordDeleteFailure(profileName, "exception:${t.javaClass.simpleName}", countedAsException = true, throwable = t)
                SessionCloseOutcome.ClosedSessionPendingRetry
            }
        }
    }

    fun closeAllPrivateSessions(
        closeTabsInCore: () -> Unit,
        destroyViewsHook: (Set<String>) -> Unit,
    ): SessionCloseOutcome {
        val toCloseIds: List<String>
        val allTabIds: Set<String>
        synchronized(stateLock) {
            val active = allSessions.values.filter { !it.closed }
            if (active.isEmpty()) {
                closeTabsInCore()
                return SessionCloseOutcome.NoPrivateTabsClosed
            }
            toCloseIds = active.map { it.sessionId }
            allTabIds = (active.flatMap { it.openTabIds } + sessionIdByTab.keys).toSet()
            for (s in active) {
                s.closed = true
                s.openTabIds.forEach { sessionIdByTab.remove(it) }
            }
            sessionIdByTab.clear()
            groupActiveSessionId.clear()
        }

        try { closeTabsInCore() } catch (_: Throwable) {}
        try { sessionDestroyHook?.invoke(allTabIds) } catch (_: Throwable) {}
        try { destroyViewsHook(allTabIds) } catch (_: Throwable) {}

        var anyPending = false
        var anyAccepted = false
        var allAbsent = true
        for (sid in toCloseIds) {
            val profile = synchronized(stateLock) { allSessions[sid]?.profileName } ?: continue
            ownershipStore.update { recs, _ ->
                val cur = recs[profile] ?: return@update
                recs[profile] = cur.copy(lifecycleState = OwnershipLifecycleState.CLOSED, cleanupState = OwnershipCleanupState.PENDING_DELETE)
            }
            when (attemptDeleteClosedProfile(profile)) {
                SessionCloseOutcome.ClosedSessionAndCleanupAccepted -> {
                    anyAccepted = true
                    allAbsent = false
                }
                SessionCloseOutcome.ClosedSessionAlreadyAbsent -> Unit
                else -> {
                    anyPending = true
                    allAbsent = false
                }
            }
        }
        synchronized(stateLock) {
            allSessions.entries.removeAll { it.key in toCloseIds }
        }
        scheduleRetryIfNeeded()
        val result = when {
            anyPending -> SessionCloseOutcome.ClosedSessionPendingRetry
            allAbsent -> SessionCloseOutcome.ClosedSessionAlreadyAbsent
            anyAccepted -> SessionCloseOutcome.ClosedSessionAndCleanupAccepted
            else -> SessionCloseOutcome.NoPrivateTabsClosed
        }
        notifyChanged()
        return result
    }

    fun retryPendingCleanupNow() {
        retryPendingCleanupInternal()
        notifyChanged()
    }

    fun resetPauseStateForTest() {
        synchronized(stateLock) {
            privateSessionPaused = false
            consecutiveFailedAttempts.clear()
            statusState = when {
                pendingNames.isEmpty() -> PrivateCleanupState.Idle
                pendingNames.any { it !in loadedInThisProcessNames } -> PrivateCleanupState.PendingRetry
                else -> PrivateCleanupState.PendingColdStart
            }
        }
        notifyChanged()
    }

    fun ownershipStoreForInspection(): ProfileOwnershipStore = ownershipStore

    fun loadedInThisProcessSnapshot(): Set<String> = synchronized(stateLock) { loadedInThisProcessNames.toSet() }

    companion object {
        private const val PAUSE_THRESHOLD_FAILURES = 3
        private val PRIVATE_PROFILE_REGEX = Regex(
            "^private_[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-4[0-9a-fA-F]{3}-[89abAB][0-9a-fA-F]{3}-[0-9a-fA-F]{12}$"
        )

        fun isPrivateProfileName(name: String): Boolean =
            name != "Default" && PRIVATE_PROFILE_REGEX.matches(name)

        fun createForApp(context: Context): ProfileController = ProfileController(
            context.applicationContext,
            { feature -> WebViewFeature.isFeatureSupported(feature) },
            { ProfileStore.getInstance() },
            { store, name -> store.deleteProfile(name) },
            null,
            System::currentTimeMillis,
            null,
            ProfileOwnershipStore.defaultForContext(context),
            {
                PrivateProfileJanitor.queryWebViewPackageInfoWithoutInit(context)
            },
            {
                PrivateProfileJanitor.defaultPaths(context)
            },
        ).apply { autoRetryEnabled = true }

        /** Isolated test factory: owns a unique temporary ownership directory by default to avoid cross-test pollution. */
        fun createForTest(
            context: Context,
            featureChecker: (String) -> Boolean,
            deleteProfileOverride: ((String) -> Boolean)? = null,
            profileStoreProviderOverride: (() -> ProfileStore)? = null,
            ownershipStore: ProfileOwnershipStore? = null,
            enablePhysicalReconcile: Boolean = false,
            physicalPathsOverride: PrivateProfileJanitor.Paths? = null,
            webViewVersionProviderOverride: (() -> Pair<String, String>)? = null,
        ): ProfileController {
            val store = ownershipStore ?: ProfileOwnershipStore(
                File(context.cacheDir, "pc_test_ledger_${UUID.randomUUID()}")
            )
            val provider = profileStoreProviderOverride ?: { ProfileStore.getInstance() }
            return ProfileController(
                context.applicationContext,
                featureChecker,
                provider,
                { s, name ->
                    if (deleteProfileOverride != null) deleteProfileOverride(name) else s.deleteProfile(name)
                },
                null,
                System::currentTimeMillis,
                null,
                store,
                webViewVersionProviderOverride ?: {
                    PrivateProfileJanitor.queryWebViewPackageInfoWithoutInit(context)
                },
                if (enablePhysicalReconcile) {
                    { physicalPathsOverride ?: PrivateProfileJanitor.defaultPaths(context) }
                } else null,
            )
        }
    }
}
