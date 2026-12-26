package io.github.caqingtgas.shioribox.core.web

import io.github.caqingtgas.shioribox.core.model.EngineMatch
import io.github.caqingtgas.shioribox.core.model.WebGameKind
import io.github.caqingtgas.shioribox.core.model.WebGameProbeResult
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.util.Locale

object WebGameDetector {
    private const val PREFIX_SIZE = 4096
    private const val NODE_REASON = "作品依赖 .node 原生插件，请使用 Windows 兼容层。"
    private const val ENTRY_REASON = "未找到可读取的 index.html 网页入口，请使用 Windows 兼容层。"
    private val archiveEntries = listOf("index.html", "www/index.html", "app/index.html", "dist/index.html",
        "renderer/index.html", "dist/renderer/index.html", "src/index.html", "public/index.html")
    private val fileOrder = compareBy<File>({ it.name.lowercase(Locale.ROOT) }, { it.name })

    @JvmOverloads
    fun probe(gameDir: File, engine: EngineMatch? = null): WebGameProbeResult {
        if (!isDirectory(gameDir)) return WebGameProbeResult()
        val children = mutableMapOf<File, List<File>>()
        fun entries(dir: File) = children.getOrPut(dir) {
            dir.listFiles().orEmpty().filterNot { Files.isSymbolicLink(it.toPath()) }.sortedWith(fileOrder)
        }
        fun subdir(dir: File?, name: String) = dir?.let { entries(it).firstOrNull { f ->
            f.name.equals(name, true) && isDirectory(f)
        } }
        fun relative(file: File) = file.relativeTo(gameDir).invariantSeparatorsPath
        fun kind(dir: File): WebGameKind {
            val scripts = subdir(dir, "js")?.let { entries(it) }.orEmpty().filter(::isFile)
                .map { it.name.lowercase(Locale.ROOT) }
            return when {
                scripts.any { it.startsWith("rmmz_") && it.endsWith(".js") } -> WebGameKind.RPG_MAKER_MZ
                scripts.any { it.startsWith("rpg_") && it.endsWith(".js") } -> WebGameKind.RPG_MAKER_MV
                subdir(dir, "tyrano") != null || subdir(subdir(dir, "data"), "scenario") != null -> WebGameKind.TYRANO
                else -> WebGameKind.HTML5
            }
        }

        val resources = subdir(gameDir, "resources")
        val archive = resources?.let { entries(it).firstOrNull { f -> f.name.equals("app.asar", true) } }
        if (archive != null) {
            val index = AsarArchiveReader.inspectIndex(archive)
            val probe = WebGameProbeResult(kind = WebGameKind.ELECTRON_ASAR, asarRelativePath = relative(archive))
            if (index.hasEncryptedOrInvalidHeader) return probe.fallback("app.asar 头部损坏或已加密，请使用 Windows 兼容层。")
            if (index.hasNativeNodeAddon) return probe.fallback(NODE_REASON)
            val entry = archiveEntries.firstNotNullOfOrNull { candidate ->
                val path = if (candidate in index.files) candidate
                else index.files.keys.firstOrNull { it.equals(candidate, true) }
                path?.takeIf { usableHtml(AsarArchiveReader.readPrefix(archive, index, it, PREFIX_SIZE)) }
            } ?: return probe.fallback(ENTRY_REASON)
            return probe.withEntry(entry, gameDir)
        }

        val app = subdir(resources, "app")
        val www = subdir(gameDir, "www")
        val roots = listOfNotNull(app, subdir(app, "www"), www, gameDir)
        var hint = when (engine?.engineId) {
            "tyrano" -> WebGameKind.TYRANO
            "rpg-maker-mv" -> WebGameKind.RPG_MAKER_MV
            "rpg-maker-mz" -> WebGameKind.RPG_MAKER_MZ
            else -> WebGameKind.NONE
        }
        for (root in roots) {
            val kind = kind(root)
            val entry = entries(root).firstOrNull { it.name.equals("index.html", true) && isFile(it) }
            if (kind != WebGameKind.HTML5 || entry != null || root == app || root == www) hint = kind
            if (entry != null && usableHtml(readPrefix(entry))) {
                return WebGameProbeResult(kind = kind).withEntry(relative(entry), gameDir)
            }
        }
        if (subdir(gameDir, "node_modules") != null || subdir(resources, "app.asar.unpacked") != null ||
            entries(gameDir).any { it.name.equals("nw.dll", true) || it.name.equals("chrome_elf.dll", true) }
        ) {
            return WebGameProbeResult(kind = hint).fallback(scanNativeModules(gameDir) ?: ENTRY_REASON)
        }
        if (entries(gameDir).any { it.extension.equals("node", true) && isFile(it) }) {
            return WebGameProbeResult(kind = hint).fallback(NODE_REASON)
        }
        return if (hint == WebGameKind.NONE) WebGameProbeResult() else WebGameProbeResult(kind = hint).fallback(ENTRY_REASON)
    }

    private fun WebGameProbeResult.withEntry(path: String, gameDir: File): WebGameProbeResult {
        val result = copy(entryRelativePath = path, webRootRelativePath = path.substringBeforeLast('/', ""))
        // Also check external dependencies, in particular resources/app.asar.unpacked/node_modules.
        val failure = scanNativeModules(gameDir)
        return if (failure != null) result.fallback(failure) else result.copy(canRunInNativeWebView = true)
    }

    private fun WebGameProbeResult.fallback(reason: String) =
        copy(canRunInNativeWebView = false, requiresWindowsFallback = true, fallbackReasonZh = reason)

    private fun scanNativeModules(root: File): String? {
        val stack = ArrayDeque<File>()
        stack.add(root)
        var remaining = 200_000
        while (stack.isNotEmpty()) {
            val dir = stack.removeLast()
            val children = dir.listFiles() ?: return "无法检查网页依赖，请使用 Windows 兼容层。"
            remaining -= children.size
            if (remaining < 0) return "网页文件过多，无法完整检查原生依赖，请使用 Windows 兼容层。"
            for (child in children.sortedWith(fileOrder)) {
                if (child.extension.equals("node", true) && isFile(child)) return NODE_REASON
                if (isDirectory(child)) stack.add(child)
            }
        }
        return null
    }

    private fun readPrefix(file: File): ByteArray? = try {
        file.inputStream().use {
            val buffer = ByteArray(PREFIX_SIZE)
            buffer.copyOf(it.read(buffer).coerceAtLeast(0))
        }
    } catch (_: IOException) {
        null
    }

    private fun usableHtml(bytes: ByteArray?): Boolean {
        if (bytes == null || bytes.isEmpty()) return false
        // HTML fragments and legacy character sets are valid. Reject empty and binary placeholders.
        val utf16 = bytes.size >= 2 && ((bytes[0] == 0xff.toByte() && bytes[1] == 0xfe.toByte()) ||
            (bytes[0] == 0xfe.toByte() && bytes[1] == 0xff.toByte()))
        val text = String(bytes, if (utf16) Charsets.UTF_16 else Charsets.UTF_8)
        return '\u0000' !in text && text.any { !it.isWhitespace() && it != '\uFEFF' }
    }

    private fun isFile(file: File) = Files.isRegularFile(file.toPath(), NOFOLLOW_LINKS)
    private fun isDirectory(file: File) = Files.isDirectory(file.toPath(), NOFOLLOW_LINKS)
}
