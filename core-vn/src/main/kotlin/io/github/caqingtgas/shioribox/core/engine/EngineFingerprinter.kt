package io.github.caqingtgas.shioribox.core.engine

import io.github.caqingtgas.shioribox.core.model.EngineMatch
import io.github.caqingtgas.shioribox.core.model.GameLocale
import io.github.caqingtgas.shioribox.core.model.PeInspectionResult
import io.github.caqingtgas.shioribox.core.model.RendererBackend
import io.github.caqingtgas.shioribox.core.rules.HotfixEngineFingerprint
import io.github.caqingtgas.shioribox.core.rules.HotfixRulesBundle
import io.github.caqingtgas.shioribox.core.rules.HotfixRulesHolder
import io.github.caqingtgas.shioribox.core.rules.HotfixRulesVerifier
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.util.Locale

object EngineFingerprinter {
    private data class Signal(val weight: Int, val find: Inventory.() -> List<String>)
    private data class Fingerprint(
        val id: String,
        val title: String,
        val signals: List<Signal>,
        val minimum: Int = 50,
        val locale: GameLocale? = GameLocale.JA_JP,
        val renderer: RendererBackend = RendererBackend.WINED3D,
        val fromHotfix: Boolean = false,
    )

    private val fingerprints = listOf(
        Fingerprint("kirikiri-z", "KiriKiri Z", listOf(file(98, "krkrz.exe", "krkrz.dll", "krkrz.tpm"), suffix(10, ".xp3")), minimum = 90),
        Fingerprint("kirikiri", "KiriKiri / KAG", listOf(file(88, "startup.tjs", "krkr.exe", "krkr2.exe"), suffix(68, ".xp3"))),
        Fingerprint("artemis", "Artemis", listOf(file(90, "root.pfs", "artemis.exe", "artemis.dll"), suffix(65, ".pfs"))),
        Fingerprint("bgi", "BGI / Ethornell", listOf(file(96, "bgi.exe", "bgi2.exe", "ethornell.exe"), file(45, "sysgrp.arc"), suffix(21, ".arc"))),
        Fingerprint("siglus", "SiglusEngine", listOf(file(95, "scene.pck", "siglusengine.exe"), file(77, "gameexe.dat"))),
        Fingerprint("catsystem2", "CatSystem2", listOf(file(95, "cs2.exe", "cs2conf.dll", "cs2"), dir(91, "cs2"), suffix(24, ".int"))),
        Fingerprint("qlie", "QLIE", listOf(file(96, "qlie.exe", "qlie.dll"), suffix(24, ".pack"))),
        Fingerprint("yu-ris", "Yu-Ris", listOf(file(95, "yu-ris.exe", "yu-ris.dll"), suffix(72, ".ypf"), dir(35, "pac"),
            Signal(72) { under("pac") { it.isFile && it.name.endsWith(".ypf", true) } })),
        Fingerprint("avg32", "AVG32", listOf(
            Signal(99) { rootFiles { it.matches(Regex("(?:avg32\\w*|avg321\\w*)\\.exe")) } },
            suffix(61, ".snr")
        ), renderer = RendererBackend.CNC_DDRAW),
        Fingerprint("reallive", "RealLive", listOf(file(92, "reallive.exe", "reallive21.exe"), file(71, "seen.txt"), file(31, "gameexe.ini")),
            renderer = RendererBackend.CNC_DDRAW),
        Fingerprint("advhd", "AdvHD / WillPlus", listOf(file(94, "advhd.exe", "advhd.dll", "rio.arc"), file(76, "chip.arc"))),
        Fingerprint("ai6win", "AI6WIN / elf", listOf(
            file(96, "ai6win.exe", "ai6win_cn.exe", "ai6win.ini", "ai6win_cn.ini", "ai5win.exe", "ai5win.ini"),
            file(48, "mes.arc"),
            suffix(40, ".vsd")
        )),
        Fingerprint("majiro", "Majiro", listOf(file(99, "majiro.exe", "majiro.dll", "majiro"), file(89, "scenario.arc", "scenario.mjo"),
            Signal(31) { rootFiles { it.matches(Regex("data[^/]*\\.arc")) } }, dir(70, "majiro"))),
        Fingerprint("softpal", "SoftPAL", listOf(file(94, "softpal.exe", "pal.dll", "script.src"), file(24, "archive.dat"))),
        Fingerprint("cmvs", "CMVS / Purple Software", listOf(file(95, "script.cpz", "cmvs.exe", "cmvs32.exe", "cmvs64.exe"), suffix(69, ".cpz"))),
        Fingerprint("fvp", "FVP", listOf(file(95, "fvp.exe"), suffix(68, ".hcb"))),
        Fingerprint("system3", "AliceSoft System 3.x", listOf(suffix(72, ".ald"), file(93, "system3.exe", "system39.exe", "system3x.exe")),
            renderer = RendererBackend.CNC_DDRAW),
        Fingerprint("system4", "AliceSoft System 4", listOf(file(95, "system40.ini", "alicestart.ini", "system40.exe"), suffix(65, ".ain"))),
        Fingerprint("systemnnn", "SystemNNN", listOf(file(98, "spt/sys.spt", "systemnnn.exe"), dir(30, "spt")),
            renderer = RendererBackend.CNC_DDRAW),
        Fingerprint("onscripter", "ONScripter", listOf(file(99, "onscripter.exe", "onscripter-en.exe", "onscripter-ru.exe"), suffix(61, ".ns2")),
            renderer = RendererBackend.CNC_DDRAW),
        Fingerprint("nscripter", "NScripter", listOf(file(92, "nscripter.exe", "nscript.dat"), file(72, "arc.nsa", "arc.sar")),
            renderer = RendererBackend.CNC_DDRAW),
        Fingerprint("unity", "Unity", listOf(file(97, "unityplayer.dll", "unitycrashhandler64.exe"),
            Signal(98) { imports.filter { it == "unityplayer.dll" }.map { "PE: $it" } },
            Signal(61) { roots.filter { it.isDirectory && it.name.endsWith("_data", true) }
                .mapNotNull { child(it, "globalgamemanagers")?.takeIf(File::isFile) }
                .map(::relative) }), locale = null),
        Fingerprint("rpg-maker-mz", "RPG Maker MZ", listOf(file(98, "js/rmmz_core.js", "www/js/rmmz_core.js", "js/rmmz_managers.js")), locale = null),
        Fingerprint("rpg-maker-mv", "RPG Maker MV / NW.js", listOf(
            file(97, "www/js/rpg_core.js", "www/js/rpg_managers.js", "js/rpg_core.js"),
            file(40, "nw.dll"), dir(36, "www/js")
        ), locale = null),
        Fingerprint("rpg-maker-rgss", "RPG Maker XP / VX / VX Ace", listOf(
            Signal(95) { rootFiles { it.startsWith("rgss") && it.endsWith(".dll") } },
            suffix(94, ".rgssad", ".rgss2a", ".rgss3a"),
            Signal(95) { under("system") { it.isFile && it.name.startsWith("rgss", true) && it.extension.equals("dll", true) } },
            Signal(96) { imports.filter { it.startsWith("rgss") && it.endsWith(".dll") }.map { "PE: $it" } }
        )),
        Fingerprint("renpy", "Ren'Py", listOf(dir(96, "renpy"), file(97, "renpy/__init__.py"),
            Signal(64) { under("game") { it.isFile && it.extension.equals("rpa", true) } }), locale = null),
        Fingerprint("tyrano", "TyranoScript", listOf(file(97, "tyrano/tyrano.js", "resources/app/tyrano/tyrano.js"), dir(79, "tyrano", "resources/app/tyrano"),
            file(66, "data/scenario/first.ks")), locale = null),
        Fingerprint("unreal", "Unreal Engine", listOf(dir(98, "engine/binaries"), file(96, "ue4game.exe", "ue5game.exe"),
            Signal(92) { roots.filter { it.isDirectory }.mapNotNull { walk(it, "binaries/win64")?.takeIf(File::isDirectory) }.map(::relative) }
        ), locale = null),
        Fingerprint("wolf-rpg", "WOLF RPG Editor", listOf(file(96, "data/basicdata/game.dat"),
            Signal(76) { under("data") { it.isFile && it.extension.equals("wolf", true) } }, suffix(70, ".wolf"))),
        Fingerprint("rpg-maker-200x", "RPG Maker 2000 / 2003", listOf(file(94, "rpg_rt.exe", "rpg_rt.ldb", "rpg_rt.lmt")),
            renderer = RendererBackend.CNC_DDRAW)
    )

    private val chromiumEngineIds = setOf("tyrano", "rpg-maker-mv", "rpg-maker-mz", "electron-asar")
    private val chromiumMarkers = listOf(
        "chrome_elf.dll", "nw.dll", "electron.asar", "v8_context_snapshot.bin",
        "resources/app.asar", "resources/electron.asar", "resources/app/tyrano/tyrano.js"
    )

    fun listSupportedEngineIds(): List<String> = fingerprints.map { it.id }

    internal fun isChromiumEngineId(engineId: String, hotfixRules: HotfixRulesBundle?): Boolean =
        engineId.lowercase(Locale.ROOT) in chromiumEngineIds ||
            hotfixRules?.chromiumEngineIds.orEmpty().any { it.trim().equals(engineId, ignoreCase = true) }

    @JvmOverloads
    fun isChromiumBasedEngine(
        engineId: String,
        gameDir: File,
        pe: PeInspectionResult? = null,
        hotfixRules: HotfixRulesBundle? = HotfixRulesHolder.current(),
    ): Boolean {
        if (isChromiumEngineId(engineId, hotfixRules)) return true
        if (!Files.isDirectory(gameDir.toPath(), NOFOLLOW_LINKS)) return false
        val inventory = Inventory(gameDir, pe)
        return chromiumMarkers.any { marker ->
            inventory.walk(gameDir, marker)?.let { Files.isRegularFile(it.toPath(), NOFOLLOW_LINKS) } == true
        }
    }

    @JvmOverloads
    fun identify(
        gameDir: File,
        pe: PeInspectionResult,
        hotfixRules: HotfixRulesBundle? = HotfixRulesHolder.current(),
    ): EngineMatch {
        val inventory = Inventory(gameDir, pe)
        val extraFingerprints = hotfixRules?.engineFingerprints.orEmpty().mapNotNull(::toHotfixFingerprint)
        val allFingerprints = if (extraFingerprints.isEmpty()) fingerprints else fingerprints + extraFingerprints
        val match = allFingerprints.mapNotNull { fingerprint ->
            val hits = fingerprint.signals.mapNotNull { signal ->
                val observed = signal.find(inventory)
                if (observed.isEmpty()) null else signal.weight to observed
            }
            val best = hits.maxOfOrNull { it.first } ?: return@mapNotNull null
            val sum = hits.sumOf { it.first }
            val score = (best + (sum - best) / 2).coerceAtMost(100)
            if (score < fingerprint.minimum) null else Match(fingerprint, score, best, hits.flatMap { it.second }.distinct())
        }.maxWithOrNull(compareBy<Match>({ it.score }, { it.best }, { it.engine.fromHotfix }))
        if (match == null) return EngineMatch(
            "generic-win32", "通用 Windows 游戏", 0,
            inventory.rootFiles { it == "archive.dat" || it.endsWith(".int") || it.endsWith(".pack") },
            preferredRenderer = if (pe.usesDirectDraw && !pe.usesDirect3d9 && !pe.usesDirect3d11)
                RendererBackend.CNC_DDRAW else RendererBackend.WINED3D
        )
        return with(match) { EngineMatch(engine.id, engine.title, score, signals, engine.locale, engine.renderer) }
    }

    private fun toHotfixFingerprint(fp: HotfixEngineFingerprint): Fingerprint? {
        if (HotfixRulesVerifier.validateEngineFingerprint(fp) != null) return null
        val signals = buildList {
            if (fp.files.isNotEmpty()) {
                add(file(95, *fp.files.toTypedArray()))
            }
            if (fp.dirs.isNotEmpty()) {
                add(dir(85, *fp.dirs.toTypedArray()))
            }
            if (fp.suffixes.isNotEmpty()) {
                val lowerSuffixes = fp.suffixes.map { it.lowercase(Locale.ROOT) }.toTypedArray()
                add(suffix(68, *lowerSuffixes))
            }
        }
        if (signals.isEmpty()) return null
        return Fingerprint(
            id = fp.id,
            title = fp.title,
            signals = signals,
            minimum = fp.minimum,
            locale = fp.locale,
            renderer = fp.preferredRenderer,
            fromHotfix = true,
        )
    }

    private data class Match(val engine: Fingerprint, val score: Int, val best: Int, val signals: List<String>)
    private fun file(weight: Int, vararg paths: String) = Signal(weight) {
        paths.mapNotNull { path -> walk(gameDir, path)?.takeIf(File::isFile)?.let(::relative) }
    }
    private fun dir(weight: Int, vararg paths: String) = Signal(weight) {
        paths.mapNotNull { path -> walk(gameDir, path)?.takeIf(File::isDirectory)?.let(::relative) }
    }
    private fun suffix(weight: Int, vararg suffixes: String) = Signal(weight) {
        rootFiles { name -> suffixes.any(name::endsWith) }
    }

    private class Inventory(val gameDir: File, pe: PeInspectionResult?) {
        private val children = mutableMapOf<File, List<File>>()
        private fun entries(dir: File): List<File> = children.getOrPut(dir) {
            dir.listFiles().orEmpty().filterNot { Files.isSymbolicLink(it.toPath()) }
                .sortedWith(compareBy({ it.name.lowercase(Locale.ROOT) }, { it.name }))
        }
        val roots = entries(gameDir)
        val imports = (pe?.importedDlls.orEmpty() + pe?.delayImportedDlls.orEmpty()).map { it.lowercase(Locale.ROOT) }.distinct()
        fun relative(file: File) = file.relativeTo(gameDir).invariantSeparatorsPath
        fun child(dir: File, name: String) = entries(dir).firstOrNull { it.name.equals(name, true) }
        fun walk(root: File, path: String) = path.split('/').fold(root as File?) { parent, name ->
            parent?.takeIf { it == gameDir || Files.isDirectory(it.toPath(), NOFOLLOW_LINKS) }?.let { child(it, name) }
        }
        fun rootFiles(predicate: (String) -> Boolean) = roots.asSequence()
            .filter { it.isFile && predicate(it.name.lowercase(Locale.ROOT)) }.take(3).map(::relative).toList()
        fun under(folder: String, predicate: (File) -> Boolean) = walk(gameDir, folder)?.let {
            entries(it).asSequence().filter(predicate).take(3).map(::relative).toList()
        }.orEmpty()
    }
}
