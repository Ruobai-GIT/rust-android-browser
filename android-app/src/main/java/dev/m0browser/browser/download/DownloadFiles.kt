package dev.m0browser.browser.download

import android.content.ContentResolver
import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import android.util.AtomicFile
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.util.UUID

internal val downloads = MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
private const val DISPLAY_NAME = MediaStore.MediaColumns.DISPLAY_NAME
private const val PENDING = MediaStore.MediaColumns.IS_PENDING

/** One file per lane makes the durable offset its actual length. Never trust an in-memory counter on resume. */
internal class DownloadFiles(private val folder: File, private val privateMode: Boolean) {
    private var signature: String? = null
    private val version = File(folder, "ranges")
    private val parts = mutableListOf<RandomAccessFile>()
    private fun part(index: Int) = File(folder, "segment-$index")
    fun length(index: Int) = parts[index].length()
    // A retry can fail during the probe, before prepare() reopens any saved parts.
    fun partialBytes(): Long = when {
        parts.isNotEmpty() -> parts.sumOf { it.length() }
        !privateMode && version.isFile -> (0 until MAX_THREADS).sumOf { part(it).length() }
        else -> 0L
    }

    fun prepare(key: String?, lanes: Int, limit: (Int) -> Long) {
        if (!folder.isDirectory && !folder.mkdirs()) throw IOException()
        if (!privateMode && signature == null && version.exists()) signature = version.readText()
        if (key == null || key != signature || (0 until lanes).any { i ->
                (parts.getOrNull(i)?.length() ?: part(i).length()) > limit(i)
            }) {
            clear()
            if (!privateMode && key != null) version.writeText(key)
            signature = key
        }
        if (parts.isEmpty()) {
            try {
                repeat(lanes) { i ->
                    val file = part(i)
                    parts.add(RandomAccessFile(file, "rw"))
                    // Anonymous private parts vanish on process death, even on a forced stop.
                    if (privateMode && !file.delete()) throw IOException()
                }
            } catch (e: Exception) {
                release()
                throw e
            }
        }
    }

    fun append(index: Int, write: (RandomAccessFile) -> Unit) {
        val file = parts[index]
        file.seek(file.length())
        write(file)
    }

    fun release() {
        parts.forEach { runCatching { it.close() } }
        parts.clear()
    }

    fun clear() {
        release()
        signature = null
        // Invalidate the old plan before changing any part.
        if (version.exists() && !version.delete()) throw IOException()
        for (index in 0 until MAX_THREADS) {
            val file = part(index)
            if (file.exists() && !file.delete()) throw IOException()
        }
    }

    /** MediaStore resolves duplicate names and exposes the row only after the full copy. */
    fun publish(
        resolver: ContentResolver, item: DownloadItem, checkRunning: () -> Unit, rememberPending: (Uri) -> Unit,
    ): DownloadItem {
        checkRunning()
        val values = ContentValues().apply {
            put(DISPLAY_NAME, if (privateMode) "m0-${item.id}.part" else item.name)
            put(MediaStore.MediaColumns.MIME_TYPE, item.mime)
            put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/")
            put(PENDING, 1)
        }
        val uri = resolver.insert(downloads, values) ?: throw DownloadProblem("无法在系统下载目录创建文件")
        var published = false
        try {
            rememberPending(uri)
            val out = resolver.openOutputStream(uri, "w") ?: throw IOException()
            val buffer = ByteArray(128 * 1024)
            var copied = 0L
            out.use { output ->
                for (part in parts) {
                    part.seek(0)
                    while (true) {
                        checkRunning()
                        val count = part.read(buffer)
                        if (count < 0) break
                        output.write(buffer, 0, count)
                        copied += count
                    }
                }
            }
            if (copied != item.progress.total) throw DownloadProblem("文件长度不符，请重试")
            checkRunning()
            val publishValues = ContentValues().apply {
                if (privateMode) put(DISPLAY_NAME, item.name)
                put(PENDING, 0)
            }
            if (resolver.update(uri, publishValues, null, null) != 1) throw IOException()
            published = true
            val name = runCatching { resolver.fileInfo(uri)?.first }.getOrNull() ?: item.name
            return item.copy(state = DownloadState.Completed, uri = uri, name = name)
        } finally {
            if (!published) runCatching { resolver.delete(uri, null, null) }
        }
    }
}

private fun ContentResolver.fileInfo(uri: Uri): Pair<String, Boolean>? =
    query(uri, arrayOf(DISPLAY_NAME, PENDING), null, null, null)?.use { cursor ->
        if (cursor.moveToFirst()) cursor.getString(0) to (cursor.getInt(1) == 1) else null
    }

/** Only normal requests survive a restart. Completed rows retain no source address. */
internal class DownloadStore(private val context: Context) {
    private val root get() = File(context.noBackupFilesDir, "downloads")
    private fun folder(id: String) = File(root, id)
    fun files(item: DownloadItem) = DownloadFiles(folder(item.id), item.session != null)
    private fun record(dir: File) = AtomicFile(File(dir, "task.json"))

    fun save(item: DownloadItem, request: DownloadRequest?) {
        if (item.session != null && item.uri == null) return
        if (item.session != null && item.state == DownloadState.Completed) {
            record(folder(item.id)).delete()
            return
        }
        // A private publishing receipt contains only the random pending URI. No URL, name or session.
        val json = if (item.session != null) JSONObject().put("pending", item.uri.toString()) else JSONObject().apply {
            put("name", item.name)
            put("mime", item.mime)
            put("threads", item.threads)
            put("size", item.progress.total)
            put("lanes", item.progress.lanes)
            put("uri", item.uri?.toString())
            if (item.state != DownloadState.Completed) put("url", request?.url)
        }
        val dir = folder(item.id)
        if (!dir.isDirectory && !dir.mkdirs()) throw IOException()
        val target = record(dir)
        val stream = target.startWrite()
        try {
            stream.write(json.toString().toByteArray())
            target.finishWrite(stream)
        } catch (e: Exception) {
            target.failWrite(stream)
            throw e
        }
    }

    fun remove(id: String) {
        val dir = folder(id)
        record(dir).delete()
        DownloadFiles(dir, false).clear()
        dir.delete()
    }

    fun restore(): List<Pair<DownloadItem, DownloadRequest?>> = root.listFiles().orEmpty()
        .filter { it.isDirectory && runCatching { UUID.fromString(it.name).toString() == it.name }.getOrDefault(false) }
        .sortedByDescending { it.lastModified() }.mapNotNull { dir ->
            runCatching {
                val target = record(dir)
                if (!target.baseFile.exists() && !File(dir, "task.json.bak").exists()) {
                    remove(dir.name)
                    return@mapNotNull null
                }
                val json = JSONObject(target.readFully().decodeToString())
                if (json.has("pending")) {
                    val uri = json.getString("pending").takeIf { it.startsWith("$downloads/") &&
                        it.substringAfterLast('/').toLongOrNull() != null }?.let(Uri::parse)
                    if (uri != null) {
                        val info = context.contentResolver.fileInfo(uri)
                        if (info?.second == true && info.first.startsWith("m0-${dir.name}.")) {
                            context.contentResolver.delete(uri, "$PENDING = 1", null)
                        }
                    }
                    remove(dir.name)
                    return@mapNotNull null
                }
                val name = json.getString("name")
                val mime = json.getString("mime")
                val threads = json.getInt("threads").coerceIn(1, MAX_THREADS)
                val total = json.getLong("size")
                val lanes = json.getInt("lanes").coerceIn(0, MAX_THREADS)
                val item = DownloadItem(dir.name, name, mime, null, threads)
                val uri = json.optString("uri").takeIf { it.startsWith("$downloads/") && it.substringAfterLast('/').toLongOrNull() != null }
                    ?.let(Uri::parse)
                if (uri != null) {
                    val resolver = context.contentResolver
                    val info = resolver.fileInfo(uri)
                    if (info != null && !info.second) {
                        val completed = item.copy(name = info.first, state = DownloadState.Completed,
                            progress = DownloadProgress(total, total, lanes), uri = uri)
                        if (json.has("url")) save(completed, null)
                        files(item).clear()
                        return@mapNotNull completed to null
                    }
                    if (info?.second == true) resolver.delete(uri, null, null)
                }
                val url = json.optString("url")
                if (safeUri(url) == null) {
                    remove(dir.name)
                    return@mapNotNull null
                }
                val ranged = File(dir, "ranges").isFile
                val local = files(item)
                // A process can die during a single-stream download. Those bytes cannot be reused.
                if (!ranged) local.clear()
                val bytes = local.partialBytes()
                item.copy(state = DownloadState.Paused, progress = DownloadProgress(bytes, total, lanes, resumable = ranged)) to
                    DownloadRequest.restored(url, name, mime)
            }.getOrNull()
        }
}
