package com.lightningstudio.watchrss.phone

import android.content.Context
import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.lightningstudio.watchrss.phone.help.BUNDLED_PHONE_RELEASE_NOTES
import com.lightningstudio.watchrss.phone.help.HelpTopic
import com.lightningstudio.watchrss.phone.help.PhoneHelpRepository
import com.lightningstudio.watchrss.phone.privacy.PhonePrivacyConsentStore
import com.lightningstudio.watchrss.phone.ui.AdaptiveContentFrame
import com.lightningstudio.watchrss.phone.ui.AdaptiveWindowScope
import com.lightningstudio.watchrss.phone.ui.QuickStartGuideDialog
import com.lightningstudio.watchrss.phone.ui.theme.WatchRssPhoneTheme
import com.lightningstudio.watchrss.phone.update.PhoneAnnouncementRepository
import kotlinx.coroutines.launch

class HelpCenterActivity : ComponentActivity() {
    @OptIn(ExperimentalMaterial3Api::class)
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val repository = PhoneAnnouncementRepository(this)
        val helpRepository = PhoneHelpRepository(this)
        setContent {
            WatchRssPhoneTheme {
                var selectedId by rememberSaveable { mutableStateOf(HelpTopic.from(intent.getStringExtra(EXTRA_TOPIC)).id) }
                var showGuide by rememberSaveable { mutableStateOf(false) }
                var announcement by remember { mutableStateOf(repository.cachedLatest()) }
                var onlineHelp by remember { mutableStateOf(helpRepository.cachedMarkdown()) }
                var refreshing by remember { mutableStateOf(false) }
                var feedback by rememberSaveable { mutableStateOf<String?>(null) }
                var feedbackIsError by rememberSaveable { mutableStateOf(false) }
                val scope = rememberCoroutineScope()
                if (showGuide) QuickStartGuideDialog(onDismiss = { showGuide = false })
                Scaffold(topBar = {
                    TopAppBar(title = {
                        Text(
                            "帮助与更新说明",
                            modifier = Modifier.semantics { heading() }
                        )
                    }, navigationIcon = {
                        IconButton(onClick = ::finish) { Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回") }
                    })
                }) { padding ->
                    AdaptiveWindowScope(Modifier.fillMaxSize().padding(padding)) { window ->
                        AdaptiveContentFrame(windowInfo = window, mediumMaxWidth = 680.dp, expandedMaxWidth = 760.dp) {
                            Column(
                                Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(20.dp),
                                verticalArrangement = Arrangement.spacedBy(16.dp)
                            ) {
                                Text(
                                    "基础帮助（离线可用）",
                                    style = MaterialTheme.typography.titleLarge,
                                    modifier = Modifier.semantics { heading() }
                                )
                                TextButton(onClick = { showGuide = true }) { Text("查看四步入门") }
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .horizontalScroll(rememberScrollState()),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    HelpTopic.entries.forEach { topic ->
                                        FilterChip(
                                            selected = selectedId == topic.id,
                                            onClick = { selectedId = topic.id },
                                            label = { Text(topic.title) }
                                        )
                                    }
                                }
                                HelpTopic.entries.firstOrNull { it.id == selectedId }?.let { topic ->
                                    Card(Modifier.fillMaxWidth()) {
                                        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                            Text(
                                                topic.title,
                                                style = MaterialTheme.typography.titleMedium,
                                                modifier = Modifier.semantics { heading() }
                                            )
                                            Text(topic.body)
                                        }
                                    }
                                }
                                Text(
                                    "本版本说明 · ${BuildConfig.VERSION_NAME}",
                                    style = MaterialTheme.typography.titleLarge,
                                    modifier = Modifier.semantics { heading() }
                                )
                                Text(BUNDLED_PHONE_RELEASE_NOTES)
                                HorizontalDivider()
                                Text(
                                    "在线更新说明与帮助",
                                    style = MaterialTheme.typography.titleLarge,
                                    modifier = Modifier.semantics { heading() }
                                )
                                Text("版本公告与帮助文章分别由项目方维护。已读取内容会保留供离线查看；在线内容加载失败不影响基础帮助。")
                                Button(enabled = !refreshing, onClick = {
                                    if (!PhonePrivacyConsentStore(this@HelpCenterActivity).hasRequiredConsent()) {
                                        feedback = "请先在首页阅读并确认协议后，再加载在线说明。基础帮助仍可离线阅读。"
                                        feedbackIsError = true
                                    } else {
                                        refreshing = true
                                        feedback = null
                                        feedbackIsError = false
                                        scope.launch {
                                            try {
                                                val latest = repository.check(includeDismissed = true, onlyNewer = false)
                                                val help = helpRepository.refresh()
                                                if (latest != null) announcement = latest
                                                if (help != null) onlineHelp = help
                                                val refreshed = listOfNotNull(
                                                    latest?.let { "版本说明" },
                                                    help?.let { "帮助文章" }
                                                )
                                                if (refreshed.isNotEmpty()) {
                                                    feedback = "已刷新并缓存：${refreshed.joinToString("、")}"
                                                    feedbackIsError = false
                                                } else {
                                                    feedback = "未取得在线内容：可能暂未发布或网络不可用，仍显示已有缓存和基础帮助。"
                                                    feedbackIsError = true
                                                }
                                            } finally { refreshing = false }
                                        }
                                    }
                                }) { Text(if (refreshing) "正在刷新" else "刷新在线内容") }
                                feedback?.let {
                                    Text(
                                        text = it,
                                        color = if (feedbackIsError) {
                                            MaterialTheme.colorScheme.error
                                        } else {
                                            MaterialTheme.colorScheme.onSurfaceVariant
                                        },
                                        modifier = Modifier.semantics {
                                            liveRegion = LiveRegionMode.Polite
                                        }
                                    )
                                }
                                announcement?.let {
                                    Text(
                                        "服务器公告版本 ${it.version}（本地已保存）",
                                        style = MaterialTheme.typography.titleMedium,
                                        modifier = Modifier.semantics { heading() }
                                    )
                                    ReadOnlyMarkdown(it.changelogMarkdown)
                                }
                                onlineHelp?.let {
                                    Text(
                                        "在线帮助文章（本地已保存）",
                                        style = MaterialTheme.typography.titleMedium,
                                        modifier = Modifier.semantics { heading() }
                                    )
                                    ReadOnlyMarkdown(it)
                                }
                                TextButton(onClick = { startActivity(Intent(this@HelpCenterActivity, ContactDeveloperActivity::class.java)) }) {
                                    Text("仍需帮助？联系人工客服")
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    companion object {
        private const val EXTRA_TOPIC = "help_topic"
        fun createIntent(context: Context, topic: HelpTopic = HelpTopic.SYNC): Intent =
            Intent(context, HelpCenterActivity::class.java).putExtra(EXTRA_TOPIC, topic.id)
    }
}
