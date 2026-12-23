package io.github.caqingtgas.shioribox.diag

import android.content.Intent
import java.io.ByteArrayOutputStream
import java.util.Locale

object DebugTelemetryDeepLinkParser {
    private const val SCHEME = "shioribox-debug"
    private const val HOST = "telemetry"

    fun parse(intent: Intent?): DeepLinkParseResult {
        if (intent == null) return DeepLinkParseResult.NotTelemetryLink
        val action = intent.action
        if (action != null && action != Intent.ACTION_VIEW) {
            return DeepLinkParseResult.NotTelemetryLink
        }
        return parseUriString(intent.dataString)
    }

    internal fun parseUriString(rawUri: String?): DeepLinkParseResult {
        if (rawUri.isNullOrBlank()) return DeepLinkParseResult.NotTelemetryLink
        val trimmed = rawUri.trim()
        val schemeEnd = trimmed.indexOf("://")
        if (schemeEnd <= 0) return DeepLinkParseResult.NotTelemetryLink
        val scheme = trimmed.substring(0, schemeEnd)
        if (!scheme.equals(SCHEME, ignoreCase = true)) {
            return DeepLinkParseResult.NotTelemetryLink
        }

        val withoutFragment = trimmed.substringBefore('#')
        val queryIndex = withoutFragment.indexOf('?', startIndex = schemeEnd + 3)
        val authorityAndPath = if (queryIndex >= 0) {
            withoutFragment.substring(schemeEnd + 3, queryIndex)
        } else {
            withoutFragment.substring(schemeEnd + 3)
        }
        val rawQuery = if (queryIndex >= 0) {
            withoutFragment.substring(queryIndex + 1)
        } else {
            ""
        }

        val slashIndex = authorityAndPath.indexOf('/')
        val host = if (slashIndex >= 0) authorityAndPath.substring(0, slashIndex) else authorityAndPath
        val path = if (slashIndex >= 0) authorityAndPath.substring(slashIndex) else ""

        if (!host.equals(HOST, ignoreCase = true)) {
            return DeepLinkParseResult.NotTelemetryLink
        }
        if (path.isNotEmpty() && path != "/") {
            return DeepLinkParseResult.Invalid("不支持的配置路径：$path")
        }
        if (rawQuery.isBlank()) {
            return DeepLinkParseResult.Invalid("缺少诊断接收地址（url）参数")
        }

        val params = linkedMapOf<String, String>()
        for (segment in rawQuery.split('&')) {
            if (segment.isEmpty()) continue
            val eq = segment.indexOf('=')
            val rawKey = if (eq >= 0) segment.substring(0, eq) else segment
            val rawVal = if (eq >= 0) segment.substring(eq + 1) else ""
            val key = percentDecodeUtf8(rawKey)
                ?: return DeepLinkParseResult.Invalid("参数名包含无效的 URL 编码")
            val value = percentDecodeUtf8(rawVal)
                ?: return DeepLinkParseResult.Invalid("参数值包含无效的 URL 编码")
            params[key.lowercase(Locale.ROOT)] = value
        }

        val rawUrl = params["url"]
        if (rawUrl.isNullOrEmpty()) {
            return DeepLinkParseResult.Invalid("缺少诊断接收地址（url）参数")
        }
        if (rawUrl.any { it.isWhitespace() || it.isISOControl() }) {
            return DeepLinkParseResult.Invalid("接收地址包含非法空白或控制字符")
        }
        if (!rawUrl.startsWith("https://")) {
            return DeepLinkParseResult.Invalid("仅允许使用 https:// 加密地址")
        }
        val normalizedUrl = rawUrl.trimEnd('/')
        if (!isValidHttpsEndpointUrl(normalizedUrl)) {
            return DeepLinkParseResult.Invalid("接收地址格式无效或缺少合法主机名")
        }

        val rawToken = params["token"]
        val parsedToken: String? = if (rawToken.isNullOrEmpty()) {
            null
        } else {
            if (!isValidBearerToken(rawToken)) {
                return DeepLinkParseResult.Invalid("访问令牌包含非法空白、控制字符或非 ASCII 字符")
            }
            rawToken
        }

        val rawEnabled = params["enabled"]
        val enableAfterApply = when (rawEnabled?.lowercase(Locale.ROOT)) {
            null, "", "1", "true" -> true
            "0", "false" -> false
            else -> return DeepLinkParseResult.Invalid("enabled 参数仅支持 true/false/1/0")
        }

        return DeepLinkParseResult.Valid(
            PendingTelemetryDeepLink(
                endpointUrl = normalizedUrl,
                bearerToken = parsedToken,
                enableAfterApply = enableAfterApply,
            ),
        )
    }

    private fun percentDecodeUtf8(input: String): String? {
        if ('%' !in input) return input
        val out = ByteArrayOutputStream(input.length)
        var i = 0
        while (i < input.length) {
            val ch = input[i]
            if (ch == '%') {
                if (i + 2 >= input.length) return null
                val hi = Character.digit(input[i + 1], 16)
                val lo = Character.digit(input[i + 2], 16)
                if (hi < 0 || lo < 0) return null
                out.write((hi shl 4) or lo)
                i += 3
            } else {
                val bytes = ch.toString().toByteArray(Charsets.UTF_8)
                out.write(bytes)
                i++
            }
        }
        return out.toString(Charsets.UTF_8.name())
    }
}
