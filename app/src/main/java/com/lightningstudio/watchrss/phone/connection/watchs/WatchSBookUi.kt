package com.lightningstudio.watchrss.phone.connection.watchs

import android.os.Build
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.foundation.clickable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import java.util.Locale

@Composable
internal fun WatchSHomeCard(bound: Boolean, action: () -> Unit, settings: () -> Unit) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Watch S", style = MaterialTheme.typography.titleMedium)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = action) { Text(if (bound) "发送一本书" else "连接新手表") }
                if (bound) TextButton(onClick = settings) { Text("解除绑定") }
            }
        }
    }
}

@Composable
internal fun WatchSBookPicker(controller: WatchSBookController, close: () -> Unit) {
    var choices by remember { mutableStateOf<List<WatchSBookChoice>>(emptyList()) }
    var loading by remember { mutableStateOf(true) }
    var preparing by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    LaunchedEffect(controller) {
        try { choices = controller.source.choices() }
        catch (e: CancellationException) { throw e }
        catch (_: Exception) { error = "无法读取本机书籍" }
        finally { loading = false }
    }
    Dialog(onDismissRequest = close, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxSize()) {
            Column(Modifier.safeDrawingPadding().padding(16.dp)) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text("发送一本书", style = MaterialTheme.typography.headlineSmall)
                    TextButton(onClick = close) { Text("返回") }
                }
                when {
                    loading -> Text("正在读取本机书籍")
                    preparing -> Text("正在准备书籍")
                    error != null -> Text(error.orEmpty())
                    choices.isEmpty() -> Text("暂无本机导入的书籍")
                }
                LazyColumn {
                    items(choices, key = { it.id }) { book ->
                        ListItem(
                            headlineContent = { Text(book.title) },
                            supportingContent = { Text("${book.chapters} 章 · ${bookSize(book.bytes)}") },
                            modifier = Modifier.clickable(enabled = !preparing) {
                                preparing = true
                                error = null
                                scope.launch {
                                    var snapshot: WatchSBookSnapshot? = null
                                    try {
                                        snapshot = controller.source.freeze(book.id, Build.MODEL.orEmpty().ifBlank { "手机" })
                                        controller.start(snapshot)
                                        snapshot = null
                                        close()
                                    } catch (e: CancellationException) {
                                        throw e
                                    } catch (_: Exception) {
                                        error = "无法准备这本书"
                                    } finally {
                                        snapshot?.close()
                                        preparing = false
                                    }
                                }
                            }
                        )
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun WatchSBookSendSheet(transfer: WatchSBookTransfer, finish: () -> Unit) {
    val status by transfer.status.collectAsState()
    val line = when (status.phase) {
        BookSendPhase.WAITING -> "等待手表打开「蓝牙收书」"
        BookSendPhase.CONFIRM -> "等待手表确认"
        BookSendPhase.SENDING -> "发送中 ${status.percent}%"
        BookSendPhase.RECONNECTING -> "重连中"
        BookSendPhase.DONE -> "已完成"
        BookSendPhase.EXISTS -> "手表上已有这本书"
        BookSendPhase.NO_SPACE -> "手表空间不足"
        BookSendPhase.FAILED -> "失败"
    }
    val close = { if (status.finished) finish() else transfer.cancel() }
    ModalBottomSheet(onDismissRequest = close) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("发送到 Watch S", style = MaterialTheme.typography.titleLarge)
            Text("《${transfer.title}》")
            Text(line)
            if (status.phase == BookSendPhase.RECONNECTING) Text("请在手表打开「蓝牙收书」")
            status.reason?.let { Text(it) }
            if (status.phase == BookSendPhase.SENDING || status.phase == BookSendPhase.RECONNECTING) {
                LinearProgressIndicator(progress = { status.percent / 100f }, modifier = Modifier.fillMaxWidth())
            }
            Button(onClick = close) { Text(if (status.finished) "完成" else "取消") }
        }
    }
}

private fun bookSize(size: Long) =
    if (size < 1048576) "${(size + 512) / 1024} KB" else String.format(Locale.ROOT, "%.1f MB", size / 1048576.0)
