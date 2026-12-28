package com.lightningstudio.watchrss.phone.cloud

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** This phone asks an already authorized device for the account key; both users compare the same code. */
@Composable
internal fun CloudApprovalDialog(service: PhoneCloudSyncService, onAuthorized: (CloudBootstrap) -> Unit, onDismiss: () -> Unit) {
    val state by service.approvals.state.collectAsState()
    val scope = rememberCoroutineScope()
    var error by remember { mutableStateOf<String?>(null) }
    var confirming by remember { mutableStateOf(false) }
    var attempt by remember { mutableStateOf(0) }
    LaunchedEffect(service, attempt) {
        try {
            service.approvals.beginOrResume()
            while (true) {
                try { service.approvals.poll() }
                catch (e: CancellationException) { throw e }
                catch (e: Exception) {
                    if (!retryableCloudApprovalFailure(e)) throw e
                    delay(1500)
                    continue
                }
                when (service.approvals.state.value.phase) {
                    CloudApprovalPhase.DELIVERED -> {
                        onAuthorized(service.loadBootstrap())
                        service.approvals.clear(); onDismiss(); break
                    }
                    CloudApprovalPhase.EXPIRED, CloudApprovalPhase.CANCELLED -> break
                    else -> delay(1500)
                }
            }
        } catch (e: CancellationException) { throw e } catch (_: Exception) { if (service.approvals.state.value.phase != CloudApprovalPhase.EXPIRED) error = "授权未完成，请重新发起" }
    }
    val finished = error != null || state.phase in setOf(CloudApprovalPhase.EXPIRED, CloudApprovalPhase.CANCELLED)
    // Once the keys are saved locally, cancelling would delete the server envelope behind them.
    val received = state.phase == CloudApprovalPhase.DELIVERED
    val comparing = !finished && !received && state.code != null && !state.locallyConfirmed
    AlertDialog(
        onDismissRequest = {},
        title = { Text("请求已登录设备授权") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                when {
                    error != null -> Text(error!!)
                    received -> CloudLoadingRow("已授权，正在读取云端资料…")
                    state.phase == CloudApprovalPhase.EXPIRED -> Text("请求已过期，请重新发起。")
                    state.phase == CloudApprovalPhase.CANCELLED -> Text("授权已取消。两边的码不一致时，请确认是你本人在操作后重新发起。")
                    state.code != null -> {
                        if (state.locallyConfirmed) CloudLoadingRow("已核对，等待已登录设备完成授权…")
                        else Text("请在已登录的手机或小程序上核对此码：")
                        Text(
                            formatApprovalCode(state.code!!),
                            style = MaterialTheme.typography.displaySmall,
                            fontFamily = FontFamily.Monospace,
                            fontWeight = FontWeight.SemiBold,
                            textAlign = TextAlign.Center,
                            modifier = Modifier.fillMaxWidth()
                        )
                        if (!state.locallyConfirmed) Text("两边完全一致时，请在两台设备上都点“一致”。",
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    else -> {
                        Text("请在另一台已登录本账号的设备（手机 App 或微信小程序）上打开腕上RSS，稍等会弹出授权提示，按提示核对授权码。\n\n此页面请保持打开，5 分钟内有效。")
                        CloudLoadingRow("正在等待已登录设备响应…")
                    }
                }
            }
        },
        confirmButton = {
            if (comparing) TextButton(enabled = !confirming, onClick = {
                confirming = true
                scope.launch {
                    try { service.approvals.confirmMatches() } catch (e: CancellationException) { throw e } catch (_: Exception) { if (service.approvals.state.value.phase != CloudApprovalPhase.EXPIRED) error = "授权验证失败，请重新发起" }
                    finally { confirming = false }
                }
            }) { CloudButtonLabel("一致", "正在核对…".takeIf { confirming }) }
            else if (finished) TextButton(onClick = {
                service.approvals.clear()
                error = null
                attempt += 1
            }) { Text("重新发起") }
        },
        dismissButton = {
            if (!finished && !received) TextButton(onClick = { scope.launch {
                try { service.approvals.reject() } catch (e: CancellationException) { throw e } catch (_: Exception) { } finally { service.approvals.clear(); onDismiss() }
            } }) { Text(if (comparing) "不一致" else "取消") }
            else if (finished) TextButton(onClick = { service.approvals.clear(); onDismiss() }) { Text("关闭") }
        }
    )
}
