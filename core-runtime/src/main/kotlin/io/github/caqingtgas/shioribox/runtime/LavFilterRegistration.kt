package io.github.caqingtgas.shioribox.runtime

import io.github.caqingtgas.shioribox.core.doctor.CrashDoctorEngine
import io.github.caqingtgas.shioribox.core.locale.RegValueType
import io.github.caqingtgas.shioribox.core.locale.WineRegistryEntry
import io.github.caqingtgas.shioribox.core.manifest.Sha256Verifier
import java.io.File
import java.io.IOException
import java.nio.file.Files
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
        val arch = archName(container.useArm64Ec)
        val log = File(logs, "lav-register-$arch.log")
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
        env.remove("DISPLAY")
        env["WINEDLLOVERRIDES"] = "winemenubuilder.exe=d;winedbg.exe=d;mscoree=d;mshtml=d;tabtip.exe=d"
        env["WINEDEBUG"] = "err+all,warn+quartz,warn+dshow,fixme-all"
        env["WINEESYNC"] = "0"
        if (container.useArm64Ec) {
            env["HODLL"] = "libwow64fex.dll"
            env["FEX_SMCCHECKS"] = "mtrack"
        } else {
            env["BOX64_NOBANNER"] = "1"
            env["BOX64_NORCFILES"] = "1"
            env["BOX64_MMAP32"] = "0"
            env["BOX64_AVX"] = "0"
            env["BOX64_DYNAREC"] = "1"
            env.putAll(LaunchEnvironmentBuilder.BOX64_COMPATIBILITY_DYNAREC_ENV)
            LaunchEnvironmentBuilder.preloads(files.appContext?.applicationInfo?.nativeLibraryDir, container.imageFsRoot)
                ?.let { env["LD_PRELOAD"] = it }
        }
        val scope = scopeFactory(container)
        var started = false
        var timedOut = false
        fun start(command: List<String>, planned: Map<String, String>): Process =
            ProcessBuilder(command).directory(cwd)
                .redirectErrorStream(true)
                .redirectOutput(ProcessBuilder.Redirect.appendTo(log))
                .apply {
                    // ProcessBuilder also inherits the host display, independently of baseEnvironment.
                    environment().remove("DISPLAY")
                    LaunchEnvironmentBuilder.applyProcessEnvironment(environment(), planned)
                }.start().also { started = true }

        files.noteWineStarted(container)
        try {
            Files.deleteIfExists(log.toPath())
            if (!container.useArm64Ec) {
                try {
                    val serverEnv = LaunchEnvironmentBuilder.wineServerPrestartEnvironment(env, false)
                    val server = start(container.serverCommand("-p"), serverEnv)
                    val exit = if (server.waitFor(1_200L, TimeUnit.MILLISECONDS)) server.exitValue() else null
                    if (exit != 0) {
                        LauncherLogger.info(logs, "LAV", "wineserver -p exit=${exit ?: "timeout"}; continuing with regsvr32")
                    }
                } catch (e: IOException) {
                    LauncherLogger.info(logs, "LAV", "wineserver -p failed (${e.javaClass.simpleName}); continuing with regsvr32")
                }
            }
            for (filter in RuntimeInstallState.LAV_FILTERS) {
                val command = buildList {
                    if (!container.useArm64Ec) add(container.box64Bin.absolutePath)
                    add(container.wineBin.absolutePath)
                    add("C:\\windows\\syswow64\\regsvr32.exe")
                    add("/s")
                    add("C:\\windows\\syswow64\\LAVFilters\\$filter")
                }
                val beforeOffset = log.length()
                val process = start(command, env)
                val exit = if (process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)) process.exitValue() else null
                val output = log.inputStream().use { input ->
                    input.channel.position(beforeOffset)
                    input.bufferedReader().readText()
                }
                // WoW64 may exit 137 after the DLL has already registered.
                val success = exit == 0 || (exit != null && output.contains("Successfully registered DLL", true) &&
                    output.contains(filter, true))
                val result = "$arch $filter regsvr32 exit=${exit ?: "timeout"}"
                if (!success) {
                    timedOut = exit == null
                    val tail = CrashDoctorEngine.scrubSensitivePaths(output).takeLast(4096).lineSequence()
                        .map(String::trim).filter(String::isNotEmpty).joinToString(" | ").ifEmpty { "(empty)" }
                    LauncherLogger.error(logs, "LAV", "$result tail=$tail")
                    break
                }
                LauncherLogger.info(logs, "LAV", if (exit == 0) result else "$result confirmed by regsvr32 log")
            }
        } catch (error: IOException) {
            LauncherLogger.error(logs, "LAV", "$arch registration I/O failed: ${CrashDoctorEngine.scrubSensitivePaths(error.message.orEmpty())}")
            return false
        } finally {
            // Do not destroy the registration client ahead of the server, even after a timeout.
            if (started) {
                val stop = scope.stopAll(logs, requestFlush = true)
                check(stop == WineStopState.STOPPED) { "LAV 注册后 Wine 无损落盘未确认（$stop），已停止写入" }
            }
            files.noteWineStopped()
        }

        // Only a stopped wineserver has flushed the hive. A timed-out client may have left old keys behind.
        val systemReg = File(container.winePrefix, "system.reg")
        val hive = try {
            if (systemReg.isRegular()) systemReg.readText() else ""
        } catch (error: IOException) {
            LauncherLogger.error(logs, "LAV", "$arch cannot read system.reg: ${error.javaClass.simpleName}")
            ""
        }
        val (found, missing) = CORE_CLSIDS.entries.partition { hive.contains(it.value, ignoreCase = true) }
        val summary = "$arch system.reg CLSIDs found=$found missing=$missing"
        if (missing.isEmpty()) LauncherLogger.info(logs, "LAV", summary)
        else LauncherLogger.error(logs, "LAV", summary)
        return !timedOut && missing.isEmpty()
    }

    companion object {
        private val CORE_CLSIDS = mapOf(
            "LAVSplitter" to "{171252A0-8820-4AFE-9DF8-5C92B2D66B04}",
            "LAVVideo" to "{EE30215D-164F-4A92-A4EB-9D4C13390F9F}",
            "LAVAudio" to "{E8E73B6B-4CB3-44A4-BE99-4F7BCB96E491}",
        )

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
