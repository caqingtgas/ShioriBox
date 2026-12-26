package io.github.caqingtgas.shioribox.runtime

import android.net.Uri
import io.github.caqingtgas.shioribox.core.dll.DirectX9DllValidator
import io.github.caqingtgas.shioribox.core.dll.DirectX9TargetArch
import io.github.caqingtgas.shioribox.core.dll.ValidatedDirectX9Dll
import io.github.caqingtgas.shioribox.core.locale.RegValueType
import io.github.caqingtgas.shioribox.core.locale.WineRegistryEntry
import io.github.caqingtgas.shioribox.core.locale.WineRegistryPatcher
import io.github.caqingtgas.shioribox.core.manifest.RuntimeCatalog
import io.github.caqingtgas.shioribox.core.manifest.Sha256Verifier
import io.github.caqingtgas.shioribox.runtime.ShioriRuntimeManager.Companion.DIRECTX9_COMPONENT_ID
import java.io.File
import java.io.FileOutputStream
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.BasicFileAttributes
import java.util.Locale
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.zip.ZipFile
import kotlin.concurrent.thread
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString

@Serializable
private data class UserDirectX9State(
    val syswow64Dlls: Set<String> = emptySet(),
    val system32Dlls: Set<String> = emptySet(),
    val updatedAtEpochMs: Long = 0L,
)

/** User imports live outside the clean templates. Only validated, arch-specific slots are linked at launch. */
internal class DirectX9Installer(private val files: RuntimeInstallState) {
    private fun getPrefixDir() = files.compat
    private val json get() = files.json

    companion object {
        private const val USER_DX9_STATE_FILENAME = ".shiori_user_dx9_dlls.json"
        private const val MAX_USER_DX9_STATE_BYTES = 64L * 1024
        const val MAX_DX9_UPLOAD_BYTES = 256L * 1024 * 1024
        private const val MAX_DX9_ZIP_ENTRIES = 2_000
        private const val MAX_DX9_TOTAL_EXTRACTED_BYTES = 384L * 1024 * 1024
        private const val CABEXTRACT_LIST_TIMEOUT_MS = 15_000L
        private const val CABEXTRACT_SINGLE_TIMEOUT_MS = 30_000L
        private const val CABEXTRACT_OUTER_EXE_TIMEOUT_MS = 90_000L
        private const val CABEXTRACT_INNER_CAB_TIMEOUT_MS = 20_000L
        private const val CABEXTRACT_INNER_TOTAL_BUDGET_MS = 180_000L
        private const val PROCESS_OUTPUT_CAP_CHARS = 128 * 1024
        private val CAB_LIST_LINE_REGEX = Regex("""^\s*(\d+)\s*\|[^|]+\|\s*(.+?)\s*$""")
        private const val DX9_MISSING_VALID_DLL_MESSAGE =
            "未在所选文件中找到合法的 DirectX 9.0c 原生 DLL（d3dx9_*.dll / d3dcompiler_*.dll），请确认文件来自微软官方 DirectX 9.0c 安装包或有效压缩包"
        internal const val MANAGED_DX9_OVERRIDES_MARKER = ".shiori_managed_dx9_overrides"
        private const val MAX_MANAGED_DX9_MARKER_BYTES = 16 * 1024L
        internal fun readManagedDirectX9Overrides(prefixRoot: File, winePrefix: File): Set<String> {
            val marker = File(winePrefix, MANAGED_DX9_OVERRIDES_MARKER)
            if (runCatching { ArchiveExtractor.assertNoSymlinkAncestors(prefixRoot, marker) }.isFailure) {
                return emptySet()
            }
            val path = marker.toPath()
            if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) || marker.length() > MAX_MANAGED_DX9_MARKER_BYTES) {
                return emptySet()
            }
            return runCatching {
                marker.readText(Charsets.UTF_8)
                    .lineSequence()
                    .map(::normalizedDllBase)
                    .filter { DirectX9DllValidator.isWhitelistedDllName("$it.dll") }
                    .toSortedSet()
            }.getOrDefault(emptySet())
        }

        internal fun writeManagedDirectX9Overrides(prefixRoot: File, winePrefix: File, activeBaseNames: Set<String>) {
            val marker = File(winePrefix, MANAGED_DX9_OVERRIDES_MARKER)
            ArchiveExtractor.assertNoSymlinkAncestors(prefixRoot, marker)
            val normalized = activeBaseNames
                .asSequence()
                .map(::normalizedDllBase)
                .filter { DirectX9DllValidator.isWhitelistedDllName("$it.dll") }
                .toSortedSet()
            if (normalized.isEmpty()) {
                if (Files.exists(marker.toPath(), LinkOption.NOFOLLOW_LINKS)) {
                    Files.deleteIfExists(marker.toPath())
                }
            } else {
                ArchiveExtractor.writeTextIfChangedNoFollow(
                    rootDir = prefixRoot,
                    target = marker,
                    content = normalized.joinToString("\n") + "\n",
                )
            }
        }

    }

    private fun userDirectX9StateFile(): File = File(getPrefixDir(), ".wine/$USER_DX9_STATE_FILENAME")

    private data class InstalledUserDx9Entry(
        val archLabel: String,
        val normalizedFileName: String,
        val file: File,
    )

    private data class SubprocessResult(
        val exitCode: Int?,
        val timedOut: Boolean,
        val output: String,
    )

    private data class CabListEntry(
        val sizeBytes: Long,
        val path: String,
    )

    private fun readUserDirectX9State(): UserDirectX9State {
        val prefixRoot = getPrefixDir()
        val f = userDirectX9StateFile()
        if (runCatching { ArchiveExtractor.assertNoSymlinkAncestors(prefixRoot, f) }.isFailure) {
            return UserDirectX9State()
        }
        val path = f.toPath()
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) || f.length() > MAX_USER_DX9_STATE_BYTES) {
            return UserDirectX9State()
        }
        return runCatching { json.decodeFromString<UserDirectX9State>(f.readText(Charsets.UTF_8)) }
            .getOrDefault(UserDirectX9State())
    }

    private fun discoverUserDirectX9Entries(): List<InstalledUserDx9Entry> {
        val prefixRoot = getPrefixDir()
        val winePrefix = File(prefixRoot, ".wine")
        val state = readUserDirectX9State()
        val results = linkedMapOf<String, InstalledUserDx9Entry>()

        fun collectDir(archLabel: String, dir: File, trackedNames: Set<String>) {
            if (runCatching { ArchiveExtractor.assertNoSymlinkAncestors(prefixRoot, dir) }.isFailure) return
            if (!Files.isDirectory(dir.toPath(), LinkOption.NOFOLLOW_LINKS)) return
            val candidates = linkedMapOf<String, File>()
            for (tracked in trackedNames) {
                if (!DirectX9DllValidator.isWhitelistedDllName(tracked)) continue
                val file = File(dir, tracked)
                if (runCatching { ArchiveExtractor.assertNoSymlinkAncestors(prefixRoot, file) }.isSuccess) {
                    candidates[tracked.lowercase(Locale.ROOT)] = file
                }
            }
            for (file in dir.listFiles().orEmpty()) {
                if (!DirectX9DllValidator.isWhitelistedDllName(file.name)) continue
                candidates.putIfAbsent(file.name.lowercase(Locale.ROOT), file)
            }
            for ((_, file) in candidates) {
                if (!Files.isRegularFile(file.toPath(), LinkOption.NOFOLLOW_LINKS)) continue
                val validated = DirectX9DllValidator.validateNativeDll(file, file.name) ?: continue
                if ((validated.targetArch == DirectX9TargetArch.X86_32) != (archLabel == "syswow64")) continue
                val key = "$archLabel/${validated.normalizedFileName}"
                results[key] = InstalledUserDx9Entry(archLabel, validated.normalizedFileName, file)
            }
        }

        collectDir("system32", File(winePrefix, "drive_c/windows/system32"), state.system32Dlls)
        collectDir("syswow64", File(winePrefix, "drive_c/windows/syswow64"), state.syswow64Dlls)
        return results.entries.sortedBy { it.key }.map { it.value }
    }

    fun allSlotsVerified(slots: Set<String>) = listUserDirectX9InstalledFiles().all { it in slots }

    fun listUserDirectX9InstalledFiles(): List<String> =
        discoverUserDirectX9Entries().map { "${it.archLabel}/${it.normalizedFileName}" }

    fun isDirectX9DllZip(file: File): Boolean = runCatching {
        ZipFile(file).use { zipFile ->
            var count = 0
            val entries = zipFile.entries()
            while (entries.hasMoreElements()) {
                val entry = entries.nextElement()
                count++
                if (count > MAX_DX9_ZIP_ENTRIES) return@runCatching false
                if (entry.isDirectory) continue
                val baseName = entry.name.replace('\\', '/').substringAfterLast('/')
                if (DirectX9DllValidator.isWhitelistedDllName(baseName)) {
                    return@runCatching true
                }
            }
            false
        }
    }.getOrDefault(false)

    fun importUserDirectX9LocalFile(
        uri: Uri,
        onProgress: (RuntimeProgress) -> Unit,
    ): DirectX9ImportSummary {
        val resolver = requireNotNull(files.appContext) { "缺少应用上下文，无法读取本地文件" }.contentResolver
        val displayName = ArchiveExtractor.sanitizeDisplayName(files.resolveDisplayName(uri))
        val cacheDir = File(files.cacheRootDir, "dx9_import").apply { mkdirs() }
        // Never use untrusted ContentProvider DISPLAY_NAME in filesystem paths.
        val tmpFile = File.createTempFile("dx9_import_", ".bin", cacheDir)
        try {
            onProgress(RuntimeProgress("dx9", "读取所选文件 $displayName…", 10))
            resolver.openInputStream(uri)?.use { input ->
                copyLimited(input, tmpFile, MAX_DX9_UPLOAD_BYTES, "256 MiB")
            } ?: error("无法打开所选文件")

            ensurePrefixDirsForDx9Import()
            val (summary, installedSlotKeys) = importUserDirectX9FileDetailed(tmpFile, displayName, onProgress)
            val spec = RuntimeCatalog.effectiveComponents().firstOrNull { it.id == DIRECTX9_COMPONENT_ID }
            val matchedOfficial = spec?.expectedSha256?.let { Sha256Verifier.verify(tmpFile, it) } == true
            val allSlotsVerifiedOfficial = matchedOfficial &&
                discoverUserDirectX9Entries().all { "${it.archLabel}/${it.normalizedFileName}" in installedSlotKeys }
            files.recordInstalled(
                id = DIRECTX9_COMPONENT_ID,
                version = if (allSlotsVerifiedOfficial) spec!!.version else "local-custom",
                verifiedOfficial = allSlotsVerifiedOfficial,
            )
            return summary
        } finally {
            tmpFile.delete()
        }
    }

    internal fun importUserDirectX9FileBlocking(
        sourceFile: File,
        displayName: String,
        onProgress: (RuntimeProgress) -> Unit = {},
    ): DirectX9ImportSummary = importUserDirectX9FileDetailed(sourceFile, displayName, onProgress).first

    fun importUserDirectX9FileDetailed(
        sourceFile: File,
        displayName: String,
        onProgress: (RuntimeProgress) -> Unit = {},
    ): Pair<DirectX9ImportSummary, Set<String>> {
        require(Files.isRegularFile(sourceFile.toPath(), LinkOption.NOFOLLOW_LINKS)) {
            "所选文件不存在或不是普通文件"
        }
        require(sourceFile.length() <= MAX_DX9_UPLOAD_BYTES) {
            "所选文件超过 256 MiB 上限，已中止导入"
        }

        val prefixRoot = getPrefixDir().apply { mkdirs() }
        val winePrefix = File(prefixRoot, ".wine")
        val syswow64Dir = File(winePrefix, "drive_c/windows/syswow64")
        val system32Dir = File(winePrefix, "drive_c/windows/system32")
        ArchiveExtractor.assertNoSymlinkAncestors(prefixRoot, syswow64Dir)
        ArchiveExtractor.assertNoSymlinkAncestors(prefixRoot, system32Dir)
        ArchiveExtractor.createDirectoriesNoFollow(prefixRoot, syswow64Dir)
        ArchiveExtractor.createDirectoriesNoFollow(prefixRoot, system32Dir)

        val safeDisplayName = ArchiveExtractor.sanitizeDisplayName(displayName)
        val lower = safeDisplayName.lowercase(Locale.ROOT)
        val stagingDir = files.createStagingDir("dx9_stage")
        val validatedByKey = linkedMapOf<Pair<DirectX9TargetArch, String>, Pair<ValidatedDirectX9Dll, File>>()
        var skippedCount = 0

        fun recordValidated(validated: ValidatedDirectX9Dll, stagedFile: File) {
            val key = validated.targetArch to validated.normalizedFileName
            val previous = validatedByKey.put(key, validated to stagedFile)
            if (previous != null) {
                skippedCount++
                val stagingPrefix = stagingDir.canonicalPath.trimEnd(File.separatorChar) + File.separator
                if (previous.second != stagedFile &&
                    runCatching { previous.second.canonicalPath.startsWith(stagingPrefix) }.getOrDefault(false)
                ) {
                    previous.second.delete()
                }
            }
        }

        fun harvestValidatedDllsFromDir(scanRoot: File, skipCabFiles: Boolean = false) {
            if (!Files.isDirectory(scanRoot.toPath(), LinkOption.NOFOLLOW_LINKS)) return
            val normRoot = scanRoot.toPath().toAbsolutePath().normalize()
            val canonRootPrefix = scanRoot.canonicalPath.trimEnd(File.separatorChar) + File.separator
            Files.walkFileTree(
                normRoot,
                object : SimpleFileVisitor<Path>() {
                    override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
                        if (attrs.isSymbolicLink) return FileVisitResult.SKIP_SUBTREE
                        val normDir = dir.toAbsolutePath().normalize()
                        if (normDir != normRoot && !normDir.startsWith(normRoot)) {
                            return FileVisitResult.SKIP_SUBTREE
                        }
                        return FileVisitResult.CONTINUE
                    }

                    override fun visitFile(filePath: Path, attrs: BasicFileAttributes): FileVisitResult {
                        if (attrs.isSymbolicLink || !attrs.isRegularFile) return FileVisitResult.CONTINUE
                        val normFile = filePath.toAbsolutePath().normalize()
                        if (!normFile.startsWith(normRoot)) return FileVisitResult.CONTINUE
                        val file = normFile.toFile()
                        val canonPath = runCatching { file.canonicalPath }.getOrNull() ?: return FileVisitResult.CONTINUE
                        if (!canonPath.startsWith(canonRootPrefix)) return FileVisitResult.CONTINUE

                        val name = file.name
                        if (skipCabFiles && name.endsWith(".cab", ignoreCase = true)) {
                            return FileVisitResult.CONTINUE
                        }
                        if (!DirectX9DllValidator.isWhitelistedDllName(name)) {
                            skippedCount++
                            return FileVisitResult.CONTINUE
                        }
                        val validated = DirectX9DllValidator.validateNativeDll(file, name)
                        if (validated != null) {
                            recordValidated(validated, file)
                        } else {
                            skippedCount++
                        }
                        return FileVisitResult.CONTINUE
                    }
                },
            )
        }

        fun findMatchingInnerCabs(outerDir: File): List<File> {
            if (!Files.isDirectory(outerDir.toPath(), LinkOption.NOFOLLOW_LINKS)) return emptyList()
            val normRoot = outerDir.toPath().toAbsolutePath().normalize()
            val canonRootPrefix = outerDir.canonicalPath.trimEnd(File.separatorChar) + File.separator
            val cabs = mutableListOf<File>()
            Files.walkFileTree(
                normRoot,
                object : SimpleFileVisitor<Path>() {
                    override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
                        if (attrs.isSymbolicLink) return FileVisitResult.SKIP_SUBTREE
                        return FileVisitResult.CONTINUE
                    }

                    override fun visitFile(filePath: Path, attrs: BasicFileAttributes): FileVisitResult {
                        if (attrs.isSymbolicLink || !attrs.isRegularFile) return FileVisitResult.CONTINUE
                        val file = filePath.toAbsolutePath().normalize().toFile()
                        val canonPath = runCatching { file.canonicalPath }.getOrNull() ?: return FileVisitResult.CONTINUE
                        if (!canonPath.startsWith(canonRootPrefix)) return FileVisitResult.CONTINUE
                        val lowerName = file.name.lowercase(Locale.ROOT)
                        if (lowerName.endsWith(".cab") &&
                            (lowerName.contains("d3dx9") ||
                                lowerName.contains("d3dcompiler") ||
                                lowerName.contains("d3dx10"))
                        ) {
                            cabs += file
                        }
                        return FileVisitResult.CONTINUE
                    }
                },
            )
            return cabs.sortedBy { it.name.lowercase(Locale.ROOT) }
        }

        try {
            when {
                lower.endsWith(".dll") -> {
                    onProgress(RuntimeProgress("dx9", "校验 $safeDisplayName PE 结构…", 35))
                    val validated = DirectX9DllValidator.validateNativeDll(sourceFile, safeDisplayName)
                    if (validated == null) {
                        val reason = when {
                            !DirectX9DllValidator.isWhitelistedDllName(safeDisplayName) ->
                                "仅允许导入 DirectX 9.0c 扩展库（d3dx9_*.dll / d3dcompiler_*.dll），已拒绝：$safeDisplayName"
                            sourceFile.length() > DirectX9DllValidator.MAX_SINGLE_DLL_BYTES ->
                                "DLL 文件超过 32 MiB 大小限制：$safeDisplayName"
                            DirectX9DllValidator.isWineBuiltinPe(sourceFile) ->
                                "拒绝导入 Wine 内置占位库，请使用微软官方原生 DLL：$safeDisplayName"
                            else ->
                                "DLL 文件校验失败（非合法 32/64 位原生 PE 文件）：$safeDisplayName"
                        }
                        throw IllegalArgumentException(reason)
                    }
                    val stagedCopy = File(stagingDir, "single_${validated.normalizedFileName}")
                    ArchiveExtractor.safeCopyFileNoFollow(sourceFile, stagingDir, stagedCopy)
                    recordValidated(validated, stagedCopy)
                }

                lower.endsWith(".zip") -> {
                    onProgress(RuntimeProgress("dx9", "安全扫描压缩包内的 DirectX 9.0c DLL…", 25))
                    var entryCount = 0
                    var totalExtractedBytes = 0L
                    ZipFile(sourceFile).use { zipFile ->
                        val buf = ByteArray(64 * 1024)
                        val entries = zipFile.entries()
                        while (entries.hasMoreElements()) {
                            val entry = entries.nextElement()
                            entryCount++
                            if (entryCount > MAX_DX9_ZIP_ENTRIES) {
                                throw SecurityException("ZIP 压缩包条目数量超过安全上限（$MAX_DX9_ZIP_ENTRIES）")
                            }
                            val baseName = validateDx9ZipEntryName(entry.name)
                            if (entry.isDirectory) continue
                            if (baseName.isBlank() || !DirectX9DllValidator.isWhitelistedDllName(baseName)) {
                                skippedCount++
                                continue
                            }
                            if (entry.size > DirectX9DllValidator.MAX_SINGLE_DLL_BYTES) {
                                throw SecurityException("ZIP 条目超过 32 MiB 单文件限制：$baseName")
                            }
                            val tmpDll = File(stagingDir, "zip_${entryCount}.dll")
                            var entryBytes = 0L
                            try {
                                zipFile.getInputStream(entry).use { zin ->
                                    FileOutputStream(tmpDll).use { out ->
                                        while (true) {
                                            val n = zin.read(buf)
                                            if (n <= 0) break
                                            entryBytes += n
                                            totalExtractedBytes += n
                                            if (entryBytes > DirectX9DllValidator.MAX_SINGLE_DLL_BYTES) {
                                                throw SecurityException("ZIP 条目超过 32 MiB 单文件限制：$baseName")
                                            }
                                            if (totalExtractedBytes > MAX_DX9_TOTAL_EXTRACTED_BYTES) {
                                                throw SecurityException("ZIP 解压总大小超过 384 MiB 安全上限")
                                            }
                                            out.write(buf, 0, n)
                                        }
                                    }
                                }
                            } catch (t: Throwable) {
                                tmpDll.delete()
                                throw t
                            }
                            val validated = DirectX9DllValidator.validateNativeDll(tmpDll, baseName)
                            if (validated != null) {
                                recordValidated(validated, tmpDll)
                            } else {
                                tmpDll.delete()
                                skippedCount++
                            }
                        }
                    }
                    require(validatedByKey.isNotEmpty()) { DX9_MISSING_VALID_DLL_MESSAGE }
                }

                lower.endsWith(".cab") -> {
                    onProgress(RuntimeProgress("dx9", "正在校验并被动解包 CAB 中的 DirectX 9.0c 运行库…", 30))
                    val cabOutDir = File(stagingDir, "cab_out").apply { mkdirs() }
                    val cabextractBin = File(files.getImageFsRoot(), "usr/bin/cabextract")
                    require(cabextractBin.isFile) { "缺少 cabextract 工具，请先完成基础运行底座安装" }
                    val listed = listCabEntriesChecked(cabextractBin, sourceFile, safeDisplayName)
                    val matchingDlls = listed.filter { entry ->
                        val base = entry.path.replace('\\', '/').substringAfterLast('/').lowercase(Locale.ROOT)
                        base.contains("d3d") && base.endsWith(".dll")
                    }
                    require(matchingDlls.any { DirectX9DllValidator.isWhitelistedDllName(it.path.replace('\\', '/').substringAfterLast('/')) }) {
                        DX9_MISSING_VALID_DLL_MESSAGE
                    }
                    val plannedBytes = matchingDlls.sumOf { it.sizeBytes }
                    if (plannedBytes > MAX_DX9_TOTAL_EXTRACTED_BYTES) {
                        throw SecurityException("CAB 解压体积超过 384 MiB 安全上限")
                    }
                    runCabextractChecked(
                        cabextractBin = cabextractBin,
                        archiveFile = sourceFile,
                        outDir = cabOutDir,
                        filterPattern = "*d3d*.dll",
                        timeoutMs = CABEXTRACT_SINGLE_TIMEOUT_MS,
                        label = safeDisplayName,
                    )
                    enforceStagingDiskBudget(cabOutDir, MAX_DX9_TOTAL_EXTRACTED_BYTES)
                    harvestValidatedDllsFromDir(cabOutDir)
                    require(validatedByKey.isNotEmpty()) { DX9_MISSING_VALID_DLL_MESSAGE }
                }

                lower.endsWith(".exe") -> {
                    onProgress(RuntimeProgress("dx9", "正在被动解包微软 DirectX 9.0c 安装包…", 20))
                    val outerDir = File(stagingDir, "exe_outer").apply { mkdirs() }
                    val cabBaseDir = File(stagingDir, "exe_cabs").apply { mkdirs() }
                    val cabextractBin = File(files.getImageFsRoot(), "usr/bin/cabextract")
                    require(cabextractBin.isFile) { "缺少 cabextract 工具，请先完成基础运行底座安装" }

                    // Strictly passive non-executing CAB extraction: never execute untrusted .exe under Wine.
                    val outerListed = listCabEntriesChecked(cabextractBin, sourceFile, safeDisplayName)
                    val matchedByFilter = outerListed.filter { entry ->
                        entry.path.replace('\\', '/').substringAfterLast('/').lowercase(Locale.ROOT).contains("d3d")
                    }
                    val matchingOuter = matchedByFilter.filter { entry ->
                        val base = entry.path.replace('\\', '/').substringAfterLast('/').lowercase(Locale.ROOT)
                        (base.endsWith(".cab") &&
                            (base.contains("d3dx9") || base.contains("d3dcompiler") || base.contains("d3dx10"))) ||
                            DirectX9DllValidator.isWhitelistedDllName(base)
                    }
                    require(matchingOuter.isNotEmpty()) { DX9_MISSING_VALID_DLL_MESSAGE }
                    val cumulativeBudgetBytes = matchedByFilter.sumOf { it.sizeBytes }
                    if (cumulativeBudgetBytes > MAX_DX9_TOTAL_EXTRACTED_BYTES) {
                        throw SecurityException("安装包内 DirectX 9.0c 组件体积超过 384 MiB 安全上限")
                    }

                    runCabextractChecked(
                        cabextractBin = cabextractBin,
                        archiveFile = sourceFile,
                        outDir = outerDir,
                        filterPattern = "*d3d*",
                        timeoutMs = CABEXTRACT_OUTER_EXE_TIMEOUT_MS,
                        label = safeDisplayName,
                    )
                    enforceStagingDiskBudget(outerDir, MAX_DX9_TOTAL_EXTRACTED_BYTES)
                    harvestValidatedDllsFromDir(outerDir, skipCabFiles = true)
                    val innerCabs = findMatchingInnerCabs(outerDir)
                    if (innerCabs.isNotEmpty()) {
                        extractInnerCabsWithCabextract(
                            cabextractBin = cabextractBin,
                            innerCabs = innerCabs,
                            cabBaseDir = cabBaseDir,
                            initialUsedBytes = cumulativeBudgetBytes,
                            onSubDirExtracted = { subDir -> harvestValidatedDllsFromDir(subDir) },
                            onProgress = onProgress,
                        )
                    }
                    enforceStagingDiskBudget(stagingDir, MAX_DX9_TOTAL_EXTRACTED_BYTES)
                    require(validatedByKey.isNotEmpty()) { DX9_MISSING_VALID_DLL_MESSAGE }
                }

                else -> throw IllegalArgumentException("不支持的 DirectX 9.0c 文件格式：$safeDisplayName（支持 .exe / .cab / .zip / .dll）")
            }

            onProgress(RuntimeProgress("dx9", "正在将原生 DirectX 9.0c DLL 原子写入系统目录…", 85))
            val existingState = readUserDirectX9State()
            val installedSyswow64 = linkedSetOf<String>()
            val installedSystem32 = linkedSetOf<String>()

            // Phase 1: register and copy all validated DLLs to sibling temporary files before touching live DLLs.
            val batchToken = UUID.randomUUID().toString().take(8)
            val createdTemps = mutableListOf<File>()
            val stagedMoves = mutableListOf<Triple<DirectX9TargetArch, String, Pair<File, File>>>()
            try {
                validatedByKey.entries.forEachIndexed { idx, (key, value) ->
                    val (targetArch, normalizedFileName) = key
                    val (_, stagedFile) = value
                    val destDir = if (targetArch == DirectX9TargetArch.X86_32) syswow64Dir else system32Dir
                    val destFile = File(destDir, normalizedFileName)
                    val tmpDestFile = File(destDir, ".shiori_dx9_${batchToken}_$idx.tmp")
                    ArchiveExtractor.assertNoSymlinkAncestors(prefixRoot, destFile)
                    ArchiveExtractor.assertNoSymlinkAncestors(prefixRoot, tmpDestFile)
                    createdTemps += tmpDestFile
                    ArchiveExtractor.safeCopyFileNoFollow(stagedFile, prefixRoot, tmpDestFile)
                    check(tmpDestFile.setReadOnly()) { "无法保护原生 DX9 组件：$normalizedFileName" }
                    stagedMoves += Triple(targetArch, normalizedFileName, tmpDestFile to destFile)
                }

                // Phase 2: atomically replace target file or symlink in place without pre-deleting existing slot.
                for ((targetArch, normalizedFileName, pair) in stagedMoves) {
                    val (tmpDestFile, destFile) = pair
                    ArchiveExtractor.assertNoSymlinkAncestors(prefixRoot, destFile)
                    try {
                        Files.move(
                            tmpDestFile.toPath(),
                            destFile.toPath(),
                            StandardCopyOption.REPLACE_EXISTING,
                            StandardCopyOption.ATOMIC_MOVE,
                        )
                    } catch (_: AtomicMoveNotSupportedException) {
                        Files.move(
                            tmpDestFile.toPath(),
                            destFile.toPath(),
                            StandardCopyOption.REPLACE_EXISTING,
                        )
                    } catch (_: UnsupportedOperationException) {
                        Files.move(
                            tmpDestFile.toPath(),
                            destFile.toPath(),
                            StandardCopyOption.REPLACE_EXISTING,
                        )
                    }
                    if (targetArch == DirectX9TargetArch.X86_32) {
                        installedSyswow64 += normalizedFileName
                    } else {
                        installedSystem32 += normalizedFileName
                    }
                }
            } catch (t: Throwable) {
                // If any files already committed before a mid-batch failure, record them truthfully.
                if (installedSyswow64.isNotEmpty() || installedSystem32.isNotEmpty()) {
                    runCatching {
                        val partialState = UserDirectX9State(
                            syswow64Dlls = existingState.syswow64Dlls + installedSyswow64,
                            system32Dlls = existingState.system32Dlls + installedSystem32,
                            updatedAtEpochMs = System.currentTimeMillis(),
                        )
                        ArchiveExtractor.safeWriteTextNoFollow(
                            rootDir = prefixRoot,
                            target = userDirectX9StateFile(),
                            content = json.encodeToString(partialState),
                        )
                        PrefixGeneration.changed()
                    }
                }
                throw t
            } finally {
                for (tmpFile in createdTemps) {
                    val tmpPath = tmpFile.toPath()
                    if (Files.isRegularFile(tmpPath, LinkOption.NOFOLLOW_LINKS)) {
                        runCatching { Files.deleteIfExists(tmpPath) }
                    }
                }
            }

            val updatedState = UserDirectX9State(
                syswow64Dlls = existingState.syswow64Dlls + installedSyswow64,
                system32Dlls = existingState.system32Dlls + installedSystem32,
                updatedAtEpochMs = System.currentTimeMillis(),
            )
            ArchiveExtractor.safeWriteTextNoFollow(
                rootDir = prefixRoot,
                target = userDirectX9StateFile(),
                content = json.encodeToString(updatedState),
            )
            PrefixGeneration.changed()
            LauncherLogger.info(
                files.getLogsDir(),
                "DirectX9",
                "Imported ${validatedByKey.size} native DirectX 9.0c DLL file(s) from $safeDisplayName " +
                    "(syswow64=${installedSyswow64.size}, system32=${installedSystem32.size}, skipped=$skippedCount)",
            )
            onProgress(RuntimeProgress("dx9", "DirectX 9.0c 兼容库导入完成", 100))
            val summary = DirectX9ImportSummary(
                importedDllNames = validatedByKey.values.map { it.first.normalizedFileName }.distinct().sorted(),
                installedFileCount = validatedByKey.size,
                skippedCount = skippedCount,
            )
            val installedSlotKeys = buildSet {
                installedSyswow64.forEach { add("syswow64/$it") }
                installedSystem32.forEach { add("system32/$it") }
            }
            return summary to installedSlotKeys
        } finally {
            ArchiveExtractor.deleteRecursivelyNoFollow(stagingDir)
        }
    }

    internal fun clearUserDirectX9DllsBlocking(
        onProgress: (RuntimeProgress) -> Unit = {},
    ): Int {
        onProgress(RuntimeProgress("dx9", "正在清理已导入的 DirectX 9.0c 运行库…", 20))
        val prefixRoot = getPrefixDir()
        val winePrefix = File(prefixRoot, ".wine")
        val state = readUserDirectX9State()
        val discovered = discoverUserDirectX9Entries()
        unlinkManagedSlots(discovered)

        var removedCount = 0
        val clearedSyswow64 = linkedSetOf<String>()
        val clearedSystem32 = linkedSetOf<String>()
        for (entry in discovered) {
            ArchiveExtractor.assertNoSymlinkAncestors(prefixRoot, entry.file)
            if (Files.isRegularFile(entry.file.toPath(), LinkOption.NOFOLLOW_LINKS) &&
                Files.deleteIfExists(entry.file.toPath())
            ) {
                removedCount++
                if (entry.archLabel == "syswow64") {
                    clearedSyswow64 += entry.normalizedFileName
                } else {
                    clearedSystem32 += entry.normalizedFileName
                }
            }
        }

        val syswow64ToRestore = (clearedSyswow64 + state.syswow64Dlls)
            .map { it.lowercase(Locale.ROOT) }
            .filter { DirectX9DllValidator.isWhitelistedDllName(it) }
            .distinct()
            .sorted()
        val system32ToRestore = (clearedSystem32 + state.system32Dlls)
            .map { it.lowercase(Locale.ROOT) }
            .filter { DirectX9DllValidator.isWhitelistedDllName(it) }
            .distinct()
            .sorted()
        val dllNamesToRestore = (syswow64ToRestore + system32ToRestore).distinct().sorted()

        onProgress(RuntimeProgress("dx9", "正在恢复 Wine 内置 DirectX 9 链接…", 65))
        if (dllNamesToRestore.isNotEmpty()) {
            val activeArm64Ec = detectActivePrefixWineArch()
            if (activeArm64Ec != null) {
                val wineRoot = files.getWineRoot(activeArm64Ec)
                val nativeArchDir = if (activeArm64Ec) "aarch64-windows" else "x86_64-windows"
                val src64 = File(wineRoot, "lib/wine/$nativeArchDir")
                val src32 = File(wineRoot, "lib/wine/i386-windows")
                val system32Dir = File(winePrefix, "drive_c/windows/system32")
                val syswow64Dir = File(winePrefix, "drive_c/windows/syswow64")

                fun restoreSingleArchSlot(builtin: File, destination: File) {
                    ArchiveExtractor.assertNoSymlinkAncestors(prefixRoot, destination)
                    val path = destination.toPath()
                    // Never overwrite an untouched regular file in an arch slot that was not cleared.
                    if (Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) return
                    if (Files.isRegularFile(builtin.toPath(), LinkOption.NOFOLLOW_LINKS)) {
                        if (Files.isSymbolicLink(path) && Files.readSymbolicLink(path) == builtin.toPath()) return
                        ensureSymlink(destination, builtin.absolutePath)
                    } else if (Files.isSymbolicLink(path)) {
                        Files.deleteIfExists(path)
                    }
                }

                for (dll in system32ToRestore) restoreSingleArchSlot(File(src64, dll), File(system32Dir, dll))
                for (dll in syswow64ToRestore) restoreSingleArchSlot(File(src32, dll), File(syswow64Dir, dll))
            } else {
                // Active prefix architecture is indeterminate; invalidate link stamp so next launch relinks accurately.
                val linkStamp = File(winePrefix, ".shiori_dll_links")
                if (runCatching { ArchiveExtractor.assertNoSymlinkAncestors(prefixRoot, linkStamp) }.isSuccess) {
                    Files.deleteIfExists(linkStamp.toPath())
                }
            }
        }

        val stateFile = userDirectX9StateFile()
        if (Files.exists(stateFile.toPath(), LinkOption.NOFOLLOW_LINKS)) {
            ArchiveExtractor.assertNoSymlinkAncestors(prefixRoot, stateFile)
            Files.deleteIfExists(stateFile.toPath())
        }

        val managedOverrides = readManagedDirectX9Overrides(prefixRoot, winePrefix)
        val userReg = File(winePrefix, "user.reg")
        if (managedOverrides.isNotEmpty() && Files.isRegularFile(userReg.toPath(), LinkOption.NOFOLLOW_LINKS)) {
            ArchiveExtractor.assertNoSymlinkAncestors(prefixRoot, userReg)
            val deletePatches = managedOverrides.sorted().map { base ->
                WineRegistryEntry("Software\\Wine\\DllOverrides", base, "", RegValueType.DELETE)
            }
            WineRegistryPatcher.patchFile(userReg, deletePatches)
        }
        writeManagedDirectX9Overrides(prefixRoot, winePrefix, emptySet())
        files.clearInstalledRecord(DIRECTX9_COMPONENT_ID)

        PrefixGeneration.changed()
        LauncherLogger.info(
            files.getLogsDir(),
            "DirectX9",
            "Cleared $removedCount user DirectX 9.0c DLL file(s) and restored ${dllNamesToRestore.size} Wine builtin name(s)",
        )
        onProgress(RuntimeProgress("dx9", "已清理用户 DirectX 9.0c 兼容库", 100))
        return removedCount
    }

    private fun detectActivePrefixWineArch(): Boolean? {
        val prefixRoot = getPrefixDir()
        val winePrefix = File(prefixRoot, ".wine")
        val hasX64 = runCatching { validateWineBinaryInRoot(files.getWineRoot(false)) }.isSuccess ||
            File(files.getWineRoot(false), "lib/wine").isDirectory
        val hasArm64 = files.hasWine(true) || File(files.getWineRoot(true), "lib/wine").isDirectory

        val linkStamp = File(winePrefix, ".shiori_dll_links")
        if (runCatching { ArchiveExtractor.assertNoSymlinkAncestors(prefixRoot, linkStamp) }.isSuccess &&
            Files.isRegularFile(linkStamp.toPath(), LinkOption.NOFOLLOW_LINKS) &&
            linkStamp.length() <= 4096L
        ) {
            val stampText = runCatching { linkStamp.readText(Charsets.UTF_8).trim() }.getOrDefault("")
            if (stampText.endsWith("|true")) return if (hasArm64) true else null
            if (stampText.endsWith("|false")) return if (hasX64) false else null
        }

        val kernel32Link = File(winePrefix, "drive_c/windows/system32/kernel32.dll").toPath()
        if (Files.isSymbolicLink(kernel32Link)) {
            val targetStr = runCatching { Files.readSymbolicLink(kernel32Link).toString() }.getOrDefault("")
            if (targetStr.contains("proton-arm64ec")) return if (hasArm64) true else null
            if (targetStr.contains("proton-x86_64")) return if (hasX64) false else null
        }

        return when {
            hasX64 && !hasArm64 -> false
            hasArm64 && !hasX64 -> true
            else -> null
        }
    }

    fun ensurePrefixDirsForDx9Import() {
        val prefixRoot = getPrefixDir().apply { mkdirs() }
        val winePrefix = File(prefixRoot, ".wine")
        val syswow64Dir = File(winePrefix, "drive_c/windows/syswow64")
        val system32Dir = File(winePrefix, "drive_c/windows/system32")
        ArchiveExtractor.assertNoSymlinkAncestors(prefixRoot, syswow64Dir)
        ArchiveExtractor.assertNoSymlinkAncestors(prefixRoot, system32Dir)
        ArchiveExtractor.createDirectoriesNoFollow(prefixRoot, syswow64Dir)
        ArchiveExtractor.createDirectoriesNoFollow(prefixRoot, system32Dir)
    }

    private fun validateDx9ZipEntryName(rawName: String): String {
        if (rawName.isBlank() ||
            rawName.contains('\u0000') ||
            rawName.startsWith("/") ||
            rawName.startsWith("\\") ||
            (rawName.length >= 2 && rawName[0].isLetter() && rawName[1] == ':')
        ) {
            throw SecurityException("检测到非法 ZIP 路径穿越：$rawName")
        }
        val normalized = rawName.replace('\\', '/')
        val segments = normalized.split('/').filter { it.isNotEmpty() && it != "." }
        if (segments.any { it == ".." }) {
            throw SecurityException("检测到非法 ZIP 路径穿越：$rawName")
        }
        return segments.lastOrNull().orEmpty()
    }

    private fun cabextractEnv(): Map<String, String> = mapOf(
        "LD_LIBRARY_PATH" to "${File(files.getImageFsRoot(), "usr/lib").absolutePath}:/system/lib64",
    )

    private fun listCabEntriesChecked(
        cabextractBin: File,
        archiveFile: File,
        label: String,
        timeoutMs: Long = CABEXTRACT_LIST_TIMEOUT_MS,
    ): List<CabListEntry> {
        val cmd = listOf(cabextractBin.absolutePath, "-l", archiveFile.absolutePath)
        val result = runBoundedSubprocess(cmd, archiveFile.parentFile ?: files.cacheRootDir, cabextractEnv(), timeoutMs, "dx9-cablist")
        if (result.timedOut) {
            throw IllegalStateException("读取安装包清单超时，已中止导入：$label")
        }
        if (result.exitCode != 0) {
            throw IllegalArgumentException(
                "无法被动解析所选安装包（退出码 ${result.exitCode ?: -1}）：请确认是微软官方 DirectX 9.0c 安装包（directx_Jun2010_redist.exe）、.cab、.zip 或 .dll",
            )
        }
        if (result.output.length >= PROCESS_OUTPUT_CAP_CHARS) {
            throw SecurityException("安装包清单体积超过安全上限，已中止导入：$label")
        }
        val entries = mutableListOf<CabListEntry>()
        for (line in result.output.lineSequence()) {
            val match = CAB_LIST_LINE_REGEX.matchEntire(line) ?: continue
            val size = match.groupValues[1].toLongOrNull() ?: continue
            val path = match.groupValues[2].trim()
            if (path.isNotEmpty()) {
                entries += CabListEntry(sizeBytes = size, path = path)
                if (entries.size > MAX_DX9_ZIP_ENTRIES) {
                    throw SecurityException("安装包条目数量超过安全上限（$MAX_DX9_ZIP_ENTRIES）")
                }
            }
        }
        return entries
    }

    private fun runCabextractChecked(
        cabextractBin: File,
        archiveFile: File,
        outDir: File,
        filterPattern: String?,
        timeoutMs: Long,
        label: String,
    ) {
        val cmd = buildList {
            add(cabextractBin.absolutePath)
            add("-q")
            add("-L")
            add("-d")
            add(outDir.absolutePath)
            if (!filterPattern.isNullOrBlank()) {
                add("-F")
                add(filterPattern)
            }
            add(archiveFile.absolutePath)
        }
        val result = runBoundedSubprocess(cmd, outDir, cabextractEnv(), timeoutMs, "dx9-cabextract")
        if (result.timedOut) {
            throw IllegalStateException("解包 $label 超时，已中止导入")
        }
        if (result.exitCode != 0) {
            throw IllegalStateException("解包 $label 失败（退出码 ${result.exitCode ?: -1}），已中止导入")
        }
    }

    private fun enforceStagingDiskBudget(rootDir: File, maxBytes: Long) {
        if (!Files.isDirectory(rootDir.toPath(), LinkOption.NOFOLLOW_LINKS)) return
        var totalBytes = 0L
        var fileCount = 0
        Files.walkFileTree(
            rootDir.toPath().toAbsolutePath().normalize(),
            object : SimpleFileVisitor<Path>() {
                override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
                    return if (attrs.isSymbolicLink) FileVisitResult.SKIP_SUBTREE else FileVisitResult.CONTINUE
                }

                override fun visitFile(filePath: Path, attrs: BasicFileAttributes): FileVisitResult {
                    if (attrs.isSymbolicLink || !attrs.isRegularFile) return FileVisitResult.CONTINUE
                    fileCount++
                    if (fileCount > MAX_DX9_ZIP_ENTRIES) {
                        throw SecurityException("解包产出文件数量超过安全上限（$MAX_DX9_ZIP_ENTRIES）")
                    }
                    totalBytes += attrs.size()
                    if (totalBytes > maxBytes) {
                        throw SecurityException("解包产出总大小超过 ${maxBytes / (1024 * 1024)} MiB 安全上限")
                    }
                    return FileVisitResult.CONTINUE
                }
            },
        )
    }

    private fun extractInnerCabsWithCabextract(
        cabextractBin: File,
        innerCabs: List<File>,
        cabBaseDir: File,
        initialUsedBytes: Long,
        onSubDirExtracted: (File) -> Unit,
        onProgress: (RuntimeProgress) -> Unit,
    ) {
        val totalDeadlineNs = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(CABEXTRACT_INNER_TOTAL_BUDGET_MS)
        var plannedTotalBytes = initialUsedBytes
        innerCabs.forEachIndexed { idx, cabFile ->
            val remainingBeforeListMs = TimeUnit.NANOSECONDS.toMillis(totalDeadlineNs - System.nanoTime())
            if (remainingBeforeListMs <= 0L) {
                throw IllegalStateException("解包内层 DirectX 9.0c CAB 总耗时超时，已中止导入")
            }
            val pct = 30 + ((idx * 50) / innerCabs.size.coerceAtLeast(1))
            onProgress(RuntimeProgress("dx9", "解包 ${cabFile.name} (${idx + 1}/${innerCabs.size})…", pct))
            val innerListed = listCabEntriesChecked(
                cabextractBin = cabextractBin,
                archiveFile = cabFile,
                label = cabFile.name,
                timeoutMs = minOf(CABEXTRACT_LIST_TIMEOUT_MS, remainingBeforeListMs),
            )
            val cabLower = cabFile.name.lowercase(Locale.ROOT)
            val useCompilerOnlyFilter = cabLower.contains("d3dx10") || cabLower.contains("d3dcompiler")
            val innerFilterPattern = if (useCompilerOnlyFilter) "*d3dcompiler*.dll" else "*d3d*.dll"
            val matchingInner = innerListed.filter { entry ->
                val base = entry.path.replace('\\', '/').substringAfterLast('/').lowercase(Locale.ROOT)
                if (useCompilerOnlyFilter) {
                    base.contains("d3dcompiler") && base.endsWith(".dll")
                } else {
                    base.contains("d3d") && base.endsWith(".dll")
                }
            }
            if (matchingInner.none { DirectX9DllValidator.isWhitelistedDllName(it.path.replace('\\', '/').substringAfterLast('/')) }) {
                runCatching { Files.deleteIfExists(cabFile.toPath()) }
                return@forEachIndexed
            }
            plannedTotalBytes += matchingInner.sumOf { it.sizeBytes }
            if (plannedTotalBytes > MAX_DX9_TOTAL_EXTRACTED_BYTES) {
                throw SecurityException("内层 CAB 解压总大小超过 384 MiB 安全上限")
            }
            val remainingBeforeExtractMs = TimeUnit.NANOSECONDS.toMillis(totalDeadlineNs - System.nanoTime())
            if (remainingBeforeExtractMs <= 0L) {
                throw IllegalStateException("解包内层 DirectX 9.0c CAB 总耗时超时，已中止导入")
            }
            val subDir = File(cabBaseDir, "cab_$idx").apply { mkdirs() }
            runCabextractChecked(
                cabextractBin = cabextractBin,
                archiveFile = cabFile,
                outDir = subDir,
                filterPattern = innerFilterPattern,
                timeoutMs = minOf(CABEXTRACT_INNER_CAB_TIMEOUT_MS, remainingBeforeExtractMs),
                label = cabFile.name,
            )
            onSubDirExtracted(subDir)
            runCatching { Files.deleteIfExists(cabFile.toPath()) }
        }
        if (System.nanoTime() > totalDeadlineNs) {
            throw IllegalStateException("解包内层 DirectX 9.0c CAB 总耗时超时，已中止导入")
        }
    }

    private fun runBoundedSubprocess(
        command: List<String>,
        workingDir: File,
        env: Map<String, String>,
        timeoutMs: Long,
        threadTag: String,
    ): SubprocessResult {
        if (timeoutMs <= 0L) return SubprocessResult(exitCode = null, timedOut = true, output = "")
        val process = ProcessBuilder(command)
            .directory(workingDir)
            .redirectErrorStream(true)
            .apply { environment().putAll(env) }
            .start()
        val output = StringBuilder(256)
        val drain = thread(isDaemon = true, name = threadTag) {
            runCatching {
                process.inputStream.reader(Charsets.UTF_8).use { reader ->
                    val buf = CharArray(2048)
                    while (true) {
                        val count = reader.read(buf)
                        if (count < 0) break
                        synchronized(output) {
                            val keep = minOf(count, PROCESS_OUTPUT_CAP_CHARS - output.length)
                            if (keep > 0) output.append(buf, 0, keep)
                        }
                    }
                }
            }
        }
        var timedOut = false
        var exitCode: Int? = null
        try {
            if (process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)) {
                exitCode = process.exitValue()
            } else {
                timedOut = true
            }
        } finally {
            if (process.isAlive) {
                process.destroyForcibly()
                process.waitFor(200, TimeUnit.MILLISECONDS)
            }
            drain.join(500)
        }
        val captured = synchronized(output) { output.toString() }
        return SubprocessResult(exitCode = exitCode, timedOut = timedOut, output = captured)
    }

    /** The launch plan sees the same inputs on the first and subsequent starts. */
    fun nativeSlots(): List<DetectedNativeDx9Dll> = discoverUserDirectX9Entries().map {
        DetectedNativeDx9Dll(it.normalizedFileName.removeSuffix(".dll"), it.file)
    }

    fun linkSlots(prefixRoot: File, entries: List<DetectedNativeDx9Dll>) {
        for (entry in entries) {
            val dll = entry.file
            val dest = File(prefixRoot, ".wine/drive_c/windows/${dll.parentFile!!.name}/${dll.name}")
            ArchiveExtractor.assertNoSymlinkAncestors(files.filesRootDir, dest)
            // An independent, user-provided override in this work always wins.
            if (!dest.isRegular()) ensureSymlink(dest, dll.absolutePath)
        }
    }

    private fun unlinkManagedSlots(entries: List<InstalledUserDx9Entry>) {
        if (!files.games.isRealDirectory()) return
        for (game in files.games.listFiles().orEmpty().filter(File::isRealDirectory)) {
            for (arm in listOf(true, false)) {
                val root = File(game, archName(arm))
                if (!root.isRealDirectory()) continue
                val prefix = File(root, ".wine")
                val keys = mutableSetOf<String>()
                for (entry in entries) {
                    val slot = File(prefix, "drive_c/windows/${entry.archLabel}/${entry.normalizedFileName}")
                    ArchiveExtractor.assertNoSymlinkAncestors(root, slot)
                    if (!Files.isSymbolicLink(slot.toPath()) || Files.readSymbolicLink(slot.toPath()) != entry.file.toPath()) continue
                    val arch = if (entry.archLabel == "syswow64") "i386-windows"
                        else if (arm) "aarch64-windows" else "x86_64-windows"
                    val builtin = File(files.getWineRoot(arm), "lib/wine/$arch/${entry.normalizedFileName}")
                    Files.deleteIfExists(slot.toPath())
                    if (builtin.isRegular()) ensureSymlink(slot, builtin.absolutePath)
                    keys += entry.normalizedFileName.removeSuffix(".dll")
                }
                if (keys.isEmpty()) continue
                val previous = readManagedDirectX9Overrides(root, prefix)
                val userReg = File(prefix, "user.reg")
                if (userReg.isRegular()) WineRegistryPatcher.patchFile(userReg, previous.intersect(keys).map {
                    WineRegistryEntry("Software\\Wine\\DllOverrides", it, "", RegValueType.DELETE)
                })
                writeManagedDirectX9Overrides(root, prefix, previous - keys)
            }
        }
    }
}
