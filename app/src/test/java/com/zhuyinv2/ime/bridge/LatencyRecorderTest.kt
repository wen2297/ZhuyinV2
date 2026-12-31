package com.zhuyinv2.ime.bridge

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class LatencyRecorderTest {

    @Before
    fun setUp() {
        LatencyRecorder.enabled = true
        LatencyRecorder.clear()
    }

    @After
    fun tearDown() {
        LatencyRecorder.enabled = true
        LatencyRecorder.clear()
    }

    @Test
    fun summaryReportsNearestRankPercentiles() {
        for (us in 1L..100L) {
            LatencyRecorder.record(LatencyRecorder.Stage.KEY_DECODE, us * 100)
        }
        val s = LatencyRecorder.summary(LatencyRecorder.Stage.KEY_DECODE)
        assertEquals(100, s.n)
        assertEquals(5_000L, s.p50Us)
        assertEquals(9_500L, s.p95Us)
        assertEquals(10_000L, s.maxUs)
        // Untouched stages stay empty instead of inheriting samples.
        assertEquals(0, LatencyRecorder.summary(LatencyRecorder.Stage.COMMIT).n)
    }

    @Test
    fun ringBufferKeepsOnlyLatest256Samples() {
        for (us in 1L..300L) {
            LatencyRecorder.record(LatencyRecorder.Stage.BACKSPACE, us)
        }
        val s = LatencyRecorder.summary(LatencyRecorder.Stage.BACKSPACE)
        assertEquals(256, s.n)
        assertEquals(300L, s.maxUs)
    }

    @Test
    fun disablingClearsSamplesAndStopsRecording() {
        LatencyRecorder.record(LatencyRecorder.Stage.KEY_DECODE, 1_000)
        assertEquals(1, LatencyRecorder.summary(LatencyRecorder.Stage.KEY_DECODE).n)
        LatencyRecorder.enabled = false
        assertEquals(0, LatencyRecorder.summary(LatencyRecorder.Stage.KEY_DECODE).n)
        LatencyRecorder.record(LatencyRecorder.Stage.KEY_DECODE, 1_000)
        assertEquals(0, LatencyRecorder.summary(LatencyRecorder.Stage.KEY_DECODE).n)
    }

    @Test
    fun negativeDurationsAreIgnored() {
        LatencyRecorder.record(LatencyRecorder.Stage.KEY_DECODE, -5)
        assertEquals(0, LatencyRecorder.summary(LatencyRecorder.Stage.KEY_DECODE).n)
    }

    @Test
    fun reportContainsStageRowsAndNumbersOnly() {
        LatencyRecorder.record(LatencyRecorder.Stage.KEY_DECODE, 2_500)
        val report = LatencyRecorder.buildReport()
        assertTrue(report.contains("key_decode n=1 p50=2.50 p95=2.50 max=2.50"))
        assertTrue(report.contains("startup n=0"))
        // No CJK / typed content can appear: API only accepts durations.
        assertFalse(report.any { it in '一'..'鿿' })
    }
}
