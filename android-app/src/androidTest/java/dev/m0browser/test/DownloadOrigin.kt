package dev.m0browser.test

import java.io.Closeable
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** Loopback origin with deterministic non-periodic bytes, range faults and a barrier proving concurrency. */
class DownloadOrigin : Closeable {
    private val listener = ServerSocket(0, 24, InetAddress.getByName("127.0.0.1"))
    private val pool = Executors.newCachedThreadPool()
    private val active = AtomicInteger()
    private val barrier = CountDownLatch(4)
    val peak = AtomicInteger()
    val single = AtomicInteger()
    val probes = AtomicInteger()
    val requests = ConcurrentLinkedQueue<Pair<Long, Long>>()
    val conditional = AtomicInteger()
    val file = ByteArray(2 * 1024 * 1024 + 137).also { java.util.Random(7149).nextBytes(it) }
    @Volatile var version = 1
    @Volatile var slow = false
    @Volatile var unavailable = false
    fun url(path: String) = "http://127.0.0.1:${listener.localPort}/$path"

    init {
        pool.execute {
            while (!listener.isClosed) {
                val socket = runCatching { listener.accept() }.getOrNull() ?: break
                pool.execute { socket.use { runCatching { reply(it) } } }
            }
        }
    }

    private fun reply(socket: Socket) {
        socket.soTimeout = 5000
        val reader = socket.getInputStream().bufferedReader(Charsets.US_ASCII)
        val path = reader.readLine()?.substringAfter(' ')?.substringBefore(' ')?.substringBefore('?') ?: return
        val headers = mutableMapOf<String, String>()
        while (true) {
            val line = reader.readLine()?.takeIf { it.isNotBlank() } ?: break
            headers[line.substringBefore(':').lowercase()] = line.substringAfter(':').trim()
        }
        val out = socket.getOutputStream()
        fun write(line: String) = out.write((line + "\r\n").toByteArray(Charsets.US_ASCII))
        if (unavailable || path == "/redirect") {
            write(if (unavailable) "HTTP/1.1 503 Unavailable" else "HTTP/1.1 302 Found")
            if (!unavailable) write("Location: /parallel")
            write("Content-Length: 0")
            write("Connection: close")
            write("")
            return
        }
        val range = headers["range"]?.let { Regex("bytes=(\\d+)-(\\d+)").matchEntire(it) }
        val probe = headers["range"] == "bytes=0-0"
        if (probe) probes.incrementAndGet()
        if (path == "/reject" && probe) {
            write("HTTP/1.1 416 Range Not Satisfiable")
            write("Content-Length: 0")
            write("Connection: close")
            write("")
            return
        }
        if (path == "/login") {
            write("HTTP/1.1 200 OK")
            write("Content-Type: text/html; charset=utf-8")
            write("Connection: close")
            write("")
            write("<html><body>Login required</body></html>")
            return
        }
        val partial = range != null && path !in setOf("/single", "/unknown", "/truncated") && !(path == "/ignore" && !probe)
        val first = if (partial) range!!.groupValues[1].toInt() else 0
        val last = if (partial) range!!.groupValues[2].toInt() else file.lastIndex
        val tag = "\"revision-$version\""
        val lane = partial && !probe
        if (lane) {
            requests.add(first.toLong() to last.toLong())
            if (headers["if-range"] == tag) conditional.incrementAndGet()
            val n = active.incrementAndGet()
            peak.updateAndGet { maxOf(it, n) }
        } else if (!partial) single.incrementAndGet()
        try {
            if (lane && path == "/parallel") {
                barrier.countDown()
                barrier.await(6, TimeUnit.SECONDS)
            }
            write(if (partial) "HTTP/1.1 206 Partial Content" else "HTTP/1.1 200 OK")
            write("Connection: close")
            write("Content-Type: application/octet-stream")
            write("Content-Disposition: attachment; filename=\"Coastline.bin\"")
            if (path != "/unknown") write("Content-Length: ${last - first + 1}")
            if (path != "/weak") write("ETag: $tag") else write("ETag: W/$tag")
            if (partial) {
                val start = if (lane && path == "/wrong") first + 1 else first
                write("Content-Range: bytes $start-$last/${file.size}")
            }
            write("")
            var byte = first
            while (byte <= last) {
                val count = minOf(8192, last + 1 - byte)
                out.write(file, byte, count)
                byte += count
                if (path == "/truncated") return
                if (slow && lane) {
                    // Keep the UI fixture in flight until the test can press Pause. Drip one chunk
                    // per second after the first 128 KiB per lane to avoid transport timeouts.
                    val interact = path == "/confirm" && byte - first >= 128 * 1024
                    Thread.sleep(if (interact) 1000L else 85L)
                }
            }
        } finally {
            if (lane) active.decrementAndGet()
        }
    }

    override fun close() {
        listener.close()
        pool.shutdownNow()
    }
}
