package dev.m0browser.browser.download

import android.content.Context
import android.content.Intent
import android.os.Looper
import dev.m0browser.browser.download.DownloadState.*
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.EOFException
import java.io.IOException
import java.net.SocketTimeoutException
import java.util.UUID
import javax.net.ssl.SSLException

/** Application-owned queue. The main thread serializes commands and all observable state changes.
 * Only one file owns the transfer budget at a time, including during pause and cancellation. */
class BrowserDownloads(private val context: Context) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val store = DownloadStore(context)
    private val tasks = linkedMapOf<String, Task>()
    private val rows = MutableStateFlow<List<DownloadItem>>(emptyList())
    val items: StateFlow<List<DownloadItem>> = rows
    private val preferred = MutableStateFlow(DEFAULT_THREADS)
    val threads: StateFlow<Int> = preferred
    private val prefs by lazy { context.getSharedPreferences("downloads", Context.MODE_PRIVATE) }
    private var preferenceEdited = false
    private var service: DownloadService? = null
    private var current: Task? = null

    private class Task(var item: DownloadItem, var request: DownloadRequest?, val files: DownloadFiles) {
        var transfer: RangeTransfer? = null
        var removed = false
        var ready = false
    }

    private val restored = scope.launch {
        val (preferredCount, previous) = withContext(Dispatchers.IO) {
            prefs.getInt("threads", DEFAULT_THREADS).coerceIn(1, MAX_THREADS) to store.restore()
        }
        if (!preferenceEdited) preferred.value = preferredCount
        previous.asReversed().forEach { (item, request) ->
            tasks.putIfAbsent(item.id, Task(item, request, store.files(item)).also { it.ready = true })
        }
        render()
    }

    fun setThreads(count: Int) {
        preferenceEdited = true
        preferred.value = count.coerceIn(1, MAX_THREADS)
        prefs.edit().putInt("threads", preferred.value).apply()
    }

    fun enqueue(request: DownloadRequest, count: Int = threads.value): String {
        check(Looper.myLooper() == Looper.getMainLooper())
        val id = UUID.randomUUID().toString()
        val item = DownloadItem(id, request.name, request.mime, request.session, count.coerceIn(1, MAX_THREADS),
            progress = DownloadProgress(total = request.sizeHint))
        val task = Task(item, request, store.files(item))
        tasks[id] = task
        render()
        startService()
        scope.launch {
            restored.join()
            val saved = withContext(Dispatchers.IO) { runCatching { store.save(item, request) }.isSuccess }
            task.ready = true
            if (task.removed) discard(task)
            else if (!saved) task.item = task.item.copy(state = Failed, error = "无法保存下载任务，请检查剩余空间")
            pump()
        }
        return id
    }

    fun pause(id: String) {
        val task = tasks[id] ?: return
        when (task.item.state) {
            Queued -> task.item = task.item.copy(state = Paused)
            Running -> {
                task.item = task.item.copy(state = Pausing)
                interrupt(task)
            }
            else -> return
        }
        pump()
    }

    fun resume(id: String) {
        val task = tasks[id] ?: return
        if (task.item.state !in listOf(Paused, Failed) || task.request == null) return
        task.item = task.item.copy(state = Queued, error = null)
        render()
        startService()
    }

    /** Removing a record never deletes a published file. */
    fun remove(id: String) {
        val task = tasks.remove(id) ?: return
        task.removed = true
        if (task === current) {
            task.item = task.item.copy(state = Cancelling)
            interrupt(task)
        } else if (task.ready) discard(task)
        pump()
    }

    fun endPrivateSession(session: String) {
        tasks.values.filter { it.item.session == session }.map { it.item.id }.forEach(::remove)
    }

    fun endAllPrivateSessions() {
        tasks.values.filter { it.item.session != null }.map { it.item.id }.forEach(::remove)
    }

    private fun discard(task: Task) {
        scope.launch(Dispatchers.IO) {
            task.files.release()
            runCatching { store.remove(task.item.id) }
        }
    }

    private fun interrupt(task: Task) {
        val transfer = task.transfer ?: return
        transfer.stop()
        scope.launch(Dispatchers.IO) { transfer.disconnect() }
    }

    private fun startService() {
        if (service != null) return pump()
        try {
            context.startForegroundService(Intent(context, DownloadService::class.java))
        } catch (_: RuntimeException) {
            serviceUnavailable()
        }
    }

    internal fun connected(owner: DownloadService) {
        service = owner
        pump()
    }

    internal fun disconnected(owner: DownloadService) {
        if (service !== owner) return
        service = null
        serviceUnavailable()
    }

    internal fun serviceUnavailable() {
        tasks.values.filter { it.item.state == Queued }.forEach {
            it.item = it.item.copy(state = Failed, error = "后台下载暂不可用，请回到浏览器重试")
        }
        current?.let { pause(it.item.id) }
        render()
    }

    private fun render() {
        rows.value = tasks.values.map { it.item }.asReversed()
    }

    private fun pump() {
        render()
        val owner = service ?: return
        if (current != null) return
        val task = tasks.values.firstOrNull { it.item.state == Queued }
        if (task == null) {
            service = null
            owner.finishDownloads()
            return
        }
        if (!task.ready) return
        current = task
        task.item = task.item.copy(state = Running)
        render()
        scope.launch {
            try {
                execute(task, checkNotNull(task.request))
            } finally {
                task.transfer = null
                current = null
                if (task.removed) discard(task)
                pump()
            }
        }
    }

    private suspend fun execute(task: Task, request: DownloadRequest) {
        val start = task.item
        val transfer = RangeTransfer(request, start.threads, task.files, checkpoint = { plan ->
            store.save(start.copy(progress = plan), request)
        }) { progress ->
            scope.launch {
                if (current === task && task.item.state == Running) {
                    task.item = task.item.copy(progress = progress)
                    render()
                }
            }
        }
        task.transfer = transfer
        try {
            val result = withContext(Dispatchers.IO) {
                val done = transfer.fetch()
                val saving = start.copy(state = Saving, progress = done)
                withContext(Dispatchers.Main.immediate) {
                    transfer.checkRunning()
                    task.item = saving
                    render()
                }
                val published = task.files.publish(context.contentResolver, saving, transfer::checkRunning) { uri ->
                    store.save(saving.copy(uri = uri), request)
                }
                // If a crash interrupts bookkeeping, the pending record points to the now published row.
                runCatching { store.save(published, null) }
                runCatching { task.files.clear() }
                published
            }
            task.item = result
            task.request = null
        } catch (failure: Exception) {
            if (task.removed) return
            val paused = task.item.state == Pausing
            val p = task.item.progress
            val bytes = withContext(Dispatchers.IO) {
                val saved = if (p.resumable) runCatching { task.files.partialBytes() }.getOrDefault(0L) else 0L
                if (!p.resumable) runCatching { task.files.clear() }
                if (start.session == null) task.files.release()
                saved
            }
            task.item = task.item.copy(state = if (paused) Paused else Failed,
                progress = p.copy(bytes = bytes, bytesPerSecond = 0), error = if (paused) null else message(failure))
            val stopped = task.item
            withContext(Dispatchers.IO) { runCatching { store.save(stopped, request) } }
        }
    }

    private fun message(error: Exception): String = when (error) {
        is DownloadProblem -> error.reason
        is SocketTimeoutException -> "连接超时，请重试"
        is SSLException -> "安全连接失败，已停止下载"
        is EOFException -> "连接中断，文件不完整"
        is IOException -> if (error.message?.contains("ENOSPC") == true) "存储空间不足" else "下载中断，请检查网络或剩余空间"
        else -> "无法完成下载，请重试"
    }
}
