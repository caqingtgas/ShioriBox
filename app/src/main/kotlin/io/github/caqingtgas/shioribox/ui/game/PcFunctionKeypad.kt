package io.github.caqingtgas.shioribox.ui.game

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalMinimumInteractiveComponentSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.caqingtgas.shioribox.core.model.VirtualMouseAction
import io.github.caqingtgas.shioribox.core.model.VirtualPcKey

private val FunctionRowKeys = listOf(
    VirtualPcKey.F1,
    VirtualPcKey.F2,
    VirtualPcKey.F3,
    VirtualPcKey.F4,
    VirtualPcKey.F5,
    VirtualPcKey.F6,
    VirtualPcKey.F7,
    VirtualPcKey.F8,
    VirtualPcKey.F9,
    VirtualPcKey.F10,
    VirtualPcKey.F11,
    VirtualPcKey.F12,
)

private val ModifierRowKeys = listOf(
    VirtualPcKey.CTRL,
    VirtualPcKey.SHIFT,
    VirtualPcKey.ALT,
)

/**
 * 折叠式 PC 功能小键盘：
 * - 锚定底部居中，800×360 手机横屏下严格控高 ≤ 186dp，确保上半 ≥ 48% 游戏画面完全敞开；
 * - 完整覆盖 F1–F12、PC 控制键、可锁定修饰键、方向/翻页键与 5 项鼠标补充键；
 * - 点击外部空白或右上角关闭按钮立即收起，按 Esc 仅发给游戏不关闭键盘。
 */
@Composable
fun PcFunctionKeypad(
    visible: Boolean,
    lockedModifiers: Set<VirtualPcKey> = emptySet(),
    onKeyTap: (VirtualPcKey) -> Unit,
    onToggleModifier: (VirtualPcKey) -> Unit,
    onMouseAction: (VirtualMouseAction) -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    AnimatedVisibility(
        visible = visible,
        enter = fadeIn(),
        exit = fadeOut(),
        modifier = modifier.fillMaxSize(),
    ) {
        BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
            val isCompactHeight = maxHeight < 500.dp
            val fnKeyHeight = if (isCompactHeight) 30.dp else 38.dp
            val bodyKeyHeight = if (isCompactHeight) 34.dp else 44.dp
            val rowGap = if (isCompactHeight) 4.dp else 6.dp
            val keyGap = if (isCompactHeight) 3.5.dp else 5.dp
            val panelHorizontalPad = if (isCompactHeight) 8.dp else 12.dp
            val panelVerticalPad = if (isCompactHeight) 6.dp else 10.dp
            val outerBottomPad = if (isCompactHeight) 6.dp else 14.dp
            val panelMaxW = if (isCompactHeight) 764.dp else 880.dp
            val fnFontSize = if (isCompactHeight) 11.sp else 12.5.sp
            val keyFontSize = if (isCompactHeight) 12.sp else 13.5.sp
            val arrowFontSize = if (isCompactHeight) 16.sp else 19.sp
            val mouseFontSize = if (isCompactHeight) 11.sp else 12.5.sp

            // 顶部/外部透明轻遮罩：轻点立即收起小键盘
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color(0x2407090F))
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        onClick = onDismiss,
                    ),
            )

            Box(
                contentAlignment = Alignment.BottomCenter,
                modifier = Modifier
                    .fillMaxSize()
                    .safeDrawingPadding()
                    .padding(horizontal = 8.dp, vertical = outerBottomPad),
            ) {
                Surface(
                    color = OverlayKeypadBg,
                    shape = RoundedCornerShape(18.dp),
                    border = BorderStroke(1.dp, OverlayBorder),
                    shadowElevation = 12.dp,
                    modifier = Modifier
                        .widthIn(max = panelMaxW)
                        .fillMaxWidth()
                        .semantics { contentDescription = "PC 功能小键盘" }
                        .clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null,
                            onClick = {},
                        ),
                ) {
                    CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides Dp.Unspecified) {
                        Column(
                            verticalArrangement = Arrangement.spacedBy(rowGap),
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = panelHorizontalPad, vertical = panelVerticalPad),
                        ) {
                            // 顶行：F1–F12 + 右上紧凑关闭按钮
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(keyGap),
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                FunctionRowKeys.forEach { key ->
                                    KeypadCapButton(
                                        label = key.label,
                                        height = fnKeyHeight,
                                        fontSize = fnFontSize,
                                        containerColor = OverlaySurfaceKeycapFn,
                                        onClick = { onKeyTap(key) },
                                        modifier = Modifier.weight(1f),
                                    )
                                }
                                Surface(
                                    onClick = onDismiss,
                                    color = OverlaySurfaceElevated,
                                    shape = RoundedCornerShape(9.dp),
                                    border = BorderStroke(1.dp, OverlayBorder),
                                    modifier = Modifier
                                        .width(if (isCompactHeight) 32.dp else 40.dp)
                                        .height(fnKeyHeight),
                                ) {
                                    Box(contentAlignment = Alignment.Center) {
                                        Icon(
                                            imageVector = Icons.Rounded.Close,
                                            contentDescription = "关闭功能小键盘",
                                            tint = OverlayGoldText,
                                            modifier = Modifier.size(if (isCompactHeight) 16.dp else 18.dp),
                                        )
                                    }
                                }
                            }

                            HorizontalDivider(
                                thickness = 0.8.dp,
                                color = OverlayBorder.copy(alpha = 0.5f),
                            )

                            // 主控区与方向/鼠标区左右并排（对称 3 行高度）
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(if (isCompactHeight) 8.dp else 12.dp),
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                // 左区：PC 控制键 + 修饰键
                                Column(
                                    verticalArrangement = Arrangement.spacedBy(rowGap),
                                    modifier = Modifier.weight(1f),
                                ) {
                                    Row(
                                        horizontalArrangement = Arrangement.spacedBy(keyGap),
                                        modifier = Modifier.fillMaxWidth(),
                                    ) {
                                        KeypadCapButton(
                                            label = VirtualPcKey.ESC.label,
                                            height = bodyKeyHeight,
                                            fontSize = keyFontSize,
                                            accentLabel = true,
                                            onClick = { onKeyTap(VirtualPcKey.ESC) },
                                            modifier = Modifier.weight(1f),
                                        )
                                        KeypadCapButton(
                                            label = VirtualPcKey.TAB.label,
                                            height = bodyKeyHeight,
                                            fontSize = keyFontSize,
                                            onClick = { onKeyTap(VirtualPcKey.TAB) },
                                            modifier = Modifier.weight(1f),
                                        )
                                        KeypadCapButton(
                                            label = VirtualPcKey.BACKSPACE.label,
                                            height = bodyKeyHeight,
                                            fontSize = keyFontSize,
                                            onClick = { onKeyTap(VirtualPcKey.BACKSPACE) },
                                            modifier = Modifier.weight(1f),
                                        )
                                    }

                                    Row(
                                        horizontalArrangement = Arrangement.spacedBy(keyGap),
                                        modifier = Modifier.fillMaxWidth(),
                                    ) {
                                        KeypadCapButton(
                                            label = VirtualPcKey.SPACE.label,
                                            height = bodyKeyHeight,
                                            fontSize = keyFontSize,
                                            onClick = { onKeyTap(VirtualPcKey.SPACE) },
                                            modifier = Modifier.weight(1.25f),
                                        )
                                        KeypadCapButton(
                                            label = VirtualPcKey.ENTER.label,
                                            height = bodyKeyHeight,
                                            fontSize = keyFontSize,
                                            accentLabel = true,
                                            onClick = { onKeyTap(VirtualPcKey.ENTER) },
                                            modifier = Modifier.weight(1f),
                                        )
                                    }

                                    Row(
                                        horizontalArrangement = Arrangement.spacedBy(keyGap),
                                        modifier = Modifier.fillMaxWidth(),
                                    ) {
                                        ModifierRowKeys.forEach { modKey ->
                                            KeypadModifierButton(
                                                label = modKey.label,
                                                locked = modKey in lockedModifiers,
                                                height = bodyKeyHeight,
                                                fontSize = keyFontSize,
                                                onClick = { onToggleModifier(modKey) },
                                                modifier = Modifier.weight(1f),
                                            )
                                        }
                                    }
                                }

                                Box(
                                    modifier = Modifier
                                        .width(1.dp)
                                        .height(bodyKeyHeight * 3 + rowGap * 2)
                                        .background(OverlayBorderSubtle),
                                )

                                // 右区：方向/翻页簇 + 鼠标补充行
                                Column(
                                    verticalArrangement = Arrangement.spacedBy(rowGap),
                                    modifier = Modifier.weight(1.12f),
                                ) {
                                    Row(
                                        horizontalArrangement = Arrangement.spacedBy(keyGap),
                                        modifier = Modifier.fillMaxWidth(),
                                    ) {
                                        KeypadCapButton(
                                            label = VirtualPcKey.PAGE_UP.label,
                                            height = bodyKeyHeight,
                                            fontSize = keyFontSize,
                                            containerColor = OverlaySurfaceKeycapFn,
                                            onClick = { onKeyTap(VirtualPcKey.PAGE_UP) },
                                            modifier = Modifier.weight(1f),
                                        )
                                        KeypadCapButton(
                                            label = VirtualPcKey.UP.label,
                                            height = bodyKeyHeight,
                                            fontSize = arrowFontSize,
                                            boldLabel = true,
                                            onClick = { onKeyTap(VirtualPcKey.UP) },
                                            modifier = Modifier.weight(1f),
                                        )
                                        KeypadCapButton(
                                            label = VirtualPcKey.PAGE_DOWN.label,
                                            height = bodyKeyHeight,
                                            fontSize = keyFontSize,
                                            containerColor = OverlaySurfaceKeycapFn,
                                            onClick = { onKeyTap(VirtualPcKey.PAGE_DOWN) },
                                            modifier = Modifier.weight(1f),
                                        )
                                    }

                                    Row(
                                        horizontalArrangement = Arrangement.spacedBy(keyGap),
                                        modifier = Modifier.fillMaxWidth(),
                                    ) {
                                        KeypadCapButton(
                                            label = VirtualPcKey.LEFT.label,
                                            height = bodyKeyHeight,
                                            fontSize = arrowFontSize,
                                            boldLabel = true,
                                            onClick = { onKeyTap(VirtualPcKey.LEFT) },
                                            modifier = Modifier.weight(1f),
                                        )
                                        KeypadCapButton(
                                            label = VirtualPcKey.DOWN.label,
                                            height = bodyKeyHeight,
                                            fontSize = arrowFontSize,
                                            boldLabel = true,
                                            onClick = { onKeyTap(VirtualPcKey.DOWN) },
                                            modifier = Modifier.weight(1f),
                                        )
                                        KeypadCapButton(
                                            label = VirtualPcKey.RIGHT.label,
                                            height = bodyKeyHeight,
                                            fontSize = arrowFontSize,
                                            boldLabel = true,
                                            onClick = { onKeyTap(VirtualPcKey.RIGHT) },
                                            modifier = Modifier.weight(1f),
                                        )
                                    }

                                    Row(
                                        horizontalArrangement = Arrangement.spacedBy(keyGap),
                                        modifier = Modifier.fillMaxWidth(),
                                    ) {
                                        VirtualMouseAction.entries.forEach { action ->
                                            KeypadCapButton(
                                                label = action.label,
                                                height = bodyKeyHeight,
                                                fontSize = mouseFontSize,
                                                containerColor = OverlaySurfaceKeycapFn,
                                                onClick = { onMouseAction(action) },
                                                modifier = Modifier.weight(1f),
                                            )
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
}

@Composable
private fun KeypadCapButton(
    label: String,
    height: Dp,
    fontSize: TextUnit,
    containerColor: Color = OverlaySurfaceKeycap,
    accentLabel: Boolean = false,
    boldLabel: Boolean = false,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        onClick = onClick,
        color = containerColor,
        shape = RoundedCornerShape(9.dp),
        border = BorderStroke(0.9.dp, if (accentLabel) OverlayBorder else OverlayBorderSubtle),
        modifier = modifier.height(height),
    ) {
        Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier.padding(horizontal = 3.dp),
        ) {
            Text(
                text = label,
                style = MaterialTheme.typography.labelMedium.copy(
                    fontSize = fontSize,
                    lineHeight = fontSize * 1.15f,
                    fontWeight = if (boldLabel) FontWeight.SemiBold else FontWeight.Medium,
                ),
                color = if (accentLabel) OverlayGoldText else OverlayTextPrimary,
                maxLines = 1,
                softWrap = false,
            )
        }
    }
}

@Composable
private fun KeypadModifierButton(
    label: String,
    locked: Boolean,
    height: Dp,
    fontSize: TextUnit,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        onClick = onClick,
        color = if (locked) OverlayModifierLockedBg else OverlaySurfaceKeycapFn,
        shape = RoundedCornerShape(9.dp),
        border = BorderStroke(
            width = if (locked) 1.2.dp else 0.9.dp,
            color = if (locked) OverlayGold else OverlayBorderSubtle,
        ),
        modifier = modifier.height(height),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp, Alignment.CenterHorizontally),
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 4.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(6.dp)
                    .clip(CircleShape)
                    .background(if (locked) OverlayGold else Color(0xFF565C70)),
            )
            Text(
                text = label,
                style = MaterialTheme.typography.labelMedium.copy(
                    fontSize = fontSize,
                    lineHeight = fontSize * 1.15f,
                    fontWeight = if (locked) FontWeight.SemiBold else FontWeight.Medium,
                ),
                color = if (locked) OverlayGoldText else OverlayTextPrimary,
                maxLines = 1,
                softWrap = false,
            )
        }
    }
}
