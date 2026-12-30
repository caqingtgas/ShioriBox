package io.github.caqingtgas.shioribox.ui.game

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.FastForward
import androidx.compose.material.icons.rounded.History
import androidx.compose.material.icons.rounded.Keyboard
import androidx.compose.material.icons.rounded.Menu
import androidx.compose.material.icons.rounded.Mouse
import androidx.compose.material.icons.rounded.NearMe
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalMinimumInteractiveComponentSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.caqingtgas.shioribox.core.model.FastForwardMode
import io.github.caqingtgas.shioribox.core.model.ViewportBounds

/**
 * Pure geometric placement computed by [SideBarLayoutCalculator] for left/right thumb quick rails.
 */
data class SideBarPlacement(
    val inBlackBars: Boolean,
    val railWidthDp: Float,
    val leftRailOffsetXDp: Float,
    val rightRailOffsetXDp: Float,
    val availableLeftBlackBarDp: Float,
    val availableRightBlackBarDp: Float,
)

/**
 * Computes zero-overlap black-bar placement for 4:3 letterboxed visual novels and low-interference
 * edge docking for 16:9 full-bleed canvases, respecting safe cutouts and system edge gestures.
 */
object SideBarLayoutCalculator {
    const val DEFAULT_RAIL_WIDTH_DP = 46f
    const val DEFAULT_EDGE_RAIL_WIDTH_DP = 44f
    const val DEFAULT_EDGE_GESTURE_CLEARANCE_DP = 16f
    const val DEFAULT_CANVAS_GAP_DP = 6f
    const val MIN_BLACK_BAR_EXTRA_DP = 6f
    const val EDGE_DOCK_INSET_DP = 6f

    fun calculate(
        containerWidthDp: Float,
        viewportBounds: ViewportBounds,
        density: Float,
        safeLeftDp: Float = 0f,
        safeRightDp: Float = 0f,
        railWidthDp: Float = DEFAULT_RAIL_WIDTH_DP,
        edgeRailWidthDp: Float = DEFAULT_EDGE_RAIL_WIDTH_DP,
        edgeGestureClearanceDp: Float = DEFAULT_EDGE_GESTURE_CLEARANCE_DP,
        canvasGapDp: Float = DEFAULT_CANVAS_GAP_DP,
    ): SideBarPlacement {
        val safeW = containerWidthDp.coerceAtLeast(0f)
        val clampedSafeLeft = safeLeftDp.coerceAtLeast(0f)
        val clampedSafeRight = safeRightDp.coerceAtLeast(0f)
        val effDensity = density.takeIf { it > 0f } ?: 1f

        if (viewportBounds.isValid && safeW > 0f) {
            val leftBarTotalDp = viewportBounds.leftBarPx / effDensity
            val rightBarTotalDp = viewportBounds.rightBarPx / effDensity
            val viewportLeftDp = leftBarTotalDp
            val viewportRightDp = (safeW - rightBarTotalDp).coerceAtLeast(viewportLeftDp)

            val availLeftDp = (leftBarTotalDp - clampedSafeLeft).coerceAtLeast(0f)
            val availRightDp = (rightBarTotalDp - clampedSafeRight).coerceAtLeast(0f)
            val minRequiredDp = railWidthDp + canvasGapDp + MIN_BLACK_BAR_EXTRA_DP

            val leftBandStart = maxOf(clampedSafeLeft, edgeGestureClearanceDp)
            val leftBandEnd = viewportLeftDp - canvasGapDp
            val rightBandStart = viewportRightDp + canvasGapDp
            val rightBandEnd = safeW - maxOf(clampedSafeRight, edgeGestureClearanceDp)

            val leftBandWidth = leftBandEnd - leftBandStart
            val rightBandWidth = rightBandEnd - rightBandStart

            if (
                availLeftDp >= minRequiredDp &&
                availRightDp >= minRequiredDp &&
                leftBandWidth >= railWidthDp &&
                rightBandWidth >= railWidthDp
            ) {
                val leftX = leftBandStart + (leftBandWidth - railWidthDp) * 0.5f
                val rightX = rightBandStart + (rightBandWidth - railWidthDp) * 0.5f
                return SideBarPlacement(
                    inBlackBars = true,
                    railWidthDp = railWidthDp,
                    leftRailOffsetXDp = leftX,
                    rightRailOffsetXDp = rightX,
                    availableLeftBlackBarDp = availLeftDp,
                    availableRightBlackBarDp = availRightDp,
                )
            }
        }

        val edgeW = edgeRailWidthDp.coerceAtMost(safeW)
        val leftX = (clampedSafeLeft + EDGE_DOCK_INSET_DP)
            .coerceIn(0f, (safeW - edgeW).coerceAtLeast(0f))
        val rightX = (safeW - clampedSafeRight - EDGE_DOCK_INSET_DP - edgeW)
            .coerceIn(0f, (safeW - edgeW).coerceAtLeast(0f))
        return SideBarPlacement(
            inBlackBars = false,
            railWidthDp = edgeW,
            leftRailOffsetXDp = leftX,
            rightRailOffsetXDp = rightX,
            availableLeftBlackBarDp = 0f,
            availableRightBlackBarDp = 0f,
        )
    }
}

/**
 * 可选左右拇指快捷栏：
 * - 4:3 作品在左右黑边内零遮挡居中排布；
 * - 16:9 满屏作品采用极窄低干扰半透明贴边胶囊；
 * - PC 功能小键盘展开时自动柔和隐去。
 */
@Composable
fun SideQuickBars(
    visible: Boolean,
    viewportBounds: ViewportBounds,
    isWebTrack: Boolean,
    ctrlLocked: Boolean,
    fastForwardMode: FastForwardMode = FastForwardMode.CTRL,
    precisionMode: Boolean = false,
    keypadVisible: Boolean = false,
    onEsc: () -> Unit,
    onRightClick: () -> Unit,
    onBacklog: () -> Unit,
    onToggleCtrlLock: () -> Unit,
    onOpenFastForwardPicker: () -> Unit,
    onTogglePrecision: () -> Unit = {},
    onToggleKeypad: () -> Unit,
    modifier: Modifier = Modifier,
) {
    AnimatedVisibility(
        visible = visible && !keypadVisible,
        enter = fadeIn(),
        exit = fadeOut(),
        modifier = modifier.fillMaxSize(),
    ) {
        val density = LocalDensity.current.density
        val layoutDirection = LocalLayoutDirection.current
        val safePadding = WindowInsets.safeDrawing.asPaddingValues()
        val safeLeftDp = safePadding.calculateLeftPadding(layoutDirection).value
        val safeRightDp = safePadding.calculateRightPadding(layoutDirection).value

        BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
            val placement = SideBarLayoutCalculator.calculate(
                containerWidthDp = maxWidth.value,
                viewportBounds = viewportBounds,
                density = density,
                safeLeftDp = safeLeftDp,
                safeRightDp = safeRightDp,
            )
            // 紧凑手机横屏下略微上移 8dp，既避开右上「栞」条，也与底部对话框留出清晰余白
            val verticalNudge = if (maxHeight < 460.dp) (-8).dp else 0.dp
            val railBg = if (placement.inBlackBars) OverlayGlassSoft else OverlayGlassSheer
            val railBorder = if (placement.inBlackBars) OverlayBorder else Color(0x36E5A96D)
            val railElevation = if (placement.inBlackBars) 5.dp else 2.dp
            val railWidth = placement.railWidthDp.dp

            CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides Dp.Unspecified) {
                // 左侧拇指快捷栏：Esc / 右键 / 回看
                SideThumbRailContainer(
                    width = railWidth,
                    background = railBg,
                    borderColor = railBorder,
                    elevation = railElevation,
                    description = "左侧快捷栏",
                    modifier = Modifier
                        .align(Alignment.CenterStart)
                        .offset(x = placement.leftRailOffsetXDp.dp, y = verticalNudge),
                ) {
                    SideThumbButton(
                        icon = Icons.Rounded.Menu,
                        label = "Esc",
                        highlighted = false,
                        onClick = onEsc,
                    )
                    SideRailDivider()
                    SideThumbButton(
                        icon = Icons.Rounded.Mouse,
                        label = "右键",
                        highlighted = false,
                        onClick = onRightClick,
                    )
                    SideRailDivider()
                    SideThumbButton(
                        icon = Icons.Rounded.History,
                        label = "回看",
                        highlighted = false,
                        onClick = onBacklog,
                    )
                }

                // 右侧拇指快捷栏：快进 / 悬停（仅 Windows 轨） / 功能键
                SideThumbRailContainer(
                    width = railWidth,
                    background = railBg,
                    borderColor = railBorder,
                    elevation = railElevation,
                    description = "右侧快捷栏",
                    modifier = Modifier
                        .align(Alignment.CenterStart)
                        .offset(x = placement.rightRailOffsetXDp.dp, y = verticalNudge),
                ) {
                    SideThumbFastForwardButton(
                        mode = fastForwardMode,
                        locked = ctrlLocked,
                        onClick = onToggleCtrlLock,
                        onLongClick = onOpenFastForwardPicker,
                    )
                    if (!isWebTrack) {
                        SideRailDivider()
                        SideThumbButton(
                            icon = Icons.Rounded.NearMe,
                            label = "悬停",
                            highlighted = precisionMode,
                            onClick = onTogglePrecision,
                        )
                    }
                    SideRailDivider()
                    SideThumbButton(
                        icon = Icons.Rounded.Keyboard,
                        label = "功能键",
                        highlighted = keypadVisible,
                        onClick = onToggleKeypad,
                    )
                }
            }
        }
    }
}

@Composable
private fun SideThumbRailContainer(
    width: Dp,
    background: Color,
    borderColor: Color,
    elevation: Dp,
    description: String,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    Surface(
        color = background,
        shape = RoundedCornerShape(18.dp),
        border = BorderStroke(1.dp, borderColor),
        shadowElevation = elevation,
        modifier = modifier
            .width(width)
            .semantics { contentDescription = description },
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(2.dp),
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 2.dp, vertical = 4.dp),
        ) {
            content()
        }
    }
}

@Composable
private fun SideRailDivider() {
    Box(
        modifier = Modifier
            .fillMaxWidth(0.56f)
            .height(0.8.dp)
            .background(OverlayBorderSubtle),
    )
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun SideThumbButton(
    icon: ImageVector,
    label: String,
    highlighted: Boolean,
    onClick: () -> Unit,
) {
    val shape = RoundedCornerShape(13.dp)
    Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 42.dp)
            .clip(shape)
            .background(if (highlighted) OverlayGoldContainer else Color.Transparent)
            .combinedClickable(
                role = Role.Button,
                onClick = onClick,
            )
            .padding(vertical = 5.dp, horizontal = 2.dp),
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Icon(
                imageVector = icon,
                contentDescription = label,
                tint = if (highlighted) OverlayGoldText else OverlayTextPrimary,
                modifier = Modifier.size(16.dp),
            )
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall.copy(
                    fontSize = 10.sp,
                    lineHeight = 12.sp,
                    fontWeight = if (highlighted) FontWeight.SemiBold else FontWeight.Medium,
                ),
                color = if (highlighted) OverlayGoldText else OverlayTextPrimary,
                maxLines = 1,
                softWrap = false,
            )
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun SideThumbFastForwardButton(
    mode: FastForwardMode,
    locked: Boolean,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
) {
    val shape = RoundedCornerShape(13.dp)
    Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 50.dp)
            .clip(shape)
            .background(if (locked) OverlayGoldContainerStrong else Color.Transparent)
            .combinedClickable(
                role = Role.Button,
                onClick = onClick,
                onLongClick = onLongClick,
            )
            .padding(vertical = 4.dp, horizontal = 2.dp),
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(1.5.dp),
        ) {
            Icon(
                imageVector = Icons.Rounded.FastForward,
                contentDescription = "快进",
                tint = if (locked) OverlayGoldText else OverlayTextPrimary,
                modifier = Modifier.size(15.dp),
            )
            Text(
                text = "快进",
                style = MaterialTheme.typography.labelSmall.copy(
                    fontSize = 10.sp,
                    lineHeight = 11.sp,
                    fontWeight = if (locked) FontWeight.SemiBold else FontWeight.Medium,
                ),
                color = if (locked) OverlayGoldText else OverlayTextPrimary,
                maxLines = 1,
                softWrap = false,
            )
            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier
                    .clip(RoundedCornerShape(4.dp))
                    .background(if (locked) OverlayGold else Color(0xFF282D3C))
                    .padding(horizontal = 3.5.dp, vertical = 0.5.dp),
            ) {
                Text(
                    text = mode.shortLabelZh,
                    style = MaterialTheme.typography.labelSmall.copy(
                        fontSize = 8.5.sp,
                        lineHeight = 10.sp,
                        fontWeight = FontWeight.SemiBold,
                    ),
                    color = if (locked) OverlayGoldOnSolid else OverlayGoldText,
                    maxLines = 1,
                    softWrap = false,
                )
            }
        }
    }
}
