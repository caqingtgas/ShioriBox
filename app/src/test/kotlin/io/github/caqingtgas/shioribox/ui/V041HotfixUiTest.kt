package io.github.caqingtgas.shioribox.ui

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.windowsizeclass.WindowWidthSizeClass
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import io.github.caqingtgas.shioribox.core.model.GameLocale
import io.github.caqingtgas.shioribox.core.model.PeArchitecture
import io.github.caqingtgas.shioribox.data.GameEntryEntity
import io.github.caqingtgas.shioribox.data.GameWorkGroup
import io.github.caqingtgas.shioribox.data.UserSettings
import io.github.caqingtgas.shioribox.diag.TelemetryConfig
import io.github.caqingtgas.shioribox.diag.TelemetryQueueStatus
import io.github.caqingtgas.shioribox.runtime.FastGameCopyPhase
import io.github.caqingtgas.shioribox.runtime.FastGameStorageManager
import io.github.caqingtgas.shioribox.runtime.FastGameStorageState
import io.github.caqingtgas.shioribox.runtime.RuntimeInstallStatus
import io.github.caqingtgas.shioribox.ui.library.DeleteWorkGroupBlockedDialog
import io.github.caqingtgas.shioribox.ui.library.GameDetailPanel
import io.github.caqingtgas.shioribox.ui.settings.SettingsScreen
import io.github.caqingtgas.shioribox.ui.theme.ShioriBoxTheme
import io.github.caqingtgas.shioribox.ui.theme.ThemeMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = Application::class, qualifiers = "w360dp-h800dp-xxhdpi")
class V041HotfixUiTest {

    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun snackbarRoutingSelectsOverlayOnlyForCompactAndMediumLibraryWithSelection() {
        assertTrue(shouldRouteSnackbarToOverlayDetail(WindowWidthSizeClass.Compact, TopDestination.LIBRARY, true))
        assertTrue(shouldRouteSnackbarToOverlayDetail(WindowWidthSizeClass.Medium, TopDestination.LIBRARY, true))

        assertFalse(shouldRouteSnackbarToOverlayDetail(WindowWidthSizeClass.Expanded, TopDestination.LIBRARY, true))
        assertFalse(shouldRouteSnackbarToOverlayDetail(WindowWidthSizeClass.Compact, TopDestination.LIBRARY, false))
        assertFalse(shouldRouteSnackbarToOverlayDetail(WindowWidthSizeClass.Medium, TopDestination.LIBRARY, false))
        assertFalse(shouldRouteSnackbarToOverlayDetail(WindowWidthSizeClass.Compact, TopDestination.RUNTIME, true))
        assertFalse(shouldRouteSnackbarToOverlayDetail(WindowWidthSizeClass.Medium, TopDestination.SETTINGS, true))
    }

    @Test
    fun detailSheetOverlayHostDisplaysForegroundSnackbar() {
        val message = "已同步变动存档至原目录"
        composeRule.setContent {
            ShioriBoxTheme(themeMode = ThemeMode.DARK) {
                val hostState = remember { SnackbarHostState() }
                LaunchedEffect(Unit) {
                    hostState.showSnackbar(message = message, duration = SnackbarDuration.Indefinite)
                }
                DetailSheetOverlayHost(snackbarHostState = hostState) {
                    Box(modifier = Modifier.fillMaxSize()) {
                        Text("详情正文占位")
                    }
                }
            }
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithText(message).assertIsDisplayed()
    }

    @Test
    fun tabletPortraitDrawerMountsSnackbarOnlyWhenVisible() {
        val message = "已重新识别《初雪之栞》"
        composeRule.setContent {
            ShioriBoxTheme(themeMode = ThemeMode.DARK) {
                val hostState = remember { SnackbarHostState() }
                LaunchedEffect(Unit) {
                    hostState.showSnackbar(message = message, duration = SnackbarDuration.Indefinite)
                }
                TabletPortraitDetailDrawer(
                    visible = false,
                    onDismiss = {},
                    snackbarHostState = hostState,
                    modifier = Modifier.fillMaxSize(),
                ) {
                    Text("隐藏内容")
                }
            }
        }
        composeRule.waitForIdle()
        assertTrue(
            "抽屉未展开时不应挂载抽屉前景 SnackbarHost",
            composeRule.onAllNodesWithText(message).fetchSemanticsNodes().isEmpty(),
        )
    }

    @Test
    fun deleteWorkGroupBlockedDialogCorruptModeTriggersBothActionsAndDismiss() {
        val rescueClicks = AtomicInteger(0)
        val forceDeleteClicks = AtomicInteger(0)
        val dismissClicks = AtomicInteger(0)

        composeRule.setContent {
            ShioriBoxTheme(themeMode = ThemeMode.DARK) {
                DeleteWorkGroupBlockedDialog(
                    workTitle = "初雪之栞",
                    reasonZh = "检测到异常高速副本，建议先导出救援存档。",
                    isCorrupt = true,
                    onRescueOrHandleSaves = { rescueClicks.incrementAndGet() },
                    onConfirmForceDiscardAndDelete = { forceDeleteClicks.incrementAndGet() },
                    onDismiss = { dismissClicks.incrementAndGet() },
                )
            }
        }
        composeRule.waitForIdle()

        composeRule.onNodeWithText("移除《初雪之栞》前需确认").assertIsDisplayed()
        composeRule.onNodeWithText("尚未回写原目录的存档将永久丢失", substring = true).assertIsDisplayed()
        composeRule.onNodeWithText("绝不会删除手机原目录里的游戏文件", substring = true).assertIsDisplayed()
        composeRule.onNodeWithText("导出救援存档").performClick()
        composeRule.onNodeWithText("丢弃高速副本并移除作品").performClick()
        composeRule.onNodeWithText("取消").performClick()

        assertEquals(1, rescueClicks.get())
        assertEquals(1, forceDeleteClicks.get())
        assertEquals(1, dismissClicks.get())
    }

    @Test
    fun deleteWorkGroupBlockedDialogNonCorruptModeShowsHandleSavesLabel() {
        val handleClicks = AtomicInteger(0)

        composeRule.setContent {
            ShioriBoxTheme(themeMode = ThemeMode.LIGHT) {
                DeleteWorkGroupBlockedDialog(
                    workTitle = "夏末回响",
                    reasonZh = "仍有未解决的存档冲突，无法自动释放高速空间。",
                    isCorrupt = false,
                    onRescueOrHandleSaves = { handleClicks.incrementAndGet() },
                    onConfirmForceDiscardAndDelete = {},
                    onDismiss = {},
                )
            }
        }
        composeRule.waitForIdle()

        composeRule.onNodeWithText("去处理存档").assertIsDisplayed().performClick()
        composeRule.onNodeWithText("丢弃高速副本并移除作品").assertIsDisplayed()
        assertEquals(1, handleClicks.get())
    }

    @Test
    fun detailPanelDeleteDialogExplainsCorruptConfirmationAndInvokesDeleteGroup() {
        val group = sampleWorkGroup()
        val normPath = FastGameStorageManager.normalizeExternalPath(group.gameDirPath)
        val corruptState = FastGameStorageState(
            dirKey = "1111222233334444",
            externalDirPath = normPath,
            fastDirPath = "/data/user/0/fast_games/1111222233334444",
            phase = FastGameCopyPhase.CORRUPT,
            totalBytes = 1_500_000_000L,
            fileCount = 30,
        )
        var deleteCalledWithCleanFast: Boolean? = null

        composeRule.setContent {
            ShioriBoxTheme(themeMode = ThemeMode.DARK) {
                GameDetailPanel(
                    group = group,
                    runtimeStatus = sampleReadyRuntimeStatus(),
                    fastStorageState = corruptState,
                    onSelectVariant = {},
                    onScanMoreVariants = {},
                    onLaunch = {},
                    onLocaleChange = {},
                    onAutoFitWindowChange = {},
                    onVideoSafeModeChange = {},
                    onDisabledHookDllsChange = {},
                    onRendererChange = {},
                    onVulkanDriverChange = {},
                    onWineRuntimeChange = {},
                    onTranslatorPresetChange = {},
                    onResolutionChange = {},
                    onVirtualDesktopChange = {},
                    onMountVirtualCdRomChange = {},
                    onOpenSaves = {},
                    onRescan = {},
                    onDeleteVariant = {},
                    onDeleteGroup = { _, cleanFast -> deleteCalledWithCleanFast = cleanFast },
                    onGoToRuntime = {},
                )
            }
        }
        composeRule.waitForIdle()

        composeRule.onNodeWithContentDescription("从书架移除").performClick()
        composeRule.waitForIdle()

        composeRule.onNodeWithText("异常高速副本处理确认", substring = true).assertIsDisplayed()
        composeRule.onNodeWithText("继续移除并处理异常副本").performClick()
        composeRule.waitForIdle()

        assertEquals(false, deleteCalledWithCleanFast)
    }

    @Test
    fun settingsPairedTelemetryShowsAppStatusReportButtonAndPreventsReentry() {
        val reportClicks = AtomicInteger(0)
        val pairedConfig = TelemetryConfig(
            enabled = true,
            endpointUrl = "https://diag.shioribox.example/inbox",
            bearerToken = "shiori_live_token_987654",
            pairingGeneration = 1L,
            pairedAtEpochMs = 1_760_000_000_000L,
        )

        composeRule.setContent {
            ShioriBoxTheme(themeMode = ThemeMode.DARK) {
                SettingsScreen(
                    settings = UserSettings(themeMode = ThemeMode.DARK),
                    logFileCount = 2,
                    logTotalBytes = 120_000L,
                    onThemeModeChange = {},
                    onGestureConfigChange = {},
                    onShowCapsuleChange = {},
                    onVerboseDiagnosticsChange = {},
                    onExportDiagnosticBundle = {},
                    onClearDiagnosticLogs = {},
                    onResetWarmContainer = {},
                    telemetryConfig = pairedConfig,
                    telemetryQueueStatus = TelemetryQueueStatus(pendingCount = 1, pendingBytes = 512_000L),
                    isSubmittingAppStatus = false,
                    onSubmitAppStatusReport = { reportClicks.incrementAndGet() },
                    initialDiagnosticsExpanded = true,
                    listState = LazyListState(firstVisibleItemIndex = 4),
                )
            }
        }
        composeRule.waitForIdle()

        composeRule.onNodeWithText("上报当前应用状态").assertIsDisplayed().performClick()
        assertEquals(1, reportClicks.get())
    }

    @Test
    fun settingsSubmittingAppStatusDisablesButtonAndShowsLoadingLabel() {
        val reportClicks = AtomicInteger(0)
        val pairedConfig = TelemetryConfig(
            enabled = true,
            endpointUrl = "https://diag.shioribox.example/inbox",
            bearerToken = "shiori_live_token_987654",
            pairingGeneration = 1L,
            pairedAtEpochMs = 1_760_000_000_000L,
        )

        composeRule.setContent {
            ShioriBoxTheme(themeMode = ThemeMode.DARK) {
                SettingsScreen(
                    settings = UserSettings(themeMode = ThemeMode.DARK),
                    logFileCount = 2,
                    logTotalBytes = 120_000L,
                    onThemeModeChange = {},
                    onGestureConfigChange = {},
                    onShowCapsuleChange = {},
                    onVerboseDiagnosticsChange = {},
                    onExportDiagnosticBundle = {},
                    onClearDiagnosticLogs = {},
                    onResetWarmContainer = {},
                    telemetryConfig = pairedConfig,
                    telemetryQueueStatus = TelemetryQueueStatus(),
                    isSubmittingAppStatus = true,
                    onSubmitAppStatusReport = { reportClicks.incrementAndGet() },
                    initialDiagnosticsExpanded = true,
                    listState = LazyListState(firstVisibleItemIndex = 4),
                )
            }
        }
        composeRule.waitForIdle()

        composeRule.onNodeWithText("正在上报状态…").assertIsDisplayed().assertIsNotEnabled()
        assertEquals(0, reportClicks.get())
    }

    @Test
    fun settingsUnpairedTelemetryHidesAppStatusReportButton() {
        composeRule.setContent {
            ShioriBoxTheme(themeMode = ThemeMode.DARK) {
                SettingsScreen(
                    settings = UserSettings(themeMode = ThemeMode.DARK),
                    logFileCount = 0,
                    logTotalBytes = 0L,
                    onThemeModeChange = {},
                    onGestureConfigChange = {},
                    onShowCapsuleChange = {},
                    onVerboseDiagnosticsChange = {},
                    onExportDiagnosticBundle = {},
                    onClearDiagnosticLogs = {},
                    onResetWarmContainer = {},
                    telemetryConfig = TelemetryConfig(),
                    telemetryQueueStatus = TelemetryQueueStatus(),
                    initialDiagnosticsExpanded = true,
                    listState = LazyListState(firstVisibleItemIndex = 4),
                )
            }
        }
        composeRule.waitForIdle()

        assertTrue(
            "未配对状态不应展示上报当前应用状态按钮",
            composeRule.onAllNodesWithText("上报当前应用状态").fetchSemanticsNodes().isEmpty(),
        )
    }

    private fun sampleWorkGroup(): GameWorkGroup {
        val entry = GameEntryEntity(
            id = "work-1-cn",
            title = "初雪之栞",
            gameDirPath = "/storage/emulated/0/Games/HatsuyukiNoShiori",
            executableName = "game_chs.exe",
            engineId = "kirikiri",
            engineDisplayName = "KiriKiri Z",
            peArchitecture = PeArchitecture.X86_32.name,
            selectedLocale = GameLocale.ZH_CN.name,
            recommendedLocale = GameLocale.ZH_CN.name,
            playTimeSeconds = 3_600L,
            lastPlayedEpochMs = 1_760_000_000_000L,
            addedAtEpochMs = 1_759_900_000_000L,
            variantLabel = "汉化版",
            isPrimaryLaunch = true,
        )
        return GameWorkGroup.groupEntries(listOf(entry)).single()
    }

    private fun sampleReadyRuntimeStatus(): RuntimeInstallStatus = RuntimeInstallStatus(
        isReadyToLaunch = true,
        installedIds = emptySet(),
        missingRequiredIds = emptyList(),
        imageFsVersion = "imagefs-v2",
        wineBinaryPath = "/data/files/runtimes/proton-arm64ec/bin/wine",
        box64BinaryPath = null,
        notoFontInstalled = true,
        lavFiltersInstalled = true,
        prefixInitialized = true,
        arm64EcInstalled = true,
        cncDdrawInstalled = false,
        dxvkSarekInstalled = false,
        dxvkModernInstalled = false,
        hasArm64EcStack = true,
        hasWow64Stack = false,
        turnipInstalled = true,
        turnipLibraryName = "vulkan.ad07xx.so",
        openSourceFontsReady = true,
        lavRegisteredArchs = setOf("arm64ec"),
        outdatedIds = emptySet(),
    )
}
