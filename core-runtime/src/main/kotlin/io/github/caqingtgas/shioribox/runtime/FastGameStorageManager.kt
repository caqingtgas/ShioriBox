package io.github.caqingtgas.shioribox.runtime

import android.content.Context
import android.os.StatFs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.nio.file.attribute.BasicFileAttributes
import java.security.DigestInputStream
import java.security.DigestOutputStream
import java.security.MessageDigest
import java.text.Normalizer
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import kotlin.coroutines.CoroutineContext

enum class FastGameCopyPhase {
    NOT_IMPORTED,
    COPYING,
    READY,
    SYNCING,
    RELEASING,
    CORRUPT,
}

data class FastGameCopyProgress(
    val copiedBytes: Long,
    val totalBytes: Long,
    val copiedFiles: Int,
    val totalFiles: Int,
    val currentFileName: String = "",
) {
    val percent: Int
        get() = if (totalBytes <= 0L) 100 else ((copiedBytes * 100L) / totalBytes).toInt().coerceIn(0, 100)
}

data class FastGameStorageState(
    val dirKey: String,
    val externalDirPath: String,
    val fastDirPath: String,
    val phase: FastGameCopyPhase,
    val totalBytes: Long = 0L,
    val fileCount: Int = 0,
    val copiedAtEpochMs: Long = 0L,
    val lastSyncedAtEpochMs: Long = 0L,
    val lastSyncErrorZh: String? = null,
    val progress: FastGameCopyProgress? = null,
    val sessionPhase: FastSessionPhase? = null,
    val sessionDirty: Boolean = false,
    val conflicts: List<FastSaveConflict> = emptyList(),
    val skippedLargeFiles: List<String> = emptyList(),
    val pendingRefreshFiles: List<String> = emptyList(),
) {
    val isReady: Boolean get() = phase == FastGameCopyPhase.READY
    val isBusy: Boolean get() = sessionPhase != null || phase == FastGameCopyPhase.COPYING ||
        phase == FastGameCopyPhase.SYNCING || phase == FastGameCopyPhase.RELEASING
    val hasPendingIssues: Boolean get() = !lastSyncErrorZh.isNullOrBlank() ||
        (sessionDirty && sessionPhase == null) || conflicts.isNotEmpty() || skippedLargeFiles.isNotEmpty()
    val syncOutcome: FastSyncOutcome get() = when {
        conflicts.isNotEmpty() -> FastSyncOutcome.CONFLICTS_PENDING
        skippedLargeFiles.isNotEmpty() -> FastSyncOutcome.PARTIAL_LARGE_FILES
        hasPendingIssues -> FastSyncOutcome.FAILED
        else -> FastSyncOutcome.ALL_SYNCED
    }
}

enum class FastSessionPhase { RUNNING, PENDING_SYNC, SYNCING }
enum class FastSyncOutcome { ALL_SYNCED, CONFLICTS_PENDING, PARTIAL_LARGE_FILES, FAILED }

/** A write-only document can be shared, but cannot authorize deletion of the source. */
class LargeSaveExport internal constructor(
    internal val generation: String,
    internal val hashes: Map<String, String>,
    val verified: Boolean,
) {
    val exportedLargeFiles: List<String> get() = hashes.keys.toList()
}

@Serializable
data class FastSaveConflict(
    val relPath: String,
    val internalSizeBytes: Long,
    val internalMtimeMs: Long,
    val internalSha256: String,
    val externalSizeBytes: Long,
    val externalMtimeMs: Long,
    val externalSha256: String,
)

data class FastSaveSyncResult(
    val syncedFileCount: Int,
    val syncedBytes: Long,
    val skippedLargeFiles: List<String> = emptyList(),
    val conflicts: List<FastSaveConflict> = emptyList(),
    val pendingRefreshFiles: List<String> = emptyList(),
    val errorZh: String? = null,
    val exportedLargeFiles: List<String> = emptyList(),
) {
    val outcome: FastSyncOutcome get() = when {
        errorZh != null -> FastSyncOutcome.FAILED
        conflicts.isNotEmpty() -> FastSyncOutcome.CONFLICTS_PENDING
        skippedLargeFiles.isNotEmpty() -> FastSyncOutcome.PARTIAL_LARGE_FILES
        else -> FastSyncOutcome.ALL_SYNCED
    }
    val hasPendingIssues: Boolean get() = outcome != FastSyncOutcome.ALL_SYNCED
}

class FastSavePendingException(val syncResult: FastSaveSyncResult) : IllegalStateException(
    syncResult.errorZh ?: buildList {
        if (syncResult.conflicts.isNotEmpty()) add("有 ${syncResult.conflicts.size} 个存档冲突，请选择要保留的版本")
        if (syncResult.skippedLargeFiles.isNotEmpty()) add("有超过 32 MiB 的变动文件，请手动回写或导出后再释放")
    }.joinToString("。"),
)

@Serializable
internal data class FastGameMetaEntry(
    val size: Long,
    val mtimeMs: Long,
    val commonSha256: String? = null,
    // FUSE and internal filesystems need not store the same timestamp precision.
    val externalMtimeMs: Long? = null,
)

@Serializable
internal data class FastGameMeta(
    val schemaVersion: Int = 1, // v1 omitted this field in some manifests.
    val dirKey: String,
    val sourceDirPath: String,
    val totalBytes: Long,
    val fileCount: Int,
    val copiedAtEpochMs: Long,
    val lastSyncedAtEpochMs: Long = 0L,
    val lastSyncErrorZh: String? = null,
    val baselineFiles: Map<String, FastGameMetaEntry> = emptyMap(),
    val generation: String = "",
    val sessionDirty: Boolean = false,
    val conflicts: List<FastSaveConflict> = emptyList(),
    val skippedLargeFiles: List<String> = emptyList(),
    val pendingRefreshFiles: List<String> = emptyList(),
    val legacyCaseDifferences: Boolean = false,
) {
    val pending get() = sessionDirty || !lastSyncErrorZh.isNullOrBlank() ||
        conflicts.isNotEmpty() || skippedLargeFiles.isNotEmpty()
}

/**
 * SavePaths is internal to :core-vn. Keep this boundary identical for Wine and WebView targets.
 * Check the whole tree (including parent components) before replacing the first file.
 */
internal object RuntimeSavePaths {
    private val device = Regex("""(?i)(?:con|prn|aux|nul|com[1-9¹²³]|lpt[1-9¹²³])(?:\..*)?""")
    private val programs = setOf("exe", "dll", "sys", "ocx", "ax")

    fun portable(path: String): String = Normalizer.normalize(path, Normalizer.Form.NFC).lowercase(Locale.ROOT)

    fun checkRelative(path: String) {
        require(path.length in 1..1024)
        val parts = path.split('/')
        require(parts.size <= 40 && parts.all { part ->
            part.length in 1..255 && part != "." && part != ".." &&
                !part.endsWith('.') && !part.endsWith(' ') && !device.matches(part) &&
                part.none { it.isISOControl() || it in "\\:<>\"|?*" }
        }) { "存档路径无效：$path" }
    }

    fun isControl(path: String): Boolean {
        val parts = portable(path).split('/')
        val name = parts.last()
        return parts.any { it.startsWith(".shiori") } ||
            (name.startsWith('.') && ("manifest" in name || "control" in name || "meta" in name))
    }

    fun isProtected(path: String): Boolean = isControl(path) ||
        path.substringAfterLast('/').substringAfterLast('.', "").lowercase(Locale.ROOT) in programs

    fun resolve(root: File, path: String): File {
        checkRelative(path)
        val target = File(root, path)
        ArchiveExtractor.assertNoSymlinkAncestors(root, target)
        check(!Files.isSymbolicLink(target.toPath())) { "拒绝读写存档链接：$path" }
        return target
    }
}

/** One instance per application. A short operation mutex and a session owner span asynchronous exit. */
class FastGameStorageManager internal constructor(
    private val fastGamesRoot: File,
    private val availableBytesProvider: () -> Long,
    private val logsDir: File?,
) {
    // Keep the two-argument JVM constructor and trailing-lambda callers.
    internal constructor(fastGamesRoot: File, availableBytesProvider: () -> Long) :
        this(fastGamesRoot, availableBytesProvider, File(fastGamesRoot.absoluteFile.parentFile, "logs"))

    @JvmOverloads
    constructor(
        context: Context,
        fastGamesRoot: File = File(context.applicationContext.filesDir, "fast_games"),
        logsDir: File? = File(fastGamesRoot.absoluteFile.parentFile, "logs"),
    ) : this(
        fastGamesRoot = fastGamesRoot,
        availableBytesProvider = { queryAvailableBytes(fastGamesRoot) },
        logsDir = logsDir,
    )

    private val metaRoot = File(fastGamesRoot.absoluteFile.parentFile, "fast_game_meta")
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true; explicitNulls = false }
    private val dirMutexes = ConcurrentHashMap<String, Mutex>()
    private val owners = ConcurrentHashMap<String, String>()
    private val _states = MutableStateFlow<Map<String, FastGameStorageState>>(emptyMap())
    val states: StateFlow<Map<String, FastGameStorageState>> = _states.asStateFlow()

    private inner class Copy(val norm: String) {
        val source = File(norm)
        val key = computeDirKey(source)
        val dir = File(fastGamesRoot, key)
        val control = File(metaRoot, "$key.json")
        val lock get() = dirMutexes.computeIfAbsent(key) { Mutex() }
        val owner get() = owners[key]

        fun state(
            meta: FastGameMeta? = null,
            phase: FastGameCopyPhase = if (meta == null) FastGameCopyPhase.NOT_IMPORTED else FastGameCopyPhase.READY,
            sessionPhase: FastSessionPhase? = null,
            error: String? = meta?.lastSyncErrorZh,
        ) = FastGameStorageState(
            dirKey = key, externalDirPath = norm, fastDirPath = dir.absolutePath, phase = phase,
            totalBytes = meta?.totalBytes ?: 0, fileCount = meta?.fileCount ?: 0,
            copiedAtEpochMs = meta?.copiedAtEpochMs ?: 0, lastSyncedAtEpochMs = meta?.lastSyncedAtEpochMs ?: 0,
            lastSyncErrorZh = error, sessionPhase = sessionPhase, sessionDirty = meta?.sessionDirty == true,
            conflicts = meta?.conflicts.orEmpty(), skippedLargeFiles = meta?.skippedLargeFiles.orEmpty(),
            pendingRefreshFiles = meta?.pendingRefreshFiles.orEmpty(),
        )

        fun publish(state: FastGameStorageState?) {
            _states.update { if (state == null) it - norm else it + (norm to state) }
        }

        fun corrupt(reason: String = CORRUPT_WARNING) = state(phase = FastGameCopyPhase.CORRUPT, error = reason)

        fun refreshFailure(e: Exception): FastGameStorageState {
            if (logsDir != null) {
                LauncherLogger.error(logsDir, "FastStorage",
                    "Refresh/migrate failed for dirKey=$key: ${e.javaClass.simpleName}: ${e.message}", e)
            }
            val detail = e.message?.lineSequence()?.firstOrNull()?.take(120)
            return corrupt(when {
                detail == LEGACY_SOURCE_UNAVAILABLE -> LEGACY_SOURCE_UNAVAILABLE
                detail == CORRUPT_WARNING -> CORRUPT_WARNING
                detail.isNullOrBlank() -> "高速副本检查失败（${e.javaClass.simpleName}），已保留文件"
                else -> "高速副本检查失败：$detail"
            })
        }

        fun canResolve(meta: FastGameMeta): Boolean {
            val live = _states.value[norm]
            return live?.phase != FastGameCopyPhase.CORRUPT && meta.pendingRefreshFiles.isEmpty() &&
                if (owner == null) !meta.pending else live?.sessionPhase == FastSessionPhase.RUNNING
        }

        fun backups(allSuffixes: Boolean = false): List<File> {
            if (!fastGamesRoot.existsNoFollow()) return emptyList()
            return checkNotNull(fastGamesRoot.listFiles { file ->
                if (allSuffixes) file.name.removePrefix(".").startsWith("$key.bak")
                else BACKUP.matchEntire(file.name)?.groupValues?.get(1) == key
            }) { "无法读取高速空间备份目录" }.sortedBy { it.name }
        }

        fun load(): FastGameMeta? {
            check(!Files.isSymbolicLink(fastGamesRoot.toPath()) && !Files.isSymbolicLink(metaRoot.toPath())) {
                CORRUPT_WARNING
            }
            check(backups().isEmpty()) { "高速空间存在未合并的备份，请先导出救援存档" }
            if (!dir.existsNoFollow() && !control.existsNoFollow()) return null
            check(dir.isDirectoryNoFollow()) { CORRUPT_WARNING }
            if (!control.existsNoFollow()) migrateLegacy(this)
            return checkNotNull(readManaged(this)) { "高速副本清单或身份标记无效，已保留文件" }
        }

        fun refresh() {
            if (owner != null) return
            val snapshot = try {
                load()?.let { if (hasBrokenExecutable(dir, it)) corrupt("高速副本中的启动程序缺失或损坏") else state(it) }
            } catch (e: Exception) {
                refreshFailure(e)
            }
            publish(snapshot)
        }
    }

    private fun copyFor(path: String) = Copy(normalizeExternalPath(path))

    fun getFastGamesRoot(): File = fastGamesRoot
    fun isBusyForDir(externalDirPath: String): Boolean = copyFor(externalDirPath).let {
        it.owner != null || it.lock.isLocked || _states.value[it.norm]?.isBusy == true
    }
    fun getStateForDir(externalDirPath: String): FastGameStorageState? =
        _states.value[normalizeExternalPath(externalDirPath)]

    private suspend fun <T> operation(
        path: String,
        sessionId: String? = null,
        refreshOnExit: Boolean = true,
        block: suspend Copy.() -> T,
    ): Result<T> = withContext(Dispatchers.IO) {
        val copy = copyFor(path)
        if (!copy.lock.tryLock()) return@withContext Result.failure(IllegalStateException(BUSY))
        var failed = true
        try {
            check(copy.owner == sessionId) { BUSY }
            val result = copy.block()
            failed = false
            Result.success(result)
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            Result.failure(e)
        } finally {
            try {
                if (refreshOnExit && copy.owner == null && (failed || _states.value[copy.norm]?.isBusy == true)) {
                    copy.refresh()
                }
            } finally {
                copy.lock.unlock()
            }
        }
    }

    /**
     * Call before launching. Check both trees even after a clean exit: another device may have
     * updated or created a slot while the app was closed. A dirty restart requires an explicit sync.
     */
    suspend fun acquireSessionOccupancy(externalDirPath: String, sessionId: String): Boolean {
        require(sessionId.isNotBlank())
        var acquired: Copy? = null
        try {
            return operation(externalDirPath) {
                val meta = prepareForWrite()
                owners[key] = sessionId
                acquired = this
                publish(state(meta, sessionPhase = FastSessionPhase.RUNNING))
            }.isSuccess
        } catch (ce: CancellationException) {
            // withContext can discard its result during dispatch back to a cancelled caller.
            acquired?.let { abortSessionOccupancy(it.norm, sessionId) }
            throw ce
        }
    }

    /** Only for a cancelled launch before process creation. Never clear an exit job's dirty bit. */
    suspend fun abortSessionOccupancy(externalDirPath: String, sessionId: String): Boolean =
        withContext(NonCancellable + Dispatchers.IO) {
            val copy = copyFor(externalDirPath)
            copy.lock.withLock {
                val live = _states.value[copy.norm]
                if (copy.owner != sessionId || live?.sessionPhase != FastSessionPhase.RUNNING) return@withLock false
                try {
                    val meta = copy.load() ?: return@withLock true
                    // A late abort must not bless any new or edited slot, even at identical size and mtime.
                    val ctx = currentCoroutineContext()
                    val buffer = ByteArray(COPY_BUFFER_BYTES)
                    val unchanged = scan(copy.dir, ctx).files.all { (rel, stamp) ->
                        val base = meta.baselineFiles[rel] ?: return@all false
                        stamp.size == base.size && stamp.mtime == base.mtimeMs &&
                            (base.commonSha256 == null ||
                                transfer(RuntimeSavePaths.resolve(copy.dir, rel), stamp, ctx, buffer) == base.commonSha256)
                    }
                    if (!unchanged || meta.conflicts.isNotEmpty() || meta.skippedLargeFiles.isNotEmpty() ||
                        meta.lastSyncErrorZh != null
                    ) return@withLock false
                    writeMeta(copy, meta.copy(sessionDirty = false))
                    true
                } catch (_: Exception) {
                    false // The durable dirty marker remains available for explicit recovery.
                } finally {
                    owners.remove(copy.key, sessionId)
                    copy.refresh()
                }
            }
        }

    /** The owner remains held while the exit job is queued, including for external-only sessions. */
    fun markSessionPendingSync(externalDirPath: String, sessionId: String): Boolean {
        val copy = copyFor(externalDirPath)
        if (!copy.lock.tryLock()) return false
        return try {
            if (copy.owner != sessionId) return false
            _states.update { states ->
                states[copy.norm]?.let { states + (copy.norm to it.copy(sessionPhase = FastSessionPhase.PENDING_SYNC)) }
                    ?: states
            }
            true
        } finally {
            copy.lock.unlock()
        }
    }

    /** Call in the exit job's finally block. Never clears sessionDirty on a failed/cancelled exit. */
    suspend fun releaseSessionOccupancy(externalDirPath: String, sessionId: String): Boolean =
        withContext(NonCancellable + Dispatchers.IO) {
            val copy = copyFor(externalDirPath)
            // A concurrent status read or the tail of the exit job must not strand the owner.
            copy.lock.withLock {
                if (!owners.remove(copy.key, sessionId)) return@withLock false
                val live = _states.value[copy.norm]
                copy.publish(live?.takeUnless { it.phase == FastGameCopyPhase.NOT_IMPORTED }?.copy(sessionPhase = null))
                true
            }
        }

    private suspend fun Copy.prepareForWrite(): FastGameMeta? {
        val meta = load() ?: return null
        check(!meta.pending) { meta.lastSyncErrorZh ?: DIRTY_WARNING }
        check(!hasBrokenExecutable(dir, meta)) { CORRUPT_WARNING }
        val refreshed = reconcile(meta, refreshInternal = true)
        ensureComplete(refreshed.result)
        return refreshed.meta
    }

    /** Save imports share the directory lock with launches and report incomplete writeback. */
    suspend fun <T> withDirLockAndOptionalSync(
        externalDirPath: String,
        block: suspend (readyFastDir: File?) -> T,
    ): T = operation(externalDirPath) {
        val meta = prepareForWrite()
        publish(state(meta, phase = FastGameCopyPhase.SYNCING))
        val result = block(if (meta != null) dir else null)
        if (meta != null) ensureComplete(reconcile(meta).result)
        result
    }.getOrThrow()

    fun resolveReadyFastDir(externalDirPath: String): File? {
        val copy = copyFor(externalDirPath)
        if (!copy.lock.tryLock()) return null
        return try {
            val meta = copy.load() ?: return null
            copy.dir.takeIf { copy.canResolve(meta) }
        } catch (e: Exception) {
            if (copy.owner == null) copy.publish(copy.refreshFailure(e))
            null
        } finally {
            copy.lock.unlock()
        }
    }

    /** Launch readiness is stricter than read-only rescue of pending saves. Never guess on lock failure. */
    fun resolveSaveSourceDir(externalDirPath: String): File {
        val copy = copyFor(externalDirPath)
        check(copy.lock.tryLock()) { BUSY }
        try {
            check(_states.value[copy.norm]?.phase != FastGameCopyPhase.CORRUPT)
            val meta = copy.load() ?: return copy.source
            check(copy.dir.canRead() && !hasBrokenExecutable(copy.dir, meta))
            // A clean copy with only external edits is waiting to be refreshed on next launch.
            return if (!meta.pending && meta.pendingRefreshFiles.isNotEmpty()) copy.source else copy.dir
        } catch (e: Exception) {
            if (copy.owner == null && _states.value[copy.norm]?.phase != FastGameCopyPhase.CORRUPT) {
                copy.publish(copy.refreshFailure(e))
            }
            throw IllegalStateException("高速副本损坏，请先使用救援导出保留存档", e)
        } finally {
            copy.lock.unlock()
        }
    }

    fun resolveReadyExecutable(externalDirPath: String, relativeExePath: String): Pair<File, File>? {
        val copy = copyFor(externalDirPath)
        if (!copy.lock.tryLock()) return null
        return try {
            val meta = copy.load() ?: return null
            if (!copy.canResolve(meta)) return null
            val rel = relativeExePath.replace('\\', '/')
            val portable = RuntimeSavePaths.portable(rel)
            val name = if (rel in meta.baselineFiles) rel else meta.baselineFiles.keys.firstOrNull {
                RuntimeSavePaths.portable(it) == portable
            } ?: return null
            val exe = RuntimeSavePaths.resolve(copy.dir, name)
            if (!exe.isRegular() || exe.length() <= 0 || exe.length() != meta.baselineFiles.getValue(name).size) {
                if (copy.owner == null) copy.publish(copy.corrupt())
                null
            } else copy.dir to exe
        } catch (e: Exception) {
            if (copy.owner == null) copy.publish(copy.refreshFailure(e))
            null
        } finally {
            copy.lock.unlock()
        }
    }

    private fun hasBrokenExecutable(dir: File, meta: FastGameMeta): Boolean =
        meta.baselineFiles.any { (name, info) ->
            name.endsWith(".exe", true) && runCatching {
                val file = RuntimeSavePaths.resolve(dir, name)
                !file.isRegular() || file.length() == 0L || file.length() != info.size
            }.getOrDefault(true)
        }

    fun refreshKnownExternalDirs(externalDirPaths: Collection<String>) {
        for (path in externalDirPaths) {
            val copy = copyFor(path)
            if (!copy.lock.tryLock()) continue
            try {
                copy.refresh()
            } finally {
                copy.lock.unlock()
            }
        }
    }

    /** Only reclaim our staging names. A backup may contain the sole surviving copy of a save. */
    fun cleanupOrphanStagingAndRefresh(): Int {
        ensureRoots()
        var removed = 0
        val keys = mutableSetOf<String>()
        for (file in fastGamesRoot.listFiles().orEmpty()) {
            val stagingKey = STAGING.matchEntire(file.name)?.groupValues?.get(1)
            if (stagingKey != null) {
                val lock = dirMutexes.computeIfAbsent(stagingKey) { Mutex() }
                if (!lock.tryLock()) continue
                try {
                    if (runCatching { ArchiveExtractor.deleteRecursivelyNoFollow(file) }.isSuccess) removed++
                } finally {
                    lock.unlock()
                }
            } else if (DIR_KEY.matches(file.name)) keys += file.name
            else BACKUP.matchEntire(file.name)?.let { keys += it.groupValues[1] }
        }
        for (file in metaRoot.listFiles().orEmpty()) {
            if (file.extension == "json" && DIR_KEY.matches(file.nameWithoutExtension)) keys += file.nameWithoutExtension
        }
        for (key in keys) {
            val lock = dirMutexes.computeIfAbsent(key) { Mutex() }
            if (!lock.tryLock()) continue
            try {
                if (owners.containsKey(key)) continue
                val dir = File(fastGamesRoot, key)
                val control = File(metaRoot, "$key.json")
                val raw = if (control.existsNoFollow()) readJson(control) else if (dir.isDirectoryNoFollow()) {
                    readJson(File(dir, LEGACY_META_FILENAME))
                } else null
                val norm = raw?.sourceDirPath?.takeIf { raw.dirKey == key && File(it).isAbsolute }
                    ?.let(::normalizeExternalPath)?.takeIf { computeDirKey(File(it)) == key }
                    ?: _states.value.values.firstOrNull { it.dirKey == key }?.externalDirPath ?: continue
                val copy = Copy(norm)
                // Only a generation paired with this external manifest can be restored by rename.
                // Never guess between multiple backups or use a writable v1 manifest as authority.
                if (!dir.existsNoFollow()) {
                    val backup = copy.backups().singleOrNull()
                    if (backup != null && readManaged(copy, backup) != null) {
                        runCatching { moveDirectory(backup, dir) }
                    }
                }
                copy.refresh()
            } finally {
                lock.unlock()
            }
        }
        return removed
    }

    private fun ensureRoots() {
        for (root in listOf(fastGamesRoot, metaRoot)) {
            check(!Files.isSymbolicLink(root.toPath())) { CORRUPT_WARNING }
            Files.createDirectories(root.toPath())
            check(root.isDirectoryNoFollow())
        }
    }

    private data class Stamp(val size: Long, val mtime: Long) {
        constructor(attrs: BasicFileAttributes) : this(attrs.size(), attrs.lastModifiedTime().toMillis())

        fun matches(file: File): Boolean = readStamp(file) == this
    }

    private class Tree {
        val files = linkedMapOf<String, Stamp>()
        val directories = mutableListOf<String>()
    }

    private class Names {
        private val seen = HashMap<String, String>()
        fun add(relative: String, directory: Boolean) {
            val spelling = if (directory) "$relative/" else relative
            val existing = seen.putIfAbsent(RuntimeSavePaths.portable(relative), spelling)
            require(existing == null || existing == spelling) { "存档路径大小写或规范化后重名：$existing、$spelling" }
        }

        fun hasCaseDifferences(other: Names) = seen.any { (key, spelling) ->
            other.seen[key]?.let { it != spelling && it.equals(spelling, ignoreCase = true) } == true
        }

        // Keep each volume's actual spelling, including the parent of a newly created slot.
        fun spellingFor(relative: String): String {
            val found = seen[RuntimeSavePaths.portable(relative)]?.removeSuffix("/")
            if (found != null) {
                require(found.equals(relative, ignoreCase = true)) { "存档路径规范化后重名：$found、$relative" }
                return found
            }
            if ('/' !in relative) return relative
            return spellingFor(relative.substringBeforeLast('/')) + "/" + relative.substringAfterLast('/')
        }
    }

    private fun scan(
        dir: File,
        ctx: CoroutineContext,
        names: Names = Names(),
        importing: Boolean = false,
        recovering: Boolean = false,
        migrating: Boolean = false,
    ): Tree {
        check(dir.isDirectoryNoFollow() && dir.canRead()) { "目录不存在或无法读取：${dir.name}" }
        val tree = Tree()
        val root = dir.toPath()
        var budget = 1024L
        Files.walkFileTree(root, object : SimpleFileVisitor<Path>() {
            override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
                ctx.ensureActive()
                if (dir == root) return FileVisitResult.CONTINUE
                val rel = root.relativize(dir).toString()
                if (RuntimeSavePaths.isControl(rel)) return FileVisitResult.SKIP_SUBTREE
                if (!recovering) {
                    RuntimeSavePaths.checkRelative(rel)
                    names.add(rel, true)
                    tree.directories.add(rel)
                }
                return FileVisitResult.CONTINUE
            }

            override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                ctx.ensureActive()
                val rel = root.relativize(file).toString()
                if (attrs.isSymbolicLink) {
                    if (!importing && !recovering && !shouldIgnoreForSync(rel)) names.add(rel, true)
                    return FileVisitResult.CONTINUE
                }
                if (!attrs.isRegularFile || RuntimeSavePaths.isControl(rel)) return FileVisitResult.CONTINUE
                // The old copy may contain transient renderer logs and caches with nonportable names.
                if ((!importing || migrating && !RuntimeSavePaths.isProtected(rel)) && shouldIgnoreForSync(rel)) {
                    return FileVisitResult.CONTINUE
                }
                if (!recovering) {
                    RuntimeSavePaths.checkRelative(rel)
                    names.add(rel, false)
                } else {
                    // Rescue even duplicate portable spellings, but never put an unsafe path in a ZIP.
                    require(rel.split('/').none { it.isEmpty() || it == "." || it == ".." || '\\' in it || ':' in it })
                }
                val stamp = Stamp(attrs)
                if (importing) {
                    // JSON punctuation + decimal size and mtime + optional digest, in UTF-8 bytes.
                    budget += rel.toByteArray().size + 22 + stamp.size.toString().length +
                        stamp.mtime.toString().length + if (needsDigest(rel, stamp.size)) 82 else 0
                    require(budget <= MAX_META_BYTES) { META_TOO_LARGE }
                }
                tree.files[rel] = stamp
                return FileVisitResult.CONTINUE
            }
        })
        return tree
    }

    suspend fun importToFastStorage(
        externalDirPath: String,
        sessionActiveCheck: () -> Boolean,
        onProgress: (FastGameCopyProgress) -> Unit = {},
    ): Result<FastGameStorageState> = operation(externalDirPath) {
        check(!sessionActiveCheck()) { BUSY }
        ensureRoots()
        for (root in listOf(fastGamesRoot, metaRoot)) {
            val managed = root.canonicalFile.toPath()
            require(!source.toPath().startsWith(managed) && !managed.startsWith(source.toPath())) {
                "原游戏目录与受管空间重叠"
            }
        }
        load()?.let { previous ->
            check(!previous.pending && !hasBrokenExecutable(dir, previous)) { DIRTY_WARNING }
            ensureComplete(reconcile(previous).result)
        }
        val copying = state(phase = FastGameCopyPhase.COPYING)
        publish(copying)
        val ctx = currentCoroutineContext()
        val tree = scan(source, ctx, importing = true)
        require(tree.files.isNotEmpty()) { "游戏目录内没有可复制的文件" }
        val total = tree.files.values.fold(0L) { sum, entry -> Math.addExact(sum, entry.size) }
        val required = Math.addExact(total, computeRequiredSafetyMarginBytes(total))
        val available = availableBytesProvider()
        check(available >= required) {
            "内部存储可用空间不足，需要 ${formatByteSizeZh(required)}（含安全余量），当前剩余 ${formatByteSizeZh(available)}"
        }

        val staging = Files.createTempDirectory(fastGamesRoot.toPath(), ".$key.staging_").toFile()
        try {
            val entries = linkedMapOf<String, FastGameMetaEntry>()
            val buffer = ByteArray(COPY_BUFFER_BYTES)
            var bytes = 0L
            var emitted = 0L
            fun progress(name: String) {
                val p = FastGameCopyProgress(bytes, total, entries.size, tree.files.size, name)
                publish(copying.copy(totalBytes = total, fileCount = tree.files.size, progress = p))
                onProgress(p)
                ctx.ensureActive()
                emitted = bytes
            }
            progress(tree.files.keys.first())
            for (rel in tree.directories) {
                ctx.ensureActive()
                Files.createDirectory(File(staging, rel).toPath())
            }
            for ((rel, stamp) in tree.files) {
                ctx.ensureActive()
                val from = RuntimeSavePaths.resolve(source, rel)
                val to = RuntimeSavePaths.resolve(staging, rel)
                val hash = Files.newOutputStream(to.toPath(), CREATE_NEW).buffered().use { out ->
                    transfer(from, stamp, ctx, buffer, out, needsDigest(rel, stamp.size)) { n ->
                        bytes += n
                        if (bytes - emitted >= PROGRESS_EMIT_INTERVAL_BYTES) progress(rel)
                    }
                }
                to.setLastModified(stamp.mtime)
                val written = readStamp(to)
                check(written.size == stamp.size) { "高速副本长度校验失败：$rel" }
                entries[rel] = common(written, stamp, hash)
            }
            progress(tree.files.keys.last())
            check(!sessionActiveCheck()) { BUSY }
            // Includes changes to earlier files while a later archive was being copied.
            for ((rel, stamp) in tree.files) {
                ctx.ensureActive()
                check(stamp.matches(RuntimeSavePaths.resolve(source, rel))) { "复制期间原文件发生变化：$rel" }
            }
            val now = System.currentTimeMillis()
            val meta = FastGameMeta(
                schemaVersion = SCHEMA, dirKey = key, sourceDirPath = norm, totalBytes = bytes,
                fileCount = entries.size, copiedAtEpochMs = now, lastSyncedAtEpochMs = now,
                generation = UUID.randomUUID().toString(), baselineFiles = entries,
            )
            writeIdentity(staging, meta)
            val pending = stageMeta(this, meta)
            try {
                ctx.ensureActive()
                check(!sessionActiveCheck()) { BUSY }
                commitImport(this, staging, pending)
            } finally {
                Files.deleteIfExists(pending.toPath())
            }
            state(meta).also { publish(it) }
        } finally {
            if (staging.existsNoFollow()) ArchiveExtractor.deleteRecursivelyNoFollow(staging)
        }
    }

    private fun commitImport(copy: Copy, staging: File, pending: File) {
        val backup = if (copy.dir.existsNoFollow()) File(fastGamesRoot, ".${copy.key}.bak_${UUID.randomUUID()}") else null
        if (backup != null) moveDirectory(copy.dir, backup)
        try {
            moveDirectory(staging, copy.dir)
            try {
                replace(pending, copy.control)
            } catch (e: Exception) {
                moveDirectory(copy.dir, staging)
                throw e
            }
        } catch (e: Exception) {
            if (backup != null && !copy.dir.existsNoFollow()) moveDirectory(backup, copy.dir)
            throw e
        }
        // Only the known, pre-synced generation from this operation is eligible for deletion.
        if (backup != null) ArchiveExtractor.deleteRecursivelyNoFollow(backup)
    }

    private fun moveDirectory(from: File, to: File) {
        check(!to.existsNoFollow())
        try {
            Files.move(from.toPath(), to.toPath(), StandardCopyOption.ATOMIC_MOVE)
        } catch (_: AtomicMoveNotSupportedException) {
            check(from.renameTo(to)) { "高速目录切换失败" }
        }
    }

    private fun replace(from: File, to: File) {
        try {
            Files.move(from.toPath(), to.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } catch (_: AtomicMoveNotSupportedException) {
            // Both paths are siblings. Never unlink the original to work around a failed rename.
            check(from.renameTo(to)) { "无法原子替换：${to.name}" }
        }
    }

    private fun transfer(
        from: File,
        expected: Stamp,
        ctx: CoroutineContext,
        buffer: ByteArray,
        out: OutputStream? = null,
        hash: Boolean = true,
        onBytes: ((Int) -> Unit)? = null,
    ): String? {
        check(expected.matches(from)) { "源文件发生变化：${from.name}" }
        val digest = if (hash) MessageDigest.getInstance("SHA-256") else null
        var count = 0L
        Files.newInputStream(from.toPath(), NOFOLLOW_LINKS).use { input ->
            while (true) {
                ctx.ensureActive()
                val n = input.read(buffer)
                if (n < 0) break
                count += n
                check(count <= expected.size) { "读取时源文件变长：${from.name}" }
                out?.write(buffer, 0, n)
                digest?.update(buffer, 0, n)
                onBytes?.invoke(n)
            }
        }
        check(count == expected.size && expected.matches(from)) { "读取时源文件发生变化：${from.name}" }
        return digest?.digest()?.toHex()
    }

    // A generation receipt detects a crash between the directory swap and manifest rename.
    // It contains no baseline, never determines the target, and is never followed as a link.
    private fun receipt(meta: FastGameMeta) = "${meta.generation}\n${meta.sourceDirPath}\n"
    private fun writeIdentity(dir: File, meta: FastGameMeta) {
        ArchiveExtractor.safeWriteTextNoFollow(dir, File(dir, META_FILENAME), receipt(meta))
    }

    private fun readManaged(copy: Copy, dir: File = copy.dir): FastGameMeta? = runCatching {
        if (!dir.isDirectoryNoFollow() || !metaRoot.isDirectoryNoFollow() ||
            Files.isSymbolicLink(fastGamesRoot.toPath())
        ) return null
        val meta = readJson(copy.control) ?: return null
        if (meta.schemaVersion != SCHEMA || meta.dirKey != copy.key || meta.sourceDirPath != copy.norm ||
            meta.generation.isEmpty() || meta.fileCount != meta.baselineFiles.size || meta.totalBytes < 0
        ) return null
        val id = File(dir, META_FILENAME)
        val expected = receipt(meta).toByteArray()
        if (!id.isRegular() || id.length() != expected.size.toLong() ||
            !Files.newInputStream(id.toPath(), NOFOLLOW_LINKS).use { it.readBytes() }.contentEquals(expected)
        ) return null
        for ((rel, value) in meta.baselineFiles) {
            RuntimeSavePaths.checkRelative(rel)
            if (value.size < 0 || RuntimeSavePaths.isControl(rel) ||
                (value.commonSha256 != null && !SHA256.matches(value.commonSha256))
            ) return null
        }
        meta
    }.getOrNull()

    private fun readJson(file: File): FastGameMeta? {
        if (!file.isRegular() || file.length() !in 1..MAX_META_BYTES) return null
        return runCatching {
            Files.newInputStream(file.toPath(), NOFOLLOW_LINKS).bufferedReader().use {
                json.decodeFromString<FastGameMeta>(it.readText())
            }
        }.getOrNull()
    }

    /**
     * v1 was writable by the game. Trust neither its file list nor hashes. Rebuild from real files.
     * A divergent v1 pair has no proven ancestor and must be presented for manual selection.
     */
    private fun migrateLegacy(copy: Copy) {
        ensureRoots()
        val legacy = File(copy.dir, LEGACY_META_FILENAME)
        check(!File(copy.dir, META_FILENAME).existsNoFollow()) { CORRUPT_WARNING }
        val old = checkNotNull(readJson(legacy)) { "旧版高速副本清单缺失或无法读取" }
        check(old.schemaVersion == 1 && old.dirKey == copy.key && normalizeExternalPath(old.sourceDirPath) == copy.norm) {
            "旧版高速副本清单与原游戏目录不匹配"
        }
        check(copy.source.isDirectoryNoFollow() && copy.source.canRead()) { LEGACY_SOURCE_UNAVAILABLE }
        val ctx = kotlin.coroutines.EmptyCoroutineContext
        // v1 copied from a case-insensitive volume. Check collisions within each tree independently.
        val insideNames = Names()
        val outsideNames = Names()
        val inside = scan(copy.dir, ctx, insideNames, importing = true, migrating = true)
        val outside = try {
            scan(copy.source, ctx, outsideNames)
        } catch (e: java.nio.file.AccessDeniedException) {
            throw IllegalStateException(LEGACY_SOURCE_UNAVAILABLE, e)
        }
        val baseline = linkedMapOf<String, FastGameMetaEntry>()
        val conflicts = mutableListOf<FastSaveConflict>()
        val buffer = ByteArray(COPY_BUFFER_BYTES)
        for ((rel, local) in inside.files) {
            if (shouldIgnoreForSync(rel)) {
                baseline[rel] = FastGameMetaEntry(local.size, local.mtime)
                continue
            }
            val externalRel = outsideNames.spellingFor(rel)
            val other = outside.files[externalRel] ?: continue
            if (local == other && !needsDigest(rel, local.size)) {
                baseline[rel] = FastGameMetaEntry(local.size, local.mtime)
                continue
            }
            val a = transfer(RuntimeSavePaths.resolve(copy.dir, rel), local, ctx, buffer)!!
            val b = transfer(RuntimeSavePaths.resolve(copy.source, externalRel), other, ctx, buffer)!!
            if (a != b) conflicts += conflict(rel, local, a, other, b)
            else baseline[rel] = common(local, other, a.takeIf { needsDigest(rel, local.size) })
        }
        val dirty = old.sessionDirty || !old.lastSyncErrorZh.isNullOrBlank() || conflicts.isNotEmpty() ||
            inside.files.keys.any { it !in baseline }
        val meta = FastGameMeta(
            schemaVersion = SCHEMA, dirKey = copy.key, sourceDirPath = copy.norm,
            totalBytes = baseline.values.sumOf { it.size }, fileCount = baseline.size, copiedAtEpochMs = old.copiedAtEpochMs,
            generation = UUID.randomUUID().toString(), baselineFiles = baseline, conflicts = conflicts,
            sessionDirty = dirty, lastSyncErrorZh = if (dirty) DIRTY_WARNING else null,
            legacyCaseDifferences = insideNames.hasCaseDifferences(outsideNames),
            pendingRefreshFiles = outside.files.keys.filterNot { insideNames.spellingFor(it) in inside.files },
        )
        val pending = stageMeta(copy, meta)
        try {
            writeIdentity(copy.dir, meta)
            try {
                replace(pending, copy.control)
            } catch (e: Exception) {
                Files.deleteIfExists(File(copy.dir, META_FILENAME).toPath())
                throw e
            }
            check(readManaged(copy) == meta)
            Files.deleteIfExists(legacy.toPath())
        } finally {
            Files.deleteIfExists(pending.toPath())
        }
    }

    private fun stageMeta(copy: Copy, meta: FastGameMeta): File {
        check(meta.dirKey == copy.key && copy.norm == meta.sourceDirPath && metaRoot.isDirectoryNoFollow())
        check(!Files.isSymbolicLink(copy.control.toPath()))
        val bytes = json.encodeToString(meta).toByteArray()
        require(bytes.size <= MAX_META_BYTES) { META_TOO_LARGE }
        val temp = Files.createTempFile(metaRoot.toPath(), ".${copy.key}-", ".tmp").toFile()
        try {
            FileOutputStream(temp).use { out ->
                out.write(bytes)
                out.fd.sync()
            }
            check(temp.readBytes().contentEquals(bytes)) { "高速清单回读校验失败" }
            return temp
        } catch (e: Exception) {
            Files.deleteIfExists(temp.toPath())
            throw e
        }
    }

    private fun writeMeta(copy: Copy, meta: FastGameMeta) {
        val temp = stageMeta(copy, meta)
        try {
            replace(temp, copy.control)
        } finally {
            Files.deleteIfExists(temp.toPath())
        }
    }

    private fun common(inside: Stamp, outside: Stamp, sha256: String?) =
        FastGameMetaEntry(inside.size, inside.mtime, sha256, outside.mtime.takeIf { it != inside.mtime })

    private fun conflict(path: String, inside: Stamp, a: String, outside: Stamp, b: String) =
        FastSaveConflict(path, inside.size, inside.mtime, a, outside.size, outside.mtime, b)

    private data class Sync(val meta: FastGameMeta, val result: FastSaveSyncResult)

    private fun ensureComplete(result: FastSaveSyncResult) {
        if (result.hasPendingIssues) throw FastSavePendingException(result)
    }

    suspend fun syncModifiedFilesBackToExternal(
        externalDirPath: String,
        includeLargeFiles: Boolean = false,
        sessionId: String? = null,
    ): Result<FastSaveSyncResult> = operation(externalDirPath, sessionId) {
        val meta = load() ?: return@operation FastSaveSyncResult(0, 0L)
        reconcile(meta, includeLarge = includeLargeFiles).result
    }

    /** Recheck both hashes before acting on a dialog. A stale selection never authorizes a new pair. */
    suspend fun resolveConflict(
        externalDirPath: String,
        relPath: String,
        keepInternal: Boolean,
    ): Result<FastSaveSyncResult> = operation(externalDirPath) {
        RuntimeSavePaths.checkRelative(relPath)
        require(!shouldIgnoreForSync(relPath))
        val meta = checkNotNull(load()) { CORRUPT_WARNING }
        val expected = checkNotNull(meta.conflicts.singleOrNull { it.relPath == relPath }) { "该存档没有待处理冲突" }
        reconcile(meta, resolution = expected to keepInternal).result
    }

    /**
     * No implicit propagation of deletions. A sole surviving copy is preserved. Only explicit
     * entry preparation pulls from external storage, so an exit never overwrites an external edit.
     */
    private suspend fun Copy.reconcile(
        original: FastGameMeta,
        refreshInternal: Boolean = false,
        includeLarge: Boolean = false,
        resolution: Pair<FastSaveConflict, Boolean>? = null,
        releasing: Boolean = false,
    ): Sync {
        val ctx = currentCoroutineContext()
        val baseline = LinkedHashMap(original.baselineFiles)
        val skipped = mutableListOf<String>()
        val conflicts = mutableListOf<FastSaveConflict>()
        val refresh = mutableListOf<String>()
        var count = 0
        var bytes = 0L
        val session = if (owner == null) null else FastSessionPhase.PENDING_SYNC
        val phase = if (releasing) FastGameCopyPhase.RELEASING else FastGameCopyPhase.SYNCING
        publish(state(original, phase, session?.let { FastSessionPhase.SYNCING }))
        try {
            check(source.isDirectoryNoFollow() && source.canRead()) { "原外部目录不可访问，请检查存储权限" }
            val names = Names()
            val internal = scan(dir, ctx, names)
            val outsideNames = if (original.legacyCaseDifferences) Names() else names
            val external = scan(source, ctx, outsideNames)
            val buffer = ByteArray(COPY_BUFFER_BYTES)
            val paths = linkedSetOf<String>()
            resolution?.let { paths += it.first.relPath }
            paths.addAll(original.conflicts.map { it.relPath })
            paths += internal.files.keys
            if (original.legacyCaseDifferences) external.files.keys.mapTo(paths, names::spellingFor)
            else paths += external.files.keys
            val unresolved = original.conflicts.mapTo(hashSetOf()) { it.relPath }
            for (rel in paths) {
                ctx.ensureActive()
                val local = internal.files[rel]
                val externalRel = if (original.legacyCaseDifferences) outsideNames.spellingFor(rel) else rel
                val other = external.files[externalRel]
                val base = baseline[rel]
                val choice = resolution?.takeIf { it.first.relPath == rel }
                if (rel in unresolved) check(local != null && other != null) { STALE_CONFLICT }
                if (local == null && !refreshInternal) {
                    refresh += rel
                    continue
                }
                // Only genuinely large, unrecognized resources are stat-filtered. Never use
                // length or timestamp equality to skip a save with a common digest.
                val localUnchanged = base != null && local != null && base.size == local.size && base.mtimeMs == local.mtime
                val otherUnchanged = base != null && other != null && base.size == other.size &&
                    (base.externalMtimeMs ?: base.mtimeMs) == other.mtime
                if (rel !in unresolved && base?.commonSha256 == null && localUnchanged && otherUnchanged) continue
                if (choice == null && local != null && local.size > MAX_SYNC_FILE_BYTES && !includeLarge &&
                    other == null && base == null
                ) {
                    skipped += rel
                    continue
                }

                val inside = RuntimeSavePaths.resolve(dir, rel)
                val outside = RuntimeSavePaths.resolve(source, externalRel)
                val a = local?.let { transfer(inside, it, ctx, buffer)!! }
                val b = other?.let { transfer(outside, it, ctx, buffer)!! }
                if (choice != null) check(choice.first == conflict(rel, local!!, a!!, other!!, b!!)) { STALE_CONFLICT }
                if (a != null && a == b) {
                    val digest = a.takeIf { base?.commonSha256 != null || needsDigest(rel, local!!.size) }
                    baseline[rel] = common(local!!, other!!, digest)
                    continue
                }
                val commonHash = base?.commonSha256
                val internalChanged = if (commonHash != null) a != commonHash else !localUnchanged
                val externalChanged = if (commonHash != null) b != commonHash else !otherUnchanged
                val writeToExternal = when {
                    choice != null -> choice.second
                    local == null -> false
                    other == null -> true
                    rel in unresolved || (internalChanged && externalChanged) -> {
                        conflicts += conflict(rel, local, a!!, other, b!!)
                        continue
                    }
                    else -> internalChanged
                }
                if (writeToExternal) {
                    checkNotNull(local)
                    if (!includeLarge && choice == null && local.size > MAX_SYNC_FILE_BYTES) {
                        skipped += rel
                        continue
                    }
                    val written = copyVerified(dir, source, rel, externalRel, local, a!!, other, b, ctx, buffer)
                    baseline[rel] = common(local, written, a)
                    count++
                    bytes += local.size
                } else if (refreshInternal || choice != null) {
                    checkNotNull(other)
                    val written = copyVerified(source, dir, externalRel, rel, other, b!!, local, a, ctx, buffer)
                    // An updated resource can be several GB. Refresh it once, then resume stat filtering.
                    baseline[rel] = common(written, other, b.takeIf {
                        base?.commonSha256 != null || needsDigest(rel, other.size)
                    })
                    if (choice != null) {
                        count++
                        bytes += other.size
                    }
                } else {
                    refresh += rel
                }
            }
            ctx.ensureActive()
            val result = FastSaveSyncResult(count, bytes, skipped.sorted(), conflicts.sortedBy { it.relPath }, refresh.sorted())
            val complete = !result.hasPendingIssues
            val updated = original.copy(
                totalBytes = baseline.values.sumOf { it.size }, fileCount = baseline.size, baselineFiles = baseline,
                lastSyncErrorZh = if (complete) null else FastSavePendingException(result).message,
                lastSyncedAtEpochMs = if (complete) System.currentTimeMillis() else original.lastSyncedAtEpochMs,
                // Preparing a writable session and publishing its new baseline are one durable change.
                sessionDirty = refreshInternal || !complete, conflicts = result.conflicts, skippedLargeFiles = result.skippedLargeFiles,
                pendingRefreshFiles = result.pendingRefreshFiles,
            )
            writeMeta(this, updated)
            publish(state(updated, if (releasing || (refreshInternal && complete)) phase else FastGameCopyPhase.READY, session))
            return Sync(updated, result)
        } catch (e: Exception) {
            if (refreshInternal && e is CancellationException) {
                // No writer received the prepared directory. A retry will recheck both trees.
                publish(state(original))
                throw e
            }
            // The original baseline is still safe: on retry, successfully replaced pairs compare equal.
            val message = if (e is CancellationException) DIRTY_WARNING else e.message ?: "存档同步失败"
            val failed = original.copy(sessionDirty = true, lastSyncErrorZh = message)
            val persisted = runCatching { writeMeta(this, failed) }.isSuccess
            publish(state(failed, sessionPhase = session, error = if (persisted) message else "$message（清单写入失败）"))
            throw e
        }
    }

    private fun copyVerified(
        fromRoot: File,
        toRoot: File,
        rel: String,
        targetRel: String,
        from: Stamp,
        hash: String,
        old: Stamp?,
        oldHash: String?,
        ctx: CoroutineContext,
        buffer: ByteArray,
    ): Stamp {
        val src = RuntimeSavePaths.resolve(fromRoot, rel)
        val dest = RuntimeSavePaths.resolve(toRoot, targetRel)
        val parent = checkNotNull(dest.parentFile)
        ArchiveExtractor.createDirectoriesNoFollow(toRoot, parent)
        val temp = Files.createTempFile(parent.toPath(), ".shiori_tmp_", ".tmp").toFile()
        try {
            FileOutputStream(temp).use { out ->
                check(transfer(src, from, ctx, buffer, out) == hash) { "复制时存档发生变化：$rel" }
                out.fd.sync()
            }
            temp.setLastModified(from.mtime)
            // A device import may have landed while the large temporary file was streaming.
            RuntimeSavePaths.resolve(toRoot, targetRel)
            if (old == null) check(!dest.existsNoFollow()) { STALE_CONFLICT }
            else check(transfer(dest, old, ctx, buffer) == oldHash) { STALE_CONFLICT }
            check(from.matches(src)) { STALE_CONFLICT }
            ctx.ensureActive()
            replace(temp, dest)
            val written = readStamp(dest)
            check(written.size == from.size && transfer(dest, written, ctx, buffer) == hash) { "目标存档校验失败：$rel" }
            return written
        } finally {
            Files.deleteIfExists(temp.toPath())
        }
    }

    suspend fun releaseFastCopy(
        externalDirPath: String,
        sessionActiveCheck: () -> Boolean,
        deleteRunner: suspend (deleteAction: suspend () -> Unit) -> Unit = { it() },
    ): Result<FastSaveSyncResult> = operation(externalDirPath) {
        release(sessionActiveCheck, deleteRunner, null)
    }

    suspend fun exportLargeSavesToZip(
        externalDirPath: String,
        outputZip: File,
        sessionActiveCheck: () -> Boolean,
    ): Result<LargeSaveExport> = operation(externalDirPath) {
        exportAtomically(outputZip) { temp ->
            exportLarge({ temp.outputStream() }, { temp.inputStream() }, sessionActiveCheck)
        }
    }

    suspend fun exportLargeSavesToStream(
        externalDirPath: String,
        outputStreamProvider: () -> OutputStream,
        verifyStreamProvider: (() -> InputStream)? = null,
        sessionActiveCheck: () -> Boolean,
    ): Result<LargeSaveExport> = operation(externalDirPath) {
        exportLarge(outputStreamProvider, verifyStreamProvider, sessionActiveCheck)
    }

    private suspend fun Copy.exportLarge(
        output: () -> OutputStream,
        readBack: (() -> InputStream)?,
        sessionActiveCheck: () -> Boolean,
    ): LargeSaveExport {
        check(!sessionActiveCheck()) { BUSY }
        val meta = checkNotNull(load()) { "未找到高速副本" }
        val ctx = currentCoroutineContext()
        val buffer = ByteArray(COPY_BUFFER_BYTES)
        val files = scan(dir, ctx).files.filter { (name, stamp) ->
            if (stamp.size <= MAX_SYNC_FILE_BYTES) return@filter false
            val base = meta.baselineFiles[name]
            name in meta.skippedLargeFiles || base == null || stamp.size != base.size ||
                stamp.mtime != base.mtimeMs || (base.commonSha256 != null &&
                transfer(RuntimeSavePaths.resolve(dir, name), stamp, ctx, buffer) != base.commonSha256)
        }
        check(files.isNotEmpty()) { "没有待导出的大存档，高速副本已保留" }
        check(files.keys.containsAll(meta.skippedLargeFiles)) { "大存档已发生变化，请重新同步" }
        val hashes = linkedMapOf<String, String>()
        val written = MessageDigest.getInstance("SHA-256")
        ZipOutputStream(DigestOutputStream(output().buffered(), written)).use { zip ->
            for ((name, stamp) in files) {
                val file = RuntimeSavePaths.resolve(dir, name)
                zip.putNextEntry(ZipEntry(name).apply { time = stamp.mtime })
                hashes[name] = transfer(file, stamp, ctx, buffer, zip)!!
                zip.closeEntry()
            }
        }
        if (readBack != null) {
            val received = MessageDigest.getInstance("SHA-256")
            val raw = DigestInputStream(readBack().buffered(), received)
            ZipInputStream(raw).use { zip ->
                for ((name, hash) in hashes) {
                    check(zip.nextEntry?.name == name) { "大存档 ZIP 条目不完整：$name" }
                    val digest = MessageDigest.getInstance("SHA-256")
                    var size = 0L
                    val expected = files.getValue(name).size
                    while (true) {
                        ctx.ensureActive()
                        val count = zip.read(buffer)
                        if (count < 0) break
                        size += count
                        check(size <= expected) { "大存档长度异常：$name" }
                        digest.update(buffer, 0, count)
                    }
                    check(size == expected && digest.digest().toHex() == hash) { "导出校验失败：$name" }
                }
                check(zip.nextEntry == null) { "导出 ZIP 包含意外条目" }
                // ZipInputStream stops at the central directory. Hash the rest too, including EOCD.
                while (raw.read(buffer) >= 0) ctx.ensureActive()
            }
            check(received.digest().contentEquals(written.digest())) { "导出 ZIP 回读不完整" }
        }
        return LargeSaveExport(meta.generation, hashes, readBack != null)
    }

    /** A verified export covers only these exact bytes in this generation of the fast copy. */
    suspend fun releaseFastCopy(
        externalDirPath: String,
        verifiedExport: LargeSaveExport,
        sessionActiveCheck: () -> Boolean,
        deleteRunner: suspend (deleteAction: suspend () -> Unit) -> Unit = { it() },
    ): Result<FastSaveSyncResult> = operation(externalDirPath) {
        check(verifiedExport.verified) { "大存档尚未回读校验，高速副本已保留" }
        release(sessionActiveCheck, deleteRunner, verifiedExport)
    }

    /** Legacy callers delete the output on Result.failure. Report a post-export failure in the sync outcome. */
    suspend fun exportLargeSavesAndRelease(
        externalDirPath: String,
        exportZip: File,
        sessionActiveCheck: () -> Boolean,
        deleteRunner: suspend (deleteAction: suspend () -> Unit) -> Unit = { it() },
    ): Result<FastSaveSyncResult> {
        val export = exportLargeSavesToZip(externalDirPath, exportZip, sessionActiveCheck)
            .getOrElse { return Result.failure(it) }
        check(export.verified)
        return releaseFastCopy(externalDirPath, export, sessionActiveCheck, deleteRunner).recover { error ->
            FastSaveSyncResult(0, 0L, exportedLargeFiles = export.exportedLargeFiles,
                errorZh = "大存档已导出，释放高速副本失败：${error.message}")
        }
    }

    private suspend fun Copy.release(
        sessionActiveCheck: () -> Boolean,
        deleteRunner: suspend (suspend () -> Unit) -> Unit,
        export: LargeSaveExport?,
    ): FastSaveSyncResult {
        check(!sessionActiveCheck()) { BUSY }
        val meta = load() ?: return FastSaveSyncResult(0, 0L)
        if (export != null) check(export.generation == meta.generation) { "高速副本已更换，请重新导出" }
        if (meta.pending && (export == null || meta.skippedLargeFiles.isEmpty() || meta.conflicts.isNotEmpty())) {
            ensureComplete(FastSaveSyncResult(0, 0, meta.skippedLargeFiles, meta.conflicts, meta.pendingRefreshFiles,
                if (meta.conflicts.isEmpty() && meta.skippedLargeFiles.isEmpty()) meta.lastSyncErrorZh ?: DIRTY_WARNING else null))
        }
        val result = reconcile(meta, releasing = true).result
        if (export != null && result.conflicts.isEmpty()) {
            check(result.skippedLargeFiles.toSet() == export.hashes.keys) { "大存档列表已变化，请重新导出" }
        } else {
            ensureComplete(result)
        }
        var deleted = false
        deleteRunner {
            check(!sessionActiveCheck() && !deleted) { BUSY }
            if (export != null) {
                val ctx = currentCoroutineContext()
                val buffer = ByteArray(COPY_BUFFER_BYTES)
                for ((rel, hash) in export.hashes) {
                    val file = RuntimeSavePaths.resolve(dir, rel)
                    check(transfer(file, readStamp(file), ctx, buffer) == hash) {
                        "大存档已变化，请重新导出：$rel"
                    }
                }
            }
            currentCoroutineContext().ensureActive()
            ArchiveExtractor.deleteRecursivelyNoFollow(dir)
            check(!dir.existsNoFollow()) { "无法删除高速副本" }
            Files.deleteIfExists(control.toPath())
            deleted = true
        }
        check(deleted) { "未执行高速副本释放" }
        publish(null)
        return if (export != null) result.copy(
            skippedLargeFiles = emptyList(), exportedLargeFiles = result.skippedLargeFiles,
        ) else result
    }

    /** Read-only salvage. The destination is deliberately outside both game trees and the metadata area. */
    suspend fun recoverFastSaves(externalDirPath: String, exportZip: File): Result<Int> =
        operation(externalDirPath, refreshOnExit = false) {
            check(!Files.isSymbolicLink(fastGamesRoot.toPath()))
            val roots = (listOf(dir) + backups()).filter { it.isDirectoryNoFollow() }
            check(roots.isNotEmpty()) { "未找到可救援的高速副本" }
            exportAtomically(exportZip) { temp -> exportFiles(temp, roots) }
        }

    private suspend fun <T> Copy.exportAtomically(output: File, write: suspend (File) -> T): T {
        val target = output.canonicalFile
        require(!Files.isSymbolicLink(output.toPath()) && target.name.isNotBlank() &&
            listOf(source, fastGamesRoot, metaRoot).none { target.toPath().startsWith(it.canonicalFile.toPath()) }
        ) { "请将救援 ZIP 保存到游戏目录以外" }
        check(!target.existsNoFollow() || (target.isRegular() && target.length() == 0L)) {
            "导出文件已存在，请选择新文件，避免覆盖已有备份"
        }
        val parent = checkNotNull(target.parentFile)
        Files.createDirectories(parent.toPath())
        val temp = Files.createTempFile(parent.toPath(), ".shiori-export-", ".tmp").toFile()
        try {
            val result = write(temp)
            currentCoroutineContext().ensureActive()
            replace(temp, target)
            return result
        } finally {
            Files.deleteIfExists(temp.toPath())
        }
    }

    private suspend fun Copy.exportFiles(temp: File, roots: List<File>): Int {
        val ctx = currentCoroutineContext()
        val buffer = ByteArray(COPY_BUFFER_BYTES)
        var count = 0
        ZipOutputStream(temp.outputStream().buffered()).use { zip ->
            for (root in roots) {
                val files = scan(root, ctx, recovering = true).files
                val prefix = if (roots.size == 1) "" else if (root == dir) "current/" else "backup/${root.name}/"
                for ((rel, stamp) in files) {
                    val file = File(root, rel)
                    ArchiveExtractor.assertNoSymlinkAncestors(root, file)
                    zip.putNextEntry(ZipEntry(prefix + rel).apply { time = stamp.mtime })
                    transfer(file, stamp, ctx, buffer, zip, hash = false)
                    zip.closeEntry()
                    count++
                }
            }
        }
        return count
    }

    /** Explicit destructive action for the confirmation dialog, never part of startup cleanup. */
    suspend fun discardCorruptCopy(externalDirPath: String): Result<Unit> = operation(externalDirPath, refreshOnExit = false) {
        check(!Files.isSymbolicLink(fastGamesRoot.toPath()) && !Files.isSymbolicLink(metaRoot.toPath()))
        val backups = backups(allSuffixes = true)
        if (backups.isEmpty() && _states.value[norm]?.phase != FastGameCopyPhase.CORRUPT) {
            if (dir.isDirectoryNoFollow() && !control.existsNoFollow()) {
                val legacy = readJson(File(dir, LEGACY_META_FILENAME))
                if (legacy?.schemaVersion == 1 && legacy.dirKey == key && normalizeExternalPath(legacy.sourceDirPath) == norm) {
                    check(!source.isDirectoryNoFollow() || !source.canRead()) {
                        "发现旧版副本，请先刷新存储状态或导出存档"
                    }
                    refresh()
                }
            }
            val managed = readManaged(this)
            check(managed == null || hasBrokenExecutable(dir, managed)) {
                "正常副本请使用释放高速空间，以便先回写存档"
            }
        }
        check(dir.existsNoFollow() || control.existsNoFollow() || backups.isNotEmpty())
        discardFiles(backups)
    }

    /** Explicit confirmation discards even unsynced data. Never resolve or write a save at the source. */
    suspend fun forceDiscardFastCopy(
        externalDirPath: String,
        sessionActiveCheck: () -> Boolean,
        deleteRunner: suspend (deleteAction: suspend () -> Unit) -> Unit = { it() },
    ): Result<Unit> = operation(externalDirPath, refreshOnExit = false) {
        check(!sessionActiveCheck()) { BUSY }
        var deleted = false
        deleteRunner {
            check(!sessionActiveCheck() && !deleted) { BUSY }
            check(!Files.isSymbolicLink(fastGamesRoot.toPath()) && !Files.isSymbolicLink(metaRoot.toPath()))
            currentCoroutineContext().ensureActive()
            discardFiles(backups(allSuffixes = true))
            deleted = true
            if (logsDir != null) LauncherLogger.info(logsDir, "FastStorage", "Force-discarded fast copy dirKey=$key")
        }
        check(deleted) { "未执行高速副本清理" }
    }

    private fun Copy.discardFiles(backups: List<File>) {
        for (entry in backups + dir + control) ArchiveExtractor.deleteRecursivelyNoFollow(entry)
        publish(null)
    }

    companion object {
        /** Backward-compatible locator for the copy identity only. No JSON is stored in the game. */
        const val META_FILENAME = ".shiori_copy_id"
        const val LEGACY_META_FILENAME = ".shiori_fast_meta.json"
        private const val SCHEMA = 2
        private const val COPY_BUFFER_BYTES = 256 * 1024
        private const val PROGRESS_EMIT_INTERVAL_BYTES = 1024L * 1024L
        const val MIN_SAFETY_MARGIN_BYTES = 512L * 1024 * 1024
        const val MAX_SYNC_FILE_BYTES = 32L * 1024 * 1024
        internal const val MAX_META_BYTES = 16L * 1024 * 1024
        private val DIR_KEY = Regex("[0-9a-f]{16}")
        private val SHA256 = Regex("[0-9a-f]{64}")
        private val BACKUP = Regex("""\.?([0-9a-f]{16})\.bak(?:_[A-Za-z0-9-]+)?""")
        private val STAGING = Regex("""\.([0-9a-f]{16})\.staging_[A-Za-z0-9-]+""")
        private val LOG_NAMES = setOf("d3d9.log", "d3d11.log", "dxgi.log", "wined3d.log", "cnc-ddraw.log",
            "ddraw.log", "vulkan_wrapper.log")
        private val SAVE_DIRS = setOf("save", "saves", "savedata", "save_data", "save data", "userdata",
            "user_data", "saved games", "config", "settings")
        private val SAVE_EXTENSIONS = setOf("sav", "save", "rpgsave", "rmmzsave", "rvdata", "rvdata2",
            "rxdata", "lsd", "ksd", "kdt", "ini", "cfg", "conf", "config", "json", "xml", "sqlite", "db")
        private val ASSET_EXTENSIONS = setOf("xp3", "arc", "pak", "pack", "int", "pck", "asar", "assets",
            "ogg", "mp3", "wav", "mp4", "avi", "wmv", "webm", "mkv", "png", "jpg", "jpeg", "webp", "bmp")
        private const val BUSY = "该作品正在运行或执行存储操作，请稍后再试"
        private const val CORRUPT_WARNING = "高速副本或清单异常，已保留文件，请先导出存档"
        private const val LEGACY_SOURCE_UNAVAILABLE = "原游戏目录不存在或无法访问，高速副本已保留；可导出救援存档或直接丢弃高速副本"
        private const val DIRTY_WARNING = "上次存档同步未完成，请先重试同步或导出存档"
        private const val STALE_CONFLICT = "存档已发生变化，请重新同步并确认版本"
        private const val META_TOO_LARGE = "目录文件清单超过 16 MiB，无法提交内部高速副本"

        private fun File.isDirectoryNoFollow() = Files.isDirectory(toPath(), NOFOLLOW_LINKS)
        private fun File.existsNoFollow() = Files.exists(toPath(), NOFOLLOW_LINKS)
        private fun File.isRegular() = Files.isRegularFile(toPath(), NOFOLLOW_LINKS)

        // Match walkFileTree's millisecond precision on both FUSE and internal storage.
        private fun readStamp(file: File): Stamp {
            val attrs = Files.readAttributes(file.toPath(), BasicFileAttributes::class.java, NOFOLLOW_LINKS)
            check(attrs.isRegularFile) { "源文件发生变化：${file.name}" }
            return Stamp(attrs)
        }

        private fun ByteArray.toHex(): String {
            val chars = "0123456789abcdef"
            return buildString(size * 2) {
                for (b in this@toHex) {
                    append(chars[(b.toInt() ushr 4) and 15])
                    append(chars[b.toInt() and 15])
                }
            }
        }

        internal fun shouldIgnoreForSync(relativePath: String): Boolean {
            if (RuntimeSavePaths.isProtected(relativePath)) return true
            val file = relativePath.substringAfterLast('/').lowercase(Locale.ROOT)
            return file.endsWith(".dxvk-cache") || LOG_NAMES.any { file == it || file.endsWith("_$it") }
        }

        private fun needsDigest(path: String, size: Long): Boolean {
            if (shouldIgnoreForSync(path)) return false
            val parts = RuntimeSavePaths.portable(path).split('/')
            val name = parts.last()
            val extension = name.substringAfterLast('.', "")
            if (extension in SAVE_EXTENSIONS || parts.any { it in SAVE_DIRS } ||
                name.startsWith("save") || name.startsWith("slot") || name.startsWith("config")
            ) return true
            return size <= MAX_SYNC_FILE_BYTES && (size <= 1024 * 1024 || extension !in ASSET_EXTENSIONS)
        }

        fun normalizeExternalPath(path: String): String =
            runCatching { File(path).canonicalFile.absolutePath }
                .getOrElse { File(path).absoluteFile.normalize().path }

        fun computeDirKey(externalDir: File): String {
            val canonical = normalizeExternalPath(externalDir.path)
            return MessageDigest.getInstance("SHA-256").digest(canonical.toByteArray()).toHex().take(16)
        }

        fun computeRequiredSafetyMarginBytes(sourceBytes: Long): Long =
            maxOf(MIN_SAFETY_MARGIN_BYTES, sourceBytes / 10L)

        private fun queryAvailableBytes(root: File): Long {
            root.mkdirs()
            return runCatching { StatFs(root.absolutePath).availableBytes }.getOrDefault(0L)
        }
        fun formatByteSizeZh(bytes: Long): String {
            val safe = bytes.coerceAtLeast(0L)
            return when {
                safe >= 1024L * 1024 * 1024 -> String.format(Locale.ROOT, "%.2f GB", safe / (1024.0 * 1024.0 * 1024.0))
                safe >= 1024L * 1024 -> String.format(Locale.ROOT, "%.1f MB", safe / (1024.0 * 1024.0))
                safe >= 1024L -> String.format(Locale.ROOT, "%.0f KB", safe / 1024.0)
                else -> "${safe} B"
            }
        }
    }
}
