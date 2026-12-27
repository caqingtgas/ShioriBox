package io.github.caqingtgas.shioribox.core.dll

import io.github.caqingtgas.shioribox.core.model.HookDllCandidate
import io.github.caqingtgas.shioribox.core.model.PeArchitecture
import io.github.caqingtgas.shioribox.core.pe.PeInspector
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.util.Collections
import java.util.Locale

object HookDllScanner {
    val SAFE_PROXY_WHITELIST: Set<String> = Collections.unmodifiableSet(setOf(
        "version", "winmm", "dinput8", "dinput", "d3d9", "d3d8", "ddraw", "dsound", "dxgi", "opengl32",
        "usp10", "dbghelp", "msimg32", "winhttp", "ws2_32", "crypt32", "comctl32", "uxtheme",
        "dwmapi", "shlwapi", "ole32", "oleaut32", "wtsapi32", "dwrite", "wininet", "xinput1_3",
        "xinput1_4", "xinput9_1_0", "d3d11", "d3d10", "d3dcompiler_43", "d3dcompiler_47"
    ))

    val CORE_SYSTEM_BLACKLIST: Set<String> = Collections.unmodifiableSet(setOf(
        "ntdll", "kernel32", "kernelbase", "user32", "gdi32", "advapi32", "msvcrt", "ucrtbase",
        "rpcrt4", "sechost", "gdi32full", "win32u"
    ))

    @JvmOverloads
    fun scanDirectory(gameDir: File, peArchitecture: PeArchitecture = PeArchitecture.UNKNOWN): List<HookDllCandidate> =
        gameDir.listFiles().orEmpty()
        .asSequence()
        .filter { it.extension.equals("dll", ignoreCase = true) && Files.isRegularFile(it.toPath(), LinkOption.NOFOLLOW_LINKS) }
        .map { dll ->
            val name = normalize(dll.name)
            val blocked = isCore(name)
            val dllArchitecture = PeInspector.inspect(dll).architecture
            val mismatch = peArchitecture != PeArchitecture.UNKNOWN && peArchitecture != dllArchitecture
            val safe = !blocked && !mismatch && name in SAFE_PROXY_WHITELIST
            HookDllCandidate(
                dll.name, name, safe, blocked,
                when {
                    blocked -> "与 Windows 核心系统库同名，已拦截覆盖。"
                    mismatch && dllArchitecture == PeArchitecture.UNKNOWN -> "无法核对代理库架构，已停用自动覆盖。"
                    mismatch -> "与主程序架构不匹配（$dllArchitecture / $peArchitecture），已停用自动覆盖。"
                    safe -> "命中常见代理 DLL 白名单，可启用同目录覆盖。"
                    else -> "不是已知代理 DLL，不自动覆盖。"
                },
                peArchitecture = dllArchitecture,
            )
        }
        .sortedWith(compareBy({ it.dllBaseName }, { it.fileName }))
        .toList()

    fun buildWineDllOverrides(
        candidates: List<HookDllCandidate>,
        disabledBaseNames: Set<String> = emptySet(),
        extraOverrides: Map<String, String> = emptyMap()
    ): String {
        val disabled = disabledBaseNames.mapTo(hashSetOf()) { baseName(normalize(it)) }
        val overrides = sortedMapOf<String, String>()
        candidates.forEach { candidate ->
            val name = normalize(candidate.dllBaseName)
            if (candidate.safeToAutoOverride && !candidate.blockedAsCoreSystem &&
                name in SAFE_PROXY_WHITELIST && !isCore(name) && baseName(name) !in disabled
            ) overrides[name] = "n,b"
        }
        for ((key, input) in extraOverrides.toSortedMap()) {
            val name = normalize(key)
            val unstarred = name.removePrefix("*")
            val mode = input.split(',').joinToString(",") { it.trim().lowercase(Locale.ROOT) }
            val managedDisable = mode == "d" && key.trim().lowercase(Locale.ROOT) in MANAGED_HELPERS
            if (DLL_NAME.matches(unstarred) && !isCore(name) && baseName(name) !in disabled &&
                (mode.isEmpty() || MODE.matches(mode) || managedDisable)
            ) overrides[name] = mode
        }
        return overrides.entries.joinToString(";") { (name, value) -> "$name=$value" }
    }

    private fun isCore(name: String): Boolean {
        val base = baseName(name)
        return base in CORE_SYSTEM_BLACKLIST || base.startsWith("api-ms-win-") || base.startsWith("ext-ms-win-")
    }

    private fun baseName(name: String) = name.trimStart('*')
    private val MANAGED_HELPERS = setOf("winedbg.exe", "winemenubuilder.exe", "conhost.exe", "tabtip.exe")
    private fun normalize(name: String) = name.trim().lowercase(Locale.ROOT).removeSuffix(".dll")
    private val DLL_NAME = Regex("[a-z0-9_][a-z0-9_.+-]*")
    private val MODE = Regex("(?:n|native|b|builtin)(?:,(?:n|native|b|builtin))?")
}
