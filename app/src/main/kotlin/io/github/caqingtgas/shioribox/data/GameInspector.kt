package io.github.caqingtgas.shioribox.data

import io.github.caqingtgas.shioribox.core.engine.GameDirectoryScanner
import io.github.caqingtgas.shioribox.core.model.WebGameProbeResult
import io.github.caqingtgas.shioribox.core.pe.PeIconExtractor
import io.github.caqingtgas.shioribox.core.web.WebGameDetector
import io.github.caqingtgas.shioribox.runtime.LauncherLogger
import io.github.caqingtgas.shioribox.runtime.ShioriRuntimeManager
import io.github.caqingtgas.shioribox.runtime.hasExistingIsolatedPrefix
import java.io.File
import java.security.MessageDigest
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/** File inspection is deliberately outside Room transactions, including WebView dependency scans. */
internal class GameInspector(
    private val filesDir: File,
    private val gameDao: GameEntryDao,
    private val gpuRenderer: () -> String,
    private val logsDir: () -> File,
    private val preferArm64EcForNew32Bit: () -> Boolean = { true },
) {
    suspend fun importEntries(
        gameDir: File,
        entries: List<File>,
        makePrimary: Boolean,
        defaultAutoFit: Boolean,
    ): List<GameEntryEntity> = withContext(Dispatchers.IO) {
        val dir = gameDir.canonicalFile
        require(dir.isDirectory) { "游戏目录无效" }
        val candidates = entries.ifEmpty { GameDirectoryScanner.discoverPrimaryExecutables(dir) }
        require(candidates.isNotEmpty()) { "未找到可导入的游戏程序或网页入口" }
        val gpu = gpuRenderer()
        val workKey = ShioriRuntimeManager.workKeyForDirectory(dir)
        val hasWow64 = hasExistingIsolatedPrefix(filesDir, workKey, useArm64Ec = false)
        val hasArm64Ec = hasExistingIsolatedPrefix(filesDir, workKey, useArm64Ec = true)
        val arm64EcReady = preferArm64EcForNew32Bit()
        // New variants bypass mergeScan. Prefer WoW64 when it holds the work's only prefix.
        val effectiveArm64EcReady = arm64EcReady && !(hasWow64 && !hasArm64Ec)
        val scans = candidates.map { it.canonicalFile }.distinct().map { file ->
            require(file.isFile && file.toPath().startsWith(dir.toPath())) { "启动文件必须位于游戏目录内" }
            inspect(dir, file, gpu, defaultAutoFit, effectiveArm64EcReady)
        }
        gameDao.importScans(scans, makePrimary, hasWow64Prefix = hasWow64, hasArm64EcPrefix = hasArm64Ec)
    }

    suspend fun refreshOnStartup() = withContext(Dispatchers.IO) {
        val entries = gameDao.listAll()
        if (entries.isEmpty()) return@withContext
        val gpu = gpuRenderer()
        val arm64EcReady = preferArm64EcForNew32Bit()
        for (siblings in entries.groupBy { it.gameDirPath }.values) {
            for (entry in siblings.sortedBy { it.isAuxiliaryTool() }) {
                try {
                    rescan(entry, gpu, reuseIcon = true, arm64EcReady = arm64EcReady)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    LauncherLogger.info(logsDir(), "GameInspector", "Skipped metadata refresh: ${e.javaClass.simpleName}")
                }
            }
        }
    }

    suspend fun rescan(
        entry: GameEntryEntity,
        gpu: String = gpuRenderer(),
        reuseIcon: Boolean = false,
        arm64EcReady: Boolean = preferArm64EcForNew32Bit(),
    ): GameEntryEntity? {
        val dir = File(entry.gameDirPath).canonicalFile
        val file = File(dir, entry.executableName).canonicalFile
        if (!dir.isDirectory || !file.isFile || !file.toPath().startsWith(dir.toPath())) return null
        val cachedIcon = entry.extractedIconPath?.takeIf { reuseIcon && File(filesDir, it).isFile }
        val scan = inspect(dir, file, gpu, entry.autoFitWindow, arm64EcReady, entry.id, cachedIcon)
        val workKey = entry.workKey()
        return gameDao.refreshScan(
            scan,
            hasWow64Prefix = hasExistingIsolatedPrefix(filesDir, workKey, useArm64Ec = false),
            hasArm64EcPrefix = hasExistingIsolatedPrefix(filesDir, workKey, useArm64Ec = true),
        )
    }

    private fun inspect(
        dir: File,
        file: File,
        gpu: String,
        defaultAutoFit: Boolean,
        arm64EcReady: Boolean,
        id: String = UUID.randomUUID().toString(),
        cachedIcon: String? = null,
    ): GameEntryEntity {
        val report = GameDirectoryScanner.inspectGame(dir, file, gpu, arm64EcReady)
        val windows = file.extension.equals("exe", true)
        val relative = file.relativeTo(dir).invariantSeparatorsPath
        val web = report.webProbe
        require(windows || (web.canRunInNativeWebView && relative == (web.asarRelativePath ?: web.entryRelativePath))) {
            web.fallbackReasonZh ?: "无法识别启动文件"
        }
        val preset = report.recommendedPreset
        return GameEntryEntity(
            id = id,
            title = GameDirectoryScanner.deriveDisplayTitle(dir, file),
            gameDirPath = dir.absolutePath,
            executableName = relative,
            engineId = report.engine.engineId,
            engineDisplayName = report.engine.displayName,
            peArchitecture = report.pe.architecture.name,
            requiresVcRedist = report.pe.requiresVcRedist,
            recommendedLocale = preset.recommendedLocale.name,
            wineRuntimeMode = preset.wineRuntime.name,
            rendererBackend = preset.renderer.name,
            vulkanDriverMode = preset.vulkanDriver.name,
            translatorPreset = preset.translatorPreset.name,
            virtualDesktop = preset.virtualDesktop,
            resolution = preset.resolution,
            launchTrack = preset.launchTrack.name,
            detectedHookDllsJson = Json.encodeToString(report.hookDlls),
            coverRelativePath = report.detectedCoverRelativePath,
            autoFitWindow = defaultAutoFit,
            extractedIconPath = if (windows) cachedIcon ?: extractAndCacheIcon(file) else null,
            variantLabel = GameDirectoryScanner.classifyExecutableLabel(file, dir),
        )
    }

    private fun extractAndCacheIcon(canonExe: File): String? = runCatching {
        val diag = PeIconExtractor.extractBestIconWithDiagnostic(canonExe)
        val pngBytes = diag.pngBytes
        if (pngBytes == null) {
            LauncherLogger.info(
                logsDir(),
                "IconExtract",
                "${canonExe.name} (${canonExe.length()}B): ${diag.reason}",
            )
            return@runCatching null
        }
        val iconsDir = File(filesDir, "icons").apply { mkdirs() }
        val key = sha256Hex("${canonExe.absolutePath}|${canonExe.length()}|${canonExe.lastModified()}").take(24)
        val outFile = File(iconsDir, "$key.png")
        val tmpFile = File.createTempFile("icon-", ".tmp", iconsDir)
        try {
            tmpFile.writeBytes(pngBytes)
            check(tmpFile.renameTo(outFile))
        } finally {
            tmpFile.delete()
        }
        "icons/$key.png"
    }.getOrNull()

    private fun sha256Hex(text: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }

    companion object {
        fun probeWebGame(dir: File, entry: GameEntryEntity): WebGameProbeResult {
            val file = File(dir, entry.executableName)
            // A launch subdirectory can have its own www or resources/app.asar. The scanner
            // translates those paths back to the work root, including archive-internal paths.
            return if (file.parentFile != dir || file.extension.equals("exe", true)) {
                GameDirectoryScanner.inspectGame(dir, file).webProbe
            } else {
                WebGameDetector.probe(dir)
            }
        }
    }
}
