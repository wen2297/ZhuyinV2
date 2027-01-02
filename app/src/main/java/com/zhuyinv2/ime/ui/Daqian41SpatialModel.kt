package com.zhuyinv2.ime.ui

import com.zhuyinv2.ime.bridge.BopomofoSymbols
import com.zhuyinv2.ime.bridge.Daqian41Key
import com.zhuyinv2.ime.bridge.Daqian41Layout
import com.zhuyinv2.ime.prefs.TouchCalibrator
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Resolution of a 41-key phonetic touch after applying:
 * 1. TouchCalibrator spatial offset compensation
 * 2. 25% Unambiguous Center Anchor (SUC) lock
 * 3. Neighbor Key Filtering (strictly 3–7 immediate physical neighbors)
 * 4. Phonological Dynamic Invisible Hitbox (legal continuations & tone downward extension)
 */
sealed interface Spatial41Resolution {
    /** Touch landed inside the 25% SUC center rectangle — LM is strictly forbidden from altering it. */
    data class ExactSuc(val symId: Int) : Spatial41Resolution

    /**
     * Touch landed outside the 25% SUC center rectangle — emit center + up to 3 immediate
     * physical neighbors with normalized 2D Gaussian spatial log-probabilities (milli-log10)
     * into Rust's Weighted Syllable Lattice (`log P_SM + lambda * log P_LM`).
     *
     * Phase 5: carries pre-packed `idsPacked` & `probsPacked` (64-bit primitive longs) for
     * zero-allocation JNI transfer while preserving `symIds`/`logProbsMilli` for legacy callers.
     */
    data class SpatialDistribution(
        val symIds: IntArray,
        val logProbsMilli: IntArray,
        val count: Int,
        val idsPacked: Long = packSpatialIds(symIds, count),
        val probsPacked: Long = packSpatialProbs(logProbsMilli, count),
    ) : Spatial41Resolution

    /**
     * Invisible downward tone hitbox extension: when `expectingTone == true` and an off-center
     * touch grazes the very top border of a Row 2 key directly beneath a legal Row 1 tone key
     * while the Row 2 symbol is phonologically illegal, invisibly resolve to that tone key.
     */
    data class RedirectTone(val toneId: Int) : Spatial41Resolution
}

/** Zero-allocation bit-packer for up to 4 byte IDs (symId or ASCII keyByte) into a single Long. */
fun packSpatialIds(ids: IntArray, count: Int): Long {
    var packed = 0L
    val n = count.coerceIn(0, 4)
    for (i in 0 until n) {
        packed = packed or ((ids[i].toLong() and 0xFFL) shl (i * 8))
    }
    return packed
}

/** Zero-allocation bit-packer for up to 4 signed 16-bit milli-log10 penalties into a single Long. */
fun packSpatialProbs(probs: IntArray, count: Int): Long {
    var packed = 0L
    val n = count.coerceIn(0, 4)
    for (i in 0 until n) {
        val clamped = probs[i].coerceIn(Short.MIN_VALUE.toInt(), 0)
        packed = packed or ((clamped.toLong() and 0xFFFFL) shl (i * 16))
    }
    return packed
}

enum class VerticalSwipeDirection {
    NONE,
    DOWN,
    UP,
}

/**
 * Dual displacement + velocity gate for 41-key vertical swipe English/Digits.
 * Prevents accidental firing during fast dual-thumb rollover or normal tap drift.
 */
object SwipeGestureGate {
    const val MIN_DISPLACEMENT_DP = 26f
    const val FORCE_DISPLACEMENT_DP = 42f
    const val VERTICAL_DOMINANCE_RATIO = 1.45f
    const val MIN_VELOCITY_DP_PER_MS = 0.16f
    const val MAX_DURATION_MS = 480L

    fun evaluate(
        dxDp: Float,
        dyDp: Float,
        durationMs: Long,
    ): VerticalSwipeDirection {
        val absY = abs(dyDp)
        val absX = abs(dxDp)
        if (absY < MIN_DISPLACEMENT_DP) return VerticalSwipeDirection.NONE
        if (absY < absX * VERTICAL_DOMINANCE_RATIO) return VerticalSwipeDirection.NONE
        if (durationMs > MAX_DURATION_MS) return VerticalSwipeDirection.NONE
        val safeDuration = durationMs.coerceAtLeast(1L).toFloat()
        val velocity = absY / safeDuration
        if (velocity < MIN_VELOCITY_DP_PER_MS && absY < FORCE_DISPLACEMENT_DP) {
            return VerticalSwipeDirection.NONE
        }
        return if (dyDp > 0f) VerticalSwipeDirection.DOWN else VerticalSwipeDirection.UP
    }
}

/**
 * Standard Taiwan Daqian 41-key vertical swipe table:
 * - Row 1 swipe down -> digits `1–0` ; swipe up -> shifted symbols `!@#$%^&*()`
 * - Rows 2–4 swipe down -> lowercase QWERTY English ; swipe up -> uppercase English / symbols
 */
object Daqian41SwipeMap {
    private val DOWN_ROWS: Array<Array<String>> = arrayOf(
        arrayOf("1", "2", "3", "4", "5", "6", "7", "8", "9", "0"),
        arrayOf("q", "w", "e", "r", "t", "y", "u", "i", "o", "p"),
        arrayOf("a", "s", "d", "f", "g", "h", "j", "k", "l", ";"),
        arrayOf("z", "x", "c", "v", "b", "n", "m", ",", ".", "/"),
    )

    private val UP_ROWS: Array<Array<String>> = arrayOf(
        arrayOf("!", "@", "#", "$", "%", "^", "&", "*", "(", ")"),
        arrayOf("Q", "W", "E", "R", "T", "Y", "U", "I", "O", "P"),
        arrayOf("A", "S", "D", "F", "G", "H", "J", "K", "L", ":"),
        arrayOf("Z", "X", "C", "V", "B", "N", "M", "<", ">", "?"),
    )

    fun swipeDownText(row: Int, col: Int): String? =
        DOWN_ROWS.getOrNull(row)?.getOrNull(col)

    fun swipeUpText(row: Int, col: Int): String? =
        UP_ROWS.getOrNull(row)?.getOrNull(col)

    /** Subtle corner hint displayed on 41-key caps when swipe English/digits is enabled. */
    fun cornerHint(row: Int, col: Int): String? = swipeDownText(row, col)
}

/**
 * Phase 3A 41-Key Five-Layer Anti-Mistouch Geometry & Spatial × Phonological Engine.
 *
 * Strictly obeys the Visual-Touch Separation Iron Law:
 * All hitbox expansion/shrinkage operates purely in invisible coordinate math; visible keycap
 * size, shape, and position NEVER change.
 */
object Daqian41SpatialModel {

    data class KeyCell(
        val row: Int,
        val col: Int,
        val key: Daqian41Key,
        val xLeft: Float,
        val width: Float,
        val cx: Float,
        val cy: Float,
    )

    private const val SIGMA_X = 0.38f
    private const val SIGMA_Y = 0.42f
    private const val LN10 = 2.3025851f
    private const val MAX_PHYSICAL_NEIGHBORS = 7
    private const val MAX_SPATIAL_CHOICES = 4
    private const val MAX_SPATIAL_PENALTY_MILLI = -760
    /**
     * Strong primary-key advantage (+120 milli-log10) so the key the user physically
     * landed on always leads unless the tap truly straddled the border seam.
     */
    private const val PRIMARY_KEY_PRIOR_MILLI = 120
    /**
     * Phase 5.5: UI `dimmingMask` lags 1–2 keys behind during fast dual-thumb bursts,
     * so applying a large UI-side phonological prior actively boosted wrong neighbors
     * and hijacked clean taps. Rust's decoder already enforces exact up-to-date
     * phonology inside `compute_spatial_41_spans_ending_at`.
     */
    private const val PHONOLOGICAL_LEGAL_PRIOR_MILLI = 0

    private val allCells: List<KeyCell>
    private val cellLookup: Array<Array<KeyCell?>>
    private val neighborCells: Map<Int, List<KeyCell>>

    init {
        val cells = ArrayList<KeyCell>(41)
        val grid = Array(4) { arrayOfNulls<KeyCell>(11) }

        Daqian41Layout.ALL_ROWS.forEachIndexed { r, rowKeys ->
            // All four phonetic rows are 10 keys now (ㄦ and backspace moved
            // to the bottom action row), so geometry is uniform per row.
            val totalWeight = rowKeys.size.toFloat()
            val w = 1f / totalWeight
            rowKeys.forEachIndexed { c, key ->
                val left = c * w
                val cell = KeyCell(
                    row = r,
                    col = c,
                    key = key,
                    xLeft = left,
                    width = w,
                    cx = left + w * 0.5f,
                    cy = r + 0.5f,
                )
                cells.add(cell)
                grid[r][c] = cell
            }
        }
        allCells = cells
        cellLookup = grid

        // Precompute strict immediate physical neighbor sets (3–7 closest neighbors per key).
        val nbrMap = HashMap<Int, List<KeyCell>>(41)
        for (a in cells) {
            val nbrs = ArrayList<Pair<Float, KeyCell>>(8)
            for (b in cells) {
                if (a.row == b.row && a.col == b.col) continue
                val rowDiff = abs(a.row - b.row)
                if (rowDiff > 1) continue
                val maxW = maxOf(a.width, b.width)
                val dx = abs(a.cx - b.cx)
                val horizLimit = if (rowDiff == 0) maxW * 1.15f else maxW * 1.10f
                if (dx <= horizLimit) {
                    val normDx = dx / maxW
                    val distSq = normDx * normDx + (rowDiff * rowDiff).toFloat()
                    nbrs.add(distSq to b)
                }
            }
            nbrs.sortBy { it.first }
            nbrMap[cellKey(a.row, a.col)] = nbrs.take(MAX_PHYSICAL_NEIGHBORS).map { it.second }
        }
        neighborCells = nbrMap
    }

    private fun cellKey(row: Int, col: Int): Int = (row shl 4) or col

    fun cellAt(row: Int, col: Int): KeyCell? = cellLookup.getOrNull(row)?.getOrNull(col)

    /** Returns the strictly filtered immediate physical neighbors (3–7 keys) for `(row, col)`. */
    fun physicalNeighbors(row: Int, col: Int): List<KeyCell> =
        neighborCells[cellKey(row, col)].orEmpty()

    /**
     * 25% Unambiguous Center Anchor (SUC):
     * `|x - x_k| < 0.25 * w_k && |y - y_k| < 0.25 * h_k`.
     * Shared by nine-grid and 41-key geometry checks.
     */
    fun isInsideSuc(
        x: Float,
        y: Float,
        keyWidth: Float,
        keyHeight: Float,
    ): Boolean {
        if (keyWidth <= 0f || keyHeight <= 0f) return true
        val dx = abs(x - keyWidth * 0.5f)
        val dy = abs(y - keyHeight * 0.5f)
        return dx < 0.25f * keyWidth && dy < 0.25f * keyHeight
    }

    /**
     * Phase 5.5 expanded 41-key safe core (`±36%` of keycap width/height = ~52% of keycap area):
     * Any clean interior tap on a 41-key cap stays strictly deterministic (`ExactSuc`) so the
     * LM only intervenes on genuine outer-14% border straddles instead of hijacking normal taps.
     */
    fun isInsideDaqian41SafeCore(
        x: Float,
        y: Float,
        keyWidth: Float,
        keyHeight: Float,
    ): Boolean {
        if (keyWidth <= 0f || keyHeight <= 0f) return true
        val dx = abs(x - keyWidth * 0.5f)
        val dy = abs(y - keyHeight * 0.5f)
        return dx < 0.36f * keyWidth && dy < 0.36f * keyHeight
    }

    /**
     * Resolves a 41-key phonetic touch into either:
     * - [Spatial41Resolution.ExactSuc] (inside the 52% safe core — deterministic, zero hijack),
     * - [Spatial41Resolution.RedirectTone] (invisible downward expansion of Row 1 tone keys when `expectingTone == true`),
     * - [Spatial41Resolution.SpatialDistribution] (genuine border straddle: center + up to 3 immediate physical neighbors).
     */
    fun resolvePhoneticTouch(
        row: Int,
        col: Int,
        rawX: Float,
        rawY: Float,
        keyWidth: Float,
        keyHeight: Float,
        dimmingMask: Long,
        validTonesMask: Int,
        expectingTone: Boolean,
        touchCalibrator: TouchCalibrator? = null,
        bucket: Int = -1,
        profile: Int = -1,
        fineCell: Int = -1,
    ): Spatial41Resolution {
        val centerCell = cellAt(row, col)
        val centerBopomofo = centerCell?.key as? Daqian41Key.Bopomofo
            ?: return Spatial41Resolution.ExactSuc(0)

        val w = keyWidth.coerceAtLeast(1f)
        val h = keyHeight.coerceAtLeast(1f)
        val adjX = if (touchCalibrator != null && bucket >= 0) {
            touchCalibrator.adjustX(profile, fineCell, bucket, rawX, w)
        } else {
            rawX
        }
        val adjY = if (touchCalibrator != null && bucket >= 0) {
            touchCalibrator.adjustY(profile, fineCell, bucket, rawY, h)
        } else {
            rawY
        }

        // Guardrail 1: Expanded 41-key safe core (±36%, ~52% area) — absolute respect for user aim.
        if (isInsideDaqian41SafeCore(adjX, adjY, w, h)) {
            return Spatial41Resolution.ExactSuc(centerBopomofo.symId)
        }

        val normLocalX = (adjX / w).coerceIn(0f, 1f)
        val normLocalY = (adjY / h).coerceIn(0f, 1f)
        val boardX = centerCell.xLeft + normLocalX * centerCell.width
        val boardY = row.toFloat() + normLocalY

        val centerLegal = BopomofoSymbols.isSymbolBright(dimmingMask, centerBopomofo.symbol)
        val neighbors = physicalNeighbors(row, col)

        // Invisible Phonological Dynamic Hitbox: after typing a final (`expectingTone == true`),
        // Row 1's 4 tone keys (ˇ ˋ ˊ ˙) invisibly extend slightly downward into the top 20% rim
        // of Row 2 keys directly beneath them when that Row 2 key is phonologically illegal.
        if (expectingTone && row == 1 && normLocalY < 0.20f && !centerLegal) {
            var bestTone: KeyCell? = null
            var bestToneDx = Float.MAX_VALUE
            for (i in neighbors.indices) {
                val cand = neighbors[i]
                if (cand.row != 0) continue
                val t = cand.key as? Daqian41Key.Tone ?: continue
                if ((validTonesMask and (1 shl (t.toneId - 1))) == 0) continue
                val dx = abs(boardX - cand.cx)
                if (dx < bestToneDx) {
                    bestToneDx = dx
                    bestTone = cand
                }
            }
            if (bestTone != null && bestToneDx <= bestTone.width * 0.60f) {
                return Spatial41Resolution.RedirectTone((bestTone.key as Daqian41Key.Tone).toneId)
            }
        }

        // Adaptive Gaussian width from personal TouchCalibrator variance (1.0f until calibrated)
        val effSigmaX = if (touchCalibrator != null && bucket >= 0) {
            SIGMA_X * touchCalibrator.sigmaScaleX(profile, fineCell, bucket)
        } else {
            SIGMA_X
        }
        val effSigmaY = if (touchCalibrator != null && bucket >= 0) {
            SIGMA_Y * touchCalibrator.sigmaScaleY(profile, fineCell, bucket)
        } else {
            SIGMA_Y
        }
        val invTwoSigmaXSq = -0.5f / (effSigmaX * effSigmaX)
        val invTwoSigmaYSq = -0.5f / (effSigmaY * effSigmaY)

        fun scoreCell(cell: KeyCell, isCenter: Boolean): Int {
            val b = cell.key as Daqian41Key.Bopomofo
            val dxN = (boardX - cell.cx) / cell.width
            val dyN = (boardY - cell.cy)
            val natLog = dxN * dxN * invTwoSigmaXSq + dyN * dyN * invTwoSigmaYSq
            var milli = ((natLog / LN10) * 1000f).roundToInt()
            if (PHONOLOGICAL_LEGAL_PRIOR_MILLI != 0 &&
                BopomofoSymbols.isSymbolBright(dimmingMask, b.symbol)
            ) {
                milli += PHONOLOGICAL_LEGAL_PRIOR_MILLI
            }
            if (isCenter) {
                milli += PRIMARY_KEY_PRIOR_MILLI
            }
            return milli
        }

        // Guardrail 2: Neighbor Key Filtering — strictly consider ONLY center + immediate physical
        // neighbors. Track top-3 neighbors in scalar registers (zero ArrayList / Pair boxing).
        val centerScore = scoreCell(centerCell, isCenter = true)
        var maxScore = centerScore
        var top0Id = -1; var top0Score = Int.MIN_VALUE
        var top1Id = -1; var top1Score = Int.MIN_VALUE
        var top2Id = -1; var top2Score = Int.MIN_VALUE

        for (i in neighbors.indices) {
            val nbr = neighbors[i]
            val b = nbr.key as? Daqian41Key.Bopomofo ?: continue
            val sc = scoreCell(nbr, isCenter = false)
            if (sc > maxScore) maxScore = sc
            if (sc > top0Score) {
                top2Id = top1Id; top2Score = top1Score
                top1Id = top0Id; top1Score = top0Score
                top0Id = b.symId; top0Score = sc
            } else if (sc > top1Score) {
                top2Id = top1Id; top2Score = top1Score
                top1Id = b.symId; top1Score = sc
            } else if (sc > top2Score) {
                top2Id = b.symId; top2Score = sc
            }
        }

        val centerSym = centerBopomofo.symId
        val centerRel = (centerScore - maxScore).coerceIn(MAX_SPATIAL_PENALTY_MILLI, 0)

        val symIds = IntArray(MAX_SPATIAL_CHOICES)
        val logProbs = IntArray(MAX_SPATIAL_CHOICES)
        symIds[0] = centerSym
        logProbs[0] = centerRel
        var idsPacked = centerSym.toLong() and 0xFFL
        var probsPacked = centerRel.toLong() and 0xFFFFL
        var count = 1

        fun maybeAppend(id: Int, rawScore: Int) {
            if (id < 0 || count >= MAX_SPATIAL_CHOICES) return
            val rel = rawScore - maxScore
            if (rel < MAX_SPATIAL_PENALTY_MILLI) return
            val clamped = rel.coerceAtMost(0)
            symIds[count] = id
            logProbs[count] = clamped
            idsPacked = idsPacked or ((id.toLong() and 0xFFL) shl (count * 8))
            probsPacked = probsPacked or ((clamped.toLong() and 0xFFFFL) shl (count * 16))
            count++
        }
        maybeAppend(top0Id, top0Score)
        maybeAppend(top1Id, top1Score)
        maybeAppend(top2Id, top2Score)

        if (count == 1) {
            return Spatial41Resolution.ExactSuc(centerSym)
        }
        return Spatial41Resolution.SpatialDistribution(
            symIds = symIds,
            logProbsMilli = logProbs,
            count = count,
            idsPacked = idsPacked,
            probsPacked = probsPacked,
        )
    }

    /** Utility used in tests to compute log10-based relative penalty cleanly. */
    internal fun gaussianPenaltyMilli(dxNorm: Float, dyNorm: Float): Int {
        val natLog = -0.5f * ((dxNorm * dxNorm) / (SIGMA_X * SIGMA_X) + (dyNorm * dyNorm) / (SIGMA_Y * SIGMA_Y))
        return ((natLog / LN10) * 1000f).roundToInt()
    }
}
