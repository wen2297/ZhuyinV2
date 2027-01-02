package com.zhuyinv2.ime.prefs

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.concurrent.read
import kotlin.concurrent.write
import kotlin.math.min

/**
 * Privacy-preserving local spatial touch offset calibrator.
 *
 * Design:
 * - Partitions the keyboard area into 4 unordered spatial buckets (Top-Left, Top-Right,
 *   Bottom-Left, Bottom-Right) — stores ONLY aggregate Gaussian mean (Δx, Δy) per bucket
 *   up to 800 total tap samples (200 per bucket).
 * - NEVER stores text, key identities, or tap sequences.
 * - Strictly bypassed when `privateMode = true`.
 * - Hot-path read/update is lock-free/O(1) in-memory float math; disk persistence runs
 *   asynchronously on `onFinishInputView`.
 */
class TouchCalibrator {

    data class BucketStats(
        val count: Int = 0,
        val meanDxNorm: Float = 0f,
        val meanDyNorm: Float = 0f,
    )

    private val lock = ReentrantReadWriteLock()
    private val counts = IntArray(BUCKET_COUNT)
    private val meanDx = FloatArray(BUCKET_COUNT)
    private val meanDy = FloatArray(BUCKET_COUNT)
    @Volatile
    private var dirty: Boolean = false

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

    /**
     * Zero-allocation O(1) X coordinate adjustment for hot-path touch-down handling.
     */
    fun adjustX(bucket: Int, rawX: Float, keyWidth: Float): Float {
        if (!rawX.isFinite() || !keyWidth.isFinite() || keyWidth <= 0f) return rawX
        val b = bucket.coerceIn(0, BUCKET_COUNT - 1)
        val dxN = if (counts[b] < MIN_SAMPLES_TO_ACTIVATE) {
            0f
        } else {
            val v = meanDx[b]
            // Confidence ramp: partial correction from sample 6, full at 12,
            // so a consistent thumb bias starts helping within one session.
            val conf = (counts[b].toFloat() / FULL_CONFIDENCE_SAMPLES).coerceAtMost(1f)
            if (v.isFinite()) (v * conf).coerceIn(-MAX_OFFSET_FRACTION, MAX_OFFSET_FRACTION) else 0f
        }
        return rawX - dxN * keyWidth
    }

    /**
     * Zero-allocation O(1) Y coordinate adjustment for hot-path touch-down handling.
     */
    fun adjustY(bucket: Int, rawY: Float, keyHeight: Float): Float {
        if (!rawY.isFinite() || !keyHeight.isFinite() || keyHeight <= 0f) return rawY
        val b = bucket.coerceIn(0, BUCKET_COUNT - 1)
        val dyN = if (counts[b] < MIN_SAMPLES_TO_ACTIVATE) {
            0f
        } else {
            val v = meanDy[b]
            val conf = (counts[b].toFloat() / FULL_CONFIDENCE_SAMPLES).coerceAtMost(1f)
            if (v.isFinite()) (v * conf).coerceIn(-MAX_OFFSET_FRACTION, MAX_OFFSET_FRACTION) else 0f
        }
        return rawY - dyN * keyHeight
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
     * Records a single unordered normalized offset `(dxNorm, dyNorm)` relative to key center
     * (`dxNorm = (touchX - width/2) / width`), ignoring outliers beyond ±35% of key size.
     */
    fun recordTap(bucket: Int, dxNorm: Float, dyNorm: Float, privateMode: Boolean) {
        if (privateMode) return
        if (dxNorm !in -OUTLIER_THRESHOLD..OUTLIER_THRESHOLD ||
            dyNorm !in -OUTLIER_THRESHOLD..OUTLIER_THRESHOLD
        ) {
            return
        }
        val b = bucket.coerceIn(0, BUCKET_COUNT - 1)
        lock.write {
            val nextCount = min(counts[b] + 1, MAX_SAMPLES_PER_BUCKET)
            // EMA floor: pure 1/n averaging nearly freezes after ~100 taps,
            // so a changed grip/posture would take hundreds of taps to relearn.
            val alpha = maxOf(1f / nextCount.toFloat(), MIN_LEARNING_RATE)
            meanDx[b] = meanDx[b] + alpha * (dxNorm - meanDx[b])
            meanDy[b] = meanDy[b] + alpha * (dyNorm - meanDy[b])
            counts[b] = nextCount
            dirty = true
        }
    }

    fun totalSamples(): Int = lock.read { counts.sum() }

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
                }
            )
        }
        JSONObject().apply {
            put("version", 1)
            put("buckets", arr)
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
            }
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
        const val MAX_OFFSET_FRACTION = 0.12f
        const val OUTLIER_THRESHOLD = 0.35f
        const val CALIBRATION_FILE_NAME = "touch_calibration.json"
    }
}
