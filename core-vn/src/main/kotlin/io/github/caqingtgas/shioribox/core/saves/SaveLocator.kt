package io.github.caqingtgas.shioribox.core.saves

import java.io.File
import java.io.IOException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import java.util.Locale

object SaveLocator {
    @JvmOverloads
    fun locateSaves(
        gameDir: File,
        winePrefixDriveC: File,
        wineUser: String = "xuser",
        extraHints: List<String> = emptyList(),
        webViewDataDir: File? = null,
    ): List<SaveLocationSummary> {
        require(SavePaths.parts(wineUser).size == 1) { "Invalid Wine profile name" }
        val gameRoot = gameDir.canonicalFile.toPath()
        val driveC = winePrefixDriveC.canonicalFile.toPath()
        val userRoot = casePath(driveC, listOf("users", wineUser))
        val roots = linkedMapOf(SaveRootType.GAME_DIR to gameRoot)
        if (userRoot != null) {
            val profilePaths = linkedMapOf(
                SaveRootType.APPDATA_ROAMING to listOf("AppData", "Roaming"),
                SaveRootType.APPDATA_LOCAL to listOf("AppData", "Local"),
                SaveRootType.APPDATA_LOCALLOW to listOf("AppData", "LocalLow"),
                SaveRootType.DOCUMENTS to listOf("Documents"),
                SaveRootType.SAVED_GAMES to listOf("Saved Games")
            )
            for ((type, segments) in profilePaths) casePath(userRoot, segments)?.let { roots[type] = it }
        }

        if (webViewDataDir != null && Files.isDirectory(webViewDataDir.toPath(), NOFOLLOW_LINKS)) {
            roots[SaveRootType.WEBVIEW_DATA] = webViewDataDir.canonicalFile.toPath()
        }
        // Untyped single names are title aliases for profile lookup, never paths under the game.
        val (aliasHints, paths) = extraHints.mapNotNull(::parseHint).partition { it.type == null && it.parts.size == 1 }
        val aliases = buildSet {
            add(gameDir.name.key())
            for (child in children(gameRoot)) {
                val file = child.toFile()
                if (file.extension.equals("exe", true) && Files.isRegularFile(child, NOFOLLOW_LINKS)) {
                    val alias = file.nameWithoutExtension.key()
                    if (alias !in GENERIC_EXE && alias.length >= 3) add(alias)
                }
                if (file.name.endsWith("_Data", true) && Files.isDirectory(child, NOFOLLOW_LINKS)) {
                    val name = file.name.dropLast(5).key()
                    if (name !in GENERIC_EXE && name.length >= 3) add(name)
                }
            }
            for (hint in aliasHints) add(hint.parts.single().key())
        }.filter { it.isNotBlank() }.toSet()

        return roots.flatMap { (type, root) ->
            val proposed = linkedSetOf<Path>()
            for (hint in paths) if (hint.type == null || hint.type == type) {
                casePath(root, hint.parts)?.let { proposed.add(it) }
            }
            when (type) {
                SaveRootType.GAME_DIR -> {
                    fun matchKnown(dir: Path) {
                        children(dir).filter { it.fileName.toString().key() in SAVE_DIR_NAMES && Files.isDirectory(it, NOFOLLOW_LINKS) }
                            .forEach { proposed.add(it) }
                    }
                    matchKnown(root)
                    casePath(root, listOf("data"))?.let(::matchKnown)
                    children(root).filter { path ->
                        Files.isRegularFile(path, NOFOLLOW_LINKS) && path.toFile().extension.key() in SAVE_EXTENSIONS
                    }.forEach { proposed.add(it) }
                }
                SaveRootType.WEBVIEW_DATA -> proposed.addAll(children(root))
                else -> scanProfile(root, aliases, proposed)
            }
            val unique = mutableListOf<Path>()
            for (path in proposed.sortedWith(compareBy({ it.nameCount }, { it.toString() }))) {
                if (unique.none { path.startsWith(it) }) unique.add(path)
            }
            unique.mapNotNull { summarize(type, root, it) }
        }.sortedWith(compareBy({ it.rootType.ordinal }, { it.relativePath.key() }, { it.relativePath }))
    }

    private data class Hint(val type: SaveRootType?, val parts: List<String>)

    private fun parseHint(raw: String): Hint? {
        val type = raw.substringBefore(':', "").uppercase(Locale.ROOT).let { name -> SaveRootType.entries.find { it.name == name } }
        val text = (if (type != null) raw.substringAfter(':') else raw).replace('\\', '/')
        return try { Hint(type, SavePaths.parts(text)) } catch (_: IllegalArgumentException) { null }
    }

    private fun scanProfile(root: Path, aliases: Set<String>, results: MutableSet<Path>) {
        if (aliases.isEmpty()) return
        // A prefix may be shared by several titles. Do not collect unrelated profile data.
        var remaining = 4096
        fun visit(dir: Path, level: Int) {
            for (child in children(dir)) {
                if (--remaining < 0) return
                val name = child.fileName.toString().key()
                if (!Files.isDirectory(child, NOFOLLOW_LINKS) || name in IGNORED_PROFILE_DIRS) continue
                if (name in aliases || name.replace(REN_PY_SUFFIX, "") in aliases) {
                    results.add(child)
                } else if (level < 3) visit(child, level + 1)
            }
        }
        visit(root, 1)
    }

    private fun summarize(type: SaveRootType, root: Path, path: Path): SaveLocationSummary? {
        val relative = SavePaths.relative(root, path)
        try { SavePaths.parts(relative) } catch (_: IllegalArgumentException) { return null }
        var files = 0
        var bytes = 0L
        var modified = Long.MIN_VALUE
        try {
            Files.walkFileTree(path, object : SimpleFileVisitor<Path>() {
                override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                    if (attrs.isRegularFile && !SavePaths.isProtected(SavePaths.relative(root, file))) {
                        files++
                        bytes += attrs.size()
                        modified = maxOf(modified, attrs.lastModifiedTime().toMillis())
                    }
                    return FileVisitResult.CONTINUE
                }
                override fun visitFileFailed(file: Path, exc: IOException): FileVisitResult = FileVisitResult.CONTINUE
            })
        } catch (_: IOException) { return null }
        return if (files == 0) null else SaveLocationSummary(type, relative, path.toString(), files, bytes, modified)
    }

    private fun casePath(root: Path, segments: List<String>): Path? = segments.fold(root as Path?) { current, piece ->
        current?.let(::children)?.firstOrNull { it.fileName.toString().key() == piece.key() }
    }

    private fun children(dir: Path): List<Path> = try {
        if (!Files.isDirectory(dir, NOFOLLOW_LINKS)) emptyList() else Files.newDirectoryStream(dir).use { entries ->
            entries.filterNot(Files::isSymbolicLink)
                .sortedWith(compareBy({ it.fileName.toString().key() }, { it.fileName.toString() }))
        }
    } catch (_: IOException) { emptyList() }

    private fun String.key() = SavePaths.portable(this)
    private val REN_PY_SUFFIX = Regex("[-_][0-9]{6,}$")
    private val SAVE_DIR_NAMES = setOf("save", "saves", "savedata", "save_data", "save data", "userdata", "user_data", "saved games")
    private val SAVE_EXTENSIONS = setOf("sav", "save", "rpgsave", "rmmzsave", "rvdata", "rvdata2", "rxdata", "lsd", "ksd", "kdt")
    private val GENERIC_EXE = setOf("game", "main", "start", "launcher", "setup", "unins000", "dxsetup", "config")
    private val IGNORED_PROFILE_DIRS = setOf("temp", "cache", "microsoft", "packages", "d3dscache", "crashdumps")
}
