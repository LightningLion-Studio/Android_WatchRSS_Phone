package com.lightningstudio.watchrss.phone.ui

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ArrowDownward
import androidx.compose.material.icons.rounded.ArrowUpward
import androidx.compose.material.icons.rounded.CloudQueue
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.lightningstudio.watchrss.phone.offline.OfflineDownloadState

/**
 * Displays the cloud sync / offline-availability indicator on book, source, and article cards:
 * - `null` (100% persisted locally and not uploading): hidden completely.
 * - [OfflineDownloadState.CloudOnly]: clickable cloud icon button (starts offline download without opening card).
 * - [OfflineDownloadState.Queued] / [OfflineDownloadState.Downloading]: circular progress ring wrapping a download icon.
 * - [OfflineDownloadState.Uploading]: circular progress ring wrapping an upload icon.
 */
@Composable
fun OfflineDownloadButton(
    state: OfflineDownloadState?,
    onDownloadClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    if (state == null) return

    when (state) {
        OfflineDownloadState.CloudOnly -> {
            IconButton(
                onClick = onDownloadClick,
                modifier = modifier
                    .size(40.dp)
                    .testTag("offline_download_cloud_button")
            ) {
                Icon(
                    imageVector = Icons.Rounded.CloudQueue,
                    contentDescription = "点击离线下载",
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(22.dp)
                )
            }
        }

        OfflineDownloadState.Queued -> {
            val interactionSource = remember { MutableInteractionSource() }
            Box(
                modifier = modifier
                    .size(40.dp)
                    .clickable(
                        interactionSource = interactionSource,
                        indication = null,
                        onClick = {}
                    )
                    .semantics { contentDescription = "等待离线下载" }
                    .testTag("offline_download_queued_indicator"),
                contentAlignment = Alignment.Center
            ) {
                CircularProgressIndicator(
                    progress = { 0.08f },
                    modifier = Modifier.size(28.dp),
                    strokeWidth = 2.5.dp,
                    strokeCap = StrokeCap.Round,
                    color = MaterialTheme.colorScheme.primary.copy(alpha = 0.65f),
                    trackColor = MaterialTheme.colorScheme.surfaceVariant
                )
                Icon(
                    imageVector = Icons.Rounded.ArrowDownward,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(14.dp)
                )
            }
        }

        is OfflineDownloadState.Downloading -> {
            val clamped = state.progress.coerceIn(0f, 1f)
            val animatedProgress by animateFloatAsState(
                targetValue = clamped.coerceAtLeast(0.05f),
                animationSpec = tween(durationMillis = 160),
                label = "offlineDownloadProgress"
            )
            val percent = (clamped * 100).toInt()
            val interactionSource = remember { MutableInteractionSource() }
            Box(
                modifier = modifier
                    .size(40.dp)
                    .clickable(
                        interactionSource = interactionSource,
                        indication = null,
                        onClick = {}
                    )
                    .semantics { contentDescription = "正在离线下载 $percent%" }
                    .testTag("offline_download_progress_indicator"),
                contentAlignment = Alignment.Center
            ) {
                CircularProgressIndicator(
                    progress = { animatedProgress },
                    modifier = Modifier.size(28.dp),
                    strokeWidth = 2.5.dp,
                    strokeCap = StrokeCap.Round,
                    color = MaterialTheme.colorScheme.primary,
                    trackColor = MaterialTheme.colorScheme.surfaceVariant
                )
                Icon(
                    imageVector = Icons.Rounded.ArrowDownward,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(14.dp)
                )
            }
        }

        is OfflineDownloadState.Uploading -> {
            val clamped = state.progress.coerceIn(0f, 1f)
            val animatedProgress by animateFloatAsState(
                targetValue = clamped.coerceAtLeast(0.05f),
                animationSpec = tween(durationMillis = 160),
                label = "syncUploadProgress"
            )
            val percent = (clamped * 100).toInt()
            val interactionSource = remember { MutableInteractionSource() }
            Box(
                modifier = modifier
                    .size(40.dp)
                    .clickable(
                        interactionSource = interactionSource,
                        indication = null,
                        onClick = {}
                    )
                    .semantics {
                        contentDescription = if (clamped > 0f) {
                            "正在上传到云端 $percent%"
                        } else {
                            "正在上传到云端"
                        }
                    }
                    .testTag("offline_upload_progress_indicator"),
                contentAlignment = Alignment.Center
            ) {
                if (clamped > 0f) {
                    CircularProgressIndicator(
                        progress = { animatedProgress },
                        modifier = Modifier.size(28.dp),
                        strokeWidth = 2.5.dp,
                        strokeCap = StrokeCap.Round,
                        color = MaterialTheme.colorScheme.primary,
                        trackColor = MaterialTheme.colorScheme.surfaceVariant
                    )
                } else {
                    CircularProgressIndicator(
                        modifier = Modifier.size(28.dp),
                        strokeWidth = 2.5.dp,
                        strokeCap = StrokeCap.Round,
                        color = MaterialTheme.colorScheme.primary,
                        trackColor = MaterialTheme.colorScheme.surfaceVariant
                    )
                }
                Icon(
                    imageVector = Icons.Rounded.ArrowUpward,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(14.dp)
                )
            }
        }
    }
}
