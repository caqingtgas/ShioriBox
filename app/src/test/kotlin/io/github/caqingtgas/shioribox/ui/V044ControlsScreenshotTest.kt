package io.github.caqingtgas.shioribox.ui

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas as AndroidCanvas
import androidx.activity.ComponentActivity
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.unit.dp
import io.github.caqingtgas.shioribox.core.model.FastForwardMode
import io.github.caqingtgas.shioribox.core.model.ViewportBounds
import io.github.caqingtgas.shioribox.core.model.VirtualMouseAction
import io.github.caqingtgas.shioribox.core.model.VirtualPcKey
import io.github.caqingtgas.shioribox.data.UserSettings
import io.github.caqingtgas.shioribox.runtime.TouchGestureConfig
import io.github.caqingtgas.shioribox.ui.game.GameControlOverlay
import io.github.caqingtgas.shioribox.ui.game.PcFunctionKeypad
import io.github.caqingtgas.shioribox.ui.game.SideBarLayoutCalculator
import io.github.caqingtgas.shioribox.ui.game.SideQuickBars
import io.github.caqingtgas.shioribox.ui.settings.SettingsScreen
import io.github.caqingtgas.shioribox.ui.theme.ShioriBoxTheme
import io.github.caqingtgas.shioribox.ui.theme.ShioriTheme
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
import org.robolectric.shadows.ShadowLooper
import java.io.File
import java.io.FileOutputStream

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = Application::class)
class V044ControlsScreenshotTest {

    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    // -------------------------------------------------------------------------
    // Pure unit tests for SideBarLayoutCalculator
    // -------------------------------------------------------------------------

    @Test
    fun sideBarLayout_phone800x360_4to3_placesStrictlyInsideBlackBars() {
        val density = 3f
        // 800x360dp @ xxhdpi -> 2400x1080px, centered 4:3 -> 1440x1080px (480px = 160dp bars each side)
        val bounds = ViewportBounds(
            surfaceWidthPx = 2400,
            surfaceHeightPx = 1080,
            viewOffsetXPx = 480,
            viewOffsetYPx = 0,
            viewWidthPx = 1440,
            viewHeightPx = 1080,
        )
        val placement = SideBarLayoutCalculator.calculate(
            containerWidthDp = 800f,
            viewportBounds = bounds,
            density = density,
            safeLeftDp = 0f,
            safeRightDp = 0f,
        )
        assertTrue("4:3 手机横屏应进入黑边模式", placement.inBlackBars)
        assertEquals(SideBarLayoutCalculator.DEFAULT_RAIL_WIDTH_DP, placement.railWidthDp, 0.01f)
        assertTrue(
            "左栏左缘应避开系统侧滑手势区: left=${placement.leftRailOffsetXDp}",
            placement.leftRailOffsetXDp >= SideBarLayoutCalculator.DEFAULT_EDGE_GESTURE_CLEARANCE_DP,
        )
        assertTrue(
            "左栏右缘不得侵入 4:3 游戏画布: leftRight=${placement.leftRailOffsetXDp + placement.railWidthDp}",
            placement.leftRailOffsetXDp + placement.railWidthDp <= 160f - SideBarLayoutCalculator.DEFAULT_CANVAS_GAP_DP,
        )
        assertTrue(
            "右栏左缘不得侵入 4:3 游戏画布: rightLeft=${placement.rightRailOffsetXDp}",
            placement.rightRailOffsetXDp >= 640f + SideBarLayoutCalculator.DEFAULT_CANVAS_GAP_DP,
        )
        assertTrue(
            "右栏右缘应避开系统侧滑手势区: rightEnd=${placement.rightRailOffsetXDp + placement.railWidthDp}",
            placement.rightRailOffsetXDp + placement.railWidthDp <= 800f - SideBarLayoutCalculator.DEFAULT_EDGE_GESTURE_CLEARANCE_DP,
        )
    }

    @Test
    fun sideBarLayout_tablet1280x800_4to3_placesStrictlyInsideBlackBars() {
        val density = 2f
        // 1280x800dp @ xhdpi -> 2560x1600px, centered 4:3 -> 2134x1600px (~106.5dp bars each side)
        val bounds = ViewportBounds(
            surfaceWidthPx = 2560,
            surfaceHeightPx = 1600,
            viewOffsetXPx = 213,
            viewOffsetYPx = 0,
            viewWidthPx = 2134,
            viewHeightPx = 1600,
        )
        val placement = SideBarLayoutCalculator.calculate(
            containerWidthDp = 1280f,
            viewportBounds = bounds,
            density = density,
            safeLeftDp = 0f,
            safeRightDp = 0f,
        )
        assertTrue("4:3 平板横屏应进入黑边模式", placement.inBlackBars)
        assertTrue(
            "平板左栏右缘应严格在黑边内: ${placement.leftRailOffsetXDp + placement.railWidthDp}",
            placement.leftRailOffsetXDp + placement.railWidthDp <= 106.5f - SideBarLayoutCalculator.DEFAULT_CANVAS_GAP_DP,
        )
        assertTrue(
            "平板右栏左缘应严格在黑边内: ${placement.rightRailOffsetXDp}",
            placement.rightRailOffsetXDp >= (1280f - 106.5f) + SideBarLayoutCalculator.DEFAULT_CANVAS_GAP_DP,
        )
    }

    @Test
    fun sideBarLayout_16to9_fullscreen_usesEdgeDockMode() {
        val bounds = ViewportBounds(
            surfaceWidthPx = 2400,
            surfaceHeightPx = 1080,
            viewOffsetXPx = 0,
            viewOffsetYPx = 0,
            viewWidthPx = 2400,
            viewHeightPx = 1080,
        )
        val placement = SideBarLayoutCalculator.calculate(
            containerWidthDp = 800f,
            viewportBounds = bounds,
            density = 3f,
            safeLeftDp = 12f,
            safeRightDp = 12f,
        )
        assertFalse("16:9 满屏应使用贴边模式", placement.inBlackBars)
        assertEquals(SideBarLayoutCalculator.DEFAULT_EDGE_RAIL_WIDTH_DP, placement.railWidthDp, 0.01f)
        assertEquals(12f + SideBarLayoutCalculator.EDGE_DOCK_INSET_DP, placement.leftRailOffsetXDp, 0.01f)
        assertEquals(
            800f - 12f - SideBarLayoutCalculator.EDGE_DOCK_INSET_DP - SideBarLayoutCalculator.DEFAULT_EDGE_RAIL_WIDTH_DP,
            placement.rightRailOffsetXDp,
            0.01f,
        )
    }

    @Test
    fun sideBarLayout_largeSafeDrawingInset_fallsBackToEdgeDock() {
        val bounds = ViewportBounds(
            surfaceWidthPx = 2560,
            surfaceHeightPx = 1600,
            viewOffsetXPx = 213,
            viewOffsetYPx = 0,
            viewWidthPx = 2134,
            viewHeightPx = 1600,
        )
        // 左侧超大挖孔/刘海吞掉大半黑边（仅剩 36.5dp < 58dp 门槛），必须优雅退回贴边模式
        val placement = SideBarLayoutCalculator.calculate(
            containerWidthDp = 1280f,
            viewportBounds = bounds,
            density = 2f,
            safeLeftDp = 70f,
            safeRightDp = 0f,
        )
        assertFalse("大安全区挤占黑边时应回落至贴边模式", placement.inBlackBars)
        assertEquals(70f + SideBarLayoutCalculator.EDGE_DOCK_INSET_DP, placement.leftRailOffsetXDp, 0.01f)
    }

    @Test
    fun sideBarLayout_invalidViewport_fallsBackToEdgeDock() {
        val placement = SideBarLayoutCalculator.calculate(
            containerWidthDp = 800f,
            viewportBounds = ViewportBounds(),
            density = 3f,
        )
        assertFalse("无效 ViewportBounds 应安全退回贴边模式", placement.inBlackBars)
    }

    @Test
    @Config(qualifiers = "w800dp-h360dp-xxhdpi")
    fun webTrack_hidesHoverButtonInOverlayAndSideBars() {
        composeRule.setContent {
            ShioriBoxTheme(themeMode = ThemeMode.DARK) {
                Box(modifier = Modifier.fillMaxSize()) {
                    SideQuickBars(
                        visible = true,
                        viewportBounds = ViewportBounds(),
                        isWebTrack = true,
                        ctrlLocked = false,
                        onEsc = {},
                        onRightClick = {},
                        onBacklog = {},
                        onToggleCtrlLock = {},
                        onOpenFastForwardPicker = {},
                        onToggleKeypad = {},
                    )
                    GameControlOverlay(
                        expanded = true,
                        onExpandedChange = {},
                        moreMenuExpanded = false,
                        onMoreMenuExpandedChange = {},
                        ctrlLocked = false,
                        isWebTrack = true,
                        onToggleCtrlLock = {},
                        onBacklog = {},
                        onToggleSoftKeyboard = {},
                        onRequestExit = {},
                    )
                }
            }
        }
        composeRule.waitForIdle()
        assertTrue(
            "WebView 轨不得渲染「悬停」死按钮",
            composeRule.onAllNodesWithText("悬停").fetchSemanticsNodes().isEmpty(),
        )
    }

    // -------------------------------------------------------------------------
    // 9 High-resolution real PNG screenshots -> /tmp/shiori-v044-screenshots/
    // -------------------------------------------------------------------------

    @Test
    @Config(qualifiers = "w800dp-h360dp-xxhdpi")
    fun capture01_phone800x360_4to3_letterbox_sidebars() {
        composeRule.setContent {
            ShioriBoxTheme(themeMode = ThemeMode.DARK) {
                BoxWithConstraints(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(Color(0xFF06070B)),
                ) {
                    val density = LocalDensity.current.density
                    val surfaceW = (maxWidth.value * density).toInt()
                    val surfaceH = (maxHeight.value * density).toInt()
                    val canvasW = (surfaceH * 4f / 3f).toInt()
                    val offsetX = (surfaceW - canvasW) / 2
                    val bounds = ViewportBounds(
                        surfaceWidthPx = surfaceW,
                        surfaceHeightPx = surfaceH,
                        viewOffsetXPx = offsetX,
                        viewOffsetYPx = 0,
                        viewWidthPx = canvasW,
                        viewHeightPx = surfaceH,
                    )

                    SimulatedVisualNovelStage(
                        aspect4to3 = true,
                        modifier = Modifier.fillMaxSize(),
                    )
                    SideQuickBars(
                        visible = true,
                        viewportBounds = bounds,
                        isWebTrack = false,
                        ctrlLocked = false,
                        fastForwardMode = FastForwardMode.CTRL,
                        precisionMode = false,
                        keypadVisible = false,
                        onEsc = {},
                        onRightClick = {},
                        onBacklog = {},
                        onToggleCtrlLock = {},
                        onOpenFastForwardPicker = {},
                        onTogglePrecision = {},
                        onToggleKeypad = {},
                    )
                    GameControlOverlay(
                        expanded = false,
                        onExpandedChange = {},
                        moreMenuExpanded = false,
                        onMoreMenuExpandedChange = {},
                        ctrlLocked = false,
                        isWebTrack = false,
                        onToggleCtrlLock = {},
                        onBacklog = {},
                        onToggleSoftKeyboard = {},
                        onRequestExit = {},
                    )
                }
            }
        }
        composeRule.waitForIdle()
        val leftRail = composeRule.onNodeWithContentDescription("左侧快捷栏").fetchSemanticsNode().boundsInRoot
        val rightRail = composeRule.onNodeWithContentDescription("右侧快捷栏").fetchSemanticsNode().boundsInRoot
        val canvasRect = composeRule.onNodeWithContentDescription("4:3 作品画布").fetchSemanticsNode().boundsInRoot
        assertTrue("左黑边快捷栏严禁压到 4:3 画布: leftRail=$leftRail, canvas=$canvasRect", leftRail.right < canvasRect.left)
        assertTrue("右黑边快捷栏严禁压到 4:3 画布: rightRail=$rightRail, canvas=$canvasRect", rightRail.left > canvasRect.right)
        saveV044Screenshot("01_phone800x360_4to3_letterbox_sidebars.png")
    }

    @Test
    @Config(qualifiers = "w800dp-h360dp-xxhdpi")
    fun capture02_phone800x360_16to9_edge_sidebars() {
        composeRule.setContent {
            ShioriBoxTheme(themeMode = ThemeMode.DARK) {
                BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
                    val density = LocalDensity.current.density
                    val surfaceW = (maxWidth.value * density).toInt()
                    val surfaceH = (maxHeight.value * density).toInt()
                    val bounds = ViewportBounds(
                        surfaceWidthPx = surfaceW,
                        surfaceHeightPx = surfaceH,
                        viewOffsetXPx = 0,
                        viewOffsetYPx = 0,
                        viewWidthPx = surfaceW,
                        viewHeightPx = surfaceH,
                    )

                    SimulatedVisualNovelStage(aspect4to3 = false, modifier = Modifier.fillMaxSize())
                    SideQuickBars(
                        visible = true,
                        viewportBounds = bounds,
                        isWebTrack = false,
                        ctrlLocked = true,
                        fastForwardMode = FastForwardMode.SHIFT,
                        precisionMode = true,
                        keypadVisible = false,
                        onEsc = {},
                        onRightClick = {},
                        onBacklog = {},
                        onToggleCtrlLock = {},
                        onOpenFastForwardPicker = {},
                        onTogglePrecision = {},
                        onToggleKeypad = {},
                    )
                    GameControlOverlay(
                        expanded = false,
                        onExpandedChange = {},
                        moreMenuExpanded = false,
                        onMoreMenuExpandedChange = {},
                        ctrlLocked = true,
                        isWebTrack = false,
                        precisionMode = true,
                        fastForwardMode = FastForwardMode.SHIFT,
                        onToggleCtrlLock = {},
                        onBacklog = {},
                        onToggleSoftKeyboard = {},
                        onRequestExit = {},
                    )
                }
            }
        }
        composeRule.waitForIdle()
        val leftRail = composeRule.onNodeWithContentDescription("左侧快捷栏").fetchSemanticsNode().boundsInRoot
        val rightRail = composeRule.onNodeWithContentDescription("右侧快捷栏").fetchSemanticsNode().boundsInRoot
        val speaker = composeRule.onNodeWithText("白川 栞").fetchSemanticsNode().boundsInRoot
        assertTrue("16:9 贴边左栏不应遮挡底部对话框: leftRail=$leftRail, speaker=$speaker", leftRail.bottom < speaker.top)
        assertTrue("16:9 贴边右栏不应遮挡底部对话框: rightRail=$rightRail, speaker=$speaker", rightRail.bottom < speaker.top)
        saveV044Screenshot("02_phone800x360_16to9_edge_sidebars.png")
    }

    @Test
    @Config(qualifiers = "w800dp-h360dp-xxhdpi")
    fun capture03_phone800x360_capsule_expanded_ff_picker() {
        composeRule.setContent {
            ShioriBoxTheme(themeMode = ThemeMode.DARK) {
                Box(modifier = Modifier.fillMaxSize()) {
                    SimulatedVisualNovelStage(aspect4to3 = false, modifier = Modifier.fillMaxSize())
                    GameControlOverlay(
                        expanded = true,
                        onExpandedChange = {},
                        moreMenuExpanded = false,
                        onMoreMenuExpandedChange = {},
                        ctrlLocked = true,
                        isWebTrack = false,
                        precisionMode = false,
                        fastForwardMode = FastForwardMode.ENTER,
                        fastForwardPickerExpanded = true,
                        onFastForwardPickerExpandedChange = {},
                        onSelectFastForwardMode = {},
                        onToggleCtrlLock = {},
                        onBacklog = {},
                        onToggleSoftKeyboard = {},
                        onRequestExit = {},
                    )
                }
            }
        }
        composeRule.waitForIdle()
        val rootWidth = composeRule.activity.window.decorView.width.toFloat()
        listOf("快进", "Esc", "右键", "悬停", "功能键", "回看", "更多").forEach { label ->
            val rect = composeRule.onNodeWithText(label).fetchSemanticsNode().boundsInRoot
            assertTrue("顶栏「$label」应完整落在屏幕内: $rect (rootW=$rootWidth)", rect.left >= 0f && rect.right <= rootWidth)
        }
        FastForwardMode.entries.forEach { mode ->
            val rect = composeRule.onNodeWithText(mode.displayNameZh).fetchSemanticsNode().boundsInRoot
            assertTrue("快进选项「${mode.displayNameZh}」尺寸异常: $rect", rect.width > 30f && rect.height > 14f)
        }
        saveV044Screenshot("03_phone800x360_capsule_expanded_ff_picker.png")
    }

    @Test
    @Config(qualifiers = "w800dp-h360dp-xxhdpi")
    fun capture04_phone800x360_pc_keypad_open() {
        composeRule.setContent {
            ShioriBoxTheme(themeMode = ThemeMode.DARK) {
                Box(modifier = Modifier.fillMaxSize()) {
                    SimulatedVisualNovelStage(
                        aspect4to3 = false,
                        showInGameMenuMock = true,
                        modifier = Modifier.fillMaxSize(),
                    )
                    GameControlOverlay(
                        expanded = true,
                        onExpandedChange = {},
                        moreMenuExpanded = false,
                        onMoreMenuExpandedChange = {},
                        ctrlLocked = false,
                        isWebTrack = false,
                        keypadVisible = true,
                        onToggleKeypad = {},
                        onToggleCtrlLock = {},
                        onBacklog = {},
                        onToggleSoftKeyboard = {},
                        onRequestExit = {},
                    )
                    PcFunctionKeypad(
                        visible = true,
                        lockedModifiers = setOf(VirtualPcKey.CTRL),
                        onKeyTap = {},
                        onToggleModifier = {},
                        onMouseAction = {},
                        onDismiss = {},
                    )
                }
            }
        }
        composeRule.waitForIdle()
        val density = composeRule.activity.resources.displayMetrics.density
        val keypadRect = composeRule.onNodeWithContentDescription("PC 功能小键盘").fetchSemanticsNode().boundsInRoot
        val keypadHeightDp = keypadRect.height / density
        val screenHeightDp = composeRule.activity.window.decorView.height / density
        val openTopRatio = (keypadRect.top / density) / screenHeightDp
        assertTrue(
            "800×360 下 PC 小键盘高度应 ≤ 186dp，实际=${"%.1f".format(keypadHeightDp)}dp",
            keypadHeightDp <= 186f,
        )
        assertTrue(
            "800×360 下上半游戏画面应保持 ≥ 48% 敞开，实际=${"%.1f".format(openTopRatio * 100)}%",
            openTopRatio >= 0.48f,
        )
        VirtualPcKey.entries.forEach { key ->
            val nodes = composeRule.onAllNodesWithText(key.label).fetchSemanticsNodes()
            assertTrue("PC 小键盘缺少按键「${key.label}」", nodes.isNotEmpty())
        }
        VirtualMouseAction.entries.forEach { action ->
            val nodes = composeRule.onAllNodesWithText(action.label).fetchSemanticsNodes()
            assertTrue("PC 小键盘缺少鼠标键「${action.label}」", nodes.isNotEmpty())
        }
        saveV044Screenshot("04_phone800x360_pc_keypad_open.png")
    }

    @Test
    @Config(qualifiers = "w800dp-h360dp-xxhdpi")
    fun capture05_phone800x360_more_menu() {
        composeRule.setContent {
            ShioriBoxTheme(themeMode = ThemeMode.DARK) {
                Box(modifier = Modifier.fillMaxSize()) {
                    SimulatedVisualNovelStage(aspect4to3 = false, modifier = Modifier.fillMaxSize())
                    GameControlOverlay(
                        expanded = true,
                        onExpandedChange = {},
                        moreMenuExpanded = true,
                        onMoreMenuExpandedChange = {},
                        ctrlLocked = false,
                        isWebTrack = false,
                        autoFitWindow = true,
                        precisionMode = false,
                        telemetryActive = true,
                        switchTrackLabel = "切轻运行舱",
                        sideBarsVisible = true,
                        onToggleSideBars = {},
                        onToggleCtrlLock = {},
                        onBacklog = {},
                        onToggleSoftKeyboard = {},
                        onRequestExit = {},
                    )
                }
            }
        }
        composeRule.waitForIdle()
        val sideToggle = composeRule.onNodeWithText("左右快捷栏").fetchSemanticsNode().boundsInRoot
        val exitItem = composeRule.onNodeWithText("退出作品").fetchSemanticsNode().boundsInRoot
        val speaker = composeRule.onNodeWithText("白川 栞").fetchSemanticsNode().boundsInRoot
        assertTrue("更多菜单应展示「左右快捷栏」开关: $sideToggle", sideToggle.width > 40f && sideToggle.height > 14f)
        assertTrue("更多面板底行不得遮挡底部对话框: exit=$exitItem, speaker=$speaker", exitItem.bottom < speaker.top)
        saveV044Screenshot("05_phone800x360_more_menu.png")
    }

    @Test
    @Config(qualifiers = "w1280dp-h800dp-xhdpi")
    fun capture06_tablet1280x800_4to3_letterbox_and_bar() {
        composeRule.setContent {
            ShioriBoxTheme(themeMode = ThemeMode.DARK) {
                BoxWithConstraints(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(Color(0xFF06070B)),
                ) {
                    val density = LocalDensity.current.density
                    val surfaceW = (maxWidth.value * density).toInt()
                    val surfaceH = (maxHeight.value * density).toInt()
                    val canvasW = (surfaceH * 4f / 3f).toInt()
                    val offsetX = (surfaceW - canvasW) / 2
                    val bounds = ViewportBounds(
                        surfaceWidthPx = surfaceW,
                        surfaceHeightPx = surfaceH,
                        viewOffsetXPx = offsetX,
                        viewOffsetYPx = 0,
                        viewWidthPx = canvasW,
                        viewHeightPx = surfaceH,
                    )

                    SimulatedVisualNovelStage(aspect4to3 = true, modifier = Modifier.fillMaxSize())
                    SideQuickBars(
                        visible = true,
                        viewportBounds = bounds,
                        isWebTrack = false,
                        ctrlLocked = false,
                        fastForwardMode = FastForwardMode.TAB,
                        precisionMode = false,
                        keypadVisible = false,
                        onEsc = {},
                        onRightClick = {},
                        onBacklog = {},
                        onToggleCtrlLock = {},
                        onOpenFastForwardPicker = {},
                        onTogglePrecision = {},
                        onToggleKeypad = {},
                    )
                    GameControlOverlay(
                        expanded = true,
                        onExpandedChange = {},
                        moreMenuExpanded = false,
                        onMoreMenuExpandedChange = {},
                        ctrlLocked = false,
                        isWebTrack = false,
                        fastForwardMode = FastForwardMode.TAB,
                        sideBarsVisible = true,
                        onToggleCtrlLock = {},
                        onBacklog = {},
                        onToggleSoftKeyboard = {},
                        onRequestExit = {},
                    )
                }
            }
        }
        composeRule.waitForIdle()
        val leftRail = composeRule.onNodeWithContentDescription("左侧快捷栏").fetchSemanticsNode().boundsInRoot
        val rightRail = composeRule.onNodeWithContentDescription("右侧快捷栏").fetchSemanticsNode().boundsInRoot
        val canvasRect = composeRule.onNodeWithContentDescription("4:3 作品画布").fetchSemanticsNode().boundsInRoot
        assertTrue("平板左黑边栏不得侵入 4:3 画布: leftRail=$leftRail, canvas=$canvasRect", leftRail.right < canvasRect.left)
        assertTrue("平板右黑边栏不得侵入 4:3 画布: rightRail=$rightRail, canvas=$canvasRect", rightRail.left > canvasRect.right)
        saveV044Screenshot("06_tablet1280x800_4to3_letterbox_and_bar.png")
    }

    @Test
    @Config(qualifiers = "w1280dp-h800dp-xhdpi")
    fun capture07_tablet1280x800_pc_keypad() {
        composeRule.setContent {
            ShioriBoxTheme(themeMode = ThemeMode.DARK) {
                Box(modifier = Modifier.fillMaxSize()) {
                    SimulatedVisualNovelStage(
                        aspect4to3 = false,
                        showInGameMenuMock = true,
                        modifier = Modifier.fillMaxSize(),
                    )
                    GameControlOverlay(
                        expanded = true,
                        onExpandedChange = {},
                        moreMenuExpanded = false,
                        onMoreMenuExpandedChange = {},
                        ctrlLocked = false,
                        isWebTrack = false,
                        keypadVisible = true,
                        onToggleKeypad = {},
                        onToggleCtrlLock = {},
                        onBacklog = {},
                        onToggleSoftKeyboard = {},
                        onRequestExit = {},
                    )
                    PcFunctionKeypad(
                        visible = true,
                        lockedModifiers = setOf(VirtualPcKey.CTRL, VirtualPcKey.SHIFT),
                        onKeyTap = {},
                        onToggleModifier = {},
                        onMouseAction = {},
                        onDismiss = {},
                    )
                }
            }
        }
        composeRule.waitForIdle()
        val keypadRect = composeRule.onNodeWithContentDescription("PC 功能小键盘").fetchSemanticsNode().boundsInRoot
        assertTrue("平板横屏小键盘高度应克制: $keypadRect", keypadRect.height > 200f && keypadRect.top > 900f)
        saveV044Screenshot("07_tablet1280x800_pc_keypad.png")
    }

    @Test
    @Config(qualifiers = "w360dp-h800dp-xxhdpi")
    fun capture08_phone360dp_settings_dark() {
        captureSettingsWithSideQuickBarsSwitch(
            themeMode = ThemeMode.DARK,
            fileName = "08_phone360dp_settings_dark.png",
        )
    }

    @Test
    @Config(qualifiers = "w360dp-h800dp-xxhdpi")
    fun capture09_phone360dp_settings_light() {
        captureSettingsWithSideQuickBarsSwitch(
            themeMode = ThemeMode.LIGHT,
            fileName = "09_phone360dp_settings_light.png",
        )
    }

    private fun captureSettingsWithSideQuickBarsSwitch(
        themeMode: ThemeMode,
        fileName: String,
    ) {
        composeRule.setContent {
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
                                        selected = dest == TopDestination.SETTINGS,
                                        onClick = {},
                                        icon = { Icon(dest.icon, contentDescription = dest.label) },
                                        label = { Text(dest.label) },
                                    )
                                }
                            }
                        },
                    ) { padding ->
                        Box(modifier = Modifier.fillMaxSize().padding(padding)) {
                            SettingsScreen(
                                settings = UserSettings(
                                    themeMode = themeMode,
                                    gestureConfig = TouchGestureConfig(),
                                    showCapsuleOnLaunch = true,
                                    showSideQuickBars = true,
                                    verboseDiagnostics = false,
                                    autoCheckUpdates = true,
                                ),
                                logFileCount = 3,
                                logTotalBytes = 640_000L,
                                onThemeModeChange = {},
                                onGestureConfigChange = {},
                                onShowCapsuleChange = {},
                                onShowSideQuickBarsChange = {},
                                onVerboseDiagnosticsChange = {},
                                onExportDiagnosticBundle = {},
                                onClearDiagnosticLogs = {},
                                onResetWarmContainer = {},
                                listState = LazyListState(
                                    firstVisibleItemIndex = 2,
                                    firstVisibleItemScrollOffset = 880,
                                ),
                            )
                        }
                    }
                }
            }
        }
        composeRule.waitForIdle()
        val switchNode = composeRule.onNodeWithText("游玩左右快捷栏").fetchSemanticsNode().boundsInRoot
        val decorH = composeRule.activity.window.decorView.height.toFloat()
        assertTrue(
            "「游玩左右快捷栏」开关应完整呈现在可视区域内: bounds=$switchNode, decorH=$decorH",
            switchNode.top > 0f && switchNode.bottom < decorH,
        )
        saveV044Screenshot(fileName)
    }

    // -------------------------------------------------------------------------
    // Simulated VN stages & screenshot persistence
    // -------------------------------------------------------------------------

    @Composable
    private fun SimulatedVisualNovelStage(
        aspect4to3: Boolean,
        showInGameMenuMock: Boolean = false,
        modifier: Modifier = Modifier,
    ) {
        BoxWithConstraints(
            contentAlignment = Alignment.Center,
            modifier = modifier.background(Color(0xFF06070B)),
        ) {
            val canvasModifier = if (aspect4to3) {
                val targetW = (maxHeight.value * 4f / 3f).dp.coerceAtMost(maxWidth)
                Modifier
                    .width(targetW)
                    .fillMaxHeight()
                    .semantics { contentDescription = "4:3 作品画布" }
            } else {
                Modifier.fillMaxSize()
            }

            Box(modifier = canvasModifier) {
                Canvas(modifier = Modifier.fillMaxSize()) {
                    drawRect(
                        brush = Brush.verticalGradient(
                            colors = listOf(
                                Color(0xFF1A2238),
                                Color(0xFF2F2A46),
                                Color(0xFF4C3649),
                            ),
                        ),
                    )
                    val lampCenter = Offset(size.width * 0.28f, size.height * 0.34f)
                    drawCircle(
                        brush = Brush.radialGradient(
                            colors = listOf(Color(0x60E5A96D), Color(0x1AE5A96D), Color.Transparent),
                            center = lampCenter,
                            radius = size.height * 0.56f,
                        ),
                        radius = size.height * 0.56f,
                        center = lampCenter,
                    )
                }

                if (showInGameMenuMock) {
                    // 模拟按 Esc / F1 后作品弹出的上半区系统菜单，验证 PC 小键盘绝不遮挡视野
                    Surface(
                        color = Color(0xD91A1D2A),
                        shape = RoundedCornerShape(14.dp),
                        border = BorderStroke(1.dp, Color(0x66E5A96D)),
                        modifier = Modifier
                            .align(Alignment.TopCenter)
                            .padding(top = 64.dp),
                    ) {
                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                            modifier = Modifier.padding(horizontal = 24.dp, vertical = 12.dp),
                        ) {
                            Text(
                                text = "作品系统菜单",
                                style = MaterialTheme.typography.titleSmall,
                                color = Color(0xFFE5A96D),
                            )
                            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                listOf("保存进度", "读取进度", "环境设定", "返回标题").forEach { item ->
                                    Surface(
                                        color = Color(0xFF262B3C),
                                        shape = RoundedCornerShape(8.dp),
                                    ) {
                                        Text(
                                            text = item,
                                            style = MaterialTheme.typography.labelMedium,
                                            color = Color(0xFFF3EFE8),
                                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                                        )
                                    }
                                }
                            }
                        }
                    }
                }

                // 底部经典视觉小说对话框
                Surface(
                    color = Color(0xCC12141C),
                    shape = RoundedCornerShape(14.dp),
                    border = BorderStroke(0.8.dp, Color(0x36E5A96D)),
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .fillMaxWidth()
                        .padding(
                            horizontal = if (aspect4to3) 22.dp else 44.dp,
                            vertical = 12.dp,
                        ),
                ) {
                    Column(
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
                        verticalArrangement = Arrangement.spacedBy(3.dp),
                    ) {
                        Text(
                            text = "白川 栞",
                            style = MaterialTheme.typography.titleSmall,
                            color = Color(0xFFE5A96D),
                        )
                        Text(
                            text = "「今晚的雪落得很安静呢。把这一页折上书签，明天再继续读下去吧。」",
                            style = MaterialTheme.typography.bodyMedium,
                            color = Color(0xFFF3EFE8),
                        )
                    }
                }
            }
        }
    }

    private fun saveV044Screenshot(fileName: String) {
        composeRule.waitForIdle()
        ShadowLooper.shadowMainLooper().idle()
        val decorView = composeRule.activity.window.decorView
        val width = decorView.width
        val height = decorView.height
        assertTrue("视图尺寸异常: ${width}x${height}", width > 0 && height > 0)
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = AndroidCanvas(bitmap)
        decorView.draw(canvas)

        val outDir = File("/tmp/shiori-v044-screenshots").apply { mkdirs() }
        val file = File(outDir, fileName)
        FileOutputStream(file).use { out ->
            check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)) { "PNG 写入失败: $fileName" }
        }
        bitmap.recycle()
        assertTrue("截图文件为空: ${file.absolutePath}", file.isFile && file.length() > 1024L)
    }
}
