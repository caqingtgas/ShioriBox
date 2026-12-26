package io.github.caqingtgas.shioribox.runtime.web

import android.webkit.JavascriptInterface
import io.github.caqingtgas.shioribox.core.saves.SaveRootType
import io.github.caqingtgas.shioribox.runtime.ArchiveExtractor
import io.github.caqingtgas.shioribox.runtime.RuntimeSavePaths
import java.io.Closeable
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.util.Base64
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/**
 * One bridge per open title. Construct and close on I/O threads. JS sees only the synchronous
 * snapshot and per-title storage operations, never a directory, URL, or caller-selected root.
 * Call flush() before exporting while open. Import after close(), then create a fresh bridge.
 */
class WebVnSaveBridge(
    val saveDataDir: File,
    private val onEvent: (WebVnRuntimeEvent) -> Unit = {},
) : Closeable {
    constructor(config: WebVnLaunchConfig, onEvent: (WebVnRuntimeEvent) -> Unit = {}) :
        this(checkedDirectory(config), onEvent)

    constructor(filesDir: File, workKey: String, onEvent: (WebVnRuntimeEvent) -> Unit = {}) :
        this(saveDirectory(filesDir, workKey), onEvent)

    val saveRoots get() = mapOf(SaveRootType.WEBVIEW_DATA to saveDataDir)

    private val lock = Any()
    private val writer = Executors.newSingleThreadExecutor { work ->
        Thread(work, "WebVnSave").apply { isDaemon = true }
    }
    private val values = linkedMapOf<String, String>()
    private var snapshotJson = "{}"
    private var pending: ByteArray? = null
    private var writing = false
    private var closed = false
    @Volatile private var failure: Exception? = null

    init {
        val file = savePath(SNAPSHOT)
        if (Files.exists(file.toPath(), NOFOLLOW_LINKS)) {
            require(file.length() <= MAX_SNAPSHOT_BYTES) { "网页存档镜像过大" }
            val text = Files.newInputStream(file.toPath(), NOFOLLOW_LINKS).bufferedReader().use { it.readText() }
            // Never replace an unreadable or malformed import with an empty snapshot.
            values.putAll(Json.decodeFromString<Map<String, String>>(text))
            snapshotJson = Json.encodeToString(values)
        }
    }

    @JavascriptInterface
    fun snapshot(): String = synchronized(lock) { snapshotJson }

    @JavascriptInterface
    fun setItem(key: String, value: String): Boolean = synchronized(lock) {
        if (closed || key.length + value.length > MAX_SNAPSHOT_BYTES) return false
        if (values[key] == value && failure == null) return true
        val previous = values.put(key, value)
        if (enqueue()) return true
        if (previous == null) values.remove(key) else values[key] = previous
        false
    }

    @JavascriptInterface
    fun removeItem(key: String): Boolean = synchronized(lock) {
        if (closed) return false
        if (values.remove(key) == null) return true
        enqueue()
    }

    @JavascriptInterface
    fun clear(): Boolean = synchronized(lock) {
        if (closed) return false
        values.clear()
        enqueue()
    }

    /** Replace only the queued snapshot. A slow write can never land after a newer version. */
    private fun enqueue(): Boolean {
        val next = Json.encodeToString(values)
        val bytes = next.toByteArray()
        if (bytes.size > MAX_SNAPSHOT_BYTES) return false
        snapshotJson = next
        pending = bytes
        if (!writing) {
            writing = true
            writer.execute {
                while (true) {
                    val snapshot = synchronized(lock) {
                        val latest = pending
                        pending = null
                        if (latest == null) {
                            writing = false
                            return@execute
                        }
                        latest
                    }
                    try {
                        persist(SNAPSHOT, snapshot)
                        failure = null
                    } catch (e: Exception) {
                        failure = e
                        runCatching { onEvent(WebVnRuntimeEvent.SaveFailed("网页存档未能写入，请检查可用空间")) }
                    }
                }
            }
        }
        return true
    }

    /** A FIFO barrier; no pending localStorage write can overtake an archive export. */
    fun flush() {
        val barrier = synchronized(lock) { if (!closed) writer.submit {} else null }
        if (barrier != null) barrier.get()
        else check(writer.awaitTermination(30, TimeUnit.SECONDS)) { "网页存档仍在写入" }
        failure?.let { throw IOException("网页存档写入失败", it) }
    }

    override fun close() {
        synchronized(lock) {
            closed = true
            writer.shutdown()
        }
        flush()
    }

    /** Explicit byte-oriented hook for engines using files in addition to localStorage. */
    @JavascriptInterface
    fun writeFile(relativePath: String, base64: String): Boolean = synchronized(lock) {
        if (closed || base64.length > MAX_FILE_BASE64) return false
        try {
            requireEnginePath(relativePath)
            persist(relativePath, Base64.getDecoder().decode(base64))
            true
        } catch (_: Exception) {
            false
        }
    }

    @JavascriptInterface
    fun readFile(relativePath: String): String? = synchronized(lock) {
        if (closed) return null
        try {
            requireEnginePath(relativePath)
            val file = savePath(relativePath)
            if (!Files.isRegularFile(file.toPath(), NOFOLLOW_LINKS) || file.length() > MAX_FILE_BASE64 * 3L / 4) return null
            val bytes = Files.newInputStream(file.toPath(), NOFOLLOW_LINKS).use { it.readBytes() }
            Base64.getEncoder().encodeToString(bytes)
        } catch (_: Exception) {
            null
        }
    }

    private fun requireEnginePath(relative: String) {
        RuntimeSavePaths.checkRelative(relative)
        require(!RuntimeSavePaths.isProtected(relative))
        require(RuntimeSavePaths.portable(relative.substringBefore('/')) != SNAPSHOT)
    }

    private fun checkRoot() {
        val parent = checkNotNull(saveDataDir.absoluteFile.parentFile)
        require(!Files.isSymbolicLink(parent.toPath()) && !Files.isSymbolicLink(saveDataDir.toPath()))
        Files.createDirectories(saveDataDir.toPath())
        require(Files.isDirectory(saveDataDir.toPath(), NOFOLLOW_LINKS))
    }

    private fun savePath(relative: String): File {
        checkRoot()
        val file = RuntimeSavePaths.resolve(saveDataDir, relative)
        var dir = saveDataDir.toPath()
        for (segment in relative.split('/')) {
            if (Files.isDirectory(dir, NOFOLLOW_LINKS)) {
                val portable = RuntimeSavePaths.portable(segment)
                Files.newDirectoryStream(dir).use { entries ->
                    require(entries.none {
                        val actual = it.fileName.toString()
                        actual != segment && RuntimeSavePaths.portable(actual) == portable
                    }) { "存档路径重名" }
                }
            }
            dir = dir.resolve(segment)
        }
        require(!Files.exists(dir, NOFOLLOW_LINKS) || Files.isRegularFile(dir, NOFOLLOW_LINKS))
        return file
    }

    private fun persist(relative: String, bytes: ByteArray) {
        val file = savePath(relative)
        val parent = checkNotNull(file.parentFile)
        ArchiveExtractor.createDirectoriesNoFollow(saveDataDir, parent)
        val temp = Files.createTempFile(parent.toPath(), ".shiori-web-", ".tmp")
        try {
            FileOutputStream(temp.toFile()).use {
                it.write(bytes)
                it.fd.sync()
            }
            check(savePath(relative) == file)
            try {
                Files.move(temp, file.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
            } catch (_: AtomicMoveNotSupportedException) {
                check(temp.toFile().renameTo(file))
            }
        } finally {
            Files.deleteIfExists(temp)
        }
    }

    companion object {
        const val INTERFACE_NAME = "ShioriWebSaveBridge"
        private const val SNAPSHOT = "local_storage.json"
        private const val MAX_SNAPSHOT_BYTES = 16 * 1024 * 1024
        private const val MAX_FILE_BASE64 = 32 * 1024 * 1024

        private fun checkedDirectory(config: WebVnLaunchConfig): File {
            val supplied = config.saveDataDir.absoluteFile
            val files = requireNotNull(supplied.parentFile?.parentFile)
            val expected = saveDirectory(files, config.workKey)
            require(supplied == expected && !expected.toPath().startsWith(config.gameDir.canonicalFile.toPath())) {
                "网页存档目录与作品不匹配"
            }
            return expected
        }

        fun saveDirectory(filesDir: File, workKey: String): File {
            RuntimeSavePaths.checkRelative(workKey)
            require('/' !in workKey && !RuntimeSavePaths.isControl(workKey))
            val root = File(filesDir, "web_saves")
            require(!Files.isSymbolicLink(filesDir.toPath()))
            return RuntimeSavePaths.resolve(root, workKey)
        }

        /**
         * Synchronous parser-time restore. The browser's on-disk store is shared by origin, so
         * expose a per-document Storage facade backed exclusively by this work's bridge. Support
         * property notation used by older Tyrano plugins as well as the standard methods.
         */
        val bootstrapScript = """
            (() => {
              'use strict';
              const bridge = window.${INTERFACE_NAME};
              if (!bridge || location.origin !== '${WebVnAssetServer.ORIGIN}') return;
              const data = Object.assign(Object.create(null), JSON.parse(bridge.snapshot()));
              const own = key => Object.prototype.hasOwnProperty.call(data, key);
              const accepted = ok => {
                if (!ok) throw new DOMException('Save not accepted', 'QuotaExceededError');
              };
              const api = {
                getItem(k) { k = String(k); return own(k) ? data[k] : null; },
                setItem(k, v) {
                  k = String(k); v = String(v);
                  accepted(bridge.setItem(k, v)); data[k] = v;
                },
                removeItem(k) {
                  k = String(k); accepted(bridge.removeItem(k)); delete data[k];
                },
                clear() {
                  accepted(bridge.clear());
                  for (const key of Object.keys(data)) delete data[key];
                },
                key(i) {
                  const name = Object.keys(data)[Number(i) >>> 0];
                  return name === undefined ? null : name;
                }
              };
              const storage = new Proxy(data, {
                get(t, k) {
                  if (k === 'length') return Object.keys(t).length;
                  if (k === Symbol.toStringTag) return 'Storage';
                  if (Object.prototype.hasOwnProperty.call(api, k)) return api[k];
                  return own(k) ? t[k] : Object.prototype[k];
                },
                getPrototypeOf() { return typeof Storage === 'undefined' ? Object.prototype : Storage.prototype; },
                has(t, k) { return k === 'length' || own(k) || Object.prototype.hasOwnProperty.call(api, k); },
                set(t, k, v) { api.setItem(k, v); return true; },
                deleteProperty(t, k) { api.removeItem(k); return true; }
              });
              Object.defineProperty(window, 'localStorage', { value: storage, enumerable: true });
              // RPG Maker MZ loads localForage before its game scripts. Select the portable driver
              // before the first save, instead of leaving this title in the origin-wide IndexedDB.
              function selectDriver(event) {
                if (!(event.target instanceof HTMLScriptElement)) return;
                const lib = window.localforage;
                if (!lib || !lib.LOCALSTORAGE || typeof lib.config !== 'function') return;
                document.removeEventListener('load', selectDriver, true);
                lib.config({driver: lib.LOCALSTORAGE});
              }
              document.addEventListener('load', selectDriver, true);
            })();
        """.trimIndent()
    }
}
