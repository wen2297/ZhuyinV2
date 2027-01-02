package com.zhuyinv2.ime.prefs

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.concurrent.read
import kotlin.concurrent.write
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Privacy-preserving local spatial touch offset & spread calibrator (Phase 5 v2).
 *
 * Design:
 * - Coarse layer: 4 unordered spatial buckets (Top-Left, Top-Right, Bottom-Left, Bottom-Right)
 *   for fast early activation (from 6 taps, full confidence at 12 taps).
 * - Fine layer (v2): 6 layout/posture profiles (Nine-Grid Full/Left/Right, 41-Key Full/Left/Right)
 *   × 20 fine spatial cells (4×5 for 41-key, 4×3 for nine-grid) with hierarchical shrinkage
 *   fallback to the parent coarse bucket until a fine cell reaches full confidence.
 * - Online spread tracking (Welford / EMA variance): computes safe personal `(σx, σy)` scale
 *   factors clamped to `[0.82, 1.28]` so precise typists get tighter aim lock and fast wide-thumb
 *   typists get wider spatial-LM rescue.
 * - Committed-only deferred queue: phonetic taps are staged in a tiny primitive ring buffer
 *   (`stageTap`), discarded on backspace (`discardLastStagedTap`), and committed ONLY when the
 *   user confirms text (`commitStagedTaps`) — preventing mistouches from polluting calibration.
 * - NEVER stores text, key identities, or tap sequences. Strictly bypassed when `privateMode = true`.
 */
class TouchCalibrator {

    data class BucketStats(
        val count: Int = 0,
        val meanDxNorm: Float = 0f,
        val meanDyNorm: Float = 0f,
    )

    private val lock = ReentrantReadWriteLock()

    // Coarse 4-quadrant layer (v1 compatible)
    private val counts = IntArray(BUCKET_COUNT)
    private val meanDx = FloatArray(BUCKET_COUNT)
    private val meanDy = FloatArray(BUCKET_COUNT)
    private val varDx = FloatArray(BUCKET_COUNT) { DEFAULT_VAR_X }
    private val varDy = FloatArray(BUCKET_COUNT) { DEFAULT_VAR_Y }

    // Fine profile × cell layer (v2): 6 profiles × 20 cells = 120 slots
    private val fineCounts = IntArray(TOTAL_FINE_SLOTS)
    private val fineMeanDx = FloatArray(TOTAL_FINE_SLOTS)
    private val fineMeanDy = FloatArray(TOTAL_FINE_SLOTS)
    private val fineVarDx = FloatArray(TOTAL_FINE_SLOTS) { DEFAULT_VAR_X }
    private val fineVarDy = FloatArray(TOTAL_FINE_SLOTS) { DEFAULT_VAR_Y }

    // Zero-allocation primitive staging ring buffer for committed-only learning (no text stored!)
    private val stagedProfile = IntArray(STAGING_CAPACITY)
    private val stagedFineCell = IntArray(STAGING_CAPACITY)
    private val stagedBucket = IntArray(STAGING_CAPACITY)
    private val stagedDx = FloatArray(STAGING_CAPACITY)
    private val stagedDy = FloatArray(STAGING_CAPACITY)
    private var stagedCount = 0

    @Volatile
    private var dirty: Boolean = false

    fun profileFor(is41Key: Boolean, oneHandedMode: Int): Int {
        val base = if (is41Key) PROFILE_DAQIAN41_FULL else PROFILE_NINE_GRID_FULL
        val offset = when (oneHandedMode) {
            1 -> 1 // Left-anchored one-handed
            2 -> 2 // Right-anchored one-handed
            else -> 0
        }
        return (base + offset).coerceIn(0, PROFILE_COUNT - 1)
    }

    fun fineCellForNineGrid(row: Int, col: Int): Int {
        val r = row.coerceIn(0, 3)
        val c = col.coerceIn(0, 2)
        return r * 3 + c
    }

    fun fineCellFor41Key(row: Int, col: Int, rowCols: Int): Int {
        val r = row.coerceIn(0, 3)
        val safeCols = rowCols.coerceAtLeast(1)
        val zone = ((col.coerceIn(0, safeCols - 1) * 5) / safeCols).coerceIn(0, 4)
        return r * 5 + zone
    }

    fun bucketForGridCell(row: Int, col: Int): Int {
        val bottomHalf = if (row >= 2) 2 else 0
        val rightHalf = if (col >= 2) 1 else 0
        return (bottomHalf + rightHalf).coerceIn(0, BUCKET_COUNT - 1)
    }

    /** Bucket by relative position for wide grids (41-key: 4 rows x ~10 cols). */
    fun bucketForCellFraction(row: Int, rows: Int, col: Int, cols: Int): Int {
        val bottomHalf = if (rows > 0 && row * 2 >= rows) 2 else 0
        val rightHalf = if (cols > 0 && col * 2 >= cols) 1 else 0
        return (bottomHalf + rightHalf).coerceIn(0, BUCKET_COUNT - 1)
    }

    private fun fineSlot(profile: Int, fineCell: Int): Int {
        if (profile !in 0 until PROFILE_COUNT || fineCell !in 0 until FINE_CELLS_PER_PROFILE) {
            return -1
        }
        return profile * FINE_CELLS_PER_PROFILE + fineCell
    }

    /**
     * Zero-allocation O(1) X coordinate adjustment (coarse bucket API, backwards-compatible).
     */
    fun adjustX(bucket: Int, rawX: Float, keyWidth: Float): Float =
        adjustX(profile = -1, fineCell = -1, bucket = bucket, rawX = rawX, keyWidth = keyWidth)

    /**
     * Zero-allocation O(1) X coordinate adjustment with hierarchical fine-cell -> coarse-bucket blending.
     */
    fun adjustX(
        profile: Int,
        fineCell: Int,
        bucket: Int,
        rawX: Float,
        keyWidth: Float,
    ): Float {
        if (!rawX.isFinite() || !keyWidth.isFinite() || keyWidth <= 0f) return rawX
        val b = bucket.coerceIn(0, BUCKET_COUNT - 1)
        val coarseDx = if (counts[b] < MIN_SAMPLES_TO_ACTIVATE) {
            0f
        } else {
            val v = meanDx[b]
            val conf = (counts[b].toFloat() / FULL_CONFIDENCE_SAMPLES).coerceAtMost(1f)
            if (v.isFinite()) (v * conf).coerceIn(-MAX_OFFSET_FRACTION, MAX_OFFSET_FRACTION) else 0f
        }
        val slot = fineSlot(profile, fineCell)
        val dxN = if (slot >= 0 && fineCounts[slot] >= MIN_SAMPLES_TO_ACTIVATE) {
            val fv = fineMeanDx[slot]
            if (fv.isFinite()) {
                val fineWeight = (fineCounts[slot].toFloat() / FINE_FULL_CONFIDENCE_SAMPLES)
                    .coerceIn(0f, 1f)
                val blended = coarseDx * (1f - fineWeight) + fv * fineWeight
                blended.coerceIn(-MAX_OFFSET_FRACTION, MAX_OFFSET_FRACTION)
            } else {
                coarseDx
            }
        } else {
            coarseDx
        }
        return rawX - dxN * keyWidth
    }

    /**
     * Zero-allocation O(1) Y coordinate adjustment (coarse bucket API, backwards-compatible).
     */
    fun adjustY(bucket: Int, rawY: Float, keyHeight: Float): Float =
        adjustY(profile = -1, fineCell = -1, bucket = bucket, rawY = rawY, keyHeight = keyHeight)

    /**
     * Zero-allocation O(1) Y coordinate adjustment with hierarchical fine-cell -> coarse-bucket blending.
     */
    fun adjustY(
        profile: Int,
        fineCell: Int,
        bucket: Int,
        rawY: Float,
        keyHeight: Float,
    ): Float {
        if (!rawY.isFinite() || !keyHeight.isFinite() || keyHeight <= 0f) return rawY
        val b = bucket.coerceIn(0, BUCKET_COUNT - 1)
        val coarseDy = if (counts[b] < MIN_SAMPLES_TO_ACTIVATE) {
            0f
        } else {
            val v = meanDy[b]
            val conf = (counts[b].toFloat() / FULL_CONFIDENCE_SAMPLES).coerceAtMost(1f)
            if (v.isFinite()) (v * conf).coerceIn(-MAX_OFFSET_FRACTION, MAX_OFFSET_FRACTION) else 0f
        }
        val slot = fineSlot(profile, fineCell)
        val dyN = if (slot >= 0 && fineCounts[slot] >= MIN_SAMPLES_TO_ACTIVATE) {
            val fv = fineMeanDy[slot]
            if (fv.isFinite()) {
                val fineWeight = (fineCounts[slot].toFloat() / FINE_FULL_CONFIDENCE_SAMPLES)
                    .coerceIn(0f, 1f)
                val blended = coarseDy * (1f - fineWeight) + fv * fineWeight
                blended.coerceIn(-MAX_OFFSET_FRACTION, MAX_OFFSET_FRACTION)
            } else {
                coarseDy
            }
        } else {
            coarseDy
        }
        return rawY - dyN * keyHeight
    }

    /**
     * Personal Gaussian spread scale factor along X (`[0.82, 1.28]`).
     * Returns `1.0f` until enough verified taps have been observed.
     */
    fun sigmaScaleX(profile: Int = -1, fineCell: Int = -1, bucket: Int = 0): Float {
        val b = bucket.coerceIn(0, BUCKET_COUNT - 1)
        val slot = fineSlot(profile, fineCell)
        val (cnt, variance) = if (slot >= 0 && fineCounts[slot] >= MIN_SAMPLES_FOR_SIGMA) {
            fineCounts[slot] to fineVarDx[slot]
        } else {
            counts[b] to varDx[b]
        }
        if (cnt < MIN_SAMPLES_FOR_SIGMA || !variance.isFinite() || variance <= 0f) return 1f
        val std = sqrt(variance)
        val rawScale = (std / REFERENCE_STD_X).coerceIn(MIN_SIGMA_SCALE, MAX_SIGMA_SCALE)
        val conf = ((cnt - MIN_SAMPLES_FOR_SIGMA + 1).toFloat() / 16f).coerceIn(0f, 1f)
        return 1f + (rawScale - 1f) * conf
    }

    /**
     * Personal Gaussian spread scale factor along Y (`[0.82, 1.28]`).
     * Returns `1.0f` until enough verified taps have been observed.
     */
    fun sigmaScaleY(profile: Int = -1, fineCell: Int = -1, bucket: Int = 0): Float {
        val b = bucket.coerceIn(0, BUCKET_COUNT - 1)
        val slot = fineSlot(profile, fineCell)
        val (cnt, variance) = if (slot >= 0 && fineCounts[slot] >= MIN_SAMPLES_FOR_SIGMA) {
            fineCounts[slot] to fineVarDy[slot]
        } else {
            counts[b] to varDy[b]
        }
        if (cnt < MIN_SAMPLES_FOR_SIGMA || !variance.isFinite() || variance <= 0f) return 1f
        val std = sqrt(variance)
        val rawScale = (std / REFERENCE_STD_Y).coerceIn(MIN_SIGMA_SCALE, MAX_SIGMA_SCALE)
        val conf = ((cnt - MIN_SAMPLES_FOR_SIGMA + 1).toFloat() / 16f).coerceIn(0f, 1f)
        return 1f + (rawScale - 1f) * conf
    }

    /**
     * Adjusts raw touch point `(rawX, rawY)` inside a keycap of size `(width, height)`
     * by subtracting the bucket's learned spatial bias (clamped safely to ±12% of key size).
     */
    fun adjustTouch(
        bucket: Int,
        rawX: Float,
        rawY: Float,
        keyWidth: Float,
        keyHeight: Float,
    ): Pair<Float, Float> {
        val b = bucket.coerceIn(0, BUCKET_COUNT - 1)
        val (dxN, dyN) = lock.read {
            if (counts[b] < MIN_SAMPLES_TO_ACTIVATE) {
                0f to 0f
            } else {
                val conf = (counts[b].toFloat() / FULL_CONFIDENCE_SAMPLES).coerceAtMost(1f)
                (meanDx[b] * conf).coerceIn(-MAX_OFFSET_FRACTION, MAX_OFFSET_FRACTION) to
                    (meanDy[b] * conf).coerceIn(-MAX_OFFSET_FRACTION, MAX_OFFSET_FRACTION)
            }
        }
        return (rawX - dxN * keyWidth) to (rawY - dyN * keyHeight)
    }

    /**
     * Stage a phonetic tap offset in memory without updating calibration yet.
     * Call [discardLastStagedTap] on backspace, and [commitStagedTaps] when the user
     * commits text — ensuring mistouched taps never pollute personal calibration.
     */
    fun stageTap(
        profile: Int,
        fineCell: Int,
        bucket: Int,
        dxNorm: Float,
        dyNorm: Float,
        privateMode: Boolean,
    ) {
        if (privateMode) return
        if (dxNorm !in -OUTLIER_THRESHOLD..OUTLIER_THRESHOLD ||
            dyNorm !in -OUTLIER_THRESHOLD..OUTLIER_THRESHOLD
        ) {
            return
        }
        lock.write {
            if (stagedCount >= STAGING_CAPACITY) {
                // Shift oldest out (tiny 32-element primitive array)
                System.arraycopy(stagedProfile, 1, stagedProfile, 0, STAGING_CAPACITY - 1)
                System.arraycopy(stagedFineCell, 1, stagedFineCell, 0, STAGING_CAPACITY - 1)
                System.arraycopy(stagedBucket, 1, stagedBucket, 0, STAGING_CAPACITY - 1)
                System.arraycopy(stagedDx, 1, stagedDx, 0, STAGING_CAPACITY - 1)
                System.arraycopy(stagedDy, 1, stagedDy, 0, STAGING_CAPACITY - 1)
                stagedCount = STAGING_CAPACITY - 1
            }
            val i = stagedCount++
            stagedProfile[i] = profile
            stagedFineCell[i] = fineCell
            stagedBucket[i] = bucket
            stagedDx[i] = dxNorm
            stagedDy[i] = dyNorm
        }
    }

    /** Drops the most recent staged tap (invoked on backspace so mistouches are never learned). */
    fun discardLastStagedTap() {
        lock.write {
            if (stagedCount > 0) stagedCount--
        }
    }

    /** Clears all uncommitted staged taps (invoked on composing clear / session end / private mode). */
    fun clearStagedTaps() {
        lock.write {
            stagedCount = 0
        }
    }

    /** Commits all staged taps into both coarse and fine calibrator statistics. */
    fun commitStagedTaps(privateMode: Boolean) {
        if (privateMode) {
            clearStagedTaps()
            return
        }
        lock.write {
            for (i in 0 until stagedCount) {
                applyTapLocked(
                    profile = stagedProfile[i],
                    fineCell = stagedFineCell[i],
                    bucket = stagedBucket[i],
                    dxNorm = stagedDx[i],
                    dyNorm = stagedDy[i],
                )
            }
            stagedCount = 0
        }
    }

    /**
     * Records a single unordered normalized offset `(dxNorm, dyNorm)` immediately
     * (backwards-compatible API; also supports optional fine profile/cell).
     */
    fun recordTap(
        bucket: Int,
        dxNorm: Float,
        dyNorm: Float,
        privateMode: Boolean,
        profile: Int = -1,
        fineCell: Int = -1,
    ) {
        if (privateMode) return
        if (dxNorm !in -OUTLIER_THRESHOLD..OUTLIER_THRESHOLD ||
            dyNorm !in -OUTLIER_THRESHOLD..OUTLIER_THRESHOLD
        ) {
            return
        }
        lock.write {
            applyTapLocked(profile, fineCell, bucket, dxNorm, dyNorm)
        }
    }

    private fun applyTapLocked(
        profile: Int,
        fineCell: Int,
        bucket: Int,
        dxNorm: Float,
        dyNorm: Float,
    ) {
        val b = bucket.coerceIn(0, BUCKET_COUNT - 1)
        val nextCount = min(counts[b] + 1, MAX_SAMPLES_PER_BUCKET)
        // EMA floor: pure 1/n averaging nearly freezes after ~100 taps,
        // so a changed grip/posture would take hundreds of taps to relearn.
        val alpha = maxOf(1f / nextCount.toFloat(), MIN_LEARNING_RATE)
        val deltaX = dxNorm - meanDx[b]
        val deltaY = dyNorm - meanDy[b]
        meanDx[b] = meanDx[b] + alpha * deltaX
        meanDy[b] = meanDy[b] + alpha * deltaY
        val postDeltaX = dxNorm - meanDx[b]
        val postDeltaY = dyNorm - meanDy[b]
        varDx[b] = ((1f - alpha) * varDx[b] + alpha * (deltaX * postDeltaX)).coerceIn(MIN_VAR, MAX_VAR)
        varDy[b] = ((1f - alpha) * varDy[b] + alpha * (deltaY * postDeltaY)).coerceIn(MIN_VAR, MAX_VAR)
        counts[b] = nextCount

        val slot = fineSlot(profile, fineCell)
        if (slot >= 0) {
            val fNext = min(fineCounts[slot] + 1, MAX_SAMPLES_PER_FINE_CELL)
            val fAlpha = maxOf(1f / fNext.toFloat(), FINE_MIN_LEARNING_RATE)
            val fdx = dxNorm - fineMeanDx[slot]
            val fdy = dyNorm - fineMeanDy[slot]
            fineMeanDx[slot] = fineMeanDx[slot] + fAlpha * fdx
            fineMeanDy[slot] = fineMeanDy[slot] + fAlpha * fdy
            val postFdx = dxNorm - fineMeanDx[slot]
            val postFdy = dyNorm - fineMeanDy[slot]
            fineVarDx[slot] = ((1f - fAlpha) * fineVarDx[slot] + fAlpha * (fdx * postFdx))
                .coerceIn(MIN_VAR, MAX_VAR)
            fineVarDy[slot] = ((1f - fAlpha) * fineVarDy[slot] + fAlpha * (fdy * postFdy))
                .coerceIn(MIN_VAR, MAX_VAR)
            fineCounts[slot] = fNext
        }
        dirty = true
    }

    fun totalSamples(): Int = lock.read { counts.sum() }

    fun stagedSampleCount(): Int = lock.read { stagedCount }

    fun snapshotBuckets(): List<BucketStats> = lock.read {
        List(BUCKET_COUNT) { i ->
            BucketStats(
                count = counts[i],
                meanDxNorm = meanDx[i],
                meanDyNorm = meanDy[i],
            )
        }
    }

    fun reset() {
        lock.write {
            counts.fill(0)
            meanDx.fill(0f)
            meanDy.fill(0f)
            varDx.fill(DEFAULT_VAR_X)
            varDy.fill(DEFAULT_VAR_Y)
            fineCounts.fill(0)
            fineMeanDx.fill(0f)
            fineMeanDy.fill(0f)
            fineVarDx.fill(DEFAULT_VAR_X)
            fineVarDy.fill(DEFAULT_VAR_Y)
            stagedCount = 0
            dirty = true
        }
    }

    fun exportJson(): String = lock.read {
        val arr = JSONArray()
        for (i in 0 until BUCKET_COUNT) {
            arr.put(
                JSONObject().apply {
                    put("count", counts[i])
                    put("dx", meanDx[i].toDouble())
                    put("dy", meanDy[i].toDouble())
                    put("vx", varDx[i].toDouble())
                    put("vy", varDy[i].toDouble())
                }
            )
        }
        val fineArr = JSONArray()
        for (slot in 0 until TOTAL_FINE_SLOTS) {
            if (fineCounts[slot] > 0) {
                fineArr.put(
                    JSONObject().apply {
                        put("s", slot)
                        put("c", fineCounts[slot])
                        put("x", fineMeanDx[slot].toDouble())
                        put("y", fineMeanDy[slot].toDouble())
                        put("vx", fineVarDx[slot].toDouble())
                        put("vy", fineVarDy[slot].toDouble())
                    }
                )
            }
        }
        JSONObject().apply {
            put("version", 2)
            put("buckets", arr)
            put("fine", fineArr)
        }.toString()
    }

    fun importJson(json: String): Boolean = runCatching {
        val root = JSONObject(json)
        val arr = root.getJSONArray("buckets")
        if (arr.length() != BUCKET_COUNT) return false
        lock.write {
            for (i in 0 until BUCKET_COUNT) {
                val obj = arr.getJSONObject(i)
                counts[i] = obj.optInt("count", 0).coerceIn(0, MAX_SAMPLES_PER_BUCKET)
                meanDx[i] = obj.optDouble("dx", 0.0).toFloat()
                    .coerceIn(-OUTLIER_THRESHOLD, OUTLIER_THRESHOLD)
                meanDy[i] = obj.optDouble("dy", 0.0).toFloat()
                    .coerceIn(-OUTLIER_THRESHOLD, OUTLIER_THRESHOLD)
                varDx[i] = obj.optDouble("vx", DEFAULT_VAR_X.toDouble()).toFloat()
                    .coerceIn(MIN_VAR, MAX_VAR)
                varDy[i] = obj.optDouble("vy", DEFAULT_VAR_Y.toDouble()).toFloat()
                    .coerceIn(MIN_VAR, MAX_VAR)
            }
            fineCounts.fill(0)
            fineMeanDx.fill(0f)
            fineMeanDy.fill(0f)
            fineVarDx.fill(DEFAULT_VAR_X)
            fineVarDy.fill(DEFAULT_VAR_Y)
            val fineArr = root.optJSONArray("fine")
            if (fineArr != null) {
                for (i in 0 until fineArr.length()) {
                    val obj = fineArr.optJSONObject(i) ?: continue
                    val slot = obj.optInt("s", -1)
                    if (slot !in 0 until TOTAL_FINE_SLOTS) continue
                    fineCounts[slot] = obj.optInt("c", 0).coerceIn(0, MAX_SAMPLES_PER_FINE_CELL)
                    fineMeanDx[slot] = obj.optDouble("x", 0.0).toFloat()
                        .coerceIn(-OUTLIER_THRESHOLD, OUTLIER_THRESHOLD)
                    fineMeanDy[slot] = obj.optDouble("y", 0.0).toFloat()
                        .coerceIn(-OUTLIER_THRESHOLD, OUTLIER_THRESHOLD)
                    fineVarDx[slot] = obj.optDouble("vx", DEFAULT_VAR_X.toDouble()).toFloat()
                        .coerceIn(MIN_VAR, MAX_VAR)
                    fineVarDy[slot] = obj.optDouble("vy", DEFAULT_VAR_Y.toDouble()).toFloat()
                        .coerceIn(MIN_VAR, MAX_VAR)
                }
            }
            stagedCount = 0
            dirty = false
        }
        true
    }.getOrDefault(false)

    fun loadFromFile(file: File) {
        if (!file.exists()) return
        runCatching {
            importJson(file.readText(Charsets.UTF_8))
        }
    }

    fun flushToFileIfDirty(file: File) {
        if (!dirty) return
        val payload = exportJson()
        runCatching {
            file.parentFile?.mkdirs()
            val tmp = File(file.parentFile, "${file.name}.tmp")
            tmp.writeText(payload, Charsets.UTF_8)
            tmp.renameTo(file)
            dirty = false
        }
    }

    companion object {
        const val BUCKET_COUNT = 4
        const val MAX_TOTAL_SAMPLES = 800
        const val MAX_SAMPLES_PER_BUCKET = MAX_TOTAL_SAMPLES / BUCKET_COUNT // 200
        const val MIN_SAMPLES_TO_ACTIVATE = 6
        const val FULL_CONFIDENCE_SAMPLES = 12f
        const val MIN_LEARNING_RATE = 1f / 48f

        // Phase 5 v2 fine-grained per-mode profiles
        const val PROFILE_NINE_GRID_FULL = 0
        const val PROFILE_NINE_GRID_LEFT = 1
        const val PROFILE_NINE_GRID_RIGHT = 2
        const val PROFILE_DAQIAN41_FULL = 3
        const val PROFILE_DAQIAN41_LEFT = 4
        const val PROFILE_DAQIAN41_RIGHT = 5
        const val PROFILE_COUNT = 6
        const val FINE_CELLS_PER_PROFILE = 20
        const val TOTAL_FINE_SLOTS = PROFILE_COUNT * FINE_CELLS_PER_PROFILE // 120
        const val MAX_SAMPLES_PER_FINE_CELL = 120
        const val FINE_FULL_CONFIDENCE_SAMPLES = 16f
        const val FINE_MIN_LEARNING_RATE = 1f / 32f

        // Online variance -> adaptive Gaussian sigma scale
        const val MIN_SAMPLES_FOR_SIGMA = 10
        const val REFERENCE_STD_X = 0.14f
        const val REFERENCE_STD_Y = 0.15f
        const val DEFAULT_VAR_X = REFERENCE_STD_X * REFERENCE_STD_X
        const val DEFAULT_VAR_Y = REFERENCE_STD_Y * REFERENCE_STD_Y
        const val MIN_VAR = 0.004f
        const val MAX_VAR = 0.090f
        const val MIN_SIGMA_SCALE = 0.82f
        const val MAX_SIGMA_SCALE = 1.28f

        const val STAGING_CAPACITY = 32
        const val MAX_OFFSET_FRACTION = 0.12f
        const val OUTLIER_THRESHOLD = 0.35f
        const val CALIBRATION_FILE_NAME = "touch_calibration.json"
    }
}
