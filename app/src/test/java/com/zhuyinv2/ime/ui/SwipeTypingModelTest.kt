package com.zhuyinv2.ime.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SwipeTypingModelTest {

    // 3x3 grid of 100x100 keys, 10px gaps. Centres at 50/160/270.
    private fun grid(): List<GlideCell> =
        (0 until 3).flatMap { row ->
            (0 until 3).map { col ->
                GlideCell(
                    keyId = "k$row$col",
                    left = col * 110f,
                    top = row * 110f,
                    right = col * 110f + 100f,
                    bottom = row * 110f + 100f,
                )
            }
        }

    private fun tracker() = GlideTracker(grid(), "k00", 50f, 50f)

    @Test
    fun shallowGrazeDoesNotAddNeighbour() {
        val t = tracker()
        // 20% into the right neighbour (< 35%): no glide, tap preserved.
        assertFalse(t.onMove(110f + 20f, 50f))
        assertFalse(t.isGlide)
        assertEquals(listOf("k00"), t.sequenceSnapshot())
    }

    @Test
    fun deepEntryAddsNeighbourInOrder() {
        val t = tracker()
        assertTrue(t.onMove(110f + 36f, 50f)) // 36% into k01
        assertTrue(t.isGlide)
        assertTrue(t.onMove(220f + 40f, 50f)) // into k02
        assertTrue(t.onMove(270f, 110f + 40f)) // down into k12
        assertEquals(listOf("k00", "k01", "k02", "k12"), t.sequenceSnapshot())
    }

    @Test
    fun slowCreepJudgedFromEntryEdge() {
        val t = tracker()
        // Creep in 5px steps from the left edge of k01, y at centre:
        // must not trigger until 35px in, despite being centred vertically.
        var x = 112f
        while (x < 110f + 35f) {
            assertFalse("x=$x", t.onMove(x, 50f))
            x += 5f
        }
        assertTrue(t.onMove(110f + 36f, 50f))
    }

    @Test
    fun cornerClipDoesNotAdd() {
        val t = tracker()
        // Diagonal into k11 corner, shallow on both axes.
        assertFalse(t.onMove(110f + 20f, 110f + 20f))
        assertFalse(t.isGlide)
        // Deep on both axes adds it.
        assertTrue(t.onMove(110f + 40f, 110f + 40f))
    }

    @Test
    fun duplicatesCollapsedRevisitKept() {
        val t = tracker()
        t.onMove(160f, 50f)
        t.onMove(170f, 50f) // still k01
        t.onMove(50f, 50f) // back deep into k00
        assertEquals(listOf("k00", "k01", "k00"), t.sequenceSnapshot())
    }

    @Test
    fun gapTravelAddsNothing() {
        val t = tracker()
        assertFalse(t.onMove(105f, 50f)) // in the gap
        assertFalse(t.isGlide)
    }

    @Test
    fun clearDropsPath() {
        val t = tracker()
        t.onMove(160f, 50f)
        t.clear()
        assertEquals(emptyList<String>(), t.sequenceSnapshot())
        assertFalse(t.isGlide)
    }

    @Test
    fun flickArbitration() {
        // Short flick released promptly, no glide: fires.
        assertTrue(
            GlideGestureArbitrator.shouldFirePendingFlick(
                glideActivated = false, flickPending = true,
                downTimeMs = 0L, upTimeMs = 200L,
            )
        )
        // Glide activated: flick must not fire.
        assertFalse(
            GlideGestureArbitrator.shouldFirePendingFlick(
                glideActivated = true, flickPending = true,
                downTimeMs = 0L, upTimeMs = 200L,
            )
        )
        // Held too long: not a flick any more.
        assertFalse(
            GlideGestureArbitrator.shouldFirePendingFlick(
                glideActivated = false, flickPending = true,
                downTimeMs = 0L, upTimeMs = 900L,
            )
        )
    }

    @Test
    fun longPressArbitration() {
        assertTrue(
            GlideGestureArbitrator.shouldFireLongPress(
                glideActivated = false, movedPx = 5.0, alreadyFired = false,
            )
        )
        assertFalse(
            GlideGestureArbitrator.shouldFireLongPress(
                glideActivated = true, movedPx = 5.0, alreadyFired = false,
            )
        )
        assertFalse(
            GlideGestureArbitrator.shouldFireLongPress(
                glideActivated = false, movedPx = 60.0, alreadyFired = false,
            )
        )
    }
}
