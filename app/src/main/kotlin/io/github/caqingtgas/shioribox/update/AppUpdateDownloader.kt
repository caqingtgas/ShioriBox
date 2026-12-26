package io.github.caqingtgas.shioribox.update

import io.github.caqingtgas.shioribox.core.manifest.Sha256Verifier
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class AppUpdateDownloader(
    private val client: OkHttpClient = defaultHttpClient(),
) {
    private val downloadMutex = Mutex()

    fun purgeCachedApk(cacheDir: File, manifest: ReleaseManifest): Boolean {
        if (!ReleaseManifestValidator.isValidApkFileName(manifest.apkFileName)) return false
        return purgeCachedFile(cacheDir, File(File(cacheDir, UPDATES_SUBDIR), manifest.apkFileName))
    }

    suspend fun downloadVerifiedApk(
        cacheDir: File,
        manifest: ReleaseManifest,
        allowedApkUrlPrefix: String = ReleaseManifestValidator.ALLOWED_APK_URL_PREFIX,
        onProgress: (UpdateDownloadProgress) -> Unit = {},
    ): Result<File> = downloadMutex.withLock {
        download(cacheDir, manifest, allowedApkUrlPrefix, onProgress)
    }

    private suspend fun download(
        cacheDir: File,
        manifest: ReleaseManifest,
        allowedApkUrlPrefix: String,
        onProgress: (UpdateDownloadProgress) -> Unit,
    ): Result<File> = withContext(Dispatchers.IO) {
        if (!ReleaseManifestValidator.isValidApkFileName(manifest.apkFileName)) {
            return@withContext Result.failure(IllegalArgumentException("安装包文件名无效：${manifest.apkFileName}"))
        }
        if (!ReleaseManifestValidator.isValidApkUrl(manifest.apkUrl, allowedApkUrlPrefix)) {
            return@withContext Result.failure(SecurityException("安装包下载地址不在白名单范围内"))
        }
        if (manifest.apkSizeBytes !in 1L..ReleaseManifestValidator.MAX_APK_BYTES) {
            return@withContext Result.failure(IllegalArgumentException("安装包声明体积超出允许范围"))
        }
        val expectedSha256 = manifest.apkSha256.trim().lowercase(Locale.ROOT)
        if (!ReleaseManifestValidator.isValidLowercaseSha256(expectedSha256)) {
            return@withContext Result.failure(IllegalArgumentException("安装包 SHA-256 校验和格式无效"))
        }

        val updatesDir = try {
            prepareSafeUpdatesDir(cacheDir)
        } catch (t: Throwable) {
            return@withContext Result.failure(t)
        }

        val updatesDirPath = updatesDir.toPath().toAbsolutePath().normalize()
        val targetFile = File(updatesDir, manifest.apkFileName)
        val targetPath = targetFile.toPath().toAbsolutePath().normalize()
        if (targetPath.parent != updatesDirPath) {
            return@withContext Result.failure(SecurityException("安装包目标路径越出缓存目录"))
        }

        cleanupPartFilesNoFollow(updatesDir)

        if (isMatchingVerifiedApk(targetFile, manifest.apkSizeBytes, expectedSha256)) {
            onProgress(
                UpdateDownloadProgress(
                    downloadedBytes = manifest.apkSizeBytes,
                    totalBytes = manifest.apkSizeBytes,
                    percent = 100,
                ),
            )
            return@withContext Result.success(targetFile)
        }

        if (Files.exists(targetPath, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(targetPath)) {
            runCatching { Files.deleteIfExists(targetPath) }
        }

        val request = try {
            Request.Builder()
                .url(manifest.apkUrl)
                .header("User-Agent", USER_AGENT)
                .get()
                .build()
        } catch (e: IllegalArgumentException) {
            return@withContext Result.failure(IllegalArgumentException("安装包下载地址无法解析", e))
        }

        val call = client.newCall(request)
        val partPath = try {
            Files.createTempFile(updatesDirPath, "${manifest.apkFileName}-", ".part")
        } catch (e: IOException) {
            return@withContext Result.failure(e)
        }
        val partFile = partPath.toFile()
        val completed = AtomicBoolean(false)
        coroutineScope {
            val cancelWatcher = launch(start = CoroutineStart.UNDISPATCHED) {
                try {
                    awaitCancellation()
                } finally {
                    if (!completed.get()) {
                        call.cancel()
                    }
                }
            }

            try {
                onProgress(UpdateDownloadProgress(0L, manifest.apkSizeBytes, 0))
                call.execute().use { response ->
                    currentCoroutineContext().ensureActive()
                    if (!response.isSuccessful) {
                        throw IOException("下载安装包失败（HTTP ${response.code}）")
                    }
                    val body = response.body ?: throw IOException("安装包下载响应为空")
                    val declaredLength = body.contentLength()
                    if (declaredLength > 0L && declaredLength > manifest.apkSizeBytes) {
                        throw IOException("远端安装包体积超出清单声明上限")
                    }

                    val digest = MessageDigest.getInstance("SHA-256")
                    val buffer = ByteArray(64 * 1024)
                    var downloaded = 0L
                    var lastPercent = 0
                    var lastEmitMs = 0L

                    FileOutputStream(partFile).use { output ->
                        body.byteStream().use { input ->
                            while (true) {
                                currentCoroutineContext().ensureActive()
                                val read = input.read(buffer)
                                if (read < 0) break
                                if (read == 0) continue

                                downloaded += read
                                if (downloaded > manifest.apkSizeBytes || downloaded > ReleaseManifestValidator.MAX_APK_BYTES) {
                                    throw IOException("下载数据超出清单声明的安装包体积上限，已中止")
                                }

                                output.write(buffer, 0, read)
                                digest.update(buffer, 0, read)

                                val percent = ((downloaded * 100L) / manifest.apkSizeBytes).toInt().coerceIn(0, 100)
                                val nowMs = System.currentTimeMillis()
                                if (percent != lastPercent ||
                                    nowMs - lastEmitMs >= PROGRESS_MIN_INTERVAL_MS ||
                                    downloaded == manifest.apkSizeBytes
                                ) {
                                    lastPercent = percent
                                    lastEmitMs = nowMs
                                    onProgress(
                                        UpdateDownloadProgress(
                                            downloadedBytes = downloaded,
                                            totalBytes = manifest.apkSizeBytes,
                                            percent = percent,
                                        ),
                                    )
                                }
                            }
                        }
                        output.flush()
                    }

                    currentCoroutineContext().ensureActive()

                    if (downloaded != manifest.apkSizeBytes) {
                        throw IOException(
                            "安装包大小不匹配（预期 ${manifest.apkSizeBytes} 字节，实际 $downloaded 字节）",
                        )
                    }

                    val actualSha256 = toLowerHex(digest.digest())
                    val hashMatches = MessageDigest.isEqual(
                        actualSha256.toByteArray(Charsets.US_ASCII),
                        expectedSha256.toByteArray(Charsets.US_ASCII),
                    )
                    if (!hashMatches) {
                        throw SecurityException("安装包 SHA-256 校验失败，已自动清理临时文件")
                    }

                    currentCoroutineContext().ensureActive()
                    moveFileAtomically(partFile, targetFile)
                    if (lastPercent < 100) {
                        onProgress(UpdateDownloadProgress(downloaded, manifest.apkSizeBytes, 100))
                    }
                    Result.success(targetFile)
                }
            } catch (ce: CancellationException) {
                runCatching { Files.deleteIfExists(partPath) }
                throw ce
            } catch (t: Throwable) {
                runCatching { Files.deleteIfExists(partPath) }
                currentCoroutineContext().ensureActive()
                Result.failure(t)
            } finally {
                completed.set(true)
                cancelWatcher.cancel()
            }
        }
    }

    fun cleanupStaleUpdates(
        cacheDir: File,
        currentVersionCode: Int,
        nowEpochMs: Long = System.currentTimeMillis(),
        maxAgeMs: Long = STALE_APK_MAX_AGE_MS,
        archiveVersionReader: ((File) -> Int?)? = null,
    ): Int {
        if (!downloadMutex.tryLock()) return 0
        return try {
            cleanupIdleCache(cacheDir, currentVersionCode, nowEpochMs, maxAgeMs, archiveVersionReader)
        } finally {
            downloadMutex.unlock()
        }
    }

    private fun cleanupIdleCache(
        cacheDir: File,
        currentVersionCode: Int,
        nowEpochMs: Long,
        maxAgeMs: Long,
        archiveVersionReader: ((File) -> Int?)?,
    ): Int {
        val updatesDir = File(cacheDir, UPDATES_SUBDIR)
        val dirPath = updatesDir.toPath()
        if (!Files.exists(dirPath, LinkOption.NOFOLLOW_LINKS) ||
            Files.isSymbolicLink(dirPath) ||
            !Files.isDirectory(dirPath, LinkOption.NOFOLLOW_LINKS)
        ) {
            return 0
        }

        var deletedCount = 0
        runCatching {
            Files.newDirectoryStream(dirPath).use { stream ->
                for (entry in stream) {
                    val fileName = entry.fileName?.toString().orEmpty()
                    if (Files.isSymbolicLink(entry)) {
                        if (Files.deleteIfExists(entry)) {
                            deletedCount++
                        }
                        continue
                    }
                    if (!Files.isRegularFile(entry, LinkOption.NOFOLLOW_LINKS)) {
                        continue
                    }

                    val shouldDelete = when {
                        fileName.endsWith(".part", ignoreCase = true) -> true
                        fileName.endsWith(".apk", ignoreCase = true) -> {
                            val mtime = runCatching {
                                Files.getLastModifiedTime(entry, LinkOption.NOFOLLOW_LINKS).toMillis()
                            }.getOrDefault(0L)
                            val expired = maxAgeMs <= 0L || (nowEpochMs - mtime) >= maxAgeMs
                            val obsolete = archiveVersionReader?.let { reader ->
                                runCatching { reader(entry.toFile()) }.getOrNull()
                            }?.let { versionCode ->
                                versionCode <= currentVersionCode
                            } == true
                            expired || obsolete
                        }

                        else -> false
                    }

                    if (shouldDelete && runCatching { Files.deleteIfExists(entry) }.getOrDefault(false)) {
                        deletedCount++
                    }
                }
            }
        }
        return deletedCount
    }

    private fun prepareSafeUpdatesDir(cacheDir: File): File {
        val cachePath = cacheDir.toPath()
        if (Files.isSymbolicLink(cachePath)) {
            throw SecurityException("应用缓存目录异常（检测到符号链接）")
        }
        if (!Files.exists(cachePath, LinkOption.NOFOLLOW_LINKS)) {
            cacheDir.mkdirs()
        }
        if (!Files.isDirectory(cachePath, LinkOption.NOFOLLOW_LINKS)) {
            throw IOException("应用缓存目录不可用")
        }

        val updatesDir = File(cacheDir, UPDATES_SUBDIR)
        val updatesPath = updatesDir.toPath()
        if (Files.isSymbolicLink(updatesPath)) {
            throw SecurityException("更新缓存子目录异常（检测到符号链接）")
        }
        if (Files.exists(updatesPath, LinkOption.NOFOLLOW_LINKS) &&
            !Files.isDirectory(updatesPath, LinkOption.NOFOLLOW_LINKS)
        ) {
            Files.deleteIfExists(updatesPath)
        }
        if (!Files.exists(updatesPath, LinkOption.NOFOLLOW_LINKS)) {
            updatesDir.mkdirs()
        }
        if (Files.isSymbolicLink(updatesPath) || !Files.isDirectory(updatesPath, LinkOption.NOFOLLOW_LINKS)) {
            throw IOException("无法创建更新缓存目录")
        }
        return updatesDir
    }

    private fun cleanupPartFilesNoFollow(updatesDir: File) {
        val dirPath = updatesDir.toPath()
        runCatching {
            Files.newDirectoryStream(dirPath).use { stream ->
                for (entry in stream) {
                    val name = entry.fileName?.toString().orEmpty()
                    if (name.endsWith(".part", ignoreCase = true) &&
                        (Files.isRegularFile(entry, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(entry))
                    ) {
                        runCatching { Files.deleteIfExists(entry) }
                    }
                }
            }
        }
    }

    private fun isMatchingVerifiedApk(
        targetFile: File,
        expectedSizeBytes: Long,
        expectedSha256Lower: String,
    ): Boolean {
        val path = targetFile.toPath()
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) return false
        val actualSize = runCatching { Files.size(path) }.getOrDefault(-1L)
        if (actualSize != expectedSizeBytes) return false
        val actualSha = runCatching {
            Sha256Verifier.sha256Hex(targetFile).lowercase(Locale.ROOT)
        }.getOrNull() ?: return false
        return MessageDigest.isEqual(
            actualSha.toByteArray(Charsets.US_ASCII),
            expectedSha256Lower.toByteArray(Charsets.US_ASCII),
        )
    }

    private fun moveFileAtomically(source: File, target: File) {
        val srcPath = source.toPath()
        val dstPath = target.toPath()
        try {
            Files.move(
                srcPath,
                dstPath,
                StandardCopyOption.REPLACE_EXISTING,
                StandardCopyOption.ATOMIC_MOVE,
            )
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(
                srcPath,
                dstPath,
                StandardCopyOption.REPLACE_EXISTING,
            )
        }
    }

    companion object {
        const val UPDATES_SUBDIR = "updates"
        const val STALE_APK_MAX_AGE_MS = 24L * 3600L * 1000L
        private const val PROGRESS_MIN_INTERVAL_MS = 100L
        private const val USER_AGENT = "ShioriBox-Updater/1.0"
        private const val HEX_ALPHABET = "0123456789abcdef"

        internal fun purgeCachedFile(cacheDir: File, apk: File): Boolean {
            val root = cacheDir.toPath().toAbsolutePath().normalize()
            val updates = root.resolve(UPDATES_SUBDIR)
            val target = apk.toPath().toAbsolutePath()
            if (!ReleaseManifestValidator.isValidApkFileName(apk.name) || target.parent != updates) return false
            if (!Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS) ||
                !Files.isDirectory(updates, LinkOption.NOFOLLOW_LINKS) ||
                !Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS)
            ) return false
            return runCatching { Files.deleteIfExists(target) }.getOrDefault(false)
        }

        fun defaultHttpClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .followRedirects(true)
            .build()

        private fun toLowerHex(bytes: ByteArray): String = buildString(bytes.size * 2) {
            for (b in bytes) {
                val n = b.toInt() and 0xff
                append(HEX_ALPHABET[n ushr 4])
                append(HEX_ALPHABET[n and 0x0f])
            }
        }
    }
}
