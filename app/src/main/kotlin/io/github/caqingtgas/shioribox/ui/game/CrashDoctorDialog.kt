package io.github.caqingtgas.shioribox.ui.game

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.BugReport
import androidx.compose.material.icons.rounded.Build
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.VerticalDivider
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import io.github.caqingtgas.shioribox.core.doctor.DiagnosisSeverity
import io.github.caqingtgas.shioribox.core.doctor.DiagnosticFinding
import io.github.caqingtgas.shioribox.core.doctor.RepairActionType

private val DoctorBg = Color(0xFF171A23)
private val DoctorBorder = Color(0xFF353B4E)
private val DoctorText = Color(0xFFF2EEE7)
private val DoctorTextMuted = Color(0xFFB8B2A7)
private val DoctorAccent = Color(0xFFE5A96D)
private val DoctorOnAccent = Color(0xFF241507)

@Composable
fun CrashDoctorDialog(
    gameTitle: String,
    exitCode: Int,
    findings: List<DiagnosticFinding>,
    onApplyRepairAndRetry: (RepairActionType) -> Unit,
    onExportDiagnostic: () -> Unit,
    onDismiss: () -> Unit,
) {
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            dismissOnBackPress = true,
            dismissOnClickOutside = false,
        ),
    ) {
        CrashDoctorDialogContent(
            gameTitle = gameTitle,
            exitCode = exitCode,
            findings = findings,
            onApplyRepairAndRetry = onApplyRepairAndRetry,
            onExportDiagnostic = onExportDiagnostic,
            onDismiss = onDismiss,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
        )
    }
}

/**
 * 横屏自适应双栏 / 竖屏单栏暗色诊断面板：
 * 在 800×360 手机横屏下左侧固定标题与底栏操作按钮，右侧独立滚动建议列表，杜绝按钮裁切。
 */
@Composable
fun CrashDoctorDialogContent(
    gameTitle: String,
    exitCode: Int,
    findings: List<DiagnosticFinding>,
    onApplyRepairAndRetry: (RepairActionType) -> Unit,
    onExportDiagnostic: () -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val config = LocalConfiguration.current
    val isLandscapeCompact = config.screenWidthDp > config.screenHeightDp || config.screenHeightDp < 480
    val maxDialogHeight = (config.screenHeightDp - 24).coerceAtLeast(280).dp

    Surface(
        color = DoctorBg,
        shape = RoundedCornerShape(20.dp),
        border = BorderStroke(1.dp, DoctorBorder),
        shadowElevation = 12.dp,
        modifier = modifier
            .widthIn(max = if (isLandscapeCompact) 720.dp else 460.dp)
            .heightIn(max = maxDialogHeight)
            .fillMaxWidth(),
    ) {
        if (isLandscapeCompact) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(16.dp),
                horizontalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                // 左栏：标题、摘要与固定底部按钮（永不裁切）
                Column(
                    modifier = Modifier
                        .weight(0.38f)
                        .fillMaxHeight(),
                    verticalArrangement = Arrangement.SpaceBetween,
                ) {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Icon(
                                Icons.Rounded.WarningAmber,
                                contentDescription = null,
                                tint = DoctorAccent,
                                modifier = Modifier.size(20.dp),
                            )
                            Text(
                                text = "异常退出诊断",
                                style = MaterialTheme.typography.titleMedium,
                                color = DoctorText,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        Text(
                            text = gameTitle,
                            style = MaterialTheme.typography.titleSmall,
                            color = DoctorAccent,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Surface(
                            color = Color(0xFF252936),
                            shape = RoundedCornerShape(8.dp),
                        ) {
                            Text(
                                text = "退出码 $exitCode · 共 ${findings.size} 条建议",
                                style = MaterialTheme.typography.labelMedium,
                                color = DoctorTextMuted,
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                            )
                        }
                        Text(
                            text = "右侧提供可一键尝试的排查方案，也可导出诊断包供进一步分析。",
                            style = MaterialTheme.typography.bodySmall,
                            color = DoctorTextMuted,
                            maxLines = 3,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }

                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(
                            onClick = onExportDiagnostic,
                            border = BorderStroke(1.dp, DoctorBorder),
                            shape = MaterialTheme.shapes.small,
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 44.dp),
                        ) {
                            Icon(
                                Icons.Rounded.BugReport,
                                contentDescription = null,
                                tint = DoctorText,
                                modifier = Modifier.size(16.dp),
                            )
                            Spacer(Modifier.width(5.dp))
                            Text("导出诊断包", color = DoctorText, maxLines = 1, softWrap = false)
                        }
                        Button(
                            onClick = onDismiss,
                            shape = MaterialTheme.shapes.small,
                            colors = ButtonDefaults.buttonColors(
                                containerColor = Color(0xFF2B3040),
                                contentColor = DoctorText,
                            ),
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 44.dp),
                        ) {
                            Text("返回书架", maxLines = 1, softWrap = false)
                        }
                    }
                }

                VerticalDivider(color = DoctorBorder.copy(alpha = 0.7f))

                // 右栏：独立滚动建议卡片
                LazyColumn(
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                    modifier = Modifier
                        .weight(0.62f)
                        .fillMaxHeight(),
                ) {
                    items(findings, key = { it.ruleId }) { finding ->
                        FindingCard(
                            finding = finding,
                            onApply = { onApplyRepairAndRetry(finding.actionType) },
                        )
                    }
                }
            }
        } else {
            // 竖屏紧凑单栏布局（底部按钮固定）
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(18.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(
                        text = "异常退出诊断 · $gameTitle",
                        style = MaterialTheme.typography.titleMedium,
                        color = DoctorText,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = "程序已异常退出（退出码 $exitCode），可尝试以下建议方案：",
                        style = MaterialTheme.typography.bodySmall,
                        color = DoctorTextMuted,
                    )
                }

                LazyColumn(
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f, fill = false),
                ) {
                    items(findings, key = { it.ruleId }) { finding ->
                        FindingCard(
                            finding = finding,
                            onApply = { onApplyRepairAndRetry(finding.actionType) },
                        )
                    }
                }

                HorizontalDivider(color = DoctorBorder.copy(alpha = 0.7f))

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    OutlinedButton(
                        onClick = onExportDiagnostic,
                        border = BorderStroke(1.dp, DoctorBorder),
                        shape = MaterialTheme.shapes.small,
                        modifier = Modifier
                            .weight(1f)
                            .heightIn(min = 48.dp),
                    ) {
                        Icon(Icons.Rounded.BugReport, contentDescription = null, tint = DoctorText, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(5.dp))
                        Text("导出诊断包", color = DoctorText, maxLines = 1, softWrap = false)
                    }
                    TextButton(
                        onClick = onDismiss,
                        modifier = Modifier.heightIn(min = 48.dp),
                    ) {
                        Text("返回书架", color = DoctorAccent, maxLines = 1, softWrap = false)
                    }
                }
            }
        }
    }
}

@Composable
private fun FindingCard(
    finding: DiagnosticFinding,
    onApply: () -> Unit,
) {
    val containerColor = when (finding.severity) {
        DiagnosisSeverity.CRITICAL,
        DiagnosisSeverity.HIGH -> Color(0xFF3B1E21)
        DiagnosisSeverity.MEDIUM -> Color(0xFF332919)
        DiagnosisSeverity.INFO -> Color(0xFF222634)
    }
    Surface(
        color = containerColor,
        shape = RoundedCornerShape(14.dp),
        border = BorderStroke(1.dp, DoctorBorder.copy(alpha = 0.75f)),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(
                text = finding.titleZh,
                style = MaterialTheme.typography.titleSmall,
                color = DoctorText,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = finding.explanationZh,
                style = MaterialTheme.typography.bodySmall,
                color = DoctorTextMuted,
            )
            Button(
                onClick = onApply,
                shape = RoundedCornerShape(10.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = DoctorAccent,
                    contentColor = DoctorOnAccent,
                ),
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                modifier = Modifier.heightIn(min = 40.dp),
            ) {
                Icon(Icons.Rounded.Build, contentDescription = null, modifier = Modifier.size(15.dp))
                Spacer(Modifier.width(5.dp))
                Text(
                    text = finding.actionLabelZh,
                    style = MaterialTheme.typography.labelLarge,
                    maxLines = 1,
                    softWrap = false,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}
