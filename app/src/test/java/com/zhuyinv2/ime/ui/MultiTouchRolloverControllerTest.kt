package com.zhuyinv2.ime.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MultiTouchRolloverControllerTest {

    @Test
    fun secondFingerDownEarlyCommitsFirstKeyWithoutDoubleFireOnLift() {
        val controller = MultiTouchRolloverController()
        val committed = mutableListOf<String>()
        val releasedVisuals = mutableListOf<String>()

        // Finger 1 (persistent PointerId = 101L) lands on key A
        val accepted1 = controller.onPointerDown(
            pointerId = 101L,
            keyId = "key_A",
            x = 42f,
            y = 30f,
            timeMs = 1000L,
            rolloverEligible = true,
            onEarlyCommit = { sx, sy -> committed.add("A@${sx.toInt()},${sy.toInt()}") },
            onReleaseVisual = { releasedVisuals.add("A") },
        )
        assertTrue(accepted1)
        assertTrue(committed.isEmpty())

        // Calm micro-settle during stable contact window (t = 1030ms -> delta 30ms)
        controller.onPointerMove(101L, 44f, 31f, 1030L)
        // Late lift drift (t = 1120ms -> delta 120ms, outside stable window) must be ignored
        controller.onPointerMove(101L, 78f, 65f, 1120L)

        // While Finger 1 is STILL held down, Finger 2 (PointerId = 202L) lands on key B!
        val accepted2 = controller.onPointerDown(
            pointerId = 202L,
            keyId = "key_B",
            x = 50f,
            y = 28f,
            timeMs = 1130L,
            rolloverEligible = true,
            onEarlyCommit = { sx, sy -> committed.add("B@${sx.toInt()},${sy.toInt()}") },
            onReleaseVisual = { releasedVisuals.add("B") },
        )
        assertTrue(accepted2)
        // Key A MUST be early-committed IMMEDIATELY with its frozen stable coordinates (44, 31)
        assertEquals(listOf("A@44,31"), committed)
        assertEquals(listOf("A"), releasedVisuals)
        assertTrue(controller.isCommittedEarly(101L))

        // Later, Finger 1 lifts -> MUST return ALREADY_COMMITTED so it NEVER double-fires!
        val up1 = controller.onPointerUp(101L, cancelledByPalm = false, withinHysteresis = true)
        assertEquals(PointerResolution.ALREADY_COMMITTED, up1.resolution)
        assertEquals(1, committed.size)

        // Finger 2 lifts normally -> COMMIT_NOW
        val up2 = controller.onPointerUp(202L, cancelledByPalm = false, withinHysteresis = true)
        assertEquals(PointerResolution.COMMIT_NOW, up2.resolution)
        assertEquals(50f, up2.stableX, 0.01f)
        assertEquals(28f, up2.stableY, 0.01f)
        assertEquals(0, controller.activeCount())
    }

    @Test
    fun outOfOrderPointerReleasesTrackStrictlyByPersistentPointerId() {
        val controller = MultiTouchRolloverController()
        val earlyCommits = mutableListOf<String>()

        controller.onPointerDown(
            pointerId = 500L,
            keyId = "k1",
            x = 20f,
            y = 20f,
            timeMs = 100L,
            onEarlyCommit = { _, _ -> earlyCommits.add("k1") },
        )
        controller.onPointerDown(
            pointerId = 501L,
            keyId = "k2",
            x = 30f,
            y = 30f,
            timeMs = 140L,
            onEarlyCommit = { _, _ -> earlyCommits.add("k2") },
        )
        assertEquals(listOf("k1"), earlyCommits)

        // Finger 2 (501L) lifts BEFORE Finger 1 (500L)
        val up2 = controller.onPointerUp(501L)
        assertEquals(PointerResolution.COMMIT_NOW, up2.resolution)
        assertEquals(30f, up2.stableX, 0.01f)

        // Finger 1 (500L) lifts afterward — still tracked accurately as ALREADY_COMMITTED
        val up1 = controller.onPointerUp(500L)
        assertEquals(PointerResolution.ALREADY_COMMITTED, up1.resolution)
        assertEquals(0, controller.activeCount())
    }

    @Test
    fun abnormalLargeAreaPalmAndSystemCancelAreRejectedWithoutGhostKeys() {
        val controller = MultiTouchRolloverController(defaultMaxThumbMajorPx = 100f)
        var committed = false

        // Oversized palm contact (145px > 100px) rejected immediately on down
        val acceptedPalm = controller.onPointerDown(
            pointerId = 10L,
            keyId = "palm",
            x = 40f,
            y = 40f,
            timeMs = 500L,
            touchMajorPx = 145f,
            onEarlyCommit = { _, _ -> committed = true },
        )
        assertFalse(acceptedPalm)
        assertEquals(0, controller.activeCount())
        assertFalse(committed)

        // Normal contact later canceled by Android 12+/13+ system FLAG_CANCELED palm rejection
        assertTrue(
            controller.onPointerDown(
                pointerId = 11L,
                keyId = "ghost",
                x = 40f,
                y = 40f,
                timeMs = 600L,
                touchMajorPx = 42f,
            )
        )
        val up = controller.onPointerUp(11L, cancelledByPalm = true, withinHysteresis = true)
        assertEquals(PointerResolution.CANCELLED_BY_PALM, up.resolution)
        assertEquals(0, controller.activeCount())
    }

    @Test
    fun consumedSwipeOrLongPressGestureSuppressesRolloverAndLiftCommit() {
        val controller = MultiTouchRolloverController()
        var earlyFired = false

        controller.onPointerDown(
            pointerId = 77L,
            keyId = "swipeKey",
            x = 50f,
            y = 50f,
            timeMs = 200L,
            onEarlyCommit = { _, _ -> earlyFired = true },
        )
        controller.markGestureConsumed(77L)

        // Second finger landing must NOT early-commit a swipe/long-press consumed finger
        controller.onPointerDown(
            pointerId = 78L,
            keyId = "nextKey",
            x = 50f,
            y = 50f,
            timeMs = 260L,
        )
        assertFalse(earlyFired)

        val up = controller.onPointerUp(77L)
        assertEquals(PointerResolution.CANCELLED_SLIP_OR_GESTURE, up.resolution)
    }
}
