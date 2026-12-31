package com.lightningstudio.watchrss.phone

import com.lightningstudio.watchrss.phone.data.book.ReaderChapters
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt

internal enum class ChapterDirection {
    Previous, Next;

    fun destination(chapters: ReaderChapters) = if (this == Previous) chapters.previous else chapters.next
}

internal data class ChapterPull(
    val direction: ChapterDirection,
    val progress: Float,
    val offsetDp: Float,
    val armed: Boolean
)

/** One contact, in dp from its original DOWN. Reaching an edge mid-scroll never starts a pull. */
internal class ReaderChapterGesture(
    viewportDp: Float,
    private val atTop: Boolean,
    private val atBottom: Boolean
) {
    val threshold = (viewportDp * .11f).coerceIn(56f, 96f).roundToInt()
    private var direction: ChapterDirection? = null
    private var armed = false
    var finished = false
        private set

    fun move(dx: Float, dy: Float): ChapterPull? {
        if (finished) return null
        val x = abs(dx)
        val y = abs(dy)
        if (direction == null) {
            if (max(x, y) < 10f) return null
            if (x >= y * .7f || (dy > 0 && !atTop) || (dy < 0 && !atBottom)) return cancel()
            direction = if (dy > 0) ChapterDirection.Previous else ChapterDirection.Next
        } else if (x > 48f && x > y) return cancel()
        val previous = direction == ChapterDirection.Previous
        val distance = (if (previous) dy else -dy).coerceAtLeast(0f)
        armed = distance >= threshold || (armed && distance >= threshold - 8)
        val progress = (distance / threshold).coerceAtMost(1f)
        val limit = threshold * .5f
        val offset = if (previous) 64f * progress else limit * (1f - 1f / (1f + .55f * distance / limit))
        return ChapterPull(requireNotNull(direction), progress, offset, armed)
    }

    fun release(dx: Float, dy: Float): ChapterDirection? {
        // Do not arm for the first time on UP. The user must see an armed drag first.
        val accepted = armed && move(dx, dy)?.armed == true
        finished = true
        return direction.takeIf { accepted }
    }

    private fun cancel(): Nothing? {
        finished = true
        return null
    }
}
