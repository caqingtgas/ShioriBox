package io.github.caqingtgas.shioribox.core.rules

import java.io.File
import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

data class HotfixRulesState(
    val activeBundle: HotfixRulesBundle? = null,
    val lastCheckEpochMs: Long = 0L,
    val lastEtag: String? = null,
    val blockedVersions: Set<Long> = emptySet(),
    val lastErrorZh: String? = null,
    val quarantinedVersion: Long? = null,
)

class HotfixRulesStore(
    private val rulesDir: File,
    private val appVersionCode: Int,
    private val publicKeySpkiBase64: String = HotfixRulesConstants.PINNED_P256_PUBLIC_KEY_SPKI_B64,
) {
    @Serializable
    private data class PersistedRulesMeta(
        val lastCheckEpochMs: Long = 0L,
        val lastEtag: String? = null,
        val blockedVersions: Set<Long> = emptySet(),
        val bootCrashCount: Int = 0,
        val bootCrashRulesVersion: Long? = null,
        val prepareCrashCount: Int = 0,
        val prepareCrashRulesVersion: Long? = null,
        val quarantinedVersion: Long? = null,
        val lastErrorZh: String? = null,
    )

    private data class DiskBundleOutcome(
        val bundle: HotfixRulesBundle? = null,
        val errorZh: String? = null,
    )

    private val lock = Any()
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        prettyPrint = true
    }

    private val activeRulesFile = File(rulesDir, ACTIVE_RULES_FILENAME)
    private val activeSigFile = File(rulesDir, ACTIVE_SIG_FILENAME)
    private val metaFile = File(rulesDir, META_FILENAME)

    fun loadState(): HotfixRulesState = synchronized(lock) {
        val dirPath = rulesDir.toPath()
        if (Files.isSymbolicLink(dirPath)) {
            return@synchronized HotfixRulesState(
                lastErrorZh = "规则目录异常（符号链接已被拒绝），已回退内置基线",
            )
        }
        val meta = readMetaLocked()
        val diskOutcome = loadVerifiedActiveBundleLocked(meta.blockedVersions)
        HotfixRulesState(
            activeBundle = diskOutcome.bundle,
            lastCheckEpochMs = meta.lastCheckEpochMs,
            lastEtag = meta.lastEtag,
            blockedVersions = meta.blockedVersions,
            lastErrorZh = diskOutcome.errorZh ?: meta.lastErrorZh,
            quarantinedVersion = meta.quarantinedVersion,
        )
    }

    fun applyVerifiedBundle(
        rawJsonBytes: ByteArray,
        signatureBase64: String,
        etag: String? = null,
        nowEpochMs: Long = System.currentTimeMillis(),
    ): RulesVerifyResult = synchronized(lock) {
        val meta = readMetaLocked()
        val currentActiveVersion = loadVerifiedActiveBundleLocked(meta.blockedVersions)
            .bundle?.rulesVersion ?: 0L
        val verified = HotfixRulesVerifier.parseAndValidate(
            rawJsonBytes = rawJsonBytes,
            signatureBase64 = signatureBase64,
            appVersionCode = appVersionCode,
            currentActiveRulesVersion = currentActiveVersion,
            blockedVersions = meta.blockedVersions,
            publicKeySpkiBase64 = publicKeySpkiBase64,
        )
        when (verified) {
            is RulesVerifyResult.Rejected -> {
                runCatching {
                    writeMetaLocked(
                        meta.copy(
                            lastCheckEpochMs = nowEpochMs,
                            lastErrorZh = verified.reason.take(MAX_ERROR_LENGTH),
                        ),
                    )
                }
                verified
            }

            is RulesVerifyResult.Valid -> {
                try {
                    atomicWritePairLocked(
                        rawJsonBytes = rawJsonBytes,
                        sigBytes = signatureBase64.trim().toByteArray(Charsets.UTF_8),
                    )
                    val sameVersionRefetch = currentActiveVersion > 0L &&
                        verified.bundle.rulesVersion == currentActiveVersion
                    writeMetaLocked(
                        meta.copy(
                            lastCheckEpochMs = nowEpochMs,
                            lastEtag = etag,
                            bootCrashCount = if (sameVersionRefetch) meta.bootCrashCount else 0,
                            bootCrashRulesVersion = if (sameVersionRefetch) meta.bootCrashRulesVersion else null,
                            prepareCrashCount = if (sameVersionRefetch) meta.prepareCrashCount else 0,
                            prepareCrashRulesVersion = if (sameVersionRefetch) meta.prepareCrashRulesVersion else null,
                            quarantinedVersion = null,
                            lastErrorZh = null,
                        ),
                    )
                    verified
                } catch (e: Exception) {
                    val reason = "规则文件原子写入失败：${e.message ?: e::class.simpleName}"
                    runCatching {
                        writeMetaLocked(
                            meta.copy(
                                lastCheckEpochMs = nowEpochMs,
                                lastErrorZh = reason.take(MAX_ERROR_LENGTH),
                            ),
                        )
                    }
                    RulesVerifyResult.Rejected(reason)
                }
            }
        }
    }

    fun recordCheckSuccessNoChange(
        etag: String?,
        nowEpochMs: Long = System.currentTimeMillis(),
    ) = synchronized(lock) {
        val meta = readMetaLocked()
        writeMetaLocked(
            meta.copy(
                lastCheckEpochMs = nowEpochMs,
                lastEtag = etag ?: meta.lastEtag,
                lastErrorZh = null,
            ),
        )
    }

    fun recordCheckFailure(
        errorZh: String,
        nowEpochMs: Long = System.currentTimeMillis(),
    ) = synchronized(lock) {
        val meta = readMetaLocked()
        writeMetaLocked(
            meta.copy(
                lastCheckEpochMs = nowEpochMs,
                lastErrorZh = errorZh.trim().take(MAX_ERROR_LENGTH).ifEmpty { "规则更新检查失败" },
            ),
        )
    }

    fun recordCrash(
        phase: HotfixHealthPhase,
        expectedRulesVersion: Long?,
    ): Long? = synchronized(lock) {
        if (expectedRulesVersion == null) return@synchronized null
        ensureSafeRulesDirLocked()
        val meta = readMetaLocked()
        val active = loadVerifiedActiveBundleLocked(meta.blockedVersions).bundle ?: return@synchronized null
        val version = active.rulesVersion
        if (version != expectedRulesVersion) return@synchronized null
        val nextCount = when (phase) {
            HotfixHealthPhase.APP_BOOT ->
                if (meta.bootCrashRulesVersion == version) meta.bootCrashCount + 1 else 1
            HotfixHealthPhase.GAME_PREPARE ->
                if (meta.prepareCrashRulesVersion == version) meta.prepareCrashCount + 1 else 1
        }
        if (nextCount >= CRASH_QUARANTINE_THRESHOLD) {
            val quarantinedJson = File(rulesDir, "quarantined_${version}.json")
            val quarantinedSig = File(rulesDir, "quarantined_${version}.json.sig")
            moveFileNoFollow(activeRulesFile, quarantinedJson)
            moveFileNoFollow(activeSigFile, quarantinedSig)
            val phaseLabel = if (phase == HotfixHealthPhase.APP_BOOT) "应用启动" else "游戏准备"
            writeMetaLocked(
                meta.copy(
                    blockedVersions = meta.blockedVersions + version,
                    bootCrashCount = 0,
                    bootCrashRulesVersion = null,
                    prepareCrashCount = 0,
                    prepareCrashRulesVersion = null,
                    quarantinedVersion = version,
                    lastErrorZh = "云端规则 v$version 连续${phaseLabel}异常，已自动隔离并回退内置基线",
                ),
            )
            version
        } else {
            val updatedMeta = when (phase) {
                HotfixHealthPhase.APP_BOOT -> meta.copy(
                    bootCrashCount = nextCount,
                    bootCrashRulesVersion = version,
                )
                HotfixHealthPhase.GAME_PREPARE -> meta.copy(
                    prepareCrashCount = nextCount,
                    prepareCrashRulesVersion = version,
                )
            }
            writeMetaLocked(updatedMeta)
            null
        }
    }

    fun markPhaseHealthy(
        phase: HotfixHealthPhase,
        expectedRulesVersion: Long?,
    ) = synchronized(lock) {
        if (expectedRulesVersion == null) return@synchronized
        val meta = readMetaLocked()
        val activeVersion = loadVerifiedActiveBundleLocked(meta.blockedVersions).bundle?.rulesVersion
            ?: return@synchronized
        if (expectedRulesVersion != activeVersion) {
            return@synchronized
        }
        when (phase) {
            HotfixHealthPhase.APP_BOOT -> {
                if (meta.bootCrashCount != 0 && (meta.bootCrashRulesVersion == null || meta.bootCrashRulesVersion == activeVersion)) {
                    writeMetaLocked(
                        meta.copy(
                            bootCrashCount = 0,
                            bootCrashRulesVersion = null,
                        ),
                    )
                }
            }
            HotfixHealthPhase.GAME_PREPARE -> {
                if (meta.prepareCrashCount != 0 && (meta.prepareCrashRulesVersion == null || meta.prepareCrashRulesVersion == activeVersion)) {
                    writeMetaLocked(
                        meta.copy(
                            prepareCrashCount = 0,
                            prepareCrashRulesVersion = null,
                        ),
                    )
                }
            }
        }
    }

    fun resetToBuiltin(clearBlockedVersions: Boolean = false): HotfixRulesState = synchronized(lock) {
        ensureSafeRulesDirLocked()
        val meta = readMetaLocked()
        deleteFileNoFollow(activeRulesFile)
        deleteFileNoFollow(activeSigFile)
        val updated = meta.copy(
            lastEtag = null,
            lastErrorZh = null,
            bootCrashCount = 0,
            bootCrashRulesVersion = null,
            prepareCrashCount = 0,
            prepareCrashRulesVersion = null,
            blockedVersions = if (clearBlockedVersions) emptySet() else meta.blockedVersions,
            quarantinedVersion = if (clearBlockedVersions) null else meta.quarantinedVersion,
        )
        writeMetaLocked(updated)
        HotfixRulesState(
            activeBundle = null,
            lastCheckEpochMs = updated.lastCheckEpochMs,
            lastEtag = updated.lastEtag,
            blockedVersions = updated.blockedVersions,
            lastErrorZh = updated.lastErrorZh,
            quarantinedVersion = updated.quarantinedVersion,
        )
    }

    private fun loadVerifiedActiveBundleLocked(blockedVersions: Set<Long>): DiskBundleOutcome {
        val rulesPath = activeRulesFile.toPath()
        val sigPath = activeSigFile.toPath()
        val rulesExists = Files.exists(rulesPath, NOFOLLOW_LINKS)
        val sigExists = Files.exists(sigPath, NOFOLLOW_LINKS)
        if (!rulesExists && !sigExists) {
            return DiskBundleOutcome()
        }
        if (!rulesExists || !sigExists) {
            return DiskBundleOutcome(errorZh = "本地云端规则与签名文件不完整，已回退内置基线")
        }
        if (Files.isSymbolicLink(rulesPath) || Files.isSymbolicLink(sigPath) ||
            !Files.isRegularFile(rulesPath, NOFOLLOW_LINKS) || !Files.isRegularFile(sigPath, NOFOLLOW_LINKS)
        ) {
            return DiskBundleOutcome(errorZh = "本地云端规则文件类型不安全，已回退内置基线")
        }
        val rawBytes = readRegularBytesBounded(activeRulesFile, HotfixRulesConstants.MAX_BUNDLE_BYTES)
            ?: return DiskBundleOutcome(errorZh = "本地云端规则文件读取失败或体积超限，已回退内置基线")
        val sigBytes = readRegularBytesBounded(activeSigFile, MAX_SIG_FILE_BYTES)
            ?: return DiskBundleOutcome(errorZh = "本地云端规则签名读取失败或体积超限，已回退内置基线")
        return when (
            val result = HotfixRulesVerifier.parseAndValidate(
                rawJsonBytes = rawBytes,
                signatureBase64 = sigBytes.toString(Charsets.UTF_8),
                appVersionCode = appVersionCode,
                currentActiveRulesVersion = 0L,
                blockedVersions = blockedVersions,
                publicKeySpkiBase64 = publicKeySpkiBase64,
            )
        ) {
            is RulesVerifyResult.Valid -> DiskBundleOutcome(bundle = result.bundle)
            is RulesVerifyResult.Rejected -> DiskBundleOutcome(
                bundle = null,
                errorZh = "本地云端规则复验未通过（已回退内置基线）：${result.reason}",
            )
        }
    }

    private fun readMetaLocked(): PersistedRulesMeta {
        val bytes = readRegularBytesBounded(metaFile, MAX_META_FILE_BYTES) ?: return PersistedRulesMeta()
        return runCatching {
            json.decodeFromString(PersistedRulesMeta.serializer(), bytes.toString(Charsets.UTF_8))
        }.getOrDefault(PersistedRulesMeta())
    }

    private fun writeMetaLocked(meta: PersistedRulesMeta) {
        val payload = json.encodeToString(PersistedRulesMeta.serializer(), meta).toByteArray(Charsets.UTF_8)
        atomicWriteBytesLocked(metaFile, payload)
    }

    private fun ensureSafeRulesDirLocked() {
        val dirPath = rulesDir.toPath()
        if (Files.exists(dirPath, NOFOLLOW_LINKS)) {
            if (Files.isSymbolicLink(dirPath) || !Files.isDirectory(dirPath, NOFOLLOW_LINKS)) {
                throw IOException("rules directory must be a real directory, not a symlink or regular file")
            }
        } else {
            Files.createDirectories(dirPath)
            if (Files.isSymbolicLink(dirPath) || !Files.isDirectory(dirPath, NOFOLLOW_LINKS)) {
                throw IOException("failed to create safe rules directory")
            }
        }
    }

    private fun atomicWriteBytesLocked(target: File, bytes: ByteArray) {
        ensureSafeRulesDirLocked()
        val targetPath = target.toPath()
        if (Files.isSymbolicLink(targetPath)) {
            throw IOException("refusing to write symbolic link: ${target.name}")
        }
        if (Files.exists(targetPath, NOFOLLOW_LINKS) && !Files.isRegularFile(targetPath, NOFOLLOW_LINKS)) {
            throw IOException("target is not a regular file: ${target.name}")
        }
        val tmpPath = Files.createTempFile(rulesDir.toPath(), ".${target.name}.", ".tmp")
        try {
            Files.write(tmpPath, bytes)
            movePathAtomically(tmpPath, targetPath)
        } finally {
            runCatching { Files.deleteIfExists(tmpPath) }
        }
    }

    private fun atomicWritePairLocked(rawJsonBytes: ByteArray, sigBytes: ByteArray) {
        ensureSafeRulesDirLocked()
        val rulesPath = activeRulesFile.toPath()
        val sigPath = activeSigFile.toPath()
        if (Files.isSymbolicLink(rulesPath) || Files.isSymbolicLink(sigPath)) {
            throw IOException("refusing to write symbolic link for active rules")
        }
        if ((Files.exists(rulesPath, NOFOLLOW_LINKS) && !Files.isRegularFile(rulesPath, NOFOLLOW_LINKS)) ||
            (Files.exists(sigPath, NOFOLLOW_LINKS) && !Files.isRegularFile(sigPath, NOFOLLOW_LINKS))
        ) {
            throw IOException("active rules target is not a regular file")
        }
        val dirPath = rulesDir.toPath()
        val tmpRules = Files.createTempFile(dirPath, ".$ACTIVE_RULES_FILENAME.", ".tmp")
        val tmpSig = Files.createTempFile(dirPath, ".$ACTIVE_SIG_FILENAME.", ".tmp")
        try {
            Files.write(tmpRules, rawJsonBytes)
            Files.write(tmpSig, sigBytes)
            movePathAtomically(tmpRules, rulesPath)
            movePathAtomically(tmpSig, sigPath)
        } finally {
            runCatching { Files.deleteIfExists(tmpRules) }
            runCatching { Files.deleteIfExists(tmpSig) }
        }
    }

    private fun moveFileNoFollow(source: File, dest: File) {
        val srcPath = source.toPath()
        val dstPath = dest.toPath()
        if (!Files.exists(srcPath, NOFOLLOW_LINKS) ||
            Files.isSymbolicLink(srcPath) ||
            !Files.isRegularFile(srcPath, NOFOLLOW_LINKS)
        ) {
            return
        }
        if (Files.isSymbolicLink(dstPath)) {
            Files.deleteIfExists(dstPath)
        }
        movePathAtomically(srcPath, dstPath)
    }

    private fun deleteFileNoFollow(target: File) {
        val p = target.toPath()
        if (Files.exists(p, NOFOLLOW_LINKS) && !Files.isDirectory(p, NOFOLLOW_LINKS)) {
            runCatching { Files.deleteIfExists(p) }
        }
    }

    private fun movePathAtomically(source: java.nio.file.Path, target: java.nio.file.Path) {
        try {
            Files.move(source, target, ATOMIC_MOVE, REPLACE_EXISTING)
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(source, target, REPLACE_EXISTING)
        }
    }

    private fun readRegularBytesBounded(file: File, maxBytes: Int): ByteArray? = runCatching {
        val p = file.toPath()
        if (!Files.exists(p, NOFOLLOW_LINKS)) return null
        if (Files.isSymbolicLink(p) || !Files.isRegularFile(p, NOFOLLOW_LINKS)) return null
        val size = Files.size(p)
        if (size < 0L || size > maxBytes.toLong()) return null
        Files.readAllBytes(p)
    }.getOrNull()

    private companion object {
        private const val ACTIVE_RULES_FILENAME = "active_rules.json"
        private const val ACTIVE_SIG_FILENAME = "active_rules.json.sig"
        private const val META_FILENAME = "rules_meta.json"
        private const val CRASH_QUARANTINE_THRESHOLD = 2
        private const val MAX_SIG_FILE_BYTES = 1024
        private const val MAX_META_FILE_BYTES = 128 * 1024
        private const val MAX_ERROR_LENGTH = 512
    }
}
