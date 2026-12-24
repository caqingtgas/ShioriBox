package io.github.caqingtgas.shioribox.core.dll

import io.github.caqingtgas.shioribox.core.model.PeArchitecture
import io.github.caqingtgas.shioribox.core.pe.PeInspector
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.util.Locale

enum class DirectX9TargetArch { X86_32, X86_64 }

data class ValidatedDirectX9Dll(
    val normalizedFileName: String,
    val dllBaseName: String,
    val targetArch: DirectX9TargetArch,
)

object DirectX9DllValidator {
    const val MAX_SINGLE_DLL_BYTES: Long = 32L * 1024 * 1024
    private const val MIN_SINGLE_DLL_BYTES: Long = 128L
    private const val WINE_STUB_SCAN_BYTES: Int = 1024
    private val WHITELIST_PATTERN = Regex("""^(?:d3dx9|d3dcompiler)_[0-9]{2}\.dll$""", RegexOption.IGNORE_CASE)

    fun isWhitelistedDllName(fileName: String): Boolean {
        if ('/' in fileName || '\\' in fileName || ':' in fileName || '\u0000' in fileName ||
            '\r' in fileName || '\n' in fileName || ".." in fileName
        ) {
            return false
        }
        val trimmed = fileName.trim()
        return trimmed.isNotEmpty() && WHITELIST_PATTERN.matches(trimmed)
    }

    fun normalizedBaseName(fileName: String): String? {
        if (!isWhitelistedDllName(fileName)) return null
        return fileName.trim().lowercase(Locale.ROOT).removeSuffix(".dll")
    }

    fun isWineBuiltinPe(file: File): Boolean = runCatching {
        val path = file.toPath()
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) return@runCatching false
        val buffer = ByteArray(WINE_STUB_SCAN_BYTES)
        var totalRead = 0
        Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS).use { input ->
            while (totalRead < buffer.size) {
                val read = input.read(buffer, totalRead, buffer.size - totalRead)
                if (read <= 0) break
                totalRead += read
            }
        }
        if (totalRead <= 0) return@runCatching false
        val headerAscii = String(buffer, 0, totalRead, Charsets.US_ASCII)
        headerAscii.contains("Wine builtin DLL", ignoreCase = true) ||
            headerAscii.contains("Wine placeholder DLL", ignoreCase = true)
    }.getOrDefault(false)

    private const val IMAGE_FILE_DLL: Int = 0x2000

    private fun hasDllCharacteristic(file: File): Boolean = runCatching {
        val path = file.toPath()
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) return@runCatching false
        java.io.RandomAccessFile(file, "r").use { raf ->
            if (raf.length() < 128L) return@use false
            val dos = ByteArray(64)
            raf.readFully(dos)
            val mz = (dos[0].toInt() and 0xff) or ((dos[1].toInt() and 0xff) shl 8)
            if (mz != 0x5a4d) return@use false
            val peOffset = (dos[0x3c].toInt() and 0xff).toLong() or
                ((dos[0x3d].toInt() and 0xff).toLong() shl 8) or
                ((dos[0x3e].toInt() and 0xff).toLong() shl 16) or
                ((dos[0x3f].toInt() and 0xff).toLong() shl 24)
            if (peOffset < 64L || peOffset + 24L > raf.length()) return@use false
            raf.seek(peOffset)
            val coff = ByteArray(24)
            raf.readFully(coff)
            val peSig = (coff[0].toInt() and 0xff).toLong() or
                ((coff[1].toInt() and 0xff).toLong() shl 8) or
                ((coff[2].toInt() and 0xff).toLong() shl 16) or
                ((coff[3].toInt() and 0xff).toLong() shl 24)
            if (peSig != 0x4550L) return@use false
            val characteristics = (coff[22].toInt() and 0xff) or ((coff[23].toInt() and 0xff) shl 8)
            (characteristics and IMAGE_FILE_DLL) != 0
        }
    }.getOrDefault(false)

    fun validateNativeDll(file: File, expectedFileName: String = file.name): ValidatedDirectX9Dll? {
        if (!isWhitelistedDllName(expectedFileName)) return null
        val normalizedFileName = expectedFileName.trim().lowercase(Locale.ROOT)
        val dllBaseName = normalizedFileName.removeSuffix(".dll")
        val validRegularSize = runCatching {
            Files.isRegularFile(file.toPath(), LinkOption.NOFOLLOW_LINKS) &&
                file.length() in MIN_SINGLE_DLL_BYTES..MAX_SINGLE_DLL_BYTES
        }.getOrDefault(false)
        if (!validRegularSize) return null
        if (isWineBuiltinPe(file)) return null
        if (!hasDllCharacteristic(file)) return null
        val pe = PeInspector.inspect(file)
        if (!pe.isValidPe) return null
        val targetArch = when (pe.architecture) {
            PeArchitecture.X86_32 -> DirectX9TargetArch.X86_32
            PeArchitecture.X86_64 -> DirectX9TargetArch.X86_64
            PeArchitecture.ARM64, PeArchitecture.UNKNOWN -> return null
        }
        return ValidatedDirectX9Dll(
            normalizedFileName = normalizedFileName,
            dllBaseName = dllBaseName,
            targetArch = targetArch,
        )
    }
}
