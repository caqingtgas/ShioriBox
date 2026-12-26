package io.github.caqingtgas.shioribox.core.rules

import io.github.caqingtgas.shioribox.core.manifest.Sha256Verifier
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.util.Base64
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json

data class HotfixRulesState(
    val activeBundle: HotfixRulesBundle? = null,
    val lastCheckEpochMs: Long = 0L,
    val lastEtag: String? = null,
    val blockedVersions: Set<Long> = emptySet(),
    val lastErrorZh: String? = null,
    val quarantinedVersion: Long? = null,
    val activeDigest: String? = null,
    val lastAppVersionCode: Int = 0,
    val retiredThroughVersion: Long = 0L,
    val disabledThroughVersion: Long = 0L,
)

class HotfixRulesStore(
    private val rulesDir: File,
    private val appVersionCode: Int,
    private val publicKeySpkiBase64: String = HotfixRulesConstants.PINNED_P256_PUBLIC_KEY_SPKI_B64,
) {
    @Serializable
    private data class Envelope(
        val rawJsonBase64: String? = null,
        val signatureBase64: String? = null,
        val activeDigest: String? = null,
        val lastAppVersionCode: Int = 0,
        val retiredThroughVersion: Long = 0L,
        val disabledThroughVersion: Long = 0L,
        val lastCheckEpochMs: Long = 0L,
        val lastEtag: String? = null,
        val blockedVersions: Set<Long> = emptySet(),
        val bootCrashCount: Int = 0,
        val bootCrashRulesVersion: Long? = null,
        val prepareCrashCount: Int = 0,
        val prepareCrashRulesVersion: Long? = null,
        val quarantinedVersion: Long? = null,
        val lastErrorZh: String? = null,
    ) {
        fun clearCounters() = copy(
            bootCrashCount = 0, bootCrashRulesVersion = null,
            prepareCrashCount = 0, prepareCrashRulesVersion = null,
        )

        fun deactivate() = clearCounters().copy(
            rawJsonBase64 = null, signatureBase64 = null, activeDigest = null, lastEtag = null,
        )

        fun exclusion(version: Long): String? = when {
            version <= disabledThroughVersion -> "已手动恢复内置规则，拒绝重新启用 v$version"
            version <= retiredThroughVersion -> "云端规则 v$version 已随应用升级退场"
            else -> null
        }

        fun state(active: HotfixRulesBundle? = null) = HotfixRulesState(
            activeBundle = active, lastCheckEpochMs = lastCheckEpochMs, lastEtag = lastEtag,
            blockedVersions = blockedVersions, lastErrorZh = lastErrorZh, quarantinedVersion = quarantinedVersion,
            activeDigest = activeDigest, lastAppVersionCode = lastAppVersionCode,
            retiredThroughVersion = retiredThroughVersion, disabledThroughVersion = disabledThroughVersion,
        )
    }

    private data class Snapshot(val envelope: Envelope, val active: HotfixRulesBundle?)

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val stateFile = File(rulesDir, "rules_state.json")
    private val legacyRules = File(rulesDir, "active_rules.json")
    private val legacySignature = File(rulesDir, "active_rules.json.sig")
    private val legacyMeta = File(rulesDir, "rules_meta.json")

    fun loadState(): HotfixRulesState = synchronized(lock) {
        try {
            val snapshot = readLocked()
            snapshot.envelope.state(snapshot.active)
        } catch (e: Exception) {
            HotfixRulesState(lastErrorZh = "本地规则读取失败，已回退内置基线：${e.message.orEmpty().take(MAX_ERROR_LENGTH)}")
        }
    }

    fun applyVerifiedBundle(
        rawJsonBytes: ByteArray,
        signatureBase64: String,
        etag: String? = null,
        nowEpochMs: Long = System.currentTimeMillis(),
    ): RulesVerifyResult = synchronized(lock) {
        try {
            val (previous, active) = readLocked()
            val verified = HotfixRulesVerifier.parseAndValidate(
                rawJsonBytes, signatureBase64, appVersionCode,
                currentActiveRulesVersion = active?.rulesVersion ?: 0L,
                blockedVersions = previous.blockedVersions,
                publicKeySpkiBase64 = publicKeySpkiBase64,
            )
            val checked = previous.copy(lastCheckEpochMs = nowEpochMs)
            fun reject(reason: String): RulesVerifyResult.Rejected {
                writeLocked(checked.copy(lastErrorZh = reason.take(MAX_ERROR_LENGTH)))
                return RulesVerifyResult.Rejected(reason)
            }
            if (verified is RulesVerifyResult.Rejected) return@synchronized reject(verified.reason)
            val version = (verified as RulesVerifyResult.Valid).bundle.rulesVersion
            previous.exclusion(version)?.let { return@synchronized reject(it) }
            val digest = Sha256Verifier.sha256Hex(rawJsonBytes)
            val sameVersion = version == active?.rulesVersion
            if (sameVersion && digest != previous.activeDigest) {
                return@synchronized reject("云端规则 v$version 内容变化，需发布新版本")
            }
            val next = if (sameVersion) checked else checked.clearCounters()
            writeLocked(next.copy(
                rawJsonBase64 = Base64.getEncoder().encodeToString(rawJsonBytes),
                signatureBase64 = signatureBase64.trim(), activeDigest = digest,
                lastEtag = etag, quarantinedVersion = null, lastErrorZh = null,
            ))
            RulesVerifyResult.Valid(verified.bundle.forInstalledApp())
        } catch (e: Exception) {
            RulesVerifyResult.Rejected("规则状态原子更新失败：${e.message.orEmpty().take(MAX_ERROR_LENGTH)}")
        }
    }

    fun recordCheckSuccessNoChange(etag: String?, nowEpochMs: Long = System.currentTimeMillis()) = synchronized(lock) {
        val (previous, active) = readLocked()
        writeLocked(previous.copy(
            lastCheckEpochMs = nowEpochMs,
            lastEtag = if (active == null) null else etag ?: previous.lastEtag,
            lastErrorZh = null,
        ))
    }

    fun recordCheckFailure(errorZh: String, nowEpochMs: Long = System.currentTimeMillis()) = synchronized(lock) {
        val previous = readLocked().envelope
        writeLocked(previous.copy(
            lastCheckEpochMs = nowEpochMs,
            lastErrorZh = errorZh.trim().take(MAX_ERROR_LENGTH).ifEmpty { "规则更新检查失败" },
        ))
    }

    fun recordCrash(phase: HotfixHealthPhase, expectedRulesVersion: Long?): Long? = synchronized(lock) {
        if (expectedRulesVersion == null) return@synchronized null
        val (previous, active) = readLocked()
        val version = active?.rulesVersion ?: return@synchronized null
        if (version != expectedRulesVersion) return@synchronized null
        val boot = phase == HotfixHealthPhase.APP_BOOT
        val count = if (boot) {
            if (previous.bootCrashRulesVersion == version) previous.bootCrashCount + 1 else 1
        } else {
            if (previous.prepareCrashRulesVersion == version) previous.prepareCrashCount + 1 else 1
        }
        if (count >= CRASH_QUARANTINE_THRESHOLD) {
            val label = if (boot) "应用启动" else "游戏准备"
            writeLocked(previous.deactivate().copy(
                blockedVersions = previous.blockedVersions + version, quarantinedVersion = version,
                lastErrorZh = "云端规则 v$version 连续${label}异常，已自动隔离并回退内置基线",
            ))
            version
        } else {
            writeLocked(if (boot) previous.copy(bootCrashCount = count, bootCrashRulesVersion = version)
                else previous.copy(prepareCrashCount = count, prepareCrashRulesVersion = version))
            null
        }
    }

    fun markPhaseHealthy(phase: HotfixHealthPhase, expectedRulesVersion: Long?) = synchronized(lock) {
        if (expectedRulesVersion == null) return@synchronized
        val (previous, active) = readLocked()
        if (active?.rulesVersion != expectedRulesVersion) return@synchronized
        val healthy = when (phase) {
            HotfixHealthPhase.APP_BOOT -> previous.copy(bootCrashCount = 0, bootCrashRulesVersion = null)
            HotfixHealthPhase.GAME_PREPARE -> previous.copy(prepareCrashCount = 0, prepareCrashRulesVersion = null)
        }
        if (previous != healthy) writeLocked(healthy)
    }

    fun resetToBuiltin(clearBlockedVersions: Boolean = false): HotfixRulesState = synchronized(lock) {
        val (previous, active) = readLocked()
        val next = previous.deactivate().copy(
            disabledThroughVersion = maxOf(previous.disabledThroughVersion, active?.rulesVersion ?: 0L,
                previous.quarantinedVersion ?: 0L),
            lastErrorZh = null,
            blockedVersions = if (clearBlockedVersions) emptySet() else previous.blockedVersions,
            quarantinedVersion = if (clearBlockedVersions) null else previous.quarantinedVersion,
        )
        writeLocked(next)
        next.state()
    }

    // Both applyVerifiedBundle and loadState feed the session holder. Keep the signed bytes unchanged on disk.
    private fun HotfixRulesBundle.forInstalledApp(): HotfixRulesBundle {
        val applicable = launchEnvPolicies.filter { it.matchesAppVersion(appVersionCode) }
        return if (applicable.size == launchEnvPolicies.size) this else copy(launchEnvPolicies = applicable)
    }

    /** Never consult the old pair once an envelope exists, including after a crash during legacy cleanup. */
    private fun readLocked(): Snapshot {
        ensureDirectory()
        val migrate = !Files.exists(stateFile.toPath(), NOFOLLOW_LINKS)
        val original = if (migrate) readLegacy() else readEnvelope(stateFile, MAX_STATE_BYTES)
        val upgraded = original.lastAppVersionCode in 1 until appVersionCode
        var state = original.copy(
            lastAppVersionCode = appVersionCode,
            retiredThroughVersion = maxOf(original.retiredThroughVersion, HotfixRulesConstants.BUILTIN_RULES_VERSION - 1),
        )
        if (upgraded) state = state.copy(lastCheckEpochMs = 0, lastEtag = null)
        var active: HotfixRulesBundle? = null
        if (state.rawJsonBase64 != null || state.signatureBase64 != null || state.activeDigest != null) {
            val signed = verifyEnvelope(state)
            when (signed) {
                is RulesVerifyResult.Rejected ->
                    state = state.deactivate().copy(lastErrorZh = "本地云端规则复验未通过：${signed.reason.take(MAX_ERROR_LENGTH)}")
                is RulesVerifyResult.Valid -> {
                    val bundle = signed.bundle
                    val version = bundle.rulesVersion
                    val reason = state.exclusion(version) ?: HotfixRulesVerifier.validateBundleSemantics(
                        bundle, appVersionCode, blockedVersions = state.blockedVersions,
                    )
                    when {
                        upgraded || version < HotfixRulesConstants.BUILTIN_RULES_VERSION ->
                            state = state.deactivate().copy(
                                retiredThroughVersion = maxOf(state.retiredThroughVersion, version),
                                lastCheckEpochMs = 0L, lastErrorZh = null,
                            )
                        reason != null -> state = state.deactivate().copy(lastErrorZh = reason.take(MAX_ERROR_LENGTH))
                        else -> active = bundle.forInstalledApp()
                    }
                }
            }
        }
        if (migrate || state != original) {
            writeLocked(state)
            if (migrate) {
                for (file in listOf(legacyRules, legacySignature, legacyMeta)) {
                    if (Files.isRegularFile(file.toPath(), NOFOLLOW_LINKS)) runCatching { Files.deleteIfExists(file.toPath()) }
                }
            }
        }
        return Snapshot(state, active)
    }

    private fun verifyEnvelope(state: Envelope): RulesVerifyResult {
        val raw = try {
            Base64.getDecoder().decode(state.rawJsonBase64.orEmpty())
        } catch (_: IllegalArgumentException) {
            return RulesVerifyResult.Rejected("规则编码损坏")
        }
        if (state.activeDigest != Sha256Verifier.sha256Hex(raw)) return RulesVerifyResult.Rejected("规则摘要不匹配")
        return HotfixRulesVerifier.decodeSignedBundle(raw, state.signatureBase64.orEmpty(), publicKeySpkiBase64)
    }

    private fun readEnvelope(file: File, limit: Int): Envelope = try {
        json.decodeFromString(Envelope.serializer(), readBounded(file, limit).decodeToString())
    } catch (_: SerializationException) {
        Envelope(lastErrorZh = "本地规则状态损坏，已回退内置基线")
    }

    private fun readLegacy(): Envelope {
        val meta = if (Files.exists(legacyMeta.toPath(), NOFOLLOW_LINKS)) {
            readEnvelope(legacyMeta, MAX_META_BYTES)
        } else Envelope()
        val hasRules = Files.exists(legacyRules.toPath(), NOFOLLOW_LINKS)
        val hasSignature = Files.exists(legacySignature.toPath(), NOFOLLOW_LINKS)
        if (!hasRules && !hasSignature) return meta.deactivate()
        if (!hasRules || !hasSignature) return meta.deactivate().copy(lastErrorZh = "本地云端规则与签名文件不完整")
        val raw = readBounded(legacyRules, HotfixRulesConstants.MAX_BUNDLE_BYTES)
        val signature = readBounded(legacySignature, 1024).decodeToString().trim()
        return meta.copy(
            rawJsonBase64 = Base64.getEncoder().encodeToString(raw),
            signatureBase64 = signature, activeDigest = Sha256Verifier.sha256Hex(raw),
        )
    }

    private fun ensureDirectory() {
        val path = rulesDir.toPath()
        if (!Files.exists(path, NOFOLLOW_LINKS)) Files.createDirectories(path)
        if (!Files.isDirectory(path, NOFOLLOW_LINKS)) throw IOException("规则目录异常，无法安全访问")
    }

    private fun readBounded(file: File, maxBytes: Int): ByteArray {
        val path = file.toPath()
        require(Files.isRegularFile(path, NOFOLLOW_LINKS) && Files.size(path) <= maxBytes) { "规则文件异常或体积超限" }
        return Files.readAllBytes(path)
    }

    private fun writeLocked(state: Envelope) {
        val target = stateFile.toPath()
        require(!Files.exists(target, NOFOLLOW_LINKS) || Files.isRegularFile(target, NOFOLLOW_LINKS)) { "规则文件类型不安全" }
        val bytes = json.encodeToString(Envelope.serializer(), state).toByteArray()
        require(bytes.size <= MAX_STATE_BYTES) { "规则状态文件过大" }
        val temp = Files.createTempFile(rulesDir.toPath(), ".rules-", ".tmp")
        try {
            FileOutputStream(temp.toFile()).use { output ->
                output.write(bytes)
                output.fd.sync()
            }
            Files.move(temp, target, ATOMIC_MOVE, REPLACE_EXISTING)
        } finally {
            Files.deleteIfExists(temp)
        }
    }

    private companion object {
        val lock = Any()
        const val CRASH_QUARANTINE_THRESHOLD = 2
        const val MAX_META_BYTES = 128 * 1024
        const val MAX_STATE_BYTES = 1024 * 1024
        const val MAX_ERROR_LENGTH = 512
    }
}
