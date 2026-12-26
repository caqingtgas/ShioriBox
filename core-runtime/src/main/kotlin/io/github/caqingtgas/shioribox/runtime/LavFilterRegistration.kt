package io.github.caqingtgas.shioribox.runtime

import io.github.caqingtgas.shioribox.core.locale.RegValueType
import io.github.caqingtgas.shioribox.core.locale.WineRegistryEntry
import io.github.caqingtgas.shioribox.core.manifest.Sha256Verifier
import java.io.File
import java.util.concurrent.TimeUnit

/** Registration runs only with exclusive access to a cold prefix. */
internal class LavFilterRegistration(
    private val files: RuntimeInstallState,
    private val timeoutMs: Long = 30_000L,
    private val scopeFactory: (WineContainer) -> WineProcessScope = { WineProcessScope(it) },
) {
    private val logs get() = files.getLogsDir()

    fun stage(prefix: File): String {
        if (!files.hasLav()) return ""
        val dir = File(prefix, "drive_c/windows/syswow64/LAVFilters")
        ArchiveExtractor.createDirectoriesNoFollow(files.filesRootDir, dir)
        val revisions = files.lavFiles().map { source ->
            val dest = File(dir, source.name)
            val digest = Sha256Verifier.sha256Hex(source)
            if (!dest.isRegular() || dest.length() != source.length() || !Sha256Verifier.verify(dest, digest)) {
                ArchiveExtractor.safeCopyFileNoFollow(source, prefix, dest)
                check(dest.length() == source.length() && Sha256Verifier.verify(dest, digest)) { "LAV 文件复制校验失败：${source.name}" }
            }
            "${source.name}:$digest"
        }
        return Sha256Verifier.sha256Hex(revisions.joinToString("|").toByteArray())
    }

    fun register(container: WineContainer): Boolean {
        val system = File(container.winePrefix, "drive_c/windows/syswow64")
        val cwd = File(system, "LAVFilters")
        val regsvr = File(system, "regsvr32.exe")
        if (!regsvr.isFile || !container.wineServerBin.isFile || !container.wineBin.isFile ||
            (!container.useArm64Ec && !container.box64Bin.isFile)
        ) {
            LauncherLogger.error(logs, "LAV", "Missing 32-bit regsvr32 or Wine stack: $regsvr")
            return false
        }
        val env = container.baseEnvironment()
        env["WINEDLLOVERRIDES"] = "winemenubuilder.exe=d;winedbg.exe=d"
        env["WINEDEBUG"] = "err+all,warn+quartz,warn+dshow,fixme-all"
        env["WINEESYNC"] = "0"
        if (container.useArm64Ec) {
            env["HODLL"] = "libwow64fex.dll"
            env["FEX_SMCCHECKS"] = "mtrack"
        } else {
            env["BOX64_NOBANNER"] = "1"
            env["BOX64_NORCFILES"] = "1"
        }
        val log = File(logs, "lav-register-${archName(container.useArm64Ec)}.log")
        val serverEnv = LaunchEnvironmentBuilder.wineServerPrestartEnvironment(env, container.useArm64Ec)
        val scope = scopeFactory(container)
        var started = false
        files.noteWineStarted(container)
        try {
            for (filter in RuntimeInstallState.LAV_FILTERS) {
                val command = buildList {
                    if (!container.useArm64Ec) add(container.box64Bin.absolutePath)
                    add(container.wineBin.absolutePath)
                    add("C:\\windows\\syswow64\\regsvr32.exe")
                    add("/s")
                    add("C:\\windows\\syswow64\\LAVFilters\\$filter")
                }
                val process = ProcessBuilder(command).directory(cwd)
                    .redirectErrorStream(true)
                    .redirectOutput(ProcessBuilder.Redirect.appendTo(log))
                    .apply { LaunchEnvironmentBuilder.applyProcessEnvironment(environment(), serverEnv) }
                    .start()
                started = true
                val exit = if (process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)) process.exitValue() else null
                LauncherLogger.info(logs, "LAV", "${container.winePrefix} $filter regsvr32 exit=${exit ?: "timeout"}")
                if (exit != 0) return false
            }
            return true
        } catch (error: java.io.IOException) {
            LauncherLogger.error(logs, "LAV", "Unable to start regsvr32: ${error.message}", error)
            return false
        } finally {
            // Do not destroy the registration client ahead of the server, even after a timeout.
            if (started) {
                val stop = scope.stopAll(logs, requestFlush = true)
                check(stop == WineStopState.STOPPED) { "LAV 注册后 Wine 无损落盘未确认（$stop），已停止写入" }
            }
            files.noteWineStopped()
        }
    }

    companion object {
        fun softwareDecoderPatches(): List<WineRegistryEntry> {
            val audio = "Software\\LAV\\Audio"
            val video = "Software\\LAV\\Video"
            fun dword(section: String, key: String, value: String) =
                WineRegistryEntry(section, key, value, RegValueType.DWORD)
            // 0.79.2 combines WMAV1 and WMAV2 into the single "wma" format.
            return listOf(
                dword("$audio\\Formats", "wma", "1"),
                dword("$audio\\Formats", "wmapro", "1"),
                dword("$audio\\Formats", "wmalossless", "1"),
                dword(video, "UseWMV9", "0"),
                dword(video, "MSWMV9DMO", "0"),
                dword("$video\\HWAccel", "HWAccel", "0"),
            )
        }
    }
}
