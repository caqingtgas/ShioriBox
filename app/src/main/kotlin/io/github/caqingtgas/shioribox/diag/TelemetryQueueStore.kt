package io.github.caqingtgas.shioribox.diag

import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.zip.ZipFile

@Serializable
data class QueuedTelemetryItem(
    val bundleId: String,
    val sessionId: String,
    val trigger: String,
    val zipFileName: String,
    val sizeBytes: Long,
    val sha256Hex: String,
    val appVersion: String,
    val deviceLabel: String,
    val createdAtEpochMs: Long,
    val attempts: Int = 0,
    val lastError: String? = null,
    val nextRetryAfterEpochMs: Long = 0L,
    val holdManualOnly: Boolean = false,
    val pairingGeneration: Long = 0L,
    val targetOrigin: String = "",
)

@Serializable
private data class TelemetryQueueState(
    val pending: List<QueuedTelemetryItem> = emptyList(),
    val uploadedBundleIds: List<String> = emptyList(),
    val lastUploadStatus: String? = null,
    val lastUploadEpochMs: Long = 0L,
    val minAcceptedGeneration: Long = 0L,
    val authenticationErrorCode: Int? = null,
)

class TelemetryQueueStore(
    private val queueDir: File,
    private val maxBundles: Int = DEFAULT_MAX_BUNDLES,
    private val maxTotalBytes: Long = DEFAULT_MAX_TOTAL_BYTES,
    private val maxUploadedHistory: Int = DEFAULT_MAX_UPLOADED_HISTORY,
) {
    private val lock = Any()
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        prettyPrint = false
    }
    private val stateFile: File get() = File(queueDir, STATE_FILE_NAME)

    init {
        // One store per process. Do this before the first pack, never during ordinary reconciliation.
        removeStagingFiles()
    }

    private fun removeStagingFiles() {
        if (!Files.isDirectory(queueDir.toPath(), LinkOption.NOFOLLOW_LINKS)) return
        queueDir.listFiles().orEmpty().forEach { file ->
            val name = file.name
            if ((name.startsWith(".tmp-") && name.endsWith(".zip")) ||
                (name.startsWith(".staging_") && name.endsWith(".tmp"))
            ) {
                if (Files.isRegularFile(file.toPath(), LinkOption.NOFOLLOW_LINKS)) {
                    runCatching { Files.deleteIfExists(file.toPath()) }
                }
            }
        }
    }

    fun allocateZipFile(bundleId: String): File {
        queueDir.mkdirs()
        val safeId = IncrementalTelemetryPacker.sanitizeBundleId(bundleId)
        return File(queueDir, "$safeId.zip")
    }

    /**
     * Allocates a hidden staging file inside [queueDir] that cannot be adopted as an orphan
     * bundle until [enqueueStaged] validates pairing generation and commits it atomically.
     */
    fun allocateStagingZipFile(bundleId: String, pairingGeneration: Long): File {
        queueDir.mkdirs()
        val safeId = IncrementalTelemetryPacker.sanitizeBundleId(bundleId)
        return File(queueDir, ".staging_${safeId}_g${pairingGeneration}_${System.nanoTime()}.tmp")
    }

    fun resolveZipFile(item: QueuedTelemetryItem): File {
        val name = item.zipFileName
        require(name.isNotBlank() && name != "." && name != ".." && !name.contains('/') && !name.contains('\\')) {
            "Invalid queued zip file name: $name"
        }
        val resolved = File(queueDir, name)
        require(resolved.toPath().toAbsolutePath().normalize().parent == queueDir.toPath().toAbsolutePath().normalize()) {
            "Queued zip path escaped queueDir: $name"
        }
        return resolved
    }

    fun isAlreadyUploaded(bundleId: String): Boolean = synchronized(lock) {
        val state = readStateLocked()
        bundleId in state.uploadedBundleIds
    }

    fun enqueue(item: QueuedTelemetryItem): Boolean = synchronized(lock) {
        queueDir.mkdirs()
        val zipFile = runCatching { resolveZipFile(item) }.getOrNull() ?: return false
        if (!Files.isRegularFile(zipFile.toPath(), LinkOption.NOFOLLOW_LINKS)) {
            return false
        }
        val actualSize = runCatching { Files.size(zipFile.toPath()) }.getOrDefault(item.sizeBytes)
        val normalizedItem = item.copy(sizeBytes = actualSize)

        val current = reconcileQueueFilesLocked(
            state = readStateLocked(),
            excludeFileName = normalizedItem.zipFileName,
        )
        if (normalizedItem.pairingGeneration < current.minAcceptedGeneration) {
            val referencedByExisting = current.pending.any { it.zipFileName == normalizedItem.zipFileName }
            if (!referencedByExisting) {
                deleteZipSafelyLocked(normalizedItem.zipFileName)
            }
            return false
        }
        val duplicateInUploaded = normalizedItem.bundleId in current.uploadedBundleIds
        val duplicateInPending = current.pending.any { it.bundleId == normalizedItem.bundleId }
        if (duplicateInUploaded || duplicateInPending) {
            val referencedByExisting = current.pending.any { it.zipFileName == normalizedItem.zipFileName }
            if (!referencedByExisting) {
                deleteZipSafelyLocked(normalizedItem.zipFileName)
            }
            return false
        }

        val updatedPending = current.pending.toMutableList()
        updatedPending.add(normalizedItem)

        while (updatedPending.size > maxBundles || updatedPending.sumOf { it.sizeBytes } > maxTotalBytes) {
            if (updatedPending.isEmpty()) break
            val evicted = updatedPending.removeAt(0)
            deleteZipSafelyLocked(evicted.zipFileName)
        }

        val updated = current.copy(pending = updatedPending)
        writeStateLocked(updated)
        updatedPending.any { it.bundleId == normalizedItem.bundleId }
    }

    /**
     * Atomically validates [isAuthorizedLocked] and [item.pairingGeneration] under the queue lock
     * before promoting [stagedFile] to its final queued ZIP filename. On rejection or failure,
     * [stagedFile] is unconditionally deleted so stale/unpaired captures can never materialize.
     */
    fun enqueueStaged(
        item: QueuedTelemetryItem,
        stagedFile: File,
        isAuthorizedLocked: () -> Boolean = { true },
    ): Boolean = synchronized(lock) {
        val stagedPath = stagedFile.toPath()
        try {
            queueDir.mkdirs()
            if (!Files.isRegularFile(stagedPath, LinkOption.NOFOLLOW_LINKS)) {
                return@synchronized false
            }
            if (!isAuthorizedLocked()) {
                return@synchronized false
            }
            val targetZip = runCatching { resolveZipFile(item) }.getOrNull() ?: return@synchronized false
            val current = reconcileQueueFilesLocked(
                state = readStateLocked(),
                excludeFileName = item.zipFileName,
            )
            if (item.pairingGeneration < current.minAcceptedGeneration) {
                return@synchronized false
            }
            val duplicateInUploaded = item.bundleId in current.uploadedBundleIds
            val duplicateInPending = current.pending.any { it.bundleId == item.bundleId }
            if (duplicateInUploaded || duplicateInPending) {
                return@synchronized false
            }

            val actualSize = runCatching { Files.size(stagedPath) }.getOrDefault(item.sizeBytes)
            val normalizedItem = item.copy(sizeBytes = actualSize)
            val targetPath = targetZip.toPath()
            try {
                Files.move(
                    stagedPath,
                    targetPath,
                    StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING,
                )
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(stagedPath, targetPath, StandardCopyOption.REPLACE_EXISTING)
            }

            val updatedPending = current.pending.toMutableList()
            updatedPending.add(normalizedItem)
            while (updatedPending.size > maxBundles || updatedPending.sumOf { it.sizeBytes } > maxTotalBytes) {
                if (updatedPending.isEmpty()) break
                val evicted = updatedPending.removeAt(0)
                deleteZipSafelyLocked(evicted.zipFileName)
            }
            writeStateLocked(current.copy(pending = updatedPending))
            updatedPending.any { it.bundleId == normalizedItem.bundleId }
        } finally {
            runCatching { Files.deleteIfExists(stagedPath) }
        }
    }

    /**
     * Re-validates right before automatic HTTP transmission that [bundleId] is still queued,
     * not held for manual-only review, and belongs to [expectedGeneration] & [expectedOrigin].
     */
    fun findAutoSendEligibleById(
        bundleId: String,
        expectedGeneration: Long,
        expectedOrigin: String,
    ): QueuedTelemetryItem? = synchronized(lock) {
        val current = reconcileQueueFilesLocked(readStateLocked())
        val item = current.pending.firstOrNull { it.bundleId == bundleId } ?: return@synchronized null
        if (current.authenticationErrorCode != null || item.holdManualOnly) return@synchronized null
        if (item.pairingGeneration < current.minAcceptedGeneration) return@synchronized null
        if (item.pairingGeneration > 0L && item.pairingGeneration != expectedGeneration) return@synchronized null
        if (item.targetOrigin.isNotBlank() && item.targetOrigin != expectedOrigin) return@synchronized null
        item
    }

    fun peekEligible(
        nowEpochMs: Long = System.currentTimeMillis(),
        ignoreBackoff: Boolean = false,
        includeManualOnly: Boolean = false,
        expectedGeneration: Long? = null,
    ): List<QueuedTelemetryItem> = synchronized(lock) {
        val current = reconcileQueueFilesLocked(readStateLocked())
        if (!includeManualOnly && current.authenticationErrorCode != null) return@synchronized emptyList()
        current.pending.filter { item ->
            val autoEligible = !item.holdManualOnly &&
                item.pairingGeneration >= current.minAcceptedGeneration &&
                (expectedGeneration == null || item.pairingGeneration == 0L || item.pairingGeneration == expectedGeneration)
            (includeManualOnly || autoEligible) &&
                (ignoreBackoff || item.nextRetryAfterEpochMs <= nowEpochMs)
        }
    }

    fun findPendingById(bundleId: String): QueuedTelemetryItem? = synchronized(lock) {
        val current = reconcileQueueFilesLocked(readStateLocked())
        current.pending.firstOrNull { it.bundleId == bundleId }
    }

    fun earliestNextRetryEpochMs(
        includeManualOnly: Boolean = false,
        expectedGeneration: Long? = null,
    ): Long? = synchronized(lock) {
        val current = reconcileQueueFilesLocked(readStateLocked())
        if (!includeManualOnly && current.authenticationErrorCode != null) return@synchronized null
        current.pending
            .filter { item ->
                includeManualOnly || (
                    !item.holdManualOnly &&
                        item.pairingGeneration >= current.minAcceptedGeneration &&
                        (expectedGeneration == null || item.pairingGeneration == 0L || item.pairingGeneration == expectedGeneration)
                    )
            }
            .minOfOrNull { it.nextRetryAfterEpochMs }
    }

    /**
     * Marks all currently pending bundles as manual-only across restarts so cross-origin endpoint
     * switches never automatically forward historical bundles to a different destination.
     */
    fun markAllPendingManualOnly(): Int = synchronized(lock) {
        val current = reconcileQueueFilesLocked(readStateLocked())
        var marked = 0
        val updated = current.pending.map { item ->
            if (!item.holdManualOnly) {
                marked++
                item.copy(holdManualOnly = true)
            } else {
                item
            }
        }
        if (marked > 0) {
            writeStateLocked(current.copy(pending = updated))
        }
        marked
    }

    /**
     * Atomically marks existing pending bundles as manual-only and raises [minAcceptedGeneration]
     * so any in-flight capture packed for the previous endpoint/generation is rejected before enqueue.
     */
    fun invalidateOnEndpointSwitch(newGeneration: Long): Int = synchronized(lock) {
        val current = reconcileQueueFilesLocked(readStateLocked())
        var marked = 0
        val updated = current.pending.map { item ->
            if (!item.holdManualOnly) {
                marked++
                item.copy(holdManualOnly = true)
            } else {
                item
            }
        }
        val nextFloor = maxOf(current.minAcceptedGeneration, newGeneration)
        if (marked > 0 || nextFloor != current.minAcceptedGeneration || current.authenticationErrorCode != null) {
            writeStateLocked(
                current.copy(
                    pending = updated,
                    minAcceptedGeneration = nextFloor,
                    authenticationErrorCode = null,
                    lastUploadStatus = current.lastUploadStatus.takeIf { current.authenticationErrorCode == null },
                ),
            )
        }
        marked
    }

    /**
     * Atomically wipes all queued & staging files and raises [minAcceptedGeneration] so neither
     * late in-flight tasks nor a subsequent process restart can resurrect pre-unpair bundles.
     */
    fun invalidateOnUnpair(newGeneration: Long): Int = synchronized(lock) {
        val current = reconcileQueueFilesLocked(readStateLocked())
        val count = current.pending.size
        for (item in current.pending) {
            deleteZipSafelyLocked(item.zipFileName)
        }
        deleteQueueFiles()
        val nextFloor = maxOf(current.minAcceptedGeneration, newGeneration)
        writeStateLocked(
            current.copy(
                pending = emptyList(),
                minAcceptedGeneration = nextFloor,
                authenticationErrorCode = null,
                lastUploadStatus = if (count > 0) "已清空 $count 份待上传诊断包" else null,
            ),
        )
        count
    }

    fun markUploaded(
        bundleId: String,
        statusText: String,
        nowEpochMs: Long = System.currentTimeMillis(),
    ) = synchronized(lock) {
        val current = readStateLocked()
        val removedItems = current.pending.filter { it.bundleId == bundleId }
        val remaining = current.pending.filterNot { it.bundleId == bundleId }
        for (item in removedItems) {
            deleteZipSafelyLocked(item.zipFileName)
        }

        val history = current.uploadedBundleIds.filterNot { it == bundleId }.toMutableList()
        history.add(bundleId)
        while (history.size > maxUploadedHistory) {
            history.removeAt(0)
        }

        writeStateLocked(
            current.copy(
                pending = remaining,
                uploadedBundleIds = history,
                authenticationErrorCode = null,
                lastUploadStatus = statusText,
                lastUploadEpochMs = nowEpochMs,
            ),
        )
    }

    fun dropUnretryable(
        bundleId: String,
        statusText: String,
        nowEpochMs: Long = System.currentTimeMillis(),
    ) = synchronized(lock) {
        val current = readStateLocked()
        val removedItems = current.pending.filter { it.bundleId == bundleId }
        val remaining = current.pending.filterNot { it.bundleId == bundleId }
        for (item in removedItems) {
            deleteZipSafelyLocked(item.zipFileName)
        }
        writeStateLocked(
            current.copy(
                pending = remaining,
                lastUploadStatus = statusText,
                lastUploadEpochMs = nowEpochMs,
            ),
        )
    }

    /** Preserve every bundle, including new ones, until re-pairing or a successful manual retry. */
    fun recordAuthenticationFailure(
        expectedGeneration: Long,
        httpCode: Int,
        errorText: String,
        nowEpochMs: Long = System.currentTimeMillis(),
    ) = synchronized(lock) {
        require(httpCode == 401 || httpCode == 403)
        val state = readStateLocked()
        if (expectedGeneration < state.minAcceptedGeneration) return@synchronized
        writeStateLocked(state.copy(
            authenticationErrorCode = httpCode,
            lastUploadStatus = errorText,
            lastUploadEpochMs = nowEpochMs,
        ))
    }

    fun recordRetryableFailure(
        bundleId: String,
        errorText: String,
        nextRetryAfterEpochMs: Long,
        nowEpochMs: Long = System.currentTimeMillis(),
    ) = synchronized(lock) {
        val current = readStateLocked()
        if (current.pending.none { it.bundleId == bundleId }) return@synchronized
        val updated = current.pending.map { item ->
            if (item.bundleId == bundleId) {
                item.copy(
                    attempts = item.attempts + 1,
                    lastError = errorText,
                    nextRetryAfterEpochMs = nextRetryAfterEpochMs,
                )
            } else {
                item
            }
        }
        writeStateLocked(
            current.copy(
                pending = updated,
                lastUploadStatus = errorText,
                lastUploadEpochMs = nowEpochMs,
            ),
        )
    }

    private fun deleteQueueFiles() {
        if (!Files.isDirectory(queueDir.toPath(), LinkOption.NOFOLLOW_LINKS)) return
        removeStagingFiles()
        // Also remove any orphaned non-hidden .zip files in queueDir.
        queueDir.listFiles()?.forEach { f ->
            if (!f.name.startsWith(".") &&
                f.name.endsWith(".zip", ignoreCase = true) &&
                Files.isRegularFile(f.toPath(), LinkOption.NOFOLLOW_LINKS)
            ) {
                runCatching { Files.deleteIfExists(f.toPath()) }
            }
        }
    }

    fun clearAll(): Int = synchronized(lock) {
        val current = reconcileQueueFilesLocked(readStateLocked())
        val count = current.pending.size
        for (item in current.pending) {
            deleteZipSafelyLocked(item.zipFileName)
        }
        deleteQueueFiles()
        writeStateLocked(
            current.copy(
                pending = emptyList(),
                lastUploadStatus = if (count > 0) "已清空 $count 份待上传诊断包" else current.lastUploadStatus,
            ),
        )
        count
    }

    fun snapshotStatus(isUploading: Boolean = false): TelemetryQueueStatus = synchronized(lock) {
        val current = reconcileQueueFilesLocked(readStateLocked())
        TelemetryQueueStatus(
            pendingCount = current.pending.size,
            pendingBytes = current.pending.sumOf { it.sizeBytes },
            isUploading = isUploading,
            lastUploadStatus = current.lastUploadStatus,
            lastUploadEpochMs = current.lastUploadEpochMs,
            authenticationErrorCode = current.authenticationErrorCode,
        )
    }

    private fun readStateLocked(): TelemetryQueueState {
        val f = stateFile
        if (!Files.isRegularFile(f.toPath(), LinkOption.NOFOLLOW_LINKS)) {
            return TelemetryQueueState()
        }
        return runCatching {
            json.decodeFromString<TelemetryQueueState>(f.readText(Charsets.UTF_8))
        }.getOrDefault(TelemetryQueueState())
    }

    private fun reconcileQueueFilesLocked(
        state: TelemetryQueueState,
        excludeFileName: String? = null,
    ): TelemetryQueueState {
        var changed = false
        val valid = state.pending.filter { item ->
            val zip = runCatching { resolveZipFile(item) }.getOrNull()
            zip != null && Files.isRegularFile(zip.toPath(), LinkOption.NOFOLLOW_LINKS)
        }.toMutableList()
        if (valid.size != state.pending.size) {
            changed = true
        }

        // Adopt any completed non-hidden <bundleId>.zip left in queueDir if process died between
        // atomic zip rename and queue_state.json update, skipping the in-flight enqueue target.
        val knownFiles = valid.map { it.zipFileName }.toHashSet()
        val knownIds = (valid.map { it.bundleId } + state.uploadedBundleIds).toHashSet()
        if (Files.isDirectory(queueDir.toPath(), LinkOption.NOFOLLOW_LINKS)) {
            val orphans = queueDir.listFiles { f ->
                !f.name.startsWith(".") &&
                    f.name.endsWith(".zip", ignoreCase = true) &&
                    f.name != excludeFileName &&
                    f.name !in knownFiles &&
                    Files.isRegularFile(f.toPath(), LinkOption.NOFOLLOW_LINKS)
            }?.sortedBy { it.lastModified() }.orEmpty()
            for (orphan in orphans) {
                val candidateId = orphan.name.removeSuffix(".zip")
                if (candidateId in knownIds) {
                    runCatching { Files.deleteIfExists(orphan.toPath()) }
                    continue
                }
                val adopted = buildAdoptedItem(orphan, candidateId)
                if (adopted != null) {
                    if (adopted.pairingGeneration < state.minAcceptedGeneration) {
                        runCatching { Files.deleteIfExists(orphan.toPath()) }
                        continue
                    }
                    valid.add(adopted)
                    knownIds.add(adopted.bundleId)
                    changed = true
                }
            }
        }

        while (valid.size > maxBundles || valid.sumOf { it.sizeBytes } > maxTotalBytes) {
            if (valid.isEmpty()) break
            val evicted = valid.removeAt(0)
            deleteZipSafelyLocked(evicted.zipFileName)
            changed = true
        }

        if (!changed) return state
        val cleaned = state.copy(pending = valid)
        writeStateLocked(cleaned)
        return cleaned
    }

    private fun buildAdoptedItem(zipFile: File, fallbackBundleId: String): QueuedTelemetryItem? = runCatching {
        val size = Files.size(zipFile.toPath())
        if (size <= 22L) return@runCatching null
        val sha256 = computeFileSha256Hex(zipFile)
        var bundleId = IncrementalTelemetryPacker.sanitizeBundleId(fallbackBundleId)
        var sessionId = ""
        var trigger = "recovered"
        var appVersion = ""
        var deviceLabel = ""
        var pairingGeneration = 0L
        var targetOrigin = ""
        ZipFile(zipFile).use { zf ->
            val metaEntry = zf.getEntry("metadata.json") ?: return@runCatching null
            val metaText = zf.getInputStream(metaEntry).bufferedReader(Charsets.UTF_8).use { it.readText() }
            val obj = json.parseToJsonElement(metaText) as? kotlinx.serialization.json.JsonObject
            if (obj != null) {
                (obj["bundleId"] as? kotlinx.serialization.json.JsonPrimitive)?.content?.takeIf { it.isNotBlank() }
                    ?.let { bundleId = IncrementalTelemetryPacker.sanitizeBundleId(it) }
                (obj["sessionId"] as? kotlinx.serialization.json.JsonPrimitive)?.content?.let { sessionId = it }
                (obj["trigger"] as? kotlinx.serialization.json.JsonPrimitive)?.content?.let { trigger = it }
                (obj["appVersionName"] as? kotlinx.serialization.json.JsonPrimitive)?.content?.let { appVersion = it }
                (obj["device"] as? kotlinx.serialization.json.JsonPrimitive)?.content?.let { deviceLabel = it }
                (obj["pairingGeneration"] as? kotlinx.serialization.json.JsonPrimitive)?.content?.toLongOrNull()
                    ?.let { pairingGeneration = it }
                (obj["targetOrigin"] as? kotlinx.serialization.json.JsonPrimitive)?.content?.let { targetOrigin = it }
            }
        }
        QueuedTelemetryItem(
            bundleId = bundleId,
            sessionId = sessionId,
            trigger = trigger,
            zipFileName = zipFile.name,
            sizeBytes = size,
            sha256Hex = sha256,
            appVersion = appVersion,
            deviceLabel = deviceLabel,
            createdAtEpochMs = zipFile.lastModified().takeIf { it > 0L } ?: System.currentTimeMillis(),
            pairingGeneration = pairingGeneration,
            targetOrigin = targetOrigin,
        )
    }.getOrNull()

    private fun computeFileSha256Hex(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buf = ByteArray(16 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                md.update(buf, 0, n)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    private fun writeStateLocked(state: TelemetryQueueState) {
        queueDir.mkdirs()
        val encoded = json.encodeToString(state)
        val tmpPath = Files.createTempFile(queueDir.toPath(), ".queue_state_", ".tmp")
        try {
            tmpPath.toFile().writeText(encoded, Charsets.UTF_8)
            val targetPath = stateFile.toPath()
            try {
                Files.move(
                    tmpPath,
                    targetPath,
                    StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING,
                )
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(tmpPath, targetPath, StandardCopyOption.REPLACE_EXISTING)
            }
        } finally {
            runCatching { Files.deleteIfExists(tmpPath) }
        }
    }

    private fun deleteZipSafelyLocked(zipFileName: String) {
        if (zipFileName.isBlank() || zipFileName == "." || zipFileName == ".." ||
            zipFileName.contains('/') || zipFileName.contains('\\')
        ) return
        val file = File(queueDir, zipFileName)
        if (file.toPath().toAbsolutePath().normalize().parent != queueDir.toPath().toAbsolutePath().normalize()) return
        runCatching { Files.deleteIfExists(file.toPath()) }
    }

    companion object {
        const val DEFAULT_MAX_BUNDLES: Int = 20
        const val DEFAULT_MAX_TOTAL_BYTES: Long = 64L * 1024L * 1024L
        const val DEFAULT_MAX_UPLOADED_HISTORY: Int = 200
        private const val STATE_FILE_NAME = "queue_state.json"
    }
}
