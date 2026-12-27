package io.github.caqingtgas.shioribox.runtime

import android.content.Context
import android.net.Uri
import android.os.Build
import android.provider.OpenableColumns
import io.github.caqingtgas.shioribox.core.locale.CjkProfileGenerator
import io.github.caqingtgas.shioribox.core.manifest.RuntimeCatalog
import io.github.caqingtgas.shioribox.core.manifest.RuntimeComponentSpec
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Paths
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

internal object PrefixGeneration {
    private val value = AtomicLong()
    fun current() = value.get()
    fun changed() = value.incrementAndGet()
}

@Serializable
internal data class InstalledRuntimeState(
    val installedVersions: Map<String, String> = emptyMap(),
    val unverifiedCustomIds: Set<String> = emptySet(),
    // Older installations only recorded the version. Never infer the archive digest from it.
    val installedSha256: Map<String, String> = emptyMap(),
) {
    fun isCustom(id: String) = id in unverifiedCustomIds || installedVersions[id] == "local-custom"

    fun matchesPin(spec: RuntimeComponentSpec): Boolean {
        if (installedVersions[spec.id] != spec.version) return false
        val digest = installedSha256[spec.id] ?: return false
        return digest.equals(spec.expectedSha256, ignoreCase = true) ||
            (spec.id == "bionic-imagefs" &&
                RuntimeCatalog.matchesOfflineDigest(spec, RuntimeCatalog.CLEAN_IMAGEFS_FILENAME, digest))
    }
}

@Serializable
internal data class TurnipMetadata(val libraryName: String, val minApi: Int)

internal fun File.isRegular(): Boolean = Files.isRegularFile(toPath(), LinkOption.NOFOLLOW_LINKS)

internal fun File.isRealDirectory(): Boolean = Files.isDirectory(toPath(), LinkOption.NOFOLLOW_LINKS)

internal fun File.revision(): String = "$name:${length()}:${lastModified()}"

internal fun archName(arm64Ec: Boolean) = if (arm64Ec) "arm64ec" else "wow64"

internal fun checkedWorkKey(key: String): String {
    require(key.isNotBlank() && key != "." && key != ".." && key.none { it == '/' || it == '\\' || it.isISOControl() }) {
        "无效的作品标识"
    }
    return key
}

internal fun ensureSymlink(linkFile: File, target: String) {
    val path = linkFile.toPath()
    if (Files.isSymbolicLink(path) && Files.readSymbolicLink(path).toString() == target) return
    Files.deleteIfExists(path)
    Files.createSymbolicLink(path, Paths.get(target))
}

internal fun findFileInDir(dir: File, exactName: String): File? {
    if (!Files.isDirectory(dir.toPath(), LinkOption.NOFOLLOW_LINKS)) return null
    return dir.walkTopDown()
        .onEnter { Files.isDirectory(it.toPath(), LinkOption.NOFOLLOW_LINKS) }
        .firstOrNull {
            it.name.equals(exactName, ignoreCase = true) &&
                Files.isRegularFile(it.toPath(), LinkOption.NOFOLLOW_LINKS)
        }
}

/** Paths and durable verification records shared by installation, bootstrap and launch. */
internal class RuntimeInstallState(
    val appContext: Context?,
    val filesRootDir: File,
    val cacheRootDir: File,
) {
    val json = Json { ignoreUnknownKeys = true; prettyPrint = true; encodeDefaults = true }
    val runtimes = File(filesRootDir, "runtimes")
    val fonts = File(runtimes, "fonts")
    val lav = File(runtimes, "lavfilters-x86")
    val turnip = File(runtimes, "turnip")
    val box64 = File(runtimes, "box64/box64")
    val compat = File(filesRootDir, "prefix/compat")
    val games = File(filesRootDir, "prefix/games")

    @Suppress("DEPRECATION")
    fun appVersionCode(): Int {
        val context = appContext ?: return 0
        return runCatching {
            val info = context.packageManager.getPackageInfo(context.packageName, 0)
            if (Build.VERSION.SDK_INT >= 28) info.longVersionCode.toInt() else info.versionCode
        }.getOrDefault(0)
    }

    // Android can reclaim the app process while Wine is still running. Persist only the managed
    // relative HOME, so a new process can run -k15 against the correct prefix before maintenance.
    private val pendingWine = File(filesRootDir, "prefix/.shiori_running")
    private val activeGame = File(filesRootDir, "prefix/.shiori_active")

    private fun readHome(marker: File): File? {
        ArchiveExtractor.assertNoSymlinkAncestors(filesRootDir, marker)
        if (!Files.exists(marker.toPath(), LinkOption.NOFOLLOW_LINKS)) return null
        require(marker.isRegular() && marker.length() in 1..1024L) { "Wine 前缀记录损坏" }
        val parts = marker.readText().split('/')
        val arm = when (parts.last()) {
            "arm64ec" -> true
            "wow64" -> false
            else -> error("无效的 Wine 模板架构")
        }
        val home = when {
            parts.size == 2 && parts.first() == "templates" -> template(arm)
            parts.size == 3 && parts.first() == "games" -> game(parts[1], arm)
            else -> error("Wine 前缀记录越界")
        }
        ArchiveExtractor.assertNoSymlinkAncestors(filesRootDir, File(home, ".wine/user.reg"))
        return home
    }

    fun rememberGame(home: File) {
        ArchiveExtractor.writeTextIfChangedNoFollow(filesRootDir, activeGame, home.relativeTo(activeGame.parentFile!!).invariantSeparatorsPath)
    }

    fun lastGame(): File? = runCatching {
        readHome(activeGame)?.takeIf { it.parentFile?.parentFile == games && it.isRealDirectory() }
    }.getOrNull()

    fun pendingContainer(): WineContainer? {
        val home = readHome(pendingWine) ?: return null
        val arm = home.name == "arm64ec"
        return WineContainer(arm, getWineRoot(arm), getImageFsRoot(), home)
    }

    fun noteWineStarted(container: WineContainer) {
        val home = container.prefixRoot
        check(home == template(container.useArm64Ec) ||
            (home.parentFile?.parentFile == games && home.name == archName(container.useArm64Ec)))
        ArchiveExtractor.writeTextIfChangedNoFollow(filesRootDir, pendingWine, home.relativeTo(pendingWine.parentFile!!).invariantSeparatorsPath)
    }

    fun noteWineStopped() {
        ArchiveExtractor.assertNoSymlinkAncestors(filesRootDir, pendingWine)
        Files.deleteIfExists(pendingWine.toPath())
    }

    fun game(key: String, arm: Boolean) = File(File(games, checkedWorkKey(key)), archName(arm))
    fun template(arm: Boolean) = File(filesRootDir, "prefix/templates/" + archName(arm))
    fun getWineRoot(arm: Boolean) = File(runtimes, if (arm) "proton-arm64ec" else "proton-x86_64")
    fun hasWine(arm: Boolean) = runCatching { validateWineBinaryInRoot(getWineRoot(arm)) }.isSuccess
    fun findFexCoreDlls(dir: File = File(runtimes, "fexcore")): Pair<File, File>? {
        val arm64 = findFileInDir(dir, "libarm64ecfex.dll") ?: return null
        val wow64 = findFileInDir(dir, "libwow64fex.dll") ?: return null
        return arm64 to wow64
    }

    fun readTurnip(dir: File = turnip): TurnipMetadata? = runCatching {
        if (!dir.isRealDirectory()) return null
        val meta = File(dir, "meta.json")
        if (!meta.isRegular() || meta.length() !in 1..65536L) return null
        val driver = json.decodeFromString<TurnipMetadata>(meta.readText())
        require(driver.minApi > 0 && Regex("[a-zA-Z0-9_+.-]+\\.so").matches(driver.libraryName))
        val library = File(dir, driver.libraryName)
        driver.takeIf { library.isRegular() && library.length() > 0 }
    }.getOrNull()

    fun installedFonts() = CjkProfileGenerator.OPEN_SOURCE_FONT_FILES.filterValues {
        val file = File(fonts, it)
        fonts.isRealDirectory() && file.isRegular() && file.length() > 0
    }.keys

    fun fontRevision(): String = CjkProfileGenerator.OPEN_SOURCE_FONT_FILES.values.joinToString("|") {
        File(fonts, it).revision()
    }

    fun lavFiles() = lav.takeIf { it.isRealDirectory() }?.listFiles().orEmpty()
        .filter { it.isRegular() && (it.extension.equals("ax", true) || it.extension.equals("dll", true) ||
            it.name.equals("LAVFilters.Dependencies.manifest", true)) }
        .sortedBy { it.name }

    fun lavRevision() = lavFiles().joinToString("|") { it.revision() }

    fun hasLav(dir: File = lav) = dir.isRealDirectory() && LAV_FILTERS.all {
        val file = File(dir, it)
        file.isRegular() && file.length() > 0
    }

    fun getImageFsRoot(): File = File(filesRootDir, "imagefs")
    fun getLogsDir(): File = File(filesRootDir, "logs").apply { mkdirs() }
    fun getBackupsDir(): File = File(filesRootDir, "backups").apply { mkdirs() }
    fun getComponentsDir(): File = File(filesRootDir, "components").apply { mkdirs() }
    fun getFastGamesDir(): File = File(filesRootDir, "fast_games")
    private fun stateFile(): File = File(filesRootDir, "runtime_state.json")
    fun readState(): InstalledRuntimeState {
        val f = stateFile()
        if (!f.isRegular()) return InstalledRuntimeState()
        return runCatching { json.decodeFromString<InstalledRuntimeState>(f.readText()) }
            .getOrDefault(InstalledRuntimeState())
    }

    fun recordInstalled(id: String, version: String, verifiedOfficial: Boolean, sha256: String? = null) {
        val current = readState()
        val updatedUnverified = if (verifiedOfficial) {
            current.unverifiedCustomIds - id
        } else {
            current.unverifiedCustomIds + id
        }
        val updated = current.copy(
            installedVersions = current.installedVersions + (id to version),
            unverifiedCustomIds = updatedUnverified,
            installedSha256 = if (verifiedOfficial && sha256 != null) {
                current.installedSha256 + (id to sha256)
            } else current.installedSha256 - id,
        )
        ArchiveExtractor.safeWriteTextNoFollow(
            rootDir = filesRootDir,
            target = stateFile(),
            content = json.encodeToString(updated),
        )
    }

    fun clearInstalledRecord(id: String) {
        val current = readState()
        if (id !in current.installedVersions && id !in current.unverifiedCustomIds && id !in current.installedSha256) return
        val updated = current.copy(
            installedVersions = current.installedVersions - id,
            unverifiedCustomIds = current.unverifiedCustomIds - id,
            installedSha256 = current.installedSha256 - id,
        )
        ArchiveExtractor.safeWriteTextNoFollow(
            rootDir = filesRootDir,
            target = stateFile(),
            content = json.encodeToString(updated),
        )
    }

    fun createStagingDir(prefix: String): File =
        File(cacheRootDir, "${prefix}_stage_${UUID.randomUUID().toString().take(8)}").apply { mkdirs() }

    fun resolveDisplayName(uri: Uri): String {
        val resolver = appContext?.contentResolver
        resolver?.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) {
                val name = c.getString(0)
                if (!name.isNullOrBlank()) return name
            }
        }
        return uri.lastPathSegment?.substringAfterLast('/') ?: "runtime_package.bin"
    }

    companion object {
        val LAV_FILTERS = listOf("LAVSplitter.ax", "LAVVideo.ax", "LAVAudio.ax")
    }
}

internal fun copyLimited(
    input: InputStream,
    target: File,
    maxBytes: Long,
    limitLabel: String,
): Long {
    FileOutputStream(target).use { output ->
        val buf = ByteArray(64 * 1024)
        var copied = 0L
        while (true) {
            val n = input.read(buf)
            if (n <= 0) break
            copied += n
            if (copied > maxBytes) {
                throw IllegalArgumentException("所选文件超过 $limitLabel 上限，已中止导入")
            }
            output.write(buf, 0, n)
        }
        return copied
    }
}
