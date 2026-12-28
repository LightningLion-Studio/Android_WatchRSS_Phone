package com.lightningstudio.watchrss.phone.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.widget.Toast
import com.lightningstudio.watchrss.phone.LatestToast
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.HelpOutline
import androidx.compose.material.icons.filled.QrCode
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import com.lightningstudio.watchrss.phone.ContactDeveloperActivity
import com.lightningstudio.watchrss.phone.help.HelpTopic

const val WATCH_RSS_QQ_GROUP_NUMBER = "1083518433"
const val WATCH_RSS_QQ_GROUP_URL = "https://qm.qq.com/q/cJNTQuxfoW"
const val WATCH_RSS_QQ_JOIN_INTENT_URL =
    "mqqopensdkapi://bizAgent/qm/qr?url=http%3A%2F%2Fqm.qq.com%2Fcgi-bin%2Fqm%2Fqr" +
        "%3Ffrom%3Dapp%26p%3Dandroid%26jump_from%3Dwebapi%26k%3D1083518433"

/**
 * 支持联系客服的优先级。
 * - INLINE：低优先级，仅在页面内以小链接/按钮形式露出。
 * - DIALOG_FOOTER：中优先级，在弹窗底部放置帮助入口。
 * - BLOCKING：高优先级，使用全屏阻断式 Alert 强制用户处理，并附带客服入口。
 */
enum class SupportContactPriority {
    INLINE,
    DIALOG_FOOTER,
    BLOCKING
}

/**
 * 阻断式客服 Alert 的状态数据。
 */
data class SupportContactAlertUi(
    /** 每次弹出递增，区分先后弹出的客服弹窗。 */
    val id: Long = 0,
    val title: String,
    val message: String,
    val errorDetails: String? = null,
    val reportState: String = "idle",
    val reportCode: String = "",
    val reportDetail: String = ""
)

/** 复制诊断日志码并提示；客服弹窗按钮与弹窗关闭后的后台上传完成共用。 */
fun copySupportLogCode(context: Context, code: String) {
    val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
    clipboard.setPrimaryClip(ClipData.newPlainText("日志码", code))
    LatestToast.show(context, "日志码 $code 已复制")
}

fun generateQRCode(content: String, size: Int = 512): Bitmap {
    val writer = QRCodeWriter()
    val bitMatrix = writer.encode(content, BarcodeFormat.QR_CODE, size, size)
    val width = bitMatrix.width
    val height = bitMatrix.height
    val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.RGB_565)
    for (x in 0 until width) {
        for (y in 0 until height) {
            bitmap.setPixel(x, y, if (bitMatrix[x, y]) android.graphics.Color.BLACK else android.graphics.Color.WHITE)
        }
    }
    return bitmap
}

fun Context.openContactDeveloperActivity() {
    startActivity(Intent(this, ContactDeveloperActivity::class.java))
}

fun Context.joinWatchRssQQGroup() {
    val qqIntent = Intent(Intent.ACTION_VIEW).apply {
        data = Uri.parse(WATCH_RSS_QQ_JOIN_INTENT_URL)
    }
    if (runCatching { startActivity(qqIntent) }.isFailure) {
        runCatching { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(WATCH_RSS_QQ_GROUP_URL))) }
    }
}

fun Context.copyWatchRssQQGroupNumber() {
    val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
    clipboard.setPrimaryClip(ClipData.newPlainText("QQ群号", WATCH_RSS_QQ_GROUP_NUMBER))
    LatestToast.show(this, "群号已复制")
}

/**
 * 统一的客服入口小按钮。适用于卡片、空状态等 INLINE 位置。
 */
@Composable
fun SupportContactInlineButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    label: String = "帮助与客服",
    hint: String? = null
) {
    TextButton(
        onClick = onClick,
        modifier = modifier
    ) {
        Icon(
            imageVector = Icons.Default.HelpOutline,
            contentDescription = null,
            modifier = Modifier.size(18.dp)
        )
        Spacer(modifier = Modifier.size(4.dp))
        Text(
            text = if (hint != null) "$hint · $label" else label,
            style = MaterialTheme.typography.labelLarge
        )
    }
}

/**
 * 统一的客服入口 footer。适合放在错误提示、空状态下方。
 */
@Composable
fun SupportContactFooter(
    hint: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    Row(
        modifier = modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically
    ) {
        SupportContactInlineButton(
            onClick = onClick,
            hint = hint,
            label = "联系客服（QQ群 $WATCH_RSS_QQ_GROUP_NUMBER）"
        )
    }
}

/**
 * 更轻量的客服入口 footer，直接打开客服页而不是先弹出二维码。
 * 适合需要减少一步点击的 INLINE 场景。
 */
@Composable
fun SupportContactInlineFooter(
    hint: String,
    topic: HelpTopic = HelpTopic.SYNC,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    Column(modifier) {
        TextButton(onClick = {
            context.startActivity(com.lightningstudio.watchrss.phone.HelpCenterActivity.createIntent(context, topic))
        }) { Text("查看基础帮助与更新说明") }
        SupportContactFooter(
            hint = hint,
            onClick = { context.openContactDeveloperActivity() }
        )
    }
}

/**
 * 统一的 QQ 群二维码弹窗。用于 DIALOG_FOOTER 层级，半阻断式。
 */
@Composable
fun SupportContactQrDialog(
    onDismiss: () -> Unit,
    title: String = "联系我们"
) {
    val qrBitmap = remember { generateQRCode(WATCH_RSS_QQ_GROUP_URL, 512).asImageBitmap() }
    val context = LocalContext.current
    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Default.QrCode, contentDescription = null)
                Spacer(modifier = Modifier.size(8.dp))
                Text(title)
            }
        },
        text = {
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Text("扫描二维码加入 QQ 群")
                Surface(
                    modifier = Modifier.size(220.dp),
                    shape = RoundedCornerShape(16.dp),
                    color = Color.White
                ) {
                    Image(
                        bitmap = qrBitmap,
                        contentDescription = "QQ群二维码",
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(12.dp)
                    )
                }
                Text(
                    text = "群号：$WATCH_RSS_QQ_GROUP_NUMBER",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        },
        confirmButton = {
            Button(onClick = { context.joinWatchRssQQGroup(); onDismiss() }) {
                Text("一键加群")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("返回")
            }
        }
    )
}

/**
 * 统一的阻断式客服 Alert。用于 BLOCKING 优先级：同步失败、登录失败等强制处理场景。
 */
@Composable
fun SupportContactBlockingAlert(
    title: String,
    message: String,
    errorDetails: String? = null,
    reportState: String = "idle",
    reportCode: String = "",
    reportDetail: String = "",
    confirmText: String = "联系客服",
    dismissText: String = "稍后再试",
    onUploadDiagnosticLogs: () -> Unit = {},
    onDismiss: () -> Unit
) {
    var consented by remember(title, message) { mutableStateOf(false) }
    val context = LocalContext.current
    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Default.HelpOutline, contentDescription = null)
                Spacer(modifier = Modifier.size(8.dp))
                Text(title)
            }
        },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Text(
                    text = message,
                    style = MaterialTheme.typography.bodyMedium
                )
                errorDetails?.takeIf { it.isNotBlank() }?.let {
                    Card(
                        colors = CardDefaults.cardColors(
                            containerColor = MaterialTheme.colorScheme.errorContainer
                        )
                    ) {
                        Text(
                            text = it,
                            modifier = Modifier.padding(12.dp),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onErrorContainer
                        )
                    }
                }
                Text(
                    text = "可加入 QQ 群 $WATCH_RSS_QQ_GROUP_NUMBER 寻求帮助",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.fillMaxWidth()
                )
                HorizontalDivider()
                when (reportState) {
                    "uploading" -> {
                        LinearProgressIndicator(Modifier.fillMaxWidth())
                        Text(
                            text = reportDetail,
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }
                        )
                    }
                    "uploaded" -> {
                        Text("日志码（24 小时内有效）", style = MaterialTheme.typography.bodyMedium)
                        SelectionContainer {
                            Text(
                                reportCode,
                                style = MaterialTheme.typography.headlineMedium,
                                modifier = Modifier.testTag("diag_code")
                            )
                        }
                        OutlinedButton(onClick = {
                            copySupportLogCode(context, reportCode)
                        }) { Text("复制日志码") }
                        if (reportDetail.isNotBlank()) {
                            Text(
                                text = reportDetail,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                    else -> {
                        Text(
                            text = "也可上传诊断日志：经您同意后，收集手机及可读取的手表诊断日志，加密上传到腕上RSS自有服务器，" +
                                "生成 6 位日志码交给客服排查。日志码 24 小时内有效。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 48.dp)
                                .toggleable(
                                    value = consented,
                                    role = Role.Checkbox,
                                    onValueChange = { consented = it }
                                )
                                .testTag("diag_consent"),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Checkbox(checked = consented, onCheckedChange = null)
                            Spacer(modifier = Modifier.size(8.dp))
                            Text("同意上传诊断日志", style = MaterialTheme.typography.bodyMedium)
                        }
                        OutlinedButton(
                            onClick = onUploadDiagnosticLogs,
                            enabled = consented,
                            modifier = Modifier.testTag("diag_upload")
                        ) { Text(if (reportState == "failed") "重新上传" else "上传诊断日志") }
                        if (reportState == "failed" && reportDetail.isNotBlank()) {
                            Text(
                                text = reportDetail,
                                color = MaterialTheme.colorScheme.error,
                                style = MaterialTheme.typography.bodySmall,
                                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }
                            )
                        }
                    }
                }
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    context.joinWatchRssQQGroup()
                    onDismiss()
                }
            ) {
                Text(confirmText)
            }
        },
        dismissButton = {
            OutlinedButton(onClick = onDismiss) {
                Text(dismissText)
            }
        }
    )
}

/**
 * 统一的客服入口展示组件，根据优先级选择 INLINE / DIALOG_FOOTER / BLOCKING 形态。
 */
@Composable
fun SupportContactEntry(
    priority: SupportContactPriority,
    onShowQr: () -> Unit,
    modifier: Modifier = Modifier,
    hint: String = "遇到问题",
    dialogTitle: String = "联系我们",
    blockingTitle: String = "需要帮助",
    blockingMessage: String = "当前操作遇到异常，是否联系客服协助解决？",
    blockingErrorDetails: String? = null,
    blockingReportState: String = "idle",
    blockingReportCode: String = "",
    blockingReportDetail: String = "",
    onUploadDiagnosticLogs: () -> Unit = {},
    blockingVisible: Boolean = false,
    onBlockingDismiss: () -> Unit = {}
) {
    val context = LocalContext.current
    when (priority) {
        SupportContactPriority.INLINE -> {
            SupportContactFooter(
                hint = hint,
                onClick = { context.openContactDeveloperActivity() },
                modifier = modifier
            )
        }
        SupportContactPriority.DIALOG_FOOTER -> {
            SupportContactFooter(
                hint = hint,
                onClick = onShowQr,
                modifier = modifier
            )
        }
        SupportContactPriority.BLOCKING -> {
            if (blockingVisible) {
                SupportContactBlockingAlert(
                    title = blockingTitle,
                    message = blockingMessage,
                    errorDetails = blockingErrorDetails,
                    reportState = blockingReportState,
                    reportCode = blockingReportCode,
                    reportDetail = blockingReportDetail,
                    onUploadDiagnosticLogs = onUploadDiagnosticLogs,
                    onDismiss = onBlockingDismiss
                )
            }
        }
    }
}
