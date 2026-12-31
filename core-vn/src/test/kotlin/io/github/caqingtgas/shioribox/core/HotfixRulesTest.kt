package io.github.caqingtgas.shioribox.core

import io.github.caqingtgas.shioribox.core.doctor.CrashContext
import io.github.caqingtgas.shioribox.core.doctor.CrashDoctorEngine
import io.github.caqingtgas.shioribox.core.doctor.DiagnosisSeverity
import io.github.caqingtgas.shioribox.core.doctor.RepairActionType
import io.github.caqingtgas.shioribox.core.engine.AdrenoPresetRouter
import io.github.caqingtgas.shioribox.core.engine.EngineFingerprinter
import io.github.caqingtgas.shioribox.core.manifest.RuntimeCatalog
import io.github.caqingtgas.shioribox.core.manifest.RuntimeComponentType
import io.github.caqingtgas.shioribox.core.manifest.Sha256Verifier
import io.github.caqingtgas.shioribox.core.model.AdrenoGeneration
import io.github.caqingtgas.shioribox.core.model.EngineMatch
import io.github.caqingtgas.shioribox.core.model.GameLocale
import io.github.caqingtgas.shioribox.core.model.PeArchitecture
import io.github.caqingtgas.shioribox.core.model.PeInspectionResult
import io.github.caqingtgas.shioribox.core.model.RendererBackend
import io.github.caqingtgas.shioribox.core.model.WineRuntimeMode
import io.github.caqingtgas.shioribox.core.pe.PeInspector
import io.github.caqingtgas.shioribox.core.rules.HotfixCrashDoctorRule
import io.github.caqingtgas.shioribox.core.rules.HotfixEngineFingerprint
import io.github.caqingtgas.shioribox.core.rules.HotfixLaunchEnvPolicy
import io.github.caqingtgas.shioribox.core.rules.HotfixPresetRule
import io.github.caqingtgas.shioribox.core.rules.HotfixRulesBundle
import io.github.caqingtgas.shioribox.core.rules.HotfixRulesConstants
import io.github.caqingtgas.shioribox.core.rules.HotfixRulesHolder
import io.github.caqingtgas.shioribox.core.rules.HotfixRulesStore
import io.github.caqingtgas.shioribox.core.rules.HotfixRulesVerifier
import io.github.caqingtgas.shioribox.core.rules.HotfixRuntimeComponentOverride
import io.github.caqingtgas.shioribox.core.rules.RulesVerifyResult
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Path
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.util.Base64
import kotlinx.serialization.json.Json
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class HotfixRulesTest {
    @TempDir lateinit var temp: Path

    private val json = Json {
        encodeDefaults = true
        ignoreUnknownKeys = true
    }

    @BeforeEach
    fun clearHolderBefore() {
        HotfixRulesHolder.update(null)
    }

    @AfterEach
    fun clearHolderAfter() {
        HotfixRulesHolder.update(null)
    }

    @Test
    fun verifiesDynamicP256SignatureAndRejectsTamperingAndOversizedPayloads() {
        val keyPair = generateP256KeyPair()
        val otherKeyPair = generateP256KeyPair()
        val pubB64 = spkiBase64(keyPair)

        val bundle = sampleValidBundle(rulesVersion = HotfixRulesConstants.BUILTIN_RULES_VERSION + 1)
        val rawBytes = json.encodeToString(HotfixRulesBundle.serializer(), bundle).toByteArray(Charsets.UTF_8)
        val validSig = signP256Base64(rawBytes, keyPair)

        assertTrue(HotfixRulesVerifier.verifySignature(rawBytes, validSig, pubB64))
        assertTrue(HotfixRulesVerifier.verifySignature(rawBytes, "  $validSig\n", pubB64))

        val parsed = HotfixRulesVerifier.parseAndValidate(
            rawJsonBytes = rawBytes,
            signatureBase64 = validSig,
            appVersionCode = 21,
            publicKeySpkiBase64 = pubB64,
        )
        assertTrue(parsed is RulesVerifyResult.Valid)
        assertEquals(bundle, (parsed as RulesVerifyResult.Valid).bundle)

        // Single-byte tampering must fail signature verification.
        val tampered = rawBytes.copyOf()
        tampered[tampered.size / 2] = (tampered[tampered.size / 2].toInt() xor 0x01).toByte()
        assertFalse(HotfixRulesVerifier.verifySignature(tampered, validSig, pubB64))
        assertTrue(
            HotfixRulesVerifier.parseAndValidate(tampered, validSig, appVersionCode = 21, publicKeySpkiBase64 = pubB64)
                is RulesVerifyResult.Rejected,
        )

        // Signature from a different key pair must be rejected.
        val wrongKeySig = signP256Base64(rawBytes, otherKeyPair)
        assertFalse(HotfixRulesVerifier.verifySignature(rawBytes, wrongKeySig, pubB64))

        // Truncated or malformed Base64 must fail cleanly without throwing.
        assertFalse(HotfixRulesVerifier.verifySignature(rawBytes, validSig.dropLast(6), pubB64))
        assertFalse(HotfixRulesVerifier.verifySignature(rawBytes, "!!!not-base64!!!", pubB64))
        assertFalse(HotfixRulesVerifier.verifySignature(rawBytes, "", pubB64))
        assertFalse(HotfixRulesVerifier.verifySignature(rawBytes, validSig, "invalid-key"))

        // Empty payload and payload > 512 KiB must be rejected before JSON parsing.
        assertTrue(
            HotfixRulesVerifier.parseAndValidate(ByteArray(0), validSig, appVersionCode = 21, publicKeySpkiBase64 = pubB64)
                is RulesVerifyResult.Rejected,
        )
        val oversized = ByteArray(HotfixRulesConstants.MAX_BUNDLE_BYTES + 1) { ' '.code.toByte() }
        val oversizedSig = signP256Base64(oversized, keyPair)
        assertTrue(
            HotfixRulesVerifier.parseAndValidate(oversized, oversizedSig, appVersionCode = 21, publicKeySpkiBase64 = pubB64)
                is RulesVerifyResult.Rejected,
        )
    }

    @Test
    fun verifiesRealRepositoryRulesBundleWithPinnedPublicKey() {
        val rulesDir = locateRepositoryRulesV1Dir()
        val bundleFile = File(rulesDir, "rules-bundle.json")
        val sigFile = File(rulesDir, "rules-bundle.json.sig")
        assertTrue(bundleFile.isFile, "Expected rules-bundle.json at ${bundleFile.path}")
        assertTrue(sigFile.isFile, "Expected rules-bundle.json.sig at ${sigFile.path}")

        val rawBytes = bundleFile.readBytes()
        val sigB64 = sigFile.readText(Charsets.UTF_8)

        assertTrue(HotfixRulesVerifier.verifySignature(rawBytes, sigB64))

        assertEquals(2026122602L, HotfixRulesConstants.BUILTIN_RULES_VERSION)
        for (version in listOf(21, 24, 25, 28, 29)) {
            assertTrue(HotfixRulesVerifier.parseAndValidate(rawBytes, sigB64, version) is RulesVerifyResult.Valid)
        }
        assertTrue(HotfixRulesVerifier.parseAndValidate(rawBytes, sigB64, 30) is RulesVerifyResult.Rejected)

        val validV044 = HotfixRulesVerifier.parseAndValidate(rawBytes, sigB64, 29)
        assertTrue(validV044 is RulesVerifyResult.Valid)
        val parsed = (validV044 as RulesVerifyResult.Valid).bundle
        assertEquals(2026123101L, parsed.rulesVersion)
        assertEquals(HotfixRulesConstants.SUPPORTED_SCHEMA_VERSION, parsed.schemaVersion)
        assertEquals(21, parsed.minAppVersionCode)
        assertEquals(29, parsed.maxAppVersionCode)
        assertTrue(parsed.presetRules.isEmpty())
        assertEquals(1, parsed.launchEnvPolicies.size)
        val policy = parsed.launchEnvPolicies.single()
        assertEquals("adreno8xx-systemnnn-wined3d-no3d", policy.policyId)
        assertEquals(listOf(RendererBackend.WINED3D), policy.renderers)
        assertEquals(true, policy.useArm64Ec)
        assertEquals(listOf("systemnnn"), policy.engineIds)
        assertEquals(listOf(AdrenoGeneration.ADRENO_8XX), policy.gpuGenerations)
        assertEquals(listOf(PeArchitecture.X86_32), policy.peArchitectures)
        assertEquals(29, policy.minAppVersionCode)
        assertEquals(29, policy.maxAppVersionCode)
        assertEquals(
            "csmt=0x3,strict_shader_math=0x1,VideoMemorySize=2048,VideoPciVendorID=0x10de,VideoPciDeviceID=0x06c0,renderer=no3d",
            policy.setEnv["WINE_D3D_CONFIG"],
        )
        assertTrue(policy.unsetEnv.isEmpty())

        // Rule-level app version filtering keeps v0.4.3 (28) untouched while activating on v0.4.4 (29).
        val dirV043 = java.nio.file.Files.createTempDirectory("shioribox-rules-28").toFile()
        val dirV044 = java.nio.file.Files.createTempDirectory("shioribox-rules-29").toFile()
        try {
            val applied28 = HotfixRulesStore(dirV043, appVersionCode = 28).applyVerifiedBundle(rawBytes, sigB64)
            assertTrue(applied28 is RulesVerifyResult.Valid)
            assertTrue((applied28 as RulesVerifyResult.Valid).bundle.launchEnvPolicies.isEmpty())
            val applied29 = HotfixRulesStore(dirV044, appVersionCode = 29).applyVerifiedBundle(rawBytes, sigB64)
            assertTrue(applied29 is RulesVerifyResult.Valid)
            assertEquals(listOf("adreno8xx-systemnnn-wined3d-no3d"), (applied29 as RulesVerifyResult.Valid).bundle.launchEnvPolicies.map { it.policyId })
        } finally {
            dirV043.deleteRecursively()
            dirV044.deleteRecursively()
        }

        // Preserve v0.3.3 (24) compatibility against the legacy builtin baseline as well.
        val historical = HotfixRulesVerifier.parseAndValidate(rawBytes, sigB64, 24, builtinBaselineVersion = 2026122501L)
        assertTrue(historical is RulesVerifyResult.Valid)

        val systemNnnD3d9Preset = AdrenoPresetRouter.recommendPreset(
            engine = EngineMatch("systemnnn", "SystemNNN", 80, emptyList(), GameLocale.JA_JP, RendererBackend.CNC_DDRAW),
            pe = PeInspectionResult(isValidPe = true, architecture = PeArchitecture.X86_32, usesDirectDraw = false, usesDirect3d9 = true, usesDirect3d11 = false),
            gpuRenderer = "Adreno (TM) 740",
            hotfixRules = parsed,
        )
        assertEquals(RendererBackend.DXVK_SAREK, systemNnnD3d9Preset.renderer)

        // BOX64_NODYNAREC strict hex range whitelist & BOX64_NODYNAREC_DELAY forbidden lock.
        assertTrue(HotfixRulesVerifier.isAllowedHotfixEnvMutation("BOX64_NODYNAREC", "0x401000-0x402000"))
        assertTrue(HotfixRulesVerifier.isAllowedHotfixEnvMutation("BOX64_NODYNAREC", "0x400000-0x410000"))
        assertTrue(HotfixRulesVerifier.isAllowedHotfixEnvMutation("BOX64_NODYNAREC", null))
        assertFalse(HotfixRulesVerifier.isAllowedHotfixEnvMutation("BOX64_NODYNAREC", "0x0-0x1000"))
        assertFalse(HotfixRulesVerifier.isAllowedHotfixEnvMutation("BOX64_NODYNAREC", "0x402000-0x401000"))
        assertFalse(HotfixRulesVerifier.isAllowedHotfixEnvMutation("BOX64_NODYNAREC", "0x401000-0x401000"))
        assertFalse(HotfixRulesVerifier.isAllowedHotfixEnvMutation("BOX64_NODYNAREC", "0x400000-0x4400000"))
        assertFalse(HotfixRulesVerifier.isAllowedHotfixEnvMutation("BOX64_NODYNAREC", "401000-402000"))
        assertFalse(HotfixRulesVerifier.isAllowedHotfixEnvMutation("BOX64_NODYNAREC", "0x401000-0x402000;echo"))
        assertFalse(HotfixRulesVerifier.isAllowedHotfixEnvMutation("BOX64_NODYNAREC_DELAY", "1"))
        assertFalse(HotfixRulesVerifier.isAllowedHotfixEnvMutation("BOX64_NODYNAREC_DELAY", null))

        val dxvkAllocFindings = CrashDoctorEngine.diagnose(
            logText = "[22:45:37.791] err:   DxvkMemoryAllocator: Memory allocation failed\n[22:45:37.802] terminate called after throwing an instance of 'dxvk::DxvkError'",
            context = CrashContext(
                exitCode = 137,
                runDurationMs = 17_000L,
                activeLocale = GameLocale.ZH_CN,
                wineRuntime = WineRuntimeMode.WOW64_BOX64,
                renderer = RendererBackend.DXVK_MODERN,
                videoSafeMode = false,
            ),
            hotfixRules = parsed,
        )
        assertEquals(listOf("dxvk-memory-alloc-failed"), dxvkAllocFindings.map { it.ruleId })

        // App version below minAppVersionCode must be rejected even with a valid signature.
        val tooOldApp = HotfixRulesVerifier.parseAndValidate(
            rawJsonBytes = rawBytes,
            signatureBase64 = sigB64,
            appVersionCode = 20,
            builtinBaselineVersion = 2026122501L,
        )
        assertTrue(tooOldApp is RulesVerifyResult.Rejected)
    }

    @Test
    fun enforcesVersionGatingAntiDowngradeAndBlocklist() {
        val base = sampleValidBundle(
            rulesVersion = HotfixRulesConstants.BUILTIN_RULES_VERSION + 10,
            minAppVersionCode = 21,
            maxAppVersionCode = 30,
        )
        assertNull(HotfixRulesVerifier.validateBundleSemantics(base, appVersionCode = 21))
        assertNull(HotfixRulesVerifier.validateBundleSemantics(base, appVersionCode = 30))

        // Unsupported schemaVersion.
        assertNotNull(HotfixRulesVerifier.validateBundleSemantics(base.copy(schemaVersion = 0), appVersionCode = 25))
        assertNotNull(HotfixRulesVerifier.validateBundleSemantics(base.copy(schemaVersion = 2), appVersionCode = 25))

        // App version bounds.
        assertNotNull(HotfixRulesVerifier.validateBundleSemantics(base, appVersionCode = 20))
        assertNotNull(HotfixRulesVerifier.validateBundleSemantics(base, appVersionCode = 31))
        assertNotNull(
            HotfixRulesVerifier.validateBundleSemantics(
                base.copy(minAppVersionCode = 25, maxAppVersionCode = 24),
                appVersionCode = 25,
            ),
        )

        // Anti-downgrade against builtin baseline and currently active version.
        assertNotNull(
            HotfixRulesVerifier.validateBundleSemantics(
                base.copy(rulesVersion = HotfixRulesConstants.BUILTIN_RULES_VERSION - 1),
                appVersionCode = 25,
            ),
        )
        assertNotNull(
            HotfixRulesVerifier.validateBundleSemantics(
                base,
                appVersionCode = 25,
                currentActiveRulesVersion = base.rulesVersion + 1,
            ),
        )

        // Blocked/quarantined versions.
        assertNotNull(
            HotfixRulesVerifier.validateBundleSemantics(
                base,
                appVersionCode = 25,
                blockedVersions = setOf(base.rulesVersion),
            ),
        )
    }

    @Test
    fun enforcesSecurityAllowlistsAndDenylists() {
        // Forbidden D4-D6 environment variables and unlisted keys.
        for (forbidden in HotfixRulesConstants.FORBIDDEN_ENV_KEYS) {
            assertFalse(HotfixRulesVerifier.isAllowedHotfixEnvMutation(forbidden, "1"), forbidden)
            assertFalse(HotfixRulesVerifier.isAllowedHotfixEnvMutation(forbidden, null), "unset $forbidden")
        }
        assertFalse(HotfixRulesVerifier.isAllowedHotfixEnvMutation("BOX64_LOG", "1"))
        assertFalse(HotfixRulesVerifier.isAllowedHotfixEnvMutation("WRAPPER_DISABLE_PLACED", "1"))
        assertFalse(HotfixRulesVerifier.isAllowedHotfixEnvMutation("WRAPPER_DISABLE_PLACED", null))
        assertFalse(HotfixRulesVerifier.isAllowedHotfixEnvMutation("ZINK_", "1"))
        assertFalse(HotfixRulesVerifier.isAllowedHotfixEnvMutation("zink_debug", "compact"))
        assertFalse(HotfixRulesVerifier.isAllowedHotfixEnvMutation("ZINK_DEBUG", "compact\nLD_PRELOAD=/evil.so"))
        assertFalse(HotfixRulesVerifier.isAllowedHotfixEnvMutation("ZINK_DEBUG", "a".repeat(513)))

        // Allowed prefixes and exact keys.
        assertTrue(HotfixRulesVerifier.isAllowedHotfixEnvMutation("ZINK_DESCRIPTORS", "lazy"))
        assertTrue(HotfixRulesVerifier.isAllowedHotfixEnvMutation("MESA_SHADER_CACHE_MAX_SIZE", "512MB"))
        assertTrue(HotfixRulesVerifier.isAllowedHotfixEnvMutation("DXVK_HUD", "fps"))
        assertTrue(HotfixRulesVerifier.isAllowedHotfixEnvMutation("BOX64_DYNAREC_STRONGMEM", "2"))
        assertTrue(HotfixRulesVerifier.isAllowedHotfixEnvMutation("FEX_TSOENABLED", "1"))
        assertTrue(HotfixRulesVerifier.isAllowedHotfixEnvMutation("PROTON_NO_ESYNC", "1"))
        assertTrue(HotfixRulesVerifier.isAllowedHotfixEnvMutation("WINE_D3D_CONFIG", "renderer=gl"))
        assertTrue(HotfixRulesVerifier.isAllowedHotfixEnvMutation("BOX64_MMAP32", "0"))
        assertTrue(HotfixRulesVerifier.isAllowedHotfixEnvMutation("DXVK_HUD", null))

        // D7: diagnostic logging must retain both info and error.
        assertFalse(HotfixRulesVerifier.isAllowedHotfixEnvMutation("WRAPPER_LOG_LEVEL", null))
        assertTrue(HotfixRulesVerifier.isAllowedHotfixEnvMutation("WRAPPER_LOG_LEVEL", "info,error"))
        assertTrue(HotfixRulesVerifier.isAllowedHotfixEnvMutation("WRAPPER_LOG_LEVEL", "info,error,shader,validation,bcn"))
        assertFalse(HotfixRulesVerifier.isAllowedHotfixEnvMutation("WRAPPER_LOG_LEVEL", "debug"))
        assertFalse(HotfixRulesVerifier.isAllowedHotfixEnvMutation("WRAPPER_LOG_LEVEL", "info,debug"))
        assertFalse(HotfixRulesVerifier.isAllowedHotfixEnvMutation("WRAPPER_LOG_LEVEL", ""))

        // cnc-ddraw constraints.
        assertTrue(HotfixRulesVerifier.isValidCncDdrawEntry("savesettings", "0"))
        assertFalse(HotfixRulesVerifier.isValidCncDdrawEntry("savesettings", "1"))
        assertFalse(HotfixRulesVerifier.isValidCncDdrawEntry("renderer", "gdi\n[evil]"))
        assertFalse(HotfixRulesVerifier.isValidCncDdrawEntry("shader", "../evil.glsl"))
        assertFalse(HotfixRulesVerifier.isValidCncDdrawEntry("shader", "a/b"))
        assertFalse(HotfixRulesVerifier.isValidCncDdrawEntry("BadKey", "1"))
        assertTrue(HotfixRulesVerifier.isValidCncDdrawSectionName("game.exe"))
        assertFalse(HotfixRulesVerifier.isValidCncDdrawSectionName("[evil]"))
        assertFalse(HotfixRulesVerifier.isValidCncDdrawSectionName("../escape"))
        assertFalse(HotfixRulesVerifier.isValidCncDdrawSectionName("a/b"))

        // Bundle-level semantic checks for runtimeCatalogOverrides, fingerprints, env policies, cnc-ddraw, doctor rules.
        val validBase = sampleValidBundle(rulesVersion = HotfixRulesConstants.BUILTIN_RULES_VERSION)
        val validSha = "a".repeat(64)

        // DIRECTX9 non-Microsoft URL and requiredForMvp=true must be rejected.
        assertNotNull(
            HotfixRulesVerifier.validateBundleSemantics(
                validBase.copy(
                    runtimeCatalogOverrides = listOf(
                        HotfixRuntimeComponentOverride(
                            id = "directx9-jun2010",
                            urls = listOf("https://example.org/directx_Jun2010_redist.exe"),
                        ),
                    ),
                ),
                appVersionCode = 21,
            ),
        )
        assertNotNull(
            HotfixRulesVerifier.validateBundleSemantics(
                validBase.copy(
                    runtimeCatalogOverrides = listOf(
                        HotfixRuntimeComponentOverride(
                            id = "directx9-jun2010",
                            requiredForMvp = true,
                        ),
                    ),
                ),
                appVersionCode = 21,
            ),
        )
        // Valid DIRECTX9 Microsoft CDN override must pass.
        assertNull(
            HotfixRulesVerifier.validateBundleSemantics(
                validBase.copy(
                    runtimeCatalogOverrides = listOf(
                        HotfixRuntimeComponentOverride(
                            id = "directx9-jun2010",
                            requiredForMvp = false,
                            urls = listOf("https://download.microsoft.com/download/example/directx_Jun2010_redist.exe"),
                            expectedSha256 = validSha,
                        ),
                    ),
                ),
                appVersionCode = 21,
            ),
        )
        // Non-DIRECTX9 pointing at microsoft.com, HTTP URL, uppercase SHA256, or incomplete new component must be rejected.
        assertNotNull(
            HotfixRulesVerifier.validateBundleSemantics(
                validBase.copy(
                    runtimeCatalogOverrides = listOf(
                        HotfixRuntimeComponentOverride(
                            id = "dxvk-2.4.1",
                            urls = listOf("https://download.microsoft.com/dxvk.tar.gz"),
                        ),
                    ),
                ),
                appVersionCode = 21,
            ),
        )
        assertNotNull(
            HotfixRulesVerifier.validateBundleSemantics(
                validBase.copy(
                    runtimeCatalogOverrides = listOf(
                        HotfixRuntimeComponentOverride(
                            id = "dxvk-2.4.1",
                            urls = listOf("http://example.org/dxvk.tar.gz"),
                        ),
                    ),
                ),
                appVersionCode = 21,
            ),
        )
        assertNotNull(
            HotfixRulesVerifier.validateBundleSemantics(
                validBase.copy(
                    runtimeCatalogOverrides = listOf(
                        HotfixRuntimeComponentOverride(
                            id = "dxvk-2.4.1",
                            expectedSha256 = "A".repeat(64),
                        ),
                    ),
                ),
                appVersionCode = 21,
            ),
        )
        assertNotNull(
            HotfixRulesVerifier.validateBundleSemantics(
                validBase.copy(
                    runtimeCatalogOverrides = listOf(
                        HotfixRuntimeComponentOverride(
                            id = "dxvk-2.5.0",
                            type = RuntimeComponentType.DXVK,
                            displayNameZh = "DXVK 2.5.0",
                        ),
                    ),
                ),
                appVersionCode = 21,
            ),
        )

        // Fingerprint path traversal / leading slash rejection.
        assertNotNull(
            HotfixRulesVerifier.validateBundleSemantics(
                validBase.copy(
                    engineFingerprints = listOf(
                        HotfixEngineFingerprint(id = "bad-fp", title = "Bad", files = listOf("../outside.dat")),
                    ),
                ),
                appVersionCode = 21,
            ),
        )
        assertNotNull(
            HotfixRulesVerifier.validateBundleSemantics(
                validBase.copy(
                    engineFingerprints = listOf(
                        HotfixEngineFingerprint(id = "bad-fp-abs", title = "Bad", dirs = listOf("/etc")),
                    ),
                ),
                appVersionCode = 21,
            ),
        )

        // Env policy containing WRAPPER_LOG_LEVEL=debug must be rejected.
        assertNotNull(
            HotfixRulesVerifier.validateBundleSemantics(
                validBase.copy(
                    launchEnvPolicies = listOf(
                        HotfixLaunchEnvPolicy(
                            policyId = "bad-wrapper",
                            setEnv = mapOf("WRAPPER_LOG_LEVEL" to "debug"),
                        ),
                    ),
                ),
                appVersionCode = 21,
            ),
        )

        // cnc-ddraw savesettings=1 in bundle must be rejected.
        assertNotNull(
            HotfixRulesVerifier.validateBundleSemantics(
                validBase.copy(cncDdrawDefaults = mapOf("savesettings" to "1")),
                appVersionCode = 21,
            ),
        )

        // CrashDoctor rule with no literal substrings must be rejected.
        assertNotNull(
            HotfixRulesVerifier.validateBundleSemantics(
                validBase.copy(
                    crashDoctorRules = listOf(
                        HotfixCrashDoctorRule(
                            ruleId = "empty-match",
                            titleZh = "标题",
                            explanationZh = "说明",
                            actionLabelZh = "导出诊断包",
                            actionType = RepairActionType.EXPORT_DIAGNOSTIC_BUNDLE,
                        ),
                    ),
                ),
                appVersionCode = 21,
            ),
        )
    }

    @Test
    fun storePersistsAtomicallyDetectsDiskTamperingQuarantinesCrashLoopsAndResets() {
        val keyPair = generateP256KeyPair()
        val pubB64 = spkiBase64(keyPair)
        val rulesDir = temp.resolve("rules-store").toFile()
        val store = HotfixRulesStore(rulesDir, appVersionCode = 21, publicKeySpkiBase64 = pubB64)

        // Initial empty state.
        val initial = store.loadState()
        assertNull(initial.activeBundle)
        assertEquals(0L, initial.lastCheckEpochMs)
        assertNull(initial.lastEtag)

        // Apply valid bundle v1.
        val v1Version = HotfixRulesConstants.BUILTIN_RULES_VERSION + 1
        val v1Bundle = sampleValidBundle(rulesVersion = v1Version, maxAppVersionCode = 25)
        val v1Bytes = json.encodeToString(HotfixRulesBundle.serializer(), v1Bundle).toByteArray(Charsets.UTF_8)
        val v1Sig = signP256Base64(v1Bytes, keyPair)

        val applyRes = store.applyVerifiedBundle(v1Bytes, v1Sig, etag = "\"etag-v1\"", nowEpochMs = 1_000L)
        assertTrue(applyRes is RulesVerifyResult.Valid)
        val loaded = store.loadState()
        assertEquals(v1Bundle, loaded.activeBundle)
        assertEquals("\"etag-v1\"", loaded.lastEtag)
        assertEquals(1_000L, loaded.lastCheckEpochMs)
        assertNull(loaded.lastErrorZh)
        val activeFile = File(rulesDir, "rules_state.json")
        assertEquals(listOf(activeFile), rulesDir.listFiles()!!.toList())
        assertEquals(Sha256Verifier.sha256Hex(v1Bytes), loaded.activeDigest)
        assertTrue(activeFile.readText().contains(Base64.getEncoder().encodeToString(v1Bytes)))
        assertTrue(activeFile.readText().contains(v1Sig))

        // Rejected update must record lastErrorZh without disturbing existing valid active bundle.
        val badRes = store.applyVerifiedBundle(v1Bytes, "bad-signature", etag = "\"etag-bad\"", nowEpochMs = 2_000L)
        assertTrue(badRes is RulesVerifyResult.Rejected)
        val afterBad = store.loadState()
        assertEquals(v1Bundle, afterBad.activeBundle)
        assertEquals("\"etag-v1\"", afterBad.lastEtag)
        assertEquals(2_000L, afterBad.lastCheckEpochMs)
        assertNotNull(afterBad.lastErrorZh)

        // 304 no-change clears lastErrorZh and updates timestamp.
        store.recordCheckSuccessNoChange(etag = "\"etag-v1-refreshed\"", nowEpochMs = 3_000L)
        val after304 = store.loadState()
        assertEquals("\"etag-v1-refreshed\"", after304.lastEtag)
        assertEquals(3_000L, after304.lastCheckEpochMs)
        assertNull(after304.lastErrorZh)

        // Change only the stored digest to test revalidation of the envelope.
        val originalBytes = activeFile.readBytes()
        val tamperedBytes = activeFile.readText().replace(loaded.activeDigest!!, "f".repeat(64)).toByteArray()
        activeFile.writeBytes(tamperedBytes)
        val afterTamper = store.loadState()
        assertNull(afterTamper.activeBundle)
        assertNotNull(afterTamper.lastErrorZh)

        // Restore untampered file and test crash-loop circuit breaker (2 consecutive crashes).
        activeFile.writeBytes(originalBytes)
        assertEquals(v1Bundle, store.loadState().activeBundle)

        // 1st crash does not quarantine; matching-phase healthy launch resets counter.
        assertNull(store.recordCrash(io.github.caqingtgas.shioribox.core.rules.HotfixHealthPhase.GAME_PREPARE, v1Version))
        assertEquals(v1Bundle, store.loadState().activeBundle)
        store.markPhaseHealthy(io.github.caqingtgas.shioribox.core.rules.HotfixHealthPhase.GAME_PREPARE, v1Version)

        // Crash again after healthy launch: still 1st consecutive crash.
        assertNull(store.recordCrash(io.github.caqingtgas.shioribox.core.rules.HotfixHealthPhase.GAME_PREPARE, v1Version))
        assertEquals(v1Bundle, store.loadState().activeBundle)

        // 2nd consecutive crash triggers quarantine & blocklist.
        val quarantined = store.recordCrash(io.github.caqingtgas.shioribox.core.rules.HotfixHealthPhase.GAME_PREPARE, v1Version)
        assertEquals(v1Version, quarantined)
        assertFalse(File(rulesDir, "active_rules.json").exists())
        assertFalse(File(rulesDir, "active_rules.json.sig").exists())
        assertEquals(listOf(activeFile), rulesDir.listFiles()!!.toList())
        assertFalse(activeFile.readText().contains(v1Sig))

        val quarantinedState = store.loadState()
        assertNull(quarantinedState.activeBundle)
        assertEquals(v1Version, quarantinedState.quarantinedVersion)
        assertTrue(v1Version in quarantinedState.blockedVersions)

        // Re-applying quarantined version must be rejected.
        val reapplyBlocked = store.applyVerifiedBundle(v1Bytes, v1Sig, etag = "\"etag-v1\"", nowEpochMs = 4_000L)
        assertTrue(reapplyBlocked is RulesVerifyResult.Rejected)

        // Applying newer v2 succeeds and clears quarantinedVersion while retaining blockedVersions.
        val v2Version = v1Version + 1
        val v2Bundle = sampleValidBundle(rulesVersion = v2Version)
        val v2Bytes = json.encodeToString(HotfixRulesBundle.serializer(), v2Bundle).toByteArray(Charsets.UTF_8)
        val v2Sig = signP256Base64(v2Bytes, keyPair)
        assertTrue(store.applyVerifiedBundle(v2Bytes, v2Sig, etag = "\"etag-v2\"", nowEpochMs = 5_000L) is RulesVerifyResult.Valid)
        val stateV2 = store.loadState()
        assertEquals(v2Bundle, stateV2.activeBundle)
        assertTrue(v1Version in stateV2.blockedVersions)

        // resetToBuiltin(clearBlockedVersions = false) removes active files & etag but preserves blockedVersions.
        val resetKeepBlocked = store.resetToBuiltin(clearBlockedVersions = false)
        assertNull(resetKeepBlocked.activeBundle)
        assertNull(resetKeepBlocked.lastEtag)
        assertNull(resetKeepBlocked.lastErrorZh)
        assertTrue(v1Version in resetKeepBlocked.blockedVersions)
        assertFalse(File(rulesDir, "active_rules.json").exists())

        // resetToBuiltin(clearBlockedVersions = true) also clears blockedVersions.
        val resetClearAll = store.resetToBuiltin(clearBlockedVersions = true)
        assertTrue(resetClearAll.blockedVersions.isEmpty())
        assertNull(resetClearAll.quarantinedVersion)
        val restarted = HotfixRulesStore(rulesDir, 21, pubB64)
        assertEquals(v2Version, restarted.loadState().disabledThroughVersion)
        assertTrue(restarted.applyVerifiedBundle(v2Bytes, v2Sig) is RulesVerifyResult.Rejected)
        val v3 = json.encodeToString(HotfixRulesBundle.serializer(), sampleValidBundle(v2Version + 1)).toByteArray()
        assertTrue(restarted.applyVerifiedBundle(v3, signP256Base64(v3, keyPair)) is RulesVerifyResult.Valid)
    }

    @Test
    fun restrictsEnvironmentPoliciesByArchitectureVersionAndDiagnosticLevel() {
        val policy = HotfixLaunchEnvPolicy(
            policyId = "sample", setEnv = mapOf("DXVK_HUD" to "fps"),
            peArchitectures = listOf(PeArchitecture.X86_32), minAppVersionCode = 25, maxAppVersionCode = 26,
        )
        fun validate(candidate: HotfixLaunchEnvPolicy) = HotfixRulesVerifier.validateBundleSemantics(
            sampleValidBundle(2026122603L).copy(launchEnvPolicies = listOf(candidate)), 25,
        )
        assertNull(validate(policy))
        assertTrue(policy.matchesTarget(PeArchitecture.X86_32, 25))
        assertTrue(policy.matchesTarget(PeArchitecture.X86_32, 26))
        assertFalse(policy.matchesTarget(PeArchitecture.X86_32, 24))
        assertFalse(policy.matchesTarget(PeArchitecture.X86_32, 27))
        assertFalse(policy.matchesTarget(PeArchitecture.X86_64, 25))
        assertTrue(HotfixLaunchEnvPolicy("any").matchesTarget(PeArchitecture.UNKNOWN, 30))
        assertNotNull(validate(policy.copy(unsetEnv = listOf("DXVK_HUD"))))
        assertNotNull(validate(policy.copy(minAppVersionCode = 0)))
        assertNotNull(validate(policy.copy(maxAppVersionCode = 24)))
        for (key in listOf("WRAPPER_LOG_LEVEL", "WRAPPER_LOG_FILE")) {
            assertNotNull(validate(policy.copy(unsetEnv = listOf(key))))
            assertNotNull(validate(policy.copy(setEnv = mapOf(key to ""))))
        }
        assertNotNull(validate(policy.copy(setEnv = mapOf("WRAPPER_LOG_FILE" to "other.log"))))
        assertNotNull(validate(policy.copy(setEnv = mapOf("WRAPPER_LOG_LEVEL" to "error"))))
        assertNull(validate(policy.copy(setEnv = mapOf("WRAPPER_LOG_LEVEL" to "info,error,validation"))))
    }

    @Test
    fun catalogOverrideRequiresTrustedHostAndPreservesBuiltInComponentIdentity() {
        val base = sampleValidBundle(2026122603L)
        fun validate(change: HotfixRuntimeComponentOverride) = HotfixRulesVerifier.validateBundleSemantics(
            base.copy(runtimeCatalogOverrides = listOf(change)), 25,
        )
        val dxvk = HotfixRuntimeComponentOverride("dxvk-2.4.1")
        for (host in listOf("github.com", "raw.githubusercontent.com", "objects.githubusercontent.com", "downloads.gamenative.app")) {
            assertNull(validate(dxvk.copy(urls = listOf("https://$host/project/release.tar.gz"))))
        }
        for (host in listOf("github.com.example.org", "example.org", "github.com:8443", "github.com@example.org",
            "example.org@github.com", "download.microsoft.com")) {
            assertNotNull(validate(dxvk.copy(urls = listOf("https://$host/artifact"))))
        }
        assertNotNull(validate(dxvk.copy(requiredForMvp = true)))
        assertNotNull(validate(dxvk.copy(type = RuntimeComponentType.FEXCORE)))
        assertNotNull(validate(dxvk.copy(licenseSpdx = "Proprietary")))
        assertNotNull(validate(HotfixRuntimeComponentOverride("noto-sans-cjk", requiredForMvp = false)))
        assertNotNull(validate(HotfixRuntimeComponentOverride("directx9-jun2010", licenseSpdx = "MIT")))
        assertNotNull(validate(HotfixRuntimeComponentOverride("directx9-jun2010", archiveFormat = "zip")))
        assertEquals(RuntimeCatalog.defaultComponents(), RuntimeCatalog.effectiveComponents(
            base.copy(runtimeCatalogOverrides = listOf(dxvk.copy(type = RuntimeComponentType.BOX64))),
        ))
    }

    @Test
    fun signedLegacyPairMigratesOnceAndUpgradeRetiresEvenAnOtherwiseCompatibleRule() {
        val keyPair = generateP256KeyPair()
        val pub = spkiBase64(keyPair)
        val dir = temp.toFile()
        val version = HotfixRulesConstants.BUILTIN_RULES_VERSION + 10L
        val legacy = sampleValidBundle(version)
        val raw = json.encodeToString(HotfixRulesBundle.serializer(), legacy).toByteArray()
        val sig = signP256Base64(raw, keyPair)
        fun legacyFiles() {
            File(dir, "active_rules.json").writeBytes(raw)
            File(dir, "active_rules.json.sig").writeText(sig)
            File(dir, "rules_meta.json").writeText("""{"lastEtag":"tag","lastCheckEpochMs":321}""")
        }
        legacyFiles()
        val store = HotfixRulesStore(dir, 25, pub)
        val state = store.loadState()
        assertEquals(legacy, state.activeBundle)
        assertEquals(25, state.lastAppVersionCode)
        assertEquals("tag", state.lastEtag)
        assertEquals(321L, state.lastCheckEpochMs)
        assertEquals(listOf("rules_state.json"), dir.list()!!.toList())
        val changed = json.encodeToString(HotfixRulesBundle.serializer(), legacy.copy(notesZh = "变更")).toByteArray()
        assertTrue(store.applyVerifiedBundle(changed, signP256Base64(changed, keyPair)) is RulesVerifyResult.Rejected)
        assertEquals(legacy, store.loadState().activeBundle)
        val upgraded = HotfixRulesStore(dir, 26, pub)
        val retired = upgraded.loadState()
        assertNull(retired.activeBundle)
        assertNull(retired.activeDigest)
        assertNull(retired.lastEtag)
        assertEquals(version, retired.retiredThroughVersion)
        assertEquals(26, retired.lastAppVersionCode)
        legacyFiles()
        val restarted = HotfixRulesStore(dir, 26, pub)
        assertNull(restarted.loadState().activeBundle)
        assertTrue(restarted.applyVerifiedBundle(raw, sig) is RulesVerifyResult.Rejected)
        val newer = json.encodeToString(HotfixRulesBundle.serializer(), sampleValidBundle(version + 1)).toByteArray()
        assertTrue(restarted.applyVerifiedBundle(newer, signP256Base64(newer, keyPair)) is RulesVerifyResult.Valid)
    }

    @Test
    fun bothActivationPathsFilterPolicyVersionsButKeepTheOriginalSignedPayload() {
        val pair = generateP256KeyPair()
        val policies = listOf(
            HotfixLaunchEnvPolicy("past", maxAppVersionCode = 24),
            HotfixLaunchEnvPolicy("current", minAppVersionCode = 25, maxAppVersionCode = 25,
                peArchitectures = listOf(PeArchitecture.X86_64)),
            HotfixLaunchEnvPolicy("future", minAppVersionCode = 26),
        )
        val bundle = sampleValidBundle(2026122605L).copy(launchEnvPolicies = policies)
        val raw = json.encodeToString(HotfixRulesBundle.serializer(), bundle).toByteArray()
        val dir = temp.toFile()
        val store = HotfixRulesStore(dir, 25, spkiBase64(pair))
        val result = store.applyVerifiedBundle(raw, signP256Base64(raw, pair)) as RulesVerifyResult.Valid
        assertEquals(listOf(policies[1]), result.bundle.launchEnvPolicies)
        assertEquals(result.bundle, store.loadState().activeBundle)
        assertEquals(Sha256Verifier.sha256Hex(raw), store.loadState().activeDigest)
        assertTrue(File(dir, "rules_state.json").readText().contains(Base64.getEncoder().encodeToString(raw)))
    }

    @Test
    fun corruptEnvelopeDoesNotReactivateStalePairAndRejectsReplacementSignature() {
        val pair = generateP256KeyPair()
        val dir = temp.toFile()
        val store = HotfixRulesStore(dir, 25, spkiBase64(pair))
        val raw = json.encodeToString(HotfixRulesBundle.serializer(), sampleValidBundle(2026122605L)).toByteArray()
        val signature = signP256Base64(raw, pair)
        val state = File(dir, "rules_state.json")
        state.writeText("{")
        File(dir, "active_rules.json").writeBytes(raw)
        File(dir, "active_rules.json.sig").writeText(signature)
        val damaged = store.loadState()
        assertNull(damaged.activeBundle)
        assertNotNull(damaged.lastErrorZh)
        assertTrue(store.applyVerifiedBundle(raw, signature) is RulesVerifyResult.Valid)
        state.writeText(state.readText().replace(signature, signP256Base64(raw, generateP256KeyPair())))
        val tampered = store.loadState()
        assertNull(tampered.activeBundle)
        assertNotNull(tampered.lastErrorZh)
        assertNull(store.loadState().activeBundle)
    }

    @Test
    fun belowBaselineLegacyAndIncompletePairCannotBecomeActive() {
        val pair = generateP256KeyPair()
        val pubB64 = spkiBase64(pair)
        val dir = temp.toFile()
        val belowBaselineVersion = HotfixRulesConstants.BUILTIN_RULES_VERSION - 1
        val belowBaselineRaw = json.encodeToString(
            HotfixRulesBundle.serializer(),
            sampleValidBundle(rulesVersion = belowBaselineVersion, minAppVersionCode = 21, maxAppVersionCode = 24),
        ).toByteArray(Charsets.UTF_8)
        val belowBaselineSig = signP256Base64(belowBaselineRaw, pair)
        File(dir, "active_rules.json").writeBytes(belowBaselineRaw)
        File(dir, "active_rules.json.sig").writeText(belowBaselineSig)
        val retired = HotfixRulesStore(dir, 25, pubB64).loadState()
        assertNull(retired.activeBundle)
        assertEquals(belowBaselineVersion, retired.retiredThroughVersion)
        assertEquals(listOf("rules_state.json"), dir.list()!!.toList())
        val incomplete = File(dir, "partial").apply { mkdirs() }
        File(incomplete, "active_rules.json").writeBytes(belowBaselineRaw)
        val missing = HotfixRulesStore(incomplete, 25, pubB64).loadState()
        assertNull(missing.activeBundle)
        assertNotNull(missing.lastErrorZh)
    }

    @Test
    fun separatesBootAndGamePrepareCircuitBreakerAndPreservesCounterOnSameVersionRefetch() {
        val keyPair = generateP256KeyPair()
        val pubB64 = spkiBase64(keyPair)
        val rulesDir = temp.resolve("rules-store-phases").toFile()
        val store = HotfixRulesStore(rulesDir, appVersionCode = 21, publicKeySpkiBase64 = pubB64)

        val v1Version = HotfixRulesConstants.BUILTIN_RULES_VERSION + 10
        val v1Bundle = sampleValidBundle(rulesVersion = v1Version)
        val v1Bytes = json.encodeToString(HotfixRulesBundle.serializer(), v1Bundle).toByteArray(Charsets.UTF_8)
        val v1Sig = signP256Base64(v1Bytes, keyPair)
        assertTrue(store.applyVerifiedBundle(v1Bytes, v1Sig, etag = "\"v1\"", nowEpochMs = 1_000L) is RulesVerifyResult.Valid)

        // 1st game-prepare failure.
        assertNull(store.recordCrash(io.github.caqingtgas.shioribox.core.rules.HotfixHealthPhase.GAME_PREPARE, v1Version))

        // Cold boot reaching home screen marks APP_BOOT healthy, which MUST NOT clear GAME_PREPARE crash counter.
        store.markPhaseHealthy(io.github.caqingtgas.shioribox.core.rules.HotfixHealthPhase.APP_BOOT, v1Version)

        // Same-version HTTP 200 re-apply MUST NOT clear GAME_PREPARE crash counter.
        assertTrue(store.applyVerifiedBundle(v1Bytes, v1Sig, etag = "\"v1\"", nowEpochMs = 2_000L) is RulesVerifyResult.Valid)

        // Wrong rulesVersion healthy report MUST NOT clear GAME_PREPARE crash counter.
        store.markPhaseHealthy(io.github.caqingtgas.shioribox.core.rules.HotfixHealthPhase.GAME_PREPARE, v1Version + 999)

        // Builtin (null) or mismatched rulesVersion failure MUST NOT be attributed to active v1.
        assertNull(store.recordCrash(io.github.caqingtgas.shioribox.core.rules.HotfixHealthPhase.GAME_PREPARE, null))
        assertNull(store.recordCrash(io.github.caqingtgas.shioribox.core.rules.HotfixHealthPhase.GAME_PREPARE, v1Version - 1))
        assertEquals(v1Bundle, store.loadState().activeBundle)

        // 2nd game-prepare failure matching v1 MUST quarantine v1, blocklist it, and fall back to builtin.
        assertEquals(v1Version, store.recordCrash(io.github.caqingtgas.shioribox.core.rules.HotfixHealthPhase.GAME_PREPARE, v1Version))
        val afterQuarantine = store.loadState()
        assertNull(afterQuarantine.activeBundle)
        assertTrue(v1Version in afterQuarantine.blockedVersions)
        assertEquals(v1Version, afterQuarantine.quarantinedVersion)

        // Newer v2 starts with fresh counters; APP_BOOT failures also quarantine independently of GAME_PREPARE health.
        val v2Version = v1Version + 1
        val v2Bundle = sampleValidBundle(rulesVersion = v2Version)
        val v2Bytes = json.encodeToString(HotfixRulesBundle.serializer(), v2Bundle).toByteArray(Charsets.UTF_8)
        val v2Sig = signP256Base64(v2Bytes, keyPair)
        assertTrue(store.applyVerifiedBundle(v2Bytes, v2Sig, etag = "\"v2\"", nowEpochMs = 3_000L) is RulesVerifyResult.Valid)

        assertNull(store.recordCrash(io.github.caqingtgas.shioribox.core.rules.HotfixHealthPhase.APP_BOOT, v2Version))
        store.markPhaseHealthy(io.github.caqingtgas.shioribox.core.rules.HotfixHealthPhase.GAME_PREPARE, v2Version)
        assertEquals(v2Version, store.recordCrash(io.github.caqingtgas.shioribox.core.rules.HotfixHealthPhase.APP_BOOT, v2Version))
        assertNull(store.loadState().activeBundle)
        assertTrue(v2Version in store.loadState().blockedVersions)
    }

    @Test
    fun integratesHotfixRulesAcrossAllFiveCoreVnModulesAndRestoresBaselineOnClear() {
        val overrideSha = "b".repeat(64)
        val newCompSha = "c".repeat(64)
        val bundle = HotfixRulesBundle(
            schemaVersion = HotfixRulesConstants.SUPPORTED_SCHEMA_VERSION,
            rulesVersion = HotfixRulesConstants.BUILTIN_RULES_VERSION + 5,
            minAppVersionCode = 21,
            publishedAtUtc = "2026-12-25T13:00:00Z",
            notesZh = "集成测试规则包",
            runtimeCatalogOverrides = listOf(
                HotfixRuntimeComponentOverride(
                    id = "dxvk-2.4.1",
                    version = "2.4.2-hotfix",
                    urls = listOf("https://downloads.gamenative.app/dxvk-2.4.2-hotfix.tar.gz"),
                    expectedSha256 = overrideSha,
                ),
                HotfixRuntimeComponentOverride(
                    id = "vkd3d-proton-sample",
                    type = RuntimeComponentType.DXVK,
                    displayNameZh = "示例 DX12 转译层",
                    version = "2.13",
                    requiredForMvp = false,
                    urls = listOf("https://objects.githubusercontent.com/vkd3d-sample.tar.zst"),
                    expectedSha256 = newCompSha,
                    approxSizeBytes = 4_096_000L,
                    licenseSpdx = "LGPL-2.1-or-later",
                    archiveFormat = "tar-zst",
                ),
            ),
            engineFingerprints = listOf(
                HotfixEngineFingerprint(
                    id = "sample-hotfix-engine",
                    title = "Sample Hotfix Engine",
                    minimum = 50,
                    locale = GameLocale.JA_JP,
                    preferredRenderer = RendererBackend.WINED3D,
                    files = listOf("sample_engine.bin"),
                    suffixes = listOf(".smpl"),
                ),
            ),
            chromiumEngineIds = listOf("custom-webview-engine"),
            packerSectionNames = listOf(".MyPack"),
            presetRules = listOf(
                HotfixPresetRule(
                    ruleId = "hotfix-sample-engine-dxvk",
                    engineIds = listOf("sample-hotfix-engine"),
                    peArchitectures = listOf(PeArchitecture.X86_32),
                    gpuGenerations = listOf(AdrenoGeneration.ADRENO_7XX_TURNIP),
                    requiresPacked = true,
                    renderer = RendererBackend.DXVK_SAREK,
                    virtualDesktop = true,
                    noteZh = "云端规则建议该引擎使用 DXVK Sarek 与虚拟桌面。",
                ),
                HotfixPresetRule(
                    ruleId = "attempt-override-chromium",
                    engineIds = listOf("tyrano", "custom-webview-engine"),
                    renderer = RendererBackend.DXVK_MODERN,
                    virtualDesktop = true,
                    noteZh = "附加说明",
                ),
            ),
            crashDoctorRules = listOf(
                HotfixCrashDoctorRule(
                    ruleId = "hotfix-custom-audio-crash",
                    severity = DiagnosisSeverity.HIGH,
                    titleZh = "云端规则识别的音频解码异常",
                    explanationZh = "请尝试切换视频安全模式后重启。",
                    actionLabelZh = "开启视频安全模式",
                    actionType = RepairActionType.ENABLE_VIDEO_SAFE_MODE,
                    containsAll = listOf("SampleAudioEngine", "FATAL_STREAM_FAIL"),
                    containsAny = listOf("codec=0x99", "fallback_exhausted"),
                    exitCodeNonZeroOnly = true,
                    suppressRuleIds = listOf("graphics-init"),
                ),
                HotfixCrashDoctorRule(
                    ruleId = "hotfix-info-notice",
                    severity = DiagnosisSeverity.INFO,
                    titleZh = "提示信息",
                    explanationZh = "退出码为 0 时也可提示。",
                    actionLabelZh = "导出诊断包",
                    actionType = RepairActionType.EXPORT_DIAGNOSTIC_BUNDLE,
                    containsAny = listOf("NONFATAL_HINT_TOKEN"),
                    exitCodeNonZeroOnly = false,
                ),
            ),
        )

        assertNull(HotfixRulesVerifier.validateBundleSemantics(bundle, appVersionCode = 21))

        // Baseline checks before activating hotfix rules.
        assertEquals(19, RuntimeCatalog.effectiveComponents().size)
        assertEquals("", RuntimeCatalog.buildHotfixNoticesAppendix())

        val gameDir = temp.resolve("hotfix-game").toFile().apply { mkdirs() }
        File(gameDir, "sample_engine.bin").writeText("fixture")
        val customPackedPe = buildMinimalPe32WithSection(".MYPACK")
        assertFalse(PeInspector.inspect(customPackedPe).isPacked)
        assertEquals("generic-win32", EngineFingerprinter.identify(gameDir, PeInspectionResult(true)).engineId)
        assertFalse(EngineFingerprinter.isChromiumBasedEngine("custom-webview-engine", gameDir))

        // Activate hotfix rules via HotfixRulesHolder.
        HotfixRulesHolder.update(bundle)

        // 1. RuntimeCatalog: existing component overridden + new component appended + notices appendix generated.
        val effectiveCatalog = RuntimeCatalog.effectiveComponents()
        assertEquals(20, effectiveCatalog.size)
        val overriddenDxvk = effectiveCatalog.single { it.id == "dxvk-2.4.1" }
        assertEquals("2.4.2-hotfix", overriddenDxvk.version)
        assertEquals(overrideSha, overriddenDxvk.expectedSha256)
        assertEquals(listOf("https://downloads.gamenative.app/dxvk-2.4.2-hotfix.tar.gz"), overriddenDxvk.urls)
        assertEquals("Zlib", overriddenDxvk.licenseSpdx) // Unspecified fields stay preserved.
        val addedComp = effectiveCatalog.single { it.id == "vkd3d-proton-sample" }
        assertEquals("示例 DX12 转译层", addedComp.displayNameZh)
        assertEquals(newCompSha, addedComp.expectedSha256)
        val appendix = RuntimeCatalog.buildHotfixNoticesAppendix()
        assertTrue(appendix.contains("dxvk-2.4.1"))
        assertTrue(appendix.contains("vkd3d-proton-sample"))
        assertTrue(appendix.contains(overrideSha))
        assertTrue(appendix.contains(newCompSha))
        assertTrue(appendix.contains("LGPL-2.1-or-later"))

        // 2. EngineFingerprinter: custom fingerprint & chromiumEngineIds take effect.
        val detectedEngine = EngineFingerprinter.identify(gameDir, PeInspectionResult(true))
        assertEquals("sample-hotfix-engine", detectedEngine.engineId)
        assertEquals("Sample Hotfix Engine", detectedEngine.displayName)
        assertTrue(EngineFingerprinter.isChromiumBasedEngine("custom-webview-engine", gameDir))

        // 3. PeInspector: custom packer section name recognized case-insensitively.
        val inspectedPacked = PeInspector.inspect(customPackedPe)
        assertTrue(inspectedPacked.isValidPe)
        assertTrue(inspectedPacked.isPacked)

        // 4. AdrenoPresetRouter: preset rule applies overrides & noteZh, while Chromium stays locked to WINED3D.
        val routed = AdrenoPresetRouter.recommendPreset(detectedEngine, inspectedPacked, "Adreno (TM) 740")
        assertEquals(RendererBackend.DXVK_SAREK, routed.renderer)
        assertTrue(routed.virtualDesktop)
        assertTrue(routed.notesZh.any { "DXVK Sarek" in it })

        val tyranoPreset = AdrenoPresetRouter.recommendPreset(
            EngineMatch("tyrano", "TyranoScript", 95, emptyList()),
            PeInspectionResult(true, PeArchitecture.X86_32, usesDirect3d11 = true),
            "Adreno (TM) 740",
        )
        assertEquals(RendererBackend.WINED3D, tyranoPreset.renderer)
        val customChromiumPreset = AdrenoPresetRouter.recommendPreset(
            EngineMatch("custom-webview-engine", "Custom WebView", 90, emptyList()),
            PeInspectionResult(true, PeArchitecture.X86_32, usesDirect3d9 = true),
            "Adreno (TM) 740",
        )
        assertEquals(RendererBackend.WINED3D, customChromiumPreset.renderer)

        // 5. CrashDoctorEngine: literal match, comment-line exclusion, suppressRuleIds, terminatedByUser & exitCodeNonZeroOnly.
        val crashCtx = CrashContext(
            exitCode = 1,
            runDurationMs = 4_000L,
            activeLocale = GameLocale.JA_JP,
            wineRuntime = WineRuntimeMode.WOW64_BOX64,
            renderer = RendererBackend.DXVK_MODERN,
            videoSafeMode = false,
        )
        val multiLineLog = """
            # SampleAudioEngine FATAL_STREAM_FAIL codec=0x99
            DXVK error: vkCreateDevice VK_ERROR_INITIALIZATION_FAILED
            0024:err:audio:sampleaudioengine fatal_stream_fail
            0024:warn:audio:CODEC=0x99
        """.trimIndent()
        val findings = CrashDoctorEngine.diagnose(multiLineLog, crashCtx)
        assertEquals(listOf("hotfix-custom-audio-crash"), findings.map { it.ruleId })
        assertTrue(findings.none { it.ruleId == "graphics-init" || it.ruleId == "early-exit" })

        // Comment-only match must NOT trigger hotfix rule.
        val commentOnlyLog = "# SampleAudioEngine FATAL_STREAM_FAIL codec=0x99"
        assertTrue(
            CrashDoctorEngine.diagnose(commentOnlyLog, crashCtx.copy(runDurationMs = 20_000L)).isEmpty(),
        )
        // User-terminated session must NOT trigger hotfix rules.
        assertTrue(CrashDoctorEngine.diagnose(multiLineLog, crashCtx.copy(terminatedByUser = true)).isEmpty())
        // exitCodeNonZeroOnly=false rule triggers even when exitCode == 0.
        assertEquals(
            listOf("hotfix-info-notice"),
            CrashDoctorEngine.diagnose("nonfatal_hint_token detected", crashCtx.copy(exitCode = 0)).map { it.ruleId },
        )

        // Clear hotfix rules and confirm all 5 modules revert cleanly to builtin baselines.
        HotfixRulesHolder.update(null)
        assertEquals(19, RuntimeCatalog.effectiveComponents().size)
        assertEquals("", RuntimeCatalog.buildHotfixNoticesAppendix())
        assertEquals("generic-win32", EngineFingerprinter.identify(gameDir, PeInspectionResult(true)).engineId)
        assertFalse(EngineFingerprinter.isChromiumBasedEngine("custom-webview-engine", gameDir))
        assertFalse(PeInspector.inspect(customPackedPe).isPacked)
        val baselinePreset = AdrenoPresetRouter.recommendPreset(detectedEngine, inspectedPacked, "Adreno (TM) 740")
        assertEquals(RendererBackend.WINED3D, baselinePreset.renderer)
        assertFalse(baselinePreset.virtualDesktop)
        val baselineFindings = CrashDoctorEngine.diagnose(multiLineLog, crashCtx)
        assertEquals(listOf("graphics-init"), baselineFindings.map { it.ruleId })
    }

    private fun sampleValidBundle(
        rulesVersion: Long,
        minAppVersionCode: Int = 21,
        maxAppVersionCode: Int? = null,
    ): HotfixRulesBundle = HotfixRulesBundle(
        schemaVersion = HotfixRulesConstants.SUPPORTED_SCHEMA_VERSION,
        rulesVersion = rulesVersion,
        minAppVersionCode = minAppVersionCode,
        maxAppVersionCode = maxAppVersionCode,
        publishedAtUtc = "2026-12-25T12:30:00Z",
        notesZh = "测试规则基线",
    )

    private fun generateP256KeyPair(): KeyPair =
        KeyPairGenerator.getInstance("EC").apply {
            initialize(ECGenParameterSpec("secp256r1"))
        }.generateKeyPair()

    private fun spkiBase64(keyPair: KeyPair): String =
        Base64.getEncoder().encodeToString(keyPair.public.encoded)

    private fun signP256Base64(data: ByteArray, keyPair: KeyPair): String {
        val signer = Signature.getInstance("SHA256withECDSA")
        signer.initSign(keyPair.private)
        signer.update(data)
        return Base64.getEncoder().encodeToString(signer.sign())
    }

    private fun locateRepositoryRulesV1Dir(): File {
        val cwd = File(System.getProperty("user.dir")).canonicalFile
        val candidates = listOf(
            File(cwd, "rules/v1"),
            File(cwd.parentFile ?: cwd, "rules/v1"),
        )
        return candidates.firstOrNull { File(it, "rules-bundle.json").isFile }
            ?: error("Unable to locate rules/v1/rules-bundle.json relative to $cwd")
    }

    private fun buildMinimalPe32WithSection(sectionName: String): ByteArray {
        val buf = ByteBuffer.allocate(0x400).order(ByteOrder.LITTLE_ENDIAN)
        buf.putShort(0, 0x5a4d)
        buf.putInt(0x3c, 0x80)
        buf.putInt(0x80, 0x00004550)
        buf.putShort(0x84, 0x014c)
        buf.putShort(0x86, 1)
        buf.putShort(0x94, 224)
        buf.putShort(0x98, 0x010b)
        buf.putInt(0x98 + 60, 0x200)
        buf.putInt(0x98 + 92, 16)
        val secOff = 0x80 + 24 + 224
        val nameBytes = sectionName.toByteArray(Charsets.US_ASCII)
        for (i in 0 until minOf(8, nameBytes.size)) {
            buf.put(secOff + i, nameBytes[i])
        }
        buf.putInt(secOff + 8, 0x100)
        buf.putInt(secOff + 12, 0x1000)
        buf.putInt(secOff + 16, 0x200)
        buf.putInt(secOff + 20, 0x200)
        return buf.array()
    }
}
