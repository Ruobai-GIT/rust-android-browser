package dev.m0browser.browser.download

import android.os.SystemClock
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URI
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.CoroutineContext

internal class DownloadProblem(val reason: String) : IOException(reason)
private class RangeChanged : IOException()
private const val MIN_SEGMENT = 256L * 1024
private val contentRange = Regex("""bytes (\d+)-(\d+)/(\d+)""", RegexOption.IGNORE_CASE)

/** A fresh transfer is used for each attempt. IO stays off the main thread. */
internal class RangeTransfer(
    private val request: DownloadRequest,
    private val threads: Int,
    private val files: DownloadFiles,
    private val checkpoint: (DownloadProgress) -> Unit,
    private val progress: (DownloadProgress) -> Unit,
) {
    private val connections = ConcurrentHashMap.newKeySet<HttpURLConnection>()
    @Volatile private var stopped = false

    fun stop() { stopped = true }
    fun disconnect() { connections.forEach { runCatching { it.disconnect() } } }
    fun checkRunning() { if (stopped) throw IOException("stopped") }

    // Blocking calls must be bounded even when an origin never sends response headers.
    private inline fun <T> exchange(
        target: URI, range: String?, version: String? = null, response: (HttpURLConnection, URI) -> T,
    ): T {
        var uri = target
        repeat(6) {
            checkRunning()
            val http = uri.toURL().openConnection() as HttpURLConnection
            connections.add(http)
            try {
                checkRunning()
                http.instanceFollowRedirects = false
                http.useCaches = false
                http.connectTimeout = 15_000
                http.readTimeout = 20_000
                http.setRequestProperty("Accept-Encoding", "identity")
                request.userAgent?.let { http.setRequestProperty("User-Agent", it) }
                if (range != null) http.setRequestProperty("Range", range)
                if (version != null) http.setRequestProperty("If-Range", version)
                val status = http.responseCode
                if (status in listOf(301, 302, 303, 307, 308)) {
                    // Re-negotiate a changed range endpoint from byte zero, never stitch across redirects.
                    if (version != null) throw RangeChanged()
                    val location = http.getHeaderField("Location") ?: throw DownloadProblem("下载地址跳转无效")
                    val next = runCatching { safeUri(uri.resolve(location).toASCIIString().substringBefore('#')) }.getOrNull()
                        ?: throw DownloadProblem("下载地址跳转无效")
                    if (uri.scheme.equals("https", true) && !next.scheme.equals("https", true)) {
                        throw DownloadProblem("已阻止跳转到不安全的 HTTP 连接")
                    }
                    uri = next
                } else {
                    return response(http, uri)
                }
            } finally {
                connections.remove(http)
                http.disconnect()
            }
        }
        throw DownloadProblem("下载地址跳转次数过多")
    }

    private fun HttpURLConnection.version(): String? {
        val tag = getHeaderField("ETag")?.trim()
        if (tag != null) return tag.takeIf { it.length in 2..512 && it.startsWith('"') && it.endsWith('"') &&
            it.substring(1, it.lastIndex).all { ch -> ch.code in 33..126 && ch != '"' } }
        // A recent Last-Modified value is ambiguous at one-second resolution (RFC 9110 §8.8.2.2).
        return getHeaderField("Last-Modified")?.takeIf { lastModified > 0 && date - lastModified >= 60_000L }
    }

    private fun HttpURLConnection.identity() = contentEncoding.isNullOrBlank() || contentEncoding.equals("identity", true)
    private fun HttpURLConnection.rangeSize(first: Long, last: Long): Long? {
        val match = contentRange.matchEntire(getHeaderField("Content-Range")?.trim().orEmpty()) ?: return null
        val (start, end, size) = match.destructured
        if (start.toLongOrNull() != first || end.toLongOrNull() != last || !identity()) return null
        if (contentLengthLong >= 0 && contentLengthLong != last - first + 1) return null
        return size.toLongOrNull()?.takeIf { it > last }
    }

    private fun HttpURLConnection.requireFile() {
        val type = contentType.orEmpty().substringBefore(';').trim().lowercase()
        if (type == "text/html" && request.mime != type && !getHeaderField("Content-Disposition")
                .orEmpty().startsWith("attachment", ignoreCase = true)) {
            throw DownloadProblem("服务器返回网页，请在原网页重新获取下载链接")
        }
    }

    private class Plan(val uri: URI, val size: Long, val version: String, val lanes: Int) {
        val width = size / lanes
        fun length(index: Int) = if (index == lanes - 1) size - index * width else width
    }

    suspend fun fetch(): DownloadProgress {
        val start = safeUri(request.url) ?: throw DownloadProblem("无效的下载地址")
        val context = currentCoroutineContext()
        val plan = exchange(start, "bytes=0-0") { http, uri ->
            when (http.responseCode) {
                200 -> return single(http, context) // Use this body directly on servers ignoring Range.
                206 -> {
                    val total = http.rangeSize(0, 0) ?: return@exchange null
                    val validator = http.version() ?: return@exchange null
                    http.requireFile()
                    if (!http.inputStream.use { it.read() != -1 && it.read() == -1 }) return@exchange null
                    val lanes = (total / MIN_SEGMENT).coerceIn(1, threads.toLong()).toInt()
                    Plan(uri, total, validator, lanes)
                }
                400, 405, 416, 501 -> null
                else -> throw DownloadProblem("服务器返回 HTTP ${http.responseCode}")
            }
        }
        if (plan != null) {
            try {
                return segmented(plan)
            } catch (_: RangeChanged) {
                // coroutineScope has joined every writer. No partial data can survive into the fallback.
                checkRunning()
                files.clear()
                progress(DownloadProgress())
            }
        }
        return exchange(start, null) { http, _ -> single(http, context) }
    }

    private suspend fun segmented(plan: Plan): DownloadProgress = coroutineScope {
        val key = "${plan.uri}\n${plan.version}\n${plan.size}\n${plan.lanes}"
        files.prepare(key, plan.lanes, plan::length)
        val rate = Meter(DownloadProgress(files.partialBytes(), plan.size, plan.lanes, resumable = true))
        for (i in 0 until plan.lanes) {
            val saved = files.length(i)
            if (saved == plan.length(i)) continue
            launch(Dispatchers.IO) {
                val first = i * plan.width + saved
                val last = i * plan.width + plan.length(i) - 1
                exchange(plan.uri, "bytes=$first-$last", plan.version) { http, _ ->
                    if (http.responseCode !in listOf(200, 206, 412, 416)) {
                        throw DownloadProblem("服务器返回 HTTP ${http.responseCode}")
                    }
                    if (http.responseCode != 206 || http.rangeSize(first, last) != plan.size || http.version() != plan.version) {
                        throw RangeChanged()
                    }
                    http.requireFile()
                    http.inputStream.use { copy(it, i, last - first + 1, rate, coroutineContext) }
                }
            }
        }
        rate
    }.finish()

    private fun single(http: HttpURLConnection, context: CoroutineContext): DownloadProgress {
        if (http.responseCode != 200) throw DownloadProblem("服务器返回 HTTP ${http.responseCode}")
        if (!http.identity() || http.getHeaderField("Content-Range") != null) throw DownloadProblem("服务器返回了不完整或编码异常的文件")
        http.requireFile()
        files.prepare(null, 1) { 0 }
        val rate = Meter(DownloadProgress(total = http.contentLengthLong, lanes = 1))
        http.inputStream.use { copy(it, 0, http.contentLengthLong, rate, context) }
        return rate.finish()
    }

    private fun copy(input: InputStream, index: Int, expected: Long, meter: Meter, context: CoroutineContext) {
        val buffer = ByteArray(64 * 1024)
        var read = 0L
        files.append(index) { output ->
            while (true) {
                checkRunning()
                context.ensureActive()
                val count = input.read(buffer)
                if (count < 0) break
                if (expected >= 0 && count > expected - read) throw RangeChanged()
                output.write(buffer, 0, count)
                read += count
                meter.add(count)
            }
            if (expected >= 0 && read != expected) throw EOFException()
        }
    }

    private inner class Meter(private val initial: DownloadProgress) {
        private var bytes = initial.bytes
        private var previous = bytes
        private var tick = SystemClock.elapsedRealtime()
        private var speed = 0L
        init {
            // Persist the negotiated size and lane count before the first writer can start.
            // On process death the actual offsets still come from the part files.
            checkpoint(initial)
            progress(initial)
        }

        @Synchronized fun add(count: Int) {
            bytes += count
            val now = SystemClock.elapsedRealtime()
            if (now - tick < 350) return
            val sample = (bytes - previous) * 1000 / (now - tick)
            speed = if (speed == 0L) sample else (speed * 2 + sample) / 3
            previous = bytes
            tick = now
            progress(initial.copy(bytes = bytes, bytesPerSecond = speed))
        }

        fun finish(): DownloadProgress {
            checkRunning()
            if (initial.total >= 0 && initial.total != bytes) throw EOFException()
            return initial.copy(bytes = bytes, total = bytes)
        }
    }
}
