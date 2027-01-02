package com.zhuyinv2.ime.prefs

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TouchCalibratorTest {

    @Test
    fun recordsUnordered4BucketGaussianOffsetsAndClampsSafely() {
        val cal = TouchCalibrator()
        // Feed 20 consistent right-shifted taps (+0.08 width) into bucket 0
        repeat(20) {
            cal.recordTap(bucket = 0, dxNorm = 0.08f, dyNorm = -0.04f, privateMode = false)
        }
        assertEquals(20, cal.totalSamples())

        val (adjX, adjY) = cal.adjustTouch(bucket = 0, rawX = 58f, rawY = 46f, keyWidth = 100f, keyHeight = 100f)
        // Adjusted touch shifts back toward center (50, 50)
        assertEquals(50f, adjX, 0.5f)
        assertEquals(50f, adjY, 0.5f)
        assertEquals(adjX, cal.adjustX(bucket = 0, rawX = 58f, keyWidth = 100f), 0.01f)
        assertEquals(adjY, cal.adjustY(bucket = 0, rawY = 46f, keyHeight = 100f), 0.01f)

        // Private mode strictly ignores tap samples
        cal.recordTap(bucket = 1, dxNorm = 0.1f, dyNorm = 0.1f, privateMode = true)
        assertEquals(20, cal.totalSamples())

        // JSON export/import round-trip preserves buckets
        val json = cal.exportJson()
        val restored = TouchCalibrator()
        assertTrue(restored.importJson(json))
        assertEquals(20, restored.totalSamples())

        // Reset clears all samples
        restored.reset()
        assertEquals(0, restored.totalSamples())
    }

    @Test
    fun partialCorrectionStartsEarlyAndRelearnsAfterGripChange() {
        val cal = TouchCalibrator()
        // 6 consistent taps: partial (half-confidence) correction already on
        repeat(6) { cal.recordTap(0, 0.10f, 0f, privateMode = false) }
        val early = cal.adjustX(bucket = 0, rawX = 60f, keyWidth = 100f)
        assertTrue("early correction should move toward centre, got $early", early in 54f..59f)
        // Long history then grip flips: EMA floor must relearn within ~100 taps
        repeat(200) { cal.recordTap(0, 0.10f, 0f, privateMode = false) }
        repeat(100) { cal.recordTap(0, -0.10f, 0f, privateMode = false) }
        val relearned = cal.adjustX(bucket = 0, rawX = 50f, keyWidth = 100f)
        assertTrue("offset should flip sign after grip change, got $relearned", relearned > 52f)
    }

    @Test
    fun capsTotalSamplesAt800Across4Buckets() {
        val cal = TouchCalibrator()
        for (b in 0 until TouchCalibrator.BUCKET_COUNT) {
            repeat(300) {
                cal.recordTap(b, 0.05f, 0.02f, privateMode = false)
            }
        }
        assertEquals(TouchCalibrator.MAX_TOTAL_SAMPLES, cal.totalSamples())
    }

    @Test
    fun phase5PerModeFineProfilesWelfordSigmaAndCommittedOnlyStaging() {
        val cal = TouchCalibrator()
        val p41Full = cal.profileFor(is41Key = true, oneHandedMode = 0)
        val p41Left = cal.profileFor(is41Key = true, oneHandedMode = 1)
        val p9Full = cal.profileFor(is41Key = false, oneHandedMode = 0)
        val cellEdge = cal.fineCellFor41Key(row = 2, col = 9, rowCols = 10)
        val cellCenter = cal.fineCellFor41Key(row = 2, col = 5, rowCols = 10)

        // 1. Committed-only deferred staging: mistouches discarded on backspace are NEVER learned
        cal.stageTap(p41Full, cellEdge, bucket = 3, dxNorm = 0.25f, dyNorm = 0.20f, privateMode = false)
        assertEquals(1, cal.stagedSampleCount())
        cal.discardLastStagedTap()
        assertEquals(0, cal.stagedSampleCount())
        cal.commitStagedTaps(privateMode = false)
        assertEquals(0, cal.totalSamples())

        // 2. Verified taps committed learn fine-cell offset independently across profiles
        repeat(20) {
            cal.stageTap(p41Full, cellEdge, bucket = 3, dxNorm = 0.10f, dyNorm = -0.05f, privateMode = false)
        }
        cal.commitStagedTaps(privateMode = false)
        assertEquals(20, cal.totalSamples())
        val adjFullEdge = cal.adjustX(p41Full, cellEdge, bucket = 3, rawX = 60f, keyWidth = 100f)
        assertEquals(50f, adjFullEdge, 1.0f)

        // Train opposite drift in one-handed left profile on the same cell
        repeat(20) {
            cal.recordTap(bucket = 3, dxNorm = -0.09f, dyNorm = 0.04f, privateMode = false, profile = p41Left, fineCell = cellEdge)
        }
        val adjLeftEdge = cal.adjustX(p41Left, cellEdge, bucket = 3, rawX = 41f, keyWidth = 100f)
        assertTrue("left one-handed profile should shift opposite to full profile, got $adjLeftEdge", adjLeftEdge > 46f)
        assertTrue("nine-grid profile id differs from 41-key", p9Full != p41Full)
        assertTrue("edge fine cell differs from center fine cell", cellEdge != cellCenter)

        // 3. Welford online variance -> tight taps tighten sigmaScale (< 1.0), noisy taps widen (> 1.0)
        val tightCal = TouchCalibrator()
        repeat(25) {
            tightCal.recordTap(bucket = 0, dxNorm = 0.01f, dyNorm = -0.01f, privateMode = false, profile = p41Full, fineCell = cellCenter)
        }
        val tightSigma = tightCal.sigmaScaleX(p41Full, cellCenter, bucket = 0)
        assertTrue("tight taps should shrink sigmaScale below 1.0, got $tightSigma", tightSigma < 0.95f && tightSigma >= TouchCalibrator.MIN_SIGMA_SCALE)

        val noisyCal = TouchCalibrator()
        repeat(30) { idx ->
            val sign = if (idx % 2 == 0) 1f else -1f
            noisyCal.recordTap(bucket = 0, dxNorm = sign * 0.28f, dyNorm = sign * 0.26f, privateMode = false, profile = p41Full, fineCell = cellCenter)
        }
        val noisySigma = noisyCal.sigmaScaleX(p41Full, cellCenter, bucket = 0)
        assertTrue("high-variance taps should widen sigmaScale above 1.0, got $noisySigma", noisySigma > 1.05f && noisySigma <= TouchCalibrator.MAX_SIGMA_SCALE)

        // 4. v2 JSON export/import preserves fine profiles + variances
        val exported = cal.exportJson()
        val restored = TouchCalibrator()
        assertTrue(restored.importJson(exported))
        assertEquals(
            cal.adjustX(p41Full, cellEdge, bucket = 3, rawX = 60f, keyWidth = 100f),
            restored.adjustX(p41Full, cellEdge, bucket = 3, rawX = 60f, keyWidth = 100f),
            0.05f,
        )
    }
}
