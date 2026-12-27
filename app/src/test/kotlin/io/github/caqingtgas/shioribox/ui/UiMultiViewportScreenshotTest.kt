package io.github.caqingtgas.shioribox.ui

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas as AndroidCanvas
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.inspector.WindowInspector
import androidx.activity.ComponentActivity
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.VerticalDivider
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.unit.dp
import io.github.caqingtgas.shioribox.core.doctor.DiagnosisSeverity
import io.github.caqingtgas.shioribox.core.doctor.DiagnosticFinding
import io.github.caqingtgas.shioribox.core.doctor.RepairActionType
import io.github.caqingtgas.shioribox.core.manifest.RuntimeCatalog
import io.github.caqingtgas.shioribox.core.model.GameLocale
import io.github.caqingtgas.shioribox.core.model.LaunchTrack
import io.github.caqingtgas.shioribox.core.model.PeArchitecture
import io.github.caqingtgas.shioribox.core.model.WebGameKind
import io.github.caqingtgas.shioribox.core.model.WebGameProbeResult
import io.github.caqingtgas.shioribox.data.GameEntryEntity
import io.github.caqingtgas.shioribox.data.GameWorkGroup
import io.github.caqingtgas.shioribox.data.UserSettings
import io.github.caqingtgas.shioribox.diag.TelemetryConfig
import io.github.caqingtgas.shioribox.diag.TelemetryQueueStatus
import io.github.caqingtgas.shioribox.runtime.FastGameCopyPhase
import io.github.caqingtgas.shioribox.runtime.FastGameCopyProgress
import io.github.caqingtgas.shioribox.runtime.FastGameStorageManager
import io.github.caqingtgas.shioribox.runtime.FastGameStorageState
import io.github.caqingtgas.shioribox.runtime.RuntimeInstallStatus
import io.github.caqingtgas.shioribox.runtime.TouchGestureConfig
import io.github.caqingtgas.shioribox.ui.game.CrashDoctorDialogContent
import io.github.caqingtgas.shioribox.ui.game.GameControlOverlay
import io.github.caqingtgas.shioribox.ui.library.DeleteWorkGroupBlockedDialog
import io.github.caqingtgas.shioribox.ui.library.GameDetailPanel
import io.github.caqingtgas.shioribox.ui.library.LibraryScreen
import io.github.caqingtgas.shioribox.ui.runtime.RuntimeScreen
import io.github.caqingtgas.shioribox.ui.settings.SettingsScreen
import io.github.caqingtgas.shioribox.ui.theme.ShioriBoxTheme
import io.github.caqingtgas.shioribox.ui.theme.ShioriTheme
import io.github.caqingtgas.shioribox.ui.theme.ThemeMode
import io.github.caqingtgas.shioribox.update.ReleaseManifest
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowLooper
import java.io.File
import java.io.FileOutputStream

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = Application::class)
class UiMultiViewportScreenshotTest {

    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    // -------------------------------------------------------------------------
    // 1–6: 360dp 手机竖屏 (w360dp-h800dp-xxhdpi)
    // -------------------------------------------------------------------------

    @Test
    @Config(qualifiers = "w360dp-h800dp-xxhdpi")
    fun capture01_phone360dp_libraryDark() {
        val groups = sampleWorkGroups()
        composeRule.setContent {
            PhoneShell(themeMode = ThemeMode.DARK, currentTab = TopDestination.LIBRARY) {
                LibraryScreen(
                    workGroups = groups,
                    selectedGroupDirPath = null,
                    fastStorageStates = sampleFastStates(groups),
                    runtimeReady = true,
                    isExpandedWidth = false,
                    availableUpdate = sampleUpdateManifest(),
                    onSelectGroup = {},
                    onLaunchGame = {},
                    onImportDirectory = {},
                    onGoToRuntime = {},
                )
            }
        }
        composeRule.waitForIdle()
        // 核验 360dp 稳定双列不坍塌：《初雪之栞》与《夏末回响》同排并列
        val card1 = composeRule.onNodeWithText("初雪之栞").fetchSemanticsNode().boundsInRoot
        val card2 = composeRule.onNodeWithText("夏末回响").fetchSemanticsNode().boundsInRoot
        assertTrue("360dp 书架应稳定呈双列布局: card1=$card1, card2=$card2", card2.left > card1.right)
        assertZeroFrontScreenJargon()
        saveScreenshot("01_phone_360dp_library_dark.png")
    }

    @Test
    @Config(qualifiers = "w360dp-h800dp-xxhdpi")
    fun capture02_phone360dp_libraryLight() {
        val groups = sampleWorkGroups()
        composeRule.setContent {
            PhoneShell(themeMode = ThemeMode.LIGHT, currentTab = TopDestination.LIBRARY) {
                LibraryScreen(
                    workGroups = groups,
                    selectedGroupDirPath = null,
                    fastStorageStates = sampleFastStates(groups),
                    runtimeReady = true,
                    isExpandedWidth = false,
                    availableUpdate = sampleUpdateManifest(),
                    onSelectGroup = {},
                    onLaunchGame = {},
                    onImportDirectory = {},
                    onGoToRuntime = {},
                )
            }
        }
        composeRule.waitForIdle()
        assertZeroFrontScreenJargon()
        saveScreenshot("02_phone_360dp_library_light.png")
    }

    @Test
    @Config(qualifiers = "w360dp-h800dp-xxhdpi")
    fun capture03_phone360dp_detailDark() {
        val groups = sampleWorkGroups()
        val first = groups.first()
        composeRule.setContent {
            ShioriBoxTheme(themeMode = ThemeMode.DARK) {
                Surface(color = MaterialTheme.colorScheme.surface, modifier = Modifier.fillMaxSize()) {
                    SampleDetailPanel(
                        group = first,
                        fastState = sampleFastStates(groups)[FastGameStorageManager.normalizeExternalPath(first.gameDirPath)],
                    )
                }
            }
        }
        composeRule.waitForIdle()
        assertZeroFrontScreenJargon()
        saveScreenshot("03_phone_360dp_detail_dark.png")
    }

    @Test
    @Config(qualifiers = "w360dp-h800dp-xxhdpi")
    fun capture04_phone360dp_detailLight() {
        val groups = sampleWorkGroups()
        val first = groups.first()
        composeRule.setContent {
            ShioriBoxTheme(themeMode = ThemeMode.LIGHT) {
                Surface(color = MaterialTheme.colorScheme.surface, modifier = Modifier.fillMaxSize()) {
                    SampleDetailPanel(
                        group = first,
                        fastState = sampleFastStates(groups)[FastGameStorageManager.normalizeExternalPath(first.gameDirPath)],
                    )
                }
            }
        }
        composeRule.waitForIdle()
        assertZeroFrontScreenJargon()
        saveScreenshot("04_phone_360dp_detail_light.png")
    }

    @Test
    @Config(qualifiers = "w360dp-h800dp-xxhdpi")
    fun capture05_phone360dp_runtimeDark() {
        composeRule.setContent {
            PhoneShell(themeMode = ThemeMode.DARK, currentTab = TopDestination.RUNTIME) {
                RuntimeScreen(
                    status = sampleRuntimeStatus(),
                    progress = null,
                    batchProgress = RuntimeBatchProgress(
                        stageZh = "下载开源多字体族与图形加速组件…",
                        currentComponentName = "开源字体包",
                        completedCount = 2,
                        totalCount = 4,
                        downloadedBytes = 128L * 1024 * 1024,
                        totalBytes = 215L * 1024 * 1024,
                        overallPercent = 60,
                        canCancel = true,
                    ),
                    catalog = RuntimeCatalog.defaultComponents(),
                    gpuRenderer = "Adreno (TM) 740",
                    onInstallPrimaryEngine = {},
                    onInstallBackupWow64 = {},
                    onCancelDownload = {},
                    onInstallSingleOnline = {},
                    onReinitializePrefix = {},
                    onImportLocalPack = {},
                    onOpenOfficialVcRedist = {},
                    onClearUserDirectX9 = {},
                    isBusy = true,
                )
            }
        }
        composeRule.waitForIdle()
        assertZeroFrontScreenJargon()
        saveScreenshot("05_phone_360dp_runtime_dark.png")
    }

    @Test
    @Config(qualifiers = "w360dp-h800dp-xxhdpi")
    fun capture06_phone360dp_settingsDark() {
        composeRule.setContent {
            PhoneShell(themeMode = ThemeMode.DARK, currentTab = TopDestination.SETTINGS) {
                SampleSettingsScreen(themeMode = ThemeMode.DARK)
            }
        }
        composeRule.waitForIdle()
        assertZeroFrontScreenJargon()
        saveScreenshot("06_phone_360dp_settings_dark.png")
    }

    // -------------------------------------------------------------------------
    // 7–8: 手机横屏 (w800dp-h360dp-xxhdpi)
    // -------------------------------------------------------------------------

    @Test
    @Config(qualifiers = "w800dp-h360dp-xxhdpi")
    fun capture07_phoneLandscape800x360_gameOverlayDark() {
        composeRule.setContent {
            ShioriBoxTheme(themeMode = ThemeMode.DARK) {
                Box(modifier = Modifier.fillMaxSize()) {
                    // 模拟视觉小说横屏舞台与底部经典对话框（验证悬浮控制条绝不遮挡字幕区）
                    SimulatedVisualNovelStage()
                    GameControlOverlay(
                        expanded = true,
                        onExpandedChange = {},
                        moreMenuExpanded = true,
                        onMoreMenuExpandedChange = {},
                        ctrlLocked = true,
                        isWebTrack = false,
                        autoFitWindow = true,
                        precisionMode = false,
                        telemetryActive = true,
                        switchTrackLabel = "切轻运行舱",
                        onToggleCtrlLock = {},
                        onBacklog = {},
                        onToggleSoftKeyboard = {},
                        onRequestExit = {},
                    )
                }
            }
        }
        composeRule.waitForIdle()
        // 核验「更多」面板最底行不遮挡底部对话框
        val exitItem = composeRule.onNodeWithText("退出作品").fetchSemanticsNode().boundsInRoot
        val speakerName = composeRule.onNodeWithText("白川 栞").fetchSemanticsNode().boundsInRoot
        assertTrue("悬浮更多面板不应遮挡底部对话框: exitItem=$exitItem, speaker=$speakerName", exitItem.bottom < speakerName.top)
        assertZeroFrontScreenJargon()
        saveScreenshot("07_phone_landscape_800x360_game_overlay_dark.png")
    }

    @Test
    @Config(qualifiers = "w800dp-h360dp-xxhdpi")
    fun capture08_phoneLandscape800x360_crashDoctorDark() {
        composeRule.setContent {
            ShioriBoxTheme(themeMode = ThemeMode.DARK) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(Color(0xFF0A0B0F)),
                    contentAlignment = Alignment.Center,
                ) {
                    CrashDoctorDialogContent(
                        gameTitle = "初雪之栞",
                        exitCode = 139,
                        findings = sampleCrashFindings(),
                        onApplyRepairAndRetry = {},
                        onExportDiagnostic = {},
                        onDismiss = {},
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
                    )
                }
            }
        }
        composeRule.waitForIdle()
        // 验证横屏弹窗底栏两个按钮完整处于可视区域内
        val exportBtn = composeRule.onNodeWithText("导出诊断包").fetchSemanticsNode().boundsInRoot
        val backBtn = composeRule.onNodeWithText("返回书架").fetchSemanticsNode().boundsInRoot
        assertTrue("导出诊断包按钮高度异常: $exportBtn", exportBtn.height > 20f)
        assertTrue("返回书架按钮高度异常: $backBtn", backBtn.height > 20f)
        saveScreenshot("08_phone_landscape_800x360_crash_doctor_dark.png")
    }

    // -------------------------------------------------------------------------
    // 9–11: 平板横屏 (w1280dp-h800dp-xhdpi)
    // -------------------------------------------------------------------------

    @Test
    @Config(qualifiers = "w1280dp-h800dp-xhdpi")
    fun capture09_tabletLandscape1280x800_libraryDark() {
        val groups = sampleWorkGroups()
        val fastStates = sampleFastStates(groups)
        composeRule.setContent {
            TabletShell(themeMode = ThemeMode.DARK, currentTab = TopDestination.LIBRARY) {
                Row(modifier = Modifier.fillMaxSize()) {
                    LibraryScreen(
                        workGroups = groups,
                        selectedGroupDirPath = groups.first().gameDirPath,
                        fastStorageStates = fastStates,
                        runtimeReady = true,
                        isExpandedWidth = true,
                        onSelectGroup = {},
                        onLaunchGame = {},
                        onImportDirectory = {},
                        onGoToRuntime = {},
                        modifier = Modifier.weight(1f),
                    )
                    VerticalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f))
                    Surface(
                        color = MaterialTheme.colorScheme.surface,
                        contentColor = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier
                            .width(392.dp)
                            .fillMaxHeight(),
                    ) {
                        SampleDetailPanel(
                            group = groups.first(),
                            fastState = fastStates[FastGameStorageManager.normalizeExternalPath(groups.first().gameDirPath)],
                        )
                    }
                }
            }
        }
        composeRule.waitForIdle()
        assertZeroFrontScreenJargon()
        saveScreenshot("09_tablet_landscape_1280x800_library_dark.png")
    }

    @Test
    @Config(qualifiers = "w1280dp-h800dp-xhdpi")
    fun capture10_tabletLandscape1280x800_libraryLight() {
        val groups = sampleWorkGroups()
        val fastStates = sampleFastStates(groups)
        composeRule.setContent {
            TabletShell(themeMode = ThemeMode.LIGHT, currentTab = TopDestination.LIBRARY) {
                Row(modifier = Modifier.fillMaxSize()) {
                    LibraryScreen(
                        workGroups = groups,
                        selectedGroupDirPath = groups.first().gameDirPath,
                        fastStorageStates = fastStates,
                        runtimeReady = true,
                        isExpandedWidth = true,
                        onSelectGroup = {},
                        onLaunchGame = {},
                        onImportDirectory = {},
                        onGoToRuntime = {},
                        modifier = Modifier.weight(1f),
                    )
                    VerticalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f))
                    Surface(
                        color = MaterialTheme.colorScheme.surface,
                        contentColor = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier
                            .width(392.dp)
                            .fillMaxHeight(),
                    ) {
                        SampleDetailPanel(
                            group = groups.first(),
                            fastState = fastStates[FastGameStorageManager.normalizeExternalPath(groups.first().gameDirPath)],
                        )
                    }
                }
            }
        }
        composeRule.waitForIdle()
        assertZeroFrontScreenJargon()
        saveScreenshot("10_tablet_landscape_1280x800_library_light.png")
    }

    @Test
    @Config(qualifiers = "w1280dp-h800dp-xhdpi")
    fun capture11_tabletLandscape1280x800_settingsDark() {
        composeRule.setContent {
            TabletShell(themeMode = ThemeMode.DARK, currentTab = TopDestination.SETTINGS) {
                SampleSettingsScreen(themeMode = ThemeMode.DARK)
            }
        }
        composeRule.waitForIdle()
        assertZeroFrontScreenJargon()
        saveScreenshot("11_tablet_landscape_1280x800_settings_dark.png")
    }

    // -------------------------------------------------------------------------
    // 12: 平板竖屏 (w800dp-h1280dp-xhdpi)
    // -------------------------------------------------------------------------

    @Test
    @Config(qualifiers = "w800dp-h1280dp-xhdpi")
    fun capture12_tabletPortrait800x1280_libraryDark() {
        val groups = sampleWorkGroups()
        composeRule.setContent {
            TabletShell(themeMode = ThemeMode.DARK, currentTab = TopDestination.LIBRARY) {
                LibraryScreen(
                    workGroups = groups,
                    selectedGroupDirPath = null,
                    fastStorageStates = sampleFastStates(groups),
                    runtimeReady = true,
                    isExpandedWidth = false,
                    isMediumWidth = true,
                    availableUpdate = sampleUpdateManifest(),
                    onSelectGroup = {},
                    onLaunchGame = {},
                    onImportDirectory = {},
                    onGoToRuntime = {},
                )
            }
        }
        composeRule.waitForIdle()
        assertZeroFrontScreenJargon()
        saveScreenshot("12_tablet_portrait_800x1280_library_dark.png")
    }

    // -------------------------------------------------------------------------
    // 13–18: Wave E-FIX-2 补齐关键多视口真图（总计 18 张全覆盖）
    // -------------------------------------------------------------------------

    @Test
    @Config(qualifiers = "w360dp-h800dp-xxhdpi")
    fun capture13_phone360dp_runtimeLight() {
        composeRule.setContent {
            PhoneShell(themeMode = ThemeMode.LIGHT, currentTab = TopDestination.RUNTIME) {
                RuntimeScreen(
                    status = sampleRuntimeStatus(outdatedIds = setOf("vulkan-wrapper")),
                    progress = null,
                    batchProgress = null,
                    catalog = RuntimeCatalog.defaultComponents(),
                    gpuRenderer = "Adreno (TM) 740",
                    onInstallPrimaryEngine = {},
                    onInstallBackupWow64 = {},
                    onUpgradeOutdated = {},
                    onCancelDownload = {},
                    onInstallSingleOnline = {},
                    onReinitializePrefix = {},
                    onImportLocalPack = {},
                    onOpenOfficialVcRedist = {},
                    onClearUserDirectX9 = {},
                    isBusy = false,
                )
            }
        }
        composeRule.waitForIdle()
        assertZeroFrontScreenJargon()
        saveScreenshot("13_phone_360dp_runtime_light.png")
    }

    @Test
    @Config(qualifiers = "w360dp-h800dp-xxhdpi")
    fun capture14_phone360dp_settingsLightDiagExpanded() {
        val groups = sampleWorkGroups()
        composeRule.setContent {
            PhoneShell(themeMode = ThemeMode.LIGHT, currentTab = TopDestination.SETTINGS) {
                SampleSettingsScreen(
                    themeMode = ThemeMode.LIGHT,
                    workGroups = groups,
                    linkedSelectedWorkTitle = groups.first().title,
                    telemetryConfig = samplePairedTelemetryConfig(),
                    telemetryQueueStatus = sampleTelemetryQueueStatus(),
                    initialDiagnosticsExpanded = true,
                    listState = LazyListState(firstVisibleItemIndex = 4),
                )
            }
        }
        composeRule.waitForIdle()
        assertZeroFrontScreenJargon()
        saveScreenshot("14_phone_360dp_settings_light_diag_expanded.png")
    }

    @Test
    @Config(qualifiers = "w360dp-h800dp-xxhdpi")
    fun capture15_phone360dp_settingsDarkDiagExpanded() {
        val groups = sampleWorkGroups()
        composeRule.setContent {
            PhoneShell(themeMode = ThemeMode.DARK, currentTab = TopDestination.SETTINGS) {
                SampleSettingsScreen(
                    themeMode = ThemeMode.DARK,
                    workGroups = groups,
                    linkedSelectedWorkTitle = null,
                    telemetryConfig = samplePairedTelemetryConfig(),
                    telemetryQueueStatus = sampleTelemetryQueueStatus(),
                    initialDiagnosticsExpanded = true,
                    listState = LazyListState(firstVisibleItemIndex = 4),
                )
            }
        }
        composeRule.waitForIdle()
        assertZeroFrontScreenJargon()
        saveScreenshot("15_phone_360dp_settings_dark_diag_expanded.png")
    }

    @Test
    @Config(qualifiers = "w800dp-h1280dp-xhdpi")
    fun capture16_tabletPortrait800x1280_libraryLight() {
        val groups = sampleWorkGroups()
        composeRule.setContent {
            TabletShell(themeMode = ThemeMode.LIGHT, currentTab = TopDestination.LIBRARY) {
                LibraryScreen(
                    workGroups = groups,
                    selectedGroupDirPath = null,
                    fastStorageStates = sampleFastStates(groups),
                    runtimeReady = true,
                    isExpandedWidth = false,
                    isMediumWidth = true,
                    availableUpdate = sampleUpdateManifest(),
                    onSelectGroup = {},
                    onLaunchGame = {},
                    onImportDirectory = {},
                    onGoToRuntime = {},
                )
            }
        }
        composeRule.waitForIdle()
        assertZeroFrontScreenJargon()
        saveScreenshot("16_tablet_portrait_800x1280_library_light.png")
    }

    @Test
    @Config(qualifiers = "w800dp-h1280dp-xhdpi")
    fun capture17_tabletPortrait800x1280_drawerDark() {
        val groups = sampleWorkGroups()
        val fastStates = sampleFastStates(groups)
        val selected = groups.first()
        composeRule.setContent {
            Box(modifier = Modifier.fillMaxSize()) {
                TabletShell(themeMode = ThemeMode.DARK, currentTab = TopDestination.LIBRARY) {
                    LibraryScreen(
                        workGroups = groups,
                        selectedGroupDirPath = selected.gameDirPath,
                        fastStorageStates = fastStates,
                        runtimeReady = true,
                        isExpandedWidth = false,
                        isMediumWidth = true,
                        onSelectGroup = {},
                        onLaunchGame = {},
                        onImportDirectory = {},
                        onGoToRuntime = {},
                    )
                }
                ShioriBoxTheme(themeMode = ThemeMode.DARK) {
                    TabletPortraitDetailDrawer(
                        visible = true,
                        onDismiss = {},
                        modifier = Modifier.fillMaxSize(),
                    ) {
                        SampleDetailPanel(
                            group = selected,
                            fastState = fastStates[FastGameStorageManager.normalizeExternalPath(selected.gameDirPath)],
                            modifier = Modifier.weight(1f),
                        )
                    }
                }
            }
        }
        composeRule.waitForIdle()
        assertZeroFrontScreenJargon()
        saveScreenshot("17_tablet_portrait_800x1280_drawer_dark.png")
    }

    @Test
    @Config(qualifiers = "w1280dp-h800dp-xhdpi")
    fun capture18_tabletLandscape1280x800_settingsLight() {
        composeRule.setContent {
            TabletShell(themeMode = ThemeMode.LIGHT, currentTab = TopDestination.SETTINGS) {
                SampleSettingsScreen(themeMode = ThemeMode.LIGHT)
            }
        }
        composeRule.waitForIdle()
        assertZeroFrontScreenJargon()
        saveScreenshot("18_tablet_landscape_1280x800_settings_light.png")
    }

    @Test
    @Config(qualifiers = "w800dp-h360dp-xxhdpi")
    fun capture19_phoneLandscape800x360_libraryLight() {
        val groups = sampleWorkGroups()
        val fastStates = sampleFastStates(groups)
        composeRule.setContent {
            TabletShell(themeMode = ThemeMode.LIGHT, currentTab = TopDestination.LIBRARY) {
                LibraryScreen(
                    workGroups = groups,
                    selectedGroupDirPath = groups.first().gameDirPath,
                    fastStorageStates = fastStates,
                    runtimeReady = true,
                    isMaintenanceBusy = false,
                    isExpandedWidth = false,
                    availableUpdate = null,
                    updateBannerDismissed = true,
                    onSelectGroup = {},
                    onLaunchGame = {},
                    onImportDirectory = {},
                    onGoToRuntime = {},
                )
            }
        }
        composeRule.waitForIdle()
        assertZeroFrontScreenJargon()
        saveScreenshot("19_phone_landscape_800x360_library_light.png")
    }

    // -------------------------------------------------------------------------
    // 20–23: v0.4.1 真机体验修复 4 张多视口真实渲染截图
    // -------------------------------------------------------------------------

    @OptIn(ExperimentalMaterial3Api::class)
    @Test
    @Config(qualifiers = "w360dp-h800dp-xxhdpi")
    fun capture20_phone360dp_detailSheetForegroundSnackbar() {
        val groups = sampleWorkGroups()
        val fastStates = sampleFastStates(groups)
        val first = groups.first()
        val snackbarMessage = "已回写 2 个变动文件至原目录"
        composeRule.setContent {
            val snackbarHostState = remember { SnackbarHostState() }
            LaunchedEffect(Unit) {
                snackbarHostState.showSnackbar(
                    message = snackbarMessage,
                    duration = SnackbarDuration.Indefinite,
                )
            }
            PhoneShell(themeMode = ThemeMode.DARK, currentTab = TopDestination.LIBRARY) {
                LibraryScreen(
                    workGroups = groups,
                    selectedGroupDirPath = first.gameDirPath,
                    fastStorageStates = fastStates,
                    runtimeReady = true,
                    isExpandedWidth = false,
                    onSelectGroup = {},
                    onLaunchGame = {},
                    onImportDirectory = {},
                    onGoToRuntime = {},
                )
                ModalBottomSheet(
                    onDismissRequest = {},
                    sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
                ) {
                    DetailSheetOverlayHost(snackbarHostState = snackbarHostState) {
                        SampleDetailPanel(
                            group = first,
                            fastState = fastStates[FastGameStorageManager.normalizeExternalPath(first.gameDirPath)],
                        )
                    }
                }
            }
        }
        composeRule.waitForIdle()
        val snackNodes = composeRule.onAllNodesWithText(snackbarMessage).fetchSemanticsNodes()
        assertTrue("详情层前景应仅渲染唯一 SnackbarHost: count=${snackNodes.size}", snackNodes.size == 1)
        val snackBounds = snackNodes.single().boundsInRoot
        assertTrue("前景 Snackbar 应具备有效可视尺寸: $snackBounds", snackBounds.width > 100f && snackBounds.height > 20f)
        assertZeroFrontScreenJargon()
        saveScreenshot("20_phone_360dp_detail_sheet_foreground_snackbar.png")
    }

    @Test
    @Config(qualifiers = "w360dp-h800dp-xxhdpi")
    fun capture21_phone360dp_deleteCorruptFastCopyDialog() {
        val groups = sampleWorkGroups()
        val first = groups.first()
        val normPath = FastGameStorageManager.normalizeExternalPath(first.gameDirPath)
        val corruptFastState = FastGameStorageState(
            dirKey = "1111222233334444",
            externalDirPath = normPath,
            fastDirPath = "/data/user/0/fast_games/1111222233334444",
            phase = FastGameCopyPhase.CORRUPT,
            totalBytes = 2_380_000_000L,
            fileCount = 48,
            lastSyncErrorZh = "检测到高速副本校验异常，为防止丢失未回写进度已阻止直接移除。",
        )
        composeRule.setContent {
            ShioriBoxTheme(themeMode = ThemeMode.DARK) {
                Surface(color = MaterialTheme.colorScheme.surface, modifier = Modifier.fillMaxSize()) {
                    SampleDetailPanel(
                        group = first,
                        fastState = corruptFastState,
                    )
                    DeleteWorkGroupBlockedDialog(
                        workTitle = first.title,
                        reasonZh = "检测到异常高速副本，内部可能仍保留尚未回写的进度，直接移除前请先确认处理方式。",
                        isCorrupt = true,
                        onRescueOrHandleSaves = {},
                        onConfirmForceDiscardAndDelete = {},
                        onDismiss = {},
                    )
                }
            }
        }
        composeRule.waitForIdle()
        val titleBounds = composeRule.onNode(
            hasText("移除《初雪之栞》前需确认") and hasAnyAncestor(isDialog()),
        ).fetchSemanticsNode().boundsInRoot
        val rescueBounds = composeRule.onNode(
            hasText("导出救援存档") and hasAnyAncestor(isDialog()),
        ).fetchSemanticsNode().boundsInRoot
        val discardBounds = composeRule.onNode(
            hasText("丢弃高速副本并移除作品") and hasAnyAncestor(isDialog()),
        ).fetchSemanticsNode().boundsInRoot
        val cancelBounds = composeRule.onNode(
            hasText("取消") and hasAnyAncestor(isDialog()),
        ).fetchSemanticsNode().boundsInRoot
        assertTrue("弹窗标题尺寸异常: $titleBounds", titleBounds.height > 10f)
        assertTrue("导出救援存档按钮尺寸异常: $rescueBounds", rescueBounds.height > 20f)
        assertTrue("丢弃高速副本并移除作品按钮尺寸异常: $discardBounds", discardBounds.height > 20f)
        assertTrue("取消按钮尺寸异常: $cancelBounds", cancelBounds.height > 10f)
        assertTrue("弹窗双按钮应垂直清晰排列: rescue=$rescueBounds, discard=$discardBounds", discardBounds.top > rescueBounds.bottom)
        assertZeroFrontScreenJargon()
        saveScreenshot("21_phone_360dp_delete_corrupt_fast_copy_dialog.png")
    }

    @Test
    @Config(qualifiers = "w800dp-h1280dp-xhdpi")
    fun capture22_tablet800dp_portraitDrawerForegroundSnackbar() {
        val groups = sampleWorkGroups()
        val fastStates = sampleFastStates(groups)
        val selected = groups.first()
        val snackbarMessage = "已重新识别《初雪之栞》"
        composeRule.setContent {
            val snackbarHostState = remember { SnackbarHostState() }
            LaunchedEffect(Unit) {
                snackbarHostState.showSnackbar(
                    message = snackbarMessage,
                    duration = SnackbarDuration.Indefinite,
                )
            }
            Box(modifier = Modifier.fillMaxSize()) {
                TabletShell(themeMode = ThemeMode.DARK, currentTab = TopDestination.LIBRARY) {
                    LibraryScreen(
                        workGroups = groups,
                        selectedGroupDirPath = selected.gameDirPath,
                        fastStorageStates = fastStates,
                        runtimeReady = true,
                        isExpandedWidth = false,
                        isMediumWidth = true,
                        onSelectGroup = {},
                        onLaunchGame = {},
                        onImportDirectory = {},
                        onGoToRuntime = {},
                    )
                }
                ShioriBoxTheme(themeMode = ThemeMode.DARK) {
                    TabletPortraitDetailDrawer(
                        visible = true,
                        onDismiss = {},
                        snackbarHostState = snackbarHostState,
                        modifier = Modifier.fillMaxSize(),
                    ) {
                        SampleDetailPanel(
                            group = selected,
                            fastState = fastStates[FastGameStorageManager.normalizeExternalPath(selected.gameDirPath)],
                            modifier = Modifier.weight(1f),
                        )
                    }
                }
            }
        }
        composeRule.waitForIdle()
        val snackNodes = composeRule.onAllNodesWithText(snackbarMessage).fetchSemanticsNodes()
        assertTrue("平板竖屏抽屉前景应仅渲染唯一 SnackbarHost: count=${snackNodes.size}", snackNodes.size == 1)
        val snackBounds = snackNodes.single().boundsInRoot
        assertTrue("抽屉前景 Snackbar 尺寸异常: $snackBounds", snackBounds.width > 100f && snackBounds.height > 20f)
        assertZeroFrontScreenJargon()
        saveScreenshot("22_tablet_800dp_portrait_drawer_foreground_snackbar.png")
    }

    @Test
    @Config(qualifiers = "w360dp-h800dp-xxhdpi")
    fun capture23_phone360dp_settingsAppStatusReportButton() {
        val groups = sampleWorkGroups()
        composeRule.setContent {
            PhoneShell(themeMode = ThemeMode.DARK, currentTab = TopDestination.SETTINGS) {
                SampleSettingsScreen(
                    themeMode = ThemeMode.DARK,
                    workGroups = groups,
                    linkedSelectedWorkTitle = groups.first().title,
                    telemetryConfig = samplePairedTelemetryConfig(),
                    telemetryQueueStatus = sampleTelemetryQueueStatus(),
                    initialDiagnosticsExpanded = true,
                    listState = LazyListState(firstVisibleItemIndex = 4),
                )
            }
        }
        composeRule.waitForIdle()
        val reportBtn = composeRule.onNodeWithText("上报当前应用状态").fetchSemanticsNode().boundsInRoot
        val testConnBtn = composeRule.onNodeWithText("测试连接").fetchSemanticsNode().boundsInRoot
        val flushBtn = composeRule.onNodeWithText("立即补传").fetchSemanticsNode().boundsInRoot
        assertTrue("上报当前应用状态按钮尺寸异常: $reportBtn", reportBtn.width > 160f && reportBtn.height > 20f)
        assertTrue("测试连接与立即补传应并排不重叠: test=$testConnBtn, flush=$flushBtn", flushBtn.left > testConnBtn.right)
        assertTrue("上报按钮应与下方按钮行垂直分离: report=$reportBtn, test=$testConnBtn", testConnBtn.top > reportBtn.bottom)
        assertZeroFrontScreenJargon()
        saveScreenshot("23_phone_360dp_settings_app_status_report_button.png")
    }

    // -------------------------------------------------------------------------
    // Shared test shells, fixtures & assertions
    // -------------------------------------------------------------------------

    private fun assertZeroFrontScreenJargon() {
        val forbidden = listOf("DXVK", "Box64", "FEX", "WoW64", "ARM64EC", "imagefs", "Prefix", "HAL", "Registry", "SHA-256")
        for (term in forbidden) {
            val matches = composeRule.onAllNodesWithText(term, substring = true, ignoreCase = true)
                .fetchSemanticsNodes()
            assertTrue("前台首屏不应出现底层术语「$term」", matches.isEmpty())
        }
    }

    private fun saveScreenshot(fileName: String) {
        composeRule.waitForIdle()
        ShadowLooper.shadowMainLooper().idle()
        val decorView = composeRule.activity.window.decorView
        val width = decorView.width
        val height = decorView.height
        assertTrue("视图尺寸异常: ${width}x${height}", width > 0 && height > 0)
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = AndroidCanvas(bitmap)
        decorView.draw(canvas)

        // 将同时挂载在活动窗口之上的 Dialog / ModalBottomSheet 顶层窗口按 Z 序叠加
        val globalViews = runCatching { WindowInspector.getGlobalWindowViews() }.getOrDefault(emptyList())
        val baseLoc = IntArray(2)
        decorView.getLocationOnScreen(baseLoc)
        for (view in globalViews) {
            if (view === decorView || view.visibility != View.VISIBLE || view.width <= 0 || view.height <= 0) {
                continue
            }
            val lp = view.layoutParams as? WindowManager.LayoutParams
            if (lp != null && (lp.flags and WindowManager.LayoutParams.FLAG_DIM_BEHIND) != 0) {
                val alpha = (lp.dimAmount.coerceIn(0f, 1f) * 255f).toInt()
                if (alpha > 0) {
                    canvas.drawColor(android.graphics.Color.argb(alpha, 0, 0, 0))
                }
            }
            val loc = IntArray(2)
            view.getLocationOnScreen(loc)
            var dx = (loc[0] - baseLoc[0]).toFloat()
            var dy = (loc[1] - baseLoc[1]).toFloat()
            if (dx == 0f && dy == 0f && (view.width < width || view.height < height)) {
                val gravity = lp?.gravity ?: Gravity.CENTER
                val hGravity = gravity and Gravity.HORIZONTAL_GRAVITY_MASK
                val vGravity = gravity and Gravity.VERTICAL_GRAVITY_MASK
                dx = when (hGravity) {
                    Gravity.LEFT, Gravity.START -> 0f
                    Gravity.RIGHT, Gravity.END -> (width - view.width).toFloat()
                    else -> (width - view.width) / 2f
                }
                dy = when (vGravity) {
                    Gravity.TOP -> 0f
                    Gravity.BOTTOM -> (height - view.height).toFloat()
                    else -> (height - view.height) / 2f
                }
            }
            val saveCount = canvas.save()
            canvas.translate(dx, dy)
            view.draw(canvas)
            canvas.restoreToCount(saveCount)
        }

        val outDir = resolveScreenshotOutputDir().apply { mkdirs() }
        val file = File(outDir, fileName)
        FileOutputStream(file).use { out ->
            check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)) { "PNG 写入失败: $fileName" }
        }
        bitmap.recycle()
        assertTrue("截图文件为空: ${file.absolutePath}", file.isFile && file.length() > 1024L)
    }

    private fun resolveScreenshotOutputDir(): File {
        val cwd = File(System.getProperty("user.dir") ?: ".")
        val moduleDir = if (File(cwd, "app/build.gradle.kts").isFile) File(cwd, "app") else cwd
        return File(moduleDir, "build/outputs/ui-screenshots")
    }

    @Composable
    private fun PhoneShell(
        themeMode: ThemeMode,
        currentTab: TopDestination,
        content: @Composable () -> Unit,
    ) {
        ShioriBoxTheme(themeMode = themeMode) {
            val semantic = ShioriTheme.semanticColors
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(MaterialTheme.colorScheme.background)
                    .background(
                        Brush.verticalGradient(
                            0f to semantic.shelfWarmGlow.copy(alpha = 0.34f),
                            0.26f to Color.Transparent,
                        ),
                    ),
            ) {
                Scaffold(
                    containerColor = Color.Transparent,
                    bottomBar = {
                        NavigationBar {
                            TopDestination.entries.forEach { dest ->
                                NavigationBarItem(
                                    selected = dest == currentTab,
                                    onClick = {},
                                    icon = { Icon(dest.icon, contentDescription = dest.label) },
                                    label = { Text(dest.label) },
                                )
                            }
                        }
                    },
                ) { padding ->
                    Box(modifier = Modifier.fillMaxSize().padding(padding)) {
                        content()
                    }
                }
            }
        }
    }

    @Composable
    private fun TabletShell(
        themeMode: ThemeMode,
        currentTab: TopDestination,
        content: @Composable () -> Unit,
    ) {
        ShioriBoxTheme(themeMode = themeMode) {
            val semantic = ShioriTheme.semanticColors
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(MaterialTheme.colorScheme.background)
                    .background(
                        Brush.verticalGradient(
                            0f to semantic.shelfWarmGlow.copy(alpha = 0.34f),
                            0.26f to Color.Transparent,
                        ),
                    ),
            ) {
                Row(modifier = Modifier.fillMaxSize()) {
                    NavigationRail(
                        containerColor = MaterialTheme.colorScheme.surfaceContainerLowest.copy(alpha = 0.78f),
                    ) {
                        Spacer(Modifier.height(16.dp))
                        TopDestination.entries.forEach { dest ->
                            NavigationRailItem(
                                selected = dest == currentTab,
                                onClick = {},
                                icon = { Icon(dest.icon, contentDescription = dest.label) },
                                label = { Text(dest.label) },
                            )
                        }
                    }
                    VerticalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f))
                    Box(modifier = Modifier.weight(1f).fillMaxHeight()) {
                        content()
                    }
                }
            }
        }
    }

    @Composable
    private fun SampleDetailPanel(
        group: GameWorkGroup,
        fastState: FastGameStorageState?,
        modifier: Modifier = Modifier,
    ) {
        GameDetailPanel(
            group = group,
            runtimeStatus = sampleRuntimeStatus(),
            fastStorageState = fastState,
            webProbe = WebGameProbeResult(
                kind = WebGameKind.NONE,
                canRunInNativeWebView = false,
            ),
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
            onDeleteGroup = { _, _ -> },
            onGoToRuntime = {},
            modifier = modifier,
        )
    }

    @Composable
    private fun SampleSettingsScreen(
        themeMode: ThemeMode,
        workGroups: List<GameWorkGroup> = emptyList(),
        linkedSelectedWorkTitle: String? = null,
        telemetryConfig: TelemetryConfig = TelemetryConfig(),
        telemetryQueueStatus: TelemetryQueueStatus = TelemetryQueueStatus(),
        initialDiagnosticsExpanded: Boolean = false,
        listState: LazyListState = LazyListState(),
    ) {
        SettingsScreen(
            settings = UserSettings(
                themeMode = themeMode,
                gestureConfig = TouchGestureConfig(
                    directTouchEnabled = true,
                    twoFingerTapRightClick = true,
                    twoFingerVerticalScroll = true,
                    longPressCtrlSkip = false,
                    longPressThresholdMs = 600L,
                    tapDebounceMs = 140L,
                    enableSliderDrag = true,
                    precisionTrackpadMode = false,
                    autoFitActiveWindow = true,
                ),
                showCapsuleOnLaunch = true,
                verboseDiagnostics = telemetryConfig.isActive,
                autoCheckUpdates = true,
            ),
            logFileCount = 6,
            logTotalBytes = 1_480_000L,
            diagnosticWorkGroups = workGroups,
            selectedDiagnosticGameId = null,
            linkedSelectedWorkTitle = linkedSelectedWorkTitle,
            onSelectDiagnosticGameId = {},
            onThemeModeChange = {},
            onGestureConfigChange = {},
            onShowCapsuleChange = {},
            onVerboseDiagnosticsChange = {},
            onExportDiagnosticBundle = {},
            onClearDiagnosticLogs = {},
            onResetWarmContainer = {},
            telemetryConfig = telemetryConfig,
            telemetryQueueStatus = telemetryQueueStatus,
            initialDiagnosticsExpanded = initialDiagnosticsExpanded,
            listState = listState,
        )
    }

    @Composable
    private fun SimulatedVisualNovelStage() {
        Box(modifier = Modifier.fillMaxSize()) {
            // 黄昏书屋背景氛围
            Canvas(modifier = Modifier.fillMaxSize()) {
                drawRect(
                    brush = Brush.verticalGradient(
                        colors = listOf(
                            Color(0xFF1D243B),
                            Color(0xFF332D48),
                            Color(0xFF4B374A),
                        ),
                    ),
                )
                val lampCenter = Offset(size.width * 0.26f, size.height * 0.34f)
                drawCircle(
                    brush = Brush.radialGradient(
                        colors = listOf(Color(0x55E5A96D), Color(0x18E5A96D), Color.Transparent),
                        center = lampCenter,
                        radius = size.height * 0.56f,
                    ),
                    radius = size.height * 0.56f,
                    center = lampCenter,
                )
            }
            // 底部经典视觉小说对话框（用于核验贴边控制条绝不遮挡字幕与选项）
            Surface(
                color = Color(0xCC12141C),
                shape = RoundedCornerShape(16.dp),
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .padding(horizontal = 36.dp, vertical = 14.dp),
            ) {
                Column(
                    modifier = Modifier.padding(horizontal = 18.dp, vertical = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Text(
                        text = "白川 栞",
                        style = MaterialTheme.typography.titleSmall,
                        color = Color(0xFFE5A96D),
                    )
                    Text(
                        text = "「今晚的雪落得很安静呢。把这一页折上书签，明天再继续读下去吧。」",
                        style = MaterialTheme.typography.bodyLarge,
                        color = Color(0xFFF3EFE8),
                    )
                }
            }
        }
    }

    private fun sampleWorkGroups(): List<GameWorkGroup> {
        val now = 1_760_000_000_000L
        val g1Primary = GameEntryEntity(
            id = "work-1-cn",
            title = "初雪之栞",
            gameDirPath = "/storage/emulated/0/Games/HatsuyukiNoShiori",
            executableName = "game_chs.exe",
            engineId = "kirikiri",
            engineDisplayName = "KiriKiri Z",
            peArchitecture = PeArchitecture.X86_32.name,
            selectedLocale = GameLocale.ZH_CN.name,
            recommendedLocale = GameLocale.ZH_CN.name,
            playTimeSeconds = 14_700L,
            lastPlayedEpochMs = now,
            addedAtEpochMs = now - 86_400_000L,
            variantLabel = "汉化版",
            isPrimaryLaunch = true,
        )
        val g1Orig = g1Primary.copy(
            id = "work-1-jp",
            executableName = "game.exe",
            selectedLocale = GameLocale.JA_JP.name,
            variantLabel = "原版",
            isPrimaryLaunch = false,
            playTimeSeconds = 1_200L,
        )
        val g2 = GameEntryEntity(
            id = "work-2",
            title = "夏末回响",
            gameDirPath = "/storage/emulated/0/Games/NatsuNoHibiki",
            executableName = "index.html",
            engineId = "tyrano",
            engineDisplayName = "TyranoScript",
            peArchitecture = PeArchitecture.UNKNOWN.name,
            launchTrack = LaunchTrack.NATIVE_WEBVIEW.name,
            playTimeSeconds = 5_400L,
            lastPlayedEpochMs = now - 3_600_000L,
            addedAtEpochMs = now - 172_800_000L,
            isPrimaryLaunch = true,
        )
        val g3 = GameEntryEntity(
            id = "work-3",
            title = "星尘书签",
            gameDirPath = "/storage/emulated/0/Games/HoshikuzuBookmark",
            executableName = "BGI.exe",
            engineId = "bgi",
            engineDisplayName = "Ethornell",
            peArchitecture = PeArchitecture.X86_32.name,
            selectedLocale = GameLocale.JA_JP.name,
            recommendedLocale = GameLocale.JA_JP.name,
            playTimeSeconds = 3_180L,
            lastPlayedEpochMs = now - 7_200_000L,
            addedAtEpochMs = now - 259_200_000L,
            isPrimaryLaunch = true,
        )
        val g4 = GameEntryEntity(
            id = "work-4",
            title = "白昼梦境",
            gameDirPath = "/storage/emulated/0/Games/Hakuchuumu",
            executableName = "SiglusEngine.exe",
            engineId = "siglus",
            engineDisplayName = "SiglusEngine",
            peArchitecture = PeArchitecture.X86_32.name,
            selectedLocale = GameLocale.JA_JP.name,
            recommendedLocale = GameLocale.JA_JP.name,
            playTimeSeconds = 0L,
            lastPlayedEpochMs = 0L,
            addedAtEpochMs = now - 40_000L,
            lastExitCode = 1,
            lastDiagnosisTitle = "片头动画解码异常",
            isPrimaryLaunch = true,
        )
        return GameWorkGroup.groupEntries(listOf(g1Primary, g1Orig, g2, g3, g4))
    }

    private fun sampleFastStates(groups: List<GameWorkGroup>): Map<String, FastGameStorageState> {
        val g1Norm = FastGameStorageManager.normalizeExternalPath(groups[0].gameDirPath)
        val g3Norm = FastGameStorageManager.normalizeExternalPath(groups[2].gameDirPath)
        return mapOf(
            g1Norm to FastGameStorageState(
                dirKey = "1111222233334444",
                externalDirPath = g1Norm,
                fastDirPath = "/data/user/0/fast_games/1111222233334444",
                phase = FastGameCopyPhase.READY,
                totalBytes = 2_380_000_000L,
                fileCount = 48,
            ),
            g3Norm to FastGameStorageState(
                dirKey = "5555666677778888",
                externalDirPath = g3Norm,
                fastDirPath = "/data/user/0/fast_games/5555666677778888",
                phase = FastGameCopyPhase.COPYING,
                totalBytes = 1_650_000_000L,
                fileCount = 32,
                progress = FastGameCopyProgress(
                    copiedBytes = 1_089_000_000L,
                    totalBytes = 1_650_000_000L,
                    copiedFiles = 21,
                    totalFiles = 32,
                    currentFileName = "data02.arc",
                ),
            ),
        )
    }

    private fun sampleRuntimeStatus(
        outdatedIds: Set<String> = emptySet(),
    ): RuntimeInstallStatus = RuntimeInstallStatus(
        isReadyToLaunch = (RuntimeCatalog.REQUIRED_BASE_IDS - outdatedIds).containsAll(RuntimeCatalog.REQUIRED_BASE_IDS),
        installedIds = (RuntimeCatalog.REQUIRED_BASE_IDS + RuntimeCatalog.ARM64EC_STACK_IDS + setOf("turnip")) - outdatedIds,
        missingRequiredIds = RuntimeCatalog.REQUIRED_BASE_IDS.filter { it in outdatedIds },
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
        turnipInstalled = "turnip" !in outdatedIds,
        turnipLibraryName = "vulkan.ad07xx.so",
        openSourceFontsReady = true,
        lavRegisteredArchs = setOf("arm64ec"),
        outdatedIds = outdatedIds,
    )

    private fun samplePairedTelemetryConfig(): TelemetryConfig = TelemetryConfig(
        enabled = true,
        endpointUrl = "https://diag.shioribox.example/inbox",
        bearerToken = "shiori_live_token_987654",
        pairingGeneration = 3L,
        pairedAtEpochMs = 1_760_000_000_000L,
    )

    private fun sampleTelemetryQueueStatus(): TelemetryQueueStatus = TelemetryQueueStatus(
        pendingCount = 2,
        pendingBytes = 3_420_000L,
        isUploading = false,
        lastUploadStatus = "上次上传成功（2 份）",
        lastUploadEpochMs = 1_760_000_000_000L,
        authenticationErrorCode = null,
    )

    private fun sampleUpdateManifest(): ReleaseManifest = ReleaseManifest(
        schemaVersion = 1,
        versionCode = 26,
        versionName = "0.4.1",
        tagName = "v0.4.1",
        apkFileName = "ShioriBox-v0.4.1.apk",
        apkUrl = "https://github.com/example/ShioriBox/releases/download/v0.4.1/ShioriBox-v0.4.1.apk",
        apkSizeBytes = 24_000_000L,
        apkSha256 = "0".repeat(64),
        signingCertSha256 = "1".repeat(64),
        releaseNotesZh = "优化书架古纸装帧封面与轻运行舱存档同步",
    )

    private fun sampleCrashFindings(): List<DiagnosticFinding> = listOf(
        DiagnosticFinding(
            ruleId = "video-safe-mode",
            severity = DiagnosisSeverity.HIGH,
            titleZh = "片头动画播放阶段异常中断",
            explanationZh = "部分早期作品的片头视频格式易触发解码异常，开启片头视频安全模式可跳过动画直接进入标题画面。",
            actionLabelZh = "开启视频安全模式并重试",
            actionType = RepairActionType.ENABLE_VIDEO_SAFE_MODE,
            matchedEvidence = "quartz.dll decode timeout",
        ),
        DiagnosticFinding(
            ruleId = "switch-locale-jp",
            severity = DiagnosisSeverity.MEDIUM,
            titleZh = "区域编码可能不匹配",
            explanationZh = "作品启动阶段访问了日文路径资源，切换至日文区域后通常可正常读取剧情脚本。",
            actionLabelZh = "切换至日文区域并重试",
            actionType = RepairActionType.SWITCH_LOCALE_JP,
            matchedEvidence = "file not found in shift-jis path",
        ),
    )
}
