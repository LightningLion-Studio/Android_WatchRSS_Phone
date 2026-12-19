package com.lightningstudio.watchrss.phone.ui

import android.content.Intent
import android.provider.Settings
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.lightningstudio.watchrss.phone.LatestToast
import com.lightningstudio.watchrss.phone.support.SupportDestination

@Composable
internal fun QuickStartGuideDialog(onDismiss: () -> Unit) {
    var step by rememberSaveable { mutableIntStateOf(0) }
    val context = LocalContext.current
    val titles = listOf("导入内容", "连接手表", "同步资料", "在手表查看")
    val instructions = listOf(
        "在导入页粘贴网页或 RSS 地址，也可选择 TXT、EPUB 文件。导入的阅读内容会保存在手机资料库；备忘录有独立入口。",
        "先在系统蓝牙设置配对手机与手表，并打开手表上的腕上RSS连接页面。保持两端应用可用，再从手机发起同步。点击连接时会解释并请求需要的附近设备权限。",
        "返回首页点击同步，按提示选择手表。同步中可打开任务详情查看阶段；只有确认完成后才表示对应资料已处理。失败原因、部分未完成项目和技术日志都在详情中。",
        "同步完成后，在手表首页打开对应内容或书籍。若没有看到新内容，请先核对手机任务详情和手表连接状态，再重试；不必重新导入同一文件。"
    )
    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                "入门 ${step + 1}/4 · ${titles[step]}",
                modifier = Modifier.semantics { heading() }
            )
        },
        text = {
            Column(Modifier.heightIn(max = 360.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(instructions[step])
                Text("可随时跳过；首页空资料库和同步任务详情中可重新打开。", style = MaterialTheme.typography.bodySmall)
                Button(onClick = {
                    onDismiss()
                    val intent = when (step) {
                        0 -> SupportDestination.IMPORTS.createIntent(context)
                        1 -> Intent(Settings.ACTION_BLUETOOTH_SETTINGS)
                        else -> SupportDestination.SYNC.createIntent(context)
                    }
                    if (step != 1) intent.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                    runCatching { context.startActivity(intent) }.onFailure {
                        LatestToast.show(context, "无法打开此入口，请返回首页或系统蓝牙设置操作", android.widget.Toast.LENGTH_LONG)
                    }
                }) { Text(when (step) { 0 -> "去导入"; 1 -> "系统蓝牙设置"; else -> "打开同步入口" }) }
                TextButton(onClick = onDismiss) { Text("跳过引导") }
            }
        },
        confirmButton = {
            TextButton(onClick = { if (step == 3) onDismiss() else step++ }) {
                Text(if (step == 3) "完成" else "下一步")
            }
        },
        dismissButton = {
            TextButton(onClick = { if (step == 0) onDismiss() else step-- }) {
                Text(if (step == 0) "跳过" else "上一步")
            }
        }
    )
}
