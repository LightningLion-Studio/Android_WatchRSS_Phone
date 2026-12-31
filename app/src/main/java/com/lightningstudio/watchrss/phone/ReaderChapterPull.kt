package com.lightningstudio.watchrss.phone

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.lightningstudio.watchrss.phone.data.book.ChapterLink
import com.lightningstudio.watchrss.phone.data.book.ReaderChapters
import com.lightningstudio.watchrss.phone.data.db.PhoneArticleEntity
import com.lightningstudio.watchrss.phone.data.repo.PhoneCompanionRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private fun LazyListState.atEdge(direction: ChapterDirection): Boolean {
    val layout = layoutInfo
    if (layout.totalItemsCount == 0 || layout.visibleItemsInfo.isEmpty()) return false
    return if (direction == ChapterDirection.Previous) !canScrollBackward && firstVisibleItemIndex == 0
    else !canScrollForward && layout.visibleItemsInfo.last().index == layout.totalItemsCount - 1
}

private data class ChapterNotice(val direction: ChapterDirection, val text: String)

@Composable
internal fun ReaderChapterLayer(
    article: PhoneArticleEntity,
    session: ReaderChapterSession,
    navigation: ReaderChapterNavigation,
    repository: PhoneCompanionRepository,
    initialChapters: ReaderChapters?,
    listState: LazyListState,
    enabled: Boolean,
    topInset: Dp,
    bottomInset: Dp,
    save: suspend () -> Boolean,
    content: @Composable () -> Unit
) {
    val scope = rememberCoroutineScope()
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val latestNavigation by rememberUpdatedState(navigation)
    val latestSave by rememberUpdatedState(save)
    val active by rememberUpdatedState(enabled)
    var links by remember { mutableStateOf(initialChapters) }
    var refresh by remember { mutableStateOf(0) }
    var pull by remember { mutableStateOf<ChapterPull?>(null) }
    var busy by remember { mutableStateOf<ChapterDirection?>(null) }
    var notice by remember { mutableStateOf<ChapterNotice?>(null) }
    var resumed by remember { mutableStateOf(lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) }

    DisposableEffect(session, lifecycle) {
        val observer = LifecycleEventObserver { _, _ ->
            resumed = lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
            if (!resumed) {
                session.job?.cancel()
                links = null
                pull = null
                notice = null
            }
        }
        lifecycle.addObserver(observer)
        onDispose {
            lifecycle.removeObserver(observer)
            session.job?.cancel()
        }
    }
    LaunchedEffect(refresh, resumed) {
        if (!resumed || !session.current() || (refresh == 0 && links != null)) return@LaunchedEffect
        links = try {
            repository.readerChapters(article)
        } catch (cancel: CancellationException) { throw cancel }
        catch (_: Exception) { ReaderChapters.Unavailable }
    }
    LaunchedEffect(notice) {
        if (notice != null) {
            delay(2200)
            notice = null
        }
    }

    fun release(direction: ChapterDirection) {
        val target = direction.destination(links ?: return)
        if (target !is ChapterLink.Target) {
            notice = ChapterNotice(direction, target.caption(direction, armed = false))
            refresh++
            return
        }
        if (session.job?.isActive == true || !active || !resumed) return
        busy = direction
        val viewport = listState.layoutInfo.viewportSize
        session.job = scope.launch {
            try {
                val error = openReaderChapter(article, direction, target, repository, latestNavigation,
                    currentReader = {
                        active && resumed && session.current() && listState.layoutInfo.viewportSize == viewport &&
                            listState.atEdge(direction)
                    }, save = latestSave)
                if (error != null) {
                    notice = ChapterNotice(direction, error)
                    refresh++
                }
            } catch (cancel: CancellationException) { throw cancel }
            catch (_: Exception) {
                notice = ChapterNotice(direction, CHAPTER_LOAD_FAILED)
                refresh++
            } finally { busy = null }
        }
    }

    // Observe the original touch before the list. Do not take over a scroll arriving at
    // an edge, a fling, an auto-scroll, or a gesture claimed by another pointer.
    val ready = enabled && resumed && busy == null && links != null
    val input = if (!ready) Modifier else Modifier.testTag("readerChapterReady").pointerInput(listState, links) {
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
            if (down.isConsumed || down.type != PointerType.Touch || listState.isScrollInProgress ||
                !session.current()) return@awaitEachGesture
            val top = listState.atEdge(ChapterDirection.Previous)
            val bottom = listState.atEdge(ChapterDirection.Next)
            if (!top && !bottom) return@awaitEachGesture
            val viewport = size
            val gesture = ReaderChapterGesture(viewport.height / density, top, bottom)
            notice = null
            try {
                while (!gesture.finished) {
                    val event = awaitPointerEvent(PointerEventPass.Initial)
                    val change = event.changes.singleOrNull() ?: break
                    if (change.isConsumed || change.id != down.id || size != viewport || !resumed || !active) break
                    val dx = (change.position.x - down.position.x) / density
                    val dy = (change.position.y - down.position.y) / density
                    if (!change.pressed) {
                        if (pull != null && event.type == PointerEventType.Release) {
                            change.consume()
                            val direction = gesture.release(dx, dy)
                            if (direction != null && listState.atEdge(direction)) release(direction)
                        }
                        break
                    }
                    val step = gesture.move(dx, dy) ?: continue
                    if (!listState.atEdge(step.direction)) break
                    change.consume()
                    pull = step
                }
            } finally { pull = null }
        }
    }

    Box(Modifier.fillMaxSize().then(input)) {
        content()
        val direction = pull?.direction ?: busy ?: notice?.direction ?: return@Box
        val previous = direction == ChapterDirection.Previous
        val destination = direction.destination(links ?: return@Box)
        val drag = pull
        val offset = drag?.offsetDp?.dp ?: 0.dp
        val armed = drag?.armed == true && destination is ChapterLink.Target
        val message = notice?.text ?: if (busy != null) {
            if (previous) "正在加载上一章" else "正在加载下一章"
        } else destination.caption(direction, armed)
        Surface(
            modifier = Modifier.align(if (previous) Alignment.TopCenter else Alignment.BottomCenter)
                .padding(horizontal = 20.dp)
                .offset(y = if (previous) topInset + offset else -bottomInset - offset)
                .widthIn(max = 320.dp)
                .testTag("readerChapterPull"),
            shape = MaterialTheme.shapes.large,
            color = if (armed) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainerHigh,
            tonalElevation = 3.dp
        ) {
            Column(
                modifier = Modifier.padding(horizontal = 20.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Text(message, style = MaterialTheme.typography.labelLarge)
                if (destination is ChapterLink.Target && notice == null) {
                    if (destination.title.isNotBlank()) Text(destination.title, maxLines = 1,
                        overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall)
                    if (drag != null) LinearProgressIndicator(progress = { drag.progress }, modifier = Modifier.width(96.dp))
                    else LinearProgressIndicator(modifier = Modifier.width(96.dp))
                }
            }
        }
    }
}

private fun ChapterLink.caption(direction: ChapterDirection, armed: Boolean): String {
    val previous = direction == ChapterDirection.Previous
    return when (this) {
        ChapterLink.End -> if (previous) "已是第一章" else "已是最后一章"
        ChapterLink.Missing -> CHAPTER_CHANGED
        is ChapterLink.Target -> if (previous) {
            if (armed) "松开返回上一章" else "继续下拉，返回上一章"
        } else {
            if (armed) "松开阅读下一章" else "继续上滑，阅读下一章"
        }
    }
}
