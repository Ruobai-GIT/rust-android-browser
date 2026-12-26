package dev.m0browser.browser.download

import android.net.Uri
import android.webkit.MimeTypeMap
import dev.m0browser.browser.NavigationSecurityPolicy
import java.net.URI
import java.util.Locale

const val DEFAULT_THREADS = 4
const val MAX_THREADS = 16

/** A WebView offer is deliberately inert. Only the confirmation button can enqueue one. */
class DownloadRequest private constructor(
    val url: String,
    val name: String,
    val mime: String,
    val sizeHint: Long,
    val session: String?,
    val userAgent: String?,
) {
    val source: String get() = URI(url).rawAuthority
    val insecure: Boolean get() = NavigationSecurityPolicy.isHttp(url)

    companion object {
        fun create(
            url: String, disposition: String? = null, type: String? = null, length: Long = -1,
            session: String? = null, userAgent: String? = null,
        ): DownloadRequest? {
            val uri = safeUri(url) ?: return null
            val name = fileName(disposition, uri)
            val mime = type?.substringBefore(';')?.trim()?.lowercase(Locale.ROOT)
                ?.takeIf { it.matches(Regex("[a-z0-9.+_-]+/[a-z0-9.+_-]+")) && it.length <= 128 }
                ?: MimeTypeMap.getSingleton().getMimeTypeFromExtension(name.substringAfterLast('.', "").lowercase(Locale.ROOT))
                ?: "application/octet-stream"
            return DownloadRequest(uri.toASCIIString().substringBefore('#'), name, mime, length.coerceAtLeast(-1),
                session, userAgent?.takeIf { it.length <= 512 && it.all { ch -> ch.code in 32..126 } })
        }

        private val encodedName = Regex("""(?i)(?:^|;)\s*filename\*\s*=\s*UTF-8'[^']*'([^;]+)""")
        private val plainName = Regex("""(?i)(?:^|;)\s*filename\s*=\s*(?:"([^"]+)"|([^;]+))""")
        private val unsafe = Regex("""[\p{Cc}\p{Cf}\\/:*?"<>|]""")

        private fun fileName(disposition: String?, uri: URI): String {
            val header = disposition.orEmpty().take(4096)
            val encoded = encodedName.find(header)?.groupValues?.get(1)?.trim()
            val plain = plainName.find(header)?.groupValues?.drop(1)?.firstOrNull { it.isNotBlank() }
            val offered = encoded?.let(Uri::decode) ?: plain ?: Uri.decode(uri.rawPath.orEmpty().substringAfterLast('/'))
            return cleanName(offered)
        }

        internal fun cleanName(name: String): String {
            val safe = name.substringAfterLast('/').substringAfterLast('\\').replace(unsafe, "_")
                .trim { it.isWhitespace() || it == '.' }.ifEmpty { "下载文件" }
            if (safe.toByteArray().size <= 200) return safe
            val extension = safe.substringAfterLast('.', "").takeIf { it.length in 1..16 }?.let { ".$it" }.orEmpty()
            return safe.take(48).trimEnd { it.isHighSurrogate() } + extension
        }

        internal fun restored(url: String, name: String, mime: String) =
            DownloadRequest(url, cleanName(name), mime, -1, null, null)
    }
}

internal fun safeUri(value: String): URI? {
    if (value.length > 16384 || !NavigationSecurityPolicy.isAllowedExternalViewUri(value)) return null
    return runCatching { URI(value) }.getOrNull()?.takeIf {
        !it.host.isNullOrEmpty() && it.rawUserInfo == null && (it.port == -1 || it.port in 1..65535)
    }
}

enum class DownloadState { Queued, Running, Pausing, Paused, Saving, Failed, Completed, Cancelling }

data class DownloadProgress(
    val bytes: Long = 0, val total: Long = -1, val lanes: Int = 0,
    val bytesPerSecond: Long = 0, val resumable: Boolean = false,
) {
    val fraction: Float? get() = if (total > 0) (bytes.toFloat() / total).coerceIn(0f, 1f) else null
}

/** The presentation state contains no request URL or headers. */
data class DownloadItem(
    val id: String, val name: String, val mime: String, val session: String?, val threads: Int,
    val state: DownloadState = DownloadState.Queued,
    val progress: DownloadProgress = DownloadProgress(),
    val uri: Uri? = null, val error: String? = null,
) {
    val active get() = state == DownloadState.Running || state == DownloadState.Saving ||
        state == DownloadState.Pausing || state == DownloadState.Cancelling
}
