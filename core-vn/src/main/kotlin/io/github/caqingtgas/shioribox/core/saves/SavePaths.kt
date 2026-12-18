package io.github.caqingtgas.shioribox.core.saves

import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path

internal object SavePaths {
    private const val MAX_PATH_LENGTH = 1024
    private const val MAX_COMPONENTS = 40
    private val deviceName = Regex("""(?i)(?:con|prn|aux|nul|com[1-9¹²³]|lpt[1-9¹²³])(?:\..*)?""")

    fun parts(relative: String): List<String> {
        require(relative.length in 1..MAX_PATH_LENGTH) { "Invalid save path length" }
        val parts = relative.split('/')
        require(parts.size <= MAX_COMPONENTS && parts.all { component ->
            component.length in 1..255 && component != "." && component != ".." &&
                !component.endsWith('.') && !component.endsWith(' ') &&
                component.none { it.isISOControl() || it in "\\:<>\"|?*" } && !deviceName.matches(component)
        }) { "Unsafe relative path in save archive" }
        return parts
    }

    fun guardedResolve(root: Path, relative: String): Path {
        val parts = parts(relative)
        require(!Files.isSymbolicLink(root) && (!Files.exists(root, NOFOLLOW_LINKS) || Files.isDirectory(root, NOFOLLOW_LINKS))) {
            "Save root must be a directory"
        }
        var cursor = root
        for ((index, part) in parts.withIndex()) {
            cursor = existingCase(cursor, part)
            require(cursor.startsWith(root) && !Files.isSymbolicLink(cursor)) { "Save path escapes selected root or traverses a symbolic link" }
            if (index < parts.lastIndex && Files.exists(cursor, NOFOLLOW_LINKS)) {
                require(Files.isDirectory(cursor, NOFOLLOW_LINKS)) { "Save parent is not a directory" }
            }
        }
        return cursor
    }

    fun resolveConfiguredRoot(path: Path): Path {
        if (Files.exists(path, NOFOLLOW_LINKS) || path.parent == null) return path
        return existingCase(resolveConfiguredRoot(path.parent), path.fileName.toString())
    }

    private fun existingCase(parent: Path, name: String): Path {
        val exact = parent.resolve(name)
        if (Files.exists(exact, NOFOLLOW_LINKS) || !Files.isDirectory(parent, NOFOLLOW_LINKS)) return exact
        // Wine resolves paths case-insensitively. Match existing names without following links.
        return Files.newDirectoryStream(parent).use { children ->
            val alternatives = children.asSequence().filter { it.fileName.toString().equals(name, true) }.take(2).toList()
            require(alternatives.size <= 1) { "Ambiguous case-insensitive save path" }
            alternatives.singleOrNull() ?: exact
        }
    }

    fun relative(root: Path, path: Path): String = root.relativize(path).joinToString("/")
}
