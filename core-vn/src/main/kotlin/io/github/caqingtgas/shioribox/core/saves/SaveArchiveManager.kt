package io.github.caqingtgas.shioribox.core.saves

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.FileVisitResult
import java.nio.file.SimpleFileVisitor
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** shioribox-save-v1: manifest.json and regular payloads at saves/<SaveRootType>/<relativePath>. */
object SaveArchiveManager {
    private const val FORMAT = "shioribox-save-v1"
    private const val MANIFEST = "manifest.json"
    private const val MAX_FILES = 20_000
    private const val MAX_ENTRIES = 50_000
    private const val MAX_MANIFEST_BYTES = 16L * 1024 * 1024
    private const val MAX_FILE_BYTES = 512L * 1024 * 1024
    private const val MAX_TOTAL_BYTES = 2L * 1024 * 1024 * 1024
    private val sha = Regex("[0-9a-fA-F]{64}")
    private val json = Json { encodeDefaults = true; ignoreUnknownKeys = true }

    fun exportZip(
        outputZip: File,
        gameId: String,
        gameTitle: String,
        sourceDevice: String,
        locations: List<SaveLocationSummary>,
        rootDirs: Map<SaveRootType, File>
    ): SaveArchiveManifest {
        require(gameId.isNotBlank()) { "Save archive needs a game ID" }
        val requestedOutput = outputZip.absoluteFile
        val output = requestedOutput.parentFile.canonicalFile.toPath().resolve(requestedOutput.name)
        val files = sortedMapOf<String, SourceFile>()
        val portablePaths = hashSetOf<String>()
        for (location in locations) {
            val root = configuredRoot(rootDirs, location.rootType)
            val selected = SavePaths.guardedResolve(root, location.relativePath)
            require(Files.exists(selected, NOFOLLOW_LINKS)) { "Selected save location no longer exists" }
            require(selected == location.absolutePath.let { File(it).canonicalFile.toPath() }) { "Save location no longer matches its selected root" }
            Files.walkFileTree(selected, object : SimpleFileVisitor<Path>() {
                override fun visitFile(path: Path, attrs: BasicFileAttributes): FileVisitResult {
                    if (!attrs.isRegularFile || path == output) return FileVisitResult.CONTINUE
                    val relative = SavePaths.relative(root, path)
                    if (SavePaths.isProtected(relative)) return FileVisitResult.CONTINUE
                    SavePaths.parts(relative)
                    val key = archiveName(location.rootType, relative)
                    if (key !in files) {
                        require(portablePaths.add(portable(key)) && files.size < MAX_FILES) { "Too many saves or duplicate portable paths" }
                        files[key] = SourceFile(location.rootType, relative, path)
                    }
                    return FileVisitResult.CONTINUE
                }
            })
        }

        val now = System.currentTimeMillis()
        Files.createDirectories(output.parent)
        val temp = Files.createTempFile(output.parent, ".shioribox-export-", ".tmp")
        try {
            val manifest: SaveArchiveManifest
            ZipOutputStream(Files.newOutputStream(temp).buffered()).use { zip ->
                var totalBytes = 0L
                val entries = files.map { (name, source) ->
                    zip.putNextEntry(ZipEntry(name).apply { time = now })
                    val checksum = Files.newInputStream(source.path, NOFOLLOW_LINKS).use { input ->
                        transfer(input, zip, minOf(MAX_FILE_BYTES, MAX_TOTAL_BYTES - totalBytes), hash = true)
                    }
                    zip.closeEntry()
                    totalBytes += checksum.bytes
                    SaveArchiveEntry(source.type, source.relative, checksum.bytes, checksum.sha256)
                }
                manifest = SaveArchiveManifest(1, gameId, gameTitle, now, sourceDevice, entries)
                val element = json.encodeToJsonElement(SaveArchiveManifest.serializer(), manifest) as JsonObject
                val metadata = JsonObject(linkedMapOf("format" to JsonPrimitive(FORMAT)) + element)
                    .toString().toByteArray(Charsets.UTF_8)
                require(metadata.size <= MAX_MANIFEST_BYTES) { "Save manifest is too large" }
                zip.putNextEntry(ZipEntry(MANIFEST).apply { time = now })
                zip.write(metadata)
                zip.closeEntry()
            }
            replace(temp, output)
            return manifest
        } finally {
            Files.deleteIfExists(temp)
        }
    }

    fun importZip(inputZip: File, targetRootDirs: Map<SaveRootType, File>, backupDir: File): SaveArchiveManifest {
        val stage = Files.createTempDirectory("shioribox-vnsave-")
        try {
            val (manifest, payloads) = stageArchive(inputZip, stage)
            val targets = planTargets(manifest, payloads, targetRootDirs)
            val old = targets.filter { Files.exists(it.path, NOFOLLOW_LINKS) }
            val backup = if (old.isEmpty()) null else backupExisting(old, backupDir)
            val written = mutableListOf<Target>()
            try {
                for (target in targets) {
                    check(SavePaths.guardedResolve(target.root, target.entry.relativePath) == target.path)
                    Files.createDirectories(target.path.parent)
                    check(SavePaths.guardedResolve(target.root, target.entry.relativePath) == target.path)
                    writeAtomically(target.stage, target.path)
                    written.add(target)
                }
            } catch (failure: Exception) {
                for (target in written.asReversed()) {
                    try {
                        check(SavePaths.guardedResolve(target.root, target.entry.relativePath) == target.path)
                        val previous = backup?.get(target.path)
                        if (previous != null) writeAtomically(previous, target.path)
                        else Files.deleteIfExists(target.path)
                    } catch (rollbackFailure: Exception) {
                        failure.addSuppressed(rollbackFailure)
                    }
                }
                throw failure
            }
            return manifest
        } finally {
            // The private staging directory uses only our own generated filenames.
            try { stage.toFile().deleteRecursively() } catch (_: SecurityException) { /* do not mask import errors */ }
        }
    }

    private fun stageArchive(inputZip: File, scratch: Path): Pair<SaveArchiveManifest, Map<String, Payload>> {
        val candidates = linkedMapOf<String, Payload>()
        val used = hashSetOf<String>()
        val directories = linkedSetOf<String>()
        var manifest: SaveArchiveManifest? = null
        var bytes = 0L
        ZipInputStream(inputZip.inputStream().buffered(), Charsets.UTF_8).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                val name = if (entry.isDirectory) entry.name.removeSuffix("/") else entry.name
                SavePaths.parts(name)
                require(used.size < MAX_ENTRIES && used.add(portable(name))) { "Duplicate ZIP path or ZIP entry limit exceeded" }
                when {
                    entry.isDirectory -> {
                        require(zip.read() == -1) { "Unexpected data in ZIP directory" }
                        directories.add(name)
                    }
                    name == MANIFEST -> {
                        val buffer = ByteArrayOutputStream()
                        transfer(zip, buffer, MAX_MANIFEST_BYTES)
                        val decoded = json.parseToJsonElement(buffer.toString("UTF-8")) as? JsonObject
                            ?: throw IllegalArgumentException("Invalid save manifest")
                        require(decoded["format"] == null || decoded["format"] == JsonPrimitive(FORMAT)) { "Unsupported save archive format" }
                        require(decoded["schemaVersion"] == JsonPrimitive(1)) { "Unsupported save schema version" }
                        val parsed = json.decodeFromJsonElement(SaveArchiveManifest.serializer(), decoded)
                        require(parsed.schemaVersion == 1 && parsed.gameId.isNotBlank() && parsed.entries.size <= MAX_FILES) {
                            "Unsupported or invalid save manifest"
                        }
                        manifest = parsed
                    }
                    else -> {
                        val segments = SavePaths.parts(name)
                        require(segments.size >= 3 && segments[0] == "saves" && SaveRootType.entries.any { it.name == segments[1] }) {
                            "Unexpected file in save archive"
                        }
                        require(candidates.size < MAX_FILES) { "Save file limit exceeded" }
                        val file = scratch.resolve(candidates.size.toString())
                        val result = Files.newOutputStream(file).buffered().use {
                            transfer(zip, it, minOf(MAX_FILE_BYTES, MAX_TOTAL_BYTES - bytes), hash = true)
                        }
                        bytes += result.bytes
                        candidates[name] = Payload(file, result)
                    }
                }
                zip.closeEntry()
            }
        }
        val result = requireNotNull(manifest) { "Save manifest is missing" }
        val described = hashSetOf<String>()
        val declaredDirs = hashSetOf<String>()
        for (entry in result.entries) {
            SavePaths.parts(entry.relativePath)
            val name = archiveName(entry.rootType, entry.relativePath)
            require(described.add(portable(name)) && entry.sizeBytes in 0..MAX_FILE_BYTES && sha.matches(entry.sha256)) { "Invalid save manifest entry" }
            val actual = requireNotNull(candidates[name]) { "A manifest file is missing in the ZIP" }
            require(actual.checksum.bytes == entry.sizeBytes && actual.checksum.sha256.equals(entry.sha256, true)) {
                "Save file size or SHA-256 mismatch"
            }
            var parent = name.substringBeforeLast('/')
            while (parent.isNotEmpty()) {
                declaredDirs.add(parent)
                parent = parent.substringBeforeLast('/', "")
            }
        }
        require(described == candidates.keys.mapTo(hashSetOf(), ::portable) && directories.all { it in declaredDirs }) {
            "Unlisted entries in save archive"
        }
        return result to candidates
    }

    private fun planTargets(
        manifest: SaveArchiveManifest, payloads: Map<String, Payload>, rootDirs: Map<SaveRootType, File>
    ): List<Target> {
        val files = hashSetOf<String>()
        val dirs = mutableMapOf<String, Path>()
        val directoryIndex = SavePaths.DirectoryIndex()
        val roots = mutableMapOf<SaveRootType, Path>()
        return manifest.entries.map { entry ->
            require(!SavePaths.isProtected(entry.relativePath)) { "Cannot restore a program or control file from a save archive" }
            val root = roots.getOrPut(entry.rootType) { configuredRoot(rootDirs, entry.rootType) }
            val path = SavePaths.guardedResolve(root, entry.relativePath, directoryIndex)
            require(!Files.exists(path, NOFOLLOW_LINKS) || Files.isRegularFile(path, NOFOLLOW_LINKS)) {
                "Save target is not a regular file"
            }
            val key = portable(path.toString())
            require(files.add(key) && key !in dirs) { "Multiple entries resolve to the same save target" }
            var parent = path.parent
            while (parent != null) {
                val parentKey = portable(parent.toString())
                require(parentKey !in files) { "A save file conflicts with a destination directory" }
                val previous = dirs.putIfAbsent(parentKey, parent)
                require(previous == null || previous == parent) { "Ambiguous normalized save directory" }
                parent = parent.parent
            }
            Target(root, path, entry, payloads.getValue(archiveName(entry.rootType, entry.relativePath)).file)
        }
    }

    private fun backupExisting(targets: List<Target>, backupDir: File): Map<Path, Path> {
        val base = backupDir.canonicalFile.toPath()
        require(targets.none { base.startsWith(it.path) }) { "Save backup path overlaps an imported file" }
        Files.createDirectories(base)
        val dir = Files.createTempDirectory(base, "save-backup-${System.currentTimeMillis()}-")
        return try {
            targets.associate { target ->
                check(SavePaths.guardedResolve(target.root, target.entry.relativePath) == target.path)
                val copy = SavePaths.guardedResolve(dir, "${target.entry.rootType.name}/${target.entry.relativePath}")
                Files.createDirectories(copy.parent)
                Files.newInputStream(target.path, NOFOLLOW_LINKS).use { source ->
                    Files.newOutputStream(copy).use { source.copyTo(it) }
                }
                Files.setLastModifiedTime(copy, Files.getLastModifiedTime(target.path, NOFOLLOW_LINKS))
                target.path to copy
            }
        } catch (failure: Exception) {
            dir.toFile().deleteRecursively()
            throw failure
        }
    }

    private data class SourceFile(val type: SaveRootType, val relative: String, val path: Path)
    private data class Payload(val file: Path, val checksum: Checksum)
    private data class Target(val root: Path, val path: Path, val entry: SaveArchiveEntry, val stage: Path)
    private data class Checksum(val bytes: Long, val sha256: String)

    private fun configuredRoot(roots: Map<SaveRootType, File>, type: SaveRootType): Path {
        val configured = requireNotNull(roots[type]) { "Save root is not configured: $type" }
        val resolved = SavePaths.resolveConfiguredRoot(configured.toPath().toAbsolutePath().normalize())
        require(!Files.isSymbolicLink(resolved)) { "Save root cannot be a symbolic link" }
        return resolved.toFile().canonicalFile.toPath()
    }

    private fun archiveName(type: SaveRootType, relative: String): String = "saves/${type.name}/$relative"
    private fun portable(name: String) = SavePaths.portable(name)

    private fun transfer(source: InputStream, output: OutputStream, limit: Long, hash: Boolean = false): Checksum {
        val md = if (hash) MessageDigest.getInstance("SHA-256") else null
        val chunk = ByteArray(64 * 1024)
        var bytes = 0L
        while (true) {
            val count = source.read(chunk)
            if (count < 0) break
            if (count == 0) continue
            bytes += count
            if (bytes > limit) throw IOException("Save archive exceeds the uncompressed size limit")
            output.write(chunk, 0, count)
            md?.update(chunk, 0, count)
        }
        return Checksum(bytes, md?.digest()?.joinToString("") { (it.toInt() and 255).toString(16).padStart(2, '0') }.orEmpty())
    }

    private fun writeAtomically(source: Path, target: Path) {
        val temp = Files.createTempFile(target.parent, ".shioribox-save-", ".tmp")
        try {
            Files.copy(source, temp, REPLACE_EXISTING)
            replace(temp, target)
        } finally {
            Files.deleteIfExists(temp)
        }
    }

    private fun replace(source: Path, target: Path) {
        try { Files.move(source, target, REPLACE_EXISTING, ATOMIC_MOVE) }
        catch (_: AtomicMoveNotSupportedException) { Files.move(source, target, REPLACE_EXISTING) }
    }
}
