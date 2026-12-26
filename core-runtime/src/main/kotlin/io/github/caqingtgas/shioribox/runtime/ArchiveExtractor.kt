package io.github.caqingtgas.shioribox.runtime

import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.tukaani.xz.XZInputStream
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.io.InputStream
import java.nio.file.FileVisitResult
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributes
import java.util.zip.GZIPInputStream
import java.util.zip.ZipInputStream

/**
 * Hardened archive extraction, symlink-safe recursive deletion, and no-follow file-writing utilities.
 *
 * Security invariants enforced:
 * - Rejects relative path traversal (`..`), NUL bytes, and escaping entries in TAR/ZIP.
 * - Rejects symlink traversal during directory/file writes via `NOFOLLOW_LINKS` ancestor checks.
 * - Allows relative symlinks ONLY when iterative multi-hop resolution stays strictly inside `destDir`.
 * - Allows absolute symlinks ONLY for immutable Android `/system/lib64/<name>.so*` targets
 *   (required by upstream Bionic imagefs for libc.so / libdl.so / libm.so).
 * - Handles TAR hardlinks safely inside `destDir` with full no-symlink ancestor verification on target.
 * - Rejects special device / FIFO TAR entries.
 * - Provides `deleteRecursivelyNoFollow` via `Files.walkFileTree` (never descends into symlink targets).
 */
object ArchiveExtractor {

    private val ALLOWED_ANDROID_SYS_LIB_SYMLINK =
        Regex("^/system/lib64/[A-Za-z0-9._+-]+\\.so(\\.[0-9]+)*$")

    private const val MAX_SYMLINK_HOPS = 16

    fun sanitizeDisplayName(raw: String?): String {
        val candidate = raw
            ?.substringAfterLast('/')
            ?.substringAfterLast('\\')
            ?.replace('\u0000', '_')
            ?.trim()
            .orEmpty()
        return if (candidate.isBlank() || candidate == "." || candidate == "..") {
            "runtime_package.bin"
        } else {
            candidate.take(128)
        }
    }

    fun validateFlatFileName(fileName: String): String {
        if (fileName.isBlank() ||
            fileName == "." ||
            fileName == ".." ||
            fileName.contains('/') ||
            fileName.contains('\\') ||
            fileName.contains('\u0000')
        ) {
            throw SecurityException("离线包清单包含非法文件名：$fileName")
        }
        return fileName
    }

    /**
     * Deletes a file, symlink, or directory tree without EVER following symbolic links.
     */
    fun deleteRecursivelyNoFollow(target: File) {
        val rootPath = target.toPath()
        if (!Files.exists(rootPath, LinkOption.NOFOLLOW_LINKS) && !Files.isSymbolicLink(rootPath)) {
            return
        }
        if (Files.isSymbolicLink(rootPath) || !Files.isDirectory(rootPath, LinkOption.NOFOLLOW_LINKS)) {
            Files.deleteIfExists(rootPath)
            return
        }
        Files.walkFileTree(
            rootPath,
            object : SimpleFileVisitor<Path>() {
                override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                    Files.deleteIfExists(file)
                    return FileVisitResult.CONTINUE
                }

                override fun postVisitDirectory(dir: Path, exc: IOException?): FileVisitResult {
                    if (exc != null) throw exc
                    Files.deleteIfExists(dir)
                    return FileVisitResult.CONTINUE
                }
            },
        )
    }

    /**
     * Copies a directory tree into [destDir] without following symlinks and verifying every symlink
     * inside [srcDir] stays strictly within allowed boundaries BEFORE copying.
     *
     * Note: We intentionally validate [srcRoot] (and each individual copied symlink target against
     * [dstRoot]) rather than re-scanning unrelated pre-existing symlinks in [destRootDir], because
     * live Wine prefixes legitimately contain `dosdevices/z: -> /`, `dosdevices/d: -> /storage/...`,
     * and Wine builtin DLL symlinks under `system32/` created by the runtime manager.
     */
    fun copyTreeSafelyNoFollow(
        srcDir: File,
        destRootDir: File,
        destDir: File,
        overwriteExisting: Boolean = false,
        preserveExistingPredicate: (String) -> Boolean = { false },
        symlinkCreator: (File, String) -> Unit = { linkFile, target ->
            Files.createSymbolicLink(linkFile.toPath(), java.nio.file.Paths.get(target))
        },
    ) {
        val srcRoot = srcDir.toPath().toAbsolutePath().normalize()
        val dstRoot = destRootDir.toPath().toAbsolutePath().normalize()
        val dstBase = destDir.toPath().toAbsolutePath().normalize()
        if (!dstBase.startsWith(dstRoot)) {
            throw SecurityException("复制目标越出允许根目录：$destDir")
        }
        if (!Files.isDirectory(srcRoot, LinkOption.NOFOLLOW_LINKS)) return

        // Validate ALL single-hop and multi-hop symlink chains in the source staging tree BEFORE writing anything
        verifyAllSymlinksStayInsideRoot(srcRoot)

        val copiedSymlinks = mutableListOf<Path>()

        Files.walkFileTree(
            srcRoot,
            object : SimpleFileVisitor<Path>() {
                override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
                    val rel = srcRoot.relativize(dir)
                    val outDir = dstBase.resolve(rel).normalize()
                    ensureRealDirectoriesInsideRoot(dstRoot, outDir)
                    return FileVisitResult.CONTINUE
                }

                override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                    val rel = srcRoot.relativize(file)
                    val relUnix = rel.toString().replace('\\', '/')
                    val outPath = dstBase.resolve(rel).normalize()
                    val alreadyExists = Files.exists(outPath, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(outPath)
                    if (alreadyExists && (!overwriteExisting || preserveExistingPredicate(relUnix))) {
                        return FileVisitResult.CONTINUE
                    }
                    ensureRealDirectoriesInsideRoot(dstRoot, outPath.parent!!)
                    when {
                        attrs.isSymbolicLink -> {
                            val linkTarget = Files.readSymbolicLink(file).toString()
                            validateSymlinkTarget(dstRoot, outPath, linkTarget)
                            if (alreadyExists) Files.deleteIfExists(outPath)
                            symlinkCreator(outPath.toFile(), linkTarget)
                            copiedSymlinks.add(outPath)
                        }

                        attrs.isRegularFile -> {
                            safeCopyFileNoFollow(file.toFile(), destRootDir, outPath.toFile())
                            if (file.toFile().canExecute()) {
                                outPath.toFile().setExecutable(true, false)
                            }
                        }
                    }
                    return FileVisitResult.CONTINUE
                }
            },
        )
        for (sym in copiedSymlinks) {
            resolveSymlinkBounded(dstRoot, sym)
        }
    }

    fun assertNoSymlinkAncestors(rootDir: File, target: File) {
        val rootPath = rootDir.toPath().toAbsolutePath().normalize()
        val targetPath = target.toPath().toAbsolutePath().normalize()
        if (!targetPath.startsWith(rootPath)) {
            throw SecurityException("目标路径越出允许根目录：$target")
        }
        var current = rootPath
        if (Files.isSymbolicLink(current)) {
            throw SecurityException("根目录本身为符号链接：$current")
        }
        val rel = rootPath.relativize(targetPath)
        for (i in 0 until rel.nameCount) {
            val part = rel.getName(i).toString()
            if (part.isEmpty()) continue
            current = current.resolve(part)
            if (i < rel.nameCount - 1 && Files.isSymbolicLink(current)) {
                throw SecurityException("检测到非法符号链接父目录：$current")
            }
        }
    }

    internal fun createDirectoriesNoFollow(rootDir: File, targetDir: File) {
        val rootPath = rootDir.toPath().toAbsolutePath().normalize()
        if (!Files.isDirectory(rootPath, LinkOption.NOFOLLOW_LINKS)) {
            throw SecurityException("根路径不是普通目录：$rootPath")
        }
        ensureRealDirectoriesInsideRoot(rootPath, targetDir.toPath().toAbsolutePath().normalize())
    }

    fun safeWriteTextNoFollow(rootDir: File, target: File, content: String) {
        safeWriteBytesNoFollow(rootDir, target, content.toByteArray(Charsets.UTF_8))
    }

    fun writeTextIfChangedNoFollow(rootDir: File, target: File, content: String): Boolean {
        val targetPath = checkedFileTarget(rootDir, target)
        val expected = content.toByteArray(Charsets.UTF_8)
        if (Files.isRegularFile(targetPath, LinkOption.NOFOLLOW_LINKS)) {
            val matches = runCatching {
                Files.newInputStream(targetPath, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)
                    .buffered().use { input ->
                        expected.all { input.read() == (it.toInt() and 0xff) } && input.read() == -1
                    }
            }.getOrDefault(false)
            if (matches) return false
        }
        safeWriteTextNoFollow(rootDir, target, content)
        return true
    }

    private fun checkedFileTarget(rootDir: File, target: File): Path {
        val rootPath = rootDir.toPath().toAbsolutePath().normalize()
        val targetPath = target.toPath().toAbsolutePath().normalize()
        if (targetPath == rootPath || !targetPath.startsWith(rootPath)) throw SecurityException("目标文件越界：$target")
        assertNoSymlinkAncestors(rootDir, targetPath.toFile())
        return targetPath
    }

    fun safeWriteBytesNoFollow(rootDir: File, target: File, bytes: ByteArray) {
        replaceRegularFile(rootDir, target) { output -> output.write(bytes) }
    }

    fun safeCopyFileNoFollow(source: File, rootDir: File, target: File) {
        require(Files.isRegularFile(source.toPath(), LinkOption.NOFOLLOW_LINKS)) {
            "源文件不是普通文件：${source.name}"
        }
        replaceRegularFile(rootDir, target) { output ->
            Files.newInputStream(source.toPath(), LinkOption.NOFOLLOW_LINKS).use { input -> input.copyTo(output) }
        }
    }

    // Replace the directory entry, never truncate the target inode. This also protects an old hardlink.
    private fun replaceRegularFile(root: File, target: File, write: (java.io.OutputStream) -> Unit) {
        val path = checkedFileTarget(root, target)
        Files.createDirectories(root.toPath())
        createDirectoriesNoFollow(root, path.parent.toFile())
        if (Files.exists(path, LinkOption.NOFOLLOW_LINKS) &&
            !Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) && !Files.isSymbolicLink(path)
        ) throw SecurityException("目标不是普通文件：$target")
        val temp = Files.createTempFile(path.parent, ".shiori-file-", ".tmp")
        try {
            Files.newOutputStream(temp, LinkOption.NOFOLLOW_LINKS).use(write)
            try {
                Files.move(temp, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(temp, path, StandardCopyOption.REPLACE_EXISTING)
            }
        } finally {
            Files.deleteIfExists(temp)
        }
    }

    private fun ensureRealDirectoriesInsideRoot(rootPath: Path, dirPath: Path) {
        if (!dirPath.startsWith(rootPath)) {
            throw SecurityException("目录越出允许根目录：$dirPath")
        }
        if (dirPath == rootPath) {
            Files.createDirectories(rootPath)
            return
        }
        val rel = rootPath.relativize(dirPath)
        var current = rootPath
        for (i in 0 until rel.nameCount) {
            val part = rel.getName(i).toString()
            if (part.isEmpty()) continue
            current = current.resolve(part)
            if (Files.isSymbolicLink(current)) {
                throw SecurityException("拒绝穿越符号链接目录：$current")
            }
            if (!Files.exists(current, LinkOption.NOFOLLOW_LINKS)) {
                Files.createDirectory(current)
            } else if (!Files.isDirectory(current, LinkOption.NOFOLLOW_LINKS)) {
                throw SecurityException("路径前缀不是目录：$current")
            }
        }
    }

    private fun normalizeArchiveEntryName(rawName: String): String {
        if (rawName.contains('\u0000') || rawName.contains('\\')) {
            throw SecurityException("归档条目包含非法字符：$rawName")
        }
        val stripped = rawName.trimStart('/').removePrefix("./")
        val segments = stripped.split('/').filter { it.isNotEmpty() && it != "." }
        if (segments.any { it == ".." }) {
            throw SecurityException("检测到非法归档路径穿越：$rawName")
        }
        return segments.joinToString("/")
    }

    fun validateSymlinkTarget(rootPath: Path, linkPath: Path, linkTarget: String) {
        if (linkTarget.isBlank() || linkTarget.contains('\u0000')) {
            throw SecurityException("检测到非法符号链接目标：$linkTarget")
        }
        if (linkTarget.startsWith("/")) {
            if (!ALLOWED_ANDROID_SYS_LIB_SYMLINK.matches(linkTarget) || linkTarget.contains("..")) {
                throw SecurityException("拒绝指向容器外部绝对路径的符号链接：$linkTarget")
            }
            return
        }
        val resolved = (linkPath.parent ?: rootPath).resolve(linkTarget).normalize()
        if (!resolved.startsWith(rootPath)) {
            throw SecurityException("拒绝越出容器根目录的符号链接：$linkTarget")
        }
    }

    /**
     * Walks the entire extracted tree without following symlinks and verifies that NO single-hop or
     * multi-hop symlink chain can resolve outside [rootPath] (except the 3 whitelisted Android
     * `/system/lib64/<name>.so` read-only library symlinks).
     */
    fun verifyAllSymlinksStayInsideRoot(rootPath: Path) {
        val normRoot = rootPath.toAbsolutePath().normalize()
        Files.walkFileTree(
            normRoot,
            object : SimpleFileVisitor<Path>() {
                override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                    if (attrs.isSymbolicLink) {
                        resolveSymlinkBounded(normRoot, file)
                    }
                    return FileVisitResult.CONTINUE
                }
            },
        )
    }

    private fun resolveSymlinkBounded(rootPath: Path, startLink: Path) {
        var current = startLink.toAbsolutePath().normalize()
        var hops = 0

        while (true) {
            if (hops > MAX_SYMLINK_HOPS) {
                throw SecurityException("检测到符号链接循环或跳数过深：$startLink")
            }
            val targetStr = Files.readSymbolicLink(current).toString()
            if (targetStr.isBlank() || targetStr.contains('\u0000')) {
                throw SecurityException("检测到非法符号链接目标：$targetStr")
            }
            if (targetStr.startsWith("/")) {
                if (hops == 0 && ALLOWED_ANDROID_SYS_LIB_SYMLINK.matches(targetStr) && !targetStr.contains("..")) {
                    // Direct read-only Android system library symlink (e.g. usr/lib/libc.so -> /system/lib64/libc.so)
                    return
                }
                throw SecurityException("拒绝符号链接链指向外部绝对路径：$targetStr")
            }

            // Walk component-by-component from current.parent following any intermediate symlink inside rootPath
            val baseDir = current.parent ?: rootPath
            var cursor = baseDir
            val segments = targetStr.split('/').filter { it.isNotEmpty() && it != "." }
            var followedIntermediate = false

            for (idx in segments.indices) {
                val seg = segments[idx]
                cursor = if (seg == "..") {
                    cursor.parent ?: throw SecurityException("符号链接链越出容器根目录：$startLink -> $targetStr")
                } else {
                    cursor.resolve(seg)
                }
                if (!cursor.startsWith(rootPath)) {
                    throw SecurityException("符号链接链越出容器根目录：$startLink -> $targetStr")
                }

                val isLast = idx == segments.lastIndex
                if (Files.isSymbolicLink(cursor)) {
                    if (!isLast) {
                        // Intermediate directory symlink: expand remaining tail onto its target and continue bounded walk
                        hops++
                        if (hops > MAX_SYMLINK_HOPS) {
                            throw SecurityException("检测到中间目录符号链接循环：$startLink")
                        }
                        val midTarget = Files.readSymbolicLink(cursor).toString()
                        if (midTarget.startsWith("/") || midTarget.contains('\u0000')) {
                            throw SecurityException("拒绝中间符号链接指向绝对路径：$midTarget")
                        }
                        val remaining = segments.subList(idx + 1, segments.size).joinToString("/")
                        val nextBase = (cursor.parent ?: rootPath).resolve(midTarget).normalize()
                        if (!nextBase.startsWith(rootPath)) {
                            throw SecurityException("中间符号链接越出容器根目录：$midTarget")
                        }
                        val synthetic = nextBase.resolve(remaining).normalize()
                        if (!synthetic.startsWith(rootPath)) {
                            throw SecurityException("合成符号链接路径越出容器根目录：$startLink")
                        }
                        // Continue resolving from synthetic if it itself is a symlink
                        current = synthetic
                        followedIntermediate = true
                        break
                    } else {
                        hops++
                        current = cursor
                        followedIntermediate = true
                        break
                    }
                }
            }

            if (!followedIntermediate) {
                return
            }
            if (!Files.isSymbolicLink(current)) {
                return
            }
        }
    }

    // One budget per archive, including skipped entries, sparse data and deferred TAR copies.
    private class ExtractionBudget(private var bytes: Long, private var files: Int) {
        private val buffer = ByteArray(64 * 1024)
        fun entry(size: Long) {
            require(files-- > 0) { "归档条目数超限" }
            require(size <= bytes) { "归档解压大小超限" }
        }

        fun consume(count: Long) {
            require(count in 0..bytes) { "归档解压大小超限" }
            bytes -= count
        }

        fun copy(input: InputStream, target: Path?) {
            val output = target?.let {
                if (Files.isDirectory(it, LinkOption.NOFOLLOW_LINKS)) throw SecurityException("目标已存在同名目录：$it")
                Files.deleteIfExists(it)
                Files.newOutputStream(it, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)
            }
            output.use {
                while (true) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    consume(n.toLong())
                    it?.write(buffer, 0, n)
                }
            }
        }
    }

    private fun openTarStream(archiveFile: File): InputStream {
        val raw = BufferedInputStream(FileInputStream(archiveFile))
        try {
            raw.mark(8)
            val header = ByteArray(6)
            val n = raw.read(header)
            raw.reset()

            return when {
                n >= 4 && header[0] == 0x28.toByte() && header[1] == 0xB5.toByte() &&
                    header[2] == 0x2F.toByte() && header[3] == 0xFD.toByte() -> NativeZstdInputStream(raw)
                n >= 6 && header[0] == 0xFD.toByte() && header[1] == 0x37.toByte() &&
                    header[2] == 0x7A.toByte() && header[3] == 0x58.toByte() -> XZInputStream(raw)
                n >= 2 && header[0] == 0x1F.toByte() && header[1] == 0x8B.toByte() -> GZIPInputStream(raw)
                else -> raw
            }

        } catch (failure: Throwable) {
            raw.close()
            throw failure
        }
    }

    private val createLink: (File, String) -> Unit = { linkFile, target ->
        Files.createSymbolicLink(linkFile.toPath(), java.nio.file.Paths.get(target))
    }

    /** Preserve the original trailing-lambda skip predicate and JVM signature. */
    @JvmOverloads
    fun extractTarSafely(
        archiveFile: File,
        destDir: File,
        symlinkCreator: (File, String) -> Unit = createLink,
        skipEntry: (String) -> Boolean = { false },
    ) = extractTarSafely(archiveFile, destDir, symlinkCreator, skipEntry, entryPathFilter = null)

    fun extractTarSafely(
        archiveFile: File,
        destDir: File,
        symlinkCreator: (File, String) -> Unit = createLink,
        skipEntry: (String) -> Boolean = { false },
        entryPathFilter: ((String) -> Boolean)? = null,
        maxExtractedBytes: Long = 4L * 1024 * 1024 * 1024,
        maxEntries: Int = 150_000,
    ) {
        destDir.mkdirs()
        require(Files.isDirectory(destDir.toPath(), LinkOption.NOFOLLOW_LINKS)) { "解压根目录不是普通目录" }
        val budget = ExtractionBudget(maxExtractedBytes, maxEntries)
        val rootPath = destDir.toPath().toAbsolutePath().normalize()

        val decompressed = openTarStream(archiveFile)
        val deferredHardLinks = mutableListOf<Pair<Path, Path>>()

        TarArchiveInputStream(BufferedInputStream(decompressed)).use { tis ->
            while (true) {
                val entry: TarArchiveEntry = tis.nextEntry ?: break
                val cleanName = normalizeArchiveEntryName(entry.name)
                budget.entry(entry.size)
                if (cleanName.isBlank() || skipEntry(cleanName) || entryPathFilter?.invoke(cleanName) == false) {
                    budget.copy(tis, null)
                    continue
                }
                if (entry.isDirectory || entry.isLink || entry.isSymbolicLink) budget.consume(entry.size)
                val outPath = rootPath.resolve(cleanName).normalize()
                if (outPath == rootPath || !outPath.startsWith(rootPath)) {
                    throw SecurityException("检测到非法归档路径穿越：${entry.name}")
                }

                when {
                    entry.isDirectory -> {
                        ensureRealDirectoriesInsideRoot(rootPath, outPath)
                    }

                    entry.isSymbolicLink -> {
                        validateSymlinkTarget(rootPath, outPath, entry.linkName)
                        ensureRealDirectoriesInsideRoot(rootPath, outPath.parent!!)
                        if (Files.exists(outPath, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(outPath)) {
                            Files.delete(outPath)
                        }
                        symlinkCreator(outPath.toFile(), entry.linkName)
                    }

                    entry.isLink -> {
                        val cleanLinkTarget = normalizeArchiveEntryName(entry.linkName)
                        if (cleanLinkTarget.isBlank()) {
                            throw SecurityException("检测到非法 TAR 硬链接目标：${entry.linkName}")
                        }
                        if (skipEntry(cleanLinkTarget) || entryPathFilter?.invoke(cleanLinkTarget) == false) continue
                        val targetPath = rootPath.resolve(cleanLinkTarget).normalize()
                        if (targetPath == rootPath || !targetPath.startsWith(rootPath)) {
                            throw SecurityException("检测到越界 TAR 硬链接：${entry.linkName}")
                        }
                        ensureRealDirectoriesInsideRoot(rootPath, outPath.parent!!)
                        deferredHardLinks += outPath to targetPath
                    }

                    entry.isFile -> {
                        ensureRealDirectoriesInsideRoot(rootPath, outPath.parent!!)
                        budget.copy(tis, outPath)
                        if ((entry.mode and 0x49) != 0) {
                            outPath.toFile().setExecutable(true, false)
                        }
                    }

                    else -> {
                        throw SecurityException("拒绝不支持的特殊 TAR 条目类型：${entry.name}")
                    }
                }
            }
        }

        // Verify ALL single-hop and multi-hop symlink chains strictly stay inside destDir
        verifyAllSymlinksStayInsideRoot(rootPath)

        // Materialize validated TAR hardlinks as safe regular copies after full ancestor & type verification
        for ((linkOutPath, targetPath) in deferredHardLinks) {
            assertNoSymlinkAncestors(destDir, targetPath.toFile())
            if (Files.isSymbolicLink(targetPath) || !Files.isRegularFile(targetPath, LinkOption.NOFOLLOW_LINKS)) {
                throw SecurityException("TAR 硬链接目标不存在或非常规文件：$targetPath")
            }
            require(linkOutPath != targetPath) { "TAR 硬链接指向自身" }
            budget.consume(Files.size(targetPath))
            safeCopyFileNoFollow(targetPath.toFile(), destDir, linkOutPath.toFile())
        }
    }

    @JvmOverloads
    fun extractZipSafely(
        zipFile: File,
        destDir: File,
        entryPathFilter: ((String) -> Boolean)? = null,
        maxExtractedBytes: Long = 4L * 1024 * 1024 * 1024,
        maxEntries: Int = 150_000,
    ) {
        destDir.mkdirs()
        require(Files.isDirectory(destDir.toPath(), LinkOption.NOFOLLOW_LINKS)) { "解压根目录不是普通目录" }
        val budget = ExtractionBudget(maxExtractedBytes, maxEntries)
        val rootPath = destDir.toPath().toAbsolutePath().normalize()
        ZipInputStream(BufferedInputStream(FileInputStream(zipFile))).use { zis ->
            while (true) {
                val entry = zis.nextEntry ?: break
                val cleanName = normalizeArchiveEntryName(entry.name)
                budget.entry(entry.size)
                if (cleanName.isBlank() || entryPathFilter?.invoke(cleanName) == false) {
                    budget.copy(zis, null)
                    continue
                }
                val outPath = rootPath.resolve(cleanName).normalize()
                if (outPath == rootPath || !outPath.startsWith(rootPath)) {
                    throw SecurityException("检测到非法 ZIP 路径穿越：${entry.name}")
                }
                if (entry.isDirectory) {
                    budget.copy(zis, null)
                    ensureRealDirectoriesInsideRoot(rootPath, outPath)
                } else {
                    ensureRealDirectoriesInsideRoot(rootPath, outPath.parent!!)
                    budget.copy(zis, outPath)
                }
            }
        }
    }
}
