package com.zhuyinv2.ime.ui

/**
 * Glide (swipe) typing model shared by the nine-grid and 41-key layouts
 * (batch 4, ported from V1 behaviour).
 *
 * Rules:
 * - Press on a key, slide across neighbours, release: the crossed key
 *   sequence is dispatched in order on release (never mid-glide), so the
 *   decode hot path is untouched while the finger is moving.
 * - A neighbour key only joins the sequence after the finger has penetrated
 *   at least [PENETRATION_FRACTION] (35%) of that key's width/height from the
 *   edge it entered through. Grazing a border or a corner never adds a key,
 *   which keeps ordinary tap drift and short flicks from becoming glides.
 * - Consecutive duplicates are collapsed; revisiting a key after another
 *   key is kept (e.g. ㄅ -> ㄆ -> ㄅ).
 * - The path exists only in memory for the duration of one gesture. Nothing
 *   here is persisted, logged or uploaded; [clear] drops it on release.
 */
data class GlideCell(
    val keyId: String,
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float,
) {
    val width: Float get() = right - left
    val height: Float get() = bottom - top
    fun contains(x: Float, y: Float): Boolean =
        x >= left && x <= right && y >= top && y <= bottom
}

/**
 * Registry of live key bounds (root coordinates), filled by
 * `onGloballyPositioned` during layout only. Reading it happens once per
 * gesture, lazily, after the finger has actually moved — plain taps never
 * touch it, so tap latency is unchanged.
 */
class GlideGeometryRegistry {
    private val cells = LinkedHashMap<String, GlideCell>(48)

    fun register(keyId: String, left: Float, top: Float, right: Float, bottom: Float) {
        if (right > left && bottom > top) {
            cells[keyId] = GlideCell(keyId, left, top, right, bottom)
        }
    }

    fun cell(keyId: String): GlideCell? = cells[keyId]

    fun snapshot(): List<GlideCell> = ArrayList(cells.values)

    fun clear() = cells.clear()
}

class GlideTracker(
    private val cells: List<GlideCell>,
    startKeyId: String,
    startX: Float,
    startY: Float,
) {
    private val sequence = ArrayList<String>(8)
    private var prevX = startX
    private var prevY = startY
    // Candidate neighbour being shallow-entered, with the edge(s) it was
    // entered through, so slow creep is judged from the true entry edge.
    private var pendingKeyId: String? = null
    private var pendingFromLeft = false
    private var pendingFromRight = false
    private var pendingFromTop = false
    private var pendingFromBottom = false

    init {
        sequence.add(startKeyId)
    }

    /** True once at least one neighbour has been deep-entered. */
    val isGlide: Boolean get() = sequence.size >= 2

    fun sequenceSnapshot(): List<String> = ArrayList(sequence)

    /**
     * Feed one move sample (root coordinates).
     * @return true if this sample appended a new key to the sequence.
     */
    fun onMove(x: Float, y: Float): Boolean {
        val fromX = prevX
        val fromY = prevY
        prevX = x
        prevY = y
        val cell = cells.firstOrNull { it.contains(x, y) }
        if (cell == null) {
            pendingKeyId = null
            return false
        }
        if (cell.keyId == sequence.last()) {
            pendingKeyId = null
            return false
        }
        if (pendingKeyId != cell.keyId) {
            pendingKeyId = cell.keyId
            pendingFromLeft = fromX < cell.left
            pendingFromRight = fromX > cell.right
            pendingFromTop = fromY < cell.top
            pendingFromBottom = fromY > cell.bottom
            if (!pendingFromLeft && !pendingFromRight && !pendingFromTop && !pendingFromBottom) {
                // Jumped straight inside (huge step): judge from nearest edge.
                pendingFromLeft = (x - cell.left) <= (cell.right - x)
                pendingFromRight = !pendingFromLeft
            }
        }
        if (!deepEntered(
                cell, pendingFromLeft, pendingFromRight,
                pendingFromTop, pendingFromBottom, x, y,
            )
        ) {
            return false
        }
        if (sequence.size >= MAX_SEQUENCE_KEYS) return false
        sequence.add(cell.keyId)
        pendingKeyId = null
        return true
    }

    fun clear() = cells.clear()
}

class GlideTracker(
    private val cells: List<GlideCell>,
    startKeyId: String,
    startX: Float,
    startY: Float,
) {
    private val sequence = ArrayList<String>(8)
    private var prevX = startX
    private var prevY = startY

    init {
        sequence.add(startKeyId)
    }

    /** True once at least one neighbour has been deep-entered. */
    val isGlide: Boolean get() = sequence.size >= 2

    fun sequenceSnapshot(): List<String> = ArrayList(sequence)

    /**
     * Feed one move sample (root coordinates).
     * @return true if this sample appended a new key to the sequence.
     */
    fun onMove(x: Float, y: Float): Boolean {
        val fromX = prevX
        val fromY = prevY
        prevX = x
        prevY = y
        val cell = cells.firstOrNull { it.contains(x, y) } ?: return false
        if (cell.keyId == sequence.last()) return false
        if (!deepEntered(cell, fromX, fromY, x, y)) return false
        if (sequence.size >= MAX_SEQUENCE_KEYS) return false
        sequence.add(cell.keyId)
        return true
    }

    fun clear() {
        sequence.clear()
    }

    companion object {
        /** Neighbour must be penetrated this fraction of its size to join. */
        const val PENETRATION_FRACTION = 0.35f

        /** Hard cap so a wandering finger cannot queue an unbounded burst. */
        const val MAX_SEQUENCE_KEYS = 24

        /**
         * Deep-entry test: penetration is measured from the edge(s) the
         * finger crossed to enter the cell; every crossed edge must be
         * penetrated by [PENETRATION_FRACTION] of the cell size.
         */
        fun deepEntered(
            cell: GlideCell,
            fromLeft: Boolean,
            fromRight: Boolean,
            fromTop: Boolean,
            fromBottom: Boolean,
            x: Float,
            y: Float,
        ): Boolean {
            val needX = cell.width * PENETRATION_FRACTION
            val needY = cell.height * PENETRATION_FRACTION
            var ok = true
            if (fromLeft) ok = ok && (x - cell.left) >= needX
            if (fromRight) ok = ok && (cell.right - x) >= needX
            if (fromTop) ok = ok && (y - cell.top) >= needY
            if (fromBottom) ok = ok && (cell.bottom - y) >= needY
            return ok
        }
    }
}

/**
 * Arbitration between glide typing and the pre-existing gestures, kept pure
 * so the guards are unit-testable:
 * - Tap: no deep neighbour entry -> normal tap.
 * - Short vertical flick (41-key English/digits): when glide is enabled the
 *   flick is held pending until release; a deep neighbour entry cancels it
 *   in favour of the glide, otherwise releasing fires the flick. This keeps
 *   fast vertical glides across rows from being eaten as flicks, and short
 *   flicks from being eaten as glides.
 * - Long press (nine-grid exact picker): only fires when the finger stayed
 *   put; any glide activation or real movement suppresses it.
 */
object GlideGestureArbitrator {
    /** Pending flick must be released within this window to still count. */
    const val FLICK_RELEASE_WINDOW_MS = 700L

    /** Movement (px) beyond which a long press is no longer a long press. */
    const val LONG_PRESS_MAX_MOVE_PX = 24f

    fun shouldFirePendingFlick(
        glideActivated: Boolean,
        flickPending: Boolean,
        downTimeMs: Long,
        upTimeMs: Long,
    ): Boolean =
        flickPending && !glideActivated &&
            (upTimeMs - downTimeMs) in 0..FLICK_RELEASE_WINDOW_MS

    fun shouldFireLongPress(
        glideActivated: Boolean,
        movedPx: Double,
        alreadyFired: Boolean,
    ): Boolean =
        !alreadyFired && !glideActivated && movedPx < LONG_PRESS_MAX_MOVE_PX

    /** A release after travelling far without glide/flick must not tap. */
    fun shouldSuppressTapAfterTravel(
        glideActivated: Boolean,
        flickWasPending: Boolean,
        withinHysteresis: Boolean,
    ): Boolean = glideActivated || flickWasPending || !withinHysteresis
}
