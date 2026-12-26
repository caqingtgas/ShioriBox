package io.github.caqingtgas.shioribox.ui.game

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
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
import androidx.compose.material.icons.automirrored.rounded.MenuOpen
import androidx.compose.material.icons.automirrored.rounded.Send
import androidx.compose.material.icons.rounded.AspectRatio
import androidx.compose.material.icons.rounded.BugReport
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.FastForward
import androidx.compose.material.icons.rounded.FitScreen
import androidx.compose.material.icons.rounded.FolderZip
import androidx.compose.material.icons.rounded.History
import androidx.compose.material.icons.rounded.Keyboard
import androidx.compose.material.icons.rounded.MoreHoriz
import androidx.compose.material.icons.rounded.Mouse
import androidx.compose.material.icons.rounded.PhotoCamera
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.SwapHoriz
import androidx.compose.material.icons.rounded.TouchApp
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
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import io.github.caqingtgas.shioribox.diag.ReportPhenomenonTag

private val OverlayGlassBg = Color(0xDC151822)
private val OverlayGlassSoft = Color(0xBD151822)
private val OverlayGold = Color(0xFFE5A96D)
private val OverlayGoldContainer = Color(0x5CE5A96D)
private val OverlayGoldText = Color(0xFFFFE2C4)
private val OverlayTextPrimary = Color(0xFFF3EFE8)
private val OverlayTextMuted = Color(0xFFC5BFB5)
private val OverlayBorder = Color(0x45E5A96D)
private val OverlayDanger = Color(0xFFF3938A)

/**
 * 贴边半透明「栞」悬浮控制条（Windows 兼容层与内置轻运行舱双轨共享）。
 * 锚定在右上角安全区，绝不遮挡底部视觉小说对话框。
 */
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
    Box(
        modifier = modifier
            .fillMaxSize()
            .safeDrawingPadding(),
    ) {
        Column(
            horizontalAlignment = Alignment.End,
            verticalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier
                .align(Alignment.TopEnd)
                .padding(top = 10.dp, end = 10.dp),
        ) {
            if (!expanded) {
                // 收起态：贴边「栞」书签微徽章（快进锁定时附温润金点提示）
                Surface(
                    onClick = { onExpandedChange(true) },
                    color = OverlayGlassSoft,
                    shape = RoundedCornerShape(topStart = 18.dp, bottomStart = 18.dp, topEnd = 10.dp, bottomEnd = 10.dp),
                    border = BorderStroke(1.dp, if (ctrlLocked) OverlayGold else OverlayBorder),
                    shadowElevation = 6.dp,
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                        modifier = Modifier
                            .heightIn(min = 44.dp)
                            .padding(horizontal = 12.dp, vertical = 8.dp),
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
                    }
                }
            } else {
                // 展开态：半透明暗色高对比控制条（快进 / 回看 / 软键盘 / 更多 / 收起）
                Surface(
                    color = OverlayGlassBg,
                    shape = RoundedCornerShape(22.dp),
                    border = BorderStroke(1.dp, OverlayBorder),
                    shadowElevation = 8.dp,
                ) {
                    Row(
                        modifier = Modifier
                            .horizontalScroll(rememberScrollState())
                            .padding(horizontal = 8.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        // 书签收起头
                        Surface(
                            onClick = {
                                onMoreMenuExpandedChange(false)
                                onExpandedChange(false)
                            },
                            color = Color.Transparent,
                            shape = RoundedCornerShape(14.dp),
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier
                                    .heightIn(min = 44.dp)
                                    .padding(horizontal = 8.dp, vertical = 6.dp),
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
                                    contentDescription = "收起控制条",
                                    tint = OverlayTextMuted,
                                    modifier = Modifier.size(16.dp),
                                )
                            }
                        }

                        OverlayPillButton(
                            icon = Icons.Rounded.FastForward,
                            label = if (ctrlLocked) "快进中" else "快进",
                            highlighted = ctrlLocked,
                            showLockBadge = ctrlLocked,
                            onClick = onToggleCtrlLock,
                        )
                        OverlayPillButton(
                            icon = Icons.Rounded.History,
                            label = "回看",
                            highlighted = false,
                            onClick = onBacklog,
                        )
                        OverlayPillButton(
                            icon = Icons.Rounded.Keyboard,
                            label = "软键盘",
                            highlighted = false,
                            onClick = onToggleSoftKeyboard,
                        )
                        OverlayPillButton(
                            icon = Icons.Rounded.MoreHoriz,
                            label = "更多",
                            highlighted = moreMenuExpanded,
                            onClick = { onMoreMenuExpandedChange(!moreMenuExpanded) },
                        )
                    }
                }
            }

            // 「更多」双列紧凑折叠动作面板（高度严格让出底部对话框空间，适配 800×360 手机横屏零遮挡）
            AnimatedVisibility(
                visible = expanded && moreMenuExpanded,
                enter = fadeIn(),
                exit = fadeOut(),
            ) {
                val screenHeightDp = LocalConfiguration.current.screenHeightDp
                val maxPanelHeight = (screenHeightDp - 168).coerceIn(156, 232).dp
                val menuItems = buildList {
                    if (!isWebTrack) {
                        add(OverlayMenuSpec(Icons.AutoMirrored.Rounded.MenuOpen, "游戏菜单") { onRightClick() })
                        add(OverlayMenuSpec(Icons.Rounded.PlayArrow, "推进对话") { onSendSpace() })
                        add(
                            OverlayMenuSpec(
                                icon = if (autoFitWindow) Icons.Rounded.FitScreen else Icons.Rounded.AspectRatio,
                                label = if (autoFitWindow) "等比满屏" else "原始窗口",
                                highlighted = autoFitWindow,
                            ) { onToggleAutoFit() },
                        )
                        add(
                            OverlayMenuSpec(
                                icon = if (precisionMode) Icons.Rounded.Mouse else Icons.Rounded.TouchApp,
                                label = if (precisionMode) "触控板" else "直接触控",
                                highlighted = precisionMode,
                            ) { onTogglePrecision() },
                        )
                        add(OverlayMenuSpec(Icons.Rounded.Translate, "中文中转") { onOpenChineseRelay() })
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

                val columns = if (menuItems.size >= 7) 3 else 2
                val panelMinW = if (columns == 3) 372.dp else 284.dp
                val panelMaxW = if (columns == 3) 428.dp else 336.dp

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

@Composable
private fun OverlayPillButton(
    icon: ImageVector,
    label: String,
    highlighted: Boolean,
    showLockBadge: Boolean = false,
    onClick: () -> Unit,
) {
    Surface(
        onClick = onClick,
        color = if (highlighted) OverlayGoldContainer else Color.Transparent,
        shape = RoundedCornerShape(16.dp),
        border = if (showLockBadge) BorderStroke(1.dp, OverlayGold) else null,
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp),
            modifier = Modifier
                .heightIn(min = 44.dp)
                .padding(horizontal = 10.dp, vertical = 6.dp),
        ) {
            Icon(
                imageVector = icon,
                contentDescription = label,
                tint = if (highlighted) OverlayGoldText else OverlayTextPrimary,
                modifier = Modifier.size(18.dp),
            )
            Text(
                text = label,
                style = MaterialTheme.typography.labelLarge,
                color = if (highlighted) OverlayGoldText else OverlayTextPrimary,
                maxLines = 1,
                softWrap = false,
            )
            if (showLockBadge) {
                Surface(
                    color = OverlayGold,
                    shape = RoundedCornerShape(6.dp),
                ) {
                    Text(
                        text = "锁定",
                        style = MaterialTheme.typography.labelSmall,
                        color = Color(0xFF241507),
                        maxLines = 1,
                        softWrap = false,
                        modifier = Modifier.padding(horizontal = 4.dp, vertical = 1.dp),
                    )
                }
            }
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
        color = if (highlighted) OverlayGoldContainer else Color(0xFF1F2330),
        shape = RoundedCornerShape(11.dp),
        modifier = modifier.heightIn(min = 38.dp),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 9.dp, vertical = 7.dp),
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = effectiveTint,
                modifier = Modifier.size(16.dp),
            )
            Text(
                text = label,
                style = MaterialTheme.typography.labelMedium,
                color = effectiveTint,
                maxLines = 1,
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
                    contentColor = Color(0xFF241507),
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
                        contentColor = Color(0xFF241507),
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
                        contentColor = Color(0xFF241507),
                    ),
                ) {
                    Text("立即上报", maxLines = 1, softWrap = false)
                }
            }
        }
    }
}
