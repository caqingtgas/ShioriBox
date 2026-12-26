package io.github.caqingtgas.shioribox.core.engine

import io.github.caqingtgas.shioribox.core.dll.HookDllScanner
import io.github.caqingtgas.shioribox.core.locale.CjkLocaleDetector
import io.github.caqingtgas.shioribox.core.model.GameInspectionReport
import io.github.caqingtgas.shioribox.core.model.GameLocale
import io.github.caqingtgas.shioribox.core.model.PeArchitecture
import io.github.caqingtgas.shioribox.core.model.PeInspectionResult
import io.github.caqingtgas.shioribox.core.model.RendererBackend
import io.github.caqingtgas.shioribox.core.model.WineRuntimeMode
import io.github.caqingtgas.shioribox.core.pe.PeInspector
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.util.Locale

object GameDirectoryScanner {
    fun discoverExecutables(gameDir: File): List<File> {
        val gameName = gameDir.name.key()
        val root = children(gameDir)
        val dirs = root.filter(::isDirectory)
        val firstLevels = listOf("bin", "binaries", "win32", "win64", "x64", "x86")
        val candidates = root.toMutableList()
        for (dir in dirs) {
            if (dir.name.key() in firstLevels) {
                val entries = children(dir)
                candidates.addAll(entries)
                candidates.addAll(entries.filter { isDirectory(it) && it.name.key() in firstLevels }.flatMap(::children))
            } else {
                // Packaged Unreal games often nest <game>/Binaries/Win64 alongside a stub.
                val binaries = children(dir).firstOrNull { it.name.equals("binaries", true) && isDirectory(it) }
                if (binaries != null) candidates.addAll(children(binaries)
                    .filter { isDirectory(it) && it.name.key() in firstLevels }.flatMap(::children))
            }
        }
        return candidates.filter { it.extension.equals("exe", true) && isFile(it) }
            .sortedWith(compareByDescending<File> { scoreExecutable(it, gameDir, gameName) }
                .thenBy { it.relativeTo(gameDir).invariantSeparatorsPath.key() }
                .thenBy { it.relativeTo(gameDir).invariantSeparatorsPath })
    }

    fun discoverPrimaryExecutables(gameDir: File): List<File> {
        val all = discoverExecutables(gameDir)
        val gameName = gameDir.name.key()
        return all.filter { scoreExecutable(it, gameDir, gameName) >= 0 }.ifEmpty { all }
    }

    fun deriveDisplayTitle(gameDir: File, fallbackExe: File? = null): String {
        val dirName = gameDir.name.trim()
        val lower = dirName.lowercase(Locale.ROOT)
        if (dirName.isNotEmpty() && (lower in GENERIC_SUBDIR_NAMES || GENERIC_SUBDIR_REGEX.matches(dirName))) {
            val parentName = gameDir.parentFile?.name?.trim().orEmpty()
            if (parentName.isNotEmpty() && parentName.lowercase(Locale.ROOT) !in GENERIC_PARENT_ROOTS) {
                return "$parentName · $dirName"
            }
        }
        return dirName.ifBlank { fallbackExe?.nameWithoutExtension.orEmpty() }
    }

    fun isRegistryHelper(file: File): Boolean =
        file.extension.equals("exe", true) && isRegistryHelperName(file.nameWithoutExtension.key())

    /**
     * Generic detector for 32-bit non-graphics cross-process launchers (such as translation or
     * compatibility DLL injectors that spawn a sibling 32-bit game executable suspended and inject
     * a companion DLL). Such launchers trigger cross-process thread-context spin bugs under Box64
     * WoW64 and should prefer Proton ARM64EC + FEXCore when installed.
     */
    fun isCrossProcessLauncher(
        executableFile: File,
        gameDir: File,
        pe: PeInspectionResult? = null,
    ): Boolean {
        val exe = resolveExecutable(gameDir, executableFile)
        val exeStem = exe.nameWithoutExtension.key()
        if (!isFile(exe) || isRegistryHelper(exe) || isAuxiliaryName(exeStem) || exeStem in MENU_HELPERS) return false
        val workingDir = exe.parentFile ?: gameDir
        if (!isDirectory(workingDir)) return false

        val launcherPe = pe ?: PeInspector.inspect(exe)
        if (!launcherPe.isValidPe || launcherPe.architecture != PeArchitecture.X86_32) return false
        val hasGraphicsImport = launcherPe.usesDirect3d9 ||
            launcherPe.usesDirect3d11 ||
            launcherPe.usesDirectDraw ||
            launcherPe.requiresD3dx9 ||
            "opengl32.dll" in launcherPe.importedDlls
        if (hasGraphicsImport) return false

        val importsPsapi = "psapi.dll" in launcherPe.importedDlls
        val isSmallLauncher = exe.length() in 1L until CROSS_PROCESS_LAUNCHER_MAX_BYTES
        if (!importsPsapi && !isSmallLauncher) return false

        val selfCanon = runCatching { exe.canonicalPath }.getOrDefault(exe.absolutePath)
        var hasCompanionDll = false
        val siblingExes = mutableListOf<File>()
        val entries = workingDir.listFiles().orEmpty()
        var scanned = 0
        for (child in entries) {
            if (scanned >= MAX_LAUNCHER_SIBLING_SCAN_ENTRIES) break
            scanned++
            if (!isFile(child)) continue
            when (child.extension.key()) {
                "dll" -> hasCompanionDll = true
                "exe" -> {
                    val childCanon = runCatching { child.canonicalPath }.getOrDefault(child.absolutePath)
                    if (childCanon == selfCanon || child.name.equals(exe.name, ignoreCase = true)) continue
                    val childStem = child.nameWithoutExtension.key()
                    if (isRegistryHelper(child) || isAuxiliaryName(childStem) || childStem in MENU_HELPERS) continue
                    siblingExes.add(child)
                }
            }
        }
        if (!hasCompanionDll || siblingExes.isEmpty()) return false
        return siblingExes.any { sib -> PeInspector.inspect(sib).architecture == PeArchitecture.X86_32 }
    }

    fun findRegistryHelperName(vararg dirs: File): String? {
        val seen = LinkedHashSet<String>()
        for (dir in dirs) {
            if (!isDirectory(dir)) continue
            val key = runCatching { dir.canonicalPath }.getOrDefault(dir.absolutePath)
            if (!seen.add(key)) continue
            val exeHelper = children(dir).firstOrNull { file ->
                isFile(file) && file.extension.equals("exe", true) && isRegistryHelperName(file.nameWithoutExtension.key())
            }
            if (exeHelper != null) return exeHelper.name
        }
        return null
    }

    fun classifyExecutableLabel(executableFile: File, gameDir: File): String {
        val exe = resolveExecutable(gameDir, executableFile)
        val stem = exe.nameWithoutExtension.key()
        if (isRegistryHelperName(stem)) return "注册表工具"
        if (isAuxiliaryName(stem)) return "配置工具"
        if (stem in MENU_HELPERS) return "启动菜单"
        when (CjkLocaleDetector.detectFromExecutableName(exe.name)) {
            GameLocale.ZH_CN -> return "汉化版"
            GameLocale.ZH_TW -> return "繁中版"
            GameLocale.JA_JP -> return "日文版"
            GameLocale.EN_US -> return "英文版"
            else -> Unit
        }
        if (isFile(exe) && PeInspector.isEnigmaVirtualBox(exe)) return "封包版"
        val primary = discoverPrimaryExecutables(gameDir)
        val top = primary.firstOrNull() ?: return "备用启动"
        if (top.absoluteFile.toPath().normalize() != exe.absoluteFile.toPath().normalize()) return "备用启动"
        val hasChineseSibling = primary.drop(1).any {
            it.parentFile == top.parentFile &&
                CjkLocaleDetector.detectFromExecutableName(it.name) in setOf(GameLocale.ZH_CN, GameLocale.ZH_TW)
        }
        return if (hasChineseSibling) "原版" else "主程序"
    }

    fun inspectGame(gameDir: File, executableFile: File, gpuRenderer: String? = null): GameInspectionReport {
        val game = gameDir.canonicalFile
        val exe = resolveExecutable(gameDir, executableFile).canonicalFile
        require(exe.toPath() != game.toPath() && exe.toPath().startsWith(game.toPath())) { "executable must be inside the game directory" }
        val pe = PeInspector.inspect(exe)
        val exeLocaleHint = CjkLocaleDetector.detectFromExecutableName(exe.name)
        val exeDir = exe.parentFile
        val rootEngine = EngineFingerprinter.identify(game, pe)
        val engine = if (exeDir != game) {
            val nested = EngineFingerprinter.identify(exeDir, pe)
            if (nested.confidence > rootEngine.confidence) nested else rootEngine
        } else rootEngine
        val isChromium = EngineFingerprinter.isChromiumBasedEngine(engine.engineId, game, pe) ||
            (exeDir != game && EngineFingerprinter.isChromiumBasedEngine(engine.engineId, exeDir, pe))
        val isCrossProcLauncher = isCrossProcessLauncher(exe, game, pe)
        val recommendedPreset = AdrenoPresetRouter.recommendPreset(engine, pe, gpuRenderer, localeOverride = exeLocaleHint).let { preset ->
            var adjusted = if (isRegistryHelper(exe) || isChromium) preset.copy(renderer = RendererBackend.WINED3D) else preset
            if (isCrossProcLauncher && adjusted.wineRuntime == WineRuntimeMode.WOW64_BOX64) {
                val note = "检测到 32 位跨进程启动器，优先使用 Proton ARM64EC + FEXCore（未安装时自动回退 Box64）。"
                adjusted = adjusted.copy(
                    wineRuntime = WineRuntimeMode.ARM64EC_FEX,
                    notesZh = if (note in adjusted.notesZh) adjusted.notesZh else adjusted.notesZh + note,
                )
            }
            adjusted
        }
        return GameInspectionReport(
            gameDirPath = gameDir.absolutePath,
            executableName = exe.name,
            pe = pe,
            engine = engine,
            hookDlls = HookDllScanner.scanDirectory(exeDir),
            recommendedPreset = recommendedPreset,
            detectedCoverRelativePath = (findCover(game) ?: (if (exeDir != game) findCover(exeDir) else null))
                ?.relativeTo(game)?.invariantSeparatorsPath,
            detectedSaveSubdirs = listOf(game, exeDir).distinct().flatMap(::saveDirs)
                .map { it.relativeTo(game).invariantSeparatorsPath }.distinct().sorted()
        )
    }

    private fun resolveExecutable(gameDir: File, executableFile: File): File =
        if (!executableFile.isAbsolute && executableFile.parent == null) File(gameDir, executableFile.path) else executableFile

    private fun scoreExecutable(file: File, root: File, gameName: String): Int {
        val name = file.nameWithoutExtension.key()
        if (isAuxiliaryName(name)) return -100
        if (isRegistryHelperName(name)) return 1
        if (name in MENU_HELPERS) return 2
        val rootBonus = if (file.parentFile == root) 6 else 0
        return rootBonus + when {
            name == gameName -> 40
            name.endsWith("-win64-shipping") || name.endsWith("-win32-shipping") -> 32
            name in GAME_EXE_NAMES -> 24
            name.endsWith("launcher") -> 4
            else -> 12
        }
    }

    private fun isAuxiliaryName(lowerStem: String): Boolean =
        AUXILIARY.any { lowerStem.contains(it) } || lowerStem.startsWith("setup")

    private fun isRegistryHelperName(lowerStem: String): Boolean =
        REGISTRY_TOOLS.any { lowerStem.contains(it) }

    private fun findCover(dir: File): File? = children(dir).filter(::isFile)
        .filter { it.nameWithoutExtension.key() in COVER_NAMES && it.extension.key() in COVER_EXTS }
        .minWithOrNull(compareBy({ COVER_NAMES.indexOf(it.nameWithoutExtension.key()) },
            { COVER_EXTS.indexOf(it.extension.key()) }, { it.name }))

    private fun saveDirs(root: File): List<File> = children(root).filter(::isDirectory).flatMap { dir ->
        when (dir.name.key()) {
            in SAVE_NAMES -> listOf(dir)
            "data" -> children(dir).filter { isDirectory(it) && it.name.key() in SAVE_NAMES }
            else -> emptyList()
        }
    }

    private fun File.nameKey() = name.key()
    private fun String.key() = lowercase(Locale.ROOT)
    private fun isFile(file: File) = Files.isRegularFile(file.toPath(), NOFOLLOW_LINKS)
    private fun isDirectory(file: File) = Files.isDirectory(file.toPath(), NOFOLLOW_LINKS)
    private fun children(dir: File) = dir.listFiles().orEmpty().sortedWith(compareBy({ it.nameKey() }, { it.name }))
    private val AUXILIARY = listOf(
        "unins", "uninstall", "redist", "crashhandler", "crashreport",
        "crashpad", "dxsetup", "updater", "config", "benchmark", "install", "dotnet", "register",
        "僄儞僕儞愝掕", "エンジン設定", "環境設定", "娐嫬愝掕", "环境设置", "游戏设置", "引擎设置",
        "アンインストール", "卸载",
    )
    private val REGISTRY_TOOLS = listOf("注册表", "註冊表", "regfix", "regrestore", "reg_fix", "reg_restore", "レジストリ")
    private val MENU_HELPERS = setOf("menu", "gamemenu", "launcher_menu")
    private val GENERIC_SUBDIR_NAMES = setOf(
        "本篇", "本体", "游戏本体", "游戏", "中文版", "汉化版", "日文版", "原版", "硬盘版", "免安装版", "主程序",
        "game", "main", "bin", "binaries", "win", "win32", "win64", "x64", "x86", "pc", "data",
        "app", "program", "files", "release", "build", "fd", "fandisc", "after", "extra", "append",
        "patch", "chs", "cht", "cn", "jp",
    )
    private val GENERIC_SUBDIR_REGEX = Regex("^(?:disc|disk|cd|part|vol)[ _-]?\\d+$", RegexOption.IGNORE_CASE)
    private val GENERIC_PARENT_ROOTS = setOf(
        "download", "downloads", "documents", "document", "android", "0", "emulated", "storage",
        "sdcard", "mnt", "games", "game", "galgame", "gal", "vn", "visualnovel", "visualnovels",
        "shioribox", "内部存储", "下载", "tmp", "temp", "var", "home", "users", "root",
    )
    private val GAME_EXE_NAMES = setOf("game", "main", "start", "bgi", "bgi2", "krkr", "krkrz",
        "siglusengine", "reallive", "advhd", "ai6win", "ai6win_cn", "ai5win", "cs2", "system40", "nscripter", "onscripter")
    private val COVER_NAMES = listOf(
        "cover", "folder", "icon", "title", "banner", "logo", "thumbnail", "thumb", "poster", "keyvisual", "boxart", "splash"
    )
    private val COVER_EXTS = listOf("png", "jpg", "jpeg", "webp", "bmp")
    private val SAVE_NAMES = setOf("save", "saves", "savedata", "save_data", "save data", "userdata", "user_data", "saved games")
    private const val CROSS_PROCESS_LAUNCHER_MAX_BYTES = 512L * 1024L
    private const val MAX_LAUNCHER_SIBLING_SCAN_ENTRIES = 512
}
