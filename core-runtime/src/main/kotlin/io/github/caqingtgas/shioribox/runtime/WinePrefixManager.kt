package io.github.caqingtgas.shioribox.runtime

import android.os.Environment
import io.github.caqingtgas.shioribox.core.locale.CjkProfileGenerator
import io.github.caqingtgas.shioribox.core.locale.FontConfigGenerator
import io.github.caqingtgas.shioribox.core.locale.WineRegistryEntry
import io.github.caqingtgas.shioribox.core.locale.WineRegistryPatcher
import io.github.caqingtgas.shioribox.core.manifest.RuntimeCatalog
import io.github.caqingtgas.shioribox.core.model.GameLocale
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.util.Locale
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString

private const val GAME_META = ".shiori_prefix_meta.json"
private val HIVE_NAMES = setOf("system.reg", "user.reg", "userdef.reg")

/** Even an incomplete prefix can hold saves. Check each component without following links. */
fun hasExistingIsolatedPrefix(filesDir: File, workKey: String, useArm64Ec: Boolean = false): Boolean {
    var wine = filesDir
    if (!wine.isRealDirectory()) return false
    for (part in listOf("prefix", "games", checkedWorkKey(workKey), archName(useArm64Ec), ".wine")) {
        wine = File(wine, part)
        if (!wine.isRealDirectory()) return false
    }
    if (HIVE_NAMES.any { File(wine, it).isRegular() } ||
        File(wine, GAME_META).isRegular() || File(wine, ".shiori_game_meta.json").isRegular()
    ) return true
    val drive = File(wine, "drive_c")
    return drive.isRealDirectory() && File(drive, "users").isRealDirectory()
}

internal fun validateWineBinaryInRoot(root: File): File {
    val wineBin = File(root, "bin/wine")
    val resolved = runCatching {
        val rootPrefix = root.canonicalPath.trimEnd(File.separatorChar) + File.separator
        wineBin.canonicalFile.takeIf { target ->
            target.path.startsWith(rootPrefix) &&
                Files.isRegularFile(target.toPath(), LinkOption.NOFOLLOW_LINKS) &&
                (Files.isRegularFile(wineBin.toPath(), LinkOption.NOFOLLOW_LINKS) ||
                    Files.isSymbolicLink(wineBin.toPath()))
        }
    }.getOrNull()
    return requireNotNull(resolved) { "Wine/Proton 包校验失败：未找到 bin/wine 可执行文件" }
}

internal fun removeWineBuiltinLinks(prefixRoot: File, directory: File, imageFsOptDir: File) {
    ArchiveExtractor.assertNoSymlinkAncestors(prefixRoot, File(directory, "kernel32.dll"))
    val opt = imageFsOptDir.toPath().toAbsolutePath().normalize()
    for (file in directory.listFiles().orEmpty()) {
        val path = file.toPath().toAbsolutePath()
        if (!Files.isSymbolicLink(path)) continue
        // Match even dangling links after a Proton update or switch.
        val target = path.parent.resolve(Files.readSymbolicLink(path)).normalize()
        if (target != opt && target.startsWith(opt)) Files.deleteIfExists(path)
    }
}

internal fun linkWineBuiltinDrivers(
    prefixRoot: File,
    srcDir: File,
    driversDir: File,
    imageFsOptDir: File,
    symlinkCreator: (File, String) -> Unit,
): Int {
    if (!srcDir.isDirectory) return 0
    ArchiveExtractor.assertNoSymlinkAncestors(prefixRoot, driversDir)
    driversDir.mkdirs()
    removeWineBuiltinLinks(prefixRoot, driversDir, imageFsOptDir)
    ArchiveExtractor.assertNoSymlinkAncestors(prefixRoot, File(driversDir, "mountmgr.sys"))
    var count = 0
    for (src in srcDir.listFiles().orEmpty()) {
        val name = src.name
        if (!name.endsWith(".sys", ignoreCase = true)) continue
        if (!Files.isRegularFile(src.toPath(), LinkOption.NOFOLLOW_LINKS)) continue
        val dst = File(driversDir, name)
        val dstPath = dst.toPath()
        val desiredTarget = src.absolutePath
        if (Files.isSymbolicLink(dstPath) && Files.readSymbolicLink(dstPath).toString() == desiredTarget) {
            count++
            continue
        }
        // prefixPack extracts regular-file copies of Wine's kernel drivers (mountmgr.sys,
        // sharedgpures.sys, nsiproxy.sys, ndis.sys, winebus.sys); switching Proton x86_64 <-> ARM64EC
        // must replace those matching builtin .sys files so winedevice.exe doesn't fail with c0000142.
        check(src.setReadOnly()) { "无法保护 Wine 驱动：$name" }
        symlinkCreator(dst, desiredTarget)
        count++
    }
    return count
}

@Serializable
internal data class TemplateMeta(
    val arch: String,
    val protonVersion: String,
    val protonRevision: String,
    val fontRevision: String,
    val lavRevision: String,
    val lavDigest: String,
    val lavRegistered: Boolean,
    val lavFailedAttemptKey: String = "",
    val fontConfigVersion: Int = 0,
)

/** All mutations are offline. Only the architecture-matched template can seed a game. */
internal class WinePrefixManager(
    private val files: RuntimeInstallState,
    private val lav: LavFilterRegistration = LavFilterRegistration(files),
) {

    private val logs get() = files.getLogsDir()

    private fun pack(arm: Boolean): File? = listOf("prefixPack.txz", "prefixPack.tzst")
        .map { File(files.getWineRoot(arm), it) }.firstOrNull(File::isRegular)

    private fun readMeta(root: File, name: String): TemplateMeta? = runCatching {
        val file = File(root, ".wine/$name")
        ArchiveExtractor.assertNoSymlinkAncestors(files.filesRootDir, file)
        if (!file.isRegular() || file.length() !in 1..64 * 1024L) return null
        files.json.decodeFromString<TemplateMeta>(file.readText())
    }.getOrNull()

    private fun writeMeta(root: File, name: String, meta: TemplateMeta) {
        ArchiveExtractor.writeTextIfChangedNoFollow(root, File(root, ".wine/$name"), files.json.encodeToString(meta))
    }

    private fun protonRevision(arm: Boolean): String {
        val wine = files.getWineRoot(arm)
        return listOf(pack(arm)?.revision(), File(wine, "bin/wine").revision(), File(wine, "bin/wineserver").revision())
            .joinToString("|")
    }

    fun readyTemplates(): List<TemplateMeta> = listOf(true, false).mapNotNull { arm ->
        val root = files.template(arm)
        val meta = readMeta(root, TEMPLATE_META) ?: return@mapNotNull null
        if (meta.arch != archName(arm) || meta.protonRevision != protonRevision(arm) ||
            !validSkeleton(File(root, ".wine")) || !files.hasWine(arm)
        ) return@mapNotNull null
        val registered = meta.lavRegistered && files.hasLav() && meta.lavRevision == files.lavRevision() &&
            files.hasLav(File(root, ".wine/drive_c/windows/syswow64/LAVFilters"))
        meta.copy(lavRegistered = registered)
    }

    fun initialized() = readyTemplates().isNotEmpty()

    // Old DX9 imports may have an existing, initialized compatibility directory without a template marker.
    fun hasCompatibilityPrefix(): Boolean = validSkeleton(File(files.compat, ".wine"), requireUserDef = false)

    private fun validSkeleton(prefix: File, requireUserDef: Boolean = true): Boolean =
        listOf("user.reg", "system.reg").all { File(prefix, it).isRegular() && File(prefix, it).length() > 0 } &&
            (!requireUserDef || File(prefix, "userdef.reg").isRegular()) &&
            listOf("system32/kernel32.dll", "syswow64/kernel32.dll", "system32/locale.nls")
                .all { File(prefix, "drive_c/windows/$it").isFile }

    private fun cleanImage() {
        val image = files.getImageFsRoot()
        ArchiveExtractor.createDirectoriesNoFollow(files.filesRootDir, image)
        for (relative in CjkProfileGenerator.FORBIDDEN_PROPRIETARY_FONT_PREFIXES) {
            val dir = File(image, relative)
            ArchiveExtractor.assertNoSymlinkAncestors(image, dir)
            ArchiveExtractor.deleteRecursivelyNoFollow(dir)
        }
        val fonts = File(image, "usr/share/fonts")
        if (fonts.isRealDirectory()) {
            fonts.walkTopDown().onEnter { it.isRealDirectory() }.forEach { file ->
                val path = file.relativeTo(image).invariantSeparatorsPath
                if (CjkProfileGenerator.isForbiddenProprietaryFont(path) ||
                    (file.name in CjkProfileGenerator.OPEN_SOURCE_FONT_FILES.values && File(files.fonts, file.name).isRegular())
                ) ArchiveExtractor.deleteRecursivelyNoFollow(file)
            }
        }
        for (relative in listOf("usr/tmp", "usr/var/cache/fontconfig")) {
            ArchiveExtractor.createDirectoriesNoFollow(image, File(image, relative))
        }
        writeDynamicVulkanWrapperIcd(image)
    }

    @Synchronized
    fun initializeTemplates(
        onProgress: (RuntimeProgress) -> Unit,
        preferArm: Boolean = true,
        patchDefaultLocale: Boolean = true,
        forceRetryLav: Boolean = false,
    ) {
        cleanImage()
        for (arm in listOf(preferArm, !preferArm)) {
            if (!files.hasWine(arm) || (if (arm) files.findFexCoreDlls() == null else !files.box64.isRegular())) continue
            ensureTemplate(arm, patchDefaultLocale, onProgress, forceRetryLav)
        }
        onProgress(RuntimeProgress("prefix", "运行环境初始化完成", 100))
    }

    private fun ensureTemplate(
        arm: Boolean,
        patchDefaultLocale: Boolean,
        onProgress: (RuntimeProgress) -> Unit,
        forceRetryLav: Boolean = false,
    ): TemplateMeta {
        val arch = archName(arm)
        val root = files.template(arm)
        val prefix = File(root, ".wine")
        val wine = files.getWineRoot(arm)
        val pack = checkNotNull(pack(arm)) { "$arch Proton 缺少 prefixPack.txz 或 prefixPack.tzst" }
        val prior = readMeta(root, TEMPLATE_META)
        val revision = protonRevision(arm)
        val id = if (arm) "proton-wine-11.0-7-arm64ec" else "proton-10.0-4-x86_64"
        val version = files.readState().installedVersions[id]
            ?: RuntimeCatalog.effectiveComponents().first { it.id == id }.version
        val changed = prior?.arch != arch || prior.protonRevision != revision || prior.protonVersion != version
        val missingHive = HIVE_NAMES.any { !validHive(File(prefix, it)) }
        val t0 = System.nanoTime()
        onProgress(RuntimeProgress("prefix", "装配 $arch Wine 系统运行库…", 82))
        ArchiveExtractor.createDirectoriesNoFollow(files.filesRootDir, prefix)
        if (changed || missingHive || !File(prefix, "drive_c/windows/system32/locale.nls").isFile) {
            extractPack(root, pack, changed)
        }
        configureLayout(root)
        ensureUpdateTimestampDisabled(root, prefix)
        val prunedFonts = WineRegistryPatcher.pruneStaleExternalFontEntries(File(prefix, "user.reg"))
        val native = File(wine, if (arm) "lib/wine/aarch64-windows" else "lib/wine/x86_64-windows")
        val system32 = File(prefix, "drive_c/windows/system32")
        val syswow64 = File(prefix, "drive_c/windows/syswow64")
        val drivers = File(system32, "drivers")
        val missingDriver = File(native, "mountmgr.sys").isFile && !File(drivers, "mountmgr.sys").isFile
        val missingRegsvr = File(wine, "lib/wine/i386-windows/regsvr32.exe").isFile && !File(syswow64, "regsvr32.exe").isFile
        if (changed || !validSkeleton(prefix) || missingDriver || missingRegsvr) {
            onProgress(RuntimeProgress("prefix", "链接 $arch Wine 核心 DLL 与驱动…", 89))
            removeWineBuiltinLinks(root, system32, files.runtimes)
            removeWineBuiltinLinks(root, syswow64, files.runtimes)
            val linked64 = linkWineBuiltinBinaries(native, system32)
            val linked32 = linkWineBuiltinBinaries(File(wine, "lib/wine/i386-windows"), syswow64)
            val linkedDrivers = linkWineBuiltinDrivers(root, native, drivers, files.runtimes, ::ensureSymlink)
            LauncherLogger.info(logs, "PrefixInit", "Linked Wine builtins ($arch 64=$linked64, 32=$linked32, drivers=$linkedDrivers)")
        }
        check(validSkeleton(prefix) && HIVE_NAMES.all { validHive(File(prefix, it)) }) { "$arch Proton 模板缺少注册表、内核或 NLS 文件" }
        if (arm) {
            val (nativeFex, wowFex) = checkNotNull(files.findFexCoreDlls()) { "缺少 FEXCore" }
            check(nativeFex.setReadOnly() && wowFex.setReadOnly()) { "无法保护 FEXCore 文件" }
            ensureSymlink(File(system32, "libarm64ecfex.dll"), nativeFex.absolutePath)
            ensureSymlink(File(system32, "libwow64fex.dll"), wowFex.absolutePath)
        }
        val digest = lav.stage(prefix)
        val attemptKey = "$version|$revision|$digest|app${files.appVersionCode()}"
        val skipRetry = !forceRetryLav && digest.isNotEmpty() && !changed && !missingHive &&
            prior?.lavRegistered == false && prior.lavFailedAttemptKey == attemptKey
        val meta = TemplateMeta(arch, version, revision, files.fontRevision(), files.lavRevision(), digest,
            lavRegistered = digest.isNotEmpty() && prior?.lavRegistered == true && prior.lavDigest == digest && !changed && !missingHive,
            lavFailedAttemptKey = if (skipRetry) attemptKey else "",
            fontConfigVersion = FONT_CONFIG_VERSION,
        )
        val refreshFonts = prunedFonts > 0 || prior?.fontConfigVersion != FONT_CONFIG_VERSION
        if (changed || missingHive || refreshFonts || meta != prior) {
            patchPrefix(root, arm, patchDefaultLocale || changed || missingHive || refreshFonts)
        }
        val registered = if (skipRetry) {
            LauncherLogger.info(logs, "LAV", "Skipping failed $arch registration until update or manual retry")
            false
        } else if (digest.isNotEmpty() && !meta.lavRegistered) {
            // A failed re-registration must never leave an earlier success marker behind.
            if (prior?.lavRegistered == true) writeMeta(root, TEMPLATE_META, meta)
            onProgress(RuntimeProgress("prefix", "注册 $arch LAV 软解码器…", 96))
            register(root, arm)
        } else meta.lavRegistered
        val result = meta.copy(
            lavRegistered = registered,
            lavFailedAttemptKey = if (!registered && digest.isNotEmpty()) attemptKey else "",
        )
        writeMeta(root, TEMPLATE_META, result)
        LauncherLogger.info(logs, "PrefixInit",
            "$arch template ready in ${TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0)}ms; LAV registered=$registered")
        return result
    }

    private fun register(root: File, arm: Boolean): Boolean {
        val container = WineContainer(arm, files.getWineRoot(arm), files.getImageFsRoot(), root)
        val ok = lav.register(container)
        if (!ok) LauncherLogger.error(logs, "LAV", "Registration incomplete for ${archName(arm)}")
        return ok
    }

    private fun validHive(file: File): Boolean = file.isRegular() && file.length() > 0 &&
        file.bufferedReader().use { it.readLine() == "WINE REGISTRY Version 2" }

    private fun extractPack(root: File, pack: File, rebuild: Boolean) {
        val stage = files.createStagingDir("prefixpack")
        try {
            ArchiveExtractor.extractTarSafely(pack, stage, ::ensureSymlink, entryPathFilter = { name ->
                name != ".wine/dosdevices" && !name.startsWith(".wine/dosdevices/") &&
                    !CjkProfileGenerator.isForbiddenProprietaryFont(name)
            })
            val base = File(stage, ".wine")
            check(HIVE_NAMES.all { validHive(File(base, it)) } && File(base, "drive_c/windows/system32/locale.nls").isRegular()) {
                "Proton 模板注册表或 NLS 文件不完整"
            }
            val prefix = File(root, ".wine")
            val invalid = HIVE_NAMES.filterNot { validHive(File(prefix, it)) }
            if (rebuild || invalid.isNotEmpty()) backupBeforeRepair(root)
            for (name in invalid) Files.deleteIfExists(File(prefix, name).toPath())
            ArchiveExtractor.copyTreeSafelyNoFollow(
                srcDir = stage, destRootDir = root, destDir = root, overwriteExisting = rebuild,
                preserveExistingPredicate = { rel ->
                    rel.startsWith(".wine/drive_c/users/") || rel.removePrefix(".wine/") in HIVE_NAMES
                },
                symlinkCreator = ::ensureSymlink,
            )
            LauncherLogger.info(logs, "PrefixInit", "Extracted ${pack.name} into ${root.name}, repaired=$invalid")
        } finally {
            ArchiveExtractor.deleteRecursivelyNoFollow(stage)
        }
    }

    /** Back up damaged/rebuilt profiles only. Never follow a Wine Documents or DOS drive link. */
    private fun backupBeforeRepair(root: File) {
        val prefix = File(root, ".wine")
        val users = File(prefix, "drive_c/users")
        ArchiveExtractor.assertNoSymlinkAncestors(root, users)
        if (!users.isRealDirectory() && HIVE_NAMES.none { File(prefix, it).isRegular() }) return
        val backup = File(files.getBackupsDir(), "prefix-${root.parentFile?.name}-${root.name}-${UUID.randomUUID()}")
        ArchiveExtractor.createDirectoriesNoFollow(files.filesRootDir, backup)
        for (name in HIVE_NAMES) {
            val file = File(prefix, name)
            if (file.isRegular()) ArchiveExtractor.safeCopyFileNoFollow(file, backup, File(backup, name))
        }
        if (users.isRealDirectory()) {
            users.walkTopDown().onEnter { it.isRealDirectory() }.filter { it.isRegular() }.forEach { file ->
                ArchiveExtractor.safeCopyFileNoFollow(file, backup, File(backup, file.relativeTo(prefix).path))
            }
        }
        LauncherLogger.info(logs, "PrefixInit", "Registry and users backed up before repair: ${backup.name}")
    }

    @Synchronized
    fun prepareGame(
        key: String,
        arm: Boolean,
        patchDefaultLocale: Boolean,
        onProgress: (RuntimeProgress) -> Unit,
    ): File {
        val root = files.game(key, arm)
        cleanImage()
        val templateMeta = ensureTemplate(arm, true, onProgress, forceRetryLav = false)
        val template = File(files.template(arm), ".wine")
        val prefix = File(root, ".wine")
        ArchiveExtractor.createDirectoriesNoFollow(files.filesRootDir, prefix)
        val old = readMeta(root, GAME_META)
        val existingHives = HIVE_NAMES.filter { validHive(File(prefix, it)) }
        val fresh = existingHives.isEmpty()
        val needsRepair = existingHives.size != HIVE_NAMES.size
        if (needsRepair || old?.protonRevision != templateMeta.protonRevision) backupBeforeRepair(root)
        for (name in HIVE_NAMES - existingHives.toSet()) {
            ArchiveExtractor.safeCopyFileNoFollow(File(template, name), root, File(prefix, name))
        }
        mirrorSystemAndUsers(template, prefix)
        configureLayout(root)
        ensureUpdateTimestampDisabled(root, prefix)
        WineRegistryPatcher.pruneStaleExternalFontEntries(File(prefix, "user.reg"))
        check(validSkeleton(prefix)) { "作品 Wine 目录修复失败：$key/${templateMeta.arch}" }
        val inherited = fresh || (old?.lavRegistered == true && old.lavDigest == templateMeta.lavDigest &&
            old.protonRevision == templateMeta.protonRevision && !needsRepair)
        val registerHere = templateMeta.lavRegistered && !inherited
        if (patchDefaultLocale || registerHere || needsRepair || old != templateMeta) {
            patchPrefix(root, arm, patchDefaultLocale)
        }
        val registered = if (registerHere) register(root, arm) else templateMeta.lavRegistered
        writeMeta(root, GAME_META, templateMeta.copy(lavRegistered = registered))
        files.rememberGame(root)
        PrefixGeneration.changed()
        onProgress(RuntimeProgress("prefix", "作品运行目录已就绪", 100))
        return root
    }

    private fun mirrorSystemAndUsers(template: File, prefix: File) {
        val drive = File(template, "drive_c")
        val dest = File(prefix, "drive_c")
        // Short relative targets keep thousands of small Wine links inline on ext4. The alias
        // exposes Windows assets only, never the template hives, DOS mappings or user directory.
        val windows = File(drive, "windows")
        val alias = File(prefix.parentFile, ".shiori-win")
        ensureSymlink(alias, windows.absolutePath)
        ArchiveExtractor.createDirectoriesNoFollow(prefix, dest)
        drive.walkTopDown().onEnter { it.isRealDirectory() }.forEach { source ->
            val rel = source.relativeTo(drive).invariantSeparatorsPath
            val target = File(dest, rel)
            if (source.isRealDirectory()) {
                ArchiveExtractor.createDirectoriesNoFollow(prefix, target)
                return@forEach
            }
            val sharedTarget = if (rel.startsWith("windows/")) {
                File(alias, rel.removePrefix("windows/")).relativeTo(target.parentFile!!).path
            } else source.absolutePath
            val broken = Files.isSymbolicLink(target.toPath()) && !target.exists()
            if (broken || !Files.exists(target.toPath(), LinkOption.NOFOLLOW_LINKS)) {
                when {
                    Files.isSymbolicLink(source.toPath()) -> {
                        val path = source.toPath()
                        val resolved = path.parent.resolve(Files.readSymbolicLink(path)).normalize()
                        if (resolved.startsWith(files.runtimes.toPath()) || resolved.startsWith(template.toPath())) {
                            ensureSymlink(target, sharedTarget)
                        }
                    }
                    source.isRegular() && !rel.startsWith("users/") && (
                        source.extension.lowercase(Locale.ROOT) in IMMUTABLE_EXTENSIONS ||
                            rel.startsWith("windows/syswow64/LAVFilters/")
                        ) -> {
                        check(source.setReadOnly()) { "无法保护模板文件：$rel" }
                        ensureSymlink(target, sharedTarget)
                    }
                    source.isRegular() -> ArchiveExtractor.safeCopyFileNoFollow(source, prefix, target)
                }
            }
        }
    }

    private fun ensureUpdateTimestampDisabled(root: File, prefix: File) {
        ArchiveExtractor.writeTextIfChangedNoFollow(root, File(prefix, ".update-timestamp"), "disable\n")
    }

    private fun configureLayout(root: File) {
        val prefix = File(root, ".wine")
        for (relative in listOf("dosdevices", "drive_c/windows/system32/drivers", "drive_c/windows/syswow64",
            "drive_c/windows/Fonts", "drive_c/users/xuser/AppData/Roaming", "drive_c/users/xuser/AppData/Local",
            "drive_c/users/xuser/AppData/LocalLow", "drive_c/users/xuser/Documents", "drive_c/users/xuser/Saved Games")
        ) ArchiveExtractor.createDirectoriesNoFollow(root, File(prefix, relative))

        val dos = File(prefix, "dosdevices")
        ensureSymlink(File(dos, "c:"), "../drive_c")
        ensureSymlink(File(dos, "z:"), "/")
        Environment.getExternalStorageDirectory()?.let { ensureSymlink(File(dos, "d:"), it.absolutePath) }
        ensureFastGamesDriveLink(root, prefix, files.getFastGamesDir(), ::ensureSymlink) {
            LauncherLogger.info(logs, "PrefixInit", "保留外部 F: 映射，未覆盖 dosdevices/f:")
        }
        val fonts = File(prefix, "drive_c/windows/Fonts")
        for (name in CjkProfileGenerator.OPEN_SOURCE_FONT_FILES.values) {
            val font = File(files.fonts, name)
            if (font.isRegular()) ensureSymlink(File(fonts, name), font.absolutePath)
        }
    }

    fun writeFontConfig(root: File, locale: GameLocale): File {
        val image = files.getImageFsRoot()
        val config = File(image, "usr/etc/fonts/fonts.conf")
        ArchiveExtractor.writeTextIfChangedNoFollow(image, config, FontConfigGenerator.generateFontsConf(
            wineFontsDir = File(root, ".wine/drive_c/windows/Fonts").absolutePath,
            extraFontDirs = listOf(files.fonts.absolutePath, File(image, "usr/share/fonts").absolutePath),
            cacheDir = File(image, "usr/var/cache/fontconfig").absolutePath,
            locale = locale,
        ))
        return config
    }

    private fun patchPrefix(root: File, arm: Boolean, patchDefaultLocale: Boolean) {
        writeFontConfig(root, GameLocale.ZH_CN)
        val userPatches = buildList {
            if (patchDefaultLocale) addAll(CjkProfileGenerator.buildUserRegPatches(GameLocale.ZH_CN))
            add(WineRegistryEntry("Software\\Wine\\Drivers", "Audio", "alsa"))
            if (files.hasLav()) addAll(LavFilterRegistration.softwareDecoderPatches())
        }
        val systemPatches = buildList {
            if (patchDefaultLocale) addAll(CjkProfileGenerator.buildSystemRegPatches(GameLocale.ZH_CN))
            addAll(CjkProfileGenerator.buildOfflineServiceTrimPatches())
            addAll(if (arm) CjkProfileGenerator.buildArm64EcFexPatches() else CjkProfileGenerator.buildWow64DefaultPatches())
        }
        WineRegistryPatcher.patchFile(File(root, ".wine/user.reg"), userPatches)
        WineRegistryPatcher.patchFile(File(root, ".wine/system.reg"), systemPatches)
    }

    fun restoreWineBuiltinDlls(useArm64Ec: Boolean, dllNames: List<String>, prefixRoot: File) {
        val wineRoot = files.getWineRoot(useArm64Ec)
        val winePrefix = File(prefixRoot, ".wine")
        val system32Dir = File(winePrefix, "drive_c/windows/system32")
        val syswow64Dir = File(winePrefix, "drive_c/windows/syswow64")
        val nativeArchDir = if (useArm64Ec) "aarch64-windows" else "x86_64-windows"
        val src64 = File(wineRoot, "lib/wine/$nativeArchDir")
        val src32 = File(wineRoot, "lib/wine/i386-windows")

        fun restore(builtin: File, destination: File) {
            ArchiveExtractor.assertNoSymlinkAncestors(prefixRoot, destination)
            if (Files.isRegularFile(builtin.toPath(), LinkOption.NOFOLLOW_LINKS)) {
                val path = destination.toPath()
                if (Files.isSymbolicLink(path) && Files.readSymbolicLink(path) == builtin.toPath()) return
                ensureSymlink(destination, builtin.absolutePath)
            } else if (Files.isRegularFile(destination.toPath(), LinkOption.NOFOLLOW_LINKS)) {
                // This Wine build has no builtin for the DLL; remove the previous renderer copy.
                Files.deleteIfExists(destination.toPath())
            }
        }

        for (dll in dllNames) {
            ArchiveExtractor.validateFlatFileName(dll)
            restore(File(src64, dll), File(system32Dir, dll))
            restore(File(src32, dll), File(syswow64Dir, dll))
        }
    }

    fun writeDynamicVulkanWrapperIcd(imageFs: File): File {
        val icdDir = File(imageFs, "usr/share/vulkan/icd.d")
        val icdFile = File(icdDir, "wrapper_icd.aarch64.json")
        val wrapperSo = File(imageFs, "usr/lib/libvulkan_wrapper.so").absolutePath
        val icdJson = """
            {
                "ICD": {
                    "api_version": "1.3.289",
                    "library_path": "$wrapperSo"
                },
                "file_format_version": "1.0.0"
            }
        """.trimIndent() + "\n"
        ArchiveExtractor.writeTextIfChangedNoFollow(imageFs, icdFile, icdJson)
        return icdFile
    }

    private fun linkWineBuiltinBinaries(srcDir: File, dstDir: File): Int {
        if (!srcDir.isDirectory) return 0
        dstDir.mkdirs()
        val files = srcDir.listFiles() ?: return 0
        var count = 0
        for (src in files) {
            val name = src.name
            if (name.endsWith(".a", ignoreCase = true) ||
                name.equals("tabtip.exe", ignoreCase = true) ||
                name.equals("icu.dll", ignoreCase = true)
            ) {
                continue
            }
            if (!Files.isRegularFile(src.toPath(), LinkOption.NOFOLLOW_LINKS)) continue
            val dst = File(dstDir, name)
            val dstPath = dst.toPath()
            val desiredTarget = src.absolutePath
            // Proton links were removed before relinking. Keep third-party files and links.
            if (Files.exists(dstPath, LinkOption.NOFOLLOW_LINKS)) {
                if (Files.isSymbolicLink(dstPath) && Files.readSymbolicLink(dstPath).toString() == desiredTarget) {
                    count++
                }
                continue
            }
            check(src.setReadOnly()) { "无法保护 Wine 内置文件：$name" }
            ensureSymlink(dst, desiredTarget)
            count++
        }
        return count
    }

    companion object {
        private const val FONT_CONFIG_VERSION = 1
        private const val TEMPLATE_META = ".shiori_template_meta.json"
        private val IMMUTABLE_EXTENSIONS = setOf(
            "dll", "exe", "sys", "nls", "ttf", "ttc", "fon", "ax", "ocx", "mui", "drv", "msstyles", "vxd", "icm", "manifest",
        )
        private const val CDROM_MARKER = ".shiori_virtual_cdrom_e"
        private const val FAST_GAMES_DRIVE_MARKER = ".shiori_fast_games_f"
        private data class CdRomMapping(val link: File, val marker: File, val markerTarget: String?, val target: String?) {
            val linkExists get() = Files.exists(link.toPath(), LinkOption.NOFOLLOW_LINKS)
            val owned get() = markerTarget != null && (!linkExists || target == markerTarget)
        }

        private fun readCdRomMapping(winePrefix: File): CdRomMapping {
            val link = File(winePrefix, "dosdevices/e:")
            val marker = File(winePrefix, CDROM_MARKER)
            val markerTarget = if (Files.isRegularFile(marker.toPath(), LinkOption.NOFOLLOW_LINKS)) {
                marker.readText().takeIf { it.isNotEmpty() && File(it).isAbsolute }
            } else null
            val linkTarget = if (Files.isSymbolicLink(link.toPath())) Files.readSymbolicLink(link.toPath()).toString() else null
            return CdRomMapping(link, marker, markerTarget, linkTarget)
        }

        internal fun setVirtualCdRom(
            prefixRoot: File,
            winePrefix: File,
            canonicalGameDir: File?,
            onExternalMapping: () -> Unit = {},
            patchDrive: (Boolean?) -> Unit = {},
        ) {
            if (canonicalGameDir != null) {
                require(canonicalGameDir == canonicalGameDir.canonicalFile && canonicalGameDir.isDirectory) {
                    "虚拟光驱必须指向已校验的游戏目录"
                }
            }
            val dosdevices = File(winePrefix, "dosdevices")
            ArchiveExtractor.createDirectoriesNoFollow(prefixRoot, dosdevices)
            val mapping = readCdRomMapping(winePrefix)
            val link = mapping.link.toPath()
            if (mapping.linkExists && !mapping.owned) {
                if (canonicalGameDir != null) onExternalMapping()
                patchDrive(null)
                return
            }
            if (canonicalGameDir == null) {
                if (!mapping.owned) {
                    patchDrive(null)
                    return
                }
                Files.deleteIfExists(link)
                // Leave the marker on a failed registry write so the next launch retries it.
                patchDrive(false)
                Files.deleteIfExists(mapping.marker.toPath())
                return
            }

            if (!mapping.linkExists || mapping.target != canonicalGameDir.path) {
                Files.deleteIfExists(link)
                Files.createSymbolicLink(link, canonicalGameDir.toPath())
                try {
                    ArchiveExtractor.writeTextIfChangedNoFollow(prefixRoot, mapping.marker, canonicalGameDir.path)
                } catch (err: Throwable) {
                    runCatching {
                        Files.deleteIfExists(link)
                        mapping.target?.let { Files.createSymbolicLink(link, File(it).toPath()) }
                    }
                    throw err
                }
            }
            patchDrive(true)
        }

        internal fun ensureFastGamesDriveLink(
            prefixRoot: File,
            winePrefix: File,
            fastGamesDir: File,
            symlinkCreator: (File, String) -> Unit = { linkFile, target ->
                Files.deleteIfExists(linkFile.toPath())
                Files.createSymbolicLink(linkFile.toPath(), File(target).toPath())
            },
            onExternalMapping: () -> Unit = {},
        ): Boolean {
            fastGamesDir.mkdirs()
            val fastCanon = fastGamesDir.canonicalFile
            require(fastCanon.isDirectory) { "内部高速目录无效：${fastGamesDir.absolutePath}" }
            val dosdevices = File(winePrefix, "dosdevices")
            ArchiveExtractor.createDirectoriesNoFollow(prefixRoot, dosdevices)
            val linkFile = File(dosdevices, "f:")
            val link = linkFile.toPath()
            val marker = File(winePrefix, FAST_GAMES_DRIVE_MARKER)
            val markerTarget = if (Files.isRegularFile(marker.toPath(), LinkOption.NOFOLLOW_LINKS)) {
                marker.readText().takeIf { it.isNotEmpty() && File(it).isAbsolute }
            } else null
            val linkExists = Files.exists(link, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(link)
            val linkTarget = if (Files.isSymbolicLink(link)) Files.readSymbolicLink(link).toString() else null

            if (linkExists && Files.isSymbolicLink(link) && linkTarget == fastCanon.path) {
                ArchiveExtractor.writeTextIfChangedNoFollow(prefixRoot, marker, fastCanon.path)
                return true
            }
            val owned = markerTarget != null && (!linkExists || (Files.isSymbolicLink(link) && linkTarget == markerTarget))
            if (linkExists && !owned) {
                onExternalMapping()
                return false
            }

            symlinkCreator(linkFile, fastCanon.path)
            try {
                ArchiveExtractor.writeTextIfChangedNoFollow(prefixRoot, marker, fastCanon.path)
            } catch (err: Throwable) {
                runCatching {
                    Files.deleteIfExists(link)
                    linkTarget?.let { symlinkCreator(linkFile, it) }
                }
                throw err
            }
            return true
        }

        fun hasExternalCdRomMapping(winePrefix: File): Boolean = runCatching {
            val mapping = readCdRomMapping(winePrefix)
            mapping.linkExists && !mapping.owned
        }.getOrDefault(false)

        fun cdRomMappingMatches(winePrefix: File, game: File?): Boolean = runCatching {
            val mapping = readCdRomMapping(winePrefix)
            when {
                game == null -> !mapping.owned
                mapping.linkExists && !mapping.owned -> true
                else -> mapping.owned && mapping.target == game.path
            }
        }.getOrDefault(false)

    }
}
