package io.github.caqingtgas.shioribox.diag

import java.io.ByteArrayOutputStream
import java.util.Locale

/**
 * Pure text parser for explicit user-pasted pairing strings:
 * `shioribox-pair://v1?url=https%3A%2F%2F...&token=...`
 *
 * Intentionally NOT registered as an Android BROWSABLE deep link to prevent external phishing/hijack.
 */
object TelemetryPairingParser {
    private const val SCHEME = "shioribox-pair"
    private const val VERSION_HOST = "v1"

    fun parse(rawInput: String?): PairingParseResult {
        if (rawInput.isNullOrBlank()) {
            return PairingParseResult.Invalid("剪贴板为空，请先复制 shioribox-pair://v1?... 配对串")
        }
        val trimmed = rawInput.trim()
        val schemeEnd = trimmed.indexOf("://")
        if (schemeEnd <= 0) {
            return PairingParseResult.Invalid("配对串格式无效，必须以 shioribox-pair://v1? 开头")
        }
        val scheme = trimmed.substring(0, schemeEnd)
        if (!scheme.equals(SCHEME, ignoreCase = true)) {
            return PairingParseResult.Invalid("仅支持 shioribox-pair://v1 配对串")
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

        if (!host.equals(VERSION_HOST, ignoreCase = true)) {
            return PairingParseResult.Invalid("不支持的配对协议版本：$host（仅支持 v1）")
        }
        if (path.isNotEmpty() && path != "/") {
            return PairingParseResult.Invalid("不支持的配对路径：$path")
        }
        if (rawQuery.isBlank()) {
            return PairingParseResult.Invalid("配对串缺少 url 与 token 参数")
        }

        val params = linkedMapOf<String, String>()
        for (segment in rawQuery.split('&')) {
            if (segment.isEmpty()) continue
            val eq = segment.indexOf('=')
            val rawKey = if (eq >= 0) segment.substring(0, eq) else segment
            val rawVal = if (eq >= 0) segment.substring(eq + 1) else ""
            val key = percentDecodeUtf8(rawKey)
                ?: return PairingParseResult.Invalid("配对串参数名包含无效的 URL 编码")
            val value = percentDecodeUtf8(rawVal)
                ?: return PairingParseResult.Invalid("配对串参数值包含无效的 URL 编码")
            params[key.lowercase(Locale.ROOT)] = value
        }

        val rawUrl = params["url"]
        if (rawUrl.isNullOrEmpty()) {
            return PairingParseResult.Invalid("缺少远程诊断接收地址（url）参数")
        }
        val urlErr = validateEndpointUrlError(rawUrl)
        if (urlErr != null) {
            return PairingParseResult.Invalid(urlErr)
        }
        val normalizedUrl = normalizeHttpsEndpointUrl(rawUrl)
        if (!isValidHttpsEndpointUrl(normalizedUrl)) {
            return PairingParseResult.Invalid("远程诊断地址格式无效")
        }

        val rawToken = params["token"]
        if (rawToken.isNullOrBlank()) {
            return PairingParseResult.Invalid("配对串缺少访问令牌（token）参数")
        }
        val tokenErr = validateBearerTokenError(rawToken)
        if (tokenErr != null) {
            return PairingParseResult.Invalid(tokenErr)
        }
        val cleanToken = rawToken.trim()
        if (!isValidBearerToken(cleanToken)) {
            return PairingParseResult.Invalid("访问令牌格式无效")
        }

        val rawEnabled = params["enabled"]
        val enableAfterApply = when (rawEnabled?.lowercase(Locale.ROOT)) {
            null, "", "1", "true" -> true
            "0", "false" -> false
            else -> return PairingParseResult.Invalid("enabled 参数仅支持 true/false/1/0")
        }

        return PairingParseResult.Valid(
            TelemetryPairingPayload(
                endpointUrl = normalizedUrl,
                bearerToken = cleanToken,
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
                out.write(ch.toString().toByteArray(Charsets.UTF_8))
                i++
            }
        }
        return out.toString(Charsets.UTF_8.name())
    }
}
