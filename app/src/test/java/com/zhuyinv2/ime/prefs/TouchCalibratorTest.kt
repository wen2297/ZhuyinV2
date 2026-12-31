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
    fun capsTotalSamplesAt800Across4Buckets() {
        val cal = TouchCalibrator()
        for (b in 0 until TouchCalibrator.BUCKET_COUNT) {
            repeat(300) {
                cal.recordTap(b, 0.05f, 0.02f, privateMode = false)
            }
        }
        assertEquals(TouchCalibrator.MAX_TOTAL_SAMPLES, cal.totalSamples())
    }
}
