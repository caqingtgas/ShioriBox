package io.github.caqingtgas.shioribox.core.manifest

import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.Locale

object Sha256Verifier {
    private const val ALPHABET = "0123456789abcdef"
    private val hex64 = Regex("[0-9a-fA-F]{64}")

    fun sha256Hex(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().buffered().use { input ->
            val bytes = ByteArray(64 * 1024)
            while (true) {
                val count = input.read(bytes)
                if (count < 0) break
                digest.update(bytes, 0, count)
            }
        }
        return hex(digest.digest())
    }

    fun sha256Hex(bytes: ByteArray): String = hex(MessageDigest.getInstance("SHA-256").digest(bytes))

    fun verify(file: File, expectedSha256: String): Boolean {
        val expected = expectedSha256.trim()
        if (!hex64.matches(expected) || !file.isFile) return false
        return try {
            MessageDigest.isEqual(
                sha256Hex(file).toByteArray(Charsets.US_ASCII),
                expected.lowercase(Locale.ROOT).toByteArray(Charsets.US_ASCII)
            )
        } catch (_: IOException) {
            false
        } catch (_: SecurityException) {
            false
        }
    }

    private fun hex(bytes: ByteArray): String = buildString(bytes.size * 2) {
        for (b in bytes) {
            val n = b.toInt() and 0xff
            append(ALPHABET[n shr 4])
            append(ALPHABET[n and 15])
        }
    }
}
