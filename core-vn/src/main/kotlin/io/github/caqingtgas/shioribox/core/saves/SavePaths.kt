package io.github.caqingtgas.shioribox.core.saves

import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.text.Normalizer
import java.util.Locale

internal object SavePaths {
    private const val MAX_PATH_LENGTH = 1024
    private const val MAX_COMPONENTS = 40
    private val programExtensions = setOf("exe", "dll", "sys", "ocx", "ax")

    fun portable(name: String): String = Normalizer.normalize(name, Normalizer.Form.NFC).lowercase(Locale.ROOT)

    fun isProtected(relative: String): Boolean {
        val parts = portable(relative).split('/')
        if (parts.any { it.startsWith(".shiori") }) return true
        val name = parts.last()
        return name.substringAfterLast('.', "") in programExtensions ||
            (name.startsWith('.') && ("manifest" in name || "control" in name || "meta" in name))
    }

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

    fun guardedResolve(root: Path, relative: String, directoryIndex: DirectoryIndex? = null): Path {
        val parts = parts(relative)
        require(!Files.isSymbolicLink(root) && (!Files.exists(root, NOFOLLOW_LINKS) || Files.isDirectory(root, NOFOLLOW_LINKS))) {
            "Save root must be a directory"
        }
        var cursor = root
        for ((index, part) in parts.withIndex()) {
            cursor = directoryIndex?.resolve(cursor, part) ?: existingCase(cursor, part)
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

    /** One snapshot per directory during preflight, including exact spellings that have ambiguous siblings. */
    class DirectoryIndex {
        private val children = mutableMapOf<Path, Map<String, List<Path>>>()

        fun resolve(parent: Path, name: String): Path {
            val names = children.getOrPut(parent) {
                if (!Files.isDirectory(parent, NOFOLLOW_LINKS)) emptyMap()
                else Files.newDirectoryStream(parent).use { entries -> entries.groupBy { portable(it.fileName.toString()) } }
            }
            val matches = names[portable(name)].orEmpty()
            require(matches.size <= 1) { "Ambiguous normalized save path" }
            return matches.singleOrNull() ?: parent.resolve(name)
        }
    }

    private fun existingCase(parent: Path, name: String): Path {
        val exact = parent.resolve(name)
        if (Files.exists(exact, NOFOLLOW_LINKS) || !Files.isDirectory(parent, NOFOLLOW_LINKS)) return exact
        // Wine resolves paths case-insensitively. Match existing names without following links.
        return Files.newDirectoryStream(parent).use { children ->
            val key = portable(name)
            val alternatives = children.asSequence().filter { portable(it.fileName.toString()) == key }.take(2).toList()
            require(alternatives.size <= 1) { "Ambiguous case-insensitive save path" }
            alternatives.singleOrNull() ?: exact
        }
    }

    fun relative(root: Path, path: Path): String = root.relativize(path).joinToString("/")
}
