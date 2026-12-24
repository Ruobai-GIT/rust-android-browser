package dev.m0browser.browser

/**
 * Pure state machine for WebChromeClient.onShowFileChooser callbacks (design doc section 7, T06).
 * - Each takeover returns a fresh request_id bound to (tab_id, view_id, nav_seq, topOrigin).
 * - Starting a new request immediately completes the previous pending callback once with null.
 * - Navigating, switching tab, rotating/recreating view, or destroying view cancels pending callback.
 * - Delivering a result is accepted ONLY if request_id matches pending AND tab/view/nav_seq/origin still match;
 *   each callback is completed at most once; late or duplicate deliveries are ignored.
 */
class FileChooserRules {
    data class ContextBinding(
        val tabId: String,
        val viewId: Long,
        val navSeq: Long,
        val topOrigin: String,
    )

    data class PendingRequest(
        val requestId: Long,
        val binding: ContextBinding,
        val acceptTypes: List<String>,
        val allowMultiple: Boolean,
        val completed: Boolean = false,
    )

    private var nextRequestId: Long = 1L
    private var pending: PendingRequest? = null

    // Test/diagnostic counters
    val deliveredRequestIds: MutableSet<Long> = mutableSetOf()
    var nullDeliveries: Int = 0
        private set
    var resultDeliveries: Int = 0
        private set

    fun currentPending(): PendingRequest? = pending

    /**
     * Starts a new chooser request. Returns pair of (any previous callback cancelled? -> always completed with null,
     * new PendingRequest).
     */
    @Synchronized
    fun beginRequest(
        binding: ContextBinding,
        acceptTypes: List<String>,
        allowMultiple: Boolean,
        completePrevious: (Array<String>?) -> Unit,
    ): PendingRequest {
        cancelPendingInternal(completePrevious)
        val req = PendingRequest(
            requestId = nextRequestId++,
            binding = binding,
            acceptTypes = acceptTypes,
            allowMultiple = allowMultiple,
        )
        pending = req
        return req
    }

    @Synchronized
    fun cancelPending(complete: (Array<String>?) -> Unit): Boolean {
        return cancelPendingInternal(complete)
    }

    private fun cancelPendingInternal(complete: (Array<String>?) -> Unit): Boolean {
        val p = pending ?: return false
        pending = null
        if (!p.completed && deliveredRequestIds.add(p.requestId)) {
            complete(null)
            nullDeliveries += 1
        }
        return true
    }

    /**
     * Validates and completes a chooser result. Returns delivered URIs list, or null when:
     * - result is null/cancelled (completes callback with null once),
     * - request is stale (wrong id, tab, view, nav_seq, or origin changed; callback already null-completed or dropped).
     */
    @Synchronized
    fun deliverResult(
        requestId: Long,
        current: ContextBinding?,
        results: List<String>?,
        isReadableUri: (String) -> Boolean,
        complete: (Array<String>?) -> Unit,
    ): List<String>? {
        val p = pending
        if (p == null || p.requestId != requestId || p.completed) {
            // Late or duplicate result after cancellation/rotation/new request: MUST drop without touching callback.
            return null
        }

        pending = null
        if (p.completed || !deliveredRequestIds.add(p.requestId)) {
            return null
        }

        val currentMatches = current != null &&
            current.tabId == p.binding.tabId &&
            current.viewId == p.binding.viewId &&
            current.navSeq == p.binding.navSeq &&
            current.topOrigin == p.binding.topOrigin

        if (!currentMatches || results == null || results.isEmpty()) {
            complete(null)
            nullDeliveries += 1
            return null
        }

        val filtered = results.filter { isReadableUri(it) && isSafeNonPrivateUri(it) }
            .let { if (p.allowMultiple) it else it.take(1) }

        if (filtered.isEmpty()) {
            complete(null)
            nullDeliveries += 1
            return null
        }

        val arr = filtered.toTypedArray()
        complete(arr)
        resultDeliveries += 1
        return filtered
    }

    companion object {
        fun isSafeNonPrivateUri(uri: String): Boolean {
            val lower = uri.lowercase()
            if (!lower.startsWith("content://")) return false
            if (lower.any { it.code < 0x20 || it == '\n' || it == '\r' }) return false
            // Never hand out app-private file paths or internal database paths.
            if (lower.startsWith("file://")) return false
            return true
        }
    }
}
