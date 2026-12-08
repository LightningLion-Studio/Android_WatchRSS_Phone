package com.lightningstudio.watchrss.phone

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.provider.OpenableColumns
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.PredictiveBackHandler
import androidx.activity.compose.setContent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.tween
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Archive
import androidx.compose.material.icons.filled.Description
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Save
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.Fullscreen
import androidx.compose.material.icons.filled.FullscreenExit
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material3.CenterAlignedTopAppBar
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.lightningstudio.watchrss.phone.data.note.NoteEntity
import com.lightningstudio.watchrss.phone.data.note.NoteConflictEntity
import com.lightningstudio.watchrss.phone.data.note.NoteFolderEntity
import com.lightningstudio.watchrss.phone.data.note.NoteRepository
import com.lightningstudio.watchrss.phone.data.note.NoteImportExportService
import com.lightningstudio.watchrss.phone.ui.AdaptiveReadingPane
import com.lightningstudio.watchrss.phone.ui.AdaptiveWindowInfo
import com.lightningstudio.watchrss.phone.ui.AdaptiveWindowScope
import com.lightningstudio.watchrss.phone.ui.PREDICTIVE_BACK_CANCEL_ANIMATION_MS
import com.lightningstudio.watchrss.phone.ui.reader.ProvideReaderPreset
import com.lightningstudio.watchrss.phone.ui.theme.WatchRssPhoneTheme
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.CoroutineScope
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope

private const val NOTE_PANE_TRANSITION_MS = 480
private const val NOTE_SWITCH_FADE_MS = 220
private const val NOTE_SWITCH_FADE_OUT_MS = 90
private const val NEW_NOTE_CONTENT_KEY = "__new_note__"

internal fun resolveEditorNote(
    selected: NoteEntity?,
    listPreviews: List<NoteEntity>
): NoteEntity? {
    val fullNote = selected ?: return null
    val preview = listPreviews.firstOrNull { it.noteId == fullNote.noteId } ?: return fullNote
    return fullNote.copy(
        folderId = preview.folderId,
        pinned = preview.pinned
    )
}

class NotesActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val container = (application as PhoneCompanionApplication).container
        val repository = container.noteRepository
        setContent {
            WatchRssPhoneTheme {
                ProvideReaderPreset(container.readerPresetRepository) {
                    NotesScreen(
                        repository,
                        ::finish,
                        lifecycleScope,
                        container.cloudSyncService::syncNow,
                        container::syncAfterNoteSave,
                        com.lightningstudio.watchrss.phone.cloud.rememberSyncV2UnopenableNoteIds(container.cloudSyncService)
                    )
                }
            }
        }
    }
    companion object { fun createIntent(context: Context) = Intent(context, NotesActivity::class.java) }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun NotesScreen(
    repository: NoteRepository,
    onBack: () -> Unit,
    scope: CoroutineScope,
    syncCloud: suspend () -> Unit,
    syncAfterNoteSave: suspend () -> Unit,
    unopenableNoteIds: Set<String> = emptySet()
) {
    // T-SYNCV2-UI §2.4: Sync v2 notes this phone cannot open are marked in the list
    // and never enter the editor. Empty while Sync v2 is off, so nothing changes.
    var unopenableNotice by remember { mutableStateOf(false) }
    if (unopenableNotice) com.lightningstudio.watchrss.phone.cloud.SyncV2UnopenableNoteDialog { unopenableNotice = false }
    val notes by repository.observeNotes().collectAsStateWithLifecycle(emptyList())
    val folders by repository.observeFolders().collectAsStateWithLifecycle(emptyList())
    val conflicts by repository.observeConflicts().collectAsStateWithLifecycle(emptyList())
    var selected by remember { mutableStateOf<NoteEntity?>(null) }
    var creating by remember { mutableStateOf(false) }
    var selectedConflict by remember { mutableStateOf<com.lightningstudio.watchrss.phone.data.note.NoteConflictCapture?>(null) }
    var movingNote by remember { mutableStateOf<NoteEntity?>(null) }
    var deletingNote by remember { mutableStateOf<NoteEntity?>(null) }
    var editorFullscreen by remember { mutableStateOf(false) }
    var detailProgress by remember { mutableFloatStateOf(1f) }
    var detailTransitioning by remember { mutableStateOf(false) }
    var detailAnimationJob by remember { mutableStateOf<Job?>(null) }
    var fullscreenBackProgress by remember { mutableFloatStateOf(0f) }
    val navigationScope = rememberCoroutineScope()
    val context = LocalContext.current
    val transfer = remember(context, repository) { NoteImportExportService(context, repository) }
    val zipExport = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) { uri ->
        if (uri != null) scope.launch {
            runCatching {
                withContext(Dispatchers.IO) {
                    context.contentResolver.openOutputStream(uri)?.use { output ->
                        transfer.exportZipTo(output)
                    } ?: error("无法写入 ZIP 文件")
                }
            }.onSuccess {
                Toast.makeText(context, "已导出备忘录 ZIP", Toast.LENGTH_SHORT).show()
            }.onFailure { throwable ->
                if (throwable is CancellationException) throw throwable
                Toast.makeText(context, "ZIP 导出失败：${throwable.message ?: "未知错误"}", Toast.LENGTH_LONG).show()
            }
        }
    }
    val zipImport = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) scope.launch {
            runCatching {
                val count = context.contentResolver.openInputStream(uri)
                    ?.use { transfer.importZip(it.readBytes()) }
                    ?: error("无法读取 ZIP 文件")
                require(count > 0) { "ZIP 中没有 Markdown（.md）笔记" }
                runCatching { syncCloud() }
                count
            }.onSuccess { count ->
                Toast.makeText(context, "已导入 $count 条备忘录", Toast.LENGTH_SHORT).show()
            }.onFailure { throwable ->
                Toast.makeText(context, "ZIP 导入失败：${throwable.message ?: "未知错误"}", Toast.LENGTH_LONG).show()
            }
        }
    }
    val markdownImport = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) scope.launch {
            runCatching {
                val fileName = context.queryDisplayName(uri)
                    ?: uri.lastPathSegment?.substringAfterLast('/')
                    ?: "未命名.md"
                val mimeType = context.contentResolver.getType(uri)
                val bytes = context.contentResolver.openInputStream(uri)
                    ?.use { it.readBytes() }
                    ?: error("无法读取 Markdown 文件")
                val note = transfer.importMarkdown(fileName, mimeType, bytes)
                runCatching { syncCloud() }
                note
            }.onSuccess { note ->
                Toast.makeText(context, "已导入备忘录：${note.title}", Toast.LENGTH_SHORT).show()
            }.onFailure { throwable ->
                Toast.makeText(context, "Markdown 导入失败：${throwable.message ?: "未知错误"}", Toast.LENGTH_LONG).show()
            }
        }
    }
    val directoryImport = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) scope.launch {
            runCatching {
                context.contentResolver.takePersistableUriPermission(uri, android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
                val count = transfer.importDirectory(uri)
                require(count > 0) { "所选目录中没有 Markdown（.md）笔记" }
                runCatching { syncCloud() }
                count
            }.onSuccess { count ->
                Toast.makeText(context, "已导入 $count 条备忘录", Toast.LENGTH_SHORT).show()
            }.onFailure { throwable ->
                Toast.makeText(context, "目录导入失败：${throwable.message ?: "未知错误"}", Toast.LENGTH_LONG).show()
            }
        }
    }
    AdaptiveWindowScope(Modifier.fillMaxSize()) { windowInfo ->
        val editorOpen = selected != null || creating
        val finishEditor = {
            selected = null
            creating = false
            editorFullscreen = false
            detailProgress = 1f
            detailTransitioning = false
            fullscreenBackProgress = 0f
        }
        val animateDetailClosed: suspend () -> Unit = {
            detailTransitioning = true
            val remainingDuration = (NOTE_PANE_TRANSITION_MS * detailProgress.coerceIn(0f, 1f))
                .toInt()
                .coerceAtLeast(1)
            animate(
                initialValue = detailProgress,
                targetValue = 0f,
                animationSpec = tween(
                    durationMillis = remainingDuration,
                    easing = FastOutSlowInEasing
                )
            ) { value, _ -> detailProgress = value }
            finishEditor()
        }
        val closeEditor: () -> Unit = {
            detailAnimationJob?.cancel()
            detailAnimationJob = navigationScope.launch {
                if (windowInfo.isMediumOrExpanded && editorFullscreen) {
                    editorFullscreen = false
                } else {
                    animateDetailClosed()
                }
                detailAnimationJob = null
            }
        }

        PredictiveBackHandler(enabled = editorOpen) { backEvents ->
            detailAnimationJob?.cancel()
            detailAnimationJob = null
            val collapseFullscreen = windowInfo.isMediumOrExpanded && editorFullscreen
            try {
                if (collapseFullscreen) {
                    fullscreenBackProgress = 0f
                    backEvents.collect { event ->
                        fullscreenBackProgress = event.progress.coerceIn(0f, 1f)
                    }
                    animate(
                        initialValue = fullscreenBackProgress,
                        targetValue = 1f,
                        animationSpec = tween(NOTE_PANE_TRANSITION_MS, easing = FastOutSlowInEasing)
                    ) { value, _ -> fullscreenBackProgress = value }
                    editorFullscreen = false
                    delay(NOTE_PANE_TRANSITION_MS.toLong() + 32L)
                    fullscreenBackProgress = 0f
                } else {
                    detailTransitioning = true
                    backEvents.collect { event ->
                        detailProgress = 1f - event.progress.coerceIn(0f, 1f)
                    }
                    animateDetailClosed()
                }
            } catch (exception: CancellationException) {
                if (collapseFullscreen) {
                    animate(
                        initialValue = fullscreenBackProgress,
                        targetValue = 0f,
                        animationSpec = tween(PREDICTIVE_BACK_CANCEL_ANIMATION_MS)
                    ) { value, _ -> fullscreenBackProgress = value }
                } else {
                    animate(
                        initialValue = detailProgress,
                        targetValue = 1f,
                        animationSpec = tween(PREDICTIVE_BACK_CANCEL_ANIMATION_MS)
                    ) { value, _ -> detailProgress = value }
                    detailTransitioning = false
                }
            }
        }

        val openNote: (NoteEntity) -> Unit = { preview ->
            detailAnimationJob?.cancel()
            detailAnimationJob = navigationScope.launch {
                val note = repository.note(preview.noteId) ?: return@launch
                if (editorOpen) {
                    selected = note
                    creating = false
                } else {
                    fullscreenBackProgress = 0f
                    editorFullscreen = false
                    selected = note
                    creating = false
                    detailProgress = 0f
                    detailTransitioning = true
                    animate(
                        initialValue = 0f,
                        targetValue = 1f,
                        animationSpec = tween(NOTE_PANE_TRANSITION_MS, easing = FastOutSlowInEasing)
                    ) { value, _ -> detailProgress = value }
                    detailTransitioning = false
                }
                detailAnimationJob = null
            }
        }
        val openNewNote: () -> Unit = {
            if (editorOpen) {
                selected = null
                creating = true
            } else {
                fullscreenBackProgress = 0f
                editorFullscreen = false
                selected = null
                creating = true
                detailProgress = 0f
                detailTransitioning = true
                detailAnimationJob?.cancel()
                detailAnimationJob = navigationScope.launch {
                    animate(
                        initialValue = 0f,
                        targetValue = 1f,
                        animationSpec = tween(NOTE_PANE_TRANSITION_MS, easing = FastOutSlowInEasing)
                    ) { value, _ -> detailProgress = value }
                    detailTransitioning = false
                    detailAnimationJob = null
                }
            }
        }
        val listPane: @Composable () -> Unit = {
            NoteListPage(
                notes = notes,
                folders = folders,
                conflicts = conflicts,
                onBack = onBack,
                onOpen = { note -> if (note.noteId in unopenableNoteIds) unopenableNotice = true else openNote(note) },
                unopenableNoteIds = unopenableNoteIds,
                onTogglePinned = { note ->
                    scope.launch {
                        repository.setPinned(note.noteId, !note.pinned)
                        runCatching { syncCloud() }
                    }
                },
                onMove = { movingNote = it },
                onDelete = { deletingNote = it },
                onNew = openNewNote,
                onOpenConflict = {
                    val conflict = conflicts.firstOrNull()
                    if (conflict != null) scope.launch {
                        selectedConflict = repository.captureConflict(conflict)
                    }
                },
                onImportDirectory = { directoryImport.launch(null) },
                onImportMarkdown = {
                    markdownImport.launch(arrayOf("text/markdown", "text/x-markdown", "text/plain", "application/octet-stream", "*/*"))
                },
                onImportZip = { zipImport.launch(arrayOf("application/zip", "application/x-zip-compressed")) },
                onExportZip = { zipExport.launch("watchrss-notes.zip") }
            )
        }
        val editorPane: @Composable (Boolean) -> Unit = { fullscreenLayerActive ->
            AnimatedContent(
                targetState = selected,
                contentKey = { it?.noteId ?: NEW_NOTE_CONTENT_KEY },
                transitionSpec = {
                    fadeIn(
                        animationSpec = tween(
                            durationMillis = NOTE_SWITCH_FADE_MS - NOTE_SWITCH_FADE_OUT_MS,
                            delayMillis = NOTE_SWITCH_FADE_OUT_MS
                        )
                    ) togetherWith fadeOut(
                        animationSpec = tween(durationMillis = NOTE_SWITCH_FADE_OUT_MS)
                    )
                },
                label = "note-content-switch"
            ) { renderedSelected ->
                val renderedNote = resolveEditorNote(renderedSelected, notes)
                NoteEditorPage(
                    note = renderedNote,
                    repository = repository,
                    scope = scope,
                    syncCloud = syncAfterNoteSave,
                    showFullscreenControl = windowInfo.isMediumOrExpanded,
                    fullscreen = fullscreenLayerActive,
                    onToggleFullscreen = { editorFullscreen = !editorFullscreen },
                    onBack = closeEditor,
                    onSaved = {
                        detailAnimationJob?.cancel()
                        detailAnimationJob = null
                        finishEditor()
                    }
                )
            }
        }

        if (!editorOpen) {
            listPane()
        } else if (detailTransitioning || detailProgress < 0.999f) {
            NoteDetailPaneTransition(
                windowInfo = windowInfo,
                progress = detailProgress,
                listPane = listPane,
                editorPane = { editorPane(false) }
            )
        } else if (windowInfo.isMediumOrExpanded) {
            AdaptiveReadingPane(
                windowInfo = windowInfo,
                fullscreen = editorFullscreen,
                predictiveBackProgress = 0f,
                fullscreenBackProgress = fullscreenBackProgress,
                startPane = listPane,
                readerPane = editorPane
            )
        } else {
            editorPane(true)
        }
    }
    selectedConflict?.let { capture ->
        NoteConflictDialog(
            conflict = capture.conflict,
            currentMarkdown = capture.note.markdown,
            onResolve = { markdown ->
                scope.launch {
                    runCatching { repository.resolveConflict(capture, markdown) }
                        .onSuccess { runCatching { syncCloud() }; selectedConflict = null }
                        .onFailure {
                            Toast.makeText(context, if (it.message == "notes_stale") "笔记已更新，请关闭冲突窗口后重新查看" else "解决冲突失败：${it.message}", Toast.LENGTH_LONG).show()
                        }
                }
            },
            onDismiss = { selectedConflict = null }
        )
    }
    movingNote?.let { note ->
        NoteMoveDialog(
            folders = folders,
            currentFolderId = note.folderId,
            onMove = { folderId ->
                movingNote = null
                scope.launch {
                    repository.move(note.noteId, folderId)
                    runCatching { syncCloud() }
                }
            },
            onDismiss = { movingNote = null }
        )
    }
    deletingNote?.let { note ->
        AlertDialog(
            onDismissRequest = { deletingNote = null },
            title = { Text("删除笔记？") },
            text = { Text("“${note.title}”会从手机和手表同步删除。") },
            confirmButton = {
                TextButton(onClick = {
                    deletingNote = null
                    scope.launch {
                        repository.delete(note.noteId)
                        runCatching { syncCloud() }
                    }
                }) { Text("删除", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = {
                TextButton(onClick = { deletingNote = null }) { Text("取消") }
            }
        )
    }
}

private fun Context.queryDisplayName(uri: android.net.Uri): String? = runCatching {
    contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
        if (!cursor.moveToFirst()) return@use null
        val index = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
        if (index >= 0) cursor.getString(index) else null
    }
}.getOrNull()?.takeIf { it.isNotBlank() }

@Composable
private fun NoteConflictDialog(
    conflict: NoteConflictEntity,
    currentMarkdown: String,
    onResolve: (String) -> Unit,
    onDismiss: () -> Unit
) {
    var merged by remember(conflict.conflictId, currentMarkdown) { mutableStateOf(currentMarkdown) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("笔记同步冲突") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("共同祖先", fontWeight = FontWeight.Bold)
                Text(conflict.baseMarkdown.take(500), color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text("本地版本", fontWeight = FontWeight.Bold)
                TextButton(onClick = { merged = currentMarkdown }) { Text("使用本地版本") }
                Text("远端版本（${conflict.remoteDeviceId}）", fontWeight = FontWeight.Bold)
                TextButton(onClick = { merged = conflict.remoteMarkdown }) { Text("使用远端版本") }
                OutlinedTextField(merged, { merged = it }, label = { Text("合并后的 Markdown") }, modifier = Modifier.fillMaxWidth())
            }
        },
        confirmButton = { TextButton(onClick = { onResolve(merged) }) { Text("保存合并") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("稍后处理") }
        }
    )
}

@Composable
private fun NoteDetailPaneTransition(
    windowInfo: AdaptiveWindowInfo,
    progress: Float,
    listPane: @Composable () -> Unit,
    editorPane: @Composable () -> Unit
) {
    BoxWithConstraints(
        modifier = Modifier
            .fillMaxSize()
            .clipToBounds()
    ) {
        val paneProgress = progress.coerceIn(0f, 1f)
        if (!windowInfo.isMediumOrExpanded) {
            Box(
                modifier = Modifier
                    .offset(x = -(maxWidth * 0.12f * paneProgress))
                    .fillMaxSize()
            ) {
                listPane()
            }
            Box(
                modifier = Modifier
                    .offset(x = maxWidth * (1f - paneProgress))
                    .fillMaxSize()
            ) {
                editorPane()
            }
            return@BoxWithConstraints
        }

        val horizontalPadding = if (windowInfo.isExpanded) 20.dp else 12.dp
        val spacing = if (windowInfo.isExpanded) 16.dp else 12.dp
        val targetStartPaneWidth = if (windowInfo.isExpanded) 384.dp else 320.dp
        val minEndPaneWidth = if (windowInfo.isExpanded) 420.dp else 320.dp
        val maxStartPaneWidth = (
            maxWidth - horizontalPadding * 2 - spacing - minEndPaneWidth
            ).coerceAtLeast(240.dp)
        val startPaneWidth = minOf(targetStartPaneWidth, maxStartPaneWidth)
        val endPaneWidth = (
            maxWidth - horizontalPadding * 2 - startPaneWidth - spacing
            ).coerceAtLeast(minEndPaneWidth)
        val endPaneX = horizontalPadding + startPaneWidth + spacing

        Box(
            modifier = Modifier
                .offset(x = lerpNotePaneDp(0.dp, horizontalPadding, paneProgress))
                .width(lerpNotePaneDp(maxWidth, startPaneWidth, paneProgress))
                .fillMaxHeight()
                .clipToBounds()
        ) {
            listPane()
        }
        Box(
            modifier = Modifier
                .offset(x = lerpNotePaneDp(maxWidth + spacing, endPaneX, paneProgress))
                .width(endPaneWidth)
                .fillMaxHeight()
                .clipToBounds()
        ) {
            editorPane()
        }
    }
}

private fun lerpNotePaneDp(start: androidx.compose.ui.unit.Dp, end: androidx.compose.ui.unit.Dp, progress: Float) =
    start + (end - start) * progress

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun NoteListPage(
    notes: List<NoteEntity>,
    folders: List<NoteFolderEntity>,
    conflicts: List<NoteConflictEntity>,
    onBack: () -> Unit,
    onOpen: (NoteEntity) -> Unit,
    onTogglePinned: (NoteEntity) -> Unit,
    onMove: (NoteEntity) -> Unit,
    onDelete: (NoteEntity) -> Unit,
    onNew: () -> Unit,
    onOpenConflict: () -> Unit,
    onImportDirectory: () -> Unit,
    onImportMarkdown: () -> Unit,
    onImportZip: () -> Unit,
    onExportZip: () -> Unit,
    unopenableNoteIds: Set<String> = emptySet()
) {
    Scaffold(
        topBar = {
            CenterAlignedTopAppBar(
                title = { Text("笔记") },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, "返回")
                    }
                },
                actions = {
                    if (conflicts.isNotEmpty()) {
                        TextButton(onClick = onOpenConflict) { Text("冲突 ${conflicts.size}") }
                    }
                    IconButton(onClick = onImportDirectory) {
                        Icon(Icons.Default.FolderOpen, "导入目录")
                    }
                    IconButton(onClick = onImportMarkdown) {
                        Icon(Icons.Default.Description, "导入 Markdown")
                    }
                    IconButton(onClick = onImportZip) {
                        Icon(Icons.Default.Archive, "导入 ZIP")
                    }
                    IconButton(onClick = onExportZip) {
                        Icon(Icons.Default.Save, "导出 ZIP")
                    }
                }
            )
        },
        floatingActionButton = {
            FloatingActionButton(onClick = onNew) {
                Icon(Icons.Default.Add, "新建笔记")
            }
        }
    ) { padding ->
        NoteList(
            notes = notes,
            folders = folders,
            unopenableNoteIds = unopenableNoteIds,
            onOpen = onOpen,
            onTogglePinned = onTogglePinned,
            onMove = onMove,
            onDelete = onDelete,
            modifier = Modifier.padding(padding)
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun NoteEditorPage(
    note: NoteEntity?,
    repository: NoteRepository,
    scope: CoroutineScope,
    syncCloud: suspend () -> Unit,
    showFullscreenControl: Boolean,
    fullscreen: Boolean,
    onToggleFullscreen: () -> Unit,
    onBack: () -> Unit,
    onSaved: () -> Unit
) {
    Scaffold(
        topBar = {
            CenterAlignedTopAppBar(
                title = { Text("编辑笔记") },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, "返回")
                    }
                },
                actions = {
                    if (showFullscreenControl) {
                        IconButton(onClick = onToggleFullscreen) {
                            Icon(
                                imageVector = if (fullscreen) Icons.Default.FullscreenExit else Icons.Default.Fullscreen,
                                contentDescription = if (fullscreen) "退出全屏" else "全屏"
                            )
                        }
                    }
                }
            )
        }
    ) { padding ->
        NoteEditor(
            note = note,
            repository = repository,
            onSaved = onSaved,
            scope = scope,
            syncCloud = syncCloud,
            modifier = Modifier.padding(padding)
        )
    }
}

@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
private fun NoteList(
    notes: List<NoteEntity>,
    folders: List<NoteFolderEntity>,
    unopenableNoteIds: Set<String>,
    onOpen: (NoteEntity) -> Unit,
    onTogglePinned: (NoteEntity) -> Unit,
    onMove: (NoteEntity) -> Unit,
    onDelete: (NoteEntity) -> Unit,
    modifier: Modifier = Modifier
) = LazyColumn(
    modifier = modifier
        .fillMaxSize()
        .padding(16.dp),
    verticalArrangement = Arrangement.spacedBy(12.dp)
) {
    items(notes, key = { it.noteId }) { note ->
        var menuExpanded by remember(note.noteId) { mutableStateOf(false) }
        val cardColors = CardDefaults.elevatedCardColors()
        ElevatedCard(
            modifier = Modifier
                .fillMaxWidth()
                .combinedClickable(
                    onClick = { onOpen(note) },
                    onLongClick = { menuExpanded = true }
                ),
            colors = cardColors
        ) {
            ListItem(
                colors = ListItemDefaults.colors(
                    containerColor = cardColors.containerColor
                ),
                headlineContent = {
                    Text(
                        text = note.title,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                },
                supportingContent = {
                    Column {
                        Text(
                            text = if (note.noteId in unopenableNoteIds) "本机无法打开" else note.plainText.take(100),
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis
                        )
                        val folderName = folders.firstOrNull { it.folderId == note.folderId }?.name
                        if (note.pinned || folderName != null) {
                            Text(
                                text = listOfNotNull(
                                    "已置顶".takeIf { note.pinned },
                                    folderName
                                ).joinToString(" · "),
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.primary
                            )
                        }
                    }
                },
                leadingContent = {
                    if (note.noteId in unopenableNoteIds) Icon(Icons.Default.Lock, contentDescription = "本机无法打开")
                    else Icon(Icons.Default.Description, contentDescription = null)
                },
                trailingContent = {
                    Box {
                        IconButton(onClick = { menuExpanded = true }) {
                            Icon(Icons.Default.MoreVert, contentDescription = "笔记操作")
                        }
                        DropdownMenu(
                            expanded = menuExpanded,
                            onDismissRequest = { menuExpanded = false }
                        ) {
                            DropdownMenuItem(
                                text = { Text(if (note.pinned) "取消置顶" else "置顶") },
                                onClick = {
                                    menuExpanded = false
                                    onTogglePinned(note)
                                }
                            )
                            DropdownMenuItem(
                                text = { Text("移动到…") },
                                leadingIcon = { Icon(Icons.Default.FolderOpen, contentDescription = null) },
                                onClick = {
                                    menuExpanded = false
                                    onMove(note)
                                }
                            )
                            DropdownMenuItem(
                                text = { Text("删除") },
                                leadingIcon = { Icon(Icons.Default.Delete, contentDescription = null) },
                                onClick = {
                                    menuExpanded = false
                                    onDelete(note)
                                }
                            )
                        }
                    }
                }
            )
        }
    }
}

@Composable
private fun NoteMoveDialog(
    folders: List<NoteFolderEntity>,
    currentFolderId: String?,
    onMove: (String?) -> Unit,
    onDismiss: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("移动笔记") },
        text = {
            Column(
                modifier = Modifier
                    .heightIn(max = 420.dp)
                    .verticalScroll(rememberScrollState())
            ) {
                TextButton(
                    enabled = currentFolderId != null,
                    onClick = { onMove(null) },
                    modifier = Modifier.fillMaxWidth()
                ) { Text(if (currentFolderId == null) "未分类（当前位置）" else "未分类") }
                folders.forEach { folder ->
                    TextButton(
                        enabled = folder.folderId != currentFolderId,
                        onClick = { onMove(folder.folderId) },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(if (folder.folderId == currentFolderId) "${folder.name}（当前位置）" else folder.name)
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("取消") } }
    )
}
