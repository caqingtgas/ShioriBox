package io.github.caqingtgas.shioribox.update

import io.github.caqingtgas.shioribox.core.rules.HotfixRulesConstants
import io.github.caqingtgas.shioribox.core.rules.HotfixRulesVerifier
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.util.Locale

@Serializable
data class ReleaseManifest(
    val schemaVersion: Int = 1,
    val tagName: String,
    val versionCode: Int,
    val versionName: String,
    val apkFileName: String,
    val apkUrl: String,
    val apkSha256: String,
    val apkSizeBytes: Long,
    val minAndroidSdk: Int = 26,
    val signingCertSha256: String = "",
    val publishedAtUtc: String = "",
    val releaseNotesZh: String = "",
)

sealed class UpdateCheckResult {
    data class UpdateAvailable(val manifest: ReleaseManifest) : UpdateCheckResult()
    data object UpToDate : UpdateCheckResult()
    data class Failed(val messageZh: String) : UpdateCheckResult()
}

data class UpdateDownloadProgress(
    val downloadedBytes: Long,
    val totalBytes: Long,
    val percent: Int,
)

sealed class UpdateInstallPrecheckResult {
    data object Valid : UpdateInstallPrecheckResult()
    data class Rejected(val reasonZh: String) : UpdateInstallPrecheckResult()
}

object ReleaseManifestValidator {
    const val DEFAULT_MANIFEST_URL =
        "https://github.com/caqingtgas/ShioriBox/releases/latest/download/release-manifest.json"
    const val ALLOWED_APK_URL_PREFIX =
        "https://github.com/caqingtgas/ShioriBox/releases/download/"
    const val MAX_MANIFEST_BYTES = 128 * 1024
    const val MAX_APK_BYTES = 200L * 1024 * 1024

    private val LOWERCASE_HEX_64 = Regex("^[0-9a-f]{64}$")
    private val ANY_CASE_HEX_64 = Regex("^[0-9a-fA-F]{64}$")
    private val json = Json { ignoreUnknownKeys = true }

    fun isValidApkFileName(fileName: String): Boolean {
        if (fileName.isBlank() || fileName.length > 128) return false
        if (fileName != fileName.trim()) return false
        if (fileName == "." || fileName == "..") return false
        if (fileName.contains('/') || fileName.contains('\\') || fileName.contains("..")) return false
        if (fileName.any { it.isISOControl() || it.isWhitespace() }) return false
        if (!fileName.endsWith(".apk", ignoreCase = true) || fileName.length <= 4) return false
        return true
    }

    fun isValidApkUrl(
        apkUrl: String,
        allowedApkUrlPrefix: String = ALLOWED_APK_URL_PREFIX,
    ): Boolean {
        if (apkUrl.isBlank() || allowedApkUrlPrefix.isBlank()) return false
        if (apkUrl.any { it.isWhitespace() || it.isISOControl() }) return false
        if (apkUrl.contains('\\') || apkUrl.contains("..")) return false
        if (!apkUrl.startsWith(allowedApkUrlPrefix)) return false
        if (apkUrl.length <= allowedApkUrlPrefix.length) return false

        val prefixParsed = allowedApkUrlPrefix.toHttpUrlOrNull() ?: return false
        val urlParsed = apkUrl.toHttpUrlOrNull() ?: return false
        if (urlParsed.username.isNotEmpty() || urlParsed.password.isNotEmpty()) return false
        if (urlParsed.fragment != null) return false
        if (urlParsed.scheme != prefixParsed.scheme ||
            !urlParsed.host.equals(prefixParsed.host, ignoreCase = true) ||
            urlParsed.port != prefixParsed.port
        ) {
            return false
        }
        if (!urlParsed.encodedPath.startsWith(prefixParsed.encodedPath)) return false
        if (urlParsed.encodedPath.length <= prefixParsed.encodedPath.length) return false
        return true
    }

    fun isValidLowercaseSha256(value: String): Boolean = LOWERCASE_HEX_64.matches(value)

    fun isValidCertFingerprint(value: String): Boolean {
        val cleaned = value.trim().replace(":", "").lowercase(Locale.ROOT)
        return ANY_CASE_HEX_64.matches(cleaned)
    }

    fun parseAndValidate(
        rawBytes: ByteArray,
        currentVersionCode: Int,
        deviceSdkInt: Int,
        allowedApkUrlPrefix: String = ALLOWED_APK_URL_PREFIX,
        signatureBase64: String? = null,
        publicKeySpkiBase64: String = HotfixRulesConstants.PINNED_P256_PUBLIC_KEY_SPKI_B64,
    ): UpdateCheckResult {
        if (rawBytes.isEmpty()) {
            return UpdateCheckResult.Failed("版本清单内容为空")
        }
        if (rawBytes.size > MAX_MANIFEST_BYTES) {
            return UpdateCheckResult.Failed("版本清单体积超过 ${MAX_MANIFEST_BYTES / 1024} KiB 安全上限")
        }

        if (signatureBase64 != null) {
            val cleanSig = signatureBase64.trim()
            val sigOk = cleanSig.isNotEmpty() && runCatching {
                HotfixRulesVerifier.verifySignature(
                    rawJsonBytes = rawBytes,
                    signatureBase64 = cleanSig,
                    publicKeySpkiBase64 = publicKeySpkiBase64,
                )
            }.getOrDefault(false)
            if (!sigOk) {
                return UpdateCheckResult.Failed("版本清单数字签名校验失败，已拒绝应用")
            }
        }

        val manifest = runCatching {
            json.decodeFromString<ReleaseManifest>(rawBytes.toString(Charsets.UTF_8))
        }.getOrElse {
            return UpdateCheckResult.Failed("版本清单格式无效，无法解析")
        }

        if (manifest.schemaVersion != 1) {
            return UpdateCheckResult.Failed("不支持的版本清单协议版本（schemaVersion=${manifest.schemaVersion}）")
        }
        if (manifest.tagName.isBlank() || manifest.versionName.isBlank() || manifest.versionCode <= 0) {
            return UpdateCheckResult.Failed("版本清单缺少有效的版本标识")
        }
        if (!isValidApkFileName(manifest.apkFileName)) {
            return UpdateCheckResult.Failed("版本清单包含非法安装包文件名")
        }
        if (!isValidApkUrl(manifest.apkUrl, allowedApkUrlPrefix)) {
            return UpdateCheckResult.Failed("安装包下载地址不在官方发布白名单内，已拒绝")
        }
        if (!isValidLowercaseSha256(manifest.apkSha256)) {
            return UpdateCheckResult.Failed("版本清单中的 APK SHA-256 校验和格式无效")
        }
        if (manifest.apkSizeBytes !in 1L..MAX_APK_BYTES) {
            return UpdateCheckResult.Failed("版本清单声明的安装包体积超出允许范围")
        }
        if (manifest.signingCertSha256.isNotBlank() && !isValidCertFingerprint(manifest.signingCertSha256)) {
            return UpdateCheckResult.Failed("版本清单中的签名证书指纹格式无效")
        }
        if (manifest.minAndroidSdk < 1) {
            return UpdateCheckResult.Failed("版本清单包含无效的最低 Android 系统要求")
        }
        if (manifest.minAndroidSdk > deviceSdkInt) {
            return UpdateCheckResult.Failed(
                "新版本需要 Android API ${manifest.minAndroidSdk} 及以上系统（当前设备 API $deviceSdkInt）",
            )
        }

        return if (manifest.versionCode <= currentVersionCode) {
            UpdateCheckResult.UpToDate
        } else {
            UpdateCheckResult.UpdateAvailable(manifest)
        }
    }
}
