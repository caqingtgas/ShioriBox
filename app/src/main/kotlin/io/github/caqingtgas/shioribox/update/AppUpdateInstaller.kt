package io.github.caqingtgas.shioribox.update

import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import io.github.caqingtgas.shioribox.BuildConfig
import io.github.caqingtgas.shioribox.core.manifest.Sha256Verifier
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.util.Locale

object AppUpdateInstaller {
    private val HEX_64 = Regex("^[0-9a-f]{64}$")

    fun verifyApkArchiveIdentity(
        expectedPackageName: String,
        candidatePackageName: String?,
        currentVersionCode: Long,
        candidateVersionCode: Long,
        expectedCertSha256s: Set<String>,
        candidateCertSha256s: Set<String>,
        manifestExpectedCertSha256: String = "",
        expectedVersionCode: Long? = null,
    ): UpdateInstallPrecheckResult {
        if (expectedPackageName.isBlank()) {
            return UpdateInstallPrecheckResult.Rejected("无法确定当前应用包名")
        }
        if (candidatePackageName.isNullOrBlank()) {
            return UpdateInstallPrecheckResult.Rejected("无法解析安装包应用包名")
        }
        if (candidatePackageName != expectedPackageName) {
            return UpdateInstallPrecheckResult.Rejected(
                "安装包包名不匹配（预期 $expectedPackageName，实际 $candidatePackageName）",
            )
        }
        if (candidateVersionCode <= currentVersionCode) {
            return UpdateInstallPrecheckResult.Rejected(
                "安装包版本号未高于当前版本（当前 $currentVersionCode，安装包 $candidateVersionCode）",
            )
        }
        if (expectedVersionCode != null && candidateVersionCode != expectedVersionCode) {
            return UpdateInstallPrecheckResult.Rejected(
                "安装包版本号与当前选定版本清单不一致（清单 $expectedVersionCode，安装包 $candidateVersionCode）",
            )
        }

        val normalizedExpected = normalizeCertSet(expectedCertSha256s)
            ?: return UpdateInstallPrecheckResult.Rejected("当前应用签名证书指纹格式异常")
        if (normalizedExpected.isEmpty()) {
            return UpdateInstallPrecheckResult.Rejected("未能读取当前应用签名证书指纹")
        }

        val normalizedCandidate = normalizeCertSet(candidateCertSha256s)
            ?: return UpdateInstallPrecheckResult.Rejected("安装包签名证书指纹格式异常")
        if (normalizedCandidate.isEmpty()) {
            return UpdateInstallPrecheckResult.Rejected("安装包缺少有效签名证书，已拒绝安装")
        }

        if (normalizedCandidate != normalizedExpected) {
            return UpdateInstallPrecheckResult.Rejected("安装包签名证书与当前已安装版本不一致，已拒绝安装")
        }

        if (manifestExpectedCertSha256.isNotBlank()) {
            val normalizedManifest = normalizeCertFingerprint(manifestExpectedCertSha256)
            if (!HEX_64.matches(normalizedManifest)) {
                return UpdateInstallPrecheckResult.Rejected("版本清单中的证书指纹格式无效")
            }
            if (normalizedManifest !in normalizedCandidate) {
                return UpdateInstallPrecheckResult.Rejected("安装包签名证书与版本清单声明的指纹不一致，已拒绝安装")
            }
        }

        return UpdateInstallPrecheckResult.Valid
    }

    fun precheckApkArchive(
        context: Context,
        apkFile: File,
        currentVersionCode: Long = BuildConfig.VERSION_CODE.toLong(),
        manifestExpectedCertSha256: String = "",
        expectedVersionCode: Long? = null,
        expectedApkSha256: String = "",
    ): UpdateInstallPrecheckResult {
        val result = inspectArchive(
            context, apkFile, currentVersionCode, manifestExpectedCertSha256, expectedVersionCode, expectedApkSha256,
        )
        if (result is UpdateInstallPrecheckResult.Rejected) {
            AppUpdateDownloader.purgeCachedFile(context.cacheDir, apkFile)
        }
        return result
    }

    private fun inspectArchive(
        context: Context,
        apkFile: File,
        currentVersionCode: Long,
        manifestExpectedCertSha256: String,
        expectedVersionCode: Long?,
        expectedApkSha256: String,
    ): UpdateInstallPrecheckResult {
        val apkPath = apkFile.toPath()
        if (!Files.isRegularFile(apkPath, LinkOption.NOFOLLOW_LINKS)) {
            return UpdateInstallPrecheckResult.Rejected("待安装 APK 文件不存在或不是普通文件")
        }

        if (expectedApkSha256.isNotBlank()) {
            val normalizedExpectedSha = normalizeCertFingerprint(expectedApkSha256)
            if (!HEX_64.matches(normalizedExpectedSha)) {
                return UpdateInstallPrecheckResult.Rejected("版本清单中的 APK 校验和格式无效")
            }
            val actualSha = runCatching {
                Sha256Verifier.sha256Hex(apkFile).lowercase(Locale.ROOT)
            }.getOrNull() ?: return UpdateInstallPrecheckResult.Rejected("无法计算待安装 APK 校验和")
            if (actualSha != normalizedExpectedSha) {
                return UpdateInstallPrecheckResult.Rejected("待安装 APK 与当前选定版本清单摘要不一致，请重新下载")
            }
        }

        val pm = context.packageManager
        val installedInfo = runCatching {
            getInstalledPackageInfoWithSignatures(pm, context.packageName)
        }.getOrNull() ?: return UpdateInstallPrecheckResult.Rejected("无法读取当前应用签名信息")

        val archiveInfo = runCatching {
            getArchivePackageInfoWithSignatures(pm, apkFile.absolutePath)
        }.getOrNull() ?: return UpdateInstallPrecheckResult.Rejected("无法解析安装包信息，文件可能已损坏")

        val expectedCerts = extractCertSha256s(installedInfo)
        val candidateCerts = extractCertSha256s(archiveInfo)
        val candidateVersionCode = extractVersionCode(archiveInfo)

        return verifyApkArchiveIdentity(
            expectedPackageName = context.packageName,
            candidatePackageName = archiveInfo.packageName,
            currentVersionCode = currentVersionCode,
            candidateVersionCode = candidateVersionCode,
            expectedCertSha256s = expectedCerts,
            candidateCertSha256s = candidateCerts,
            manifestExpectedCertSha256 = manifestExpectedCertSha256,
            expectedVersionCode = expectedVersionCode,
        )
    }

    fun readArchiveVersionCode(context: Context, apkFile: File): Int? {
        if (!Files.isRegularFile(apkFile.toPath(), LinkOption.NOFOLLOW_LINKS)) return null
        val info = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.packageManager.getPackageArchiveInfo(
                    apkFile.absolutePath,
                    PackageManager.PackageInfoFlags.of(0L),
                )
            } else {
                @Suppress("DEPRECATION")
                context.packageManager.getPackageArchiveInfo(apkFile.absolutePath, 0)
            }
        }.getOrNull() ?: return null
        return extractVersionCode(info).toInt()
    }

    fun canRequestPackageInstalls(context: Context): Boolean =
        runCatching { context.packageManager.canRequestPackageInstalls() }.getOrDefault(false)

    fun createUnknownSourcesSettingsIntent(packageName: String): Intent =
        Intent(
            Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
            Uri.parse("package:$packageName"),
        )

    fun createInstallIntent(context: Context, apkFile: File): Intent {
        val uri = FileProvider.getUriForFile(
            context,
            "${context.packageName}.fileprovider",
            apkFile,
        )
        return Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
    }

    private fun getInstalledPackageInfoWithSignatures(
        pm: PackageManager,
        packageName: String,
    ): PackageInfo {
        val flags = signatureFlags()
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.getPackageInfo(packageName, PackageManager.PackageInfoFlags.of(flags.toLong()))
        } else {
            @Suppress("DEPRECATION")
            pm.getPackageInfo(packageName, flags)
        }
    }

    private fun getArchivePackageInfoWithSignatures(
        pm: PackageManager,
        apkPath: String,
    ): PackageInfo? {
        val flags = signatureFlags()
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.getPackageArchiveInfo(apkPath, PackageManager.PackageInfoFlags.of(flags.toLong()))
        } else {
            @Suppress("DEPRECATION")
            pm.getPackageArchiveInfo(apkPath, flags)
        }
    }

    private fun signatureFlags(): Int = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
        PackageManager.GET_SIGNING_CERTIFICATES
    } else {
        @Suppress("DEPRECATION")
        PackageManager.GET_SIGNATURES
    }

    private fun extractCertSha256s(packageInfo: PackageInfo): Set<String> {
        val signatures = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            packageInfo.signingInfo?.apkContentsSigners
        } else {
            @Suppress("DEPRECATION")
            packageInfo.signatures
        } ?: return emptySet()

        return signatures
            .mapNotNull { sig ->
                runCatching {
                    Sha256Verifier.sha256Hex(sig.toByteArray()).lowercase(Locale.ROOT)
                }.getOrNull()
            }
            .toSet()
    }

    private fun extractVersionCode(packageInfo: PackageInfo): Long =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            packageInfo.longVersionCode
        } else {
            @Suppress("DEPRECATION")
            packageInfo.versionCode.toLong()
        }

    private fun normalizeCertSet(rawSet: Set<String>): Set<String>? {
        val result = linkedSetOf<String>()
        for (raw in rawSet) {
            val normalized = normalizeCertFingerprint(raw)
            if (!HEX_64.matches(normalized)) return null
            result.add(normalized)
        }
        return result
    }

    private fun normalizeCertFingerprint(raw: String): String =
        raw.trim().replace(":", "").lowercase(Locale.ROOT)
}
