package io.github.caqingtgas.shioribox.diag

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import okhttp3.Call
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit

sealed class UploadOutcome {
    data class Accepted(val httpCode: Int, val duplicate: Boolean, val messageZh: String) : UploadOutcome()
    data class PermanentFailure(val httpCode: Int, val messageZh: String) : UploadOutcome()
    data class RetryableFailure(val httpCode: Int?, val messageZh: String) : UploadOutcome() {
        /** Credentials can be fixed by the user, never by a timer. */
        val authenticationRejected: Boolean get() = httpCode == 401 || httpCode == 403
    }
}

class TelemetryUploader(
    private val httpClient: OkHttpClient = defaultHttpClient(),
    private val allowInsecureLoopbackForTest: Boolean = false,
) {
    private val json = Json { ignoreUnknownKeys = true }
    private val callLock = Any()
    private val activeCalls = HashSet<Call>()

    fun cancelInFlightCalls() {
        val snapshot = synchronized(callLock) { activeCalls.toList() }
        for (call in snapshot) {
            runCatching { call.cancel() }
        }
    }

    private fun isAllowedEndpointUrl(baseUrl: String): Boolean {
        if (isValidHttpsEndpointUrl(baseUrl)) return true
        if (!allowInsecureLoopbackForTest) return false
        val origin = normalizedUrlOrigin(baseUrl) ?: return false
        return origin.startsWith("http://127.0.0.1:") || origin == "http://127.0.0.1"
    }

    fun healthCheck(endpointUrl: String): HealthCheckResult {
        val base = normalizeHttpsEndpointUrl(endpointUrl)
        if (!isAllowedEndpointUrl(base)) {
            return HealthCheckResult(
                reachable = false,
                httpCode = null,
                latencyMs = 0L,
                messageZh = "接收地址必须是以 https:// 开头的合法网址",
            )
        }
        val expectedOrigin = normalizedUrlOrigin(base)
        val targetUrl = "$base/v1/healthz"
        val startNanos = System.nanoTime()
        val request = try {
            Request.Builder()
                .url(targetUrl)
                .get()
                .build()
        } catch (t: IllegalArgumentException) {
            return HealthCheckResult(
                reachable = false,
                httpCode = null,
                latencyMs = 0L,
                messageZh = "接收地址格式无效：${t.message ?: "URL 解析失败"}",
            )
        }

        val call = httpClient.newCall(request)
        synchronized(callLock) { activeCalls.add(call) }
        return try {
            call.execute().use { response ->
                val latencyMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos).coerceAtLeast(0L)
                val code = response.code
                val actualOrigin = normalizedUrlOrigin(response.request.url.toString())
                if (response.isRedirect || (expectedOrigin != null && actualOrigin != expectedOrigin)) {
                    return HealthCheckResult(
                        reachable = false,
                        httpCode = code,
                        latencyMs = latencyMs,
                        messageZh = "拒绝跨源或重定向响应（HTTP $code），请填写直达的诊断服务地址",
                    )
                }
                val bodyText = runCatching { response.body?.string().orEmpty() }.getOrDefault("")
                if (code == 200) {
                    val okFlag = runCatching {
                        json.parseToJsonElement(bodyText)
                            .jsonObject["ok"]
                            ?.jsonPrimitive
                            ?.booleanOrNull == true
                    }.getOrDefault(false)
                    if (okFlag) {
                        HealthCheckResult(
                            reachable = true,
                            httpCode = 200,
                            latencyMs = latencyMs,
                            messageZh = "服务连接正常（${latencyMs} ms）",
                        )
                    } else {
                        HealthCheckResult(
                            reachable = false,
                            httpCode = 200,
                            latencyMs = latencyMs,
                            messageZh = "收到 HTTP 200，但响应并非 ShioriBox 诊断服务",
                        )
                    }
                } else {
                    HealthCheckResult(
                        reachable = false,
                        httpCode = code,
                        latencyMs = latencyMs,
                        messageZh = "服务响应异常（HTTP $code）",
                    )
                }
            }
        } catch (e: IOException) {
            val latencyMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos).coerceAtLeast(0L)
            HealthCheckResult(
                reachable = false,
                httpCode = null,
                latencyMs = latencyMs,
                messageZh = "连接失败：${e.message ?: e.javaClass.simpleName}",
            )
        } finally {
            synchronized(callLock) { activeCalls.remove(call) }
        }
    }

    fun uploadBundle(
        endpointUrl: String,
        bearerToken: String,
        item: QueuedTelemetryItem,
        zipFile: File,
        preExecuteAuthorize: () -> Boolean = { true },
    ): UploadOutcome {
        val base = normalizeHttpsEndpointUrl(endpointUrl)
        val token = bearerToken.trim()
        if (!isAllowedEndpointUrl(base) || !isValidBearerToken(token)) {
            return UploadOutcome.RetryableFailure(
                httpCode = null,
                messageZh = "未配置有效的 HTTPS 诊断地址或访问令牌",
            )
        }
        val expectedOrigin = normalizedUrlOrigin(base)
        if (!zipFile.isFile) {
            return UploadOutcome.PermanentFailure(
                httpCode = 0,
                messageZh = "待上传诊断包文件已丢失，已自动移出队列",
            )
        }

        val targetUrl = "$base/v1/upload"
        val request = try {
            val builder = Request.Builder()
                .url(targetUrl)
                .header("Authorization", "Bearer $token")
                .header("X-Shiori-Bundle-Id", sanitizeHeaderValue(item.bundleId))
                .post(zipFile.asRequestBody(ZIP_MEDIA_TYPE))

            if (item.sessionId.isNotBlank()) {
                builder.header("X-Shiori-Session-Id", sanitizeHeaderValue(item.sessionId))
            }
            if (item.trigger.isNotBlank()) {
                builder.header("X-Shiori-Trigger", sanitizeHeaderValue(item.trigger))
            }
            if (item.appVersion.isNotBlank()) {
                builder.header("X-Shiori-App-Version", sanitizeHeaderValue(item.appVersion))
            }
            if (item.deviceLabel.isNotBlank()) {
                builder.header("X-Shiori-Device", sanitizeHeaderValue(item.deviceLabel))
            }
            if (item.sha256Hex.isNotBlank()) {
                builder.header("X-Shiori-Sha256", sanitizeHeaderValue(item.sha256Hex))
            }
            builder.build()
        } catch (e: IllegalArgumentException) {
            return UploadOutcome.RetryableFailure(
                httpCode = null,
                messageZh = "请求配置无效：${e.message ?: "请检查地址与令牌"}",
            )
        }

        val call = httpClient.newCall(request)
        val authorizedToStart = synchronized(callLock) {
            if (!preExecuteAuthorize()) {
                false
            } else {
                activeCalls.add(call)
                true
            }
        }
        if (!authorizedToStart) {
            return UploadOutcome.RetryableFailure(
                httpCode = null,
                messageZh = "远程诊断配对已变更或解除，已取消本次上传",
            )
        }
        return try {
            call.execute().use { response ->
                val actualOrigin = normalizedUrlOrigin(response.request.url.toString())
                if (response.isRedirect || (expectedOrigin != null && actualOrigin != expectedOrigin)) {
                    return UploadOutcome.RetryableFailure(
                        httpCode = response.code,
                        messageZh = "拒绝上传重定向或跨源响应（HTTP ${response.code}），已保留原诊断包",
                    )
                }
                val bodyText = runCatching {
                    response.body?.string()?.take(MAX_RECEIPT_BODY_CHARS).orEmpty()
                }.getOrDefault("")
                classifyUploadResponse(
                    httpCode = response.code,
                    responseBody = bodyText,
                    expectedBundleId = item.bundleId,
                    expectedSha256Hex = item.sha256Hex,
                    expectedBytes = item.sizeBytes,
                )
            }
        } catch (e: IOException) {
            UploadOutcome.RetryableFailure(
                httpCode = null,
                messageZh = "网络传输失败：${e.message ?: e.javaClass.simpleName}",
            )
        } finally {
            synchronized(callLock) { activeCalls.remove(call) }
        }
    }

    companion object {
        private const val MAX_RECEIPT_BODY_CHARS = 16 * 1024
        private val ZIP_MEDIA_TYPE = "application/zip".toMediaType()
        private val receiptJson = Json { ignoreUnknownKeys = true }

        internal fun defaultHttpClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
            .retryOnConnectionFailure(false)
            .build()

        internal fun classifyUploadResponse(
            httpCode: Int,
            responseBody: String,
            expectedBundleId: String,
            expectedSha256Hex: String,
            expectedBytes: Long,
        ): UploadOutcome = when (httpCode) {
            200, 201 -> verifySuccessReceipt(
                httpCode = httpCode,
                responseBody = responseBody,
                expectedBundleId = expectedBundleId,
                expectedSha256Hex = expectedSha256Hex,
                expectedBytes = expectedBytes,
            )
            400 -> UploadOutcome.PermanentFailure(
                httpCode = 400,
                messageZh = "服务端拒绝该诊断包（HTTP 400），已移出队列",
            )
            413 -> UploadOutcome.PermanentFailure(
                httpCode = 413,
                messageZh = "诊断包超出服务端大小限制（HTTP 413），已移出队列",
            )
            401, 403 -> UploadOutcome.RetryableFailure(
                httpCode = httpCode,
                messageZh = "认证被拒绝（HTTP $httpCode），自动补传已暂停，请核对配对信息",
            )
            429 -> UploadOutcome.RetryableFailure(
                httpCode = 429,
                messageZh = "请求过于频繁（HTTP 429），稍后重试",
            )
            in 500..599 -> UploadOutcome.RetryableFailure(
                httpCode = httpCode,
                messageZh = "诊断服务暂不可用（HTTP $httpCode），稍后重试",
            )
            else -> UploadOutcome.RetryableFailure(
                httpCode = httpCode,
                messageZh = "上传暂未完成（HTTP $httpCode），已保留重试",
            )
        }

        private fun verifySuccessReceipt(
            httpCode: Int,
            responseBody: String,
            expectedBundleId: String,
            expectedSha256Hex: String,
            expectedBytes: Long,
        ): UploadOutcome {
            if (expectedBundleId.isBlank() || expectedSha256Hex.isBlank() || expectedBytes <= 0L) {
                return UploadOutcome.RetryableFailure(
                    httpCode = httpCode,
                    messageZh = "本地诊断包校验依据缺失，已保留原诊断包",
                )
            }
            val parsed = runCatching {
                val obj = receiptJson.parseToJsonElement(responseBody) as? kotlinx.serialization.json.JsonObject
                    ?: return@runCatching null
                val ok = (obj["ok"] as? kotlinx.serialization.json.JsonPrimitive)?.booleanOrNull == true
                val status = (obj["status"] as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull
                val bundleId = (obj["bundleId"] as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull
                val sha256 = (obj["sha256"] as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull
                val bytes = (obj["bytes"] as? kotlinx.serialization.json.JsonPrimitive)?.longOrNull
                ReceiptFields(ok, status, bundleId, sha256, bytes)
            }.getOrNull() ?: return UploadOutcome.RetryableFailure(
                httpCode = httpCode,
                messageZh = "未获收件回执（HTTP $httpCode 响应结构无效），已保留原诊断包",
            )

            val expectedStatus = if (httpCode == 201) "accepted" else "duplicate"
            val shaMatches = !parsed.sha256.isNullOrBlank() &&
                parsed.sha256.equals(expectedSha256Hex, ignoreCase = true)
            val bytesMatches = parsed.bytes != null && parsed.bytes == expectedBytes

            if (!parsed.ok || parsed.status != expectedStatus || parsed.bundleId != expectedBundleId || !shaMatches || !bytesMatches) {
                return UploadOutcome.RetryableFailure(
                    httpCode = httpCode,
                    messageZh = "未获有效收件回执（HTTP $httpCode 字段不符），已保留原诊断包",
                )
            }
            return if (httpCode == 201) {
                UploadOutcome.Accepted(
                    httpCode = 201,
                    duplicate = false,
                    messageZh = "已上传诊断包（$expectedBundleId）",
                )
            } else {
                UploadOutcome.Accepted(
                    httpCode = 200,
                    duplicate = true,
                    messageZh = "诊断包已存在（幂等确认）",
                )
            }
        }

        private data class ReceiptFields(
            val ok: Boolean,
            val status: String?,
            val bundleId: String?,
            val sha256: String?,
            val bytes: Long?,
        )

        internal fun sanitizeHeaderValue(raw: String): String =
            buildString(raw.length) {
                for (ch in raw) {
                    if (ch.code in 0x20..0x7E) {
                        append(ch)
                    } else if (!ch.isISOControl()) {
                        append('?')
                    }
                }
            }.trim().take(128)
    }
}
