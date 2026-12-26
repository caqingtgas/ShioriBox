package io.github.caqingtgas.shioribox.update

import android.content.Context
import android.os.Build
import io.github.caqingtgas.shioribox.BuildConfig
import io.github.caqingtgas.shioribox.core.rules.HotfixRulesConstants
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

data class UpdateCheckMeta(
    val lastCheckEpochMs: Long = 0L,
    val lastEtag: String? = null,
    val cachedManifestJson: String? = null,
    val cachedManifestSignature: String? = null,
)

interface UpdateCheckMetaStore {
    fun load(): UpdateCheckMeta
    fun save(meta: UpdateCheckMeta)
}

class InMemoryUpdateCheckMetaStore(
    initial: UpdateCheckMeta = UpdateCheckMeta(),
) : UpdateCheckMetaStore {
    @Volatile
    private var current: UpdateCheckMeta = initial

    override fun load(): UpdateCheckMeta = current

    override fun save(meta: UpdateCheckMeta) {
        current = meta
    }
}

class SharedPrefsUpdateCheckMetaStore(context: Context) : UpdateCheckMetaStore {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    override fun load(): UpdateCheckMeta = UpdateCheckMeta(
        lastCheckEpochMs = prefs.getLong(KEY_LAST_CHECK_EPOCH_MS, 0L),
        lastEtag = prefs.getString(KEY_LAST_ETAG, null)?.takeIf { it.isNotBlank() },
        cachedManifestJson = prefs.getString(KEY_CACHED_MANIFEST_JSON, null),
        cachedManifestSignature = prefs.getString(KEY_CACHED_MANIFEST_SIGNATURE, null),
    )

    override fun save(meta: UpdateCheckMeta) {
        prefs.edit().apply {
            putLong(KEY_LAST_CHECK_EPOCH_MS, meta.lastCheckEpochMs)
            putString(KEY_LAST_ETAG, meta.lastEtag)
            putString(KEY_CACHED_MANIFEST_JSON, meta.cachedManifestJson)
            putString(KEY_CACHED_MANIFEST_SIGNATURE, meta.cachedManifestSignature)
        }.apply()
    }

    companion object {
        private const val PREFS_NAME = "shioribox_update_check_meta"
        private const val KEY_LAST_CHECK_EPOCH_MS = "last_check_epoch_ms"
        private const val KEY_LAST_ETAG = "last_etag"
        private const val KEY_CACHED_MANIFEST_JSON = "cached_manifest_json"
        private const val KEY_CACHED_MANIFEST_SIGNATURE = "cached_manifest_signature"
    }
}

class AppUpdateChecker(
    private val metaStore: UpdateCheckMetaStore,
    private val manifestUrl: String = ReleaseManifestValidator.DEFAULT_MANIFEST_URL,
    private val allowedApkUrlPrefix: String = ReleaseManifestValidator.ALLOWED_APK_URL_PREFIX,
    private val client: OkHttpClient = defaultHttpClient(),
    private val cooldownMs: Long = DEFAULT_COOLDOWN_MS,
    private val requireSignature: Boolean = true,
    private val publicKeySpkiBase64: String = HotfixRulesConstants.PINNED_P256_PUBLIC_KEY_SPKI_B64,
) {
    constructor(context: Context) : this(metaStore = SharedPrefsUpdateCheckMetaStore(context))

    suspend fun checkForUpdate(
        force: Boolean,
        currentVersionCode: Int = BuildConfig.VERSION_CODE,
        deviceSdkInt: Int = Build.VERSION.SDK_INT,
        nowEpochMs: Long = System.currentTimeMillis(),
    ): UpdateCheckResult = withContext(Dispatchers.IO) {
        val meta = runCatching { metaStore.load() }.getOrElse {
            return@withContext rejectCache("本地更新缓存已损坏，请重新检查更新")
        }

        if (!force && isWithinCooldown(meta.lastCheckEpochMs, nowEpochMs, cooldownMs)) {
            return@withContext evaluateCachedManifest(meta, currentVersionCode, deviceSdkInt)
        }

        val parsedManifestUrl = manifestUrl.toHttpUrlOrNull()
            ?: return@withContext UpdateCheckResult.Failed("更新清单地址格式无效")
        if (parsedManifestUrl.host.equals("api.github.com", ignoreCase = true)) {
            return@withContext UpdateCheckResult.Failed("禁止通过受限 API 通道检查更新")
        }

        val reqBuilder = Request.Builder()
            .url(parsedManifestUrl)
            .header("User-Agent", USER_AGENT)
            .get()

        val etagToSend = sanitizeHeaderValue(meta.lastEtag)
        if (!etagToSend.isNullOrBlank() && !meta.cachedManifestJson.isNullOrBlank()) {
            reqBuilder.header("If-None-Match", etagToSend)
        }

        val call = client.newCall(reqBuilder.build())
        val manifestFetch = try {
            executeCancellable(call) { response ->
                when (response.code) {
                    304 -> ManifestFetchOutcome.NotModified(
                        etag = sanitizeHeaderValue(response.header("ETag")) ?: meta.lastEtag,
                    )

                    200 -> {
                        val body = response.body
                            ?: return@executeCancellable ManifestFetchOutcome.Error("更新服务器返回空响应")
                        val contentLength = body.contentLength()
                        if (contentLength > ReleaseManifestValidator.MAX_MANIFEST_BYTES) {
                            return@executeCancellable ManifestFetchOutcome.Error(
                                "版本清单体积超过 ${ReleaseManifestValidator.MAX_MANIFEST_BYTES / 1024} KiB 安全上限",
                            )
                        }
                        val rawBytes = body.byteStream().use { input ->
                            readBoundedBytes(input, ReleaseManifestValidator.MAX_MANIFEST_BYTES)
                        } ?: return@executeCancellable ManifestFetchOutcome.Error(
                            "版本清单体积超过 ${ReleaseManifestValidator.MAX_MANIFEST_BYTES / 1024} KiB 安全上限",
                        )
                        ManifestFetchOutcome.Downloaded(
                            rawBytes = rawBytes,
                            etag = sanitizeHeaderValue(response.header("ETag")),
                        )
                    }

                    else -> ManifestFetchOutcome.Error("检查更新失败（HTTP ${response.code}），请稍后重试")
                }
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: IOException) {
            currentCoroutineContext().ensureActive()
            return@withContext UpdateCheckResult.Failed("无法连接更新服务：${e.message ?: e.javaClass.simpleName}")
        } catch (t: Throwable) {
            currentCoroutineContext().ensureActive()
            return@withContext UpdateCheckResult.Failed("检查更新时发生异常：${t.message ?: t.javaClass.simpleName}")
        }

        when (manifestFetch) {
            is ManifestFetchOutcome.Error -> UpdateCheckResult.Failed(manifestFetch.messageZh)
            is ManifestFetchOutcome.NotModified -> {
                val result = evaluateCachedManifest(meta, currentVersionCode, deviceSdkInt)
                if (result !is UpdateCheckResult.Failed) {
                    metaStore.save(meta.copy(lastCheckEpochMs = nowEpochMs, lastEtag = manifestFetch.etag))
                }
                result
            }

            is ManifestFetchOutcome.Downloaded -> {
                val sigOutcome = fetchSignature("$manifestUrl.sig")
                val signatureBase64 = when (sigOutcome) {
                    is SignatureFetchOutcome.Present -> sigOutcome.signatureBase64
                    SignatureFetchOutcome.Absent -> null
                    is SignatureFetchOutcome.Error -> {
                        return@withContext UpdateCheckResult.Failed(sigOutcome.messageZh)
                    }
                }

                val validation = ReleaseManifestValidator.parseAndValidate(
                    rawBytes = manifestFetch.rawBytes,
                    currentVersionCode = currentVersionCode,
                    deviceSdkInt = deviceSdkInt,
                    allowedApkUrlPrefix = allowedApkUrlPrefix,
                    signatureBase64 = signatureBase64,
                    publicKeySpkiBase64 = publicKeySpkiBase64,
                )
                if (validation is UpdateCheckResult.Failed) {
                    metaStore.save(UpdateCheckMeta())
                } else if (signatureBase64 != null) {
                    // Store the signed representation verbatim, including whitespace and the final newline.
                    val json = runCatching { manifestFetch.rawBytes.decodeToString(throwOnInvalidSequence = true) }
                        .getOrElse { return@withContext rejectCache("版本清单编码无效") }
                    metaStore.save(
                        UpdateCheckMeta(
                            lastCheckEpochMs = nowEpochMs,
                            lastEtag = manifestFetch.etag,
                            cachedManifestJson = json,
                            cachedManifestSignature = signatureBase64,
                        ),
                    )
                } else {
                    // Explicitly unsigned development responses cannot seed an ETag or cooldown.
                    metaStore.save(UpdateCheckMeta())
                }
                validation
            }
        }
    }

    private suspend fun fetchSignature(sigUrl: String): SignatureFetchOutcome {
        val parsedSigUrl = sigUrl.toHttpUrlOrNull()
            ?: return if (requireSignature) {
                SignatureFetchOutcome.Error("版本清单签名地址格式无效")
            } else {
                SignatureFetchOutcome.Absent
            }
        val req = Request.Builder()
            .url(parsedSigUrl)
            .header("User-Agent", USER_AGENT)
            .get()
            .build()
        val call = client.newCall(req)
        return try {
            executeCancellable(call) { response ->
                when (response.code) {
                    200 -> {
                        val body = response.body
                            ?: return@executeCancellable SignatureFetchOutcome.Error("版本清单签名响应为空")
                        if (body.contentLength() > MAX_SIGNATURE_BYTES) {
                            return@executeCancellable SignatureFetchOutcome.Error("版本清单签名文件超过安全大小上限")
                        }
                        val bytes = body.byteStream().use { input ->
                            readBoundedBytes(input, MAX_SIGNATURE_BYTES)
                        } ?: return@executeCancellable SignatureFetchOutcome.Error("版本清单签名文件超过安全大小上限")
                        val text = bytes.toString(Charsets.UTF_8).trim()
                        if (text.isEmpty()) {
                            SignatureFetchOutcome.Error("版本清单签名内容为空")
                        } else {
                            SignatureFetchOutcome.Present(text)
                        }
                    }

                    404 -> {
                        if (requireSignature) {
                            SignatureFetchOutcome.Error("远端缺少版本清单签名文件（HTTP 404）")
                        } else {
                            SignatureFetchOutcome.Absent
                        }
                    }

                    else -> {
                        if (requireSignature) {
                            SignatureFetchOutcome.Error("拉取版本清单签名失败（HTTP ${response.code}）")
                        } else {
                            SignatureFetchOutcome.Absent
                        }
                    }
                }
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: IOException) {
            currentCoroutineContext().ensureActive()
            if (requireSignature) {
                SignatureFetchOutcome.Error("无法拉取版本清单签名：${e.message ?: e.javaClass.simpleName}")
            } else {
                SignatureFetchOutcome.Absent
            }
        } catch (t: Throwable) {
            currentCoroutineContext().ensureActive()
            if (requireSignature) {
                SignatureFetchOutcome.Error("拉取版本清单签名异常：${t.message ?: t.javaClass.simpleName}")
            } else {
                SignatureFetchOutcome.Absent
            }
        }
    }

    private fun rejectCache(messageZh: String): UpdateCheckResult.Failed {
        metaStore.save(UpdateCheckMeta())
        return UpdateCheckResult.Failed(messageZh)
    }

    private fun evaluateCachedManifest(
        meta: UpdateCheckMeta,
        currentVersionCode: Int,
        deviceSdkInt: Int,
    ): UpdateCheckResult {
        val raw = meta.cachedManifestJson
        val signature = meta.cachedManifestSignature
        if (raw.isNullOrBlank() || signature.isNullOrBlank() || signature.length > MAX_SIGNATURE_BYTES) {
            return rejectCache("缓存的版本清单或签名不完整，请重新检查更新")
        }
        val result = ReleaseManifestValidator.parseAndValidate(
            rawBytes = raw.toByteArray(Charsets.UTF_8),
            currentVersionCode = currentVersionCode,
            deviceSdkInt = deviceSdkInt,
            allowedApkUrlPrefix = allowedApkUrlPrefix,
            signatureBase64 = signature,
            publicKeySpkiBase64 = publicKeySpkiBase64,
        )
        if (result is UpdateCheckResult.Failed) return rejectCache(result.messageZh)
        return result
    }

    private suspend fun <T> executeCancellable(
        call: Call,
        block: (okhttp3.Response) -> T,
    ): T = coroutineScope {
        val completed = AtomicBoolean(false)
        val cancelWatcher = launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                awaitCancellation()
            } finally {
                if (!completed.get()) {
                    call.cancel()
                }
            }
        }
        try {
            call.execute().use { response ->
                currentCoroutineContext().ensureActive()
                block(response)
            }
        } finally {
            completed.set(true)
            cancelWatcher.cancel()
        }
    }

    private sealed class ManifestFetchOutcome {
        class Downloaded(val rawBytes: ByteArray, val etag: String?) : ManifestFetchOutcome()
        data class NotModified(val etag: String?) : ManifestFetchOutcome()
        data class Error(val messageZh: String) : ManifestFetchOutcome()
    }

    private sealed class SignatureFetchOutcome {
        data class Present(val signatureBase64: String) : SignatureFetchOutcome()
        data object Absent : SignatureFetchOutcome()
        data class Error(val messageZh: String) : SignatureFetchOutcome()
    }

    companion object {
        const val DEFAULT_COOLDOWN_MS = 6L * 3600L * 1000L
        private const val MAX_SIGNATURE_BYTES = 4 * 1024
        private const val USER_AGENT = "ShioriBox-Updater/1.0"

        fun defaultHttpClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(6, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .followRedirects(true)
            .build()

        internal fun isWithinCooldown(
            lastCheckEpochMs: Long,
            nowEpochMs: Long,
            cooldownMs: Long,
        ): Boolean {
            if (cooldownMs <= 0L || lastCheckEpochMs <= 0L) return false
            val elapsed = nowEpochMs - lastCheckEpochMs
            return elapsed in 0L until cooldownMs
        }

        internal fun readBoundedBytes(input: InputStream, maxBytes: Int): ByteArray? {
            val out = ByteArrayOutputStream()
            val buf = ByteArray(8 * 1024)
            var total = 0
            while (true) {
                val read = input.read(buf)
                if (read < 0) break
                total += read
                if (total > maxBytes) return null
                out.write(buf, 0, read)
            }
            return out.toByteArray()
        }

        private fun sanitizeHeaderValue(raw: String?): String? {
            if (raw.isNullOrBlank()) return null
            val trimmed = raw.trim()
            if (trimmed.any { it == '\r' || it == '\n' || it.isISOControl() }) return null
            return trimmed.take(256)
        }
    }
}
