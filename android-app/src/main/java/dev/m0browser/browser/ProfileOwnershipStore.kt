package dev.m0browser.browser

import android.system.Os
import android.system.OsConstants
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.nio.channels.FileChannel
import java.nio.channels.OverlappingFileLockException
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Persistent ownership cleanup state machine required by M0 round-2 audit.
 * OWNERSHIP_UNKNOWN never triggers directory deletion or ProfileStore deletion.
 */
enum class OwnershipCleanupState {
    ACTIVE,
    CLOSING,
    PENDING_DELETE,
    PENDING_COLD_START,
    DELETE_CONFIRMED,
    DELETE_FAILED,
    OWNERSHIP_UNKNOWN,
}

enum class OwnershipLifecycleState {
    ACTIVE,
    CLOSING,
    CLOSED,
}

data class DirectoryRef(
    val base: String, // "webview_data" (app_webview) or "webview_cache" (cache root)
    val relativePath: String, // safe relative path such as "Profile 3" or "WebView/Profile 3"
)

data class ProfileOwnershipRecord(
    val profileName: String,
    val sessionUuid: String,
    val createdAtMs: Long,
    val profileType: String = "PRIVATE",
    val relativeDirectoryMapping: String? = null, // Chromium profile.path (single segment, e.g. "Profile 3")
    val storageDirectories: List<String> = emptyList(), // relative to app_webview
    val cacheDirectories: List<String> = emptyList(),   // relative to webViewCacheDir root
    val prefsFileNames: List<String> = emptyList(),     // exact SharedPreferences xml filenames (incl .xml.bak)
    val lifecycleState: OwnershipLifecycleState,
    val cleanupState: OwnershipCleanupState,
    val ownerProcessInstanceId: String,
    val loadedProcessInstanceId: String? = null,
    val webViewPackage: String = "",
    val webViewVersion: String = "",
    val cleanupAttemptCount: Int = 0,
    val lastCleanupAttemptAtMs: Long? = null,
    val lastCleanupResult: String = "created",
    val diskCleanupVerified: Boolean = false,
    val historicalDirectoryMapping: String? = null, // Retains mapping for audit after diskCleanupVerified releases live claim
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("profileName", profileName)
        put("sessionUuid", sessionUuid)
        put("createdAtMs", createdAtMs)
        put("profileType", profileType)
        put("relativeDirectoryMapping", relativeDirectoryMapping ?: JSONObject.NULL)
        put("storageDirectories", JSONArray(storageDirectories))
        put("cacheDirectories", JSONArray(cacheDirectories))
        put("prefsFileNames", JSONArray(prefsFileNames))
        put("lifecycleState", lifecycleState.name)
        put("cleanupState", cleanupState.name)
        put("ownerProcessInstanceId", ownerProcessInstanceId)
        put("loadedProcessInstanceId", loadedProcessInstanceId ?: JSONObject.NULL)
        put("webViewPackage", webViewPackage)
        put("webViewVersion", webViewVersion)
        put("cleanupAttemptCount", cleanupAttemptCount)
        put("lastCleanupAttemptAtMs", lastCleanupAttemptAtMs ?: JSONObject.NULL)
        put("lastCleanupResult", lastCleanupResult)
        put("diskCleanupVerified", diskCleanupVerified)
        put("historicalDirectoryMapping", historicalDirectoryMapping ?: JSONObject.NULL)
    }

    companion object {
        fun fromJson(o: JSONObject): ProfileOwnershipRecord {
            val name = o.getString("profileName")
            require(ProfileController.isPrivateProfileName(name)) { "invalid profileName" }
            val sessionUuid = o.getString("sessionUuid")
            UUID.fromString(sessionUuid)
            val mapping = if (o.isNull("relativeDirectoryMapping")) null else o.getString("relativeDirectoryMapping")
            if (mapping != null) {
                require(ProfileOwnershipStore.isSafeSingleSegment(mapping)) { "unsafe mapping segment" }
            }
            val storageDirs = o.getJSONArray("storageDirectories").let { arr ->
                (0 until arr.length()).map { arr.getString(it) }.also { list ->
                    require(list.all { ProfileOwnershipStore.isSafeRelativePath(it) }) { "unsafe storage dir" }
                }
            }
            val cacheDirs = o.getJSONArray("cacheDirectories").let { arr ->
                (0 until arr.length()).map { arr.getString(it) }.also { list ->
                    require(list.all { ProfileOwnershipStore.isSafeRelativePath(it) }) { "unsafe cache dir" }
                }
            }
            val prefsFiles = o.getJSONArray("prefsFileNames").let { arr ->
                (0 until arr.length()).map { arr.getString(it) }.also { list ->
                    require(list.all { ProfileOwnershipStore.isSafePrefsFileName(it) }) { "unsafe prefs file" }
                }
            }
            val pType = o.getString("profileType")
            require(pType == "PRIVATE") { "profileType must be PRIVATE" }
            val lc = OwnershipLifecycleState.valueOf(o.getString("lifecycleState"))
            val cc = OwnershipCleanupState.valueOf(o.getString("cleanupState"))
            val loadedPid = if (o.isNull("loadedProcessInstanceId")) null else o.getString("loadedProcessInstanceId")
            val lastAt = if (o.isNull("lastCleanupAttemptAtMs")) null else o.getLong("lastCleanupAttemptAtMs")
            return ProfileOwnershipRecord(
                profileName = name,
                sessionUuid = sessionUuid,
                createdAtMs = o.getLong("createdAtMs"),
                profileType = pType,
                relativeDirectoryMapping = mapping,
                storageDirectories = storageDirs.distinct(),
                cacheDirectories = cacheDirs.distinct(),
                prefsFileNames = prefsFiles.distinct(),
                lifecycleState = lc,
                cleanupState = cc,
                ownerProcessInstanceId = o.getString("ownerProcessInstanceId"),
                loadedProcessInstanceId = loadedPid,
                webViewPackage = o.getString("webViewPackage"),
                webViewVersion = o.getString("webViewVersion"),
                cleanupAttemptCount = o.getInt("cleanupAttemptCount"),
                lastCleanupAttemptAtMs = lastAt,
                lastCleanupResult = o.getString("lastCleanupResult"),
                diskCleanupVerified = o.getBoolean("diskCleanupVerified"),
                historicalDirectoryMapping = if (o.isNull("historicalDirectoryMapping")) null else o.optString("historicalDirectoryMapping").ifEmpty { null },
            )
        }
    }
}

data class OwnershipSnapshot(
    val healthy: Boolean,
    val recoveredFromBackup: Boolean,
    val corruptionDetected: Boolean,
    val records: Map<String, ProfileOwnershipRecord>,
    val usedProfileNames: Set<String>,
    val errorDetail: String = "",
)

/**
 * Durable, checksummed ownership ledger independent of Chromium internal files.
 * Write protocol: tmp file -> fsync file -> verify tmp -> rotate main to .bak -> atomic rename tmp to main -> fsync dir.
 * Any unrecoverable corruption (both main and backup missing/invalid while at least one ledger artifact exists)
 * yields healthy=false, which forbids all automatic deletion.
 */
class ProfileOwnershipStore(
    val directory: File,
    val processInstanceId: String = currentProcessInstanceId(),
) {
    private val mainFile: File get() = File(directory, FILE_NAME)
    private val backupFile: File get() = File(directory, BACKUP_NAME)
    private val lockFile: File get() = File(directory, LOCK_NAME)

    private val jvmLock: Any = jvmLocks.computeIfAbsent(directory.absolutePath) { Any() }

    data class InternalState(
        val generation: Long,
        val records: MutableMap<String, ProfileOwnershipRecord>,
        val usedNames: MutableSet<String>,
    )

    sealed class LoadResult {
        data class Ok(val state: InternalState, val fromBackup: Boolean) : LoadResult()
        object NotFound : LoadResult()
        data class Corrupt(val reason: String) : LoadResult()
    }

    fun snapshot(): OwnershipSnapshot {
        return try {
            withFileLock(exclusive = false) { readStateUnlocked().toSnapshot() }
        } catch (_: Throwable) {
            // Atomic rename guarantees mainFile is never partially written; read-only fallback is safe.
            readStateUnlocked().toSnapshot()
        }
    }

    private fun LoadResult.toSnapshot(): OwnershipSnapshot = when (this) {
        is LoadResult.Ok -> OwnershipSnapshot(
            healthy = true,
            recoveredFromBackup = fromBackup,
            corruptionDetected = false,
            records = state.records.toMap(),
            usedProfileNames = state.usedNames.toSet(),
            errorDetail = if (fromBackup) "recovered_from_backup" else "",
        )
        LoadResult.NotFound -> {
            val strayTmp = directory.listFiles { f -> f.name.startsWith(TMP_PREFIX) }?.isNotEmpty() == true
            val anyArtifact = mainFile.exists() || backupFile.exists() || strayTmp
            OwnershipSnapshot(
                healthy = !anyArtifact,
                recoveredFromBackup = false,
                corruptionDetected = anyArtifact,
                records = emptyMap(),
                usedProfileNames = emptySet(),
                errorDetail = if (anyArtifact) "ledger_files_exist_but_unreadable" else "",
            )
        }
        is LoadResult.Corrupt -> OwnershipSnapshot(
            healthy = false,
            recoveredFromBackup = false,
            corruptionDetected = true,
            records = emptyMap(),
            usedProfileNames = emptySet(),
            errorDetail = reason,
        )
    }

    fun getRecord(profileName: String): ProfileOwnershipRecord? = snapshot().records[profileName]

    /**
     * Atomically reads latest state under an exclusive cross-process lock, applies [mutator],
     * validates invariants and persists via tmp+fsync+rename.
     * Returns false when the ledger is corrupt or the lock cannot be acquired (Fail-Closed).
     */
    fun update(mutator: (MutableMap<String, ProfileOwnershipRecord>, MutableSet<String>) -> Unit): Boolean {
        return try {
            withFileLock(exclusive = true) {
                val state = when (val lr = readStateUnlocked()) {
                    is LoadResult.Ok -> lr.state
                    LoadResult.NotFound -> {
                        val anyArtifact = mainFile.exists() || backupFile.exists()
                        if (anyArtifact) return@withFileLock false
                        InternalState(0L, linkedMapOf(), linkedSetOf())
                    }
                    is LoadResult.Corrupt -> return@withFileLock false
                }
                val recCopy = state.records.toMutableMap()
                val usedCopy = state.usedNames.toMutableSet()
                try {
                    mutator(recCopy, usedCopy)
                    for ((k, v) in recCopy) {
                        require(k == v.profileName && ProfileController.isPrivateProfileName(k)) { "bad key" }
                        usedCopy.add(k)
                        val prev = state.records[k]
                        if (prev?.cleanupState == OwnershipCleanupState.OWNERSHIP_UNKNOWN) {
                            recCopy[k] = v.copy(cleanupState = OwnershipCleanupState.OWNERSHIP_UNKNOWN)
                        }
                    }
                } catch (_: Throwable) {
                    return@withFileLock false
                }
                writeStateUnlocked(InternalState(state.generation + 1, recCopy, usedCopy))
            }
        } catch (_: Throwable) {
            false
        }
    }

    private fun <T> withFileLock(exclusive: Boolean, block: () -> T): T {
        synchronized(jvmLock) {
            if (!directory.exists() && !directory.mkdirs()) throw java.io.IOException("cannot create ledger dir")
            RandomAccessFile(lockFile, "rw").use { raf ->
                val ch = raf.channel
                var fl: java.nio.channels.FileLock? = null
                try {
                    val deadline = System.currentTimeMillis() + 3_000L
                    while (fl == null && System.currentTimeMillis() < deadline) {
                        try {
                            fl = ch.tryLock(0L, Long.MAX_VALUE, !exclusive)
                        } catch (_: OverlappingFileLockException) {
                        } catch (_: java.nio.channels.NonReadableChannelException) {
                            fl = ch.tryLock(0L, Long.MAX_VALUE, false)
                        }
                        if (fl == null) Thread.sleep(15)
                    }
                    if (fl == null) {
                        if (exclusive) throw java.io.IOException("ledger_lock_timeout")
                        return block()
                    }
                    return block()
                } finally {
                    try { fl?.release() } catch (_: Throwable) {}
                }
            }
        }
    }

    private fun readStateUnlocked(): LoadResult {
        val mainResult = parseEnvelope(mainFile)
        if (mainResult is LoadResult.Ok) return mainResult
        val bakResult = parseEnvelope(backupFile)
        if (bakResult is LoadResult.Ok) {
            return bakResult.copy(fromBackup = true)
        }
        if (mainResult is LoadResult.NotFound && bakResult is LoadResult.NotFound) return LoadResult.NotFound
        val reason = (mainResult as? LoadResult.Corrupt)?.reason ?: (bakResult as? LoadResult.Corrupt)?.reason ?: "unknown"
        return LoadResult.Corrupt(reason)
    }

    private fun parseEnvelope(file: File): LoadResult {
        if (!file.exists()) return LoadResult.NotFound
        return try {
            if (!file.isFile) return LoadResult.Corrupt("not_a_regular_file:${file.name}")
            val text = file.readText(Charsets.UTF_8)
            val env = JSONObject(text)
            val format = env.getInt("formatVersion")
            if (format != FORMAT_VERSION) return LoadResult.Corrupt("format_version_$format")
            val payloadStr = env.getString("payloadJson")
            val expectedSha = env.getString("checksumSha256")
            val actualSha = sha256Hex(payloadStr.toByteArray(StandardCharsets.UTF_8))
            if (!MessageDigest.isEqual(expectedSha.toByteArray(Charsets.US_ASCII), actualSha.toByteArray(Charsets.US_ASCII))) {
                return LoadResult.Corrupt("checksum_mismatch:${file.name}")
            }
            val payload = JSONObject(payloadStr)
            if (payload.getInt("schemaVersion") != SCHEMA_VERSION) return LoadResult.Corrupt("schema_version")
            val generation = payload.getLong("generation")
            val recordsArr = payload.getJSONArray("records")
            val records = linkedMapOf<String, ProfileOwnershipRecord>()
            for (i in 0 until recordsArr.length()) {
                val r = ProfileOwnershipRecord.fromJson(recordsArr.getJSONObject(i))
                require(!records.containsKey(r.profileName)) { "duplicate record" }
                records[r.profileName] = r
            }
            val usedArr = payload.getJSONArray("usedProfileNames")
            val used = linkedSetOf<String>()
            for (i in 0 until usedArr.length()) {
                val n = usedArr.getString(i)
                require(ProfileController.isPrivateProfileName(n)) { "bad used name" }
                used.add(n)
            }
            used.addAll(records.keys)
            LoadResult.Ok(InternalState(generation, records, used), fromBackup = false)
        } catch (t: Throwable) {
            LoadResult.Corrupt("parse_error:${file.name}:${t.javaClass.simpleName}")
        }
    }

    private fun writeStateUnlocked(state: InternalState): Boolean {
        return try {
            directory.mkdirs()
            val recordsArr = JSONArray()
            for (name in state.records.keys.sorted()) {
                recordsArr.put(state.records[name]!!.toJson())
            }
            val usedArr = JSONArray()
            for (n in state.usedNames.sorted()) usedArr.put(n)
            val payload = JSONObject().apply {
                put("schemaVersion", SCHEMA_VERSION)
                put("generation", state.generation)
                put("processInstanceId", processInstanceId)
                put("writtenAtMs", System.currentTimeMillis())
                put("records", recordsArr)
                put("usedProfileNames", usedArr)
            }
            val payloadStr = payload.toString()
            val envelope = JSONObject().apply {
                put("formatVersion", FORMAT_VERSION)
                put("payloadJson", payloadStr)
                put("checksumSha256", sha256Hex(payloadStr.toByteArray(StandardCharsets.UTF_8)))
            }.toString().toByteArray(StandardCharsets.UTF_8)

            val tmp = File(directory, "$TMP_PREFIX${UUID.randomUUID()}.json")
            try {
                FileOutputStream(tmp, false).use { fos ->
                    fos.write(envelope)
                    fos.fd.sync()
                }
                val verify = parseEnvelope(tmp)
                if (verify !is LoadResult.Ok) return false

                if (mainFile.isFile && parseEnvelope(mainFile) is LoadResult.Ok) {
                    val bakTmp = File(directory, "$BACKUP_NAME.tmp")
                    copySynced(mainFile, bakTmp)
                    if (parseEnvelope(bakTmp) is LoadResult.Ok) {
                        Os.rename(bakTmp.absolutePath, backupFile.absolutePath)
                    } else {
                        bakTmp.delete()
                    }
                } else if (!backupFile.exists() && !mainFile.exists()) {
                    // First write: seed backup with same initial known-good state after main write.
                }
                Os.rename(tmp.absolutePath, mainFile.absolutePath)
                fsyncDir(directory)
                if (!backupFile.exists()) {
                    val bakTmp = File(directory, "$BACKUP_NAME.init.tmp")
                    copySynced(mainFile, bakTmp)
                    if (parseEnvelope(bakTmp) is LoadResult.Ok) {
                        Os.rename(bakTmp.absolutePath, backupFile.absolutePath)
                        fsyncDir(directory)
                    }
                }
                parseEnvelope(mainFile) is LoadResult.Ok
            } finally {
                if (tmp.exists()) tmp.delete()
            }
        } catch (_: Throwable) {
            false
        }
    }

    private fun copySynced(src: File, dst: File) {
        FileOutputStream(dst, false).use { out ->
            src.inputStream().use { it.copyTo(out) }
            out.fd.sync()
        }
    }

    companion object {
        private const val FILE_NAME = "profile_ownership.json"
        private const val BACKUP_NAME = "profile_ownership.json.bak"
        private const val LOCK_NAME = "profile_ownership.lock"
        private const val TMP_PREFIX = ".profile_ownership.tmp."
        private const val FORMAT_VERSION = 1
        private const val SCHEMA_VERSION = 1

        private val jvmLocks = ConcurrentHashMap<String, Any>()
        @Volatile private var cachedProcessInstanceId: String? = null

        fun currentProcessInstanceId(): String {
            cachedProcessInstanceId?.let { return it }
            synchronized(this) {
                cachedProcessInstanceId?.let { return it }
                val id = UUID.randomUUID().toString()
                cachedProcessInstanceId = id
                return id
            }
        }

        fun sha256Hex(bytes: ByteArray): String =
            MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

        fun isSafeSingleSegment(path: String): Boolean {
            if (path.isEmpty() || path == "." || path == "..") return false
            if (path.contains('/') || path.contains('\\') || path.contains('\u0000')) return false
            return true
        }

        fun isSafeRelativePath(path: String): Boolean {
            if (path.isEmpty() || path.startsWith('/') || path.endsWith('/') || path.contains('\\') || path.contains('\u0000')) return false
            val parts = path.split('/')
            if (parts.any { it.isEmpty() || it == "." || it == ".." }) return false
            // Only allow exact Profile <N> dirs (N >= 1, never "Default" or root WebView)
            val leaf = parts.last()
            if (!Regex("^Profile [1-9][0-9]*$").matches(leaf)) return false
            if (parts.size > 3) return false
            if (parts.first() == "Default") return false
            return true
        }

        fun isSafePrefsFileName(name: String): Boolean {
            if (name.contains('/') || name.contains('\\') || name.startsWith("WebViewProfilePrefsDefault")) return false
            if (name == "WebViewChromiumPrefs.xml" || name == "WebViewChromiumPrefs.xml.bak") return false
            return Regex("^WebViewProfilePrefsProfile [1-9][0-9]*(_[^./\\\\]+)?\\.xml(\\.bak)?$").matches(name)
        }

        private fun fsyncDir(dir: File) {
            try {
                val fd = Os.open(dir.absolutePath, OsConstants.O_RDONLY, 0)
                try { Os.fsync(fd) } finally { Os.close(fd) }
            } catch (_: Throwable) {
                // Some filesystems disallow directory fsync; atomic rename already ordered the entry.
            }
        }

        fun defaultForContext(context: android.content.Context): ProfileOwnershipStore =
            ProfileOwnershipStore(File(context.applicationContext.filesDir, "profile_ownership"))
    }
}
