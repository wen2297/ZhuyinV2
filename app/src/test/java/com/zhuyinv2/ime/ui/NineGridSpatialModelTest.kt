package com.zhuyinv2.ime.ui

import com.zhuyinv2.ime.bridge.KeyboardLayout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class NineGridSpatialModelTest {

    private val w = 225f
    private val h = 180f

    private fun resolve(
        layout: KeyboardLayout,
        row: Int,
        col: Int,
        key: Char,
        xFrac: Float,
        yFrac: Float,
    ): SpatialKeyResolution = NineGridSpatialModel.resolve(
        layout = layout,
        row = row,
        col = col,
        primaryKey = key,
        rawX = w * xFrac,
        rawY = h * yFrac,
        keyWidth = w,
        keyHeight = h,
    )

    @Test
    fun sucCenterAndNearCenterStayExactFuzzy() {
        // Dead center and inside the 25% SUC rectangle: exact.
        assertTrue(resolve(KeyboardLayout.DAQIAN_11, 2, 0, '7', 0.5f, 0.5f)
            is SpatialKeyResolution.Exact)
        assertTrue(resolve(KeyboardLayout.DAQIAN_11, 2, 0, '7', 0.7f, 0.65f)
            is SpatialKeyResolution.Exact)
        // Outside SUC but still well inside the large key: neighbor penalty
        // is far below budget, so decoding must not be influenced.
        assertTrue(resolve(KeyboardLayout.DAQIAN_11, 2, 0, '7', 0.65f, 0.5f)
            is SpatialKeyResolution.Exact)
        assertTrue(resolve(KeyboardLayout.DAQIAN_11, 1, 1, '5', 0.5f, 0.72f)
            is SpatialKeyResolution.Exact)
    }

    @Test
    fun edgeLandingEmitsNeighborDistribution() {
        // Far right edge of '7' toward '8'.
        val res = resolve(KeyboardLayout.DAQIAN_11, 2, 0, '7', 0.97f, 0.5f)
        assertTrue("expected Distribution, got $res", res is SpatialKeyResolution.Distribution)
        res as SpatialKeyResolution.Distribution
        assertEquals('7'.code, res.keyBytes[0])
        assertTrue(res.count in 2..4)
        val keys = (0 until res.count).map { res.keyBytes[it].toChar() }
        assertTrue("'8' must be a neighbor candidate: $keys", '8' in keys)
        // Only immediate physical neighbors, never distant keys.
        val allowed = NineGridSpatialModel.physicalNeighbors(KeyboardLayout.DAQIAN_11, 2, 0)
            .map { it.keyByte }.toSet() + '7'
        assertTrue(keys.all { it in allowed })
        // Penalties normalized and inside the conservative budget.
        for (i in 0 until res.count) {
            assertTrue(res.logProbsMilli[i] in -750..0)
        }
    }

    @Test
    fun bottomRowGeometryRespectsSpacebar() {
        // '9' sits above 'v': bottom-edge tap may consider 'v'.
        val res9 = resolve(KeyboardLayout.DAQIAN_11, 2, 2, '9', 0.5f, 0.97f)
        assertTrue(res9 is SpatialKeyResolution.Distribution)
        res9 as SpatialKeyResolution.Distribution
        val keys9 = (0 until res9.count).map { res9.keyBytes[it].toChar() }
        assertTrue("'v' below '9' must be candidate: $keys9", 'v' in keys9)

        // '8' sits above the spacebar: bottom-edge tap must not invent
        // '0'/'v' candidates across the space key.
        val res8 = resolve(KeyboardLayout.DAQIAN_11, 2, 1, '8', 0.5f, 0.97f)
        if (res8 is SpatialKeyResolution.Distribution) {
            val keys8 = (0 until res8.count).map { res8.keyBytes[it].toChar() }
            assertTrue("'0'/'v' must not appear below '8': $keys8",
                '0' !in keys8 && 'v' !in keys8)
        }

        // Nokia10: '7' sits above '0'.
        val resN = resolve(KeyboardLayout.NOKIA_10, 2, 0, '7', 0.5f, 0.97f)
        assertTrue(resN is SpatialKeyResolution.Distribution)
        resN as SpatialKeyResolution.Distribution
        val keysN = (0 until resN.count).map { resN.keyBytes[it].toChar() }
        assertTrue("'0' below Nokia '7' must be candidate: $keysN", '0' in keysN)

        // Orthogonal9 has no bottom phonetic row: bottom-edge tap on '8'
        // stays exact (spacebar below, side neighbors too far).
        assertTrue(resolve(KeyboardLayout.ORTHOGONAL_9, 2, 1, '8', 0.5f, 0.97f)
            is SpatialKeyResolution.Exact)
    }

    @Test
    fun cornerLandingCapsAtPrimaryPlusThree() {
        val res = resolve(KeyboardLayout.DAQIAN_11, 1, 1, '5', 0.97f, 0.97f)
        assertTrue(res is SpatialKeyResolution.Distribution)
        res as SpatialKeyResolution.Distribution
        assertEquals('5'.code, res.keyBytes[0])
        assertTrue(res.count <= 4)
        val keys = (0 until res.count).map { res.keyBytes[it].toChar() }
        // Corner toward bottom-right: orthogonal 6/8 rank ahead of diagonal 9
        // or at least all three are the closest physical neighbors.
        assertTrue(keys.containsAll(listOf('6', '8')))
    }
}
