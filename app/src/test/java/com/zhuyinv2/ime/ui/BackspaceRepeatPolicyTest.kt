package com.zhuyinv2.ime.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class BackspaceRepeatPolicyTest {

    @Test
    fun holdRepeatStartsAfterInitialDelayAndAccelerates() {
        // 2027-01-01 recording: holding delete must keep deleting.
        assertTrue(BackspaceRepeatPolicy.INITIAL_DELAY_MS in 300L..500L)
        assertEquals(
            BackspaceRepeatPolicy.REPEAT_INTERVAL_MS,
            BackspaceRepeatPolicy.intervalMs(0),
        )
        assertEquals(
            BackspaceRepeatPolicy.REPEAT_INTERVAL_MS,
            BackspaceRepeatPolicy.intervalMs(BackspaceRepeatPolicy.FAST_AFTER_REPEATS - 1),
        )
        assertEquals(
            BackspaceRepeatPolicy.FAST_REPEAT_INTERVAL_MS,
            BackspaceRepeatPolicy.intervalMs(BackspaceRepeatPolicy.FAST_AFTER_REPEATS),
        )
        assertTrue(
            BackspaceRepeatPolicy.FAST_REPEAT_INTERVAL_MS <
                BackspaceRepeatPolicy.REPEAT_INTERVAL_MS
        )
    }
}
