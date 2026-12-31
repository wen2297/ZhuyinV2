package com.zhuyinv2.ime.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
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
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.zhuyinv2.ime.bridge.BopomofoSymbols
import com.zhuyinv2.ime.bridge.CandidateItem
import com.zhuyinv2.ime.bridge.DecodeSnapshot
import com.zhuyinv2.ime.bridge.KeySpec
import com.zhuyinv2.ime.bridge.KeyboardLayout
import kotlin.math.hypot

private const val LEFT_GRID_GROUP_WEIGHT = 3f
private const val RIGHT_ACTION_COLUMN_WEIGHT = 1.25f

/**
 * Layer 1 Lingxi-style minimalist clean nine-grid Zhuyin keyboard UI.
 *
 * Design highlights:
 * - Idle state collapses top reading bar to 0dp (no static title bar); single-line
 *   primary Bopomofo reading bar appears only while composing.
 * - Crisp thin vertical hairline dividers in LazyRow candidate bar (4–5 candidates visible).
 * - Unified 4-column grid alignment across all 4 rows (left 3 columns 1f each, right action column 1.25f).
 * - 100% full visual keycaps with configurable 0–20% invisible hitbox inset (default 5%)
 *   and touch-up anti-slip hysteresis.
 * - Real-time Phonological Dimming on individual Bopomofo symbols (keys never lock or move).
 * - Side tone key labeled 「一 / 二 / 三 / 四 / 輕」 with illegal-tone skipping.
 * - Single authoritative bottom inset padding from ViewCompat WindowInsetsCompat listener
 *   applied AFTER root background so background extends behind system gesture bar cleanly.
 */
@Composable
fun ZhuyinKeyboardRoot(
    layout: KeyboardLayout,
    hitboxInsetPercent: Int,
    snapshot: DecodeSnapshot,
    isPrivateMode: Boolean,
    navBarBottomPx: Int,
    onFuzzyKey: (Char) -> Unit,
    onExactSymbol: (Int) -> Unit,
    onCycleTone: () -> Unit,
    onCandidateClick: (CandidateItem) -> Unit,
    onBackspace: () -> Unit,
    onClearComposing: () -> Unit,
    onCommitPrimaryOrSpace: () -> Unit,
    onEnter: () -> Unit,
    onPunctuation: (String) -> Unit,
) {
    val palette = LocalKeyboardPalette.current
    val density = LocalDensity.current
    val bottomPadding = with(density) { navBarBottomPx.coerceAtLeast(0).toDp() } + 6.dp
    var exactPickerKey by remember(layout) { mutableStateOf<KeySpec?>(null) }

    val isComposing = snapshot.tokenCount > 0 || snapshot.composingReading.isNotEmpty()

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(palette.boardBackground)
            .padding(bottom = bottomPadding),
    ) {
        // 1. Single-line primary reading bar: strictly collapsed (0dp) when idle, shown only while composing
        if (isComposing) {
            SingleLineReadingBar(
                reading = snapshot.composingReading,
                isPrivateMode = isPrivateMode,
                hasTokens = snapshot.tokenCount > 0,
                onClear = {
                    exactPickerKey = null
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

        // 2. Candidate / quick-punctuation strip (LazyRow with crisp thin vertical dividers)
        if (exactPickerKey != null) {
            ExactSymbolPickerStrip(
                keySpec = exactPickerKey!!,
                dimmingMask = snapshot.dimmingMask,
                onSelectExact = { ch ->
                    val symId = BopomofoSymbols.symbolIndex(ch)
                    if (symId >= 0) {
                        onExactSymbol(symId)
                    }
                    exactPickerKey = null
                },
                onDismiss = { exactPickerKey = null },
            )
        } else {
            CandidateStrip(
                candidates = snapshot.candidates,
                onCandidateClick = onCandidateClick,
                onPunctuation = onPunctuation,
            )
        }

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(0.75.dp)
                .background(palette.hairlineDivider)
        )

        // 3. Unified 4-row x 4-column keyboard grid
        // Left 3 columns share weight 3f (1f each); right action column is fixed at 1.25f on every row.
        val keyGap = 6.dp
        val insetFraction = (hitboxInsetPercent.coerceIn(0, 20)) / 100f

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .height(256.dp)
                .padding(horizontal = 6.dp, vertical = 6.dp),
            verticalArrangement = Arrangement.spacedBy(keyGap),
        ) {
            // Row 1: gridKeys[0..2] + Backspace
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
                        NineGridKeyCap(
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxHeight(),
                            keySpec = spec,
                            dimmingMask = snapshot.dimmingMask,
                            insetFraction = insetFraction,
                            onTap = {
                                exactPickerKey = null
                                onFuzzyKey(spec.keyByte)
                            },
                            onLongPress = { exactPickerKey = spec },
                        )
                    }
                }
                ActionKeyCap(
                    modifier = Modifier
                        .weight(RIGHT_ACTION_COLUMN_WEIGHT)
                        .fillMaxHeight(),
                    label = "⌫",
                    fontSizeSp = 20f,
                    backgroundColor = palette.keyActionSurface,
                    textColor = palette.textPrimary,
                    insetFraction = insetFraction,
                    onTap = {
                        exactPickerKey = null
                        onBackspace()
                    },
                    onLongPress = {
                        exactPickerKey = null
                        onClearComposing()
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
                        NineGridKeyCap(
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxHeight(),
                            keySpec = spec,
                            dimmingMask = snapshot.dimmingMask,
                            insetFraction = insetFraction,
                            onTap = {
                                exactPickerKey = null
                                onFuzzyKey(spec.keyByte)
                            },
                            onLongPress = { exactPickerKey = spec },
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
                    onTap = {
                        exactPickerKey = null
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
                        NineGridKeyCap(
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxHeight(),
                            keySpec = spec,
                            dimmingMask = snapshot.dimmingMask,
                            insetFraction = insetFraction,
                            onTap = {
                                exactPickerKey = null
                                onFuzzyKey(spec.keyByte)
                            },
                            onLongPress = { exactPickerKey = spec },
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
                    onTap = {
                        if (snapshot.tokenCount > 0) {
                            exactPickerKey = null
                            onClearComposing()
                        } else {
                            onPunctuation("。")
                        }
                    },
                )
            }

            // Row 4: Strictly aligned 4-column bottom row (no duplicate 🌐 key) + Enter (↵ / 送出)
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
                                onTap = {
                                    exactPickerKey = null
                                    onFuzzyKey(k0.keyByte)
                                },
                                onLongPress = { exactPickerKey = k0 },
                            )
                            NineGridKeyCap(
                                modifier = Modifier
                                    .weight(1f)
                                    .fillMaxHeight(),
                                keySpec = kv,
                                dimmingMask = snapshot.dimmingMask,
                                insetFraction = insetFraction,
                                onTap = {
                                    exactPickerKey = null
                                    onFuzzyKey(kv.keyByte)
                                },
                                onLongPress = { exactPickerKey = kv },
                            )
                            ActionKeyCap(
                                modifier = Modifier
                                    .weight(1f)
                                    .fillMaxHeight(),
                                label = if (snapshot.tokenCount > 0) "選字" else "空白",
                                backgroundColor = palette.keyActionSurface,
                                textColor = palette.textPrimary,
                                insetFraction = insetFraction,
                                onTap = onCommitPrimaryOrSpace,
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
                                onTap = {
                                    exactPickerKey = null
                                    onFuzzyKey(k0.keyByte)
                                },
                                onLongPress = { exactPickerKey = k0 },
                            )
                            ActionKeyCap(
                                modifier = Modifier
                                    .weight(2f)
                                    .fillMaxHeight(),
                                label = if (snapshot.tokenCount > 0) "選字" else "空白",
                                backgroundColor = palette.keyActionSurface,
                                textColor = palette.textPrimary,
                                insetFraction = insetFraction,
                                onTap = onCommitPrimaryOrSpace,
                            )
                        }
                        else -> {
                            // Orthogonal 9-key: Col 1+2+3 (3f) full-width 空白
                            ActionKeyCap(
                                modifier = Modifier
                                    .weight(3f)
                                    .fillMaxHeight(),
                                label = if (snapshot.tokenCount > 0) "選字" else "空白",
                                backgroundColor = palette.keyActionSurface,
                                textColor = palette.textPrimary,
                                insetFraction = insetFraction,
                                onTap = onCommitPrimaryOrSpace,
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
                    onTap = {
                        exactPickerKey = null
                        onEnter()
                    },
                )
            }
        }
    }
}

@Composable
private fun SingleLineReadingBar(
    reading: String,
    isPrivateMode: Boolean,
    hasTokens: Boolean,
    onClear: () -> Unit,
) {
    val palette = LocalKeyboardPalette.current
    val scrollState = rememberScrollState()

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(28.dp)
            .background(palette.stripBackground)
            .padding(horizontal = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = reading,
            color = palette.keyPrimaryAccent,
            fontSize = 13.sp,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
            softWrap = false,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier
                .weight(1f)
                .horizontalScroll(scrollState),
        )
        if (isPrivateMode) {
            Text(
                text = "無痕",
                color = palette.textSecondary,
                fontSize = 11.sp,
                maxLines = 1,
                modifier = Modifier.padding(start = 8.dp),
            )
        }
        if (hasTokens) {
            Text(
                text = "✕",
                color = palette.textSecondary,
                fontSize = 13.sp,
                maxLines = 1,
                modifier = Modifier
                    .padding(start = 10.dp)
                    .clickable(onClick = onClear),
            )
        }
    }
}

@Composable
private fun CandidateStrip(
    candidates: List<CandidateItem>,
    onCandidateClick: (CandidateItem) -> Unit,
    onPunctuation: (String) -> Unit,
) {
    val palette = LocalKeyboardPalette.current
    val quickPuncts = remember { listOf("，", "。", "？", "！", "、", "：", "；", "…") }

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(44.dp)
            .background(palette.stripBackground),
        contentAlignment = Alignment.CenterStart,
    ) {
        if (candidates.isEmpty()) {
            LazyRow(
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(horizontal = 6.dp),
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
                            .padding(horizontal = 16.dp),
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
            LazyRow(
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(horizontal = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                itemsIndexed(
                    items = candidates,
                    key = { idx, item -> "${idx}_${item.text}_${item.consumedTokens}" },
                ) { idx, item ->
                    if (idx > 0) {
                        // Crisp thin vertical hairline divider (Lingxi aesthetic)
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
                            .clickable { onCandidateClick(item) }
                            .padding(horizontal = 14.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = item.text,
                            color = if (idx == 0) palette.keyPrimaryAccent else palette.textPrimary,
                            fontSize = 18.sp,
                            fontWeight = if (idx == 0) FontWeight.SemiBold else FontWeight.Normal,
                            maxLines = 1,
                            softWrap = false,
                        )
                    }
                }
            }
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

/**
 * 100% visual full-size nine-grid keycap with:
 * - Configurable invisible hitbox inset (0–20%, default 5%) on touch-down.
 * - Lift-off anti-slip hysteresis (generous release margin prevents accidental misfire on thumb lift).
 * - Per-symbol Phonological Dimming (never locks keys, never shifts key coordinates).
 */
@Composable
private fun NineGridKeyCap(
    modifier: Modifier,
    keySpec: KeySpec,
    dimmingMask: Long,
    insetFraction: Float,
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

/**
 * Side tone key clearly labeled with Chinese characters 「一 / 二 / 三 / 四 / 輕」.
 * Highlights the currently active tone and dims illegal tones for the trailing syllable.
 */
@Composable
private fun SideToneKeyCap(
    modifier: Modifier,
    activeTone: Int,
    validTonesMask: Int,
    hasTokens: Boolean,
    insetFraction: Float,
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

@Composable
private fun ActionKeyCap(
    modifier: Modifier,
    label: String,
    backgroundColor: Color,
    textColor: Color,
    insetFraction: Float,
    fontSizeSp: Float = 15f,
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
 * Custom pointer gesture modifier implementing:
 * 1. Invisible hitbox inset (`insetFraction`, 0.0–0.20) on initial touch-down so accidental
 *    edge brushes do not trigger adjacent keys while visual keycaps remain 100% full-bleed.
 * 2. Lift-off anti-slip hysteresis: once pressed inside the inset box, slight thumb drift
 *    during release (up to +28% outer hysteresis margin) still commits the intended key.
 * 3. Optional long-press detection (>= 320 ms) for exact Bopomofo symbol selection.
 */
private fun Modifier.antiSlipInsetGesture(
    insetFraction: Float,
    onPressedChange: (Boolean) -> Unit,
    onTap: () -> Unit,
    onLongPress: (() -> Unit)?,
): Modifier = pointerInput(insetFraction, onTap, onLongPress) {
    awaitEachGesture {
        val down = awaitFirstDown(requireUnconsumed = false)
        val w = size.width.toFloat().coerceAtLeast(1f)
        val h = size.height.toFloat().coerceAtLeast(1f)
        val insetX = w * insetFraction
        val insetY = h * insetFraction

        // Enforce invisible hitbox inset on initial touch-down
        val p = down.position
        if (p.x < insetX || p.x > w - insetX || p.y < insetY || p.y > h - insetY) {
            return@awaitEachGesture
        }

        val downTime = down.uptimeMillis
        val downPos = p
        var longPressTriggered = false
        onPressedChange(true)

        // Outer release hysteresis boundary (+28% beyond visual bounds to absorb lift-off thumb roll)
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
