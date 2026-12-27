package io.github.caqingtgas.shioribox.ui.game

import io.github.caqingtgas.shioribox.core.doctor.CrashDoctorEngine
import io.github.caqingtgas.shioribox.core.engine.GameDirectoryScanner
import io.github.caqingtgas.shioribox.core.model.ConfigValueSource
import io.github.caqingtgas.shioribox.core.model.LaunchTrack
import io.github.caqingtgas.shioribox.core.model.WebGameProbeResult
import io.github.caqingtgas.shioribox.data.GameEntryEntity
import io.github.caqingtgas.shioribox.runtime.VnSessionOutcome
import java.io.File

internal sealed interface LaunchRouteDecision {
    data object UseWebView : LaunchRouteDecision
    data class UseWindowsWine(val fallbackNoticeZh: String? = null) : LaunchRouteDecision
    data class Blocked(val reasonZh: String) : LaunchRouteDecision
}

/**
 * Discovers a real runnable Windows main executable in [gameDir], excluding auxiliary tools
 * (uninstallers, configurators, registry helpers) and non-.exe web entries.
 */
internal fun findRunnableWindowsExecutable(gameDir: File): File? {
    if (!gameDir.isDirectory) return null
    val primary = GameDirectoryScanner.discoverPrimaryExecutables(gameDir)
    return primary.firstOrNull { candidate ->
        candidate.isFile &&
            candidate.extension.equals("exe", ignoreCase = true) &&
            !GameDirectoryScanner.isRegistryHelper(candidate) &&
            GameDirectoryScanner.classifyExecutableLabel(candidate, gameDir) !in AUXILIARY_LABELS
    }
}

private val AUXILIARY_LABELS = setOf("配置工具", "注册表工具")

/**
 * Resolves the active launch track before opening either game activity:
 * - AUTO track source always re-evaluates the latest [probe].
 * - MANUAL WINDOWS_WINE always routes to Windows (requiring a real .exe).
 * - MANUAL NATIVE_WEBVIEW routes to WebView only while [probe] confirms web runnability;
 *   otherwise gracefully falls back to Windows if the entry is an .exe or explains the block.
 */
internal fun resolveLaunchTrackDecision(
    entity: GameEntryEntity,
    probe: WebGameProbeResult?,
): LaunchRouteDecision {
    val trackSource = entity.parsedLaunchTrackSource()
    val track = entity.parsedLaunchTrack()
    val isWindowsExe = entity.executableName.endsWith(".exe", ignoreCase = true)
    val canRunWeb = probe?.canRunInNativeWebView == true
    val fallbackReason = probe?.fallbackReasonZh?.takeIf { it.isNotBlank() }

    if (trackSource == ConfigValueSource.AUTO || track == LaunchTrack.AUTO) {
        if (canRunWeb) return LaunchRouteDecision.UseWebView
        if (isWindowsExe) {
            val notice = if (track == LaunchTrack.NATIVE_WEBVIEW && fallbackReason != null) {
                "${fallbackReason}，已自动改用 Windows 兼容层启动"
            } else {
                null
            }
            return LaunchRouteDecision.UseWindowsWine(fallbackNoticeZh = notice)
        }
        return LaunchRouteDecision.Blocked(
            fallbackReason ?: "未找到可用的网页入口，请重新扫描作品目录",
        )
    }

    return when (track) {
        LaunchTrack.WINDOWS_WINE -> {
            if (isWindowsExe) {
                LaunchRouteDecision.UseWindowsWine()
            } else {
                LaunchRouteDecision.Blocked("当前入口不是 Windows 主程序，请在详情页重新扫描或添加 .exe 启动项")
            }
        }

        LaunchTrack.NATIVE_WEBVIEW -> {
            if (canRunWeb) {
                LaunchRouteDecision.UseWebView
            } else if (isWindowsExe) {
                val reason = fallbackReason ?: "当前作品已无法在内置轻运行舱运行"
                LaunchRouteDecision.UseWindowsWine(fallbackNoticeZh = "${reason}，已回落至 Windows 兼容层启动")
            } else {
                LaunchRouteDecision.Blocked(
                    fallbackReason ?: "当前作品已无法在内置轻运行舱运行，请重新扫描目录或导入 Windows 主程序",
                )
            }
        }

        LaunchTrack.AUTO -> {
            if (canRunWeb) LaunchRouteDecision.UseWebView
            else if (isWindowsExe) LaunchRouteDecision.UseWindowsWine()
            else LaunchRouteDecision.Blocked(fallbackReason ?: "未找到可用的网页入口，请重新扫描作品目录")
        }
    }
}

/**
 * Distinguishes a normal user-initiated stop from an abnormal crash for bookshelf persistence.
 * Telemetry still receives the unmodified [VnSessionOutcome].
 */
internal fun resolveRecordedSessionExit(outcome: VnSessionOutcome, isRegistryHelper: Boolean = false): Pair<Int, String?> {
    val completed = isRegistryHelper && CrashDoctorEngine.isRegistryHelperCompletionCode(outcome.exitCode)
    val stopped = outcome.userStopped && !(isRegistryHelper && outcome.exitCode == -1)
    if ((completed || stopped) && outcome.findings.isEmpty()) {
        return 0 to null
    }
    return outcome.exitCode to outcome.findings.firstOrNull()?.titleZh
}

internal fun shouldShowCrashDoctor(outcome: VnSessionOutcome): Boolean {
    if (outcome.userStopped) return false
    val abnormal = outcome.exitCode != 0 || outcome.findings.isNotEmpty()
    return abnormal && outcome.findings.isNotEmpty()
}

internal data class WebExitClassification(
    val exitCode: Int,
    val stopReason: String,
    val userStopped: Boolean,
    val diagnosisTitle: String?,
)

internal fun isCriticalStartupScriptError(message: String?): Boolean {
    if (message.isNullOrBlank()) return false
    val m = message.lowercase()
    return m.contains("referenceerror") ||
        m.contains("syntaxerror") ||
        m.contains("typeerror") ||
        m.contains("rangeerror") ||
        m.contains("urierror") ||
        m.contains("evalerror") ||
        m.contains("uncaught ") ||
        m.contains("failed to load")
}

internal fun classifyWebSessionExit(
    loadFailureCode: Int?,
    runtimeFailureMessage: String?,
    fatalScriptError: String?,
    pageLoadedOnce: Boolean,
    userRequestedExit: Boolean,
    switchTrackExit: Boolean,
): WebExitClassification {
    if (loadFailureCode != null) {
        val code = loadFailureCode.takeIf { it != 0 } ?: -1
        return WebExitClassification(
            exitCode = code,
            stopReason = if (switchTrackExit) "SWITCH_TRACK_AFTER_LOAD_ERROR" else "WEB_LOAD_FAILED",
            userStopped = false,
            diagnosisTitle = runtimeFailureMessage?.takeIf { it.isNotBlank() } ?: "轻运行舱资源载入失败（$code）",
        )
    }
    if (!runtimeFailureMessage.isNullOrBlank()) {
        return WebExitClassification(
            exitCode = 1,
            stopReason = if (switchTrackExit) "SWITCH_TRACK_AFTER_ERROR" else "WEB_RUNTIME_ERROR",
            userStopped = false,
            diagnosisTitle = runtimeFailureMessage,
        )
    }
    if (!fatalScriptError.isNullOrBlank() && (!pageLoadedOnce || isCriticalStartupScriptError(fatalScriptError))) {
        return WebExitClassification(
            exitCode = 2,
            stopReason = if (switchTrackExit) "SWITCH_TRACK_AFTER_SCRIPT_ERROR" else "WEB_SCRIPT_ERROR",
            userStopped = false,
            diagnosisTitle = "网页脚本执行异常",
        )
    }
    val reason = when {
        switchTrackExit -> "SWITCH_TRACK_EXIT"
        userRequestedExit -> "USER_SAFE_EXIT"
        else -> "ACTIVITY_DESTROY"
    }
    return WebExitClassification(
        exitCode = 0,
        stopReason = reason,
        userStopped = true,
        diagnosisTitle = null,
    )
}
