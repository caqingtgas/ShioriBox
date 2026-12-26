package io.github.caqingtgas.shioribox.runtime

import android.content.Context
import android.os.StatFs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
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
import java.io.FileInputStream
import java.io.FileOutputStream
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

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
) {
    val isReady: Boolean get() = phase == FastGameCopyPhase.READY
    val isBusy: Boolean
        get() = phase == FastGameCopyPhase.COPYING ||
            phase == FastGameCopyPhase.SYNCING ||
            phase == FastGameCopyPhase.RELEASING
}

data class FastSaveSyncResult(
    val syncedFileCount: Int,
    val syncedBytes: Long,
    val skippedLargeFiles: List<String> = emptyList(),
)

@Serializable
internal data class FastGameMetaEntry(
    val size: Long,
    val mtimeMs: Long,
)

@Serializable
internal data class FastGameMeta(
    val schemaVersion: Int = 1,
    val dirKey: String,
    val sourceDirPath: String,
    val totalBytes: Long,
    val fileCount: Int,
    val copiedAtEpochMs: Long,
    val lastSyncedAtEpochMs: Long = 0L,
    val lastSyncErrorZh: String? = null,
    val baselineFiles: Map<String, FastGameMetaEntry> = emptyMap(),
)

/**
 * Workgroup-level fast internal storage manager (`filesDir/fast_games/<dirKey>/`).
 *
 * Copies a game directory onto native app-private F2FS/ext4 storage to eliminate Android 11–16
 * `/storage/emulated/0` FUSE round-trips while keeping the original external directory as a
 * read-only baseline and incrementally writing back small modified/new save files on exit and
 * before space release.
 *
 * Uses `.shiori_fast_meta.json` inside each `<dirKey>` directory as the single source of truth
 * (zero Room schema migration required).
 */
class FastGameStorageManager internal constructor(
    private val fastGamesRoot: File,
    private val availableBytesProvider: () -> Long,
) {
    constructor(context: Context, fastGamesRoot: File = File(context.applicationContext.filesDir, "fast_games")) : this(
        fastGamesRoot = fastGamesRoot,
        availableBytesProvider = { queryAvailableBytes(fastGamesRoot) },
    )

    private val json = Json {
        ignoreUnknownKeys = true
        prettyPrint = true
        encodeDefaults = true
    }
    private val dirMutexes = ConcurrentHashMap<String, Mutex>()
    private val activeTempEntries = ConcurrentHashMap.newKeySet<String>()
    private val scanLock = Any()

    private val _states = MutableStateFlow<Map<String, FastGameStorageState>>(emptyMap())

    /** Map keyed by canonical external `gameDirPath` -> current fast storage state. */
    val states: StateFlow<Map<String, FastGameStorageState>> = _states.asStateFlow()

    private data class SourceFileEntry(
        val file: File,
        val relativePath: String,
        val sizeBytes: Long,
    )

    fun getFastGamesRoot(): File = fastGamesRoot

    fun isBusyForDir(externalDirPath: String): Boolean {
        val norm = normalizeExternalPath(externalDirPath)
        return _states.value[norm]?.isBusy == true
    }

    fun getStateForDir(externalDirPath: String): FastGameStorageState? {
        val norm = normalizeExternalPath(externalDirPath)
        return _states.value[norm]
    }

    /**
     * Runs [block] while holding the per-workgroup directory mutex and passing the resolved ready
     * fast copy (if any); if a ready fast copy was active, automatically mirrors any modified/new
     * small files back to the verified external directory before releasing the lock.
     */
    suspend fun <T> withDirLockAndOptionalSync(
        externalDirPath: String,
        block: suspend (readyFastDir: File?) -> T,
    ): T = withContext(Dispatchers.IO) {
        val norm = normalizeExternalPath(externalDirPath)
        val dirKey = computeDirKey(File(norm))
        val mutex = dirMutexes.computeIfAbsent(dirKey) { Mutex() }
        mutex.withLock {
            val fastDir = resolveReadyFastDir(norm)
            val result = block(fastDir)
            if (fastDir != null) {
                syncModifiedFilesBackLocked(norm, dirKey)
            }
            result
        }
    }

    /**
     * Returns the ready internal fast directory for [externalDirPath] iff its directory,
     * `.shiori_fast_meta.json` manifest, schemaVersion, dirKey, and sourceDirPath match are intact
     * and no copy/release operation is currently in progress.
     */
    fun resolveReadyFastDir(externalDirPath: String): File? {
        val norm = normalizeExternalPath(externalDirPath)
        val live = _states.value[norm]
        if (live != null && (live.phase == FastGameCopyPhase.COPYING || live.phase == FastGameCopyPhase.RELEASING)) {
            return null
        }
        val dirKey = computeDirKey(File(norm))
        val fastDir = File(fastGamesRoot, dirKey)
        if (!Files.isDirectory(fastDir.toPath(), LinkOption.NOFOLLOW_LINKS)) return null
        val meta = readValidatedMeta(fastDir, expectedDirKey = dirKey, expectedNormExternal = norm) ?: return null
        return if (meta.dirKey == dirKey) fastDir else null
    }

    /**
     * Resolves an intact internal fast directory AND verifies that [relativeExePath] is a regular,
     * non-empty file inside it whose size matches the baseline imported size (protecting against
     * zero-byte or truncated executables while never deleting the fast copy or its saves).
     */
    fun resolveReadyExecutable(externalDirPath: String, relativeExePath: String): Pair<File, File>? {
        val norm = normalizeExternalPath(externalDirPath)
        val fastDir = resolveReadyFastDir(norm) ?: return null
        val dirKey = computeDirKey(File(norm))
        val meta = readValidatedMeta(fastDir, expectedDirKey = dirKey, expectedNormExternal = norm) ?: return null
        val fastCanon = runCatching { fastDir.canonicalFile }.getOrNull() ?: return null
        if (!Files.isDirectory(fastCanon.toPath(), LinkOption.NOFOLLOW_LINKS)) return null

        val cleanRel = relativeExePath.replace('\\', '/').trimStart('/')
        if (cleanRel.isEmpty() || cleanRel.split('/').any { it == ".." || it.isEmpty() }) return null
        val fastExe = runCatching { File(fastCanon, cleanRel).canonicalFile }.getOrNull() ?: return null
        if (fastExe.path != fastCanon.path && !fastExe.path.startsWith(fastCanon.path + File.separator)) {
            return null
        }
        if (!Files.isRegularFile(fastExe.toPath(), LinkOption.NOFOLLOW_LINKS)) return null
        val actualLen = fastExe.length()
        if (actualLen <= 0L) return null
        val expectedEntry = meta.baselineFiles[cleanRel]
            ?: meta.baselineFiles.entries.firstOrNull { it.key.equals(cleanRel, ignoreCase = true) }?.value
            ?: return null
        if (actualLen != expectedEntry.size) {
            return null
        }
        return fastCanon to fastExe
    }

    /**
     * Probes known bookshelf external directories so any on-disk `<dirKey>` directory whose
     * manifest is missing, corrupt, or mismatched still surfaces [FastGameCopyPhase.CORRUPT]
     * across cold restarts instead of appearing as [FastGameCopyPhase.NOT_IMPORTED], without
     * rewriting or deleting the unreadable directory.
     */
    fun refreshKnownExternalDirs(externalDirPaths: Collection<String>) {
        if (externalDirPaths.isEmpty()) return
        val corruptDetected = linkedMapOf<String, FastGameStorageState>()
        for (rawPath in externalDirPaths) {
            val norm = normalizeExternalPath(rawPath)
            val dirKey = computeDirKey(File(norm))
            val fastDir = File(fastGamesRoot, dirKey)
            if (!Files.exists(fastDir.toPath(), LinkOption.NOFOLLOW_LINKS)) continue
            if (readValidatedMeta(fastDir, expectedDirKey = dirKey, expectedNormExternal = norm) == null) {
                corruptDetected[norm] = FastGameStorageState(
                    dirKey = dirKey,
                    externalDirPath = norm,
                    fastDirPath = fastDir.absolutePath,
                    phase = FastGameCopyPhase.CORRUPT,
                    lastSyncErrorZh = CORRUPT_META_WARNING_ZH,
                )
            }
        }
        if (corruptDetected.isEmpty()) return
        _states.update { current ->
            val merged = LinkedHashMap(current)
            for ((norm, state) in corruptDetected) {
                if (merged[norm]?.isBusy != true) {
                    merged[norm] = state
                }
            }
            merged
        }
    }

    /**
     * Recovers any valid `.bak` directory whose primary `<dirKey>` was lost mid-swap, cleans
     * leftover `.staging` and superseded `.bak` directories, and refreshes [states] from disk.
     */
    fun cleanupOrphanStagingAndRefresh(): Int {
        synchronized(scanLock) {
            fastGamesRoot.mkdirs()
            var removedOrphans = 0
            val children = fastGamesRoot.listFiles().orEmpty()

            // Pass 1: clean incomplete .staging directories and recover valid .bak if primary target is missing.
            val bakEntries = mutableListOf<File>()
            for (child in children) {
                val name = child.name
                if (name in activeTempEntries) continue
                when {
                    name.contains(".staging") -> {
                        if (runCatching { ArchiveExtractor.deleteRecursivelyNoFollow(child) }.isSuccess) {
                            removedOrphans++
                        }
                    }
                    BAK_DIR_REGEX.matches(name) -> bakEntries.add(child)
                }
            }
            for (bak in bakEntries) {
                val match = BAK_DIR_REGEX.matchEntire(bak.name) ?: continue
                val dirKey = match.groupValues[1]
                val primaryTarget = File(fastGamesRoot, dirKey)
                val primaryExists = Files.exists(primaryTarget.toPath(), LinkOption.NOFOLLOW_LINKS)
                val bakMeta = readMeta(bak)?.takeIf { it.schemaVersion == SUPPORTED_SCHEMA_VERSION && it.dirKey == dirKey }
                if (!primaryExists && bakMeta != null) {
                    // Process was killed between moving target -> .bak and staging -> target: restore .bak!
                    runCatching { moveDirAtomicOrRename(bak, primaryTarget) }
                } else if (primaryExists) {
                    val primaryMeta = readMeta(primaryTarget)?.takeIf {
                        it.schemaVersion == SUPPORTED_SCHEMA_VERSION && it.dirKey == dirKey
                    }
                    // Only discard .bak once primary target is validated AND .bak carries no unsynced error.
                    if (primaryMeta != null && bakMeta?.lastSyncErrorZh == null) {
                        if (runCatching { ArchiveExtractor.deleteRecursivelyNoFollow(bak) }.isSuccess) {
                            removedOrphans++
                        }
                    }
                }
            }

            // Pass 2: discover all valid committed <dirKey> directories.
            val discovered = linkedMapOf<String, FastGameStorageState>()
            for (child in fastGamesRoot.listFiles().orEmpty()) {
                val name = child.name
                if (!DIR_KEY_REGEX.matches(name) || !Files.isDirectory(child.toPath(), LinkOption.NOFOLLOW_LINKS)) {
                    continue
                }
                val meta = readMeta(child) ?: continue
                if (meta.schemaVersion != SUPPORTED_SCHEMA_VERSION || meta.dirKey != name) continue
                val normSource = normalizeExternalPath(meta.sourceDirPath)
                if (computeDirKey(File(normSource)) != name) continue
                discovered[normSource] = meta.toReadyState(child)
            }
            _states.update { current ->
                val merged = linkedMapOf<String, FastGameStorageState>()
                merged.putAll(discovered)
                for ((extPath, state) in current) {
                    if (state.isBusy) {
                        merged[extPath] = state
                    }
                }
                merged
            }
            return removedOrphans
        }
    }

    /**
     * Copies [externalDirPath] into `fast_games/<dirKey>/` via staging + atomic rename.
     * Publishes [FastGameCopyPhase.COPYING] under per-dir lock BEFORE walking the source tree so
     * concurrent launches or workgroup deletions cannot race with scanning.
     */
    suspend fun importToFastStorage(
        externalDirPath: String,
        sessionActiveCheck: () -> Boolean,
        onProgress: (FastGameCopyProgress) -> Unit = {},
    ): Result<FastGameStorageState> = withContext(Dispatchers.IO) {
        val normExternal = normalizeExternalPath(externalDirPath)
        val sourceDir = File(normExternal)
        val dirKey = computeDirKey(sourceDir)
        val mutex = dirMutexes.computeIfAbsent(dirKey) { Mutex() }

        if (!mutex.tryLock()) {
            return@withContext Result.failure(IllegalStateException("该作品正在执行高速存储操作，请稍候"))
        }
        val previousState = _states.value[normExternal]
        var stagingDir: File? = null
        var stagingName: String? = null
        var committed = false
        try {
            if (sessionActiveCheck()) {
                throw IllegalStateException("当前有游戏正在运行，请先退出后再导入内部高速空间")
            }
            if (!Files.isDirectory(sourceDir.toPath(), LinkOption.NOFOLLOW_LINKS) || !sourceDir.canRead()) {
                throw IllegalArgumentException("原游戏目录不存在或无法读取")
            }
            fastGamesRoot.mkdirs()
            val fastRootCanon = fastGamesRoot.canonicalFile
            val sourceCanon = sourceDir.canonicalFile
            if (sourceCanon.path == fastRootCanon.path ||
                sourceCanon.path.startsWith(fastRootCanon.path + File.separator)
            ) {
                throw IllegalArgumentException("该目录已位于应用内部高速空间中")
            }

            val targetDir = File(fastGamesRoot, dirKey)
            if (Files.exists(targetDir.toPath(), LinkOption.NOFOLLOW_LINKS)) {
                val existingMeta = readValidatedMeta(targetDir, expectedDirKey = dirKey, expectedNormExternal = normExternal)
                if (existingMeta == null || !existingMeta.lastSyncErrorZh.isNullOrBlank()) {
                    throw IllegalStateException(
                        "内部高速目录已存在未同步存档或未知内容，为防丢档拒绝覆盖，请先重试同步或手动导出存档",
                    )
                }
            }

            // Claim COPYING state BEFORE slow directory enumeration so launch/delete observe busy immediately.
            publishState(
                normExternal,
                FastGameStorageState(
                    dirKey = dirKey,
                    externalDirPath = normExternal,
                    fastDirPath = targetDir.absolutePath,
                    phase = FastGameCopyPhase.COPYING,
                    progress = null,
                ),
            )

            val sourceFiles = collectSourceFiles(sourceCanon)
            if (sourceFiles.isEmpty()) {
                throw IllegalArgumentException("游戏目录内没有可复制的文件")
            }
            val totalBytes = sourceFiles.sumOf { it.sizeBytes }
            val safetyMargin = computeRequiredSafetyMarginBytes(totalBytes)
            val requiredBytes = totalBytes + safetyMargin
            val availableBytes = availableBytesProvider()
            if (availableBytes < requiredBytes) {
                throw IllegalStateException(
                    "内部存储可用空间不足：需要 ${formatByteSizeZh(requiredBytes)}" +
                        "（含 ${formatByteSizeZh(safetyMargin)} 安全余量），当前仅剩 ${formatByteSizeZh(availableBytes)}",
                )
            }

            val tmpName = ".$dirKey.staging_${UUID.randomUUID().toString().take(8)}"
            stagingName = tmpName
            activeTempEntries.add(tmpName)
            val staging = File(fastGamesRoot, tmpName).apply { mkdirs() }
            stagingDir = staging

            val initialProgress = FastGameCopyProgress(
                copiedBytes = 0L,
                totalBytes = totalBytes,
                copiedFiles = 0,
                totalFiles = sourceFiles.size,
                currentFileName = sourceFiles.first().relativePath,
            )
            publishState(
                normExternal,
                FastGameStorageState(
                    dirKey = dirKey,
                    externalDirPath = normExternal,
                    fastDirPath = targetDir.absolutePath,
                    phase = FastGameCopyPhase.COPYING,
                    totalBytes = totalBytes,
                    fileCount = sourceFiles.size,
                    progress = initialProgress,
                ),
            )
            onProgress(initialProgress)

            val buf = ByteArray(COPY_BUFFER_BYTES)
            var copiedBytes = 0L
            var copiedFiles = 0
            var bytesSinceProgress = 0L
            val baseline = linkedMapOf<String, FastGameMetaEntry>()

            for (entry in sourceFiles) {
                currentCoroutineContext().ensureActive()
                val dstFile = File(staging, entry.relativePath)
                ArchiveExtractor.assertNoSymlinkAncestors(staging, dstFile)
                dstFile.parentFile?.mkdirs()

                FileInputStream(entry.file).use { input ->
                    FileOutputStream(dstFile).use { output ->
                        while (true) {
                            currentCoroutineContext().ensureActive()
                            val n = input.read(buf)
                            if (n <= 0) break
                            output.write(buf, 0, n)
                            copiedBytes += n
                            bytesSinceProgress += n
                            if (bytesSinceProgress >= PROGRESS_EMIT_INTERVAL_BYTES) {
                                bytesSinceProgress = 0L
                                val p = FastGameCopyProgress(
                                    copiedBytes = copiedBytes,
                                    totalBytes = totalBytes,
                                    copiedFiles = copiedFiles,
                                    totalFiles = sourceFiles.size,
                                    currentFileName = entry.relativePath,
                                )
                                updateCopyProgress(normExternal, p)
                                onProgress(p)
                            }
                        }
                    }
                }
                runCatching { dstFile.setLastModified(entry.file.lastModified()) }
                // Record post-copy destination length & mtime so filesystem timestamp granularity
                // differences between FUSE and F2FS/ext4 never cause false dirty diffs.
                baseline[entry.relativePath] = FastGameMetaEntry(
                    size = dstFile.length(),
                    mtimeMs = dstFile.lastModified(),
                )
                copiedFiles++
                if (copiedFiles == sourceFiles.size || bytesSinceProgress >= PROGRESS_EMIT_INTERVAL_BYTES / 2) {
                    bytesSinceProgress = 0L
                    val p = FastGameCopyProgress(
                        copiedBytes = copiedBytes,
                        totalBytes = totalBytes,
                        copiedFiles = copiedFiles,
                        totalFiles = sourceFiles.size,
                        currentFileName = entry.relativePath,
                    )
                    updateCopyProgress(normExternal, p)
                    onProgress(p)
                }
            }

            currentCoroutineContext().ensureActive()
            if (sessionActiveCheck()) {
                throw IllegalStateException("检测到游戏已启动，已中止内部高速空间提交")
            }

            val now = System.currentTimeMillis()
            val meta = FastGameMeta(
                schemaVersion = SUPPORTED_SCHEMA_VERSION,
                dirKey = dirKey,
                sourceDirPath = normExternal,
                totalBytes = copiedBytes,
                fileCount = copiedFiles,
                copiedAtEpochMs = now,
                lastSyncedAtEpochMs = now,
                lastSyncErrorZh = null,
                baselineFiles = baseline,
            )
            writeMetaFileVerified(staging, meta)
            swapStagingIntoTarget(staging, targetDir, dirKey)
            stagingDir = null

            val readyState = meta.toReadyState(targetDir)
            committed = true
            publishState(normExternal, readyState)
            Result.success(readyState)
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            Result.failure(t)
        } finally {
            if (!committed) {
                restoreStateAfterFailure(normExternal, previousState)
            }
            stagingDir?.let { runCatching { ArchiveExtractor.deleteRecursivelyNoFollow(it) } }
            stagingName?.let { activeTempEntries.remove(it) }
            mutex.unlock()
        }
    }

    /**
     * Incrementally syncs modified/new files (`<= 32 MiB`, excluding transient Wine/renderer logs)
     * from the fast internal copy back to the verified external directory via atomic sibling temp files.
     */
    suspend fun syncModifiedFilesBackToExternal(externalDirPath: String): Result<FastSaveSyncResult> =
        withContext(Dispatchers.IO) {
            val normExternal = normalizeExternalPath(externalDirPath)
            val dirKey = computeDirKey(File(normExternal))
            val mutex = dirMutexes.computeIfAbsent(dirKey) { Mutex() }
            mutex.withLock {
                syncModifiedFilesBackLocked(normExternal, dirKey)
            }
        }

    /**
     * Forces an incremental save writeback back to the external directory BEFORE deleting the
     * internal fast copy. Deletion is executed inside [deleteRunner] (so callers can hold the
     * orchestrator maintenance lock across the real unlink). Aborts deletion if:
     * - a session is active,
     * - the manifest is missing/corrupt/mismatched,
     * - writeback fails, OR
     * - any modified/new file exceeded 32 MiB and was skipped (protecting against silent data loss).
     */
    suspend fun releaseFastCopy(
        externalDirPath: String,
        sessionActiveCheck: () -> Boolean,
        deleteRunner: suspend (deleteAction: suspend () -> Unit) -> Unit = { it() },
    ): Result<FastSaveSyncResult> = withContext(Dispatchers.IO) {
        val normExternal = normalizeExternalPath(externalDirPath)
        val dirKey = computeDirKey(File(normExternal))
        val mutex = dirMutexes.computeIfAbsent(dirKey) { Mutex() }

        if (!mutex.tryLock()) {
            return@withContext Result.failure(IllegalStateException("该作品正在执行高速存储操作，请稍候"))
        }
        var deleted = false
        try {
            if (sessionActiveCheck()) {
                return@withContext Result.failure(IllegalStateException("当前有游戏正在运行，请先退出后再释放内部空间"))
            }
            val fastDir = File(fastGamesRoot, dirKey)
            if (!Files.exists(fastDir.toPath(), LinkOption.NOFOLLOW_LINKS)) {
                removeState(normExternal)
                deleted = true
                return@withContext Result.success(FastSaveSyncResult(0, 0L))
            }
            val meta = readValidatedMeta(fastDir, expectedDirKey = dirKey, expectedNormExternal = normExternal)
                ?: return@withContext Result.failure(
                    IllegalStateException(
                        "内部高速目录清单缺失、损坏或与当前作品不匹配，为防丢档已中止释放，请先手动导出存档",
                    ),
                )

            publishState(normExternal, meta.toReadyState(fastDir).copy(phase = FastGameCopyPhase.RELEASING))
            val syncResult = syncModifiedFilesBackLocked(normExternal, dirKey, keepPhase = FastGameCopyPhase.RELEASING)
            if (syncResult.isFailure) {
                val err = syncResult.exceptionOrNull()
                return@withContext Result.failure(
                    IllegalStateException(
                        "回写变动存档失败，已中止释放以防丢档：${err?.message ?: "请检查外部存储权限或先手动导出存档"}",
                        err,
                    ),
                )
            }
            val syncData = syncResult.getOrThrow()
            if (syncData.skippedLargeFiles.isNotEmpty()) {
                val preview = syncData.skippedLargeFiles.take(3).joinToString("、")
                val errMsg = "存在超过 32 MiB 的变动文件未自动回写（$preview），已中止释放以防丢档，请先手动导出或备份"
                val latestMeta = readMeta(fastDir) ?: meta
                val updatedMeta = latestMeta.copy(lastSyncErrorZh = errMsg)
                runCatching { writeMetaFileVerified(fastDir, updatedMeta) }
                publishState(normExternal, updatedMeta.toReadyState(fastDir))
                return@withContext Result.failure(IllegalStateException(errMsg))
            }

            deleteRunner {
                if (sessionActiveCheck()) {
                    throw IllegalStateException("检测到游戏已启动，已中止释放内部空间")
                }
                // Re-sync inside the exclusive window in case anything changed before lock acquisition?
                // (No session could run under dirMutex + sessionActiveCheck, so safe to unlink now.)
                ArchiveExtractor.deleteRecursivelyNoFollow(fastDir)
                check(!Files.exists(fastDir.toPath(), LinkOption.NOFOLLOW_LINKS)) {
                    "无法彻底删除内部高速目录：${fastDir.name}"
                }
            }
            deleted = true
            removeState(normExternal)
            syncResult
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            Result.failure(t)
        } finally {
            if (!deleted) {
                val fastDir = File(fastGamesRoot, dirKey)
                val meta = readValidatedMeta(fastDir, expectedDirKey = dirKey, expectedNormExternal = normExternal)
                if (meta != null) {
                    publishState(normExternal, meta.toReadyState(fastDir))
                } else if (!Files.exists(fastDir.toPath(), LinkOption.NOFOLLOW_LINKS)) {
                    removeState(normExternal)
                } else {
                    publishState(
                        normExternal,
                        FastGameStorageState(
                            dirKey = dirKey,
                            externalDirPath = normExternal,
                            fastDirPath = fastDir.absolutePath,
                            phase = FastGameCopyPhase.CORRUPT,
                            lastSyncErrorZh = CORRUPT_META_WARNING_ZH,
                        ),
                    )
                }
            }
            mutex.unlock()
        }
    }

    private fun syncModifiedFilesBackLocked(
        normExternal: String,
        dirKey: String,
        keepPhase: FastGameCopyPhase? = null,
    ): Result<FastSaveSyncResult> {
        val fastDir = File(fastGamesRoot, dirKey)
        if (!Files.isDirectory(fastDir.toPath(), LinkOption.NOFOLLOW_LINKS)) {
            removeState(normExternal)
            return Result.success(FastSaveSyncResult(0, 0L))
        }
        val meta = readValidatedMeta(fastDir, expectedDirKey = dirKey, expectedNormExternal = normExternal)
        if (meta == null) {
            publishState(
                normExternal,
                FastGameStorageState(
                    dirKey = dirKey,
                    externalDirPath = normExternal,
                    fastDirPath = fastDir.absolutePath,
                    phase = FastGameCopyPhase.CORRUPT,
                    lastSyncErrorZh = CORRUPT_META_WARNING_ZH,
                ),
            )
            return Result.failure(
                IllegalStateException("内部高速目录清单缺失、损坏或与目标游戏目录不匹配，已中止回写"),
            )
        }

        publishState(
            normExternal,
            meta.toReadyState(fastDir).copy(phase = keepPhase ?: FastGameCopyPhase.SYNCING),
        )

        val updatedBaseline = LinkedHashMap(meta.baselineFiles)
        return try {
            // Always write ONLY into the verified requested canonical external directory.
            val externalDir = File(normExternal)
            if (!Files.isDirectory(externalDir.toPath(), LinkOption.NOFOLLOW_LINKS) || !externalDir.canWrite()) {
                val errMsg = "原外部目录不可访问或无写入权限"
                recordSyncFailureState(fastDir, normExternal, meta, updatedBaseline, errMsg)
                return Result.failure(IllegalStateException(errMsg))
            }
            val externalCanon = externalDir.canonicalFile
            val fastCanon = fastDir.canonicalFile
            val skippedLarge = mutableListOf<String>()
            var syncedCount = 0
            var syncedBytes = 0L
            var firstError: Throwable? = null

            val fastRootPath = fastCanon.toPath().toAbsolutePath().normalize()
            Files.walkFileTree(
                fastRootPath,
                object : SimpleFileVisitor<Path>() {
                    override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
                        return if (attrs.isSymbolicLink) FileVisitResult.SKIP_SUBTREE else FileVisitResult.CONTINUE
                    }

                    override fun visitFile(filePath: Path, attrs: BasicFileAttributes): FileVisitResult {
                        if (attrs.isSymbolicLink || !attrs.isRegularFile) return FileVisitResult.CONTINUE
                        val relPath = fastRootPath.relativize(filePath).toString().replace(File.separatorChar, '/')
                        if (shouldIgnoreForSync(relPath)) return FileVisitResult.CONTINUE
                        val srcFile = filePath.toFile()
                        val size = srcFile.length()
                        val mtime = srcFile.lastModified()
                        val prev = updatedBaseline[relPath]
                        if (prev != null && prev.size == size && prev.mtimeMs == mtime) {
                            return FileVisitResult.CONTINUE
                        }
                        if (size > MAX_SYNC_FILE_BYTES) {
                            skippedLarge.add(relPath)
                            return FileVisitResult.CONTINUE
                        }
                        try {
                            copyFileAtomicallyToExternal(srcFile, externalCanon, relPath)
                            updatedBaseline[relPath] = FastGameMetaEntry(size = size, mtimeMs = mtime)
                            syncedCount++
                            syncedBytes += size
                        } catch (err: Throwable) {
                            if (firstError == null) firstError = err
                        }
                        return FileVisitResult.CONTINUE
                    }
                },
            )

            val err = firstError
            if (err != null) {
                val errMsg = err.message?.takeIf { it.isNotBlank() } ?: "写入外部存储失败"
                recordSyncFailureState(fastDir, normExternal, meta, updatedBaseline, errMsg)
                Result.failure(IllegalStateException(errMsg, err))
            } else {
                val now = System.currentTimeMillis()
                val skippedWarning = if (skippedLarge.isNotEmpty()) {
                    val preview = skippedLarge.take(3).joinToString("、")
                    "存在超过 32 MiB 的变动文件未自动回写（$preview），请手动导出或备份后再释放"
                } else {
                    null
                }
                val okMeta = meta.copy(
                    lastSyncedAtEpochMs = now,
                    lastSyncErrorZh = skippedWarning,
                    baselineFiles = updatedBaseline,
                )
                writeMetaFileVerified(fastDir, okMeta)
                publishState(
                    normExternal,
                    okMeta.toReadyState(fastDir).let { st ->
                        if (keepPhase != null) st.copy(phase = keepPhase) else st
                    },
                )
                Result.success(
                    FastSaveSyncResult(
                        syncedFileCount = syncedCount,
                        syncedBytes = syncedBytes,
                        skippedLargeFiles = skippedLarge,
                    ),
                )
            }
        } catch (ce: CancellationException) {
            publishState(normExternal, meta.toReadyState(fastDir))
            throw ce
        } catch (t: Throwable) {
            val errMsg = t.message?.takeIf { it.isNotBlank() } ?: "同步存档时发生 I/O 异常"
            recordSyncFailureState(fastDir, normExternal, meta, updatedBaseline, errMsg)
            Result.failure(IllegalStateException(errMsg, t))
        }
    }

    private fun recordSyncFailureState(
        fastDir: File,
        normExternal: String,
        originalMeta: FastGameMeta,
        updatedBaseline: Map<String, FastGameMetaEntry>,
        errMsg: String,
    ) {
        val failedMeta = originalMeta.copy(
            baselineFiles = updatedBaseline,
            lastSyncErrorZh = errMsg,
        )
        val persisted = runCatching { writeMetaFileVerified(fastDir, failedMeta) }.isSuccess
        val finalMsg = if (persisted) errMsg else "$errMsg（且更新本地清单失败，请检查内部存储余量）"
        publishState(normExternal, failedMeta.copy(lastSyncErrorZh = finalMsg).toReadyState(fastDir))
    }

    private fun copyFileAtomicallyToExternal(
        srcFile: File,
        externalCanon: File,
        relPath: String,
    ) {
        require(!relPath.startsWith("/") && relPath.split('/').none { it == ".." || it.isEmpty() }) {
            "非法相对路径：$relPath"
        }
        val destFile = File(externalCanon, relPath)
        ArchiveExtractor.assertNoSymlinkAncestors(externalCanon, destFile)
        val parent = destFile.parentFile ?: externalCanon
        parent.mkdirs()
        val parentCanon = parent.canonicalFile
        if (parentCanon.path != externalCanon.path &&
            !parentCanon.path.startsWith(externalCanon.path + File.separator)
        ) {
            throw SecurityException("目标回写路径越出原游戏目录：$relPath")
        }
        if (Files.isSymbolicLink(destFile.toPath())) {
            throw SecurityException("拒绝覆盖符号链接目标：$relPath")
        }

        val tmpFile = File(parentCanon, "$TEMP_PREFIX${UUID.randomUUID().toString().take(8)}")
        try {
            FileInputStream(srcFile).use { input ->
                FileOutputStream(tmpFile).use { output ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val n = input.read(buf)
                        if (n <= 0) break
                        output.write(buf, 0, n)
                    }
                    output.fd.sync()
                }
            }
            try {
                Files.move(
                    tmpFile.toPath(),
                    destFile.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE,
                )
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(
                    tmpFile.toPath(),
                    destFile.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                )
            }
        } finally {
            if (tmpFile.exists()) {
                runCatching { Files.deleteIfExists(tmpFile.toPath()) }
            }
        }
    }

    private suspend fun collectSourceFiles(sourceCanon: File): List<SourceFileEntry> {
        val rootPath = sourceCanon.toPath().toAbsolutePath().normalize()
        val entries = mutableListOf<SourceFileEntry>()
        Files.walkFileTree(
            rootPath,
            object : SimpleFileVisitor<Path>() {
                override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
                    return if (attrs.isSymbolicLink) FileVisitResult.SKIP_SUBTREE else FileVisitResult.CONTINUE
                }

                override fun visitFile(filePath: Path, attrs: BasicFileAttributes): FileVisitResult {
                    if (attrs.isSymbolicLink || !attrs.isRegularFile) return FileVisitResult.CONTINUE
                    val name = filePath.fileName?.toString().orEmpty()
                    if (name == META_FILENAME || name.startsWith(TEMP_PREFIX)) return FileVisitResult.CONTINUE
                    val rel = rootPath.relativize(filePath).toString().replace(File.separatorChar, '/')
                    entries.add(SourceFileEntry(filePath.toFile(), rel, attrs.size()))
                    return FileVisitResult.CONTINUE
                }
            },
        )
        currentCoroutineContext().ensureActive()
        return entries
    }

    private fun swapStagingIntoTarget(staging: File, target: File, dirKey: String) {
        val hadOld = Files.exists(target.toPath(), LinkOption.NOFOLLOW_LINKS)
        val backupName = ".$dirKey.bak_${UUID.randomUUID().toString().take(8)}"
        val backup = File(fastGamesRoot, backupName)
        if (hadOld) {
            activeTempEntries.add(backupName)
        }
        try {
            if (hadOld) {
                moveDirAtomicOrRename(target, backup)
            }
            try {
                moveDirAtomicOrRename(staging, target)
            } catch (err: Throwable) {
                if (hadOld && backup.exists()) {
                    runCatching { moveDirAtomicOrRename(backup, target) }
                }
                throw err
            }
            if (hadOld && backup.exists()) {
                runCatching { ArchiveExtractor.deleteRecursivelyNoFollow(backup) }
            }
        } finally {
            if (hadOld) activeTempEntries.remove(backupName)
        }
    }

    private fun moveDirAtomicOrRename(src: File, dst: File) {
        try {
            Files.move(src.toPath(), dst.toPath(), StandardCopyOption.ATOMIC_MOVE)
        } catch (_: AtomicMoveNotSupportedException) {
            if (!src.renameTo(dst)) {
                Files.move(src.toPath(), dst.toPath())
            }
        }
    }

    private fun readValidatedMeta(
        fastDir: File,
        expectedDirKey: String,
        expectedNormExternal: String,
    ): FastGameMeta? {
        val meta = readMeta(fastDir) ?: return null
        if (meta.schemaVersion != SUPPORTED_SCHEMA_VERSION) return null
        if (meta.dirKey != expectedDirKey) return null
        if (normalizeExternalPath(meta.sourceDirPath) != expectedNormExternal) return null
        return meta
    }

    private fun readMeta(fastDir: File): FastGameMeta? {
        val metaFile = File(fastDir, META_FILENAME)
        if (runCatching { ArchiveExtractor.assertNoSymlinkAncestors(fastGamesRoot, metaFile) }.isFailure) {
            return null
        }
        val path = metaFile.toPath()
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) || metaFile.length() > MAX_META_BYTES) {
            return null
        }
        return runCatching {
            json.decodeFromString<FastGameMeta>(metaFile.readText(Charsets.UTF_8))
        }.getOrNull()
    }

    private fun writeMetaFileVerified(dir: File, meta: FastGameMeta) {
        val encoded = json.encodeToString(meta)
        val encodedBytes = encoded.toByteArray(Charsets.UTF_8)
        require(encodedBytes.size <= MAX_META_BYTES) {
            "目录文件清单体积（${formatByteSizeZh(encodedBytes.size.toLong())}）超过安全上限，无法提交内部高速副本"
        }
        val metaFile = File(dir, META_FILENAME)
        ArchiveExtractor.safeWriteTextNoFollow(
            rootDir = fastGamesRoot,
            target = metaFile,
            content = encoded,
        )
        val roundTrip = readMeta(dir)
        check(
            roundTrip != null &&
                roundTrip.schemaVersion == meta.schemaVersion &&
                roundTrip.dirKey == meta.dirKey,
        ) {
            "写入内部高速清单后回读校验失败"
        }
    }

    private fun FastGameMeta.toReadyState(fastDir: File): FastGameStorageState = FastGameStorageState(
        dirKey = dirKey,
        externalDirPath = normalizeExternalPath(sourceDirPath),
        fastDirPath = fastDir.absolutePath,
        phase = FastGameCopyPhase.READY,
        totalBytes = totalBytes,
        fileCount = fileCount,
        copiedAtEpochMs = copiedAtEpochMs,
        lastSyncedAtEpochMs = lastSyncedAtEpochMs,
        lastSyncErrorZh = lastSyncErrorZh,
        progress = null,
    )

    private fun publishState(normExternal: String, state: FastGameStorageState) {
        _states.update { it + (normExternal to state) }
    }

    private fun updateCopyProgress(normExternal: String, progress: FastGameCopyProgress) {
        _states.update { current ->
            val existing = current[normExternal] ?: return@update current
            if (existing.phase != FastGameCopyPhase.COPYING) return@update current
            current + (normExternal to existing.copy(progress = progress))
        }
    }

    private fun removeState(normExternal: String) {
        _states.update { it - normExternal }
    }

    private fun restoreStateAfterFailure(normExternal: String, previousState: FastGameStorageState?) {
        val dirKey = computeDirKey(File(normExternal))
        val existingFastDir = File(fastGamesRoot, dirKey)
        val diskMeta = readValidatedMeta(existingFastDir, expectedDirKey = dirKey, expectedNormExternal = normExternal)
        if (diskMeta != null) {
            publishState(normExternal, diskMeta.toReadyState(existingFastDir))
        } else if (previousState != null && previousState.isReady && existingFastDir.isDirectory) {
            publishState(normExternal, previousState)
        } else {
            removeState(normExternal)
        }
    }

    companion object {
        const val META_FILENAME = ".shiori_fast_meta.json"
        private const val SUPPORTED_SCHEMA_VERSION = 1
        private const val TEMP_PREFIX = ".shiori_tmp_"
        private const val COPY_BUFFER_BYTES = 256 * 1024
        private const val PROGRESS_EMIT_INTERVAL_BYTES = 1024L * 1024L
        const val MIN_SAFETY_MARGIN_BYTES = 512L * 1024 * 1024
        const val MAX_SYNC_FILE_BYTES = 32L * 1024 * 1024
        internal const val MAX_META_BYTES = 16L * 1024 * 1024
        private val DIR_KEY_REGEX = Regex("^[0-9a-f]{16}$")
        private val BAK_DIR_REGEX = Regex("^\\.([0-9a-f]{16})\\.bak_[A-Za-z0-9-]+$")

        private val TRANSIENT_SYNC_IGNORE_NAMES = setOf(
            "d3d9.log",
            "d3d11.log",
            "dxgi.log",
            "wined3d.log",
            "cnc-ddraw.log",
            "ddraw.log",
            "vulkan_wrapper.log",
        )
        private val NEVER_WRITEBACK_BINARY_EXTENSIONS = setOf(
            ".exe",
            ".dll",
            ".sys",
            ".ocx",
            ".ax",
        )
        private const val CORRUPT_META_WARNING_ZH =
            "检测到内部高速目录清单缺失、损坏或与作品不匹配；已回退原外部目录运行并保留残留目录以防丢档"

        fun normalizeExternalPath(path: String): String =
            runCatching { File(path).canonicalFile.absolutePath }
                .getOrElse { File(path).absoluteFile.normalize().path }

        fun computeDirKey(externalDir: File): String {
            val canonical = normalizeExternalPath(externalDir.path)
            val digest = MessageDigest.getInstance("SHA-256").digest(canonical.toByteArray(Charsets.UTF_8))
            return digest.take(8).joinToString("") { "%02x".format(it) }
        }

        fun computeRequiredSafetyMarginBytes(sourceBytes: Long): Long =
            maxOf(MIN_SAFETY_MARGIN_BYTES, sourceBytes / 10L)

        private fun queryAvailableBytes(root: File): Long {
            root.mkdirs()
            return runCatching { StatFs(root.absolutePath).availableBytes }.getOrDefault(0L)
        }

        internal fun shouldIgnoreForSync(relativePath: String): Boolean {
            val fileName = relativePath.substringAfterLast('/').lowercase(Locale.ROOT)
            if (fileName == META_FILENAME || fileName.startsWith(TEMP_PREFIX)) return true
            if (fileName in TRANSIENT_SYNC_IGNORE_NAMES) return true
            if (fileName.endsWith(".dxvk-cache")) return true
            if (NEVER_WRITEBACK_BINARY_EXTENSIONS.any { fileName.endsWith(it) }) return true
            return false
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
