package dev.m0browser.browser

import android.content.Context
import androidx.webkit.ProfileStore
import androidx.webkit.WebViewFeature
import java.io.File
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList

enum class PrivateCleanupState(val label: String) {
    Idle("未开启无痕"),
    Active("无痕会话进行中"),
    CleanupAccepted("无痕已关闭，站点数据清理已提交（异步落盘）"),
    AlreadyAbsent("无痕已关闭（该配置已不存在）"),
    PendingColdStart("无痕已关闭，配置数据将在下次冷启动清理"),
    PendingRetry("旧无痕配置待清理，将在下次冷启动重试"),
    PausedNeedsUpdate("无痕清理持续失败，已暂停新无痕会话，请更新系统 WebView"),
    UnsupportedMultiProfile("当前系统 WebView 不支持多 Profile，请更新系统 WebView 后使用无痕"),
}

data class PrivateSession(
    val sessionId: String,
    val profileName: String,
    val openTabIds: MutableSet<String> = mutableSetOf(),
    var closed: Boolean = false,
)

class PrivateSessionException(val code: String, message: String) : Exception(message)

/**
 * Owns private profile lifecycle (design doc section 5).
 * All public methods that touch ProfileStore are main-thread only.
 */
class ProfileController private constructor(
    private val appContext: Context,
    private val featureChecker: (String) -> Boolean,
    private val profileStoreProvider: () -> ProfileStore,
    private val deleteProfileFn: (ProfileStore, String) -> Boolean = { store, name -> store.deleteProfile(name) },
    private val allProfileNamesFn: ((ProfileStore) -> List<String>)? = null,
    private val nowMs: () -> Long = System::currentTimeMillis,
    private val sessionDestroyHook: ((Set<String>) -> Unit)? = null,
) {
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
    )

    val pendingNames: MutableSet<String> = linkedSetOf()
    private val neverReuseNames: MutableSet<String> = mutableSetOf()
    private val consecutiveFailedAttempts = linkedMapOf<String, Int>()
    // Names that Chromium reported as in-use in THIS process. Chromium's AwBrowserContextStore keeps
    // loaded AwBrowserContext instances alive for the entire process, so in-process retries of these
    // names always fail with IllegalStateException("Cannot delete in-use profile ...").
    private val deferredColdStartNames: MutableSet<String> = mutableSetOf()
    private val activePersistedNames: MutableSet<String> = mutableSetOf()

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

    /** Enabled only for the real app controller; disabled in deterministic test instances. */
    @Volatile
    var autoRetryEnabled: Boolean = false

    private val mainHandler by lazy { android.os.Handler(android.os.Looper.getMainLooper()) }
    private val retryRunnable = Runnable {
        if (!autoRetryEnabled || privateSessionPaused || !hasRetryablePendingNames()) return@Runnable
        if (LooperIsMain()) retryPendingCleanupSafely()
    }

    private fun LooperIsMain(): Boolean = android.os.Looper.myLooper() == android.os.Looper.getMainLooper()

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
        val delay = 3_000L
        mainHandler.postDelayed(retryRunnable, delay)
    }

    private val stateLock = Any()
    private var activeSession: PrivateSession? = null
    private val allSessions = linkedMapOf<String, PrivateSession>()
    private val sessionIdByTab = mutableMapOf<String, String>()

    private val listeners = CopyOnWriteArrayList<() -> Unit>()
    private val prefs by lazy {
        appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    }

    init {
        loadPersistedPendingNames()
    }

    fun addListener(listener: () -> Unit): () -> Unit {
        listeners.add(listener)
        return { listeners.remove(listener) }
    }

    private fun notifyChanged() {
        listeners.forEach { it() }
    }

    private fun pendingFile(): File = File(appContext.filesDir, PENDING_FILE_NAME)

    private fun loadPersistedPendingNames() {
        synchronized(stateLock) {
            try {
                val persisted = prefs.getStringSet(KEY_PENDING, emptySet()) ?: emptySet()
                val fromFile = if (pendingFile().exists()) {
                    pendingFile().readLines().map { it.trim() }.filter { isPrivateProfileName(it) }.toSet()
                } else {
                    emptySet()
                }
                val valid = (persisted + fromFile).filter { isPrivateProfileName(it) }
                pendingNames.addAll(valid)
                neverReuseNames.addAll(valid)
                if (pendingNames.isNotEmpty()) {
                    statusState = PrivateCleanupState.PendingRetry
                }
                val activePersisted = prefs.getStringSet(KEY_ACTIVE_PROFILES, emptySet()) ?: emptySet()
                activePersistedNames.clear()
                activePersistedNames.addAll(activePersisted.filter { isPrivateProfileName(it) })
                if (activeFile().exists()) {
                    activePersistedNames.addAll(
                        activeFile().readLines().map { it.trim() }.filter { isPrivateProfileName(it) }
                    )
                }
                if (activePersistedNames.isNotEmpty()) {
                    // Profiles that were still active when the previous process died are orphans now;
                    // include them in pendingNames (neverReuseNames already protects them).
                    pendingNames.addAll(activePersistedNames)
                    neverReuseNames.addAll(activePersistedNames)
                    activePersistedNames.clear()
                    persistPendingNames(sync = true)
                    persistActiveProfileNames(sync = true)
                    statusState = PrivateCleanupState.PendingRetry
                }
            } catch (t: Throwable) {
                lastDiagnostic = "load_pending_failed:${t.javaClass.simpleName}"
            }
        }
    }

    private fun persistPendingNames(sync: Boolean = true) {
        // Only profile names (UUID strings) are persisted for retry; never URLs or page titles.
        val editor = prefs.edit().putStringSet(KEY_PENDING, HashSet(pendingNames))
        if (sync) editor.commit() else editor.apply()
        try {
            writeSyncedText(pendingFile(), if (pendingNames.isEmpty()) "" else pendingNames.joinToString("\n") + "\n")
        } catch (t: Throwable) {
            lastDiagnostic = "persist_pending_file_failed:${t.javaClass.simpleName}"
        }
    }

    private fun persistActiveProfileNames(sync: Boolean = true) {
        val editor = prefs.edit().putStringSet(KEY_ACTIVE_PROFILES, HashSet(activePersistedNames))
        if (sync) editor.commit() else editor.apply()
        try {
            writeSyncedText(
                activeFile(),
                if (activePersistedNames.isEmpty()) "" else activePersistedNames.joinToString("\n") + "\n",
            )
        } catch (t: Throwable) {
            lastDiagnostic = "persist_active_file_failed:${t.javaClass.simpleName}"
        }
    }

    private fun writeSyncedText(file: File, text: String) {
        java.io.FileOutputStream(file, false).use { fos ->
            fos.write(text.toByteArray(Charsets.UTF_8))
            fos.fd.sync()
        }
    }

    private fun activeFile(): File = File(appContext.filesDir, ACTIVE_FILE_NAME)

    private fun hasRetryablePendingNames(): Boolean = synchronized(stateLock) {
        pendingNames.any { it !in deferredColdStartNames }
    }

    private fun isProfileInUseError(t: Throwable): Boolean {
        // Exact Chromium message: "Cannot delete in-use profile <name>".
        // Other IllegalStateException failures (OEM/store faults or simulated store failures)
        // follow the failure-count / pause path below.
        return t is IllegalStateException &&
            (t.message?.contains("Cannot delete in-use profile", ignoreCase = true) == true)
    }

    fun isFeatureSupportedNow(): Boolean = featureChecker(WebViewFeature.MULTI_PROFILE)

    fun activePrivateSession(): PrivateSession? = synchronized(stateLock) {
        activeSession?.takeIf { !it.closed }
    }

    fun allActivePrivateSessionsSnapshot(): List<PrivateSession> = synchronized(stateLock) {
        allSessions.values.filter { !it.closed }.map { s ->
            s.copy(openTabIds = s.openTabIds.toMutableSet())
        }
    }

    fun allPrivateProfileNamesSnapshot(): List<String> = synchronized(stateLock) {
        allSessions.values.map { it.profileName }
    }

    fun openTabIdsForSession(sessionId: String): Set<String> = synchronized(stateLock) {
        allSessions[sessionId]?.openTabIds?.toSet() ?: emptySet()
    }

    fun sessionIdForTab(tabId: String): String? = synchronized(stateLock) {
        sessionIdByTab[tabId]
    }

    fun profileNameForTab(tabId: String): String? = synchronized(stateLock) {
        val sid = sessionIdByTab[tabId] ?: return@synchronized null
        allSessions[sid]?.takeIf { !it.closed }?.profileName
    }

    fun privateTabIdsSnapshot(): List<String> = synchronized(stateLock) {
        sessionIdByTab.keys.toList()
    }

    /**
     * Startup / pre-creation orphan cleanup. Must run on main thread.
     * Never calls getProfile/getOrCreateProfile (which would load Profile into memory and block deleteProfile).
     */
    fun cleanupOrphanedProfilesOnStartup(): OrphanCleanupReport {
        val supported = isFeatureSupportedNow()
        multiProfileSupported = supported
        if (!supported) {
            statusState = PrivateCleanupState.UnsupportedMultiProfile
            lastDiagnostic = "multi_profile_unsupported_provider"
            notifyChanged()
            return OrphanCleanupReport(false, emptyList(), emptyList(), emptyList(), emptyList(), pendingNames.toList())
        }

        val store = try {
            profileStoreProvider()
        } catch (t: Throwable) {
            lastDiagnostic = "profile_store_unavailable:${t.javaClass.simpleName}"
            statusState = PrivateCleanupState.PendingRetry
            notifyChanged()
            return OrphanCleanupReport(true, emptyList(), emptyList(), emptyList(), listOf("profile_store"), pendingNames.toList())
        }

        val activeNames: Set<String> = synchronized(stateLock) {
            allSessions.values.filter { !it.closed }.map { it.profileName }.toSet()
        }

        val enumerated: List<String> = try {
            allProfileNamesFn?.invoke(store) ?: store.getAllProfileNames()
        } catch (t: Throwable) {
            lastDiagnostic = "enumerate_profiles_failed:${t.javaClass.simpleName}"
            statusState = PrivateCleanupState.PendingRetry
            notifyChanged()
            return OrphanCleanupReport(true, emptyList(), emptyList(), emptyList(), listOf("enumerate"), pendingNames.toList())
        }

        val strictOrphans = enumerated.filter { isPrivateProfileName(it) && it !in activeNames }
        synchronized(stateLock) {
            pendingNames.addAll(strictOrphans)
            neverReuseNames.addAll(strictOrphans)
            persistPendingNames()
        }

        val report = retryPendingCleanupInternal()
        scheduleRetryIfNeeded()
        notifyChanged()
        return report
    }

    private fun retryPendingCleanupInternal(): OrphanCleanupReport {
        val supported = isFeatureSupportedNow()
        multiProfileSupported = supported
        if (!supported) {
            return OrphanCleanupReport(false, pendingNames.toList(), emptyList(), emptyList(), pendingNames.toList(), pendingNames.toList())
        }
        val store = try {
            profileStoreProvider()
        } catch (t: Throwable) {
            statusState = PrivateCleanupState.PendingRetry
            return OrphanCleanupReport(true, pendingNames.toList(), emptyList(), emptyList(), pendingNames.toList(), pendingNames.toList())
        }

        val targets: List<String>
        val activeNames: Set<String>
        synchronized(stateLock) {
            activeNames = allSessions.values.filter { !it.closed }.map { it.profileName }.toSet()
            targets = pendingNames.filter { it !in activeNames }.toList()
        }

        val found = mutableListOf<String>()
        val accepted = mutableListOf<String>()
        val absent = mutableListOf<String>()
        val failed = mutableListOf<String>()
        val deferred = mutableListOf<String>()

        // Pre-read names from getAllProfileNames() ONLY. Never getProfile(name).
        val existingNames: Set<String>? = try {
            (allProfileNamesFn?.invoke(store) ?: store.getAllProfileNames()).toSet()
        } catch (t: Throwable) {
            null
        }

        for (name in targets) {
            if (name in deferredColdStartNames) {
                // Known loaded in this process: skip in-process retry, wait for cold start.
                deferred.add(name)
                continue
            }
            if (!isPrivateProfileName(name)) {
                synchronized(stateLock) {
                    pendingNames.remove(name)
                    activePersistedNames.remove(name)
                    persistPendingNames()
                    persistActiveProfileNames()
                }
                continue
            }
            // `false` from deleteProfile also means name absent; treat as clean completion.
            if (existingNames != null && name !in existingNames) {
                synchronized(stateLock) {
                    pendingNames.remove(name)
                    neverReuseNames.add(name)
                    deferredColdStartNames.remove(name)
                    activePersistedNames.remove(name)
                    consecutiveFailedAttempts.remove(name)
                    persistPendingNames()
                    persistActiveProfileNames()
                }
                absent.add(name)
                continue
            }
            found.add(name)
            try {
                val ok = deleteProfileFn(store, name)
                if (ok) {
                    synchronized(stateLock) {
                        pendingNames.remove(name)
                        neverReuseNames.add(name)
                        deferredColdStartNames.remove(name)
                        activePersistedNames.remove(name)
                        consecutiveFailedAttempts.remove(name)
                        persistPendingNames()
                        persistActiveProfileNames()
                    }
                    accepted.add(name)
                } else {
                    // ProfileStore docs: false means profile does not exist -> already absent, safe to end.
                    synchronized(stateLock) {
                        pendingNames.remove(name)
                        neverReuseNames.add(name)
                        deferredColdStartNames.remove(name)
                        activePersistedNames.remove(name)
                        consecutiveFailedAttempts.remove(name)
                        persistPendingNames()
                        persistActiveProfileNames()
                    }
                    absent.add(name)
                }
            } catch (t: Throwable) {
                if (isProfileInUseError(t)) {
                    deferred.add(name)
                    synchronized(stateLock) {
                        pendingNames.add(name)
                        deferredColdStartNames.add(name)
                        neverReuseNames.add(name)
                        consecutiveFailedAttempts.remove(name)
                        if (!privateSessionPaused) statusState = PrivateCleanupState.PendingColdStart
                        persistPendingNames()
                    }
                    continue
                }
                failed.add(name)
                synchronized(stateLock) {
                    pendingNames.add(name)
                    neverReuseNames.add(name)
                    consecutiveFailedAttempts[name] = (consecutiveFailedAttempts[name] ?: 0) + 1
                    if (t is IllegalStateException && (consecutiveFailedAttempts[name] ?: 0) >= PAUSE_THRESHOLD_FAILURES) {
                        privateSessionPaused = true
                        statusState = PrivateCleanupState.PausedNeedsUpdate
                    } else {
                        statusState = PrivateCleanupState.PendingRetry
                    }
                    persistPendingNames()
                }
                lastDiagnostic = "delete_profile_error:${t.javaClass.simpleName}"
            }
        }

        synchronized(stateLock) {
            if (!privateSessionPaused) {
                when {
                    activeSessionsExistLocked() -> Unit // keep Active
                    pendingNames.any { it !in deferredColdStartNames } -> statusState = PrivateCleanupState.PendingRetry
                    pendingNames.isNotEmpty() -> statusState = PrivateCleanupState.PendingColdStart
                    else -> statusState = if (failed.isEmpty()) PrivateCleanupState.Idle else PrivateCleanupState.PendingRetry
                }
            }
        }
        lastDiagnostic = "orphan_cleanup found=${found.size} accepted=${accepted.size} absent=${absent.size} deferred=${deferred.size} failed=${failed.size} pending=${pendingNames.size}"
        return OrphanCleanupReport(supported, found, accepted, absent, failed, pendingNames.toList())
    }

    private fun activeSessionsExistLocked(): Boolean = allSessions.values.any { !it.closed }

    /**
     * Reserves a new private session in memory. Does NOT create WebView yet; BrowserHost must bind
     * Profile via WebViewCompat.setProfile before any other configuration.
     */
    @Throws(PrivateSessionException::class)
    fun acquireOrCreateSessionForTab(tabId: String): PrivateSession {
        // Ensure any pending retry is attempted BEFORE a new session is opened (main thread).
        // Profiles already known to be loaded in this process are deferred to cold start and do
        // not block or stall new private sessions.
        if (hasRetryablePendingNames()) {
            cleanupOrphanedProfilesOnStartup()
        }

        synchronized(stateLock) {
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

            val existing = activeSession
            if (existing != null && !existing.closed && !pendingNames.contains(existing.profileName)) {
                existing.openTabIds.add(tabId)
                sessionIdByTab[tabId] = existing.sessionId
                activePersistedNames.add(existing.profileName)
                persistActiveProfileNames()
                statusState = PrivateCleanupState.Active
                notifyChanged()
                return existing.copy(openTabIds = existing.openTabIds.toMutableSet())
            }

            var profileName: String
            do {
                profileName = "private_${UUID.randomUUID()}"
            } while (profileName in neverReuseNames || profileName in pendingNames)

            val session = PrivateSession(
                sessionId = UUID.randomUUID().toString(),
                profileName = profileName,
                openTabIds = mutableSetOf(tabId),
            )
            allSessions[session.sessionId] = session
            activeSession = session
            sessionIdByTab[tabId] = session.sessionId
            neverReuseNames.add(profileName)
            activePersistedNames.add(profileName)
            // Sync persist BEFORE WebView creation so a SIGKILL immediately after allocation
            // leaves a durable record on disk.
            persistActiveProfileNames(sync = true)
            statusState = PrivateCleanupState.Active
            notifyChanged()
            return session.copy(openTabIds = session.openTabIds.toMutableSet())
        }
    }

    /** Called if Profile binding failed on WebView creation so the tab/session bookkeeping is rolled back. */
    fun rollbackTabRegistration(tabId: String) {
        onTabClosed(tabId, destroyViewsHook = null)
    }

    /**
     * Called by BrowserHost after a private tab is closed and its WebView(s) are detached & destroyed.
     * If it was the last tab of the session, closes the session and calls ProfileStore.deleteProfile.
     */
    fun onTabClosed(
        tabId: String,
        destroyViewsHook: ((Set<String>) -> Unit)?,
        destroyExtraHook: ((Set<String>) -> Unit)? = null,
    ): SessionCloseOutcome {
        val sessionToClose: PrivateSession?
        synchronized(stateLock) {
            val sid = sessionIdByTab.remove(tabId) ?: return SessionCloseOutcome.NoPrivateTabsClosed
            val session = allSessions[sid] ?: return SessionCloseOutcome.NoPrivateTabsClosed
            session.openTabIds.remove(tabId)
            sessionToClose = if (session.openTabIds.isEmpty() && !session.closed) {
                session.closed = true
                if (activeSession?.sessionId == sid) {
                    activeSession = null
                }
                session
            } else {
                null
            }
            if (sessionToClose == null) {
                notifyChanged()
                return SessionCloseOutcome.NoPrivateTabsClosed
            }
        }

        val closing = sessionToClose ?: return SessionCloseOutcome.NoPrivateTabsClosed
        val idsToDestroy = closing.openTabIds.toMutableSet().apply { add(tabId) }

        // Mark invalid FIRST, cancel async work/permissions, then destroy WebViews.
        sessionDestroyHook?.invoke(idsToDestroy)
        destroyViewsHook?.invoke(idsToDestroy)
        destroyExtraHook?.invoke(idsToDestroy)

        val outcome = deleteClosedSessionProfile(closing.profileName)
        synchronized(stateLock) {
            allSessions.remove(closing.sessionId)
            persistPendingNames()
        }
        scheduleRetryIfNeeded()
        notifyChanged()
        return outcome
    }

    /** "Close all private tabs" button: invalidates all sessions, destroys views, deletes all private profiles. */
    fun closeAllPrivateSessions(
        closeTabsInCore: () -> Unit,
        destroyViewsHook: (Set<String>) -> Unit,
    ): SessionCloseOutcome {
        val sessionsToClose: List<PrivateSession>
        val allTabIds: Set<String>
        synchronized(stateLock) {
            val active = allSessions.values.filter { !it.closed }
            if (active.isEmpty()) {
                closeTabsInCore()
                return SessionCloseOutcome.NoPrivateTabsClosed
            }
            sessionsToClose = active.map { s ->
                s.closed = true
                s.copy(openTabIds = s.openTabIds.toMutableSet())
            }
            allTabIds = (active.flatMap { it.openTabIds } + sessionIdByTab.keys).toSet()
            allSessions.values.forEach { it.closed = true }
            activeSession = null
            sessionIdByTab.clear()
        }

        // 1. Invalidate session state, cancel callbacks/permissions, close tabs in Rust core.
        closeTabsInCore()

        // 2. Destroy and detach all associated WebViews.
        sessionDestroyHook?.invoke(allTabIds)
        destroyViewsHook(allTabIds)

        // 3. Delete profiles by name without touching Default CookieManager.
        var anyPending = false
        var allAbsent = true
        for (s in sessionsToClose) {
            when (deleteClosedSessionProfile(s.profileName)) {
                SessionCloseOutcome.ClosedSessionAndCleanupAccepted -> allAbsent = false
                SessionCloseOutcome.ClosedSessionAlreadyAbsent -> Unit
                else -> {
                    anyPending = true
                    allAbsent = false
                }
            }
        }
        synchronized(stateLock) {
            val it = allSessions.iterator()
            while (it.hasNext()) {
                if (it.next().value.closed) it.remove()
            }
            persistPendingNames()
        }
        scheduleRetryIfNeeded()
        val result = when {
            anyPending -> SessionCloseOutcome.ClosedSessionPendingRetry
            allAbsent -> SessionCloseOutcome.ClosedSessionAlreadyAbsent
            else -> SessionCloseOutcome.ClosedSessionAndCleanupAccepted
        }
        notifyChanged()
        return result
    }

    private fun deleteClosedSessionProfile(profileName: String): SessionCloseOutcome {
        if (!isFeatureSupportedNow()) {
            synchronized(stateLock) {
                pendingNames.add(profileName)
                neverReuseNames.add(profileName)
                statusState = PrivateCleanupState.PendingRetry
                persistPendingNames()
            }
            return SessionCloseOutcome.ClosedSessionPendingRetry
        }
        val store = try {
            profileStoreProvider()
        } catch (t: Throwable) {
            synchronized(stateLock) {
                pendingNames.add(profileName)
                neverReuseNames.add(profileName)
                activePersistedNames.remove(profileName)
                statusState = PrivateCleanupState.PendingRetry
                persistPendingNames()
                persistActiveProfileNames()
            }
            return SessionCloseOutcome.ClosedSessionPendingRetry
        }

        return try {
            val accepted = deleteProfileFn(store, profileName)
            synchronized(stateLock) {
                neverReuseNames.add(profileName)
                consecutiveFailedAttempts.remove(profileName)
                if (accepted) {
                    pendingNames.remove(profileName)
                    deferredColdStartNames.remove(profileName)
                    activePersistedNames.remove(profileName)
                    statusState = PrivateCleanupState.CleanupAccepted
                    persistPendingNames()
                    persistActiveProfileNames()
                    SessionCloseOutcome.ClosedSessionAndCleanupAccepted
                } else {
                    // false == name does not exist -> already gone; not displayed as "wiped from disk".
                    pendingNames.remove(profileName)
                    deferredColdStartNames.remove(profileName)
                    activePersistedNames.remove(profileName)
                    statusState = PrivateCleanupState.AlreadyAbsent
                    persistPendingNames()
                    persistActiveProfileNames()
                    SessionCloseOutcome.ClosedSessionAlreadyAbsent
                }
            }
        } catch (t: Throwable) {
            if (isProfileInUseError(t)) {
                // Chromium holds the loaded AwBrowserContext instance until process exit; defer
                // physical cleanup to next cold start. This is expected lifecycle behavior, NOT
                // a cleanup failure, so it never counts toward privateSessionPaused.
                synchronized(stateLock) {
                    pendingNames.add(profileName)
                    deferredColdStartNames.add(profileName)
                    neverReuseNames.add(profileName)
                    activePersistedNames.remove(profileName)
                    consecutiveFailedAttempts.remove(profileName)
                    if (!privateSessionPaused) statusState = PrivateCleanupState.PendingColdStart
                    persistPendingNames(sync = true)
                    persistActiveProfileNames()
                }
                lastDiagnostic = "delete_profile_in_use_deferred_to_cold_start"
                return SessionCloseOutcome.ClosedSessionPendingRetry
            }
            synchronized(stateLock) {
                pendingNames.add(profileName)
                neverReuseNames.add(profileName)
                activePersistedNames.remove(profileName)
                consecutiveFailedAttempts[profileName] = (consecutiveFailedAttempts[profileName] ?: 0) + 1
                if (t is IllegalStateException && (consecutiveFailedAttempts[profileName] ?: 0) >= PAUSE_THRESHOLD_FAILURES) {
                    privateSessionPaused = true
                    statusState = PrivateCleanupState.PausedNeedsUpdate
                } else {
                    statusState = PrivateCleanupState.PendingRetry
                }
                persistPendingNames()
                persistActiveProfileNames()
            }
            lastDiagnostic = "delete_profile_exception:${t.javaClass.simpleName}"
            SessionCloseOutcome.ClosedSessionPendingRetry
        }
    }

    /** Test-only hook to simulate sustained cleanup failure recovery. */
    fun resetPauseStateForTest() {
        synchronized(stateLock) {
            privateSessionPaused = false
            consecutiveFailedAttempts.clear()
            statusState = when {
                pendingNames.isEmpty() -> PrivateCleanupState.Idle
                pendingNames.any { it !in deferredColdStartNames } -> PrivateCleanupState.PendingRetry
                else -> PrivateCleanupState.PendingColdStart
            }
        }
        notifyChanged()
    }

    companion object {
        private const val PREFS_NAME = "private_profile_cleanup_v1"
        private const val KEY_PENDING = "pending_profile_names"
        private const val KEY_ACTIVE_PROFILES = "active_private_profile_names"
        private const val PENDING_FILE_NAME = "pending_profile_cleanup.txt"
        private const val ACTIVE_FILE_NAME = "active_private_profiles.txt"
        private const val PAUSE_THRESHOLD_FAILURES = 3

        private val PRIVATE_PROFILE_REGEX = Regex(
            "^private_[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-4[0-9a-fA-F]{3}-[89abAB][0-9a-fA-F]{3}-[0-9a-fA-F]{12}$"
        )

        fun isPrivateProfileName(name: String): Boolean =
            name != "Default" && PRIVATE_PROFILE_REGEX.matches(name)

        fun createForApp(context: Context): ProfileController = ProfileController(
            appContext = context.applicationContext,
            featureChecker = { feature -> WebViewFeature.isFeatureSupported(feature) },
            profileStoreProvider = { ProfileStore.getInstance() },
        ).apply { autoRetryEnabled = true }

        /** Injectable factory for T04 simulations (missing MULTI_PROFILE, deleteProfile throwing, etc.). */
        fun createForTest(
            context: Context,
            featureChecker: (String) -> Boolean,
            deleteProfileOverride: ((String) -> Boolean)? = null,
            profileStoreProviderOverride: (() -> ProfileStore)? = null,
        ): ProfileController {
            val provider = profileStoreProviderOverride ?: { ProfileStore.getInstance() }
            return ProfileController(
                appContext = context.applicationContext,
                featureChecker = featureChecker,
                profileStoreProvider = provider,
                deleteProfileFn = { store, name ->
                    if (deleteProfileOverride != null) deleteProfileOverride(name) else store.deleteProfile(name)
                },
            )
        }
    }
}
