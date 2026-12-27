package io.github.caqingtgas.shioribox.runtime

import android.content.Context
import android.net.Uri
import android.os.Build
import com.winlator.cmod.core.GPUInformation
import io.github.caqingtgas.shioribox.core.locale.CjkProfileGenerator
import io.github.caqingtgas.shioribox.core.manifest.RuntimeCatalog
import io.github.caqingtgas.shioribox.core.manifest.RuntimeComponentSpec
import io.github.caqingtgas.shioribox.core.model.WineRuntimeMode
import java.io.File
import java.io.InputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

class ShioriRuntimeManager private constructor(
    private val appContext: Context?,
    private val filesRootDir: File,
    private val cacheRootDir: File,
) {
    constructor(context: Context) : this(
        appContext = context.applicationContext,
        filesRootDir = context.applicationContext.filesDir,
        cacheRootDir = context.applicationContext.cacheDir,
    )

    internal constructor(filesDir: File, cacheDir: File) : this(
        appContext = null,
        filesRootDir = filesDir,
        cacheRootDir = cacheDir,
    )

    companion object {
        const val DIRECTX9_COMPONENT_ID = "directx9-jun2010"

        fun workKeyForDirectory(externalDir: File): String = FastGameStorageManager.computeDirKey(externalDir)
    }

    internal val files = RuntimeInstallState(appContext, filesRootDir, cacheRootDir)
    internal val directX = DirectX9Installer(files)
    internal val prefixes = WinePrefixManager(files)
    private val installer = RuntimeComponentInstaller(files, directX, prefixes)
    private val installMutex = Mutex()

    fun getImageFsRoot(): File = files.getImageFsRoot()
    fun getLogsDir(): File = files.getLogsDir()
    fun getBackupsDir(): File = files.getBackupsDir()
    fun getComponentsDir(): File = files.getComponentsDir()
    fun getFastGamesDir(): File = files.getFastGamesDir()
    fun getRuntimesDir(): File = files.runtimes
    fun getWineRoot(isArm64Ec: Boolean): File = files.getWineRoot(isArm64Ec)
    fun getTemplateDir(useArm64Ec: Boolean): File = files.template(useArm64Ec)
    /** Returns HOME, the parent of .wine. Use the keyed overload for saves and diagnostics. */
    fun getPrefixDir(workKey: String, useArm64Ec: Boolean): File = files.game(workKey, useArm64Ec)
    fun getPrefixDir(): File = files.lastGame() ?: files.compat
    fun findFexCoreDlls(): Pair<File, File>? = files.findFexCoreDlls()

    internal fun resolveWorkKey(request: VnLaunchRequest): String {
        if (request.workKey.isNotBlank()) return checkedWorkKey(request.workKey)
        val dir = request.gameDir.canonicalFile
        // The internal copy already carries the hash of the original external directory.
        if (dir.parentFile == getFastGamesDir().canonicalFile && dir.name.matches(Regex("[0-9a-f]{16}"))) return dir.name
        return workKeyForDirectory(dir)
    }

    fun listUserDirectX9InstalledFiles(): List<String> = directX.listUserDirectX9InstalledFiles()

    fun getGpuRendererString(): String {
        val detected = appContext?.let { ctx ->
            runCatching { GPUInformation.getRenderer(null, ctx) }.getOrNull()
        }
        if (!detected.isNullOrBlank() && !detected.equals("unknown", ignoreCase = true)) {
            return detected
        }
        return "${Build.HARDWARE} / ${Build.BOARD}"
    }

    /** Wave D can offer the chosen engine without also downloading the other stack. */
    fun missingComponentsFor(wineRuntime: WineRuntimeMode): List<RuntimeComponentSpec> {
        val stack = if (wineRuntime == WineRuntimeMode.ARM64EC_FEX) RuntimeCatalog.ARM64EC_STACK_IDS else RuntimeCatalog.WOW64_STACK_IDS
        val missing = (RuntimeCatalog.REQUIRED_BASE_IDS + stack) - getStatus().installedIds
        return RuntimeCatalog.effectiveComponents().filter { it.id in missing }
    }

    fun getStatus(): RuntimeInstallStatus {
        val state = files.readState()
        val installed = linkedSetOf<String>()
        val lib = File(getImageFsRoot(), "usr/lib")
        val arm = files.hasWine(true)
        val wow = files.hasWine(false)
        val fontIds = files.installedFonts()
        val driver = files.readTurnip()
        if (lib.isRealDirectory() && ("bionic-imagefs" in state.installedVersions ||
                !files.runtimes.resolve("graphics").exists())) installed += "bionic-imagefs"
        if (arm) installed += "proton-wine-11.0-7-arm64ec"
        if (wow) installed += "proton-10.0-4-x86_64"
        if (files.box64.isRegular()) installed += "box64-0.4.4"
        if (findFexCoreDlls() != null) installed += "fexcore-2605"
        installed += fontIds
        if (files.hasLav()) installed += "lavfilters-0.79.2-x86"
        if (File(lib, "libvulkan_wrapper.so").isRegular()) installed += "vulkan-wrapper"
        if (File(lib, "libGL.so.1.5.0").isRegular()) installed += "mesa-zink-gl"
        if (driver != null) installed += "turnip"
        if (findFileInDir(File(getComponentsDir(), "cnc-ddraw"), "ddraw.dll") != null) installed += "cnc-ddraw"
        for (id in listOf("dxvk-1.11.1-sarek", "dxvk-2.4.1")) {
            if (RendererDeployment.isDxvkReady(File(getComponentsDir(), "dxvk/$id"))) installed += id
        }
        val unverified = installed.filterTo(linkedSetOf(), state::isCustom)
        val outdated = RuntimeCatalog.effectiveComponents()
            .filter { it.id in installed && it.id !in unverified && !state.matchesPin(it) }
            .mapTo(linkedSetOf()) { it.id }
        installed.removeAll(outdated)

        // DirectX 9 consists of user-selected DLL slots, not a managed runtime archive.
        val dx9 = listUserDirectX9InstalledFiles()
        if (dx9.isNotEmpty()) {
            installed += DIRECTX9_COMPONENT_ID
            if (state.isCustom(DIRECTX9_COMPONENT_ID) || DIRECTX9_COMPONENT_ID !in state.installedVersions) {
                unverified += DIRECTX9_COMPONENT_ID
            }
        }
        val armStack = installed.containsAll(RuntimeCatalog.ARM64EC_STACK_IDS)
        val wowStack = installed.containsAll(RuntimeCatalog.WOW64_STACK_IDS)
        val missing = (RuntimeCatalog.REQUIRED_BASE_IDS - installed).toMutableList()
        if (!armStack && !wowStack) {
            val primary = if (wow && !arm) RuntimeCatalog.WOW64_STACK_IDS else RuntimeCatalog.ARM64EC_STACK_IDS
            missing += primary - installed
        }
        val selectedWine = if (armStack || !wow) arm else false
        val templates = prefixes.readyTemplates()
        return RuntimeInstallStatus(
            isReadyToLaunch = RuntimeCatalog.isWindowsRuntimeReady(installed),
            installedIds = installed,
            missingRequiredIds = missing,
            imageFsVersion = state.installedVersions["bionic-imagefs"],
            wineBinaryPath = if (arm || wow) File(getWineRoot(selectedWine), "bin/wine").absolutePath else null,
            box64BinaryPath = files.box64.takeIf { it.isRegular() }?.absolutePath,
            notoFontInstalled = "noto-sans-cjk" in installed,
            lavFiltersInstalled = "lavfilters-0.79.2-x86" in installed,
            prefixInitialized = templates.isNotEmpty(),
            arm64EcInstalled = "proton-wine-11.0-7-arm64ec" in installed,
            cncDdrawInstalled = "cnc-ddraw" in installed,
            dxvkSarekInstalled = "dxvk-1.11.1-sarek" in installed,
            dxvkModernInstalled = "dxvk-2.4.1" in installed,
            unverifiedCustomIds = unverified,
            userDirectX9Dlls = dx9.map { it.substringAfter('/') }.distinct().sorted(),
            userDirectX9FileCount = dx9.size,
            hasArm64EcStack = armStack,
            hasWow64Stack = wowStack,
            turnipInstalled = "turnip" in installed,
            turnipLibraryName = driver?.libraryName?.takeIf { "turnip" in installed },
            openSourceFontsReady = installed.containsAll(CjkProfileGenerator.OPEN_SOURCE_FONT_FILES.keys),
            installedFontIds = fontIds.intersect(installed),
            lavRegisteredArchs = templates.filter { it.lavRegistered }.mapTo(linkedSetOf()) { it.arch },
            outdatedIds = outdated,
        )
    }

    /** Serializes the whole verify/deploy operation, including cancellable downloads. */
    private suspend fun <T> install(block: suspend () -> T): Result<T> = withContext(Dispatchers.IO) {
        installMutex.withLock {
            runCatching {
                WineSessionResources.maintain(files, "RUNTIME_INSTALL", block)
            }.onFailure { if (it is CancellationException) throw it }
        }
    }

    suspend fun installComponentOnline(
        spec: RuntimeComponentSpec,
        onProgress: (RuntimeProgress) -> Unit,
    ): Result<Unit> = install { installer.installComponentOnline(spec, onProgress) }

    suspend fun importLocalPackage(
        uri: Uri,
        onProgress: (RuntimeProgress) -> Unit,
    ): Result<String> = install { installer.importLocalPackage(uri, onProgress) }

    internal fun importLocalPackageFileBlocking(
        tmpFile: File,
        displayName: String,
        onProgress: (RuntimeProgress) -> Unit = {},
    ) = installer.importLocalPackageFileBlocking(tmpFile, displayName, onProgress)

    internal fun maxLocalImportCopyBytes(displayName: String) = installer.maxLocalImportCopyBytes(displayName)

    internal fun copyStreamWithLimit(input: InputStream, target: File, maxBytes: Long, limitLabel: String) =
        copyLimited(input, target, maxBytes, limitLabel)

    suspend fun importUserDirectX9LocalFile(
        uri: Uri,
        onProgress: (RuntimeProgress) -> Unit = {},
    ): Result<DirectX9ImportSummary> = install { directX.importUserDirectX9LocalFile(uri, onProgress) }

    internal fun importUserDirectX9FileBlocking(
        sourceFile: File,
        displayName: String,
        onProgress: (RuntimeProgress) -> Unit = {},
    ) = directX.importUserDirectX9FileBlocking(sourceFile, displayName, onProgress)

    suspend fun clearUserDirectX9Dlls(
        onProgress: (RuntimeProgress) -> Unit = {},
    ): Result<Int> = install { directX.clearUserDirectX9DllsBlocking(onProgress) }

    internal fun clearUserDirectX9DllsBlocking(onProgress: (RuntimeProgress) -> Unit = {}) =
        directX.clearUserDirectX9DllsBlocking(onProgress)

    suspend fun initializePrefixIfNeeded(
        onProgress: (RuntimeProgress) -> Unit,
    ): Result<Unit> = initializePrefixIfNeeded(forceRetryLav = false, onProgress = onProgress)

    suspend fun initializePrefixIfNeeded(
        forceRetryLav: Boolean,
        onProgress: (RuntimeProgress) -> Unit = {},
    ): Result<Unit> = install {
        prefixes.initializeTemplates(onProgress, forceRetryLav = forceRetryLav)
    }.onFailure { LauncherLogger.error(getLogsDir(), "PrefixInit", "initializePrefixIfNeeded failed: ${it.message}", it) }

    fun ensurePrefixBootstrappedBlocking(
        preferArm64Ec: Boolean = false,
        patchDefaultLocale: Boolean = true,
        onProgress: (RuntimeProgress) -> Unit = {},
    ) {
        WineSessionResources.maintainBlocking(files) {
            prefixes.initializeTemplates(onProgress, preferArm64Ec, patchDefaultLocale)
        }
    }

    fun ensurePrefixBootstrappedBlocking(
        workKey: String,
        useArm64Ec: Boolean,
        patchDefaultLocale: Boolean = true,
        onProgress: (RuntimeProgress) -> Unit = {},
    ): File = WineSessionResources.maintainBlocking(files) {
        prefixes.prepareGame(workKey, useArm64Ec, patchDefaultLocale, onProgress)
    }

    fun restoreWineBuiltinDlls(useArm64Ec: Boolean, dllNames: List<String>) =
        prefixes.restoreWineBuiltinDlls(useArm64Ec, dllNames, getPrefixDir())

    fun writeDynamicVulkanWrapperIcd(imageFs: File): File = prefixes.writeDynamicVulkanWrapperIcd(imageFs)
}
