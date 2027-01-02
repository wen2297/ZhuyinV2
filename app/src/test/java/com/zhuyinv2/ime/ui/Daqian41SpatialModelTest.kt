package com.zhuyinv2.ime.ui

import com.zhuyinv2.ime.bridge.BopomofoSymbols
import com.zhuyinv2.ime.bridge.Daqian41Layout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class Daqian41SpatialModelTest {

    @Test
    fun sucCenterQuarterStrictlyPreventsLmHijacking() {
        val w = 100f
        val h = 120f
        // Center (50, 60) and inner quarter (26..74, 31..89) are inside 25% SUC
        assertTrue(Daqian41SpatialModel.isInsideSuc(50f, 60f, w, h))
        assertTrue(Daqian41SpatialModel.isInsideSuc(26f, 31f, w, h))
        assertTrue(Daqian41SpatialModel.isInsideSuc(74f, 89f, w, h))

        // Outside center quarter
        assertFalse(Daqian41SpatialModel.isInsideSuc(10f, 60f, w, h))
        assertFalse(Daqian41SpatialModel.isInsideSuc(50f, 15f, w, h))

        // Touch inside 25% SUC on Row 2 col 9 ('ㄣ') MUST return ExactSuc even if edge neighbors exist
        val enSymId = BopomofoSymbols.symbolIndex('ㄣ')
        val res = Daqian41SpatialModel.resolvePhoneticTouch(
            row = 1,
            col = 9,
            rawX = 52f,
            rawY = 62f,
            keyWidth = w,
            keyHeight = h,
            dimmingMask = BopomofoSymbols.ALL_MASK,
            validTonesMask = 0x1F,
            expectingTone = false,
        )
        assertTrue("Expected ExactSuc inside 25% center, got $res", res is Spatial41Resolution.ExactSuc)
        assertEquals(enSymId, (res as Spatial41Resolution.ExactSuc).symId)
    }

    @Test
    fun neighborKeyFilteringRestrictsEveryKeyToImmediatePhysicalNeighbors() {
        // Every interior key has 4..7 immediate physical neighbors; corners have 3..4.
        for (r in 0 until 4) {
            val cols = Daqian41Layout.ALL_ROWS[r].size
            for (c in 0 until cols) {
                val nbrs = Daqian41SpatialModel.physicalNeighbors(r, c)
                assertTrue("Key ($r,$c) should have >= 3 neighbors, got ${nbrs.size}", nbrs.size >= 3)
                assertTrue("Key ($r,$c) should have <= 7 neighbors, got ${nbrs.size}", nbrs.size <= 7)
                // No neighbor may be more than 1 row away
                for (n in nbrs) {
                    assertTrue(kotlin.math.abs(n.row - r) <= 1)
                }
            }
        }

        // Touching upper-left edge of 'ㄣ' (row 1, col 9) outside SUC emits SpatialDistribution
        // containing ONLY immediate neighbors (e.g. 'ㄢ', 'ㄟ', 'ㄤ') — NEVER distant keys like 'ㄅ'!
        // (ㄦ moved to the bottom row 2027-01-02, so it is no longer a row-1 neighbor.)
        val boSymId = BopomofoSymbols.symbolIndex('ㄅ')
        val anSymId = BopomofoSymbols.symbolIndex('ㄢ')
        val enSymId = BopomofoSymbols.symbolIndex('ㄣ')
        val res = Daqian41SpatialModel.resolvePhoneticTouch(
            row = 1,
            col = 9,
            rawX = 20f,
            rawY = 12f,
            keyWidth = 100f,
            keyHeight = 120f,
            dimmingMask = BopomofoSymbols.ALL_MASK,
            validTonesMask = 0x1F,
            expectingTone = false,
        )
        assertTrue("Expected SpatialDistribution on off-center touch, got $res", res is Spatial41Resolution.SpatialDistribution)
        val dist = res as Spatial41Resolution.SpatialDistribution
        assertTrue(dist.count in 2..4)
        assertEquals(enSymId, dist.symIds[0])
        val emitted = (0 until dist.count).map { dist.symIds[it] }.toSet()
        assertTrue("Physical neighbor ㄢ must be in spatial distribution: $emitted", anSymId in emitted)
        assertFalse("Distant key ㄅ must NEVER appear in neighbor-filtered set", boSymId in emitted)
    }

    @Test
    fun expectingToneInvisiblyExpandsRow1ToneKeysIntoIllegalRow2TopRim() {
        // Row 1 col 2 is tone 'ˇ' (toneId=3); Row 2 col 2 is 'ㄍ' directly beneath it.
        // After typing a final, 'ㄍ' is phonologically illegal and expectingTone == true.
        val illegalMask = 0L
        val res = Daqian41SpatialModel.resolvePhoneticTouch(
            row = 1,
            col = 2,
            rawX = 50f,
            rawY = 8f, // top 7% rim beneath 'ˇ' (outside 25% SUC)
            keyWidth = 100f,
            keyHeight = 120f,
            dimmingMask = illegalMask,
            validTonesMask = 1 shl (3 - 1), // tone 3 legal
            expectingTone = true,
        )
        assertTrue("Expected RedirectTone(3), got $res", res is Spatial41Resolution.RedirectTone)
        assertEquals(3, (res as Spatial41Resolution.RedirectTone).toneId)

        // When expectingTone == false, the exact same touch must NOT redirect to a tone
        val noTone = Daqian41SpatialModel.resolvePhoneticTouch(
            row = 1,
            col = 2,
            rawX = 50f,
            rawY = 8f,
            keyWidth = 100f,
            keyHeight = 120f,
            dimmingMask = BopomofoSymbols.ALL_MASK,
            validTonesMask = 0x1F,
            expectingTone = false,
        )
        assertFalse(noTone is Spatial41Resolution.RedirectTone)
    }

    @Test
    fun verticalSwipeEnglishDigitsMapAndDualGatePreventMisfires() {
        // Row 1 swipe down -> digits 1..0, - ; swipe up -> shifted symbols
        assertEquals("1", Daqian41SwipeMap.swipeDownText(0, 0))
        assertEquals("0", Daqian41SwipeMap.swipeDownText(0, 9))
        assertEquals("!", Daqian41SwipeMap.swipeUpText(0, 0))
        // Row 2..4 swipe down -> lowercase English; swipe up -> uppercase English
        assertEquals("q", Daqian41SwipeMap.swipeDownText(1, 0))
        assertEquals("Q", Daqian41SwipeMap.swipeUpText(1, 0))
        assertEquals("a", Daqian41SwipeMap.swipeDownText(2, 0))
        assertEquals("Z", Daqian41SwipeMap.swipeUpText(3, 0))

        // Crisp downward flick passes dual displacement + velocity gate
        assertEquals(VerticalSwipeDirection.DOWN, SwipeGestureGate.evaluate(dxDp = 4f, dyDp = 32f, durationMs = 110L))
        // Crisp upward flick passes dual gate
        assertEquals(VerticalSwipeDirection.UP, SwipeGestureGate.evaluate(dxDp = -3f, dyDp = -34f, durationMs = 120L))
        // Short tap jitter or fast rollover drift rejected
        assertEquals(VerticalSwipeDirection.NONE, SwipeGestureGate.evaluate(dxDp = 2f, dyDp = 14f, durationMs = 60L))
        // Diagonal drag rejected (fails vertical dominance)
        assertEquals(VerticalSwipeDirection.NONE, SwipeGestureGate.evaluate(dxDp = 25f, dyDp = 30f, durationMs = 100L))
        // Very slow drift (> 480ms) rejected
        assertEquals(VerticalSwipeDirection.NONE, SwipeGestureGate.evaluate(dxDp = 2f, dyDp = 32f, durationMs = 600L))
    }

    @Test
    fun phase5BitPackedSpatialDistributionMatchesRawArraysExactly() {
        val res = Daqian41SpatialModel.resolvePhoneticTouch(
            row = 0,
            col = 9, // ㄢ
            rawX = 2f, // off-center left edge toward ㄞ
            rawY = 50f,
            keyWidth = 100f,
            keyHeight = 100f,
            dimmingMask = -1L,
            validTonesMask = 0x1F,
            expectingTone = false,
        )
        assertTrue("Expected SpatialDistribution on off-center edge tap", res is Spatial41Resolution.SpatialDistribution)
        val dist = res as Spatial41Resolution.SpatialDistribution
        assertTrue("Expected >= 2 spatial choices", dist.count >= 2)
        for (i in 0 until dist.count) {
            val unpackedId = ((dist.idsPacked ushr (i * 8)) and 0xFFL).toInt()
            val unpackedProb = (((dist.probsPacked ushr (i * 16)) and 0xFFFFL).toShort()).toInt()
            assertEquals("slot $i id mismatch", dist.symIds[i], unpackedId)
            assertEquals("slot $i prob mismatch", dist.logProbsMilli[i], unpackedProb)
        }
    }

    @Test
    fun phase55ExpandedSafeCoreAndNoStaleDimmingHijack() {
        // Interior off-center tap (20%, 50%) is inside expanded ±36% safe core -> strictly ExactSuc!
        val enSymId = BopomofoSymbols.symbolIndex('ㄣ')
        val interior = Daqian41SpatialModel.resolvePhoneticTouch(
            row = 1,
            col = 9,
            rawX = 20f,
            rawY = 50f,
            keyWidth = 100f,
            keyHeight = 100f,
            dimmingMask = 0L, // even if stale UI dimmingMask marks center dimmed!
            validTonesMask = 0x1F,
            expectingTone = false,
        )
        assertTrue("Interior tap inside ±36% safe core must stay ExactSuc, got $interior", interior is Spatial41Resolution.ExactSuc)
        assertEquals(enSymId, (interior as Spatial41Resolution.ExactSuc).symId)

        // Even on an outer-rim tap (4%, 50%), a stale dimmingMask that marks the neighbor legal
        // and the tapped key dimmed must NOT invert primary key advantage!
        val staleMask = 1L shl BopomofoSymbols.symbolIndex('ㄟ')
        val border = Daqian41SpatialModel.resolvePhoneticTouch(
            row = 1,
            col = 9,
            rawX = 4f,
            rawY = 50f,
            keyWidth = 100f,
            keyHeight = 100f,
            dimmingMask = staleMask,
            validTonesMask = 0x1F,
            expectingTone = false,
        )
        assertTrue(border is Spatial41Resolution.SpatialDistribution)
        val dist = border as Spatial41Resolution.SpatialDistribution
        assertEquals("Tapped primary key ㄣ must remain slot 0 with top score", enSymId, dist.symIds[0])
        assertEquals("Stale dimmingMask must not let neighbor outrank tapped key", 0, dist.logProbsMilli[0])
    }
}
