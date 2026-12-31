package com.lightningstudio.watchrss.phone

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ReaderChapterGestureTest {
    private fun both(heightDp: Float = 800f) = ReaderChapterGesture(heightDp, atTop = true, atBottom = true)

    @Test fun thresholdIsElevenPercentOfLogicalViewportWithBounds() {
        assertEquals(56, both(320f).threshold)
        assertEquals(79, both(720f).threshold)
        assertEquals(88, both().threshold)
        assertEquals(96, both(1280f).threshold)
    }

    @Test fun hintTracksFingerAndBottomResistanceIsBounded() {
        val drag = both()
        assertNull(drag.move(0f, -9.9f))
        val half = requireNotNull(drag.move(0f, -44f))
        assertEquals(ChapterDirection.Next, half.direction)
        assertEquals(.5f, half.progress, .001f)
        assertTrue(half.offsetDp > 0f && half.offsetDp < 44f)
        val full = requireNotNull(drag.move(0f, -880f))
        assertTrue(full.offsetDp > half.offsetDp && full.offsetDp < 44f)
        assertEquals(1f, full.progress, 0f)
        assertEquals(32f, both().move(0f, 44f)!!.offsetDp, .001f)
        assertEquals(64f, both().move(0f, 880f)!!.offsetDp, .001f)
    }

    @Test fun reversalDisarmsAfterEightDpAndRequiresANewCrossing() {
        for (sign in listOf(-1f, 1f)) {
            val drag = both()
            assertFalse(drag.move(0f, sign * 87f)!!.armed)
            assertTrue(drag.move(0f, sign * 88f)!!.armed)
            assertTrue(drag.move(0f, sign * 80f)!!.armed)
            assertFalse(drag.move(0f, sign * 79f)!!.armed)
            assertFalse(drag.move(0f, sign * 87f)!!.armed)
            assertNull(drag.release(0f, sign * 87f))
        }
    }

    @Test fun onlyOneReleaseMayTurnAndOnlyAfterVisibleArming() {
        assertNull(both().release(0f, -180f))
        val tooShort = both()
        tooShort.move(0f, 30f)
        assertNull(tooShort.release(0f, 150f))
        val reversed = both()
        reversed.move(0f, 150f)
        assertNull(reversed.release(0f, 75f))
        val next = both()
        next.move(0f, -100f)
        assertEquals(ChapterDirection.Next, next.release(0f, -81f))
        assertNull(next.release(0f, -120f))
        assertNull(next.move(0f, -120f))
        val previous = both()
        previous.move(0f, 100f)
        assertEquals(ChapterDirection.Previous, previous.release(0f, 81f))
    }

    @Test fun aSingleStrokeCannotSwitchDirectionOrClaimAnotherEdge() {
        val shortChapter = both()
        shortChapter.move(0f, -100f)
        val reversed = shortChapter.move(0f, 140f)!!
        assertEquals(ChapterDirection.Next, reversed.direction)
        assertEquals(0f, reversed.progress, 0f)
        assertNull(shortChapter.release(0f, 140f))
        for (atTop in listOf(true, false)) {
            val drag = ReaderChapterGesture(800f, atTop, !atTop)
            val sign = if (atTop) 1f else -1f
            assertNull(drag.move(0f, -20f * sign))
            assertNull(drag.move(0f, 150f * sign))
            assertNull(drag.release(0f, 150f * sign))
        }
        assertNull(ReaderChapterGesture(800f, false, false).move(0f, -140f))
    }

    @Test fun horizontalIntentRejectsTheWholeStrokeEvenAfterArming() {
        val diagonal = both()
        assertNull(diagonal.move(14f, 20f))
        assertTrue(diagonal.finished)
        assertNull(diagonal.move(14f, 180f))
        val sideways = both()
        assertTrue(sideways.move(0f, -110f)!!.armed)
        assertNull(sideways.move(120f, -110f))
        assertNull(sideways.release(0f, -110f))
    }
}
