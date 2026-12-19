package com.lightningstudio.watchrss.phone.ui

import android.text.format.Formatter
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.lightningstudio.watchrss.phone.viewmodel.MainSyncProgressUi

@Composable
internal fun SyncTaskDetailsDialog(
    transportLabel: String,
    progress: MainSyncProgressUi?,
    phases: List<String>,
    message: String?,
    error: String?,
    isBusy: Boolean,
    onRetry: () -> Unit,
    onExportLog: () -> Unit,
    onDismissMessage: () -> Unit,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    var showGuide by rememberSaveable { mutableStateOf(false) }
    if (showGuide) QuickStartGuideDialog(onDismiss = { showGuide = false })
    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text("同步任务详情", modifier = Modifier.semantics { heading() })
        },
        text = {
            SelectionContainer {
                Column(
                    Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Text("连接信息：$transportLabel")
                    progress?.let {
                        Text(
                            "当前阶段：${it.phase}",
                            modifier = Modifier.semantics {
                                liveRegion = LiveRegionMode.Polite
                            }
                        )
                        LinearProgressIndicator(Modifier.fillMaxWidth())
                        Text("各阶段工作量不同，当前不展示整体百分比。", style = MaterialTheme.typography.bodySmall)
                        if (it.bytesTransferred > 0L) Text("本阶段已传输：${Formatter.formatShortFileSize(context, it.bytesTransferred)}")
                        if (it.bytesPerSecond > 0L) Text("当前速度：${Formatter.formatShortFileSize(context, it.bytesPerSecond)}/秒")
                    }
                    if (phases.isNotEmpty()) {
                        Text(
                            "阶段记录",
                            style = MaterialTheme.typography.titleSmall,
                            modifier = Modifier.semantics { heading() }
                        )
                        phases.forEachIndexed { index, phase -> Text("${index + 1}. $phase") }
                    }
                    message?.takeIf { it.isNotBlank() && progress == null }?.let { Text(it) }
                    error?.takeIf(String::isNotBlank)?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                    if (progress == null && message.isNullOrBlank() && error.isNullOrBlank() && phases.isEmpty()) {
                        Text("还没有同步任务。返回首页点击同步开始。")
                    }
                    TextButton(onClick = {
                        context.startActivity(com.lightningstudio.watchrss.phone.HelpCenterActivity.createIntent(
                            context, com.lightningstudio.watchrss.phone.help.HelpTopic.SYNC
                        ))
                    }) { Text("同步排查帮助") }
                    TextButton(onClick = { showGuide = true }) { Text("导入与同步入门") }
                    TextButton(onClick = onExportLog, enabled = !isBusy) { Text("导出技术日志") }
                    if (!isBusy && (!message.isNullOrBlank() || !error.isNullOrBlank())) {
                        TextButton(
                            onClick = {
                                onRetry()
                                onDismissMessage()
                            },
                            modifier = Modifier.testTag("sync_details_retry")
                        ) { Text("重试同步") }
                        TextButton(onClick = onDismissMessage) { Text("清除结果提示") }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("返回") } }
    )
}
