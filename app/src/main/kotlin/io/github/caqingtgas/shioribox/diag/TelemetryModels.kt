package io.github.caqingtgas.shioribox.diag

import java.io.File
import java.net.URI

data class TelemetryConfig(
    val enabled: Boolean = false,
    val endpointUrl: String = "",
    val bearerToken: String = "",
    val pairingGeneration: Long = 0L,
    val pairedAtEpochMs: Long = 0L,
) {
    val isConfigured: Boolean
        get() = isValidHttpsEndpointUrl(endpointUrl) && isValidBearerToken(bearerToken)

    val isActive: Boolean
        get() = enabled && isConfigured

    fun maskedToken(): String = maskTelemetryToken(bearerToken)
}

data class TelemetryPairingPayload(
    val endpointUrl: String,
    val bearerToken: String,
    val enableAfterApply: Boolean = true,
) {
    fun maskedToken(): String = maskTelemetryToken(bearerToken)
}

data class TelemetryQueueStatus(
    val pendingCount: Int = 0,
    val pendingBytes: Long = 0L,
    val isUploading: Boolean = false,
    val lastUploadStatus: String? = null,
    val lastUploadEpochMs: Long = 0L,
    val authenticationErrorCode: Int? = null,
)

data class HealthCheckResult(
    val reachable: Boolean,
    val httpCode: Int?,
    val latencyMs: Long,
    val messageZh: String,
)

enum class ReportPhenomenonTag(val id: String, val labelZh: String) {
    BLACK_SCREEN("black_screen", "黑屏"),
    FREEZE("freeze", "卡死"),
    GARBLED_TEXT("garbled_text", "乱码"),
    NO_AUDIO("no_audio", "无声"),
    LAYOUT_MISALIGN("layout_misalign", "错位"),
    OTHER("other", "其他"),
}

data class RegistryBaselineSnapshot(
    val capturedAtEpochMs: Long,
    val userRegSections: Map<String, String>,
    val systemRegSections: Map<String, String>,
    // Legacy callers pass only this baseline, so preserve the launch-time authorization with it.
    val pairingGeneration: Long? = null,
    val targetOrigin: String? = null,
    val prefixDir: File? = null,
)

sealed class PairingParseResult {
    data class Valid(val payload: TelemetryPairingPayload) : PairingParseResult()
    data class Invalid(val reasonZh: String) : PairingParseResult()
}

internal fun maskTelemetryToken(rawToken: String): String {
    val token = rawToken.trim()
    return when {
        token.isEmpty() -> "未设置"
        token.length <= 8 -> "****"
        token.length <= 12 -> "${token.take(2)}****${token.takeLast(2)}"
        else -> "${token.take(4)}****${token.takeLast(4)}"
    }
}

internal fun normalizeHttpsEndpointUrl(rawUrl: String): String =
    rawUrl.trim().trimEnd('/')

internal fun validateEndpointUrlError(rawUrl: String): String? {
    val trimmed = rawUrl.trim()
    if (trimmed.isEmpty()) return null
    if (trimmed.any { it.isWhitespace() || it.isISOControl() }) {
        return "地址不能包含空格或控制字符"
    }
    if (!trimmed.startsWith("https://")) {
        return "地址必须以小写 https:// 开头"
    }
    val normalized = trimmed.trimEnd('/')
    if (normalized.length <= "https://".length) {
        return "请填写完整的 HTTPS 主机地址"
    }
    val uri = runCatching { URI(normalized) }.getOrNull()
        ?: return "地址格式无效，请检查字符"
    if (uri.scheme != "https" || uri.host.isNullOrBlank()) {
        return "地址缺少有效主机名"
    }
    if (uri.userInfo != null) {
        return "地址不允许包含内嵌用户名或密码"
    }
    if (uri.query != null || uri.fragment != null) {
        return "地址不能包含查询参数或锚点"
    }
    if (uri.port != -1 && uri.port !in 1..65535) {
        return "端口号超出有效范围（1–65535）"
    }
    return null
}

internal fun validateBearerTokenError(rawToken: String): String? {
    val trimmed = rawToken.trim()
    if (trimmed.isEmpty()) return null
    if (!trimmed.all { it.code in 0x21..0x7E }) {
        return "访问令牌仅支持可见 ASCII 字符且不能包含空格"
    }
    return null
}

internal fun endpointOrigin(rawUrl: String): String? {
    val normalized = normalizeHttpsEndpointUrl(rawUrl)
    if (!isValidHttpsEndpointUrl(normalized)) return null
    val uri = runCatching { URI(normalized) }.getOrNull() ?: return null
    val host = uri.host?.lowercase() ?: return null
    val portSuffix = if (uri.port != -1 && uri.port != 443) ":${uri.port}" else ""
    return "https://$host$portSuffix"
}

internal fun normalizedUrlOrigin(rawUrl: String): String? {
    val uri = runCatching { URI(rawUrl.trim()) }.getOrNull() ?: return null
    val scheme = uri.scheme?.lowercase() ?: return null
    if (scheme != "https" && scheme != "http") return null
    val host = uri.host?.lowercase()?.takeIf { it.isNotBlank() } ?: return null
    val defaultPort = if (scheme == "https") 443 else 80
    val portSuffix = if (uri.port != -1 && uri.port != defaultPort) ":${uri.port}" else ""
    return "$scheme://$host$portSuffix"
}

internal fun isValidHttpsEndpointUrl(rawUrl: String): Boolean {
    if (rawUrl.isEmpty()) return false
    return validateEndpointUrlError(rawUrl) == null
}

internal fun isValidBearerToken(rawToken: String): Boolean {
    if (rawToken.isEmpty()) return false
    return rawToken.all { it.code in 0x21..0x7E }
}
