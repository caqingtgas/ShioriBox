package io.github.caqingtgas.shioribox.core.rules

import io.github.caqingtgas.shioribox.core.manifest.RuntimeCatalog
import io.github.caqingtgas.shioribox.core.manifest.RuntimeComponentSpec
import io.github.caqingtgas.shioribox.core.manifest.RuntimeComponentType
import java.net.URI
import java.security.KeyFactory
import java.security.Signature
import java.security.interfaces.ECPublicKey
import java.security.spec.X509EncodedKeySpec
import java.util.Base64
import java.util.Locale
import kotlinx.serialization.json.Json

object HotfixRulesVerifier {
    private const val MAX_SIGNATURE_B64_CHARS = 1024
    private const val MAX_ENV_VALUE_LENGTH = 512
    private const val MAX_CNC_DDRAW_VALUE_LENGTH = 128
    private const val MAX_CNC_DDRAW_SECTION_LENGTH = 64
    private const val MAX_BOX64_NODYNAREC_SPAN_BYTES = 16L * 1024 * 1024
    private const val DIRECTX9_REQUIRED_URL_PREFIX = "https://download.microsoft.com/"

    private val json = Json { ignoreUnknownKeys = true }
    private val envKeyRegex = Regex("^[A-Z0-9_]{2,64}$")
    private val box64NoDynarecRangeRegex = Regex("^0x([0-9a-fA-F]{1,12})-0x([0-9a-fA-F]{1,12})$")
    private val cncDdrawKeyRegex = Regex("^[a-z0-9_]{1,40}$")
    private val sha256LowerHexRegex = Regex("^[a-f0-9]{64}$")
    private val safeComponentIdRegex = Regex("^[a-z0-9][a-z0-9._-]{0,63}$")
    private val safeIdentifierRegex = Regex("^[A-Za-z0-9][A-Za-z0-9._-]{0,63}$")

    fun verifySignature(
        rawJsonBytes: ByteArray,
        signatureBase64: String,
        publicKeySpkiBase64: String = HotfixRulesConstants.PINNED_P256_PUBLIC_KEY_SPKI_B64,
    ): Boolean {
        val trimmedSig = signatureBase64.trim()
        val trimmedPub = publicKeySpkiBase64.trim()
        if (trimmedSig.isEmpty() || trimmedSig.length > MAX_SIGNATURE_B64_CHARS || trimmedPub.isEmpty()) {
            return false
        }
        return try {
            val decoder = Base64.getDecoder()
            val pubBytes = decoder.decode(trimmedPub)
            val sigBytes = decoder.decode(trimmedSig)
            if (pubBytes.isEmpty() || sigBytes.isEmpty()) return false
            val publicKey = KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(pubBytes))
            if (publicKey !is ECPublicKey || publicKey.params?.curve?.field?.fieldSize != 256) {
                return false
            }
            val verifier = Signature.getInstance("SHA256withECDSA")
            verifier.initVerify(publicKey)
            verifier.update(rawJsonBytes)
            verifier.verify(sigBytes)
        } catch (_: Exception) {
            false
        }
    }

    fun parseAndValidate(
        rawJsonBytes: ByteArray,
        signatureBase64: String,
        appVersionCode: Int,
        currentActiveRulesVersion: Long = 0L,
        blockedVersions: Set<Long> = emptySet(),
        builtinBaselineVersion: Long = HotfixRulesConstants.BUILTIN_RULES_VERSION,
        publicKeySpkiBase64: String = HotfixRulesConstants.PINNED_P256_PUBLIC_KEY_SPKI_B64,
    ): RulesVerifyResult {
        val signed = decodeSignedBundle(rawJsonBytes, signatureBase64, publicKeySpkiBase64)
        if (signed !is RulesVerifyResult.Valid) return signed
        val error = validateBundleSemantics(
            signed.bundle, appVersionCode, currentActiveRulesVersion, blockedVersions, builtinBaselineVersion,
        )
        return if (error == null) signed else RulesVerifyResult.Rejected(error)
    }

    // The store needs the authenticated version even for retired or incompatible bundles.
    internal fun decodeSignedBundle(
        rawJsonBytes: ByteArray,
        signatureBase64: String,
        publicKeySpkiBase64: String,
    ): RulesVerifyResult {
        if (rawJsonBytes.isEmpty() || rawJsonBytes.size > HotfixRulesConstants.MAX_BUNDLE_BYTES) {
            return RulesVerifyResult.Rejected(
                "规则包大小超出允许范围（${rawJsonBytes.size} B，允许 1..${HotfixRulesConstants.MAX_BUNDLE_BYTES} B）",
            )
        }
        if (!verifySignature(rawJsonBytes, signatureBase64, publicKeySpkiBase64)) {
            return RulesVerifyResult.Rejected("规则包 ECDSA P-256 签名校验失败")
        }
        val bundle = try {
            json.decodeFromString(HotfixRulesBundle.serializer(), rawJsonBytes.toString(Charsets.UTF_8))
        } catch (e: Exception) {
            return RulesVerifyResult.Rejected("规则包 JSON 解析失败：${e.message ?: e::class.simpleName}")
        }
        return RulesVerifyResult.Valid(bundle)
    }

    fun validateBundleSemantics(
        bundle: HotfixRulesBundle,
        appVersionCode: Int,
        currentActiveRulesVersion: Long = 0L,
        blockedVersions: Set<Long> = emptySet(),
        builtinBaselineVersion: Long = HotfixRulesConstants.BUILTIN_RULES_VERSION,
    ): String? {
        if (bundle.schemaVersion != HotfixRulesConstants.SUPPORTED_SCHEMA_VERSION) {
            return "不支持的规则 schemaVersion=${bundle.schemaVersion}（仅支持 ${HotfixRulesConstants.SUPPORTED_SCHEMA_VERSION}）"
        }
        if (bundle.rulesVersion <= 0L || bundle.rulesVersion < builtinBaselineVersion) {
            return "规则版本 ${bundle.rulesVersion} 低于内置基线 $builtinBaselineVersion"
        }
        if (bundle.rulesVersion < currentActiveRulesVersion) {
            return "拒绝降级规则版本 ${bundle.rulesVersion}（当前生效 $currentActiveRulesVersion）"
        }
        if (bundle.rulesVersion in blockedVersions) {
            return "规则版本 ${bundle.rulesVersion} 已被熔断隔离，拒绝加载"
        }
        if (bundle.minAppVersionCode < 1) {
            return "无效的 minAppVersionCode=${bundle.minAppVersionCode}"
        }
        if (bundle.maxAppVersionCode != null && bundle.maxAppVersionCode < bundle.minAppVersionCode) {
            return "无效的 maxAppVersionCode=${bundle.maxAppVersionCode}（小于 minAppVersionCode=${bundle.minAppVersionCode}）"
        }
        if (appVersionCode < bundle.minAppVersionCode) {
            return "当前应用版本 ($appVersionCode) 低于规则最低要求 (${bundle.minAppVersionCode})"
        }
        if (bundle.maxAppVersionCode != null && appVersionCode > bundle.maxAppVersionCode) {
            return "当前应用版本 ($appVersionCode) 高于规则适用上限 (${bundle.maxAppVersionCode})"
        }

        val defaultById = RuntimeCatalog.defaultComponents().associateBy { it.id }
        val seenComponentIds = hashSetOf<String>()
        for (override in bundle.runtimeCatalogOverrides) {
            if (!seenComponentIds.add(override.id)) {
                return "runtimeCatalogOverrides 包含重复组件 ID：${override.id}"
            }
            validateRuntimeComponentOverride(override, defaultById[override.id])?.let { return it }
        }

        for (fp in bundle.engineFingerprints) {
            validateEngineFingerprint(fp)?.let { return it }
        }

        for (engineId in bundle.chromiumEngineIds) {
            if (!isSafeIdentifier(engineId)) {
                return "chromiumEngineIds 包含非法引擎标识：$engineId"
            }
        }

        for (section in bundle.packerSectionNames) {
            if (section.isBlank() || section.length > 32 || hasControlChar(section)) {
                return "packerSectionNames 包含非法节名：$section"
            }
        }

        for (rule in bundle.presetRules) {
            if (rule.ruleId.isBlank() || hasControlChar(rule.ruleId)) {
                return "presetRules 包含非法 ruleId"
            }
            if (rule.noteZh != null && hasControlChar(rule.noteZh)) {
                return "presetRules[${rule.ruleId}] noteZh 包含非法控制字符"
            }
            if (rule.engineIds.any { it.isBlank() || hasControlChar(it) }) {
                return "presetRules[${rule.ruleId}] engineIds 包含非法条目"
            }
        }

        for (policy in bundle.launchEnvPolicies) {
            if (policy.policyId.isBlank() || hasControlChar(policy.policyId)) {
                return "launchEnvPolicies 包含非法 policyId"
            }
            if (policy.engineIds.any { it.isBlank() || hasControlChar(it) }) {
                return "launchEnvPolicies[${policy.policyId}] engineIds 包含非法条目"
            }
            val minVersion = policy.minAppVersionCode ?: 1
            if (minVersion < 1 || (policy.maxAppVersionCode ?: Int.MAX_VALUE) < minVersion) {
                return "launchEnvPolicies[${policy.policyId}] 应用版本区间无效"
            }
            if (policy.unsetEnv.any { it in policy.setEnv }) {
                return "launchEnvPolicies[${policy.policyId}] 同一变量不能同时写入和清除"
            }
            for ((key, value) in policy.setEnv) {
                if (!isAllowedHotfixEnvMutation(key, value)) {
                    return "launchEnvPolicies[${policy.policyId}] 包含不允许的环境变量写入：$key"
                }
            }
            for (key in policy.unsetEnv) {
                if (!isAllowedHotfixEnvMutation(key, null)) {
                    return "launchEnvPolicies[${policy.policyId}] 包含不允许的环境变量清除：$key"
                }
            }
        }

        for ((key, value) in bundle.cncDdrawDefaults) {
            if (!isValidCncDdrawEntry(key, value)) {
                return "cncDdrawDefaults 包含非法键值：$key"
            }
        }
        for ((section, entries) in bundle.cncDdrawSectionOverrides) {
            if (!isValidCncDdrawSectionName(section)) {
                return "cncDdrawSectionOverrides 包含非法分节名：$section"
            }
            for ((key, value) in entries) {
                if (!isValidCncDdrawEntry(key, value)) {
                    return "cncDdrawSectionOverrides[$section] 包含非法键值：$key"
                }
            }
        }

        for (rule in bundle.crashDoctorRules) {
            if (rule.ruleId.isBlank() || hasControlChar(rule.ruleId)) {
                return "crashDoctorRules 包含非法 ruleId"
            }
            if (rule.titleZh.isBlank() || hasControlChar(rule.titleZh)) {
                return "crashDoctorRules[${rule.ruleId}] 缺少有效 titleZh"
            }
            if (rule.explanationZh.isBlank() || hasControlChar(rule.explanationZh)) {
                return "crashDoctorRules[${rule.ruleId}] 缺少有效 explanationZh"
            }
            if (rule.actionLabelZh.isBlank() || hasControlChar(rule.actionLabelZh)) {
                return "crashDoctorRules[${rule.ruleId}] 缺少有效 actionLabelZh"
            }
            if (rule.containsAll.any { it.isBlank() || hasLineBreakOrNull(it) }) {
                return "crashDoctorRules[${rule.ruleId}] containsAll 包含空白或非法字面串"
            }
            if (rule.containsAny.any { it.isBlank() || hasLineBreakOrNull(it) }) {
                return "crashDoctorRules[${rule.ruleId}] containsAny 包含空白或非法字面串"
            }
            if (rule.containsAll.none { it.isNotBlank() } && rule.containsAny.none { it.isNotBlank() }) {
                return "crashDoctorRules[${rule.ruleId}] 必须提供至少一条 containsAll 或 containsAny 字面匹配条件"
            }
            if (rule.suppressRuleIds.any { it.isBlank() || hasControlChar(it) }) {
                return "crashDoctorRules[${rule.ruleId}] suppressRuleIds 包含非法条目"
            }
        }

        return null
    }

    fun isAllowedHotfixEnvMutation(key: String, value: String?): Boolean {
        if (!envKeyRegex.matches(key)) return false
        if (key in HotfixRulesConstants.FORBIDDEN_ENV_KEYS) return false
        val keyAllowed = key in HotfixRulesConstants.ALLOWED_ENV_EXACT ||
            HotfixRulesConstants.ALLOWED_ENV_PREFIXES.any { prefix ->
                key.startsWith(prefix) && key.length > prefix.length
            }
        if (!keyAllowed) return false

        if (value == null) return key != "WRAPPER_LOG_LEVEL"
        if (value.length > MAX_ENV_VALUE_LENGTH) return false
        if (hasControlChar(value)) return false

        if (key == "WRAPPER_LOG_LEVEL") {
            val tokens = value.split(',')
            if ("info" !in tokens || "error" !in tokens ||
                tokens.any { it !in HotfixRulesConstants.VALID_WRAPPER_LOG_LEVEL_TOKENS }
            ) {
                return false
            }
        }
        if (key == "BOX64_NODYNAREC") {
            if (!isValidBox64NoDynarecRange(value)) return false
        }
        return true
    }

    fun isValidBox64NoDynarecRange(value: String): Boolean {
        val match = box64NoDynarecRangeRegex.matchEntire(value) ?: return false
        val start = match.groupValues[1].toLongOrNull(16) ?: return false
        val end = match.groupValues[2].toLongOrNull(16) ?: return false
        return start > 0L && end > start && (end - start) <= MAX_BOX64_NODYNAREC_SPAN_BYTES
    }

    fun isValidCncDdrawEntry(key: String, value: String): Boolean {
        if (!cncDdrawKeyRegex.matches(key)) return false
        if (key == "savesettings" && value != "0") return false
        if (value.length > MAX_CNC_DDRAW_VALUE_LENGTH) return false
        if (hasControlChar(value)) return false
        if (".." in value || '/' in value || '\\' in value) return false
        return true
    }

    fun isValidCncDdrawSectionName(section: String): Boolean {
        if (section.length !in 1..MAX_CNC_DDRAW_SECTION_LENGTH || section.isBlank()) return false
        if ('[' in section || ']' in section || '/' in section || '\\' in section || ".." in section) return false
        if (hasControlChar(section)) return false
        return true
    }

    internal fun validateRuntimeComponentOverride(
        override: HotfixRuntimeComponentOverride,
        existing: RuntimeComponentSpec?,
    ): String? {
        if (!safeComponentIdRegex.matches(override.id) || ".." in override.id) {
            return "runtimeCatalogOverrides 包含非法组件 ID：${override.id}"
        }
        if (override.displayNameZh != null && (override.displayNameZh.isBlank() || hasControlChar(override.displayNameZh))) {
            return "组件 ${override.id} 的 displayNameZh 无效"
        }
        if (override.version != null && (override.version.isBlank() || hasControlChar(override.version))) {
            return "组件 ${override.id} 的 version 无效"
        }
        if (override.licenseSpdx != null && (override.licenseSpdx.isBlank() || hasControlChar(override.licenseSpdx))) {
            return "组件 ${override.id} 的 licenseSpdx 无效"
        }
        if (override.archiveFormat != null && (override.archiveFormat.isBlank() || hasControlChar(override.archiveFormat))) {
            return "组件 ${override.id} 的 archiveFormat 无效"
        }
        if (override.approxSizeBytes != null && override.approxSizeBytes <= 0L) {
            return "组件 ${override.id} 的 approxSizeBytes 必须为正数"
        }
        if (override.expectedSha256 != null && !sha256LowerHexRegex.matches(override.expectedSha256)) {
            return "组件 ${override.id} 的 expectedSha256 必须为 64 位小写十六进制"
        }

        val existingIsDx9 = existing?.type == RuntimeComponentType.DIRECTX9
        val overrideIsDx9 = override.type == RuntimeComponentType.DIRECTX9
        if (existing != null) {
            if (override.type != null && override.type != existing.type) return "内置组件 ${override.id} 禁止修改类型"
            if (override.requiredForMvp != null && override.requiredForMvp != existing.requiredForMvp) {
                return "内置组件 ${override.id} 禁止修改必装属性"
            }
            if (existingIsDx9 && ((override.licenseSpdx != null && override.licenseSpdx != existing.licenseSpdx) ||
                    (override.archiveFormat != null && override.archiveFormat != existing.archiveFormat))
            ) {
                return "DIRECTX9 组件禁止更改专有许可或封装类型"
            }
        } else if (overrideIsDx9) {
            return "禁止新增专有 DIRECTX9 组件"
        }
        if (!existingIsDx9 && (override.licenseSpdx?.contains("proprietary", ignoreCase = true) == true ||
                override.archiveFormat == "dx9-redist-exe")
        ) {
            return "开源组件 ${override.id} 禁止改为专有组件"
        }
        val isDirectX9 = existingIsDx9 || overrideIsDx9

        if (isDirectX9 && override.requiredForMvp == true) {
            return "DIRECTX9 组件 ${override.id} 严禁标记为 requiredForMvp=true"
        }

        if (override.urls != null) {
            if (override.urls.isEmpty()) {
                return "组件 ${override.id} 的 urls 不能为空列表"
            }
            for (url in override.urls) {
                val uri = parseStrictHttpsUri(url)
                    ?: return "组件 ${override.id} 包含非严格 HTTPS 或非法字符 URL：$url"
                if (isDirectX9) {
                    if (!url.startsWith(DIRECTX9_REQUIRED_URL_PREFIX) ||
                        !uri.host.equals("download.microsoft.com", ignoreCase = true)
                    ) {
                        return "DIRECTX9 组件 ${override.id} 的 URL 必须位于 $DIRECTX9_REQUIRED_URL_PREFIX"
                    }
                } else if (uri.host.lowercase(Locale.ROOT) !in HotfixRulesConstants.TRUSTED_COMPONENT_HOSTS) {
                    return "组件 ${override.id} 下载域名不在受信任清单中：${uri.host}"
                }
            }
        }

        if (existing == null) {
            if (override.type == null ||
                override.displayNameZh.isNullOrBlank() ||
                override.version.isNullOrBlank() ||
                override.urls.isNullOrEmpty() ||
                override.expectedSha256.isNullOrBlank() ||
                override.approxSizeBytes == null ||
                override.approxSizeBytes <= 0L ||
                override.licenseSpdx.isNullOrBlank() ||
                override.archiveFormat.isNullOrBlank()
            ) {
                return "新增组件 ${override.id} 必须提供完整的必填字段"
            }
        }

        return null
    }

    internal fun validateEngineFingerprint(fp: HotfixEngineFingerprint): String? {
        if (!isSafeIdentifier(fp.id)) {
            return "engineFingerprints 包含非法 id：${fp.id}"
        }
        if (fp.title.isBlank() || hasControlChar(fp.title)) {
            return "engineFingerprints[${fp.id}] 缺少有效 title"
        }
        if (fp.minimum !in 1..100) {
            return "engineFingerprints[${fp.id}] minimum=${fp.minimum} 超出 1..100"
        }
        if (fp.files.isEmpty() && fp.dirs.isEmpty() && fp.suffixes.isEmpty()) {
            return "engineFingerprints[${fp.id}] 至少需要一项 files、dirs 或 suffixes 信号"
        }
        for (path in fp.files) {
            if (!isSafeFingerprintRelativePath(path)) {
                return "engineFingerprints[${fp.id}] files 包含非法相对路径：$path"
            }
        }
        for (path in fp.dirs) {
            if (!isSafeFingerprintRelativePath(path)) {
                return "engineFingerprints[${fp.id}] dirs 包含非法相对路径：$path"
            }
        }
        for (suffix in fp.suffixes) {
            if (!isSafeFingerprintSuffix(suffix)) {
                return "engineFingerprints[${fp.id}] suffixes 包含非法后缀：$suffix"
            }
        }
        return null
    }

    internal fun isSafeFingerprintRelativePath(path: String): Boolean {
        if (path.isBlank() || hasControlChar(path)) return false
        if (path.startsWith("/") || path.startsWith("\\")) return false
        if ('\\' in path || ".." in path) return false
        val segments = path.split('/')
        return segments.isNotEmpty() && segments.none { it.isEmpty() || it == "." || it == ".." }
    }

    internal fun isSafeFingerprintSuffix(suffix: String): Boolean {
        if (suffix.isBlank() || hasControlChar(suffix)) return false
        if ('/' in suffix || '\\' in suffix || ".." in suffix) return false
        return true
    }

    private fun parseStrictHttpsUri(url: String): URI? {
        if (!url.startsWith("https://")) return null
        if (url.any { it.isWhitespace() || Character.isISOControl(it) }) return null
        val uri = runCatching { URI(url) }.getOrNull() ?: return null
        if (uri.scheme != "https" || uri.host.isNullOrBlank() || uri.userInfo != null) return null
        if (uri.port !in listOf(-1, 443) || uri.rawFragment != null) return null
        return uri
    }

    private fun isSafeIdentifier(value: String): Boolean =
        safeIdentifierRegex.matches(value) && ".." !in value

    private fun hasControlChar(value: String): Boolean =
        value.any { it == '\r' || it == '\n' || it == '\u0000' || Character.isISOControl(it) }

    private fun hasLineBreakOrNull(value: String): Boolean =
        value.any { it == '\r' || it == '\n' || it == '\u0000' }
}
