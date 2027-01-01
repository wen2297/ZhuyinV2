package com.zhuyinv2.ime.ui

import android.os.Build
import android.view.MotionEvent
import kotlin.math.hypot

/**
 * Outcome of releasing a tracked pointer in [MultiTouchRolloverController].
 */
enum class PointerResolution {
    /** Pointer was NOT early-committed and passed palm/hysteresis checks — commit now. */
    COMMIT_NOW,
    /** Pointer was already early-committed when a second finger landed — do NOT double-fire. */
    ALREADY_COMMITTED,
    /** Pointer was rejected/canceled as an accidental palm contact. */
    CANCELLED_BY_PALM,
    /** Pointer was consumed by another gesture (long-press / swipe) or slipped outside hysteresis. */
    CANCELLED_SLIP_OR_GESTURE,
    /** Pointer was not registered (e.g. rejected on down by inset or palm filter). */
    UNKNOWN_POINTER,
}

/**
 * Result of resolving a pointer lift, pairing the [resolution] with the frozen
 * stable contact coordinates `(stableX, stableY)` instead of noisy last-frame lift drift.
 */
data class PointerUpResult(
    val resolution: PointerResolution,
    val stableX: Float,
    val stableY: Float,
)

/**
 * Phase 3A Multi-Touch Rollover + Palm Rejection state machine (Nine-Grid & 41-Key shared).
 *
 * Key properties:
 * - Tracks simultaneous contacts strictly by persistent `pointerId: Long` (NEVER dynamic array index).
 * - When a second finger lands (`onPointerDown` with a new `pointerId`), immediately Early-Commits
 *   any earlier uncommitted rollover-eligible finger using its stable contact coordinates and
 *   releases its pressed visual state — enabling zero-wait dual-thumb fast typing.
 * - Freezes stable contact coordinates inside `[stableWindowMinMs..stableWindowMaxMs]` so lift-off
 *   thumb roll drift never corrupts spatial coordinates.
 * - Rejects abnormal large-area palm touches (`touchMajorPx > maxMajorPx`) and system palm cancels.
 */
class MultiTouchRolloverController(
    private val stableWindowMinMs: Long = 14L,
    private val stableWindowMaxMs: Long = 68L,
    private val maxStableDriftPx: Float = 16f,
    private val defaultMaxThumbMajorPx: Float = 110f,
) {
    private class ActivePointer(
        val pointerId: Long,
        val keyId: String,
        val downX: Float,
        val downY: Float,
        val downTimeMs: Long,
        var stableX: Float,
        var stableY: Float,
        val rolloverEligible: Boolean,
        var committedEarly: Boolean = false,
        var gestureConsumed: Boolean = false,
        val onEarlyCommit: (stableX: Float, stableY: Float) -> Unit,
        val onReleaseVisual: () -> Unit,
    )

    private val activePointers = LinkedHashMap<Long, ActivePointer>(8)

    fun activeCount(): Int = activePointers.size

    fun isCommittedEarly(pointerId: Long): Boolean = activePointers[pointerId]?.committedEarly == true

    /**
     * Registers a finger landing on a key.
     *
     * @return `false` if rejected as an abnormal large-area palm touch; `true` if accepted.
     */
    fun onPointerDown(
        pointerId: Long,
        keyId: String,
        x: Float,
        y: Float,
        timeMs: Long,
        touchMajorPx: Float = 0f,
        maxMajorPx: Float = defaultMaxThumbMajorPx,
        rolloverEligible: Boolean = true,
        onEarlyCommit: (stableX: Float, stableY: Float) -> Unit = { _, _ -> },
        onReleaseVisual: () -> Unit = {},
    ): Boolean {
        if (touchMajorPx > 0f && maxMajorPx > 0f && touchMajorPx > maxMajorPx) {
            return false
        }

        // Multi-Touch Rollover: when a second finger touches down while a prior rollover-eligible
        // key is still held, immediately early-commit the prior key without waiting for finger lift.
        if (rolloverEligible && activePointers.isNotEmpty()) {
            val toCommit = ArrayList<ActivePointer>(2)
            for (entry in activePointers.values) {
                if (entry.pointerId != pointerId &&
                    entry.rolloverEligible &&
                    !entry.committedEarly &&
                    !entry.gestureConsumed
                ) {
                    entry.committedEarly = true
                    toCommit.add(entry)
                }
            }
            for (entry in toCommit) {
                entry.onReleaseVisual()
                entry.onEarlyCommit(entry.stableX, entry.stableY)
            }
        }

        activePointers[pointerId] = ActivePointer(
            pointerId = pointerId,
            keyId = keyId,
            downX = x,
            downY = y,
            downTimeMs = timeMs,
            stableX = x,
            stableY = y,
            rolloverEligible = rolloverEligible,
            onEarlyCommit = onEarlyCommit,
            onReleaseVisual = onReleaseVisual,
        )
        return true
    }

    /**
     * Updates stable contact coordinates during the calm settle phase after touchdown,
     * freezing them before lift-off thumb roll drift occurs.
     */
    fun onPointerMove(pointerId: Long, x: Float, y: Float, timeMs: Long) {
        val entry = activePointers[pointerId] ?: return
        if (entry.committedEarly || entry.gestureConsumed) return
        val elapsed = timeMs - entry.downTimeMs
        if (elapsed in stableWindowMinMs..stableWindowMaxMs) {
            val drift = hypot((x - entry.downX).toDouble(), (y - entry.downY).toDouble()).toFloat()
            if (drift <= maxStableDriftPx) {
                entry.stableX = x
                entry.stableY = y
            }
        }
    }

    /**
     * Marks a pointer as claimed by long-press or vertical swipe so rollover and lift
     * will never commit a duplicate normal tap.
     */
    fun markGestureConsumed(pointerId: Long) {
        activePointers[pointerId]?.gestureConsumed = true
    }

    /**
     * Resolves a pointer lift using its persistent [pointerId].
     */
    fun onPointerUp(
        pointerId: Long,
        cancelledByPalm: Boolean = false,
        withinHysteresis: Boolean = true,
    ): PointerUpResult {
        val entry = activePointers.remove(pointerId)
            ?: return PointerUpResult(PointerResolution.UNKNOWN_POINTER, 0f, 0f)
        val sx = entry.stableX
        val sy = entry.stableY
        val resolution = when {
            entry.committedEarly -> PointerResolution.ALREADY_COMMITTED
            entry.gestureConsumed -> PointerResolution.CANCELLED_SLIP_OR_GESTURE
            cancelledByPalm -> PointerResolution.CANCELLED_BY_PALM
            !withinHysteresis -> PointerResolution.CANCELLED_SLIP_OR_GESTURE
            else -> PointerResolution.COMMIT_NOW
        }
        return PointerUpResult(resolution, sx, sy)
    }

    fun onPointerCancel(pointerId: Long) {
        activePointers.remove(pointerId)
    }

    fun clearAll() {
        activePointers.clear()
    }
}

/**
 * Lightweight zero-allocation observer for raw Android [MotionEvent] palm signals
 * (abnormal contact major axis & Android 12+/13+ `FLAG_CANCELED` / `ACTION_CANCEL`)
 * correlated by `MotionEvent.eventTime == PointerInputChange.uptimeMillis`.
 */
class PalmTouchTracker {
    private val times = LongArray(RING_SIZE)
    private val majors = FloatArray(RING_SIZE)
    private val canceledFlags = BooleanArray(RING_SIZE)
    private var cursor = 0

    fun observe(event: MotionEvent) {
        val action = event.actionMasked
        val time = event.eventTime
        val isCancelAction = action == MotionEvent.ACTION_CANCEL
        val isFlagCanceled = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            (event.flags and MotionEvent.FLAG_CANCELED) != 0
        } else {
            (event.flags and LEGACY_FLAG_CANCELED) != 0
        }
        val idx = event.actionIndex.coerceIn(0, (event.pointerCount - 1).coerceAtLeast(0))
        val major = if (event.pointerCount > 0) event.getTouchMajor(idx) else 0f
        val slot = cursor and (RING_SIZE - 1)
        times[slot] = time
        majors[slot] = major
        canceledFlags[slot] = isCancelAction || (
            (action == MotionEvent.ACTION_POINTER_UP || action == MotionEvent.ACTION_UP) &&
                isFlagCanceled
            )
        cursor++
    }

    fun touchMajorAt(uptimeMs: Long): Float {
        for (i in 0 until RING_SIZE) {
            if (times[i] == uptimeMs) return majors[i]
        }
        return 0f
    }

    fun wasCanceledAt(uptimeMs: Long): Boolean {
        for (i in 0 until RING_SIZE) {
            if (times[i] == uptimeMs && canceledFlags[i]) return true
        }
        return false
    }

    companion object {
        private const val RING_SIZE = 16
        /** MotionEvent.FLAG_CANCELED constant value (0x20) introduced on Android 12L/13. */
        private const val LEGACY_FLAG_CANCELED = 0x20
        /** Contact major axis above 34dp is treated as palm/cheek accidental touch. */
        const val MAX_THUMB_MAJOR_DP = 34f
    }
}
