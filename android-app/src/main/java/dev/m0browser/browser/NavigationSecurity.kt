package dev.m0browser.browser

/**
 * Pure-Kotlin association of classic WebView callbacks with navigation rounds (design doc section 4.2:
 * "回调到达时不能简单套用最新序号").
 *
 * Main-thread confined (one instance per ViewInstance). Never reads Android framework APIs so it is
 * directly testable without a device or mocks.
 */
class NavigationCallbackTracker {
    data class StartDecision(
        val dispatch: Boolean,
        val seq: Long,
        val isRedirect: Boolean,
        val needsImplicitBegin: Boolean = false,
    )

    var activeSeq: Long = 0L
        private set

    private val activeUrls = LinkedHashSet<String>()
    private val previousRoundUrls = LinkedHashSet<String>()
    private var pendingProgrammaticUrl: String? = null
    private var seenStartForActive = false
    private var lastStartedUrl: String? = null

    fun onBeginNavigation(url: String, seq: Long) {
        activeUrls.filter { it != url }.forEach { old -> rememberPrevious(old) }
        activeSeq = seq
        activeUrls.clear()
        activeUrls.add(url)
        pendingProgrammaticUrl = url
        seenStartForActive = false
        lastStartedUrl = null
    }

    fun onImplicitLoadStarting(url: String, seq: Long) {
        onBeginNavigation(url, seq)
    }

    /** Records a main-frame HTTP redirect observed by shouldOverrideUrlLoading for the current round. */
    fun onRedirectUrl(url: String): Long {
        activeUrls.add(url)
        if (pendingProgrammaticUrl != null) pendingProgrammaticUrl = null
        return activeSeq
    }

    fun onPageStarted(url: String, platformIsRedirect: Boolean): StartDecision {
        val isKnownRedirect = url in activeUrls && (seenStartForActive || platformIsRedirect || url != pendingProgrammaticUrl)
        if (isKnownRedirect) {
            lastStartedUrl = url
            seenStartForActive = true
            return StartDecision(dispatch = true, seq = activeSeq, isRedirect = true)
        }
        if (pendingProgrammaticUrl == url) {
            pendingProgrammaticUrl = null
            lastStartedUrl = url
            val first = !seenStartForActive
            seenStartForActive = true
            return StartDecision(dispatch = true, seq = activeSeq, isRedirect = if (first) platformIsRedirect else false)
        }
        if (url in previousRoundUrls) {
            // Late callback from an older navigation round: NEVER bind to activeSeq.
            return StartDecision(dispatch = false, seq = activeSeq, isRedirect = platformIsRedirect)
        }
        if (!seenStartForActive && activeSeq == 0L) {
            activeUrls.add(url)
            lastStartedUrl = url
            seenStartForActive = true
            return StartDecision(dispatch = true, seq = activeSeq, isRedirect = false)
        }
        if (!seenStartForActive && pendingProgrammaticUrl == null) {
            // Unowned first start (e.g. restored state or back/forward without host loadUrl call).
            return StartDecision(dispatch = false, seq = activeSeq, isRedirect = false, needsImplicitBegin = true)
        }
        // A second distinct onPageStarted inside the SAME navigation round that is NOT a late callback from
        // a previous round (previousRoundUrls handled above) is a server-side redirect hop that WebView
        // did not surface through shouldOverrideUrlLoading (common on API 29 WebView 74 for 301/302, and
        // for client-side Location.replace chains). Tag it isRedirect=true so Rust core chains it into
        // known_urls, updates confirmed_url on commit, and keeps restore_url=None per §4.3.
        lastStartedUrl = url
        pendingProgrammaticUrl = null
        activeUrls.add(url)
        return StartDecision(dispatch = true, seq = activeSeq, isRedirect = true)
    }

    /**
     * Returns the nav_seq to use for commit/finish/error of [url], or null to drop a stale callback.
     * A callback whose URL belongs to a previous round and is NOT the WebView's current URL is stale.
     */
    fun resolveForUrlEvent(url: String, viewCurrentUrl: String?): Long? {
        if (url in activeUrls) return activeSeq
        if (url in previousRoundUrls) {
            // Even if view.url momentarily still shows the previous URL during transition, never bind old URL to new round.
            return null
        }
        if (!seenStartForActive) {
            activeUrls.add(url)
            return activeSeq
        }
        if (viewCurrentUrl != null && viewCurrentUrl == url) {
            // Page actually committed on the WebView in the current round (e.g. client-side or redirect chain hop).
            activeUrls.add(url)
            return activeSeq
        }
        return null
    }

    fun isUrlInActiveRound(url: String?): Boolean = url != null && (url in activeUrls)

    fun currentActiveSeq(): Long = activeSeq

    fun resetForNewViewBinding() {
        activeSeq = 0L
        activeUrls.clear()
        previousRoundUrls.clear()
        pendingProgrammaticUrl = null
        seenStartForActive = false
        lastStartedUrl = null
    }

    private fun rememberPrevious(url: String) {
        previousRoundUrls.add(url)
        while (previousRoundUrls.size > 64) {
            val first = previousRoundUrls.iterator().next()
            previousRoundUrls.remove(first)
        }
    }
}

/**
 * Security presentation & external-protocol policy (pure functions for deterministic tests).
 */
object NavigationSecurityPolicy {
    fun schemeOf(url: String): String {
        val colon = url.indexOf(':')
        if (colon <= 0) return ""
        return url.substring(0, colon).lowercase()
    }

    fun isHttp(url: String?): Boolean = url != null && schemeOf(url) == "http"
    fun isHttps(url: String?): Boolean = url != null && schemeOf(url) == "https"
    fun isWebUrl(url: String?): Boolean = isHttp(url) || isHttps(url)

    fun hostOf(url: String): String {
        val afterScheme = url.substringAfter("://", "")
        return afterScheme.substringBefore('/').substringBefore('?').substringBefore('#')
    }

    /**
     * Status bar message derived from the ACTUAL navigated URL (never blindly carried over from prior navigation).
     */
    fun statusForNavigation(url: String, previousUrl: String?, downgradeFromHttps: Boolean = false): String {
        return when (schemeOf(url)) {
            "http" -> {
                if (downgradeFromHttps || isHttps(previousUrl)) {
                    "⚠ 安全降级警告：已从 HTTPS 跳转到 HTTP 明文连接（不安全）"
                } else {
                    "⚠ 当前页面使用 HTTP 明文连接（不安全）：${hostOf(url)}"
                }
            }
            "https" -> "HTTPS 加密连接：${hostOf(url)}"
            else -> "非网页协议已拦截"
        }
    }

    /**
     * Incoming ACTION_VIEW and browser history accept only web addresses. Outbound app offers
     * have a separate user-gesture and confirmation boundary in AppLinks.
     */
    fun isAllowedExternalViewUri(raw: String): Boolean {
        val s = raw.trim()
        if (s.any { it.isISOControl() || it.isWhitespace() }) return false
        return when (schemeOf(s)) {
            "http", "https" -> {
                val authority = s.substringAfter("://", "").substringBefore('/').substringBefore('?').substringBefore('#')
                authority.isNotEmpty() && !authority.contains('@')
            }
            else -> false
        }
    }

    fun securityBadgeForUrl(url: String?): String = when {
        isHttp(url) -> "HTTP 明文（不安全）"
        isHttps(url) -> "HTTPS"
        else -> ""
    }
}
