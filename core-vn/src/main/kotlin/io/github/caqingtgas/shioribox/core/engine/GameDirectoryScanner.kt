package io.github.caqingtgas.shioribox.core.engine

import io.github.caqingtgas.shioribox.core.dll.HookDllScanner
import io.github.caqingtgas.shioribox.core.locale.CjkLocaleDetector
import io.github.caqingtgas.shioribox.core.model.EngineMatch
import io.github.caqingtgas.shioribox.core.model.GameInspectionReport
import io.github.caqingtgas.shioribox.core.model.GameLocale
import io.github.caqingtgas.shioribox.core.model.PeArchitecture
import io.github.caqingtgas.shioribox.core.model.PeInspectionResult
import io.github.caqingtgas.shioribox.core.model.RendererBackend
import io.github.caqingtgas.shioribox.core.model.WebGameKind
import io.github.caqingtgas.shioribox.core.model.WebGameProbeResult
import io.github.caqingtgas.shioribox.core.model.WineRuntimeMode
import io.github.caqingtgas.shioribox.core.pe.PeInspector
import io.github.caqingtgas.shioribox.core.web.WebGameDetector
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.util.Locale

object GameDirectoryScanner {
    fun discoverExecutables(gameDir: File): List<File> {
        val gameName = gameDir.name.key()
        val root = children(gameDir)
        val dirs = root.filter(::isDirectory)
        val launchDirs = mutableListOf(gameDir)
        val candidates = root.toMutableList()
        for (dir in dirs) {
            val entries = children(dir)
            if (isLaunchDir(dir)) {
                launchDirs += dir
                candidates.addAll(entries)
            }
            for (nested in entries.filter { isLaunchDir(it) && isDirectory(it) }) {
                launchDirs += nested
                candidates.addAll(children(nested))
            }
            // Preserve the explicit Unreal <game>/Binaries/Win64 exception to the two-level limit.
            for (binaries in entries.filter { it.name.equals("binaries", true) && isDirectory(it) }) {
                candidates.addAll(children(binaries)
                    .filter { isDirectory(it) && it.name.key() in BINARY_DIRS }.flatMap(::children))
            }
        }
        val executableFiles = candidates.filter { it.extension.equals("exe", true) && isFile(it) }
        if (executableFiles.all(::isAuxiliaryTool)) {
            for (dir in launchDirs) {
                val probe = WebGameDetector.probe(dir)
                if (!probe.canRunInNativeWebView) continue
                val entry = probe.asarRelativePath ?: probe.entryRelativePath ?: continue
                return listOf(File(dir, entry)) + executableFiles
            }
        }
        return executableFiles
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

    /** Also works on a relative name from the library when the game directory is offline. */
    fun isAuxiliaryTool(file: File): Boolean {
        if (!file.extension.equals("exe", true)) return false
        val stem = file.nameWithoutExtension.key()
        return isRegistryHelperName(stem) || isAuxiliaryName(stem)
    }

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
        if (!exe.extension.equals("exe", true) || !isFile(exe) || isAuxiliaryTool(exe) || exeStem in MENU_HELPERS) return false
        val workingDir = exe.parentFile ?: gameDir
        if (!isDirectory(workingDir)) return false

        val launcherPe = pe ?: PeInspector.inspect(exe)
        if (!launcherPe.isValidPe || launcherPe.architecture != PeArchitecture.X86_32) return false
        val imports = (launcherPe.importedDlls + launcherPe.delayImportedDlls).map { it.key() }
        val hasGraphicsImport = launcherPe.usesDirect3d9 ||
            launcherPe.usesDirect3d11 ||
            launcherPe.usesDirectDraw ||
            launcherPe.requiresD3dx9 ||
            "opengl32.dll" in imports
        if (hasGraphicsImport) return false

        val importsPsapi = "psapi.dll" in imports
        val size = exe.length()
        val isSmallLauncher = size in 1L until CROSS_PROCESS_LAUNCHER_MAX_BYTES
        val namedLauncher = LAUNCHER_HINTS.any { exeStem.contains(it) }
        val signals = listOf(importsPsapi, isSmallLauncher, namedLauncher).count { it }
        val baseStem = exeStem.replace(LOCALIZED_SUFFIX, "").takeIf { it.isNotEmpty() && it != exeStem }
        if (signals == 0 || (signals == 1 && baseStem == null)) return false

        val selfCanon = runCatching { exe.canonicalPath }.getOrDefault(exe.absolutePath)
        var hasCompanionDll = false
        val siblingExes = mutableListOf<File>()
        val entries = children(workingDir)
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
                    if (isAuxiliaryTool(child) || childStem in MENU_HELPERS) continue
                    siblingExes.add(child)
                }
            }
        }
        if (!hasCompanionDll || siblingExes.isEmpty()) return false
        return siblingExes.any { sib ->
            // A suffix counts only against the same larger PE32 sibling that passes validation below.
            val hasLocalizedSiblingBase = baseStem != null && sib.nameWithoutExtension.key() == baseStem && sib.length() > size
            if (signals < 2 && !hasLocalizedSiblingBase) return@any false
            val sibling = PeInspector.inspect(sib)
            sibling.isValidPe && sibling.architecture == PeArchitecture.X86_32
        }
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
        if (isWebEntry(exe)) return "网页入口"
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

    @JvmOverloads
    fun inspectGame(
        gameDir: File,
        executableFile: File,
        gpuRenderer: String? = null,
        arm64EcReady: Boolean = true,
    ): GameInspectionReport {
        val game = gameDir.canonicalFile
        val exe = resolveExecutable(gameDir, executableFile).canonicalFile
        require(exe.toPath() != game.toPath() && exe.toPath().startsWith(game.toPath())) { "executable must be inside the game directory" }
        val webEntry = isWebEntry(exe)
        val pe = if (webEntry) PeInspectionResult(isValidPe = false) else PeInspector.inspect(exe)
        val exeLocaleHint = CjkLocaleDetector.detectFromExecutableName(exe.name)
        val exeDir = exe.parentFile
        val rootEngine = EngineFingerprinter.identify(game, pe)
        val detected = if (exeDir != game) {
            val nested = EngineFingerprinter.identify(exeDir, pe)
            if (nested.confidence > rootEngine.confidence) nested else rootEngine
        } else rootEngine
        val webProbe = probeForEntry(game, exe, rootEngine, detected)
        val engine = if (detected.engineId == "generic-win32" && webProbe.canRunInNativeWebView) {
            webProbe.asEngine() ?: detected
        } else detected
        val isChromium = EngineFingerprinter.isChromiumBasedEngine(engine.engineId, game, pe) ||
            (exeDir != game && EngineFingerprinter.isChromiumBasedEngine(engine.engineId, exeDir, pe))
        val preset = AdrenoPresetRouter.recommendPreset(
            engine, pe, gpuRenderer, localeOverride = exeLocaleHint, webProbe = webProbe,
            arm64EcReady = arm64EcReady,
        )
        val recommendedPreset = when {
            isChromium -> preset.copy(renderer = RendererBackend.WINED3D, wineRuntime = WineRuntimeMode.WOW64_BOX64)
            isRegistryHelper(exe) -> preset.copy(renderer = RendererBackend.WINED3D)
            !webEntry && isCrossProcessLauncher(exe, game, pe) -> {
                val note = "检测到 32 位跨进程启动器，优先使用 Proton ARM64EC + FEXCore（未安装时自动回退 Box64）。"
                preset.copy(
                    wineRuntime = WineRuntimeMode.ARM64EC_FEX,
                    notesZh = if (note in preset.notesZh) preset.notesZh else preset.notesZh + note,
                )
            }
            else -> preset
        }
        return GameInspectionReport(
            gameDirPath = gameDir.absolutePath,
            executableName = if (webEntry) exe.relativeTo(game).invariantSeparatorsPath else exe.name,
            pe = pe,
            webProbe = webProbe,
            engine = engine,
            hookDlls = if (webEntry) emptyList() else HookDllScanner.scanDirectory(exeDir, pe.architecture),
            recommendedPreset = if (isAuxiliaryTool(exe)) recommendedPreset.copy(virtualDesktop = false) else recommendedPreset,
            detectedCoverRelativePath = (findCover(game) ?: (if (exeDir != game) findCover(exeDir) else null))
                ?.relativeTo(game)?.invariantSeparatorsPath,
            detectedSaveSubdirs = listOf(game, exeDir).distinct().flatMap(::saveDirs)
                .map { it.relativeTo(game).invariantSeparatorsPath }.distinct().sorted()
        )
    }

    private fun resolveExecutable(gameDir: File, executableFile: File): File =
        if (executableFile.isAbsolute || executableFile.toPath().startsWith(gameDir.toPath())) executableFile
        else File(gameDir, executableFile.path)

    private fun isWebEntry(file: File) = file.name.equals("index.html", true) || file.name.equals("app.asar", true)

    private fun probeForEntry(game: File, exe: File, rootEngine: EngineMatch, engine: EngineMatch): WebGameProbeResult {
        if (isAuxiliaryTool(exe)) return WebGameProbeResult()
        val root = WebGameDetector.probe(game, rootEngine)
        if (exe.parentFile == game || root.canRunInNativeWebView || root.requiresWindowsFallback) return root
        // Keep www/ and resources/app/ inside their enclosing dependency scan.
        var dir = exe.parentFile
        if (isWebEntry(exe)) {
            if (dir.name.equals("www", true)) dir = dir.parentFile
            if (dir != game && dir.name.equals("app", true)) dir = dir.parentFile
            if (dir != game && dir.name.equals("resources", true)) dir = dir.parentFile
        }
        if (dir == game) return root
        return WebGameDetector.probe(dir, engine).relativeToGame(dir.relativeTo(game).invariantSeparatorsPath)
    }

    private fun WebGameProbeResult.asEngine(): EngineMatch? {
        val (id, title) = when (kind) {
            WebGameKind.HTML5 -> "html5" to "HTML5"
            WebGameKind.TYRANO -> "tyrano" to "TyranoScript"
            WebGameKind.RPG_MAKER_MV -> "rpg-maker-mv" to "RPG Maker MV"
            WebGameKind.RPG_MAKER_MZ -> "rpg-maker-mz" to "RPG Maker MZ"
            WebGameKind.ELECTRON_ASAR -> "electron-asar" to "Electron"
            WebGameKind.NONE -> return null
        }
        return EngineMatch(id, title, 100, listOfNotNull(asarRelativePath, entryRelativePath))
    }

    private fun WebGameProbeResult.relativeToGame(prefix: String): WebGameProbeResult {
        if (prefix.isEmpty()) return this
        if (asarRelativePath != null) return copy(asarRelativePath = "$prefix/$asarRelativePath")
        return copy(
            entryRelativePath = entryRelativePath?.let { "$prefix/$it" },
            webRootRelativePath = webRootRelativePath?.let { if (it.isEmpty()) prefix else "$prefix/$it" },
        )
    }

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
    private fun isLaunchDir(dir: File) = dir.nameKey() in LAUNCH_DIRS || GENERIC_SUBDIR_REGEX.matches(dir.name)
    private fun children(dir: File) = dir.listFiles().orEmpty().sortedWith(compareBy({ it.nameKey() }, { it.name }))
    private val AUXILIARY = listOf(
        "unins", "uninstall", "redist", "crashhandler", "crashreport",
        "crashpad", "dxsetup", "updater", "config", "benchmark", "install", "dotnet", "register",
        "僄儞僕儞愝掕", "エンジン設定", "環境設定", "娐嫬愝掕", "环境设置", "游戏设置", "引擎设置",
        "アンインストール", "卸载", "配置工具",
    )
    private val REGISTRY_TOOLS = listOf("注册表", "註冊表", "regfix", "regrestore", "reg_fix", "reg_restore", "レジストリ")
    private val MENU_HELPERS = setOf("menu", "gamemenu", "launcher_menu")
    private val LAUNCHER_HINTS = listOf("loader", "launcher", "patch", "inject", "启动器", "補丁", "补丁")
    private val LOCALIZED_SUFFIX = Regex("""[_-](?:cn|chs|cht|chn|zh(?:[_-]?(?:cn|tw))?|sc|tc|jp|ja|en)$""")
    private val BINARY_DIRS = setOf("bin", "binaries", "win32", "win64", "x64", "x86")
    private val LAUNCH_DIRS = BINARY_DIRS + setOf(
        "chs", "cht", "cn", "jp", "en", "patch", "game", "main", "release", "原版", "本篇", "本体",
        "汉化版", "漢化版", "中文版", "日文版", "游戏本体", "主程序", "硬盘版", "免安装版",
    )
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
