package com.lightningstudio.watchrss.phone

import android.content.Intent
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalContext

/** Public information remains reachable before login and purchase. */
@Composable
internal fun PublicLegalLinks() {
    val context = LocalContext.current
    Column {
        for (document in listOf(LegalDocument.USER_AGREEMENT, LegalDocument.PRIVACY_POLICY, LegalDocument.PAID_SERVICE_AGREEMENT)) {
            TextButton(onClick = { context.startActivity(LegalDocumentActivity.createIntent(context, document)) }) {
                Text(when (document) {
                    LegalDocument.USER_AGREEMENT -> "用户协议"
                    LegalDocument.PRIVACY_POLICY -> "隐私政策"
                    else -> "付费服务协议"
                })
            }
        }
        TextButton(onClick = { context.startActivity(Intent(context, AboutActivity::class.java)) }) {
            Text("关于与备案信息")
        }
    }
}
