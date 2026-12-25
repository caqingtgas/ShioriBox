package io.github.caqingtgas.shioribox.rules

import io.github.caqingtgas.shioribox.core.rules.HotfixHealthPhase
import io.github.caqingtgas.shioribox.core.rules.HotfixRulesConstants
import io.github.caqingtgas.shioribox.core.rules.HotfixRulesHolder
import io.github.caqingtgas.shioribox.core.rules.HotfixRulesState
import io.github.caqingtgas.shioribox.core.rules.HotfixRulesStore
import io.github.caqingtgas.shioribox.core.rules.RulesVerifyResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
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

sealed class RulesSyncOutcome {
    data class Updated(val rulesVersion: Long, val notesZh: String) : RulesSyncOutcome()
    data object UpToDate : RulesSyncOutcome()
    data class Failed(val reasonZh: String) : RulesSyncOutcome()
}

class HotfixRulesSyncer(
    private val store: HotfixRulesStore,
    private val rulesUrl: String = DEFAULT_RULES_URL,
    private val sigUrl: String = DEFAULT_RULES_SIG_URL,
    private val client: OkHttpClient = defaultHttpClient(),
    private val cooldownMs: Long = DEFAULT_COOLDOWN_MS,
) {
    private val syncMutex = Mutex()
    private val _state = MutableStateFlow(HotfixRulesState())
    val state: StateFlow<HotfixRulesState> = _state.asStateFlow()

    fun initializeFromDisk(): HotfixRulesState {
        val loaded = store.loadState()
        HotfixRulesHolder.update(loaded.activeBundle)
        _state.value = loaded
        return loaded
    }

    suspend fun syncIfDue(
        force: Boolean,
        nowEpochMs: Long = System.currentTimeMillis(),
    ): RulesSyncOutcome = syncMutex.withLock {
        withContext(Dispatchers.IO) {
            val currentState = store.loadState()
            _state.value = currentState

            if (!force && isWithinCooldown(currentState.lastCheckEpochMs, nowEpochMs, cooldownMs)) {
                return@withContext RulesSyncOutcome.UpToDate
            }

            val parsedRulesUrl = rulesUrl.toHttpUrlOrNull()
            val parsedSigUrl = sigUrl.toHttpUrlOrNull()
            if (parsedRulesUrl == null || parsedSigUrl == null) {
                return@withContext failAndPersist("云端规则地址格式无效", nowEpochMs)
            }
            if (parsedRulesUrl.host.equals("api.github.com", ignoreCase = true) ||
                parsedSigUrl.host.equals("api.github.com", ignoreCase = true)
            ) {
                return@withContext failAndPersist("禁止通过受限 API 通道拉取云端规则", nowEpochMs)
            }

            val reqBuilder = Request.Builder()
                .url(parsedRulesUrl)
                .header("User-Agent", USER_AGENT)
                .get()

            val etagToSend = sanitizeHeaderValue(currentState.lastEtag)
            val canReuseEtag = currentState.activeBundle != null || currentState.quarantinedVersion != null
            if (!etagToSend.isNullOrBlank() && canReuseEtag) {
                reqBuilder.header("If-None-Match", etagToSend)
            }

            val rulesCall = client.newCall(reqBuilder.build())
            val rulesFetch = try {
                executeCancellable(rulesCall) { rulesResponse ->
                    when (rulesResponse.code) {
                        304 -> RulesFetchResult.NotModified(
                            etag = sanitizeHeaderValue(rulesResponse.header("ETag")),
                        )

                        200 -> {
                            val body = rulesResponse.body
                                ?: return@executeCancellable RulesFetchResult.Failure("云端规则响应为空")
                            if (body.contentLength() > HotfixRulesConstants.MAX_BUNDLE_BYTES) {
                                return@executeCancellable RulesFetchResult.Failure(
                                    "云端规则包体积超过 ${HotfixRulesConstants.MAX_BUNDLE_BYTES / 1024} KiB 安全上限",
                                )
                            }
                            val rawJsonBytes = body.byteStream().use { input ->
                                readBoundedBytes(input, HotfixRulesConstants.MAX_BUNDLE_BYTES)
                            } ?: return@executeCancellable RulesFetchResult.Failure(
                                "云端规则包体积超过 ${HotfixRulesConstants.MAX_BUNDLE_BYTES / 1024} KiB 安全上限",
                            )
                            RulesFetchResult.Downloaded(
                                rawJsonBytes = rawJsonBytes,
                                etag = sanitizeHeaderValue(rulesResponse.header("ETag")),
                            )
                        }

                        else -> RulesFetchResult.Failure("拉取云端规则失败（HTTP ${rulesResponse.code}）")
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: IOException) {
                currentCoroutineContext().ensureActive()
                return@withContext failAndPersist(
                    "无法连接云端规则服务：${e.message ?: e.javaClass.simpleName}",
                    nowEpochMs,
                )
            } catch (t: Throwable) {
                currentCoroutineContext().ensureActive()
                return@withContext failAndPersist(
                    "同步云端规则时发生异常：${t.message ?: t.javaClass.simpleName}",
                    nowEpochMs,
                )
            }

            when (rulesFetch) {
                is RulesFetchResult.Failure -> failAndPersist(rulesFetch.reasonZh, nowEpochMs)
                is RulesFetchResult.NotModified -> {
                    store.recordCheckSuccessNoChange(
                        etag = rulesFetch.etag,
                        nowEpochMs = nowEpochMs,
                    )
                    val refreshed = store.loadState()
                    HotfixRulesHolder.update(refreshed.activeBundle)
                    _state.value = refreshed
                    RulesSyncOutcome.UpToDate
                }

                is RulesFetchResult.Downloaded -> {
                    val sigResult = fetchRequiredSignature(parsedSigUrl.toString())
                    val signatureBase64 = when (sigResult) {
                        is SigFetchResult.Success -> sigResult.signatureBase64
                        is SigFetchResult.Failure -> {
                            return@withContext failAndPersist(sigResult.reasonZh, nowEpochMs)
                        }
                    }

                    when (
                        val applyResult = store.applyVerifiedBundle(
                            rawJsonBytes = rulesFetch.rawJsonBytes,
                            signatureBase64 = signatureBase64,
                            etag = rulesFetch.etag,
                            nowEpochMs = nowEpochMs,
                        )
                    ) {
                        is RulesVerifyResult.Valid -> {
                            HotfixRulesHolder.update(applyResult.bundle)
                            val refreshed = store.loadState()
                            _state.value = refreshed
                            val unchanged = currentState.activeBundle != null &&
                                currentState.activeBundle == applyResult.bundle
                            if (unchanged) {
                                RulesSyncOutcome.UpToDate
                            } else {
                                RulesSyncOutcome.Updated(
                                    rulesVersion = applyResult.bundle.rulesVersion,
                                    notesZh = applyResult.bundle.notesZh,
                                )
                            }
                        }

                        is RulesVerifyResult.Rejected -> {
                            val refreshed = store.loadState()
                            HotfixRulesHolder.update(refreshed.activeBundle)
                            _state.value = refreshed
                            RulesSyncOutcome.Failed(applyResult.reason)
                        }
                    }
                }
            }
        }
    }

    fun resetToBuiltin(clearBlockedVersions: Boolean = false): HotfixRulesState {
        val resetState = store.resetToBuiltin(clearBlockedVersions = clearBlockedVersions)
        HotfixRulesHolder.update(null)
        _state.value = resetState
        return resetState
    }

    fun recordBootCrash(rulesVersion: Long? = state.value.activeBundle?.rulesVersion): Long? =
        recordCrash(HotfixHealthPhase.APP_BOOT, rulesVersion)

    fun recordGamePrepareCrash(rulesVersion: Long? = state.value.activeBundle?.rulesVersion): Long? =
        recordCrash(HotfixHealthPhase.GAME_PREPARE, rulesVersion)

    fun recordCrash(phase: HotfixHealthPhase, expectedRulesVersion: Long?): Long? {
        val quarantined = store.recordCrash(phase, expectedRulesVersion)
        val refreshed = store.loadState()
        if (quarantined != null) {
            HotfixRulesHolder.update(null)
        } else {
            HotfixRulesHolder.update(refreshed.activeBundle)
        }
        _state.value = refreshed
        return quarantined
    }

    fun markBootHealthy(expectedRulesVersion: Long? = state.value.activeBundle?.rulesVersion) {
        store.markPhaseHealthy(HotfixHealthPhase.APP_BOOT, expectedRulesVersion)
        _state.value = store.loadState()
    }

    fun markGamePrepareHealthy(expectedRulesVersion: Long? = state.value.activeBundle?.rulesVersion) {
        store.markPhaseHealthy(HotfixHealthPhase.GAME_PREPARE, expectedRulesVersion)
        _state.value = store.loadState()
    }

    private suspend fun fetchRequiredSignature(url: String): SigFetchResult {
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", USER_AGENT)
            .get()
            .build()
        val call = client.newCall(req)
        return try {
            executeCancellable(call) { response ->
                if (response.code != 200) {
                    return@executeCancellable SigFetchResult.Failure("拉取云端规则签名失败（HTTP ${response.code}）")
                }
                val body = response.body
                    ?: return@executeCancellable SigFetchResult.Failure("云端规则签名响应为空")
                if (body.contentLength() > MAX_SIGNATURE_BYTES) {
                    return@executeCancellable SigFetchResult.Failure("云端规则签名文件超过 4 KiB 安全上限")
                }
                val sigBytes = body.byteStream().use { input ->
                    readBoundedBytes(input, MAX_SIGNATURE_BYTES)
                } ?: return@executeCancellable SigFetchResult.Failure("云端规则签名文件超过 4 KiB 安全上限")
                val text = sigBytes.toString(Charsets.UTF_8).trim()
                if (text.isEmpty()) {
                    SigFetchResult.Failure("云端规则签名内容为空")
                } else {
                    SigFetchResult.Success(text)
                }
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: IOException) {
            currentCoroutineContext().ensureActive()
            SigFetchResult.Failure("无法拉取云端规则签名：${e.message ?: e.javaClass.simpleName}")
        } catch (t: Throwable) {
            currentCoroutineContext().ensureActive()
            SigFetchResult.Failure("拉取云端规则签名异常：${t.message ?: t.javaClass.simpleName}")
        }
    }

    private fun failAndPersist(reasonZh: String, nowEpochMs: Long): RulesSyncOutcome.Failed {
        runCatching { store.recordCheckFailure(reasonZh, nowEpochMs) }
        val refreshed = runCatching { store.loadState() }.getOrDefault(_state.value)
        HotfixRulesHolder.update(refreshed.activeBundle)
        _state.value = refreshed
        return RulesSyncOutcome.Failed(reasonZh)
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

    private sealed class RulesFetchResult {
        class Downloaded(val rawJsonBytes: ByteArray, val etag: String?) : RulesFetchResult()
        data class NotModified(val etag: String?) : RulesFetchResult()
        data class Failure(val reasonZh: String) : RulesFetchResult()
    }

    private sealed class SigFetchResult {
        data class Success(val signatureBase64: String) : SigFetchResult()
        data class Failure(val reasonZh: String) : SigFetchResult()
    }

    companion object {
        const val DEFAULT_RULES_URL =
            "https://raw.githubusercontent.com/caqingtgas/ShioriBox/main/rules/v1/rules-bundle.json"
        const val DEFAULT_RULES_SIG_URL =
            "https://raw.githubusercontent.com/caqingtgas/ShioriBox/main/rules/v1/rules-bundle.json.sig"
        const val DEFAULT_COOLDOWN_MS = 6L * 3600L * 1000L
        private const val MAX_SIGNATURE_BYTES = 4 * 1024
        private const val USER_AGENT = "ShioriBox-RulesSync/1.0"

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

        private fun readBoundedBytes(input: InputStream, maxBytes: Int): ByteArray? {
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
