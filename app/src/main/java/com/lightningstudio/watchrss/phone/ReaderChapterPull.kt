package com.lightningstudio.watchrss.phone

import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.rememberTextMeasurer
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
import kotlin.math.pow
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
    bottomInset: () -> Dp,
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
    // How far the page has moved aside, 0..1. Read only while placing and drawing.
    var opened by remember { mutableFloatStateOf(0f) }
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
                    val target = step.direction.destination(links ?: break) is ChapterLink.Target
                    opened = chapterOpening(step.progress, target)
                    pull = step
                }
            } finally { pull = null }
        }
    }

    // Leave the progress out, so that a drag does not recompose the text on every move.
    val cue by remember {
        derivedStateOf {
            val drag = pull
            val direction = drag?.direction ?: busy ?: notice?.direction
            val destination = links?.let { direction?.destination(it) }
            if (direction == null || destination == null) null else {
                val target = destination as? ChapterLink.Target
                val armed = drag?.armed == true && target != null
                val loading = drag == null && busy != null
                val warning = notice?.text
                ChapterCue(
                    direction = direction,
                    message = warning ?: if (loading) {
                        if (direction == ChapterDirection.Previous) "正在加载上一章" else "正在加载下一章"
                    } else destination.caption(direction, armed),
                    title = target?.title.orEmpty().takeIf { warning == null && it.isNotBlank() },
                    mark = when {
                        target == null || warning != null -> ChapterMark.None
                        loading -> ChapterMark.Loading
                        armed -> ChapterMark.Armed
                        else -> ChapterMark.Pulling
                    }
                )
            }
        }
    }
    // Keep the last cue while the page closes over it.
    var lastCue by remember { mutableStateOf<ChapterCue?>(null) }
    val dragging = pull != null
    val held = remember(listState) {
        derivedStateOf { cue?.let { if (listState.atEdge(it.direction)) chapterOpening(1f, it.mark != ChapterMark.None) else 0f } ?: 0f }
    }.value
    LaunchedEffect(cue) { cue?.let { lastCue = it } }
    LaunchedEffect(dragging, held) {
        if (dragging) return@LaunchedEffect
        if (opened != held) animate(opened, held, animationSpec = tween(220, easing = FastOutSlowInEasing)) { value, _ -> opened = value }
        if (cue == null) lastCue = null
    }

    val shown = cue ?: lastCue
    val previous = shown?.direction == ChapterDirection.Previous
    var cueHeight by remember { mutableIntStateOf(0) }
    Box(Modifier.fillMaxSize().then(input)) {
        // The page itself yields the room. The cue never covers the text.
        Box(Modifier.fillMaxSize().graphicsLayer {
            val lift = maxOf(56.dp.toPx(), cueHeight + 8.dp.toPx()) * opened
            translationY = if (shown == null) 0f else if (previous) lift else -lift
        }) { content() }
        if (shown == null) return@Box
        ChapterCueRow(shown, progress = { pull?.progress ?: chapterProgress(opened) }, Modifier.align(Alignment.TopCenter)
            .onSizeChanged { cueHeight = it.height }
            .graphicsLayer {
                val layout = listState.layoutInfo
                val lift = maxOf(56.dp.toPx(), size.height + 8.dp.toPx()) * opened
                // The room lies between the chrome and the nearest line of text.
                // The list ends in a blank item, whose top is the end of the text.
                val room = if (previous) {
                    (layout.visibleItemsInfo.firstOrNull()?.offset ?: 0) - layout.viewportStartOffset + lift - topInset.toPx()
                } else {
                    layout.viewportSize.height - bottomInset().toPx() + lift -
                        ((layout.visibleItemsInfo.lastOrNull()?.offset ?: 0) - layout.viewportStartOffset)
                }
                val margin = ((room - size.height) / 2).coerceIn(12.dp.toPx(), 40.dp.toPx())
                translationY = if (previous) topInset.toPx() + margin
                    else layout.viewportSize.height - bottomInset().toPx() - margin - size.height
                val clear = room - margin - size.height
                alpha = ((clear + 6.dp.toPx()) / 14.dp.toPx()).coerceIn(0f, 1f) * (opened * 4f).coerceAtMost(1f)
            })
    }
}

private enum class ChapterMark { None, Pulling, Armed, Loading }

private data class ChapterCue(
    val direction: ChapterDirection,
    val message: String,
    val title: String?,
    val mark: ChapterMark
)

/** Follow the finger closely at first, then resist. Without a destination the page yields less. */
private fun chapterOpening(progress: Float, target: Boolean) =
    (1f - (1f - progress.coerceIn(0f, 1f)).pow(1.4f)) * if (target) 1f else .75f

private fun chapterProgress(opening: Float) = 1f - (1f - opening.coerceIn(0f, 1f)).pow(1f / 1.4f)

/** Set directly on the reader background, in the colors of the active reading theme. */
@Composable
private fun ChapterCueRow(cue: ChapterCue, progress: () -> Float, modifier: Modifier) {
    // The reader provides these from its background and body text, not from the system theme.
    val ink = MaterialTheme.colorScheme.onSurface
    val accent = MaterialTheme.colorScheme.primary
    val label = MaterialTheme.typography.labelLarge
    // "松开" and "继续" differ in length. Reserve the longer one, so that the row stays in place.
    val measurer = rememberTextMeasurer()
    val density = LocalDensity.current
    val steady = if (cue.mark == ChapterMark.None) 0.dp else remember(measurer, label, density, cue.direction) {
        val longest = if (cue.direction == ChapterDirection.Previous) "继续下拉，返回上一章" else "继续上滑，阅读下一章"
        with(density) { measurer.measure(longest, label, maxLines = 1).size.width.toDp() }
    }
    Row(
        modifier = modifier
            .testTag("readerChapterPull")
            .padding(horizontal = 20.dp)
            .widthIn(max = 320.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        when (cue.mark) {
            ChapterMark.None -> Unit
            ChapterMark.Loading -> CircularProgressIndicator(Modifier.size(28.dp).padding(1.dp), color = accent, strokeWidth = 2.dp)
            else -> ChapterRing(cue.direction == ChapterDirection.Previous, cue.mark == ChapterMark.Armed, progress, ink, accent)
        }
        Column(Modifier.weight(1f, fill = false).widthIn(min = steady)) {
            Text(cue.message, color = ink, style = label)
            if (cue.title != null) Text(cue.title, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1,
                overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall)
        }
    }
}

/** The ring closes with the drag and fills once a release would turn the chapter. */
@Composable
private fun ChapterRing(previous: Boolean, armed: Boolean, progress: () -> Float, ink: Color, accent: Color) {
    val fill by animateFloatAsState(if (armed) 1f else 0f, tween(140), label = "chapterArmed")
    val onAccent = MaterialTheme.colorScheme.onPrimary
    Canvas(Modifier.size(28.dp).semantics {
        progressBarRangeInfo = ProgressBarRangeInfo(progress(), 0f..1f)
    }) {
        val line = 2.dp.toPx()
        val radius = (size.minDimension - line) / 2
        drawCircle(ink.copy(alpha = .18f), radius, style = Stroke(line))
        drawArc(accent, -90f, 360f * progress(), useCenter = false, topLeft = center - Offset(radius, radius),
            size = Size(radius * 2, radius * 2), style = Stroke(line, cap = StrokeCap.Round))
        if (fill > 0f) drawCircle(accent.copy(alpha = fill), (radius + line / 2) * (.6f + .4f * fill))
        // Point the way the finger moves.
        val wide = 4.5.dp.toPx()
        val tall = if (previous) 2.25.dp.toPx() else -2.25.dp.toPx()
        val chevron = Path().apply {
            moveTo(center.x - wide, center.y - tall)
            lineTo(center.x, center.y + tall)
            lineTo(center.x + wide, center.y - tall)
        }
        drawPath(chevron, lerp(ink, onAccent, fill), style = Stroke(line, cap = StrokeCap.Round, join = StrokeJoin.Round))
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
