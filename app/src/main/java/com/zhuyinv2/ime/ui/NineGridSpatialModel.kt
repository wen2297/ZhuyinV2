package com.zhuyinv2.ime.ui

import com.zhuyinv2.ime.bridge.KeyboardLayout
import com.zhuyinv2.ime.prefs.TouchCalibrator
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Resolution of a nine-grid phonetic touch after applying:
 * 1. TouchCalibrator spatial offset compensation
 * 2. 25% Unambiguous Center Anchor (SUC) lock
 * 3. Neighbor Key Filtering (immediate physical neighbors only, real geometry)
 * 4. Conservative penalty budget — nine-grid keys are large, so only edge
 *    landings may influence decoding; everything else stays a plain fuzzy key.
 */
sealed interface SpatialKeyResolution {
    /** Center/SUC tap (or no neighbor inside the budget): plain fuzzy key, LM cannot hijack. */
    data class Exact(val keyByte: Char) : SpatialKeyResolution

    /**
     * Edge landing: primary fuzzy key + up to 3 immediate physical neighbor
     * keys with normalized 2D Gaussian spatial log-probabilities (milli-log10)
     * into Rust's joint Spatial x LM lattice (`log P_SM + lambda * log P_LM`).
     */
    data class Distribution(
        val keyBytes: IntArray,
        val logProbsMilli: IntArray,
        val count: Int,
        val idsPacked: Long = packSpatialIds(keyBytes, count),
        val probsPacked: Long = packSpatialProbs(logProbsMilli, count),
    ) : SpatialKeyResolution
}

/**
 * Nine-grid counterpart of [Daqian41SpatialModel]. Geometry mirrors the real
 * board: 3x3 phonetic grid plus the bottom row ([0, space, v] for 11-key
 * layouts, [0, wide space] for Nokia10, [wide space] for Orthogonal9), so
 * neighbor filtering never invents a key across the spacebar.
 *
 * Conservatism: sigma is ~0.30 key widths (vs 0.56 on the much smaller
 * 41-key caps), so a neighbor key only enters the distribution when the tap
 * lands in roughly the outer third toward that neighbor, and even then with
 * a penalty of up to [MAX_SPATIAL_PENALTY_MILLI] milli-log10 that the
 * language model must overcome. Center taps are untouched.
 */
object NineGridSpatialModel {

    data class Cell(val row: Int, val col: Int, val keyByte: Char)

    private const val SIGMA_X = 0.30f
    private const val SIGMA_Y = 0.32f
    private const val LN10 = 2.3025851f
    private const val MAX_SPATIAL_CHOICES = 4
    private const val MAX_SPATIAL_PENALTY_MILLI = -750
    /** Slight prior favoring the tapped key's own cell on ties (mirrors 41-key). */
    private const val PRIMARY_PRIOR_MILLI = 35

    private val cellsByLayout: Map<KeyboardLayout, List<Cell>> =
        KeyboardLayout.entries.filter { it.isNineGrid }.associateWith { layout ->
            val cells = ArrayList<Cell>(11)
            layout.gridKeys.forEachIndexed { i, spec ->
                cells.add(Cell(row = i / 3, col = i % 3, keyByte = spec.keyByte))
            }
            when (layout.extraBottomKeys.size) {
                // [extra0, space, extra1] — space sits in the middle.
                2 -> {
                    cells.add(Cell(3, 0, layout.extraBottomKeys[0].keyByte))
                    cells.add(Cell(3, 2, layout.extraBottomKeys[1].keyByte))
                }
                // [extra0, wide space]
                1 -> cells.add(Cell(3, 0, layout.extraBottomKeys[0].keyByte))
                else -> Unit
            }
            cells
        }

    fun cellsFor(layout: KeyboardLayout): List<Cell> = cellsByLayout[layout].orEmpty()

    /** Immediate physical neighbors (8-neighborhood) of a cell, phonetic keys only. */
    fun physicalNeighbors(layout: KeyboardLayout, row: Int, col: Int): List<Cell> =
        cellsFor(layout).filter {
            !(it.row == row && it.col == col) &&
                abs(it.row - row) <= 1 && abs(it.col - col) <= 1
        }

    fun resolve(
        layout: KeyboardLayout,
        row: Int,
        col: Int,
        primaryKey: Char,
        rawX: Float,
        rawY: Float,
        keyWidth: Float,
        keyHeight: Float,
        touchCalibrator: TouchCalibrator? = null,
        bucket: Int = -1,
        profile: Int = -1,
        fineCell: Int = -1,
    ): SpatialKeyResolution {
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

        // Guardrail 1: 25% SUC Center Anchor — absolute respect for user aim.
        if (Daqian41SpatialModel.isInsideSuc(adjX, adjY, w, h)) {
            return SpatialKeyResolution.Exact(primaryKey)
        }

        // Board coordinates in key-cell units (phonetic cells are equal size;
        // the 5dp inter-key gap is ignored, absorbed by the conservative sigma).
        val boardX = col + (adjX / w).coerceIn(0f, 1f)
        val boardY = row + (adjY / h).coerceIn(0f, 1f)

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

        fun scoreCell(cellRow: Int, cellCol: Int, isPrimary: Boolean): Int {
            val dxN = boardX - (cellCol + 0.5f)
            val dyN = boardY - (cellRow + 0.5f)
            val natLog = dxN * dxN * invTwoSigmaXSq + dyN * dyN * invTwoSigmaYSq
            var milli = ((natLog / LN10) * 1000f).roundToInt()
            if (isPrimary) milli += PRIMARY_PRIOR_MILLI
            return milli
        }

        val primaryScore = scoreCell(row, col, isPrimary = true)
        var maxScore = primaryScore
        var top0Code = -1; var top0Score = Int.MIN_VALUE
        var top1Code = -1; var top1Score = Int.MIN_VALUE
        var top2Code = -1; var top2Score = Int.MIN_VALUE

        // Guardrail 2: neighbor filtering — ONLY immediate physical neighbors (zero boxing).
        val allCells = cellsFor(layout)
        for (i in allCells.indices) {
            val c = allCells[i]
            if (c.row == row && c.col == col) continue
            if (abs(c.row - row) > 1 || abs(c.col - col) > 1) continue
            val sc = scoreCell(c.row, c.col, isPrimary = false)
            if (sc > maxScore) maxScore = sc
            val code = c.keyByte.code
            if (sc > top0Score) {
                top2Code = top1Code; top2Score = top1Score
                top1Code = top0Code; top1Score = top0Score
                top0Code = code; top0Score = sc
            } else if (sc > top1Score) {
                top2Code = top1Code; top2Score = top1Score
                top1Code = code; top1Score = sc
            } else if (sc > top2Score) {
                top2Code = code; top2Score = sc
            }
        }

        val primaryCode = primaryKey.code
        val primaryRel = (primaryScore - maxScore).coerceIn(MAX_SPATIAL_PENALTY_MILLI, 0)
        val keyBytes = IntArray(MAX_SPATIAL_CHOICES)
        val logProbs = IntArray(MAX_SPATIAL_CHOICES)
        keyBytes[0] = primaryCode
        logProbs[0] = primaryRel
        var idsPacked = primaryCode.toLong() and 0xFFL
        var probsPacked = primaryRel.toLong() and 0xFFFFL
        var count = 1

        fun maybeAppend(code: Int, rawScore: Int) {
            if (code < 0 || count >= MAX_SPATIAL_CHOICES) return
            val rel = rawScore - maxScore
            if (rel < MAX_SPATIAL_PENALTY_MILLI) return
            val clamped = rel.coerceAtMost(0)
            keyBytes[count] = code
            logProbs[count] = clamped
            idsPacked = idsPacked or ((code.toLong() and 0xFFL) shl (count * 8))
            probsPacked = probsPacked or ((clamped.toLong() and 0xFFFFL) shl (count * 16))
            count++
        }
        maybeAppend(top0Code, top0Score)
        maybeAppend(top1Code, top1Score)
        maybeAppend(top2Code, top2Score)

        if (count == 1) {
            return SpatialKeyResolution.Exact(primaryKey)
        }
        return SpatialKeyResolution.Distribution(
            keyBytes = keyBytes,
            logProbsMilli = logProbs,
            count = count,
            idsPacked = idsPacked,
            probsPacked = probsPacked,
        )
    }
}
