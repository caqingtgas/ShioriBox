package io.github.caqingtgas.shioribox.ui

import io.github.caqingtgas.shioribox.core.manifest.RuntimeComponentSpec
import io.github.caqingtgas.shioribox.core.manifest.RuntimeComponentType
import io.github.caqingtgas.shioribox.data.GameEntryEntity
import io.github.caqingtgas.shioribox.runtime.FastSaveSyncResult
import io.github.caqingtgas.shioribox.runtime.LargeSaveExport
import kotlinx.coroutines.CancellationException
import java.util.concurrent.atomic.AtomicLong

/**
 * P0-1: Two-phase SAF large-save export + release orchestration.
 * - Releases fast copy ONLY when [exportLargeSaves] succeeds AND `export.verified == true`.
 * - Never deletes the user-chosen exported ZIP if export succeeded and verified, even when
 *   subsequent `releaseFastCopy` fails.
 */
internal data class LargeSaveExportReleaseOutcome(
    val exportedAndVerified: Boolean,
    val releasedFastCopy: Boolean,
    val userMessageZh: String,
)

internal suspend fun executeLargeSaveExportAndRelease(
    exportLargeSaves: suspend () -> Result<LargeSaveExport>,
    releaseFastCopy: suspend (LargeSaveExport) -> Result<FastSaveSyncResult>,
): LargeSaveExportReleaseOutcome {
    val exportResult = try {
        exportLargeSaves()
    } catch (ce: CancellationException) {
        throw ce
    } catch (e: Throwable) {
        Result.failure(e)
    }

    if (exportResult.isFailure) {
        val reason = exportResult.exceptionOrNull()?.message?.takeIf { it.isNotBlank() }
            ?: "请检查保存位置与存储权限"
        return LargeSaveExportReleaseOutcome(
            exportedAndVerified = false,
            releasedFastCopy = false,
            userMessageZh = "大存档导出失败，高速副本已原样保留：$reason",
        )
    }

    val verifiedExport = exportResult.getOrThrow()
    if (!verifiedExport.verified) {
        return LargeSaveExportReleaseOutcome(
            exportedAndVerified = false,
            releasedFastCopy = false,
            userMessageZh = "大存档导出未通过回读校验，已保留高速副本，请更换位置重试",
        )
    }

    val releaseResult = try {
        releaseFastCopy(verifiedExport)
    } catch (ce: CancellationException) {
        throw ce
    } catch (e: Throwable) {
        Result.failure(e)
    }

    val count = verifiedExport.exportedLargeFiles.size
    return releaseResult.fold(
        onSuccess = {
            LargeSaveExportReleaseOutcome(
                exportedAndVerified = true,
                releasedFastCopy = true,
                userMessageZh = "已导出并校验 $count 个大存档，高速空间已安全释放",
            )
        },
        onFailure = { err ->
            val reason = err.message?.takeIf { it.isNotBlank() } ?: "请稍后手动释放"
            LargeSaveExportReleaseOutcome(
                exportedAndVerified = true,
                releasedFastCopy = false,
                userMessageZh = "已成功导出并校验 $count 个大存档（导出文件已保留），但释放高速副本失败：$reason",
            )
        },
    )
}

/**
 * P0-2: Unpair feedback formatter — never masks persistence failure (`commit()` failure etc.)
 * as a successful unpair.
 */
internal data class TelemetryUnpairFeedback(
    val succeeded: Boolean,
    val messageZh: String,
)

internal suspend fun executeTelemetryUnpair(
    unpairAction: suspend () -> Int,
): TelemetryUnpairFeedback {
    val result = try {
        Result.success(unpairAction())
    } catch (ce: CancellationException) {
        throw ce
    } catch (e: Throwable) {
        Result.failure(e)
    }
    return result.fold(
        onSuccess = { removed ->
            TelemetryUnpairFeedback(
                succeeded = true,
                messageZh = if (removed > 0) {
                    "已解除远程诊断配对并清空 $removed 份待传包"
                } else {
                    "已解除远程诊断配对并清除本地凭据"
                },
            )
        },
        onFailure = {
            TelemetryUnpairFeedback(
                succeeded = false,
                messageZh = "解绑未完成，请释放空间后重试（自动上传已保持暂停）",
            )
        },
    )
}

/**
 * P0-3: Resolves which work context to pass into Settings diagnostic bundle export.
 * - Explicit Settings override wins when still present in the library.
 * - Otherwise links to the currently selected work in the library (if explicitly selected).
 * - Otherwise returns `null`, letting Wave E-FIX-1 `DiagnosticExporter` automatically fall back
 *   to the persisted last actual Windows session (`last_windows_session.json`).
 */
internal fun resolveDiagnosticExportTarget(
    explicitSettingsGameId: String?,
    explicitlySelectedLibraryGame: GameEntryEntity?,
    allGames: List<GameEntryEntity>,
): GameEntryEntity? {
    if (!explicitSettingsGameId.isNullOrBlank()) {
        allGames.firstOrNull { it.id == explicitSettingsGameId }?.let { return it }
    }
    return explicitlySelectedLibraryGame
}

/**
 * P1-8: Combines missing required/stack components with any outdated managed components
 * (e.g., stale v0.3.3 Vulkan Wrapper or optional Turnip/DXVK) while excluding DirectX 9
 * (which requires explicit Microsoft-direct consent).
 */
internal fun computeInstallAndUpgradeSpecs(
    catalog: List<RuntimeComponentSpec>,
    missingForTarget: List<RuntimeComponentSpec>,
    outdatedIds: Set<String>,
): List<RuntimeComponentSpec> {
    val missingIds = missingForTarget.mapTo(linkedSetOf()) { it.id }
    val combined = LinkedHashMap<String, RuntimeComponentSpec>()
    for (spec in catalog) {
        if (spec.type == RuntimeComponentType.DIRECTX9) continue
        if (spec.id in missingIds || spec.id in outdatedIds) {
            combined[spec.id] = spec
        }
    }
    for (spec in missingForTarget) {
        if (spec.type != RuntimeComponentType.DIRECTX9 && spec.id !in combined) {
            combined[spec.id] = spec
        }
    }
    return combined.values.toList()
}

internal fun computeOutdatedUpgradeSpecs(
    catalog: List<RuntimeComponentSpec>,
    outdatedIds: Set<String>,
): List<RuntimeComponentSpec> =
    catalog.filter { it.id in outdatedIds && it.type != RuntimeComponentType.DIRECTX9 }

/**
 * P2: Monotonic generation gate for APK update downloads so cancelling and immediately restarting
 * a download for the exact same version can never have the older job's `finally` clear the
 * newer download's live progress.
 */
internal class MonotonicDownloadGeneration {
    private val counter = AtomicLong(0L)
    private val active = AtomicLong(0L)

    fun startNew(): Long {
        val gen = counter.incrementAndGet()
        active.set(gen)
        return gen
    }

    fun isCurrent(generation: Long): Boolean = generation > 0L && active.get() == generation

    fun cancelCurrent() {
        active.set(0L)
    }

    /** Returns true only when [generation] was still the active download and is now cleared. */
    fun finishIfCurrent(generation: Long): Boolean =
        generation > 0L && active.compareAndSet(generation, 0L)
}
