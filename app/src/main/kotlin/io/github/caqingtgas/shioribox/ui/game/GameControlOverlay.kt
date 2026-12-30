package io.github.caqingtgas.shioribox.ui.game

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ExitToApp
import androidx.compose.material.icons.automirrored.rounded.Send
import androidx.compose.material.icons.automirrored.rounded.ViewSidebar
import androidx.compose.material.icons.rounded.AspectRatio
import androidx.compose.material.icons.rounded.BugReport
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.FastForward
import androidx.compose.material.icons.rounded.FitScreen
import androidx.compose.material.icons.rounded.FolderZip
import androidx.compose.material.icons.rounded.History
import androidx.compose.material.icons.rounded.Keyboard
import androidx.compose.material.icons.rounded.KeyboardAlt
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.KeyboardArrowUp
import androidx.compose.material.icons.rounded.Menu
import androidx.compose.material.icons.rounded.MoreHoriz
import androidx.compose.material.icons.rounded.Mouse
import androidx.compose.material.icons.rounded.NearMe
import androidx.compose.material.icons.rounded.PhotoCamera
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.SwapHoriz
import androidx.compose.material.icons.rounded.Translate
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalMinimumInteractiveComponentSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.caqingtgas.shioribox.core.model.FastForwardMode
import io.github.caqingtgas.shioribox.diag.ReportPhenomenonTag

internal val OverlayGlassBg = Color(0xDC151822)
internal val OverlayKeypadBg = Color(0xEB141721)
internal val OverlayGlassSoft = Color(0xBD151822)
internal val OverlayGlassSheer = Color(0x99151822)
internal val OverlaySurfaceElevated = Color(0xFF1F2330)
internal val OverlaySurfaceKeycap = Color(0xF0222736)
internal val OverlaySurfaceKeycapFn = Color(0xF01B1F2C)
internal val OverlayModifierLockedBg = Color(0xF25A3D21)
internal val OverlayGold = Color(0xFFE5A96D)
internal val OverlayGoldContainer = Color(0x5CE5A96D)
internal val OverlayGoldContainerStrong = Color(0x7AE5A96D)
internal val OverlayGoldText = Color(0xFFFFE2C4)
internal val OverlayGoldOnSolid = Color(0xFF241507)
internal val OverlayTextPrimary = Color(0xFFF3EFE8)
internal val OverlayTextMuted = Color(0xFFC5BFB5)
internal val OverlayBorder = Color(0x45E5A96D)
internal val OverlayBorderSubtle = Color(0x30D8CEBF)
internal val OverlayDanger = Color(0xFFF3938A)

/**
 * 贴边半透明「栞」悬浮控制条（Windows 兼容层与内置轻运行舱双轨共享）。
 * 锚定在右上角安全区，直达高频键并避免遮挡底部视觉小说对话框。
 */
@OptIn(ExperimentalLayoutApi::class, ExperimentalFoundationApi::class)
@Composable
fun GameControlOverlay(
    expanded: Boolean,
    onExpandedChange: (Boolean) -> Unit,
    moreMenuExpanded: Boolean,
    onMoreMenuExpandedChange: (Boolean) -> Unit,
    ctrlLocked: Boolean,
    isWebTrack: Boolean,
    autoFitWindow: Boolean = true,
    precisionMode: Boolean = false,
    telemetryActive: Boolean = false,
    showReportSheet: Boolean = false,
    switchTrackLabel: String? = null,
    fastForwardMode: FastForwardMode = FastForwardMode.CTRL,
    fastForwardPickerExpanded: Boolean = false,
    onFastForwardPickerExpandedChange: (Boolean) -> Unit = {},
    onSelectFastForwardMode: (FastForwardMode) -> Unit = {},
    sideBarsVisible: Boolean = true,
    onToggleSideBars: () -> Unit = {},
    keypadVisible: Boolean = false,
    onToggleKeypad: () -> Unit = {},
    onEsc: () -> Unit = {},
    onToggleCtrlLock: () -> Unit,
    onBacklog: () -> Unit,
    onToggleSoftKeyboard: () -> Unit,
    onRightClick: () -> Unit = {},
    onSendSpace: () -> Unit = {},
    onToggleAutoFit: () -> Unit = {},
    onTogglePrecision: () -> Unit = {},
    onOpenChineseRelay: () -> Unit = {},
    onSwitchTrack: () -> Unit = {},
    onCaptureCover: () -> Unit = {},
    onExportSaves: () -> Unit = {},
    onToggleReportSheet: () -> Unit = {},
    onRequestExit: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val showHoverAction = !isWebTrack
    val hasActivePopover = expanded && (fastForwardPickerExpanded || moreMenuExpanded)

    Box(
        modifier = modifier
            .fillMaxSize()
            .safeDrawingPadding(),
    ) {
        if (hasActivePopover) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                    ) {
                        if (fastForwardPickerExpanded) onFastForwardPickerExpandedChange(false)
                        if (moreMenuExpanded) onMoreMenuExpandedChange(false)
                    },
            )
        }

        Column(
            horizontalAlignment = Alignment.End,
            verticalArrangement = Arrangement.spacedBy(7.dp),
            modifier = Modifier
                .align(Alignment.TopEnd)
                .padding(top = 8.dp, end = 8.dp, start = 8.dp),
        ) {
            if (!expanded) {
                val badgeHighlighted = ctrlLocked || (showHoverAction && precisionMode)
                Surface(
                    onClick = { onExpandedChange(true) },
                    color = OverlayGlassSoft,
                    shape = RoundedCornerShape(
                        topStart = 18.dp,
                        bottomStart = 18.dp,
                        topEnd = 10.dp,
                        bottomEnd = 10.dp,
                    ),
                    border = BorderStroke(1.dp, if (badgeHighlighted) OverlayGold else OverlayBorder),
                    shadowElevation = 6.dp,
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                        modifier = Modifier
                            .heightIn(min = 42.dp)
                            .padding(horizontal = 11.dp, vertical = 7.dp),
                    ) {
                        Text(
                            text = "栞",
                            style = MaterialTheme.typography.titleMedium.copy(
                                fontFamily = FontFamily.Serif,
                                fontWeight = FontWeight.SemiBold,
                            ),
                            color = OverlayGold,
                        )
                        if (ctrlLocked) {
                            Box(
                                modifier = Modifier
                                    .size(7.dp)
                                    .clip(CircleShape)
                                    .background(OverlayGold),
                            )
                        }
                        if (showHoverAction && precisionMode) {
                            Icon(
                                imageVector = Icons.Rounded.NearMe,
                                contentDescription = "悬停",
                                tint = OverlayGoldText,
                                modifier = Modifier.size(13.dp),
                            )
                        }
                    }
                }
            } else {
                Surface(
                    color = OverlayGlassBg,
                    shape = RoundedCornerShape(22.dp),
                    border = BorderStroke(1.dp, OverlayBorder),
                    shadowElevation = 8.dp,
                ) {
                    CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides Dp.Unspecified) {
                        Row(
                            modifier = Modifier
                                .horizontalScroll(rememberScrollState())
                                .padding(horizontal = 6.dp, vertical = 3.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(3.dp),
                        ) {
                            Surface(
                                onClick = {
                                    if (moreMenuExpanded) onMoreMenuExpandedChange(false)
                                    if (fastForwardPickerExpanded) onFastForwardPickerExpandedChange(false)
                                    onExpandedChange(false)
                                },
                                color = Color.Transparent,
                                shape = RoundedCornerShape(14.dp),
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    modifier = Modifier
                                        .heightIn(min = 40.dp)
                                        .padding(horizontal = 7.dp, vertical = 6.dp),
                                ) {
                                    Text(
                                        text = "栞",
                                        style = MaterialTheme.typography.titleMedium.copy(
                                            fontFamily = FontFamily.Serif,
                                            fontWeight = FontWeight.SemiBold,
                                        ),
                                        color = OverlayGold,
                                    )
                                    Icon(
                                        imageVector = Icons.Rounded.ChevronRight,
                                        contentDescription = "收起",
                                        tint = OverlayTextMuted,
                                        modifier = Modifier.size(15.dp),
                                    )
                                }
                            }

                            OverlayFastForwardSplitPill(
                                mode = fastForwardMode,
                                locked = ctrlLocked,
                                pickerExpanded = fastForwardPickerExpanded,
                                onToggleLock = onToggleCtrlLock,
                                onTogglePicker = {
                                    val next = !fastForwardPickerExpanded
                                    if (next) {
                                        if (moreMenuExpanded) onMoreMenuExpandedChange(false)
                                        if (keypadVisible) onToggleKeypad()
                                    }
                                    onFastForwardPickerExpandedChange(next)
                                },
                            )

                            OverlayPillButton(
                                icon = Icons.Rounded.Menu,
                                label = "Esc",
                                highlighted = false,
                                onClick = onEsc,
                            )

                            OverlayPillButton(
                                icon = Icons.Rounded.Mouse,
                                label = "右键",
                                highlighted = false,
                                onClick = onRightClick,
                            )

                            if (showHoverAction) {
                                OverlayPillButton(
                                    icon = Icons.Rounded.NearMe,
                                    label = "悬停",
                                    highlighted = precisionMode,
                                    onClick = onTogglePrecision,
                                )
                            }

                            OverlayPillButton(
                                icon = Icons.Rounded.Keyboard,
                                label = "功能键",
                                highlighted = keypadVisible,
                                onClick = {
                                    if (!keypadVisible) {
                                        if (moreMenuExpanded) onMoreMenuExpandedChange(false)
                                        if (fastForwardPickerExpanded) onFastForwardPickerExpandedChange(false)
                                    }
                                    onToggleKeypad()
                                },
                            )

                            OverlayPillButton(
                                icon = Icons.Rounded.History,
                                label = "回看",
                                highlighted = false,
                                onClick = onBacklog,
                            )

                            OverlayPillButton(
                                icon = Icons.Rounded.MoreHoriz,
                                label = "更多",
                                highlighted = moreMenuExpanded,
                                onClick = {
                                    val next = !moreMenuExpanded
                                    if (next) {
                                        if (fastForwardPickerExpanded) onFastForwardPickerExpandedChange(false)
                                        if (keypadVisible) onToggleKeypad()
                                    }
                                    onMoreMenuExpandedChange(next)
                                },
                            )
                        }
                    }
                }
            }

            // 5 模式快进选择浮卡（右对齐，单排暖金胶囊）
            AnimatedVisibility(
                visible = expanded && fastForwardPickerExpanded,
                enter = fadeIn(),
                exit = fadeOut(),
            ) {
                Surface(
                    color = OverlayGlassBg,
                    shape = RoundedCornerShape(16.dp),
                    border = BorderStroke(1.dp, OverlayBorder),
                    shadowElevation = 10.dp,
                ) {
                    CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides Dp.Unspecified) {
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 7.dp),
                        ) {
                            FastForwardMode.entries.forEach { mode ->
                                val selected = mode == fastForwardMode
                                Surface(
                                    onClick = {
                                        onSelectFastForwardMode(mode)
                                        onFastForwardPickerExpandedChange(false)
                                    },
                                    color = if (selected) OverlayGoldContainer else OverlaySurfaceElevated,
                                    shape = RoundedCornerShape(12.dp),
                                    border = BorderStroke(
                                        width = 1.dp,
                                        color = if (selected) OverlayGold else OverlayBorderSubtle,
                                    ),
                                ) {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                                        modifier = Modifier
                                            .heightIn(min = 36.dp)
                                            .padding(horizontal = 10.dp, vertical = 6.dp),
                                    ) {
                                        if (selected) {
                                            Icon(
                                                imageVector = Icons.Rounded.Check,
                                                contentDescription = null,
                                                tint = OverlayGold,
                                                modifier = Modifier.size(14.dp),
                                            )
                                        }
                                        Text(
                                            text = mode.displayNameZh,
                                            style = MaterialTheme.typography.labelMedium.copy(
                                                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                                            ),
                                            color = if (selected) OverlayGoldText else OverlayTextPrimary,
                                            maxLines = 1,
                                            softWrap = false,
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }

            // 「更多」紧凑折叠动作网格（严格控高防遮挡 800×360 底部对话框）
            AnimatedVisibility(
                visible = expanded && moreMenuExpanded,
                enter = fadeIn(),
                exit = fadeOut(),
            ) {
                val config = LocalConfiguration.current
                val screenHeightDp = config.screenHeightDp
                val screenWidthDp = config.screenWidthDp
                val maxPanelHeight = (screenHeightDp - 168).coerceIn(152, 232).dp
                val menuItems = buildList {
                    add(
                        OverlayMenuSpec(
                            icon = Icons.AutoMirrored.Rounded.ViewSidebar,
                            label = "左右快捷栏",
                            highlighted = sideBarsVisible,
                        ) { onToggleSideBars() },
                    )
                    if (!isWebTrack) {
                        add(OverlayMenuSpec(Icons.Rounded.PlayArrow, "推进对话") { onSendSpace() })
                    }
                    add(OverlayMenuSpec(Icons.Rounded.KeyboardAlt, "软键盘") { onToggleSoftKeyboard() })
                    if (!isWebTrack) {
                        add(OverlayMenuSpec(Icons.Rounded.Translate, "中文中转") { onOpenChineseRelay() })
                        add(
                            OverlayMenuSpec(
                                icon = if (autoFitWindow) Icons.Rounded.FitScreen else Icons.Rounded.AspectRatio,
                                label = if (autoFitWindow) "等比满屏" else "原始窗口",
                                highlighted = autoFitWindow,
                            ) { onToggleAutoFit() },
                        )
                    }
                    if (!switchTrackLabel.isNullOrBlank()) {
                        add(OverlayMenuSpec(Icons.Rounded.SwapHoriz, switchTrackLabel) { onSwitchTrack() })
                    }
                    add(OverlayMenuSpec(Icons.Rounded.PhotoCamera, "截取封面") { onCaptureCover() })
                    add(OverlayMenuSpec(Icons.Rounded.FolderZip, "导出存档") { onExportSaves() })
                    if (telemetryActive) {
                        add(
                            OverlayMenuSpec(
                                icon = Icons.Rounded.BugReport,
                                label = "上报现场",
                                highlighted = showReportSheet,
                            ) { onToggleReportSheet() },
                        )
                    }
                    add(
                        OverlayMenuSpec(
                            icon = Icons.AutoMirrored.Rounded.ExitToApp,
                            label = "退出作品",
                            tint = OverlayDanger,
                        ) { onRequestExit() },
                    )
                }

                val columns = when {
                    menuItems.size >= 9 && screenWidthDp >= 540 -> 4
                    menuItems.size >= 5 && screenWidthDp >= 420 -> 3
                    else -> 2
                }
                val panelMinW = when (columns) {
                    4 -> 468.dp
                    3 -> 360.dp
                    else -> 268.dp
                }
                val panelMaxW = when (columns) {
                    4 -> 516.dp
                    3 -> 414.dp
                    else -> 320.dp
                }

                Surface(
                    color = OverlayGlassBg,
                    shape = RoundedCornerShape(18.dp),
                    border = BorderStroke(1.dp, OverlayBorder),
                    shadowElevation = 10.dp,
                    modifier = Modifier
                        .widthIn(min = panelMinW, max = panelMaxW)
                        .heightIn(max = maxPanelHeight),
                ) {
                    CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides Dp.Unspecified) {
                        Column(
                            modifier = Modifier
                                .verticalScroll(rememberScrollState())
                                .padding(horizontal = 8.dp, vertical = 7.dp),
                            verticalArrangement = Arrangement.spacedBy(5.dp),
                        ) {
                            menuItems.chunked(columns).forEach { rowItems ->
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                                ) {
                                    rowItems.forEach { item ->
                                        OverlayCompactGridItem(
                                            icon = item.icon,
                                            label = item.label,
                                            highlighted = item.highlighted,
                                            tint = item.tint,
                                            onClick = {
                                                onMoreMenuExpandedChange(false)
                                                item.onClick()
                                            },
                                            modifier = Modifier.weight(1f),
                                        )
                                    }
                                    repeat(columns - rowItems.size) {
                                        Spacer(Modifier.weight(1f))
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun OverlayFastForwardSplitPill(
    mode: FastForwardMode,
    locked: Boolean,
    pickerExpanded: Boolean,
    onToggleLock: () -> Unit,
    onTogglePicker: () -> Unit,
) {
    val active = locked || pickerExpanded
    val shape = RoundedCornerShape(16.dp)
    Surface(
        color = if (active) OverlayGoldContainer else Color.Transparent,
        shape = shape,
        border = when {
            locked -> BorderStroke(1.dp, OverlayGold)
            pickerExpanded -> BorderStroke(1.dp, OverlayBorder)
            else -> null
        },
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.heightIn(min = 40.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
                modifier = Modifier
                    .clip(RoundedCornerShape(topStart = 16.dp, bottomStart = 16.dp))
                    .combinedClickable(
                        role = Role.Button,
                        onClick = onToggleLock,
                        onLongClick = onTogglePicker,
                    )
                    .heightIn(min = 40.dp)
                    .padding(start = 8.dp, end = 6.dp, top = 6.dp, bottom = 6.dp),
            ) {
                Icon(
                    imageVector = Icons.Rounded.FastForward,
                    contentDescription = "快进",
                    tint = if (active) OverlayGoldText else OverlayTextPrimary,
                    modifier = Modifier.size(16.dp),
                )
                Text(
                    text = "快进",
                    style = MaterialTheme.typography.labelLarge.copy(fontSize = 13.sp),
                    color = if (active) OverlayGoldText else OverlayTextPrimary,
                    maxLines = 1,
                    softWrap = false,
                )
                Surface(
                    color = if (locked) OverlayGold else Color(0xFF282D3C),
                    shape = RoundedCornerShape(6.dp),
                ) {
                    Text(
                        text = mode.shortLabelZh,
                        style = MaterialTheme.typography.labelSmall.copy(
                            fontSize = 10.sp,
                            lineHeight = 12.sp,
                            fontWeight = FontWeight.SemiBold,
                        ),
                        color = if (locked) OverlayGoldOnSolid else OverlayGoldText,
                        maxLines = 1,
                        softWrap = false,
                        modifier = Modifier.padding(horizontal = 4.5.dp, vertical = 1.5.dp),
                    )
                }
            }
            Box(
                modifier = Modifier
                    .width(1.dp)
                    .height(18.dp)
                    .background(if (active) OverlayGold.copy(alpha = 0.55f) else OverlayBorderSubtle),
            )
            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier
                    .clip(RoundedCornerShape(topEnd = 16.dp, bottomEnd = 16.dp))
                    .clickable(role = Role.Button, onClick = onTogglePicker)
                    .heightIn(min = 40.dp)
                    .padding(start = 4.dp, end = 6.dp),
            ) {
                Icon(
                    imageVector = if (pickerExpanded) {
                        Icons.Rounded.KeyboardArrowUp
                    } else {
                        Icons.Rounded.KeyboardArrowDown
                    },
                    contentDescription = "快进模式",
                    tint = if (active) OverlayGoldText else OverlayTextMuted,
                    modifier = Modifier.size(16.dp),
                )
            }
        }
    }
}

@Composable
private fun OverlayPillButton(
    icon: ImageVector,
    label: String,
    highlighted: Boolean,
    onClick: () -> Unit,
) {
    Surface(
        onClick = onClick,
        color = if (highlighted) OverlayGoldContainer else Color.Transparent,
        shape = RoundedCornerShape(16.dp),
        border = if (highlighted) BorderStroke(1.dp, OverlayGold.copy(alpha = 0.85f)) else null,
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            modifier = Modifier
                .heightIn(min = 40.dp)
                .padding(horizontal = 8.dp, vertical = 6.dp),
        ) {
            Icon(
                imageVector = icon,
                contentDescription = label,
                tint = if (highlighted) OverlayGoldText else OverlayTextPrimary,
                modifier = Modifier.size(16.dp),
            )
            Text(
                text = label,
                style = MaterialTheme.typography.labelLarge.copy(fontSize = 13.sp),
                color = if (highlighted) OverlayGoldText else OverlayTextPrimary,
                maxLines = 1,
                softWrap = false,
            )
        }
    }
}

private data class OverlayMenuSpec(
    val icon: ImageVector,
    val label: String,
    val highlighted: Boolean = false,
    val tint: Color? = null,
    val onClick: () -> Unit,
)

@Composable
private fun OverlayCompactGridItem(
    icon: ImageVector,
    label: String,
    highlighted: Boolean = false,
    tint: Color? = null,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val effectiveTint = tint ?: if (highlighted) OverlayGoldText else OverlayTextPrimary
    Surface(
        onClick = onClick,
        color = if (highlighted) OverlayGoldContainer else OverlaySurfaceElevated,
        shape = RoundedCornerShape(11.dp),
        border = if (highlighted) BorderStroke(1.dp, OverlayGold.copy(alpha = 0.72f)) else null,
        modifier = modifier.heightIn(min = 38.dp),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp),
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 8.dp, vertical = 7.dp),
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = effectiveTint,
                modifier = Modifier.size(15.dp),
            )
            Text(
                text = label,
                style = MaterialTheme.typography.labelMedium,
                color = effectiveTint,
                maxLines = 1,
                softWrap = false,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
fun GameExitConfirmDialog(
    gameTitle: String,
    onConfirmExit: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = Color(0xFF1A1D26),
        titleContentColor = OverlayTextPrimary,
        textContentColor = OverlayTextMuted,
        title = { Text("退出《$gameTitle》？") },
        text = {
            Text(
                text = "退出前请确认已在作品内保存进度；系统将自动留存画面封面并同步高速空间变动存档。",
                style = MaterialTheme.typography.bodyMedium,
            )
        },
        confirmButton = {
            Button(
                onClick = onConfirmExit,
                shape = MaterialTheme.shapes.small,
                colors = ButtonDefaults.buttonColors(
                    containerColor = OverlayGold,
                    contentColor = OverlayGoldOnSolid,
                ),
            ) {
                Text("确认退出", maxLines = 1, softWrap = false)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("继续游玩", color = OverlayTextPrimary, maxLines = 1, softWrap = false)
            }
        },
    )
}

@Composable
fun ChineseTextRelayCard(
    initialText: String,
    onCopyAndSend: (String) -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var text by remember(initialText) { mutableStateOf(initialText) }
    Surface(
        color = OverlayGlassBg,
        shape = RoundedCornerShape(18.dp),
        border = BorderStroke(1.dp, OverlayBorder),
        shadowElevation = 10.dp,
        modifier = modifier
            .widthIn(max = 460.dp)
            .fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = "中文输入中转",
                style = MaterialTheme.typography.titleSmall,
                color = OverlayTextPrimary,
            )
            OutlinedTextField(
                value = text,
                onValueChange = { text = it },
                placeholder = {
                    Text(
                        text = "在此输入中文姓名或存档备注，点击直接发送到作品",
                        style = MaterialTheme.typography.bodySmall,
                        color = OverlayTextMuted,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                },
                singleLine = true,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                textStyle = MaterialTheme.typography.bodyMedium.copy(color = OverlayTextPrimary),
                shape = RoundedCornerShape(12.dp),
                colors = OutlinedTextFieldDefaults.colors(
                    focusedBorderColor = OverlayGold,
                    unfocusedBorderColor = Color(0xFF3F4352),
                    cursorColor = OverlayGold,
                    focusedContainerColor = Color(0xFF1F222C),
                    unfocusedContainerColor = Color(0xFF1F222C),
                ),
                modifier = Modifier.fillMaxWidth(),
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                TextButton(onClick = onDismiss) {
                    Text("关闭", color = OverlayTextMuted, maxLines = 1, softWrap = false)
                }
                Button(
                    onClick = { onCopyAndSend(text) },
                    enabled = text.isNotBlank(),
                    shape = MaterialTheme.shapes.small,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = OverlayGold,
                        contentColor = OverlayGoldOnSolid,
                    ),
                ) {
                    Icon(Icons.AutoMirrored.Rounded.Send, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(5.dp))
                    Text("发送到作品", maxLines = 1, softWrap = false)
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun QuickReportCard(
    onDismiss: () -> Unit,
    onSubmit: (Set<ReportPhenomenonTag>, String) -> Unit,
    modifier: Modifier = Modifier,
) {
    var selectedTags by remember { mutableStateOf(emptySet<ReportPhenomenonTag>()) }
    var note by remember { mutableStateOf("") }

    Surface(
        color = OverlayGlassBg,
        shape = RoundedCornerShape(18.dp),
        border = BorderStroke(1.dp, OverlayBorder),
        shadowElevation = 8.dp,
        modifier = modifier
            .widthIn(max = 460.dp)
            .fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 14.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = "上报当前现场",
                style = MaterialTheme.typography.titleMedium,
                color = OverlayTextPrimary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                ReportPhenomenonTag.entries.forEach { tag ->
                    val selected = tag in selectedTags
                    FilterChip(
                        selected = selected,
                        onClick = {
                            selectedTags = if (selected) selectedTags - tag else selectedTags + tag
                        },
                        label = {
                            Text(
                                text = tag.labelZh,
                                style = MaterialTheme.typography.labelLarge,
                                maxLines = 1,
                                softWrap = false,
                                overflow = TextOverflow.Ellipsis,
                            )
                        },
                        colors = FilterChipDefaults.filterChipColors(
                            containerColor = Color(0xFF242733),
                            labelColor = Color(0xFFD8D3CA),
                            selectedContainerColor = OverlayGoldContainer,
                            selectedLabelColor = OverlayGoldText,
                        ),
                        border = FilterChipDefaults.filterChipBorder(
                            enabled = true,
                            selected = selected,
                            borderColor = Color(0xFF3A3E4E),
                            selectedBorderColor = OverlayGold,
                        ),
                    )
                }
            }
            OutlinedTextField(
                value = note,
                onValueChange = { if (it.length <= 160) note = it },
                placeholder = {
                    Text(
                        text = "可选：简短补充现象",
                        style = MaterialTheme.typography.bodyMedium,
                        color = Color(0xFF8F8A82),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                },
                singleLine = true,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                textStyle = MaterialTheme.typography.bodyMedium.copy(color = OverlayTextPrimary),
                shape = RoundedCornerShape(12.dp),
                colors = OutlinedTextFieldDefaults.colors(
                    focusedBorderColor = OverlayGold,
                    unfocusedBorderColor = Color(0xFF3F4352),
                    cursorColor = OverlayGold,
                    focusedContainerColor = Color(0xFF1F222C),
                    unfocusedContainerColor = Color(0xFF1F222C),
                ),
                modifier = Modifier.fillMaxWidth(),
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp, Alignment.End),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                TextButton(
                    onClick = {
                        selectedTags = emptySet()
                        note = ""
                        onDismiss()
                    },
                ) {
                    Text("取消", color = OverlayTextMuted, maxLines = 1, softWrap = false)
                }
                Button(
                    onClick = {
                        val submittedTags = selectedTags
                        val submittedNote = note
                        selectedTags = emptySet()
                        note = ""
                        onSubmit(submittedTags, submittedNote)
                    },
                    shape = MaterialTheme.shapes.small,
                    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = OverlayGold,
                        contentColor = OverlayGoldOnSolid,
                    ),
                ) {
                    Text("立即上报", maxLines = 1, softWrap = false)
                }
            }
        }
    }
}
