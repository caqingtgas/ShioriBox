package io.github.caqingtgas.shioribox.ui.game

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.BugReport
import androidx.compose.material.icons.rounded.Build
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.caqingtgas.shioribox.core.doctor.DiagnosisSeverity
import io.github.caqingtgas.shioribox.core.doctor.DiagnosticFinding
import io.github.caqingtgas.shioribox.core.doctor.RepairActionType

@Composable
fun CrashDoctorDialog(
    gameTitle: String,
    exitCode: Int,
    findings: List<DiagnosticFinding>,
    onApplyRepairAndRetry: (RepairActionType) -> Unit,
    onExportDiagnostic: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("启动异常诊断 · $gameTitle") },
        text = {
            Column(
                verticalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(
                    text = "进程已异常退出（退出码 $exitCode）。以下是为您分析出的可能原因与一键尝试方案：",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )

                LazyColumn(
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 320.dp),
                ) {
                    items(findings, key = { it.ruleId }) { finding ->
                        val containerColor = when (finding.severity) {
                            DiagnosisSeverity.CRITICAL,
                            DiagnosisSeverity.HIGH -> MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.55f)
                            DiagnosisSeverity.MEDIUM -> MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.55f)
                            DiagnosisSeverity.INFO -> MaterialTheme.colorScheme.surfaceContainerHigh
                        }
                        Surface(
                            color = containerColor,
                            shape = RoundedCornerShape(14.dp),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Column(
                                modifier = Modifier.padding(14.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Text(
                                    text = finding.titleZh,
                                    style = MaterialTheme.typography.titleMedium,
                                )
                                Text(
                                    text = finding.explanationZh,
                                    style = MaterialTheme.typography.bodyMedium,
                                )
                                Button(
                                    onClick = { onApplyRepairAndRetry(finding.actionType) },
                                    shape = RoundedCornerShape(10.dp),
                                    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp),
                                ) {
                                    Icon(
                                        Icons.Rounded.Build,
                                        contentDescription = null,
                                        modifier = Modifier.size(16.dp),
                                    )
                                    Spacer(Modifier.width(6.dp))
                                    Text(
                                        text = finding.actionLabelZh,
                                        maxLines = 1,
                                        softWrap = false,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                        }
                    }
                }

                OutlinedButton(
                    onClick = onExportDiagnostic,
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(12.dp),
                    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp),
                ) {
                    Icon(Icons.Rounded.BugReport, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("导出诊断包", maxLines = 1, softWrap = false)
                }
            }
        },
        confirmButton = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                TextButton(onClick = onDismiss) {
                    Text("返回书架")
                }
            }
        },
    )
}
