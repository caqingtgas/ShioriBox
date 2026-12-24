package io.github.caqingtgas.shioribox.core.manifest

import kotlinx.serialization.Serializable

@Serializable
enum class RuntimeComponentType {
    IMAGEFS, WINE_PROTON, BOX64, WOWBOX64, FEXCORE, FONT_CJK, LAV_FILTERS, GRAPHICS_WRAPPER, DXVK, CNC_DDRAW, TURNIP, DIRECTX9
}

@Serializable
data class RuntimeComponentSpec(
    val id: String,
    val type: RuntimeComponentType,
    val displayNameZh: String,
    val version: String,
    val requiredForMvp: Boolean,
    val urls: List<String>,
    val expectedSha256: String?,
    val approxSizeBytes: Long,
    val licenseSpdx: String,
    val archiveFormat: String
)
