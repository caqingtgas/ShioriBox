package io.github.caqingtgas.shioribox.core

import io.github.caqingtgas.shioribox.core.manifest.RuntimeCatalog
import io.github.caqingtgas.shioribox.core.manifest.RuntimeComponentType
import io.github.caqingtgas.shioribox.core.manifest.Sha256Verifier
import java.nio.file.Path
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class RuntimeCatalogTest {
    @TempDir lateinit var temp: Path

    @Test
    fun catalogIdsMatchOfflinePackAndRendererPresets() {
        val catalog = RuntimeCatalog.defaultComponents()
        assertEquals(14, catalog.size)
        assertEquals(14, catalog.map { it.id }.toSet().size)
        val required = catalog.filter { it.requiredForMvp }.map { it.id }.toSet()
        assertEquals(
            setOf(
                "bionic-imagefs",
                "proton-10.0-4-x86_64",
                "box64-0.4.4",
                "noto-sans-cjk",
                "lavfilters-0.79.2-x86",
                "vulkan-wrapper",
                "mesa-zink-gl",
            ),
            required,
        )
        val imagefs = catalog.single { it.type == RuntimeComponentType.IMAGEFS }
        assertEquals("split-tar-zst", imagefs.archiveFormat)
        assertTrue(imagefs.urls[0].endsWith(".00") && imagefs.urls[1].endsWith(".01"))
        val fexCore = catalog.single { it.type == RuntimeComponentType.FEXCORE }
        assertEquals("fexcore-2605", fexCore.id)
        assertFalse(fexCore.requiredForMvp)
        assertEquals("proton-wine-11.0-7-arm64ec", catalog[catalog.indexOf(fexCore) - 1].id)
        assertTrue(catalog.all { it.expectedSha256?.matches(Regex("[a-f0-9]{64}")) == true && it.urls.isNotEmpty() })

        // Optional DirectX 9.0c entry: strictly optional, pinned official Microsoft CDN URL, proprietary license.
        val dx9 = catalog.single { it.type == RuntimeComponentType.DIRECTX9 }
        assertEquals("directx9-jun2010", dx9.id)
        assertFalse(dx9.requiredForMvp)
        assertEquals(1, dx9.urls.size)
        assertTrue(dx9.urls.single().startsWith("https://download.microsoft.com/"))
        assertEquals("053f76dcbb28802e23341b6a787e3b0791c0fa5c8d4d011b1044172dbf89c73b", dx9.expectedSha256)
        assertEquals(100_275_120L, dx9.approxSizeBytes)
        assertEquals("Proprietary (Microsoft)", dx9.licenseSpdx)
        assertEquals("dx9-redist-exe", dx9.archiveFormat)

        // All other 13 open-source components stay strictly free of microsoft.com URLs and proprietary licenses.
        val openSource = catalog.filter { it.type != RuntimeComponentType.DIRECTX9 }
        assertEquals(13, openSource.size)
        assertTrue(openSource.flatMap { it.urls }.all { it.startsWith("https://") && "microsoft.com" !in it })
        assertTrue(openSource.none { "Proprietary" in it.licenseSpdx })
        assertEquals(setOf("dxvk-1.11.1-sarek", "dxvk-2.4.1"), catalog.filter { it.type == RuntimeComponentType.DXVK }.map { it.id }.toSet())
    }

    @Test
    fun sha256MatchesKnownAnswerAndRejectsBadOrMissingFile() {
        val bytes = "abc".toByteArray()
        val file = temp.resolve("fixture.bin").toFile().apply { writeBytes(bytes) }
        val digest = "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"
        assertEquals(digest, Sha256Verifier.sha256Hex(bytes))
        assertEquals(digest, Sha256Verifier.sha256Hex(file))
        assertTrue(Sha256Verifier.verify(file, digest.uppercase()))
        assertFalse(Sha256Verifier.verify(file, ""))
        assertFalse(Sha256Verifier.verify(file, "0".repeat(64)))
        assertFalse(Sha256Verifier.verify(temp.resolve("missing").toFile(), digest))
        file.appendText("x")
        assertFalse(Sha256Verifier.verify(file, digest))
    }
}
