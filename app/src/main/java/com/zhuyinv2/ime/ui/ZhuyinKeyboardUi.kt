package com.zhuyinv2.ime.ui

import android.view.HapticFeedbackConstants
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.zhuyinv2.ime.bridge.BopomofoSymbols
import com.zhuyinv2.ime.bridge.CandidateItem
import com.zhuyinv2.ime.bridge.ComposingSegment
import com.zhuyinv2.ime.bridge.DecodeSnapshot
import com.zhuyinv2.ime.bridge.KeySpec
import com.zhuyinv2.ime.bridge.KeyboardLayout
import com.zhuyinv2.ime.prefs.TouchCalibrator
import kotlin.math.abs
import kotlin.math.hypot

private const val LEFT_GRID_GROUP_WEIGHT = 3f
private const val RIGHT_ACTION_COLUMN_WEIGHT = 1.25f

private enum class KeyboardPanelMode {
    ZHUYIN,
    EXPANDED_CANDIDATES,
    NUMBER_PAD,
    PUNCTUATION_PAD,
}

/**
 * Layer 1 Lingxi-style minimalist clean nine-grid Zhuyin keyboard UI (Phase 2).
 *
 * Highlights:
 * - Idle state collapses top reading bar to 0dp; composing shows single-line clickable segments
 *   for on-spot reading replacement and session locking.
 * - Crisp thin vertical hairline dividers in LazyRow candidate bar + right-side 「⌄」 expand panel
 *   (grouped into 詞組 / 單字 with quick tone filter) + long-press candidate to forget/exclude.
 * - Unified 4-column grid alignment across all 4 rows (left 3x 1f + right 1.25f).
 * - 100% full visual keycaps + 0–20% invisible hitbox inset + 4-bucket 800-tap Gaussian spatial
 *   touch calibration + lift-off anti-slip hysteresis + native KEYBOARD_TAP haptics.
 * - One-handed gestures: Spacebar long-press horizontal drag moves cursor (locking out other keys);
 *   Backspace left-swipe clears composing or deletes previous word chunk.
 * - Number & Taiwan Punctuation sub-panels that cleanly commit pending composing text before inserting.
 */
@Composable
fun ZhuyinKeyboardRoot(
    layout: KeyboardLayout,
    hitboxInsetPercent: Int,
    keyboardHeightDp: Int,
    extraBottomMarginDp: Int,
    hapticEnabled: Boolean,
    touchCalibrator: TouchCalibrator,
    snapshot: DecodeSnapshot,
    isPrivateMode: Boolean,
    navBarBottomPx: Int,
    onFuzzyKey: (Char) -> Unit,
    onExactSymbol: (Int) -> Unit,
    onCycleTone: () -> Unit,
    onCandidateClick: (CandidateItem) -> Unit,
    onForgetCandidate: (String) -> Unit,
    onSegmentTap: (ComposingSegment) -> Unit,
    onClearFocusSpan: () -> Unit,
    onBackspace: () -> Unit,
    onBackspaceSwipeClear: () -> Unit,
    onClearComposing: () -> Unit,
    onCommitPrimaryOrSpace: () -> Unit,
    onCursorMove: (Int) -> Unit,
    onEnter: () -> Unit,
    onCommitRawSymbol: (String) -> Unit,
) {
    val palette = LocalKeyboardPalette.current
    val density = LocalDensity.current
    val hostView = LocalView.current
    val bottomPadding = with(density) { navBarBottomPx.coerceAtLeast(0).toDp() } +
        6.dp + extraBottomMarginDp.coerceIn(0, 24).dp

    var exactPickerKey by remember(layout) { mutableStateOf<KeySpec?>(null) }
    var panelMode by remember { mutableStateOf(KeyboardPanelMode.ZHUYIN) }
    var pendingForgetCandidate by remember { mutableStateOf<String?>(null) }
    var cursorDragging by remember { mutableStateOf(false) }

    val isComposing = snapshot.tokenCount > 0 || snapshot.composingReading.isNotEmpty()
    if (!isComposing && panelMode == KeyboardPanelMode.EXPANDED_CANDIDATES) {
        panelMode = KeyboardPanelMode.ZHUYIN
    }

    val triggerHaptic: () -> Unit = remember(hostView, hapticEnabled) {
        {
            if (hapticEnabled) {
                hostView.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
            }
        }
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(palette.boardBackground)
            .padding(bottom = bottomPadding),
    ) {
        // 1. Single-line composing reading & clickable segment bar (0dp when idle)
        if (isComposing) {
            SingleLineComposingBar(
                reading = snapshot.composingReading,
                segments = snapshot.segments,
                focusStart = snapshot.focusStart,
                focusEnd = snapshot.focusEnd,
                isPrivateMode = isPrivateMode,
                hasTokens = snapshot.tokenCount > 0,
                onSegmentTap = { seg ->
                    triggerHaptic()
                    exactPickerKey = null
                    pendingForgetCandidate = null
                    onSegmentTap(seg)
                },
                onClear = {
                    triggerHaptic()
                    exactPickerKey = null
                    pendingForgetCandidate = null
                    onClearComposing()
                },
            )
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(0.75.dp)
                    .background(palette.hairlineDivider)
            )
        }

        // 2. Top strip: Forget confirm / Exact picker / Candidate + quick-punct strip
        when {
            pendingForgetCandidate != null -> {
                ForgetConfirmStrip(
                    word = pendingForgetCandidate!!,
                    onConfirm = {
                        triggerHaptic()
                        val w = pendingForgetCandidate!!
                        pendingForgetCandidate = null
                        onForgetCandidate(w)
                    },
                    onCancel = { pendingForgetCandidate = null },
                )
            }
            exactPickerKey != null -> {
                ExactSymbolPickerStrip(
                    keySpec = exactPickerKey!!,
                    dimmingMask = snapshot.dimmingMask,
                    onSelectExact = { ch ->
                        triggerHaptic()
                        val symId = BopomofoSymbols.symbolIndex(ch)
                        if (symId >= 0) {
                            onExactSymbol(symId)
                        }
                        exactPickerKey = null
                    },
                    onDismiss = { exactPickerKey = null },
                )
            }
            else -> {
                CandidateStrip(
                    candidates = snapshot.candidates,
                    isFocusEditing = snapshot.isFocusEditing,
                    isExpanded = panelMode == KeyboardPanelMode.EXPANDED_CANDIDATES,
                    panelMode = panelMode,
                    onCandidateClick = { item ->
                        triggerHaptic()
                        if (panelMode == KeyboardPanelMode.EXPANDED_CANDIDATES) {
                            panelMode = KeyboardPanelMode.ZHUYIN
                        }
                        onCandidateClick(item)
                    },
                    onCandidateLongPress = { item ->
                        if (!isPrivateMode) {
                            triggerHaptic()
                            pendingForgetCandidate = item.text
                        }
                    },
                    onPunctuation = { punct ->
                        triggerHaptic()
                        onCommitRawSymbol(punct)
                    },
                    onToggleExpand = {
                        triggerHaptic()
                        panelMode = if (panelMode == KeyboardPanelMode.EXPANDED_CANDIDATES) {
                            KeyboardPanelMode.ZHUYIN
                        } else {
                            KeyboardPanelMode.EXPANDED_CANDIDATES
                        }
                    },
                    onToggleNumberPad = {
                        triggerHaptic()
                        panelMode = if (panelMode == KeyboardPanelMode.NUMBER_PAD) {
                            KeyboardPanelMode.ZHUYIN
                        } else {
                            KeyboardPanelMode.NUMBER_PAD
                        }
                    },
                    onTogglePunctPad = {
                        triggerHaptic()
                        panelMode = if (panelMode == KeyboardPanelMode.PUNCTUATION_PAD) {
                            KeyboardPanelMode.ZHUYIN
                        } else {
                            KeyboardPanelMode.PUNCTUATION_PAD
                        }
                    },
                    onExitFocusEdit = onClearFocusSpan,
                )
            }
        }

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(0.75.dp)
                .background(palette.hairlineDivider)
        )

        // 3. Main keyboard body (Zhuyin 4x4 grid / Expanded Candidate Grid / Number Pad / Punctuation Pad)
        val gridHeight = keyboardHeightDp.coerceIn(210, 310).dp
        val keyGap = 6.dp
        val insetFraction = (hitboxInsetPercent.coerceIn(0, 20)) / 100f

        when (panelMode) {
            KeyboardPanelMode.EXPANDED_CANDIDATES -> {
                ExpandedCandidateGrid(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(gridHeight),
                    candidates = snapshot.candidates,
                    isPrivateMode = isPrivateMode,
                    onCandidateClick = { item ->
                        triggerHaptic()
                        panelMode = KeyboardPanelMode.ZHUYIN
                        onCandidateClick(item)
                    },
                    onCandidateLongPress = { item ->
                        if (!isPrivateMode) {
                            triggerHaptic()
                            pendingForgetCandidate = item.text
                        }
                    },
                    onClose = {
                        triggerHaptic()
                        panelMode = KeyboardPanelMode.ZHUYIN
                    },
                )
            }
            KeyboardPanelMode.NUMBER_PAD -> {
                NumberPadGrid(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(gridHeight)
                        .padding(horizontal = 6.dp, vertical = 6.dp),
                    keyGap = keyGap,
                    insetFraction = insetFraction,
                    onSymbol = { sym ->
                        triggerHaptic()
                        onCommitRawSymbol(sym)
                    },
                    onBackspace = {
                        triggerHaptic()
                        onBackspace()
                    },
                    onEnter = {
                        triggerHaptic()
                        onEnter()
                    },
                    onSwitchToZhuyin = {
                        triggerHaptic()
                        panelMode = KeyboardPanelMode.ZHUYIN
                    },
                    onSwitchToPunct = {
                        triggerHaptic()
                        panelMode = KeyboardPanelMode.PUNCTUATION_PAD
                    },
                )
            }
            KeyboardPanelMode.PUNCTUATION_PAD -> {
                PunctuationPadGrid(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(gridHeight)
                        .padding(horizontal = 6.dp, vertical = 6.dp),
                    keyGap = keyGap,
                    insetFraction = insetFraction,
                    onSymbol = { sym ->
                        triggerHaptic()
                        onCommitRawSymbol(sym)
                    },
                    onBackspace = {
                        triggerHaptic()
                        onBackspace()
                    },
                    onSwitchToZhuyin = {
                        triggerHaptic()
                        panelMode = KeyboardPanelMode.ZHUYIN
                    },
                    onSwitchToNumber = {
                        triggerHaptic()
                        panelMode = KeyboardPanelMode.NUMBER_PAD
                    },
                )
            }
            KeyboardPanelMode.ZHUYIN -> {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(gridHeight)
                        .padding(horizontal = 6.dp, vertical = 6.dp),
                    verticalArrangement = Arrangement.spacedBy(keyGap),
                ) {
                    // Row 1: gridKeys[0..2] + Backspace (with left-swipe quick clear / delete word)
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(1f),
                        horizontalArrangement = Arrangement.spacedBy(keyGap),
                    ) {
                        Row(
                            modifier = Modifier
                                .weight(LEFT_GRID_GROUP_WEIGHT)
                                .fillMaxHeight(),
                            horizontalArrangement = Arrangement.spacedBy(keyGap),
                        ) {
                            for (colIdx in 0 until 3) {
                                val spec = layout.gridKeys[colIdx]
                                val bucket = touchCalibrator.bucketForGridCell(0, colIdx)
                                NineGridKeyCap(
                                    modifier = Modifier
                                        .weight(1f)
                                        .fillMaxHeight(),
                                    keySpec = spec,
                                    dimmingMask = snapshot.dimmingMask,
                                    insetFraction = insetFraction,
                                    bucket = bucket,
                                    touchCalibrator = touchCalibrator,
                                    isPrivateMode = isPrivateMode,
                                    disabled = cursorDragging,
                                    onTap = {
                                        triggerHaptic()
                                        exactPickerKey = null
                                        pendingForgetCandidate = null
                                        onFuzzyKey(spec.keyByte)
                                    },
                                    onLongPress = {
                                        triggerHaptic()
                                        exactPickerKey = spec
                                    },
                                )
                            }
                        }
                        BackspaceActionKeyCap(
                            modifier = Modifier
                                .weight(RIGHT_ACTION_COLUMN_WEIGHT)
                                .fillMaxHeight(),
                            insetFraction = insetFraction,
                            disabled = cursorDragging,
                            onTap = {
                                triggerHaptic()
                                exactPickerKey = null
                                pendingForgetCandidate = null
                                onBackspace()
                            },
                            onSwipeLeftOrLongPress = {
                                triggerHaptic()
                                exactPickerKey = null
                                pendingForgetCandidate = null
                                onBackspaceSwipeClear()
                            },
                        )
                    }

                    // Row 2: gridKeys[3..5] + Side Tone key (一 / 二 / 三 / 四 / 輕)
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(1f),
                        horizontalArrangement = Arrangement.spacedBy(keyGap),
                    ) {
                        Row(
                            modifier = Modifier
                                .weight(LEFT_GRID_GROUP_WEIGHT)
                                .fillMaxHeight(),
                            horizontalArrangement = Arrangement.spacedBy(keyGap),
                        ) {
                            for (colIdx in 3 until 6) {
                                val spec = layout.gridKeys[colIdx]
                                val bucket = touchCalibrator.bucketForGridCell(1, colIdx - 3)
                                NineGridKeyCap(
                                    modifier = Modifier
                                        .weight(1f)
                                        .fillMaxHeight(),
                                    keySpec = spec,
                                    dimmingMask = snapshot.dimmingMask,
                                    insetFraction = insetFraction,
                                    bucket = bucket,
                                    touchCalibrator = touchCalibrator,
                                    isPrivateMode = isPrivateMode,
                                    disabled = cursorDragging,
                                    onTap = {
                                        triggerHaptic()
                                        exactPickerKey = null
                                        pendingForgetCandidate = null
                                        onFuzzyKey(spec.keyByte)
                                    },
                                    onLongPress = {
                                        triggerHaptic()
                                        exactPickerKey = spec
                                    },
                                )
                            }
                        }
                        SideToneKeyCap(
                            modifier = Modifier
                                .weight(RIGHT_ACTION_COLUMN_WEIGHT)
                                .fillMaxHeight(),
                            activeTone = snapshot.activeTone,
                            validTonesMask = snapshot.validTonesMask,
                            hasTokens = snapshot.tokenCount > 0,
                            insetFraction = insetFraction,
                            disabled = cursorDragging,
                            onTap = {
                                triggerHaptic()
                                exactPickerKey = null
                                pendingForgetCandidate = null
                                onCycleTone()
                            },
                        )
                    }

                    // Row 3: gridKeys[6..8] + Contextual key (composing: 清空 / idle: 。)
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(1f),
                        horizontalArrangement = Arrangement.spacedBy(keyGap),
                    ) {
                        Row(
                            modifier = Modifier
                                .weight(LEFT_GRID_GROUP_WEIGHT)
                                .fillMaxHeight(),
                            horizontalArrangement = Arrangement.spacedBy(keyGap),
                        ) {
                            for (colIdx in 6 until 9) {
                                val spec = layout.gridKeys[colIdx]
                                val bucket = touchCalibrator.bucketForGridCell(2, colIdx - 6)
                                NineGridKeyCap(
                                    modifier = Modifier
                                        .weight(1f)
                                        .fillMaxHeight(),
                                    keySpec = spec,
                                    dimmingMask = snapshot.dimmingMask,
                                    insetFraction = insetFraction,
                                    bucket = bucket,
                                    touchCalibrator = touchCalibrator,
                                    isPrivateMode = isPrivateMode,
                                    disabled = cursorDragging,
                                    onTap = {
                                        triggerHaptic()
                                        exactPickerKey = null
                                        pendingForgetCandidate = null
                                        onFuzzyKey(spec.keyByte)
                                    },
                                    onLongPress = {
                                        triggerHaptic()
                                        exactPickerKey = spec
                                    },
                                )
                            }
                        }
                        ActionKeyCap(
                            modifier = Modifier
                                .weight(RIGHT_ACTION_COLUMN_WEIGHT)
                                .fillMaxHeight(),
                            label = if (snapshot.tokenCount > 0) "清空" else "。",
                            fontSizeSp = if (snapshot.tokenCount > 0) 15f else 19f,
                            backgroundColor = palette.keyActionSurface,
                            textColor = if (snapshot.tokenCount > 0) palette.textSecondary else palette.textPrimary,
                            insetFraction = insetFraction,
                            disabled = cursorDragging,
                            onTap = {
                                triggerHaptic()
                                if (snapshot.tokenCount > 0) {
                                    exactPickerKey = null
                                    pendingForgetCandidate = null
                                    onClearComposing()
                                } else {
                                    onCommitRawSymbol("。")
                                }
                            },
                        )
                    }

                    // Row 4: Strictly aligned 4-column bottom row + Spacebar cursor-drag + Enter (↵ / 送出)
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(1f),
                        horizontalArrangement = Arrangement.spacedBy(keyGap),
                    ) {
                        Row(
                            modifier = Modifier
                                .weight(LEFT_GRID_GROUP_WEIGHT)
                                .fillMaxHeight(),
                            horizontalArrangement = Arrangement.spacedBy(keyGap),
                        ) {
                            when (layout.extraBottomKeys.size) {
                                2 -> {
                                    // Daqian 11-key: Col 1 (1f) ㄈㄌㄝ | Col 2 (1f) ㄖㄥㄩ | Col 3 (1f) 空白
                                    val k0 = layout.extraBottomKeys[0]
                                    val kv = layout.extraBottomKeys[1]
                                    NineGridKeyCap(
                                        modifier = Modifier
                                            .weight(1f)
                                            .fillMaxHeight(),
                                        keySpec = k0,
                                        dimmingMask = snapshot.dimmingMask,
                                        insetFraction = insetFraction,
                                        bucket = touchCalibrator.bucketForGridCell(3, 0),
                                        touchCalibrator = touchCalibrator,
                                        isPrivateMode = isPrivateMode,
                                        disabled = cursorDragging,
                                        onTap = {
                                            triggerHaptic()
                                            exactPickerKey = null
                                            pendingForgetCandidate = null
                                            onFuzzyKey(k0.keyByte)
                                        },
                                        onLongPress = {
                                            triggerHaptic()
                                            exactPickerKey = k0
                                        },
                                    )
                                    NineGridKeyCap(
                                        modifier = Modifier
                                            .weight(1f)
                                            .fillMaxHeight(),
                                        keySpec = kv,
                                        dimmingMask = snapshot.dimmingMask,
                                        insetFraction = insetFraction,
                                        bucket = touchCalibrator.bucketForGridCell(3, 1),
                                        touchCalibrator = touchCalibrator,
                                        isPrivateMode = isPrivateMode,
                                        disabled = cursorDragging,
                                        onTap = {
                                            triggerHaptic()
                                            exactPickerKey = null
                                            pendingForgetCandidate = null
                                            onFuzzyKey(kv.keyByte)
                                        },
                                        onLongPress = {
                                            triggerHaptic()
                                            exactPickerKey = kv
                                        },
                                    )
                                    SpaceCursorKeyCap(
                                        modifier = Modifier
                                            .weight(1f)
                                            .fillMaxHeight(),
                                        label = when {
                                            cursorDragging -> "◀ 游標 ▶"
                                            snapshot.tokenCount > 0 -> "選字"
                                            else -> "空白"
                                        },
                                        insetFraction = insetFraction,
                                        allowCursorDrag = snapshot.tokenCount == 0,
                                        onCursorDragStateChange = { dragging ->
                                            if (dragging) triggerHaptic()
                                            cursorDragging = dragging
                                        },
                                        onCursorMove = { step ->
                                            triggerHaptic()
                                            onCursorMove(step)
                                        },
                                        onTap = {
                                            triggerHaptic()
                                            onCommitPrimaryOrSpace()
                                        },
                                    )
                                }
                                1 -> {
                                    // Nokia 10-key: Col 1 (1f) ㄢㄣㄤㄥㄦ | Col 2+3 (2f) 空白
                                    val k0 = layout.extraBottomKeys[0]
                                    NineGridKeyCap(
                                        modifier = Modifier
                                            .weight(1f)
                                            .fillMaxHeight(),
                                        keySpec = k0,
                                        dimmingMask = snapshot.dimmingMask,
                                        insetFraction = insetFraction,
                                        bucket = touchCalibrator.bucketForGridCell(3, 0),
                                        touchCalibrator = touchCalibrator,
                                        isPrivateMode = isPrivateMode,
                                        disabled = cursorDragging,
                                        onTap = {
                                            triggerHaptic()
                                            exactPickerKey = null
                                            pendingForgetCandidate = null
                                            onFuzzyKey(k0.keyByte)
                                        },
                                        onLongPress = {
                                            triggerHaptic()
                                            exactPickerKey = k0
                                        },
                                    )
                                    SpaceCursorKeyCap(
                                        modifier = Modifier
                                            .weight(2f)
                                            .fillMaxHeight(),
                                        label = when {
                                            cursorDragging -> "◀ 滑動移標 ▶"
                                            snapshot.tokenCount > 0 -> "選字"
                                            else -> "空白"
                                        },
                                        insetFraction = insetFraction,
                                        allowCursorDrag = snapshot.tokenCount == 0,
                                        onCursorDragStateChange = { dragging ->
                                            if (dragging) triggerHaptic()
                                            cursorDragging = dragging
                                        },
                                        onCursorMove = { step ->
                                            triggerHaptic()
                                            onCursorMove(step)
                                        },
                                        onTap = {
                                            triggerHaptic()
                                            onCommitPrimaryOrSpace()
                                        },
                                    )
                                }
                                else -> {
                                    // Orthogonal 9-key: Col 1+2+3 (3f) full-width 空白
                                    SpaceCursorKeyCap(
                                        modifier = Modifier
                                            .weight(3f)
                                            .fillMaxHeight(),
                                        label = when {
                                            cursorDragging -> "◀ 滑動移標 ▶"
                                            snapshot.tokenCount > 0 -> "選字"
                                            else -> "空白"
                                        },
                                        insetFraction = insetFraction,
                                        allowCursorDrag = snapshot.tokenCount == 0,
                                        onCursorDragStateChange = { dragging ->
                                            if (dragging) triggerHaptic()
                                            cursorDragging = dragging
                                        },
                                        onCursorMove = { step ->
                                            triggerHaptic()
                                            onCursorMove(step)
                                        },
                                        onTap = {
                                            triggerHaptic()
                                            onCommitPrimaryOrSpace()
                                        },
                                    )
                                }
                            }
                        }

                        // Col 4 (1.25f): Enter / Confirm
                        ActionKeyCap(
                            modifier = Modifier
                                .weight(RIGHT_ACTION_COLUMN_WEIGHT)
                                .fillMaxHeight(),
                            label = if (snapshot.tokenCount > 0) "送出" else "↵",
                            fontSizeSp = if (snapshot.tokenCount > 0) 16f else 20f,
                            backgroundColor = palette.keyPrimaryAccent,
                            textColor = palette.keyPrimaryOnAccent,
                            insetFraction = insetFraction,
                            disabled = cursorDragging,
                            onTap = {
                                triggerHaptic()
                                exactPickerKey = null
                                pendingForgetCandidate = null
                                onEnter()
                            },
                        )
                    }
                }
            }
        }
    }
}

/**
 * Single-line composing bar combining clickable segments (for on-spot reading replacement &
 * session locking) with clean primary Bopomofo reading. Strictly 1 line high, hidden when idle.
 */
@Composable
private fun SingleLineComposingBar(
    reading: String,
    segments: List<ComposingSegment>,
    focusStart: Int,
    focusEnd: Int,
    isPrivateMode: Boolean,
    hasTokens: Boolean,
    onSegmentTap: (ComposingSegment) -> Unit,
    onClear: () -> Unit,
) {
    val palette = LocalKeyboardPalette.current
    val scrollState = rememberScrollState()

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(30.dp)
            .background(palette.stripBackground)
            .padding(horizontal = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Row(
            modifier = Modifier
                .weight(1f)
                .horizontalScroll(scrollState),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            if (segments.isNotEmpty()) {
                segments.forEach { seg ->
                    val isFocused = focusStart == seg.startToken && focusEnd == seg.endToken
                    val chipBg = when {
                        isFocused -> palette.keyPrimaryAccent.copy(alpha = 0.18f)
                        seg.locked -> palette.keyActionSurface
                        else -> Color.Transparent
                    }
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(6.dp))
                            .background(chipBg)
                            .then(
                                if (isFocused) {
                                    Modifier.border(
                                        width = 1.dp,
                                        color = palette.keyPrimaryAccent,
                                        shape = RoundedCornerShape(6.dp),
                                    )
                                } else {
                                    Modifier
                                }
                            )
                            .clickable { onSegmentTap(seg) }
                            .padding(horizontal = 4.dp, vertical = 2.dp),
                    ) {
                        Text(
                            text = if (seg.locked) "${seg.text}·" else seg.text,
                            color = if (isFocused || seg.locked) palette.keyPrimaryAccent else palette.textPrimary,
                            fontSize = 13.sp,
                            fontWeight = if (isFocused || seg.locked) FontWeight.SemiBold else FontWeight.Medium,
                            maxLines = 1,
                            softWrap = false,
                        )
                    }
                }
                if (reading.isNotEmpty()) {
                    Text(
                        text = "｜$reading",
                        color = palette.textSecondary,
                        fontSize = 12.sp,
                        maxLines = 1,
                        softWrap = false,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            } else {
                Text(
                    text = reading,
                    color = palette.keyPrimaryAccent,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    softWrap = false,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        if (isPrivateMode) {
            Text(
                text = "無痕",
                color = palette.textSecondary,
                fontSize = 11.sp,
                maxLines = 1,
                modifier = Modifier.padding(start = 6.dp),
            )
        }
        if (hasTokens) {
            Text(
                text = "✕",
                color = palette.textSecondary,
                fontSize = 13.sp,
                maxLines = 1,
                modifier = Modifier
                    .padding(start = 8.dp)
                    .clickable(onClick = onClear),
            )
        }
    }
}

@Composable
private fun ForgetConfirmStrip(
    word: String,
    onConfirm: () -> Unit,
    onCancel: () -> Unit,
) {
    val palette = LocalKeyboardPalette.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(44.dp)
            .background(palette.stripBackground)
            .padding(horizontal = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Text(
            text = "忘記並排除「$word」？",
            color = palette.textPrimary,
            fontSize = 14.sp,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        Box(
            modifier = Modifier
                .clip(RoundedCornerShape(8.dp))
                .background(palette.keyPrimaryAccent)
                .clickable(onClick = onConfirm)
                .padding(horizontal = 12.dp, vertical = 6.dp),
        ) {
            Text(
                text = "忘記",
                color = palette.keyPrimaryOnAccent,
                fontSize = 13.sp,
                fontWeight = FontWeight.SemiBold,
            )
        }
        Text(
            text = "取消",
            color = palette.textSecondary,
            fontSize = 13.sp,
            modifier = Modifier
                .clickable(onClick = onCancel)
                .padding(horizontal = 6.dp, vertical = 6.dp),
        )
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun CandidateStrip(
    candidates: List<CandidateItem>,
    isFocusEditing: Boolean,
    isExpanded: Boolean,
    panelMode: KeyboardPanelMode,
    onCandidateClick: (CandidateItem) -> Unit,
    onCandidateLongPress: (CandidateItem) -> Unit,
    onPunctuation: (String) -> Unit,
    onToggleExpand: () -> Unit,
    onToggleNumberPad: () -> Unit,
    onTogglePunctPad: () -> Unit,
    onExitFocusEdit: () -> Unit,
) {
    val palette = LocalKeyboardPalette.current
    val quickPuncts = remember { listOf("，", "。", "？", "！", "、", "：", "；", "…") }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(44.dp)
            .background(palette.stripBackground),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (candidates.isEmpty()) {
            // Idle strip: compact 123 / 符 toggles + quick punctuation LazyRow
            Box(
                modifier = Modifier
                    .fillMaxHeight()
                    .clickable(onClick = onToggleNumberPad)
                    .padding(horizontal = 12.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = if (panelMode == KeyboardPanelMode.NUMBER_PAD) "注音" else "123",
                    color = if (panelMode == KeyboardPanelMode.NUMBER_PAD) palette.keyPrimaryAccent else palette.textPrimary,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Medium,
                )
            }
            Box(
                modifier = Modifier
                    .width(0.75.dp)
                    .height(20.dp)
                    .background(palette.hairlineDivider)
            )
            Box(
                modifier = Modifier
                    .fillMaxHeight()
                    .clickable(onClick = onTogglePunctPad)
                    .padding(horizontal = 12.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = if (panelMode == KeyboardPanelMode.PUNCTUATION_PAD) "注音" else "符",
                    color = if (panelMode == KeyboardPanelMode.PUNCTUATION_PAD) palette.keyPrimaryAccent else palette.textPrimary,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Medium,
                )
            }
            Box(
                modifier = Modifier
                    .width(0.75.dp)
                    .height(20.dp)
                    .background(palette.hairlineDivider)
            )
            LazyRow(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight(),
                contentPadding = PaddingValues(horizontal = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                itemsIndexed(quickPuncts) { idx, punct ->
                    if (idx > 0) {
                        Box(
                            modifier = Modifier
                                .width(0.75.dp)
                                .height(20.dp)
                                .background(palette.hairlineDivider)
                        )
                    }
                    Box(
                        modifier = Modifier
                            .fillMaxHeight()
                            .clickable { onPunctuation(punct) }
                            .padding(horizontal = 14.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = punct,
                            color = palette.textSecondary,
                            fontSize = 17.sp,
                            maxLines = 1,
                        )
                    }
                }
            }
        } else {
            if (isFocusEditing) {
                Box(
                    modifier = Modifier
                        .fillMaxHeight()
                        .clickable(onClick = onExitFocusEdit)
                        .padding(horizontal = 10.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = "改音",
                        color = palette.keyPrimaryAccent,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
                Box(
                    modifier = Modifier
                        .width(0.75.dp)
                        .height(20.dp)
                        .background(palette.hairlineDivider)
                )
            }
            LazyRow(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight(),
                contentPadding = PaddingValues(horizontal = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                itemsIndexed(
                    items = candidates,
                    key = { idx, item -> "${idx}_${item.text}_${item.consumedTokens}" },
                ) { idx, item ->
                    if (idx > 0) {
                        Box(
                            modifier = Modifier
                                .width(1.dp)
                                .height(22.dp)
                                .background(palette.hairlineDivider)
                        )
                    }
                    Box(
                        modifier = Modifier
                            .fillMaxHeight()
                            .combinedClickable(
                                onClick = { onCandidateClick(item) },
                                onLongClick = { onCandidateLongPress(item) },
                            )
                            .padding(horizontal = 14.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = if (item.isCorrection) "${item.text}*" else item.text,
                            color = if (idx == 0) palette.keyPrimaryAccent else palette.textPrimary,
                            fontSize = 18.sp,
                            fontWeight = if (idx == 0) FontWeight.SemiBold else FontWeight.Normal,
                            maxLines = 1,
                            softWrap = false,
                        )
                    }
                }
            }
            // Right-side expand toggle button 「⌄ / ⌃」
            Box(
                modifier = Modifier
                    .width(0.75.dp)
                    .height(22.dp)
                    .background(palette.hairlineDivider)
            )
            Box(
                modifier = Modifier
                    .width(42.dp)
                    .fillMaxHeight()
                    .clickable(onClick = onToggleExpand),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = if (isExpanded) "⌃" else "⌄",
                    color = palette.textSecondary,
                    fontSize = 18.sp,
                    fontWeight = FontWeight.Medium,
                )
            }
        }
    }
}

/**
 * Expanded candidate grid categorized into 「詞組」 (phrases) and 「單字」 (single chars)
 * with a quick tone filter bar and long-press forget support.
 */
@OptIn(ExperimentalLayoutApi::class, ExperimentalFoundationApi::class)
@Composable
private fun ExpandedCandidateGrid(
    modifier: Modifier,
    candidates: List<CandidateItem>,
    isPrivateMode: Boolean,
    onCandidateClick: (CandidateItem) -> Unit,
    onCandidateLongPress: (CandidateItem) -> Unit,
    onClose: () -> Unit,
) {
    val palette = LocalKeyboardPalette.current
    var selectedToneFilter by remember { mutableIntStateOf(0) } // 0 = 全部, 1..5 = 一..輕
    val toneFilters = remember {
        listOf(0 to "全部", 1 to "一", 2 to "二", 3 to "三", 4 to "四", 5 to "輕")
    }

    val filtered = remember(candidates, selectedToneFilter) {
        if (selectedToneFilter == 0) {
            candidates
        } else {
            candidates.filter { c -> matchesToneFilter(c.reading, selectedToneFilter) }
        }
    }
    val phrases = remember(filtered) { filtered.filter { it.text.length >= 2 } }
    val singles = remember(filtered) { filtered.filter { it.text.length == 1 } }

    Column(
        modifier = modifier
            .background(palette.boardBackground)
            .padding(horizontal = 8.dp, vertical = 6.dp),
    ) {
        // Quick tone filter bar
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            toneFilters.forEach { (toneId, label) ->
                val active = selectedToneFilter == toneId
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(8.dp))
                        .background(if (active) palette.keyPrimaryAccent else palette.keyActionSurface)
                        .clickable { selectedToneFilter = toneId }
                        .padding(horizontal = 10.dp, vertical = 5.dp),
                ) {
                    Text(
                        text = label,
                        color = if (active) palette.keyPrimaryOnAccent else palette.textPrimary,
                        fontSize = 12.sp,
                        fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
                    )
                }
            }
            Spacer(modifier = Modifier.weight(1f))
            Text(
                text = "收合",
                color = palette.textSecondary,
                fontSize = 12.sp,
                modifier = Modifier
                    .clickable(onClick = onClose)
                    .padding(horizontal = 6.dp, vertical = 4.dp),
            )
        }

        Spacer(modifier = Modifier.height(6.dp))

        Column(
            modifier = Modifier
                .weight(1f)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (phrases.isNotEmpty()) {
                Text(
                    text = "詞組",
                    color = palette.textSecondary,
                    fontSize = 11.sp,
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    phrases.forEach { item ->
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(8.dp))
                                .background(palette.keySurface)
                                .combinedClickable(
                                    onClick = { onCandidateClick(item) },
                                    onLongClick = {
                                        if (!isPrivateMode) onCandidateLongPress(item)
                                    },
                                )
                                .padding(horizontal = 12.dp, vertical = 8.dp),
                        ) {
                            Text(
                                text = item.text,
                                color = palette.textPrimary,
                                fontSize = 16.sp,
                                maxLines = 1,
                            )
                        }
                    }
                }
            }

            if (singles.isNotEmpty()) {
                Text(
                    text = "單字",
                    color = palette.textSecondary,
                    fontSize = 11.sp,
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    singles.forEach { item ->
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(8.dp))
                                .background(palette.keySurface)
                                .combinedClickable(
                                    onClick = { onCandidateClick(item) },
                                    onLongClick = {
                                        if (!isPrivateMode) onCandidateLongPress(item)
                                    },
                                )
                                .padding(horizontal = 14.dp, vertical = 8.dp),
                        ) {
                            Text(
                                text = item.text,
                                color = palette.textPrimary,
                                fontSize = 17.sp,
                                maxLines = 1,
                            )
                        }
                    }
                }
            }

            if (phrases.isEmpty() && singles.isEmpty()) {
                Text(
                    text = "此聲調無符合候選",
                    color = palette.textSecondary,
                    fontSize = 13.sp,
                    modifier = Modifier.padding(top = 12.dp),
                )
            }
        }
    }
}

private fun matchesToneFilter(reading: String, toneId: Int): Boolean {
    val firstSyl = reading.trim().substringBefore(' ')
    if (firstSyl.isEmpty()) return true
    return when (toneId) {
        1 -> !firstSyl.contains('ˊ') && !firstSyl.contains('ˇ') && !firstSyl.contains('ˋ') && !firstSyl.contains('˙')
        2 -> firstSyl.contains('ˊ')
        3 -> firstSyl.contains('ˇ')
        4 -> firstSyl.contains('ˋ')
        5 -> firstSyl.contains('˙')
        else -> true
    }
}

@Composable
private fun NumberPadGrid(
    modifier: Modifier,
    keyGap: androidx.compose.ui.unit.Dp,
    insetFraction: Float,
    onSymbol: (String) -> Unit,
    onBackspace: () -> Unit,
    onEnter: () -> Unit,
    onSwitchToZhuyin: () -> Unit,
    onSwitchToPunct: () -> Unit,
) {
    val palette = LocalKeyboardPalette.current
    val rows = remember {
        listOf(
            listOf("1", "2", "3"),
            listOf("4", "5", "6"),
            listOf("7", "8", "9"),
        )
    }

    Column(
        modifier = modifier,
        verticalArrangement = Arrangement.spacedBy(keyGap),
    ) {
        rows.forEachIndexed { rIdx, digits ->
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
                horizontalArrangement = Arrangement.spacedBy(keyGap),
            ) {
                Row(
                    modifier = Modifier
                        .weight(LEFT_GRID_GROUP_WEIGHT)
                        .fillMaxHeight(),
                    horizontalArrangement = Arrangement.spacedBy(keyGap),
                ) {
                    digits.forEach { d ->
                        ActionKeyCap(
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxHeight(),
                            label = d,
                            fontSizeSp = 20f,
                            backgroundColor = palette.keySurface,
                            textColor = palette.textPrimary,
                            insetFraction = insetFraction,
                            onTap = { onSymbol(d) },
                        )
                    }
                }
                when (rIdx) {
                    0 -> ActionKeyCap(
                        modifier = Modifier
                            .weight(RIGHT_ACTION_COLUMN_WEIGHT)
                            .fillMaxHeight(),
                        label = "⌫",
                        fontSizeSp = 20f,
                        backgroundColor = palette.keyActionSurface,
                        textColor = palette.textPrimary,
                        insetFraction = insetFraction,
                        onTap = onBackspace,
                    )
                    1 -> ActionKeyCap(
                        modifier = Modifier
                            .weight(RIGHT_ACTION_COLUMN_WEIGHT)
                            .fillMaxHeight(),
                        label = ".",
                        fontSizeSp = 20f,
                        backgroundColor = palette.keyActionSurface,
                        textColor = palette.textPrimary,
                        insetFraction = insetFraction,
                        onTap = { onSymbol(".") },
                    )
                    else -> ActionKeyCap(
                        modifier = Modifier
                            .weight(RIGHT_ACTION_COLUMN_WEIGHT)
                            .fillMaxHeight(),
                        label = "符",
                        fontSizeSp = 15f,
                        backgroundColor = palette.keyActionSurface,
                        textColor = palette.textPrimary,
                        insetFraction = insetFraction,
                        onTap = onSwitchToPunct,
                    )
                }
            }
        }
        // Row 4: 注音 | 0 | 空白 | ↵
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f),
            horizontalArrangement = Arrangement.spacedBy(keyGap),
        ) {
            Row(
                modifier = Modifier
                    .weight(LEFT_GRID_GROUP_WEIGHT)
                    .fillMaxHeight(),
                horizontalArrangement = Arrangement.spacedBy(keyGap),
            ) {
                ActionKeyCap(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight(),
                    label = "注音",
                    fontSizeSp = 15f,
                    backgroundColor = palette.keyActionSurface,
                    textColor = palette.keyPrimaryAccent,
                    insetFraction = insetFraction,
                    onTap = onSwitchToZhuyin,
                )
                ActionKeyCap(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight(),
                    label = "0",
                    fontSizeSp = 20f,
                    backgroundColor = palette.keySurface,
                    textColor = palette.textPrimary,
                    insetFraction = insetFraction,
                    onTap = { onSymbol("0") },
                )
                ActionKeyCap(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight(),
                    label = "空白",
                    fontSizeSp = 15f,
                    backgroundColor = palette.keyActionSurface,
                    textColor = palette.textPrimary,
                    insetFraction = insetFraction,
                    onTap = { onSymbol(" ") },
                )
            }
            ActionKeyCap(
                modifier = Modifier
                    .weight(RIGHT_ACTION_COLUMN_WEIGHT)
                    .fillMaxHeight(),
                label = "↵",
                fontSizeSp = 20f,
                backgroundColor = palette.keyPrimaryAccent,
                textColor = palette.keyPrimaryOnAccent,
                insetFraction = insetFraction,
                onTap = onEnter,
            )
        }
    }
}

@Composable
private fun PunctuationPadGrid(
    modifier: Modifier,
    keyGap: androidx.compose.ui.unit.Dp,
    insetFraction: Float,
    onSymbol: (String) -> Unit,
    onBackspace: () -> Unit,
    onSwitchToZhuyin: () -> Unit,
    onSwitchToNumber: () -> Unit,
) {
    val palette = LocalKeyboardPalette.current
    val rows = remember {
        listOf(
            listOf("，", "。", "？", "！"),
            listOf("、", "：", "；", "…"),
            listOf("「", "」", "（", "）"),
        )
    }

    Column(
        modifier = modifier,
        verticalArrangement = Arrangement.spacedBy(keyGap),
    ) {
        rows.forEach { syms ->
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
                horizontalArrangement = Arrangement.spacedBy(keyGap),
            ) {
                syms.forEach { s ->
                    ActionKeyCap(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxHeight(),
                        label = s,
                        fontSizeSp = 19f,
                        backgroundColor = palette.keySurface,
                        textColor = palette.textPrimary,
                        insetFraction = insetFraction,
                        onTap = { onSymbol(s) },
                    )
                }
            }
        }
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f),
            horizontalArrangement = Arrangement.spacedBy(keyGap),
        ) {
            ActionKeyCap(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight(),
                label = "注音",
                fontSizeSp = 15f,
                backgroundColor = palette.keyActionSurface,
                textColor = palette.keyPrimaryAccent,
                insetFraction = insetFraction,
                onTap = onSwitchToZhuyin,
            )
            ActionKeyCap(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight(),
                label = "123",
                fontSizeSp = 15f,
                backgroundColor = palette.keyActionSurface,
                textColor = palette.textPrimary,
                insetFraction = insetFraction,
                onTap = onSwitchToNumber,
            )
            ActionKeyCap(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight(),
                label = "—",
                fontSizeSp = 18f,
                backgroundColor = palette.keySurface,
                textColor = palette.textPrimary,
                insetFraction = insetFraction,
                onTap = { onSymbol("—") },
            )
            ActionKeyCap(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight(),
                label = "⌫",
                fontSizeSp = 20f,
                backgroundColor = palette.keyActionSurface,
                textColor = palette.textPrimary,
                insetFraction = insetFraction,
                onTap = onBackspace,
            )
        }
    }
}

@Composable
private fun ExactSymbolPickerStrip(
    keySpec: KeySpec,
    dimmingMask: Long,
    onSelectExact: (Char) -> Unit,
    onDismiss: () -> Unit,
) {
    val palette = LocalKeyboardPalette.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(44.dp)
            .background(palette.stripBackground)
            .padding(horizontal = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            text = "精確：",
            color = palette.textSecondary,
            fontSize = 12.sp,
            maxLines = 1,
        )
        keySpec.symbols.forEach { sym ->
            val bright = BopomofoSymbols.isSymbolBright(dimmingMask, sym)
            Box(
                modifier = Modifier
                    .height(34.dp)
                    .clip(RoundedCornerShape(8.dp))
                    .background(palette.keyActionSurface)
                    .clickable { onSelectExact(sym) }
                    .padding(horizontal = 14.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = sym.toString(),
                    color = if (bright) palette.textPrimary else palette.textDimmed,
                    fontSize = 18.sp,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                )
            }
        }
        Spacer(modifier = Modifier.weight(1f))
        Text(
            text = "取消",
            color = palette.textSecondary,
            fontSize = 13.sp,
            modifier = Modifier
                .clickable(onClick = onDismiss)
                .padding(horizontal = 6.dp),
        )
    }
}

@Composable
private fun NineGridKeyCap(
    modifier: Modifier,
    keySpec: KeySpec,
    dimmingMask: Long,
    insetFraction: Float,
    bucket: Int,
    touchCalibrator: TouchCalibrator,
    isPrivateMode: Boolean,
    disabled: Boolean,
    onTap: () -> Unit,
    onLongPress: () -> Unit,
) {
    val palette = LocalKeyboardPalette.current
    var pressed by remember { mutableStateOf(false) }

    Box(
        modifier = modifier
            .clip(RoundedCornerShape(10.dp))
            .background(if (pressed) palette.keySurfacePressed else palette.keySurface)
            .antiSlipInsetGesture(
                insetFraction = insetFraction,
                bucket = bucket,
                touchCalibrator = touchCalibrator,
                isPrivateMode = isPrivateMode,
                disabled = disabled,
                onPressedChange = { pressed = it },
                onTap = onTap,
                onLongPress = onLongPress,
            ),
        contentAlignment = Alignment.Center,
    ) {
        Row(
            horizontalArrangement = Arrangement.spacedBy(2.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            keySpec.symbols.forEach { ch ->
                val isLegal = BopomofoSymbols.isSymbolBright(dimmingMask, ch)
                Text(
                    text = ch.toString(),
                    color = if (isLegal) palette.textPrimary else palette.textDimmed,
                    fontSize = if (keySpec.symbols.length >= 5) 16.sp else 19.sp,
                    fontWeight = if (isLegal) FontWeight.Medium else FontWeight.Normal,
                    maxLines = 1,
                )
            }
        }
    }
}

@Composable
private fun SideToneKeyCap(
    modifier: Modifier,
    activeTone: Int,
    validTonesMask: Int,
    hasTokens: Boolean,
    insetFraction: Float,
    disabled: Boolean,
    onTap: () -> Unit,
) {
    val palette = LocalKeyboardPalette.current
    var pressed by remember { mutableStateOf(false) }
    val toneLabels = remember { listOf(1 to "一", 2 to "二", 3 to "三", 4 to "四", 5 to "輕") }

    Box(
        modifier = modifier
            .clip(RoundedCornerShape(10.dp))
            .background(if (pressed) palette.keySurfacePressed else palette.keyActionSurface)
            .antiSlipInsetGesture(
                insetFraction = insetFraction,
                bucket = -1,
                touchCalibrator = null,
                isPrivateMode = true,
                disabled = disabled,
                onPressedChange = { pressed = it },
                onTap = onTap,
                onLongPress = null,
            ),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
        ) {
            Text(
                text = if (activeTone in 1..5) {
                    toneLabels[activeTone - 1].second + "聲"
                } else {
                    "聲調"
                },
                color = if (activeTone in 1..5) palette.keyPrimaryAccent else palette.textPrimary,
                fontSize = 13.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
            )
            Spacer(modifier = Modifier.height(3.dp))
            Row(
                horizontalArrangement = Arrangement.spacedBy(2.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                toneLabels.forEach { (toneId, label) ->
                    val legal = !hasTokens || (validTonesMask and (1 shl (toneId - 1))) != 0
                    val selected = activeTone == toneId
                    Text(
                        text = label,
                        color = when {
                            selected -> palette.keyPrimaryAccent
                            legal -> palette.textSecondary
                            else -> palette.textDimmed
                        },
                        fontSize = 11.sp,
                        fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal,
                        maxLines = 1,
                    )
                }
            }
        }
    }
}

/**
 * Spacebar supporting tap-to-commit/space AND long-press horizontal drag to move cursor
 * while blocking accidental taps on other keys during drag.
 */
@Composable
private fun SpaceCursorKeyCap(
    modifier: Modifier,
    label: String,
    insetFraction: Float,
    allowCursorDrag: Boolean,
    onCursorDragStateChange: (Boolean) -> Unit,
    onCursorMove: (Int) -> Unit,
    onTap: () -> Unit,
) {
    val palette = LocalKeyboardPalette.current
    var pressed by remember { mutableStateOf(false) }
    val stepPx = with(LocalDensity.current) { 14.dp.toPx() }

    Box(
        modifier = modifier
            .clip(RoundedCornerShape(10.dp))
            .background(if (pressed) palette.keySurfacePressed else palette.keyActionSurface)
            .pointerInput(insetFraction, allowCursorDrag, stepPx, onTap, onCursorMove) {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    val w = size.width.toFloat().coerceAtLeast(1f)
                    val h = size.height.toFloat().coerceAtLeast(1f)
                    val insetX = w * insetFraction
                    val insetY = h * insetFraction
                    if (down.position.x < insetX || down.position.x > w - insetX ||
                        down.position.y < insetY || down.position.y > h - insetY
                    ) {
                        return@awaitEachGesture
                    }

                    pressed = true
                    val downTime = down.uptimeMillis
                    var lastX = down.position.x
                    var accumDx = 0f
                    var inCursorMode = false
                    var movedOutOfSlip = false

                    try {
                        while (true) {
                            val event = awaitPointerEvent(PointerEventPass.Main)
                            val change = event.changes.firstOrNull { it.id == down.id } ?: break
                            val cur = change.position
                            val elapsed = change.uptimeMillis - downTime

                            if (!inCursorMode && allowCursorDrag && elapsed >= 220L) {
                                inCursorMode = true
                                lastX = cur.x
                                accumDx = 0f
                                onCursorDragStateChange(true)
                            }

                            if (inCursorMode) {
                                change.consume()
                                val dx = cur.x - lastX
                                lastX = cur.x
                                accumDx += dx
                                if (abs(accumDx) >= stepPx) {
                                    val steps = (accumDx / stepPx).toInt()
                                    if (steps != 0) {
                                        onCursorMove(steps)
                                        accumDx -= steps * stepPx
                                    }
                                }
                            } else {
                                val slipX = w * 0.28f
                                val slipY = h * 0.28f
                                movedOutOfSlip = cur.x < -slipX || cur.x > w + slipX ||
                                    cur.y < -slipY || cur.y > h + slipY
                            }

                            if (!change.pressed) {
                                if (!inCursorMode && !movedOutOfSlip) {
                                    onTap()
                                }
                                break
                            }
                        }
                    } finally {
                        pressed = false
                        if (inCursorMode) {
                            onCursorDragStateChange(false)
                        }
                    }
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            color = palette.textPrimary,
            fontSize = 15.sp,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
        )
    }
}

/**
 * Backspace key supporting tap-to-delete AND left-swipe (>= 36dp) or long-press quick clear/delete word.
 */
@Composable
private fun BackspaceActionKeyCap(
    modifier: Modifier,
    insetFraction: Float,
    disabled: Boolean,
    onTap: () -> Unit,
    onSwipeLeftOrLongPress: () -> Unit,
) {
    val palette = LocalKeyboardPalette.current
    var pressed by remember { mutableStateOf(false) }
    val swipeThresholdPx = with(LocalDensity.current) { 36.dp.toPx() }

    Box(
        modifier = modifier
            .clip(RoundedCornerShape(10.dp))
            .background(if (pressed) palette.keySurfacePressed else palette.keyActionSurface)
            .pointerInput(insetFraction, disabled, swipeThresholdPx, onTap, onSwipeLeftOrLongPress) {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    if (disabled) return@awaitEachGesture
                    val w = size.width.toFloat().coerceAtLeast(1f)
                    val h = size.height.toFloat().coerceAtLeast(1f)
                    val insetX = w * insetFraction
                    val insetY = h * insetFraction
                    if (down.position.x < insetX || down.position.x > w - insetX ||
                        down.position.y < insetY || down.position.y > h - insetY
                    ) {
                        return@awaitEachGesture
                    }

                    pressed = true
                    val downTime = down.uptimeMillis
                    val downX = down.position.x
                    val downY = down.position.y
                    var specialFired = false

                    try {
                        while (true) {
                            val event = awaitPointerEvent(PointerEventPass.Main)
                            val change = event.changes.firstOrNull { it.id == down.id } ?: break
                            val cur = change.position
                            val dx = cur.x - downX
                            val dy = cur.y - downY

                            if (!specialFired && dx <= -swipeThresholdPx && abs(dy) < swipeThresholdPx) {
                                specialFired = true
                                change.consume()
                                onSwipeLeftOrLongPress()
                                break
                            }
                            val elapsed = change.uptimeMillis - downTime
                            if (!specialFired && elapsed >= 360L && hypot(dx.toDouble(), dy.toDouble()) < 24.0) {
                                specialFired = true
                                onSwipeLeftOrLongPress()
                                break
                            }
                            if (!change.pressed) {
                                if (!specialFired) {
                                    onTap()
                                }
                                break
                            }
                        }
                    } finally {
                        pressed = false
                    }
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = "⌫",
            color = palette.textPrimary,
            fontSize = 20.sp,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
        )
    }
}

@Composable
private fun ActionKeyCap(
    modifier: Modifier,
    label: String,
    backgroundColor: Color,
    textColor: Color,
    insetFraction: Float,
    fontSizeSp: Float = 15f,
    disabled: Boolean = false,
    onTap: () -> Unit,
    onLongPress: (() -> Unit)? = null,
) {
    val palette = LocalKeyboardPalette.current
    var pressed by remember { mutableStateOf(false) }

    Box(
        modifier = modifier
            .clip(RoundedCornerShape(10.dp))
            .background(if (pressed) palette.keySurfacePressed else backgroundColor)
            .antiSlipInsetGesture(
                insetFraction = insetFraction,
                bucket = -1,
                touchCalibrator = null,
                isPrivateMode = true,
                disabled = disabled,
                onPressedChange = { pressed = it },
                onTap = onTap,
                onLongPress = onLongPress,
            ),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            color = textColor,
            fontSize = fontSizeSp.sp,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
        )
    }
}

/**
 * Custom pointer gesture modifier combining:
 * 1. 4-bucket unordered Gaussian spatial touch offset compensation (`TouchCalibrator`).
 * 2. Invisible hitbox inset (`insetFraction`, 0.0–0.20) on initial touch-down.
 * 3. Lift-off anti-slip hysteresis (+28% outer release margin).
 * 4. Optional long-press detection (>= 320 ms) for exact Bopomofo symbol picker.
 */
private fun Modifier.antiSlipInsetGesture(
    insetFraction: Float,
    bucket: Int,
    touchCalibrator: TouchCalibrator?,
    isPrivateMode: Boolean,
    disabled: Boolean,
    onPressedChange: (Boolean) -> Unit,
    onTap: () -> Unit,
    onLongPress: (() -> Unit)?,
): Modifier = pointerInput(insetFraction, bucket, isPrivateMode, disabled, onTap, onLongPress) {
    awaitEachGesture {
        val down = awaitFirstDown(requireUnconsumed = false)
        if (disabled) return@awaitEachGesture
        val w = size.width.toFloat().coerceAtLeast(1f)
        val h = size.height.toFloat().coerceAtLeast(1f)
        val insetX = w * insetFraction
        val insetY = h * insetFraction

        val rawP = down.position
        val (adjX, adjY) = if (touchCalibrator != null && bucket >= 0) {
            touchCalibrator.adjustTouch(bucket, rawP.x, rawP.y, w, h)
        } else {
            rawP.x to rawP.y
        }

        // Enforce invisible hitbox inset on spatially calibrated touch-down point
        if (adjX < insetX || adjX > w - insetX || adjY < insetY || adjY > h - insetY) {
            return@awaitEachGesture
        }

        val downTime = down.uptimeMillis
        val downPos = rawP
        var longPressTriggered = false
        onPressedChange(true)

        val slipMarginX = w * 0.28f
        val slipMarginY = h * 0.28f
        var withinHysteresis = true

        try {
            while (true) {
                val event = awaitPointerEvent(PointerEventPass.Main)
                val change = event.changes.firstOrNull { it.id == down.id } ?: break
                val cur = change.position
                val insideReleaseBox = cur.x >= -slipMarginX &&
                    cur.x <= w + slipMarginX &&
                    cur.y >= -slipMarginY &&
                    cur.y <= h + slipMarginY
                withinHysteresis = insideReleaseBox

                if (!change.pressed) {
                    if (!longPressTriggered && withinHysteresis) {
                        if (touchCalibrator != null && bucket >= 0) {
                            val dxNorm = (downPos.x - w * 0.5f) / w
                            val dyNorm = (downPos.y - h * 0.5f) / h
                            touchCalibrator.recordTap(bucket, dxNorm, dyNorm, isPrivateMode)
                        }
                        onTap()
                    }
                    break
                }

                val elapsed = change.uptimeMillis - downTime
                val moved = hypot((cur.x - downPos.x).toDouble(), (cur.y - downPos.y).toDouble())
                if (onLongPress != null && !longPressTriggered && elapsed >= 320L && moved < 24.0) {
                    longPressTriggered = true
                    onLongPress()
                    break
                }
            }
        } finally {
            onPressedChange(false)
        }
    }
}
