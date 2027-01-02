package com.zhuyinv2.ime.ui

import android.view.HapticFeedbackConstants
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import kotlinx.coroutines.flow.distinctUntilChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.LocalViewConfiguration
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.zhuyinv2.ime.bridge.BopomofoSymbols
import com.zhuyinv2.ime.bridge.CandidateBarState
import com.zhuyinv2.ime.bridge.CandidateItem
import com.zhuyinv2.ime.bridge.ComposingSegment
import com.zhuyinv2.ime.bridge.Daqian41Key
import com.zhuyinv2.ime.bridge.Daqian41Layout
import com.zhuyinv2.ime.bridge.HeadSyllableOption
import com.zhuyinv2.ime.bridge.KeySpec
import com.zhuyinv2.ime.bridge.KeyboardLayout
import com.zhuyinv2.ime.bridge.KeycapVisualState
import com.zhuyinv2.ime.prefs.Daqian41TouchMode
import com.zhuyinv2.ime.prefs.HapticStrength
import com.zhuyinv2.ime.prefs.KeyboardHeightPreset
import com.zhuyinv2.ime.prefs.OneHandedMode
import com.zhuyinv2.ime.prefs.RecentEmojiStore
import com.zhuyinv2.ime.prefs.TextShortcut
import com.zhuyinv2.ime.prefs.TouchCalibrator
import com.zhuyinv2.ime.service.ClipboardSuggestion
import com.zhuyinv2.ime.service.SafeInputConnection
import com.zhuyinv2.ime.service.VoiceUiState
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.math.abs
import kotlin.math.hypot

private const val LEFT_GRID_GROUP_WEIGHT = KeyboardLayoutInvariants.LEFT_GRID_GROUP_WEIGHT
private const val RIGHT_ACTION_COLUMN_WEIGHT = KeyboardLayoutInvariants.RIGHT_ACTION_COLUMN_WEIGHT

/**
 * Layout-stability invariants: keyboard geometry must NOT change when composition
 * starts/ends. The head-syllable sidebar column and the composing bar reserve their
 * space permanently (idle sidebar shows quick punctuation; idle composing bar is a
 * blank strip), so key widths/heights never jump while typing.
 */
internal object KeyboardLayoutInvariants {
    // Left sidebar widened 40 -> 50 (user feedback 2027-01-01: 3-symbol
    // head syllables were squeezed/clipped); right action column shrunk
    // again 0.8 -> 0.68 (backspace/tone/space/enter still too big).
    const val HEAD_SIDEBAR_WIDTH_DP = 50
    const val LEFT_GRID_GROUP_WEIGHT = 3f
    const val RIGHT_ACTION_COLUMN_WEIGHT = 0.68f
    const val KEY_GAP_DP = 5
    const val HORIZONTAL_PADDING_DP = 6
    const val COMPOSING_BAR_HEIGHT_DP = 30
    const val COMPOSING_DIVIDER_HEIGHT_DP = 0.75f
    const val TOP_STRIP_HEIGHT_DP = 44

    fun headSidebarWidthDp(showHeadSyllables: Boolean): Int = HEAD_SIDEBAR_WIDTH_DP
    fun composingBarHeightDp(isComposing: Boolean): Float =
        COMPOSING_BAR_HEIGHT_DP + COMPOSING_DIVIDER_HEIGHT_DP
    fun topStripHeightDp(hasCandidates: Boolean): Int = TOP_STRIP_HEIGHT_DP

    /**
     * Width budget for one nine-grid zhuyin key, exact mirror of the Row
     * weights: screen minus padding, reserved sidebar and outer gap, split
     * left group (3 keys) vs right action column by weight, minus inner gaps.
     * At 360dp: zhuyin key ~74.9dp, right column ~53.2dp, sidebar 50dp
     * (was key 75.1 / right 62.7 / sidebar 40). At 412dp: key ~89.1dp,
     * right ~62.8dp (was 88.8 / 73.7) — main keys stay the bulk.
     */
    fun zhuyinKeyWidthDp(screenWidthDp: Float): Float {
        val avail = screenWidthDp - 2 * HORIZONTAL_PADDING_DP -
            HEAD_SIDEBAR_WIDTH_DP - 2 * KEY_GAP_DP
        val leftGroup = avail * LEFT_GRID_GROUP_WEIGHT /
            (LEFT_GRID_GROUP_WEIGHT + RIGHT_ACTION_COLUMN_WEIGHT)
        return (leftGroup - 2 * KEY_GAP_DP) / 3f
    }

    fun rightActionWidthDp(screenWidthDp: Float): Float {
        val avail = screenWidthDp - 2 * HORIZONTAL_PADDING_DP -
            HEAD_SIDEBAR_WIDTH_DP - 2 * KEY_GAP_DP
        return avail * RIGHT_ACTION_COLUMN_WEIGHT /
            (LEFT_GRID_GROUP_WEIGHT + RIGHT_ACTION_COLUMN_WEIGHT)
    }

    /** One nine-grid row height for a grid height (4 rows, 6dp v-padding). */
    fun rowHeightDp(gridHeightDp: Float): Float =
        (gridHeightDp - 12f - 3 * KEY_GAP_DP) / 4f

    /** Tone key bottom row: 5 labels at 10sp with 0.5dp spacing (fits the
     *  narrower 0.68-weight right column: ~52dp <= 53.2dp at 360dp). */
    fun toneRowWidthDp(): Float = 5 * 10f + 4 * 0.5f

    /**
     * Bottom-row slot order (user request 2027-01-01): space/選字 sits in the
     * middle, swapped with the ㄖㄥㄩ key. 2-extra layouts (大千/HTC 11):
     * [ㄈㄌㄝ, 空白/選字, ㄖㄥㄩ] + Enter. Symbol groups unchanged, only the
     * two keys trade places; widths identical so geometry never jumps.
     */
    fun bottomRowSlots(extraBottomKeyCount: Int): List<String> = when (extraBottomKeyCount) {
        2 -> listOf("extra0", "space", "extra1")
        1 -> listOf("extra0", "space")
        else -> listOf("space")
    }

    // ---- 41-key Gboard-style layout (2027-01-02 user screenshot) ----
    // Concept borrowed, no code/assets copied: ㄦ + backspace move to the
    // bottom row, all four phonetic rows become 10 keys, gaps/corners grow.
    const val DAQIAN41_H_GAP_DP = 4
    const val DAQIAN41_V_GAP_DP = 6
    const val DAQIAN41_KEY_CORNER_DP = 10
    const val DAQIAN41_H_PADDING_DP = 4
    val DAQIAN41_BOTTOM_SLOTS: List<String> =
        listOf("?123", "，", "九宮格", "space", "ㄦ", "backspace", "enter")
    val DAQIAN41_BOTTOM_WEIGHTS: List<Float> =
        listOf(1.35f, 0.8f, 1.25f, 3.1f, 0.9f, 1.15f, 1.45f)

    /** Width of one 41-key phonetic key: 10 keys/row, 4dp gaps, 4dp side padding. */
    fun daqian41KeyWidthDp(screenWidthDp: Float): Float =
        (screenWidthDp - 2 * DAQIAN41_H_PADDING_DP - 9 * DAQIAN41_H_GAP_DP) / 10f

    /** Width of bottom-row slot [index] under the same gap/padding budget. */
    fun daqian41BottomKeyWidthDp(screenWidthDp: Float, index: Int): Float {
        val avail = screenWidthDp - 2 * DAQIAN41_H_PADDING_DP -
            (DAQIAN41_BOTTOM_SLOTS.size - 1) * DAQIAN41_H_GAP_DP
        return avail * DAQIAN41_BOTTOM_WEIGHTS[index] / DAQIAN41_BOTTOM_WEIGHTS.sum()
    }

    fun symbolFontSizeSp(symbolCount: Int): Float = when {
        symbolCount >= 5 -> 13.5f
        symbolCount == 4 -> 17.5f
        else -> 20f
    }

    /** Estimated rendered width of a symbol row (glyph ~= font size, 1dp spacing). */
    fun symbolRowWidthDp(symbolCount: Int): Float =
        symbolCount * symbolFontSizeSp(symbolCount) + (symbolCount - 1) * 1f
}

private enum class KeyboardPanelMode {
    ZHUYIN,
    EXPANDED_CANDIDATES,
    NUMBER_PAD,
    PUNCTUATION_PAD,
    ENGLISH,
    EMOJI,
    CLIPBOARD_HISTORY,
    TEXT_EDIT,
}

private val EMPTY_NEXT_WORDS_FLOW: StateFlow<List<String>> = MutableStateFlow(emptyList())

/**
 * Hot-strip click without ripple: the default ripple runs a ~300ms expanding
 * animation that keeps redrawing the strip/sidebar on every tap and reads as
 * visual frame-drop while typing fast. Pressed feedback on real keys is the
 * instant draw-phase background swap; strip buttons just fire.
 */
@Composable
private fun Modifier.instantClickable(onClick: () -> Unit): Modifier {
    val interactionSource = remember { MutableInteractionSource() }
    return this.clickable(
        interactionSource = interactionSource,
        indication = null,
        onClick = onClick,
    )
}

/**
 * Layer 1 Lingxi-style minimalist dual-mode (Nine-Grid ⇄ 41-Key Daqian) Zhuyin keyboard UI (Phase 4).
 *
 * Hot-path architecture:
 * - Strictly isolates Compose recomposition: [ZhuyinKeyboardRoot] NEVER collects decode flows directly.
 *   [TopHeaderHost] collects ONLY [candidateBarStateFlow] & [nextWordPredictionsFlow], while
 *   [Daqian41KeyboardHost] / [NineGridKeyboardHost] collect ONLY [keycapVisualStateFlow].
 * - Zero `Modifier.composed`, draw-phase key highlight & 41-key preview bubble (zero recomposition).
 * - One-handed mode (84% width + 16% flip/expand gutter), smart InputType auto-switch, dynamic Enter
 *   labels, clipboard OTP pill, next-word predictions, local text shortcuts, and precision text-edit pad.
 */
@Composable
fun ZhuyinKeyboardRoot(
    layout: KeyboardLayout,
    hitboxInsetPercent: Int,
    keyboardHeightDp: Int,
    extraBottomMarginDp: Int,
    hapticEnabled: Boolean,
    hapticStrength: HapticStrength = HapticStrength.STANDARD,
    keySoundEnabled: Boolean = false,
    oneHandedMode: OneHandedMode = OneHandedMode.OFF,
    keyPreviewEnabled: Boolean = true,
    keyDimmingEnabled: Boolean = true,
    nextWordPredictionEnabled: Boolean = true,
    englishNumberRowEnabled: Boolean = true,
    doubleSpacePeriodEnabled: Boolean = true,
    simplifiedOutputEnabled: Boolean = false,
    daqian41TouchMode: Daqian41TouchMode = Daqian41TouchMode.INSTANT_PRECISION,
    swipeEnglishDigitsEnabled: Boolean = true,
    swipeTypingEnabled: Boolean = true,
    glideTrailEnabled: Boolean = true,
    smartInputPanel: SafeInputConnection.SmartInputPanel = SafeInputConnection.SmartInputPanel.ZHUYIN,
    smartPanelSwitchTick: Int = 0,
    enterActionLabel: String = "↵",
    nextWordPredictionsFlow: StateFlow<List<String>> = EMPTY_NEXT_WORDS_FLOW,
    clipboardSuggestion: ClipboardSuggestion? = null,
    inlineShortcut: TextShortcut? = null,
    shortcutsSnapshot: List<TextShortcut> = emptyList(),
    recentEmojis: List<String> = emptyList(),
    voiceUiState: VoiceUiState = VoiceUiState.Idle,
    onPlayKeySound: (Boolean) -> Unit = {},
    onMicTap: () -> Unit = {},
    onNextWordClick: (String) -> Unit = {},
    onToggleSimplifiedOutput: () -> Unit = {},
    onToggleOneHandedMode: () -> Unit = {},
    onFlipOneHandedMode: () -> Unit = {},
    onApplyClipboardSuggestion: (ClipboardSuggestion) -> Unit = {},
    onDismissClipboardSuggestion: (ClipboardSuggestion) -> Unit = {},
    onApplyZhuyinShortcut: (TextShortcut) -> Unit = {},
    onApplyInlineShortcut: (TextShortcut) -> Unit = {},
    onEnglishDoubleSpacePeriod: () -> Unit = {},
    onTextEditAction: (SafeInputConnection.TextEditAction, Boolean) -> Unit = { _, _ -> },
    onRecordEmojiUsed: (String) -> Unit = {},
    palmTouchTracker: PalmTouchTracker? = null,
    touchCalibrator: TouchCalibrator,
    candidateBarStateFlow: StateFlow<CandidateBarState>,
    keycapVisualStateFlow: StateFlow<KeycapVisualState>,
    isPrivateMode: Boolean,
    navBarBottomPx: Int,
    onFuzzyKey: (Char) -> Unit,
    onExactSymbol: (Int) -> Unit,
    onSpatial41Key: (IntArray, IntArray, Int) -> Unit = { symIds, _, count ->
        if (count > 0 && symIds.isNotEmpty()) onExactSymbol(symIds[0])
    },
    onSpatial41Packed: (Long, Long, Int) -> Unit = { idsPacked, probsPacked, count ->
        val n = count.coerceIn(0, 4)
        if (n > 0) {
            val ids = IntArray(n) { i -> ((idsPacked ushr (i * 8)) and 0xFFL).toInt() }
            val probs = IntArray(n) { i -> (((probsPacked ushr (i * 16)) and 0xFFFFL).toShort()).toInt() }
            onSpatial41Key(ids, probs, n)
        }
    },
    onSpatialKey: (IntArray, IntArray, Int) -> Unit = { keyBytes, _, count ->
        if (count > 0 && keyBytes.isNotEmpty()) onFuzzyKey(keyBytes[0].toChar())
    },
    onSpatialKeyPacked: (Long, Long, Int) -> Unit = { idsPacked, probsPacked, count ->
        val n = count.coerceIn(0, 4)
        if (n > 0) {
            val ids = IntArray(n) { i -> ((idsPacked ushr (i * 8)) and 0xFFL).toInt() }
            val probs = IntArray(n) { i -> (((probsPacked ushr (i * 16)) and 0xFFFFL).toShort()).toInt() }
            onSpatialKey(ids, probs, n)
        }
    },
    onPushTone: (Int) -> Unit,
    /** Glide-sequence tone: queued unconditionally (snapshot may lag the burst). */
    onGlideTone: (Int) -> Unit = onPushTone,
    onCycleTone: () -> Unit,
    onLockHeadSyllable: (Int, Int) -> Unit,
    onToggle41KeyMode: () -> Unit,
    onCandidateClick: (CandidateItem) -> Unit,
    onExpandCandidates: () -> Unit = {},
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
    clipboardTextProvider: () -> String? = { null },
    historyProvider: () -> List<String> = { emptyList() },
    historyEnabled: Boolean = true,
    onClearHistory: () -> Unit = {},
    onCopyToClipboard: (String) -> Unit = {},
    onClearClipboard: () -> Unit = {},
    onPasteText: (String) -> Unit = onCommitRawSymbol,
) {
    val palette = LocalKeyboardPalette.current
    val density = LocalDensity.current
    val hostView = LocalView.current
    // Single authoritative bottom inset source for Android 15–17 / HyperOS 4 Edge-to-Edge.
    val bottomPadding = with(density) { navBarBottomPx.coerceAtLeast(0).toDp() } +
        10.dp + extraBottomMarginDp.coerceIn(0, 24).dp

    var exactPickerKey by remember(layout) { mutableStateOf<KeySpec?>(null) }
    var panelMode by remember { mutableStateOf(KeyboardPanelMode.ZHUYIN) }
    var pendingForgetCandidate by remember { mutableStateOf<String?>(null) }
    var cursorDragging by remember { mutableStateOf(false) }
    val rolloverController = remember(layout, panelMode) { MultiTouchRolloverController() }

    // Phase 4: Smart InputType auto-panel switching on editor focus change.
    LaunchedEffect(smartPanelSwitchTick) {
        if (smartPanelSwitchTick > 0) {
            exactPickerKey = null
            pendingForgetCandidate = null
            panelMode = when (smartInputPanel) {
                SafeInputConnection.SmartInputPanel.NUMBER -> KeyboardPanelMode.NUMBER_PAD
                SafeInputConnection.SmartInputPanel.ENGLISH_NORMAL,
                SafeInputConnection.SmartInputPanel.ENGLISH_EMAIL,
                SafeInputConnection.SmartInputPanel.ENGLISH_URI,
                -> KeyboardPanelMode.ENGLISH
                SafeInputConnection.SmartInputPanel.ZHUYIN -> KeyboardPanelMode.ZHUYIN
            }
        }
    }

    val curPlaySound by rememberUpdatedState(onPlayKeySound)
    val triggerHaptic: () -> Unit = remember(hostView, hapticEnabled, hapticStrength, keySoundEnabled) {
        {
            if (hapticEnabled) {
                val constant = when (hapticStrength) {
                    HapticStrength.LIGHT -> HapticFeedbackConstants.CLOCK_TICK
                    HapticStrength.STANDARD -> HapticFeedbackConstants.KEYBOARD_TAP
                    HapticStrength.STRONG -> HapticFeedbackConstants.VIRTUAL_KEY
                }
                hostView.performHapticFeedback(constant)
            }
            if (keySoundEnabled) {
                curPlaySound(false)
            }
        }
    }
    val triggerActionHaptic: () -> Unit = remember(hostView, hapticEnabled, hapticStrength, keySoundEnabled) {
        {
            if (hapticEnabled) {
                val constant = when (hapticStrength) {
                    HapticStrength.LIGHT -> HapticFeedbackConstants.KEYBOARD_TAP
                    HapticStrength.STANDARD -> HapticFeedbackConstants.VIRTUAL_KEY
                    HapticStrength.STRONG -> HapticFeedbackConstants.LONG_PRESS
                }
                hostView.performHapticFeedback(constant)
            }
            if (keySoundEnabled) {
                curPlaySound(true)
            }
        }
    }

    val gridHeight = keyboardHeightDp.coerceIn(
        KeyboardHeightPreset.MIN_CUSTOM_DP, KeyboardHeightPreset.MAX_CUSTOM_DP
    ).dp
    val insetFraction = (hitboxInsetPercent.coerceIn(0, 20)) / 100f

    val keyboardCoreContent: @Composable (Modifier) -> Unit = { coreModifier ->
        Column(modifier = coreModifier) {
            // 1 & 2. Isolated Top Header: Composing bar + Candidate/NextWord/Toolbar/ExactPicker strip
            TopHeaderHost(
                layout = layout,
                candidateBarStateFlow = candidateBarStateFlow,
                keycapVisualStateFlow = keycapVisualStateFlow,
                nextWordPredictionsFlow = nextWordPredictionsFlow,
                nextWordPredictionEnabled = nextWordPredictionEnabled,
                clipboardSuggestion = clipboardSuggestion,
                inlineShortcut = inlineShortcut,
                shortcutsSnapshot = shortcutsSnapshot,
                simplifiedOutputEnabled = simplifiedOutputEnabled,
                oneHandedMode = oneHandedMode,
                isPrivateMode = isPrivateMode,
                panelMode = panelMode,
                exactPickerKey = exactPickerKey,
                pendingForgetCandidate = pendingForgetCandidate,
                triggerHaptic = triggerHaptic,
                onDismissExactPicker = { exactPickerKey = null },
                onDismissForget = { pendingForgetCandidate = null },
                onRequestForget = { word -> pendingForgetCandidate = word },
                onPanelModeChange = { next ->
                    if (next == KeyboardPanelMode.EXPANDED_CANDIDATES) {
                        onExpandCandidates()
                    }
                    panelMode = next
                },
                onExactSymbol = onExactSymbol,
                onToggle41KeyMode = {
                    exactPickerKey = null
                    pendingForgetCandidate = null
                    panelMode = KeyboardPanelMode.ZHUYIN
                    onToggle41KeyMode()
                },
                onToggleSimplifiedOutput = onToggleSimplifiedOutput,
                onToggleOneHandedMode = onToggleOneHandedMode,
                onNextWordClick = onNextWordClick,
                onApplyClipboardSuggestion = onApplyClipboardSuggestion,
                onDismissClipboardSuggestion = onDismissClipboardSuggestion,
                onApplyZhuyinShortcut = onApplyZhuyinShortcut,
                onApplyInlineShortcut = onApplyInlineShortcut,
                onCandidateClick = { item ->
                    if (panelMode == KeyboardPanelMode.EXPANDED_CANDIDATES) {
                        panelMode = KeyboardPanelMode.ZHUYIN
                    }
                    onCandidateClick(item)
                },
                onExpandCandidates = onExpandCandidates,
                onForgetCandidate = onForgetCandidate,
                onSegmentTap = { seg ->
                    exactPickerKey = null
                    pendingForgetCandidate = null
                    onSegmentTap(seg)
                },
                onClearFocusSpan = onClearFocusSpan,
                onClearComposing = {
                    exactPickerKey = null
                    pendingForgetCandidate = null
                    onClearComposing()
                },
                onCommitRawSymbol = onCommitRawSymbol,
                voiceUiState = voiceUiState,
                onMicTap = onMicTap,
            )

            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(0.75.dp)
                    .background(palette.hairlineDivider)
            )

            // 3. Isolated Keyboard Body
            when (panelMode) {
                KeyboardPanelMode.EXPANDED_CANDIDATES -> {
                    ExpandedCandidateGridHost(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(gridHeight),
                        candidateBarStateFlow = candidateBarStateFlow,
                        isPrivateMode = isPrivateMode,
                        triggerHaptic = triggerHaptic,
                        onCandidateClick = { item ->
                            panelMode = KeyboardPanelMode.ZHUYIN
                            onCandidateClick(item)
                        },
                        onCandidateLongPress = { item ->
                            if (!isPrivateMode) {
                                pendingForgetCandidate = item.text
                            }
                        },
                        onClose = {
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
                        keyGap = 6.dp,
                        insetFraction = insetFraction,
                        enterActionLabel = enterActionLabel,
                        triggerHaptic = triggerHaptic,
                        onSymbol = onCommitRawSymbol,
                        onBackspace = onBackspace,
                        onEnter = onEnter,
                        onSwitchToZhuyin = { panelMode = KeyboardPanelMode.ZHUYIN },
                        onSwitchToPunct = { panelMode = KeyboardPanelMode.PUNCTUATION_PAD },
                    )
                }
                KeyboardPanelMode.PUNCTUATION_PAD -> {
                    PunctuationPadGrid(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(gridHeight)
                            .padding(horizontal = 6.dp, vertical = 6.dp),
                        keyGap = 6.dp,
                        insetFraction = insetFraction,
                        triggerHaptic = triggerHaptic,
                        onSymbol = onCommitRawSymbol,
                        onBackspace = onBackspace,
                        onSwitchToZhuyin = { panelMode = KeyboardPanelMode.ZHUYIN },
                        onSwitchToNumber = { panelMode = KeyboardPanelMode.NUMBER_PAD },
                    )
                }
                KeyboardPanelMode.ENGLISH -> {
                    EnglishKeyboardGrid(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(gridHeight)
                            .padding(horizontal = 4.dp, vertical = 6.dp),
                        insetFraction = insetFraction,
                        englishNumberRowEnabled = englishNumberRowEnabled,
                        doubleSpacePeriodEnabled = doubleSpacePeriodEnabled,
                        smartInputPanel = smartInputPanel,
                        enterActionLabel = enterActionLabel,
                        triggerHaptic = triggerHaptic,
                        onSymbol = onCommitRawSymbol,
                        onDoubleSpacePeriod = onEnglishDoubleSpacePeriod,
                        onBackspace = onBackspace,
                        onBackspaceSwipeClear = onBackspaceSwipeClear,
                        onEnter = onEnter,
                        onSwitchToZhuyin = { panelMode = KeyboardPanelMode.ZHUYIN },
                        onSwitchToNumber = { panelMode = KeyboardPanelMode.NUMBER_PAD },
                    )
                }
                KeyboardPanelMode.EMOJI -> {
                    EmojiPadGrid(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(gridHeight)
                            .padding(horizontal = 6.dp, vertical = 6.dp),
                        insetFraction = insetFraction,
                        recentEmojis = recentEmojis,
                        triggerHaptic = triggerHaptic,
                        onSymbol = { sym ->
                            onRecordEmojiUsed(sym)
                            onCommitRawSymbol(sym)
                        },
                        onBackspace = onBackspace,
                        onSwitchToZhuyin = { panelMode = KeyboardPanelMode.ZHUYIN },
                    )
                }
                KeyboardPanelMode.CLIPBOARD_HISTORY -> {
                    ClipboardHistoryPanel(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(gridHeight)
                            .padding(horizontal = 8.dp, vertical = 6.dp),
                        isPrivateMode = isPrivateMode,
                        historyEnabled = historyEnabled,
                        clipboardTextProvider = clipboardTextProvider,
                        historyProvider = historyProvider,
                        triggerHaptic = triggerHaptic,
                        onPasteText = { text ->
                            onPasteText(text)
                            panelMode = KeyboardPanelMode.ZHUYIN
                        },
                        onCopyToClipboard = onCopyToClipboard,
                        onClearClipboard = onClearClipboard,
                        onClearHistory = onClearHistory,
                        onClose = { panelMode = KeyboardPanelMode.ZHUYIN },
                    )
                }
                KeyboardPanelMode.TEXT_EDIT -> {
                    TextEditPadGrid(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(gridHeight)
                            .padding(horizontal = 8.dp, vertical = 6.dp),
                        insetFraction = insetFraction,
                        triggerHaptic = triggerActionHaptic,
                        onEditAction = onTextEditAction,
                        onBackspace = onBackspace,
                        onClose = { panelMode = KeyboardPanelMode.ZHUYIN },
                    )
                }
                KeyboardPanelMode.ZHUYIN -> {
                    val oneHandedCode = when (oneHandedMode) {
                        OneHandedMode.LEFT -> 1
                        OneHandedMode.RIGHT -> 2
                        OneHandedMode.OFF -> 0
                    }
                    val calibrationProfile = touchCalibrator.profileFor(layout.is41Key, oneHandedCode)
                    if (layout.is41Key) {
                        Daqian41KeyboardHost(
                            gridHeight = gridHeight,
                            insetFraction = insetFraction,
                            calibrationProfile = calibrationProfile,
                            keyPreviewEnabled = keyPreviewEnabled,
                            keyDimmingEnabled = keyDimmingEnabled,
                            enterActionLabel = enterActionLabel,
                            daqian41TouchMode = daqian41TouchMode,
                            swipeEnglishDigitsEnabled = swipeEnglishDigitsEnabled,
                            swipeTypingEnabled = swipeTypingEnabled,
                            glideTrailEnabled = glideTrailEnabled,
                            rolloverController = rolloverController,
                            palmTouchTracker = palmTouchTracker,
                            touchCalibrator = touchCalibrator,
                            isPrivateMode = isPrivateMode,
                            keycapVisualStateFlow = keycapVisualStateFlow,
                            cursorDragging = cursorDragging,
                            triggerHaptic = triggerHaptic,
                            triggerActionHaptic = triggerActionHaptic,
                            onExactSymbol = { symId ->
                                pendingForgetCandidate = null
                                onExactSymbol(symId)
                            },
                            onSpatial41Packed = { idsPacked, probsPacked, count ->
                                pendingForgetCandidate = null
                                onSpatial41Packed(idsPacked, probsPacked, count)
                            },
                            onPushTone = { toneId ->
                                pendingForgetCandidate = null
                                onPushTone(toneId)
                            },
                            onGlideTone = { toneId ->
                                pendingForgetCandidate = null
                                onGlideTone(toneId)
                            },
                            onBackspace = {
                                pendingForgetCandidate = null
                                onBackspace()
                            },
                            onBackspaceSwipeClear = {
                                pendingForgetCandidate = null
                                onBackspaceSwipeClear()
                            },
                            onCursorDragStateChange = { dragging ->
                                if (dragging) triggerActionHaptic()
                                cursorDragging = dragging
                            },
                            onCursorMove = { step ->
                                triggerHaptic()
                                onCursorMove(step)
                            },
                            onCommitPrimaryOrSpace = onCommitPrimaryOrSpace,
                            onEnter = {
                                pendingForgetCandidate = null
                                onEnter()
                            },
                            onCommitRawSymbol = onCommitRawSymbol,
                            onSwitchToNumber = { panelMode = KeyboardPanelMode.NUMBER_PAD },
                            onSwitchToPunct = { panelMode = KeyboardPanelMode.PUNCTUATION_PAD },
                            onToggle41KeyMode = onToggle41KeyMode,
                        )
                    } else {
                        NineGridKeyboardHost(
                            layout = layout,
                            gridHeight = gridHeight,
                            insetFraction = insetFraction,
                            calibrationProfile = calibrationProfile,
                            enterActionLabel = enterActionLabel,
                            swipeTypingEnabled = swipeTypingEnabled,
                            rolloverController = rolloverController,
                            palmTouchTracker = palmTouchTracker,
                            touchCalibrator = touchCalibrator,
                            keycapVisualStateFlow = keycapVisualStateFlow,
                            isPrivateMode = isPrivateMode,
                            cursorDragging = cursorDragging,
                            triggerHaptic = triggerHaptic,
                            triggerActionHaptic = triggerActionHaptic,
                            onFuzzyKey = { keyByte ->
                                exactPickerKey = null
                                pendingForgetCandidate = null
                                onFuzzyKey(keyByte)
                            },
                            onSpatialKeyPacked = { idsPacked, probsPacked, count ->
                                exactPickerKey = null
                                pendingForgetCandidate = null
                                onSpatialKeyPacked(idsPacked, probsPacked, count)
                            },
                            onLongPressKey = { spec ->
                                exactPickerKey = spec
                            },
                            onLockHeadSyllable = { sid, endTok ->
                                exactPickerKey = null
                                pendingForgetCandidate = null
                                onLockHeadSyllable(sid, endTok)
                            },
                            onCycleTone = {
                                exactPickerKey = null
                                pendingForgetCandidate = null
                                onCycleTone()
                            },
                            onBackspace = {
                                exactPickerKey = null
                                pendingForgetCandidate = null
                                onBackspace()
                            },
                            onBackspaceSwipeClear = {
                                exactPickerKey = null
                                pendingForgetCandidate = null
                                onBackspaceSwipeClear()
                            },
                            onClearComposing = {
                                exactPickerKey = null
                                pendingForgetCandidate = null
                                onClearComposing()
                            },
                            onCursorDragStateChange = { dragging ->
                                if (dragging) triggerActionHaptic()
                                cursorDragging = dragging
                            },
                            onCursorMove = { step ->
                                triggerHaptic()
                                onCursorMove(step)
                            },
                            onCommitPrimaryOrSpace = onCommitPrimaryOrSpace,
                            onEnter = {
                                exactPickerKey = null
                                pendingForgetCandidate = null
                                onEnter()
                            },
                            onCommitRawSymbol = onCommitRawSymbol,
                        )
                    }
                }
            }
        }
    }

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .background(palette.boardBackground)
            .padding(bottom = bottomPadding),
    ) {
        when (oneHandedMode) {
            OneHandedMode.OFF -> {
                keyboardCoreContent(Modifier.fillMaxWidth())
            }
            OneHandedMode.LEFT -> {
                Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    keyboardCoreContent(Modifier.weight(0.84f))
                    OneHandedSideGutter(
                        modifier = Modifier.weight(0.16f),
                        isLeftAligned = true,
                        triggerHaptic = triggerActionHaptic,
                        onFlipSide = onFlipOneHandedMode,
                        onExpandFull = onToggleOneHandedMode,
                    )
                }
            }
            OneHandedMode.RIGHT -> {
                Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    OneHandedSideGutter(
                        modifier = Modifier.weight(0.16f),
                        isLeftAligned = false,
                        triggerHaptic = triggerActionHaptic,
                        onFlipSide = onFlipOneHandedMode,
                        onExpandFull = onToggleOneHandedMode,
                    )
                    keyboardCoreContent(Modifier.weight(0.84f))
                }
            }
        }
    }
}

/**
 * Isolated top-bar host collecting ONLY [candidateBarStateFlow].
 * Changes to candidates/reading recompose ONLY this composable, never the keycap grid.
 */
@Composable
private fun TopHeaderHost(
    layout: KeyboardLayout,
    candidateBarStateFlow: StateFlow<CandidateBarState>,
    keycapVisualStateFlow: StateFlow<KeycapVisualState>,
    nextWordPredictionsFlow: StateFlow<List<String>>,
    nextWordPredictionEnabled: Boolean,
    clipboardSuggestion: ClipboardSuggestion?,
    inlineShortcut: TextShortcut?,
    shortcutsSnapshot: List<TextShortcut>,
    simplifiedOutputEnabled: Boolean,
    oneHandedMode: OneHandedMode,
    isPrivateMode: Boolean,
    panelMode: KeyboardPanelMode,
    exactPickerKey: KeySpec?,
    pendingForgetCandidate: String?,
    triggerHaptic: () -> Unit,
    onDismissExactPicker: () -> Unit,
    onDismissForget: () -> Unit,
    onRequestForget: (String) -> Unit,
    onPanelModeChange: (KeyboardPanelMode) -> Unit,
    onExactSymbol: (Int) -> Unit,
    onToggle41KeyMode: () -> Unit,
    onToggleSimplifiedOutput: () -> Unit,
    onToggleOneHandedMode: () -> Unit,
    onNextWordClick: (String) -> Unit,
    onApplyClipboardSuggestion: (ClipboardSuggestion) -> Unit,
    onDismissClipboardSuggestion: (ClipboardSuggestion) -> Unit,
    onApplyZhuyinShortcut: (TextShortcut) -> Unit,
    onApplyInlineShortcut: (TextShortcut) -> Unit,
    onCandidateClick: (CandidateItem) -> Unit,
    onExpandCandidates: () -> Unit,
    onForgetCandidate: (String) -> Unit,
    onSegmentTap: (ComposingSegment) -> Unit,
    onClearFocusSpan: () -> Unit,
    onClearComposing: () -> Unit,
    onCommitRawSymbol: (String) -> Unit,
    voiceUiState: VoiceUiState = VoiceUiState.Idle,
    onMicTap: () -> Unit = {},
) {
    val palette = LocalKeyboardPalette.current
    val barState by candidateBarStateFlow.collectAsState()
    val nextWords by nextWordPredictionsFlow.collectAsState()
    val matchedZhuyinShortcuts = remember(barState.candidates, shortcutsSnapshot) {
        if (barState.candidates.isEmpty() || shortcutsSnapshot.isEmpty()) {
            emptyList()
        } else {
            val topTexts = barState.candidates.take(6).map { it.text }.toSet()
            shortcutsSnapshot.filter { it.trigger in topTexts }.take(2)
        }
    }

    // 1. Permanently mounted single-line composing bar (zero subtree teardown/recreation
    // on every word commit; renders voice status or blank inside the same reserved height when idle).
    SingleLineComposingBar(
        isComposing = barState.isComposing,
        reading = barState.composingReading,
        segments = barState.segments,
        focusStart = barState.focusStart,
        focusEnd = barState.focusEnd,
        isPrivateMode = isPrivateMode,
        hasTokens = barState.tokenCount > 0,
        voiceUiState = voiceUiState,
        onSegmentTap = { seg ->
            triggerHaptic()
            onSegmentTap(seg)
        },
        onClear = {
            triggerHaptic()
            onClearComposing()
        },
    )
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(KeyboardLayoutInvariants.COMPOSING_DIVIDER_HEIGHT_DP.dp)
            .background(if (barState.isComposing) palette.hairlineDivider else palette.stripBackground)
    )

    // 2. Top strip: Forget confirm / Exact picker / Candidate + NextWord + Shortcuts + Toolbar strip
    when {
        pendingForgetCandidate != null -> {
            ForgetConfirmStrip(
                word = pendingForgetCandidate,
                onConfirm = {
                    triggerHaptic()
                    onDismissForget()
                    onForgetCandidate(pendingForgetCandidate)
                },
                onCancel = onDismissForget,
            )
        }
        exactPickerKey != null -> {
            ExactSymbolPickerHost(
                keySpec = exactPickerKey,
                keycapVisualStateFlow = keycapVisualStateFlow,
                onSelectExact = { ch ->
                    triggerHaptic()
                    val symId = BopomofoSymbols.symbolIndex(ch)
                    if (symId >= 0) {
                        onExactSymbol(symId)
                    }
                    onDismissExactPicker()
                },
                onDismiss = onDismissExactPicker,
            )
        }
        else -> {
            CandidateStrip(
                candidates = barState.candidates,
                nextWords = if (nextWordPredictionEnabled && !isPrivateMode) nextWords else emptyList(),
                matchedZhuyinShortcuts = matchedZhuyinShortcuts,
                inlineShortcut = inlineShortcut,
                clipboardSuggestion = clipboardSuggestion,
                is41KeyMode = layout.is41Key,
                simplifiedOutputEnabled = simplifiedOutputEnabled,
                oneHandedMode = oneHandedMode,
                isFocusEditing = barState.isFocusEditing,
                isExpanded = panelMode == KeyboardPanelMode.EXPANDED_CANDIDATES,
                panelMode = panelMode,
                triggerHaptic = triggerHaptic,
                onCandidateClick = onCandidateClick,
                onExpandCandidates = onExpandCandidates,
                onNextWordClick = { word ->
                    triggerHaptic()
                    onNextWordClick(word)
                },
                onApplyZhuyinShortcut = { sc ->
                    triggerHaptic()
                    onApplyZhuyinShortcut(sc)
                },
                onApplyInlineShortcut = { sc ->
                    triggerHaptic()
                    onApplyInlineShortcut(sc)
                },
                onApplyClipboardSuggestion = { sug ->
                    triggerHaptic()
                    onApplyClipboardSuggestion(sug)
                },
                onDismissClipboardSuggestion = onDismissClipboardSuggestion,
                onCandidateLongPress = { item ->
                    if (!isPrivateMode) {
                        onRequestForget(item.text)
                    }
                },
                onPunctuation = { punct ->
                    triggerHaptic()
                    onCommitRawSymbol(punct)
                },
                onToggle41KeyMode = {
                    triggerHaptic()
                    onToggle41KeyMode()
                },
                onToggleSimplifiedOutput = {
                    triggerHaptic()
                    onToggleSimplifiedOutput()
                },
                onToggleOneHandedMode = {
                    triggerHaptic()
                    onToggleOneHandedMode()
                },
                onToggleExpand = {
                    triggerHaptic()
                    onPanelModeChange(
                        if (panelMode == KeyboardPanelMode.EXPANDED_CANDIDATES) {
                            KeyboardPanelMode.ZHUYIN
                        } else {
                            KeyboardPanelMode.EXPANDED_CANDIDATES
                        }
                    )
                },
                onToggleNumberPad = {
                    triggerHaptic()
                    onPanelModeChange(
                        if (panelMode == KeyboardPanelMode.NUMBER_PAD) {
                            KeyboardPanelMode.ZHUYIN
                        } else {
                            KeyboardPanelMode.NUMBER_PAD
                        }
                    )
                },
                onTogglePunctPad = {
                    triggerHaptic()
                    onPanelModeChange(
                        if (panelMode == KeyboardPanelMode.PUNCTUATION_PAD) {
                            KeyboardPanelMode.ZHUYIN
                        } else {
                            KeyboardPanelMode.PUNCTUATION_PAD
                        }
                    )
                },
                onTogglePanel = { mode ->
                    triggerHaptic()
                    onPanelModeChange(
                        if (panelMode == mode) KeyboardPanelMode.ZHUYIN else mode
                    )
                },
                onExitFocusEdit = {
                    triggerHaptic()
                    onClearFocusSpan()
                },
                voiceUiState = voiceUiState,
                isPrivateMode = isPrivateMode,
                onMicTap = {
                    triggerHaptic()
                    onMicTap()
                },
            )
        }
    }
}

@Composable
private fun ExactSymbolPickerHost(
    keySpec: KeySpec,
    keycapVisualStateFlow: StateFlow<KeycapVisualState>,
    onSelectExact: (Char) -> Unit,
    onDismiss: () -> Unit,
) {
    val visual by keycapVisualStateFlow.collectAsState()
    ExactSymbolPickerStrip(
        keySpec = keySpec,
        dimmingMask = visual.dimmingMask,
        onSelectExact = onSelectExact,
        onDismiss = onDismiss,
    )
}

@Composable
private fun ExpandedCandidateGridHost(
    modifier: Modifier,
    candidateBarStateFlow: StateFlow<CandidateBarState>,
    isPrivateMode: Boolean,
    triggerHaptic: () -> Unit,
    onCandidateClick: (CandidateItem) -> Unit,
    onCandidateLongPress: (CandidateItem) -> Unit,
    onClose: () -> Unit,
) {
    val barState by candidateBarStateFlow.collectAsState()
    LaunchedEffect(barState.isComposing) {
        if (!barState.isComposing) {
            onClose()
        }
    }
    ExpandedCandidateGrid(
        modifier = modifier,
        candidates = barState.candidates,
        isPrivateMode = isPrivateMode,
        triggerHaptic = triggerHaptic,
        onCandidateClick = onCandidateClick,
        onCandidateLongPress = onCandidateLongPress,
        onClose = {
            triggerHaptic()
            onClose()
        },
    )
}

/**
 * Isolated Nine-Grid keyboard host collecting ONLY [keycapVisualStateFlow].
 * Displays the Lingxi left vertical head-syllable lock sidebar during composition.
 */
private val LocalCalibrationProfile = staticCompositionLocalOf { -1 }

@Composable
private fun NineGridKeyboardHost(
    layout: KeyboardLayout,
    gridHeight: Dp,
    insetFraction: Float,
    calibrationProfile: Int = -1,
    enterActionLabel: String = "↵",
    swipeTypingEnabled: Boolean = true,
    rolloverController: MultiTouchRolloverController,
    palmTouchTracker: PalmTouchTracker?,
    touchCalibrator: TouchCalibrator,
    keycapVisualStateFlow: StateFlow<KeycapVisualState>,
    isPrivateMode: Boolean,
    cursorDragging: Boolean,
    triggerHaptic: () -> Unit,
    triggerActionHaptic: () -> Unit = triggerHaptic,
    onFuzzyKey: (Char) -> Unit,
    onSpatialKeyPacked: (Long, Long, Int) -> Unit,
    onLongPressKey: (KeySpec) -> Unit,
    onLockHeadSyllable: (Int, Int) -> Unit,
    onCycleTone: () -> Unit,
    onBackspace: () -> Unit,
    onBackspaceSwipeClear: () -> Unit,
    onClearComposing: () -> Unit,
    onCursorDragStateChange: (Boolean) -> Unit,
    onCursorMove: (Int) -> Unit,
    onCommitPrimaryOrSpace: () -> Unit,
    onEnter: () -> Unit,
    onCommitRawSymbol: (String) -> Unit,
    clipboardTextProvider: () -> String? = { null },
    historyProvider: () -> List<String> = { emptyList() },
    historyEnabled: Boolean = true,
    onClearHistory: () -> Unit = {},
    onCopyToClipboard: (String) -> Unit = {},
    onClearClipboard: () -> Unit = {},
    onPasteText: (String) -> Unit = onCommitRawSymbol,
) {
    val palette = LocalKeyboardPalette.current
    // Frame-drop fix: the host does NOT collect keycapVisualState. Collecting
    // here recomposed the whole grid structure (all rows/modifier chains) on
    // every keystroke. Leaves below subscribe with derivedStateOf slices, so
    // only the keycaps/sidebar/action keys whose slice actually changed wake.
    val keyGap = KeyboardLayoutInvariants.KEY_GAP_DP.dp
    // Live key bounds for glide typing; filled during layout only.
    val glideRegistry = remember(layout) { GlideGeometryRegistry() }

    // Nine-grid spatial x LM: SUC center taps stay plain fuzzy keys; only
    // edge landings emit a bit-packed neighbor-key distribution into Rust.
    // Remembered once per (layout, touchCalibrator, calibrationProfile) for zero lambda churn.
    val curFuzzy by rememberUpdatedState(onFuzzyKey)
    val curSpatialKeyPacked by rememberUpdatedState(onSpatialKeyPacked)
    val curLongPressKey by rememberUpdatedState(onLongPressKey)
    val dispatchNineGridTap: (KeySpec, Int, Int, Int, Float, Float, Float, Float) -> Unit =
        remember(layout, touchCalibrator, calibrationProfile) {
            { spec, rowIdx, colIdx, bucket, stableX, stableY, keyW, keyH ->
                val fineCell = if (bucket >= 0) {
                    touchCalibrator.fineCellForNineGrid(rowIdx, colIdx)
                } else {
                    -1
                }
                when (
                    val res = NineGridSpatialModel.resolve(
                        layout = layout,
                        row = rowIdx,
                        col = colIdx,
                        primaryKey = spec.keyByte,
                        rawX = stableX,
                        rawY = stableY,
                        keyWidth = keyW,
                        keyHeight = keyH,
                        touchCalibrator = touchCalibrator,
                        bucket = bucket,
                        profile = if (bucket >= 0) calibrationProfile else -1,
                        fineCell = fineCell,
                    )
                ) {
                    is SpatialKeyResolution.Exact -> curFuzzy(res.keyByte)
                    is SpatialKeyResolution.Distribution ->
                        curSpatialKeyPacked(res.idsPacked, res.probsPacked, res.count)
                }
            }
        }
    val stableLongPressKey: (KeySpec) -> Unit = remember { { spec -> curLongPressKey(spec) } }

    // Glide release: dispatch the crossed keys in order, each as a centre
    // tap of that key (exact fuzzy key, no spatial distribution). The
    // coordinator queue preserves order; composing updates once per key.
    val dispatchGlideSequence: (List<String>) -> Unit = remember(layout, dispatchNineGridTap) {
        { keyIds ->
            for (keyId in keyIds) {
                val byte = keyId.removePrefix("9g_").firstOrNull() ?: continue
                val gridIdx = layout.gridKeys.indexOfFirst { it.keyByte == byte }
                if (gridIdx >= 0) {
                    val row = gridIdx / 3
                    val col = gridIdx % 3
                    dispatchNineGridTap(
                        layout.gridKeys[gridIdx], row, col,
                        -1, // no calibration shift: centre must stay exact
                        50f, 50f, 100f, 100f,
                    )
                } else {
                    val extraIdx = layout.extraBottomKeys.indexOfFirst { it.keyByte == byte }
                    if (extraIdx >= 0) {
                        val col = if (layout.extraBottomKeys.size == 2 && extraIdx == 1) 2 else 0
                        dispatchNineGridTap(
                            layout.extraBottomKeys[extraIdx], 3, col,
                            -1,
                            50f, 50f, 100f, 100f,
                        )
                    }
                }
            }
        }
    }

    CompositionLocalProvider(LocalCalibrationProfile provides calibrationProfile) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(gridHeight)
            .padding(horizontal = 6.dp, vertical = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(keyGap),
    ) {
        // Lingxi left vertical sidebar: exact legal head syllables for instant
        // disambiguation. The column width is reserved permanently; when idle it
        // shows quick punctuation instead, so keys never resize/shift on compose.
        NineGridSidebarHost(
            modifier = Modifier
                .width(KeyboardLayoutInvariants.headSidebarWidthDp(true).dp)
                .fillMaxHeight(),
            keycapVisualStateFlow = keycapVisualStateFlow,
            triggerHaptic = triggerHaptic,
            onLockHeadSyllable = onLockHeadSyllable,
            onPunctuation = onCommitRawSymbol,
        )

        Column(
            modifier = Modifier
                .weight(1f)
                .fillMaxHeight(),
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
                            rowIdx = 0,
                            colIdx = colIdx,
                            keycapVisualStateFlow = keycapVisualStateFlow,
                            insetFraction = insetFraction,
                            bucket = bucket,
                            rolloverController = rolloverController,
                            palmTouchTracker = palmTouchTracker,
                            touchCalibrator = touchCalibrator,
                            isPrivateMode = isPrivateMode,
                            disabled = cursorDragging,
                            onTouchDownHaptic = triggerHaptic,
                            onGridTapAt = dispatchNineGridTap,
                            onLongPressKey = stableLongPressKey,
                            glideEnabled = swipeTypingEnabled,
                            glideRegistry = glideRegistry,
                            onGlideSequence = dispatchGlideSequence,
                        )
                    }
                }
                BackspaceActionKeyCap(
                    modifier = Modifier
                        .weight(RIGHT_ACTION_COLUMN_WEIGHT)
                        .fillMaxHeight(),
                    insetFraction = insetFraction,
                    disabled = cursorDragging,
                    onTouchDownHaptic = triggerHaptic,
                    onTap = onBackspace,
                    onSwipeLeft = onBackspaceSwipeClear,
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
                            rowIdx = 1,
                            colIdx = colIdx - 3,
                            keycapVisualStateFlow = keycapVisualStateFlow,
                            insetFraction = insetFraction,
                            bucket = bucket,
                            rolloverController = rolloverController,
                            palmTouchTracker = palmTouchTracker,
                            touchCalibrator = touchCalibrator,
                            isPrivateMode = isPrivateMode,
                            disabled = cursorDragging,
                            onTouchDownHaptic = triggerHaptic,
                            onGridTapAt = dispatchNineGridTap,
                            onLongPressKey = stableLongPressKey,
                            glideEnabled = swipeTypingEnabled,
                            glideRegistry = glideRegistry,
                            onGlideSequence = dispatchGlideSequence,
                        )
                    }
                }
                SideToneKeyHost(
                    modifier = Modifier
                        .weight(RIGHT_ACTION_COLUMN_WEIGHT)
                        .fillMaxHeight(),
                    keycapVisualStateFlow = keycapVisualStateFlow,
                    insetFraction = insetFraction,
                    disabled = cursorDragging,
                    onTouchDownHaptic = triggerHaptic,
                    onTap = onCycleTone,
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
                            rowIdx = 2,
                            colIdx = colIdx - 6,
                            keycapVisualStateFlow = keycapVisualStateFlow,
                            insetFraction = insetFraction,
                            bucket = bucket,
                            rolloverController = rolloverController,
                            palmTouchTracker = palmTouchTracker,
                            touchCalibrator = touchCalibrator,
                            isPrivateMode = isPrivateMode,
                            disabled = cursorDragging,
                            onTouchDownHaptic = triggerHaptic,
                            onGridTapAt = dispatchNineGridTap,
                            onLongPressKey = stableLongPressKey,
                            glideEnabled = swipeTypingEnabled,
                            glideRegistry = glideRegistry,
                            onGlideSequence = dispatchGlideSequence,
                        )
                    }
                }
                ClearOrPeriodKeyHost(
                    modifier = Modifier
                        .weight(RIGHT_ACTION_COLUMN_WEIGHT)
                        .fillMaxHeight(),
                    keycapVisualStateFlow = keycapVisualStateFlow,
                    insetFraction = insetFraction,
                    disabled = cursorDragging,
                    onTouchDownHaptic = triggerHaptic,
                    onClearComposing = onClearComposing,
                    onCommitRawSymbol = onCommitRawSymbol,
                )
            }

            // Row 4: [ㄈㄌㄝ, 空白/選字 (middle, swapped with ㄖㄥㄩ), ㄖㄥㄩ] + Enter (↵ / 送出)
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
                            val k0 = layout.extraBottomKeys[0]
                            val kv = layout.extraBottomKeys[1]
                            NineGridKeyCap(
                                modifier = Modifier
                                    .weight(1f)
                                    .fillMaxHeight(),
                                keySpec = k0,
                                rowIdx = 3,
                                colIdx = 0,
                                keycapVisualStateFlow = keycapVisualStateFlow,
                                insetFraction = insetFraction,
                                bucket = touchCalibrator.bucketForGridCell(3, 0),
                                rolloverController = rolloverController,
                                palmTouchTracker = palmTouchTracker,
                                touchCalibrator = touchCalibrator,
                                isPrivateMode = isPrivateMode,
                                disabled = cursorDragging,
                                onTouchDownHaptic = triggerHaptic,
                                onGridTapAt = dispatchNineGridTap,
                                onLongPressKey = stableLongPressKey,
                                glideEnabled = swipeTypingEnabled,
                                glideRegistry = glideRegistry,
                                onGlideSequence = dispatchGlideSequence,
                            )
                            SpaceCursorKeyCap(
                                modifier = Modifier
                                    .weight(1f)
                                    .fillMaxHeight(),
                                label = spaceKeyLabel(keycapVisualStateFlow, cursorDragging, "◀ 游標 ▶"),
                                insetFraction = insetFraction,
                                allowCursorDrag = !hasTokensState(keycapVisualStateFlow),
                                onTouchDownHaptic = triggerHaptic,
                                onCursorDragStateChange = onCursorDragStateChange,
                                onCursorMove = onCursorMove,
                                onTap = onCommitPrimaryOrSpace,
                            )
                            NineGridKeyCap(
                                modifier = Modifier
                                    .weight(1f)
                                    .fillMaxHeight(),
                                keySpec = kv,
                                rowIdx = 3,
                                colIdx = 2,
                                keycapVisualStateFlow = keycapVisualStateFlow,
                                insetFraction = insetFraction,
                                bucket = touchCalibrator.bucketForGridCell(3, 2),
                                rolloverController = rolloverController,
                                palmTouchTracker = palmTouchTracker,
                                touchCalibrator = touchCalibrator,
                                isPrivateMode = isPrivateMode,
                                disabled = cursorDragging,
                                onTouchDownHaptic = triggerHaptic,
                                onGridTapAt = dispatchNineGridTap,
                                onLongPressKey = stableLongPressKey,
                                glideEnabled = swipeTypingEnabled,
                                glideRegistry = glideRegistry,
                                onGlideSequence = dispatchGlideSequence,
                            )
                        }
                        1 -> {
                            val k0 = layout.extraBottomKeys[0]
                            NineGridKeyCap(
                                modifier = Modifier
                                    .weight(1f)
                                    .fillMaxHeight(),
                                keySpec = k0,
                                rowIdx = 3,
                                colIdx = 0,
                                keycapVisualStateFlow = keycapVisualStateFlow,
                                insetFraction = insetFraction,
                                bucket = touchCalibrator.bucketForGridCell(3, 0),
                                rolloverController = rolloverController,
                                palmTouchTracker = palmTouchTracker,
                                touchCalibrator = touchCalibrator,
                                isPrivateMode = isPrivateMode,
                                disabled = cursorDragging,
                                onTouchDownHaptic = triggerHaptic,
                                onGridTapAt = dispatchNineGridTap,
                                onLongPressKey = stableLongPressKey,
                                glideEnabled = swipeTypingEnabled,
                                glideRegistry = glideRegistry,
                                onGlideSequence = dispatchGlideSequence,
                            )
                            SpaceCursorKeyCap(
                                modifier = Modifier
                                    .weight(2f)
                                    .fillMaxHeight(),
                                label = spaceKeyLabel(keycapVisualStateFlow, cursorDragging, "◀ 滑動移標 ▶"),
                                insetFraction = insetFraction,
                                allowCursorDrag = !hasTokensState(keycapVisualStateFlow),
                                onTouchDownHaptic = triggerHaptic,
                                onCursorDragStateChange = onCursorDragStateChange,
                                onCursorMove = onCursorMove,
                                onTap = onCommitPrimaryOrSpace,
                            )
                        }
                        else -> {
                            SpaceCursorKeyCap(
                                modifier = Modifier
                                    .weight(3f)
                                    .fillMaxHeight(),
                                label = spaceKeyLabel(keycapVisualStateFlow, cursorDragging, "◀ 滑動移標 ▶"),
                                insetFraction = insetFraction,
                                allowCursorDrag = !hasTokensState(keycapVisualStateFlow),
                                onTouchDownHaptic = triggerHaptic,
                                onCursorDragStateChange = onCursorDragStateChange,
                                onCursorMove = onCursorMove,
                                onTap = onCommitPrimaryOrSpace,
                            )
                        }
                    }
                }

                EnterKeyHost(
                    modifier = Modifier
                        .weight(RIGHT_ACTION_COLUMN_WEIGHT)
                        .fillMaxHeight(),
                    keycapVisualStateFlow = keycapVisualStateFlow,
                    enterActionLabel = enterActionLabel,
                    insetFraction = insetFraction,
                    disabled = cursorDragging,
                    onTouchDownHaptic = triggerActionHaptic,
                    onTap = onEnter,
                )
            }
        }
    }
    }
}


/** Leaf slice readers: subscribe to the visual flow but only invalidate when
 *  the specific slice changes (derivedStateOf), keeping the static grid asleep. */
@Composable
private fun hasTokensState(flow: StateFlow<KeycapVisualState>): Boolean {
    val state = flow.collectAsState()
    val has by remember(flow) { derivedStateOf { state.value.hasTokens } }
    return has
}

@Composable
private fun spaceKeyLabel(
    flow: StateFlow<KeycapVisualState>,
    cursorDragging: Boolean,
    draggingLabel: String,
): String {
    val hasTokens = hasTokensState(flow)
    return when {
        cursorDragging -> draggingLabel
        hasTokens -> "選字"
        else -> "空白"
    }
}

@Composable
private fun NineGridSidebarHost(
    modifier: Modifier,
    keycapVisualStateFlow: StateFlow<KeycapVisualState>,
    triggerHaptic: () -> Unit,
    onLockHeadSyllable: (Int, Int) -> Unit,
    onPunctuation: (String) -> Unit,
) {
    val state = keycapVisualStateFlow.collectAsState()
    val options by remember(keycapVisualStateFlow) {
        derivedStateOf {
            if (state.value.hasTokens) state.value.headSyllables else emptyList()
        }
    }
    if (options.isNotEmpty()) {
        LingxiHeadSyllableSidebar(
            modifier = modifier,
            options = options,
            triggerHaptic = triggerHaptic,
            onSelectOption = { opt ->
                if (opt.selected) {
                    onLockHeadSyllable(-1, 0)
                } else {
                    onLockHeadSyllable(opt.syllableId, opt.endToken)
                }
            },
        )
    } else {
        IdleSidebarPunctuation(
            modifier = modifier,
            triggerHaptic = triggerHaptic,
            onPunctuation = onPunctuation,
        )
    }
}

@Composable
private fun SideToneKeyHost(
    modifier: Modifier,
    keycapVisualStateFlow: StateFlow<KeycapVisualState>,
    insetFraction: Float,
    disabled: Boolean,
    onTouchDownHaptic: () -> Unit,
    onTap: () -> Unit,
) {
    val state = keycapVisualStateFlow.collectAsState()
    val slice by remember(keycapVisualStateFlow) {
        derivedStateOf {
            Triple(state.value.activeTone, state.value.validTonesMask, state.value.hasTokens)
        }
    }
    SideToneKeyCap(
        modifier = modifier,
        activeTone = slice.first,
        validTonesMask = slice.second,
        hasTokens = slice.third,
        insetFraction = insetFraction,
        disabled = disabled,
        onTouchDownHaptic = onTouchDownHaptic,
        onTap = onTap,
    )
}

@Composable
private fun ClearOrPeriodKeyHost(
    modifier: Modifier,
    keycapVisualStateFlow: StateFlow<KeycapVisualState>,
    insetFraction: Float,
    disabled: Boolean,
    onTouchDownHaptic: () -> Unit,
    onClearComposing: () -> Unit,
    onCommitRawSymbol: (String) -> Unit,
) {
    val palette = LocalKeyboardPalette.current
    val hasTokens = hasTokensState(keycapVisualStateFlow)
    val curHas by rememberUpdatedState(hasTokens)
    val curClear by rememberUpdatedState(onClearComposing)
    val curRaw by rememberUpdatedState(onCommitRawSymbol)
    ActionKeyCap(
        modifier = modifier,
        label = if (hasTokens) "清空" else "。",
        fontSizeSp = if (hasTokens) 15f else 19f,
        backgroundColor = palette.keyActionSurface,
        textColor = if (hasTokens) palette.textSecondary else palette.textPrimary,
        insetFraction = insetFraction,
        disabled = disabled,
        onTouchDownHaptic = onTouchDownHaptic,
        onTap = remember {
            {
                if (curHas) curClear() else curRaw("。")
            }
        },
    )
}

@Composable
private fun EnterKeyHost(
    modifier: Modifier,
    keycapVisualStateFlow: StateFlow<KeycapVisualState>,
    enterActionLabel: String,
    insetFraction: Float,
    disabled: Boolean,
    onTouchDownHaptic: () -> Unit,
    onTap: () -> Unit,
) {
    val palette = LocalKeyboardPalette.current
    val hasTokens = hasTokensState(keycapVisualStateFlow)
    ActionKeyCap(
        modifier = modifier,
        label = if (hasTokens) "送出" else enterActionLabel,
        fontSizeSp = when {
            hasTokens -> 15f
            enterActionLabel.length >= 3 -> 13f
            enterActionLabel.length == 2 -> 15f
            else -> 20f
        },
        backgroundColor = palette.keyPrimaryAccent,
        textColor = palette.keyPrimaryOnAccent,
        insetFraction = insetFraction,
        disabled = disabled,
        onTouchDownHaptic = onTouchDownHaptic,
        onTap = onTap,
    )
}

/**
 * Idle state of the permanently reserved left sidebar column: quick punctuation.
 * Same width/background as the head-syllable sidebar so geometry is identical.
 */
@Composable
private fun IdleSidebarPunctuation(
    modifier: Modifier,
    triggerHaptic: () -> Unit,
    onPunctuation: (String) -> Unit,
) {
    val palette = LocalKeyboardPalette.current
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(10.dp))
            .background(palette.keyActionSurface.copy(alpha = 0.65f))
            .padding(vertical = 4.dp, horizontal = 3.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        for (punct in listOf("，", "。", "？", "！")) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
                    .clip(RoundedCornerShape(8.dp))
                    .background(palette.keySurface)
                    .instantClickable {
                        triggerHaptic()
                        onPunctuation(punct)
                    },
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = punct,
                    color = palette.textPrimary,
                    fontSize = 16.sp,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    softWrap = false,
                )
            }
        }
    }
}

/**
 * Lingxi-style left vertical syllable sidebar for nine-grid mode.
 * Lists exact legal starting Bopomofo syllables for token 0; tapping locks/unlocks instantly.
 */
@Composable
private fun LingxiHeadSyllableSidebar(
    modifier: Modifier,
    options: List<HeadSyllableOption>,
    triggerHaptic: () -> Unit,
    onSelectOption: (HeadSyllableOption) -> Unit,
) {
    val palette = LocalKeyboardPalette.current
    LazyColumn(
        modifier = modifier
            .clip(RoundedCornerShape(10.dp))
            .background(palette.keyActionSurface.copy(alpha = 0.65f))
            .padding(vertical = 4.dp, horizontal = 3.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        itemsIndexed(
            items = options,
            key = { _, opt -> "${opt.syllableId}_${opt.endToken}" },
        ) { _, opt ->
            val currentOpt by rememberUpdatedState(opt)
            val currentSelect by rememberUpdatedState(onSelectOption)
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(38.dp)
                    .clip(RoundedCornerShape(8.dp))
                    .background(
                        if (opt.selected) palette.keyPrimaryAccent else palette.keySurface
                    )
                    .instantClickable {
                        triggerHaptic()
                        currentSelect(currentOpt)
                    },
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = opt.text,
                    color = if (opt.selected) palette.keyPrimaryOnAccent else palette.textPrimary,
                    fontSize = if (opt.text.length >= 3) 13.sp else 15.sp,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    softWrap = false,
                )
            }
        }
    }
}

/**
 * Isolated 41-Key Standard Daqian full keyboard host collecting ONLY [keycapVisualStateFlow].
 * - 4 phonetic rows (Row 1: 11 keys with downward-guarded tone keys ˇ ˋ ˊ ˙, Row 2–4: 10 keys + ⌫)
 * - Row 5 action bar (123 / 符 / ， / wide 空白 with cursor drag / 。 / ↵)
 */
private data class KeyPreviewBubble(
    val keyId: String,
    val label: String,
    val centerX: Float,
    val topY: Float,
    val widthPx: Float,
)

@Composable
private fun Daqian41KeyboardHost(
    gridHeight: Dp,
    insetFraction: Float,
    calibrationProfile: Int = -1,
    keyPreviewEnabled: Boolean = true,
    keyDimmingEnabled: Boolean = true,
    enterActionLabel: String = "↵",
    daqian41TouchMode: Daqian41TouchMode = Daqian41TouchMode.INSTANT_PRECISION,
    swipeEnglishDigitsEnabled: Boolean,
    swipeTypingEnabled: Boolean = true,
    glideTrailEnabled: Boolean = true,
    rolloverController: MultiTouchRolloverController,
    palmTouchTracker: PalmTouchTracker?,
    touchCalibrator: TouchCalibrator,
    isPrivateMode: Boolean,
    keycapVisualStateFlow: StateFlow<KeycapVisualState>,
    cursorDragging: Boolean,
    triggerHaptic: () -> Unit,
    triggerActionHaptic: () -> Unit = triggerHaptic,
    onExactSymbol: (Int) -> Unit,
    onSpatial41Packed: (Long, Long, Int) -> Unit,
    onPushTone: (Int) -> Unit,
    onGlideTone: (Int) -> Unit = onPushTone,
    onBackspace: () -> Unit,
    onBackspaceSwipeClear: () -> Unit,
    onCursorDragStateChange: (Boolean) -> Unit,
    onCursorMove: (Int) -> Unit,
    onCommitPrimaryOrSpace: () -> Unit,
    onEnter: () -> Unit,
    onCommitRawSymbol: (String) -> Unit,
    onSwitchToNumber: () -> Unit,
    onSwitchToPunct: () -> Unit,
    onToggle41KeyMode: () -> Unit,
) {
    val palette = LocalKeyboardPalette.current
    // Not collected: host stays asleep per keystroke; the dispatcher reads
    // StateFlow.value directly at tap time, and each key label derives its
    // own isLegal slice. (collectAsState here kept a collector coroutine
    // waking on every emission for no composition reader.)
    val curExact by rememberUpdatedState(onExactSymbol)
    val curSpatialPacked by rememberUpdatedState(onSpatial41Packed)
    val curTone by rememberUpdatedState(onPushTone)
    val curGlideTone by rememberUpdatedState(onGlideTone)
    val curRaw by rememberUpdatedState(onCommitRawSymbol)
    val curGlideTrailEnabled by rememberUpdatedState(glideTrailEnabled)
    val curKeyPreviewEnabled by rememberUpdatedState(keyPreviewEnabled)

    // Single shared stable dispatcher for all 41 keys — ZERO per-key lambda allocations per keystroke!
    val dispatchPhoneticTap: (Int, Int, Int, Float, Float, Float, Float) -> Unit =
        remember(touchCalibrator, calibrationProfile) {
            { rowIdx, colIdx, bucket, stableX, stableY, keyW, keyH ->
                val v = keycapVisualStateFlow.value
                val fineCell = if (bucket >= 0) {
                    touchCalibrator.fineCellFor41Key(rowIdx, colIdx, 10)
                } else {
                    -1
                }
                when (
                    val res = Daqian41SpatialModel.resolvePhoneticTouch(
                        row = rowIdx,
                        col = colIdx,
                        rawX = stableX,
                        rawY = stableY,
                        keyWidth = keyW,
                        keyHeight = keyH,
                        dimmingMask = v.dimmingMask,
                        validTonesMask = v.validTonesMask,
                        expectingTone = v.expectingTone,
                        touchCalibrator = touchCalibrator,
                        bucket = bucket,
                        profile = if (bucket >= 0) calibrationProfile else -1,
                        fineCell = fineCell,
                    )
                ) {
                    is Spatial41Resolution.ExactSuc -> curExact(res.symId)
                    is Spatial41Resolution.RedirectTone -> curTone(res.toneId)
                    is Spatial41Resolution.SpatialDistribution ->
                        curSpatialPacked(res.idsPacked, res.probsPacked, res.count)
                }
            }
        }
    val stableToneDispatch: (Int) -> Unit = remember { { toneId -> curTone(toneId) } }
    val stableRawDispatch: (String) -> Unit = remember { { text -> curRaw(text) } }

    val hGap = KeyboardLayoutInvariants.DAQIAN41_H_GAP_DP.dp
    val vGap = KeyboardLayoutInvariants.DAQIAN41_V_GAP_DP.dp
    // Live key bounds for glide typing & draw-phase key preview popup; filled during layout only.
    val glideRegistry = remember { GlideGeometryRegistry() }
    // Optional glide trail & key preview bubble (41-key only). Read ONLY inside Canvas draw scope
    // so gliding / pressing draws at 120Hz with ZERO keycap recompositions!
    val glideTrailPointsState = remember { mutableStateOf<List<Offset>>(emptyList()) }
    val glideHostOriginState = remember { mutableStateOf(Offset.Zero) }
    val previewBubbleState = remember { mutableStateOf<KeyPreviewBubble?>(null) }
    val onKeyPreviewChange: (String, String, Boolean) -> Unit = remember(glideRegistry) {
        { keyId, label, pressed ->
            if (!pressed || !curKeyPreviewEnabled) {
                if (previewBubbleState.value?.keyId == keyId || !curKeyPreviewEnabled) {
                    previewBubbleState.value = null
                }
            } else {
                val cell = glideRegistry.cell(keyId)
                if (cell != null) {
                    val origin = glideHostOriginState.value
                    previewBubbleState.value = KeyPreviewBubble(
                        keyId = keyId,
                        label = label,
                        centerX = (cell.left + cell.right) * 0.5f - origin.x,
                        topY = cell.top - origin.y,
                        widthPx = cell.width,
                    )
                }
            }
        }
    }
    val onGlideTrailPoint: (Float, Float, Boolean) -> Unit = remember {
        { rootX, rootY, active ->
            if (!active) {
                if (glideTrailPointsState.value.isNotEmpty()) {
                    glideTrailPointsState.value = emptyList()
                }
            } else if (curGlideTrailEnabled) {
                val origin = glideHostOriginState.value
                val pt = Offset(rootX - origin.x, rootY - origin.y)
                val currentPts = glideTrailPointsState.value
                val last = currentPts.lastOrNull()
                if (last == null || (pt - last).getDistance() >= 18f) {
                    glideTrailPointsState.value = currentPts + pt
                }
            }
        }
    }
    // Glide release: crossed keys in order, each as a centre tap; tone keys
    // go through the unconditional queued tone path.
    val dispatchGlideSequence41: (List<String>) -> Unit = remember(dispatchPhoneticTap) {
        { keyIds ->
            for (keyId in keyIds) {
                val parts = keyId.removePrefix("41_").split("_")
                val row = parts.getOrNull(0)?.toIntOrNull() ?: continue
                val col = parts.getOrNull(1)?.toIntOrNull() ?: continue
                val key = Daqian41Layout.ALL_ROWS.getOrNull(row)?.getOrNull(col) ?: continue
                when (key) {
                    is Daqian41Key.Tone -> curGlideTone(key.toneId)
                    is Daqian41Key.Bopomofo -> dispatchPhoneticTap(
                        row, col,
                        -1, // no calibration shift: centre must stay exact
                        50f, 50f, 100f, 100f,
                    )
                }
            }
        }
    }
    // Same total height as nine-grid/panels so toggling never jumps.
    val fullHeight = gridHeight
    // Phase 5.5: In INSTANT_PRECISION mode (default), 41-key commits immediately at ACTION_DOWN
    // (0ms wait!) and disables narrow-key glide/flick mis-triggers. In GESTURE_FULL mode, vertical
    // flick & glide are active; if both are turned off, Commit-on-Down still activates automatically.
    val isInstantPrecision = daqian41TouchMode == Daqian41TouchMode.INSTANT_PRECISION
    val effectiveSwipeEngDigits = !isInstantPrecision && swipeEnglishDigitsEnabled
    val effectiveGlide41 = !isInstantPrecision && swipeTypingEnabled
    val commitOnDown41 = isInstantPrecision || (!effectiveSwipeEngDigits && !effectiveGlide41)

    CompositionLocalProvider(LocalCalibrationProfile provides calibrationProfile) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(fullHeight)
            .onPlaced { coords ->
                glideHostOriginState.value = coords.positionInRoot()
            },
    ) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 4.dp, vertical = 5.dp),
        verticalArrangement = Arrangement.spacedBy(vGap),
    ) {
        // Row 1 (10 keys): ㄅ ㄉ ˇ ˋ ㄓ ˊ ˙ ㄚ ㄞ ㄢ (ㄦ moved to bottom row)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f),
            horizontalArrangement = Arrangement.spacedBy(hGap),
        ) {
            Daqian41Layout.ROW_1.forEachIndexed { colIdx, key ->
                val bucket = touchCalibrator.bucketForCellFraction(0, 4, colIdx, 10)
                when (key) {
                    is Daqian41Key.Bopomofo -> {
                        Daqian41KeyCap(
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxHeight(),
                            rowIdx = 0,
                            colIdx = colIdx,
                            label = key.label,
                            toneId = 0,
                            keycapVisualStateFlow = keycapVisualStateFlow,
                            guardDownward = false,
                            commitOnDown = commitOnDown41,
                            swipeEnglishDigitsEnabled = effectiveSwipeEngDigits,
                            insetFraction = insetFraction,
                            bucket = bucket,
                            rolloverController = rolloverController,
                            palmTouchTracker = palmTouchTracker,
                            touchCalibrator = touchCalibrator,
                            isPrivateMode = isPrivateMode,
                            disabled = cursorDragging,
                            onTouchDownHaptic = triggerHaptic,
                            onPhoneticTapAt = dispatchPhoneticTap,
                            onToneTap = stableToneDispatch,
                            onRawSymbol = stableRawDispatch,
                            glideEnabled = effectiveGlide41,
                            glideRegistry = glideRegistry,
                            onGlideSequence = dispatchGlideSequence41,
                            onGlideTrailPoint = onGlideTrailPoint,
                            keyPreviewEnabled = keyPreviewEnabled,
                            keyDimmingEnabled = keyDimmingEnabled,
                            onKeyPreviewChange = onKeyPreviewChange,
                        )
                    }
                    is Daqian41Key.Tone -> {
                        Daqian41KeyCap(
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxHeight(),
                            rowIdx = 0,
                            colIdx = colIdx,
                            label = key.label,
                            toneId = key.toneId,
                            keycapVisualStateFlow = keycapVisualStateFlow,
                            guardDownward = key.guardDownward,
                            commitOnDown = commitOnDown41,
                            swipeEnglishDigitsEnabled = effectiveSwipeEngDigits,
                            insetFraction = insetFraction,
                            bucket = bucket,
                            rolloverController = rolloverController,
                            palmTouchTracker = palmTouchTracker,
                            touchCalibrator = touchCalibrator,
                            isPrivateMode = isPrivateMode,
                            disabled = cursorDragging,
                            onTouchDownHaptic = triggerHaptic,
                            onPhoneticTapAt = dispatchPhoneticTap,
                            onToneTap = stableToneDispatch,
                            onRawSymbol = stableRawDispatch,
                            glideEnabled = effectiveGlide41,
                            glideRegistry = glideRegistry,
                            onGlideSequence = dispatchGlideSequence41,
                            onGlideTrailPoint = onGlideTrailPoint,
                            keyPreviewEnabled = keyPreviewEnabled,
                            keyDimmingEnabled = keyDimmingEnabled,
                            onKeyPreviewChange = onKeyPreviewChange,
                        )
                    }
                }
            }
        }

        // Row 2 (10 keys): ㄆ ㄊ ㄍ ㄐ ㄔ ㄗ ㄧ ㄛ ㄟ ㄣ
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f),
            horizontalArrangement = Arrangement.spacedBy(hGap),
        ) {
            Daqian41Layout.ROW_2.forEachIndexed { colIdx, key ->
                val b = key as Daqian41Key.Bopomofo
                val bucket = touchCalibrator.bucketForCellFraction(1, 4, colIdx, 10)
                Daqian41KeyCap(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight(),
                    rowIdx = 1,
                    colIdx = colIdx,
                    label = b.label,
                    toneId = 0,
                    keycapVisualStateFlow = keycapVisualStateFlow,
                    guardDownward = false,
                    commitOnDown = commitOnDown41,
                    swipeEnglishDigitsEnabled = effectiveSwipeEngDigits,
                    insetFraction = insetFraction,
                    bucket = bucket,
                    rolloverController = rolloverController,
                    palmTouchTracker = palmTouchTracker,
                    touchCalibrator = touchCalibrator,
                    isPrivateMode = isPrivateMode,
                    disabled = cursorDragging,
                    onTouchDownHaptic = triggerHaptic,
                    onPhoneticTapAt = dispatchPhoneticTap,
                    onToneTap = stableToneDispatch,
                    onRawSymbol = stableRawDispatch,
                    glideEnabled = effectiveGlide41,
                    glideRegistry = glideRegistry,
                    onGlideSequence = dispatchGlideSequence41,
                    onGlideTrailPoint = onGlideTrailPoint,
                    keyPreviewEnabled = keyPreviewEnabled,
                    keyDimmingEnabled = keyDimmingEnabled,
                    onKeyPreviewChange = onKeyPreviewChange,
                )
            }
        }

        // Row 3 (10 keys): ㄇ ㄋ ㄎ ㄑ ㄕ ㄘ ㄨ ㄜ ㄠ ㄤ
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f),
            horizontalArrangement = Arrangement.spacedBy(hGap),
        ) {
            Daqian41Layout.ROW_3.forEachIndexed { colIdx, key ->
                val b = key as Daqian41Key.Bopomofo
                val bucket = touchCalibrator.bucketForCellFraction(2, 4, colIdx, 10)
                Daqian41KeyCap(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight(),
                    rowIdx = 2,
                    colIdx = colIdx,
                    label = b.label,
                    toneId = 0,
                    keycapVisualStateFlow = keycapVisualStateFlow,
                    guardDownward = false,
                    commitOnDown = commitOnDown41,
                    swipeEnglishDigitsEnabled = effectiveSwipeEngDigits,
                    insetFraction = insetFraction,
                    bucket = bucket,
                    rolloverController = rolloverController,
                    palmTouchTracker = palmTouchTracker,
                    touchCalibrator = touchCalibrator,
                    isPrivateMode = isPrivateMode,
                    disabled = cursorDragging,
                    onTouchDownHaptic = triggerHaptic,
                    onPhoneticTapAt = dispatchPhoneticTap,
                    onToneTap = stableToneDispatch,
                    onRawSymbol = stableRawDispatch,
                    glideEnabled = effectiveGlide41,
                    glideRegistry = glideRegistry,
                    onGlideSequence = dispatchGlideSequence41,
                    onGlideTrailPoint = onGlideTrailPoint,
                    keyPreviewEnabled = keyPreviewEnabled,
                    keyDimmingEnabled = keyDimmingEnabled,
                    onKeyPreviewChange = onKeyPreviewChange,
                )
            }
        }

        // Row 4 (10 keys): ㄈ ㄌ ㄏ ㄒ ㄖ ㄙ ㄩ ㄝ ㄡ ㄥ (⌫ moved to bottom row, keys widen)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f),
            horizontalArrangement = Arrangement.spacedBy(hGap),
        ) {
            Daqian41Layout.ROW_4.forEachIndexed { colIdx, key ->
                val b = key as Daqian41Key.Bopomofo
                val bucket = touchCalibrator.bucketForCellFraction(3, 4, colIdx, 10)
                Daqian41KeyCap(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight(),
                    rowIdx = 3,
                    colIdx = colIdx,
                    label = b.label,
                    toneId = 0,
                    keycapVisualStateFlow = keycapVisualStateFlow,
                    guardDownward = false,
                    commitOnDown = commitOnDown41,
                    swipeEnglishDigitsEnabled = effectiveSwipeEngDigits,
                    insetFraction = insetFraction,
                    bucket = bucket,
                    rolloverController = rolloverController,
                    palmTouchTracker = palmTouchTracker,
                    touchCalibrator = touchCalibrator,
                    isPrivateMode = isPrivateMode,
                    disabled = cursorDragging,
                    onTouchDownHaptic = triggerHaptic,
                    onPhoneticTapAt = dispatchPhoneticTap,
                    onToneTap = stableToneDispatch,
                    onRawSymbol = stableRawDispatch,
                    glideEnabled = effectiveGlide41,
                    glideRegistry = glideRegistry,
                    onGlideSequence = dispatchGlideSequence41,
                    onGlideTrailPoint = onGlideTrailPoint,
                    keyPreviewEnabled = keyPreviewEnabled,
                    keyDimmingEnabled = keyDimmingEnabled,
                    onKeyPreviewChange = onKeyPreviewChange,
                )
            }
        }

        // Row 5 in its own host: hasTokens flips (first key / commit) must
        // not recompose the 41-key host and wake every keycap.
        Daqian41ActionRowHost(
            modifier = Modifier.weight(1f),
            hGap = hGap,
            insetFraction = insetFraction,
            cursorDragging = cursorDragging,
            enterActionLabel = enterActionLabel,
            keycapVisualStateFlow = keycapVisualStateFlow,
            triggerHaptic = triggerHaptic,
            triggerActionHaptic = triggerActionHaptic,
            onSwitchToNumber = onSwitchToNumber,
            onSwitchToPunct = onSwitchToPunct,
            onToggle41KeyMode = onToggle41KeyMode,
            onErTap = { curExact(Daqian41Layout.BOTTOM_ER.symId) },
            onBackspace = onBackspace,
            onBackspaceSwipeClear = onBackspaceSwipeClear,
            onCommitRawSymbol = onCommitRawSymbol,
            onCursorDragStateChange = onCursorDragStateChange,
            onCursorMove = onCursorMove,
            onCommitPrimaryOrSpace = onCommitPrimaryOrSpace,
            onEnter = onEnter,
        )
    }
        // Single overlay Canvas for glide trail + key preview bubble:
        // two stacked fillMaxSize canvases meant two full-grid layers
        // invalidated/redrawn on every tap (bubble show/hide) and glide
        // move. One layer, state read only in draw scope, zero recomposition.
        if (glideTrailEnabled || keyPreviewEnabled) {
            val trailColor = palette.keyPrimaryAccent.copy(alpha = 0.55f)
            val trailPath = remember { Path() }
            val bubbleBg = palette.keyPrimaryAccent
            val bubbleTextArgb = palette.keyPrimaryOnAccent.toArgb()
            val textPaint = remember(bubbleTextArgb) {
                android.graphics.Paint().apply {
                    isAntiAlias = true
                    color = bubbleTextArgb
                    textAlign = android.graphics.Paint.Align.CENTER
                    typeface = android.graphics.Typeface.DEFAULT_BOLD
                }
            }
            Canvas(modifier = Modifier.fillMaxSize()) {
                if (glideTrailEnabled) {
                    val pts = glideTrailPointsState.value
                    if (pts.size >= 2) {
                        trailPath.reset()
                        trailPath.moveTo(pts[0].x, pts[0].y)
                        for (i in 1 until pts.size) {
                            trailPath.lineTo(pts[i].x, pts[i].y)
                        }
                        drawPath(path = trailPath, color = trailColor, style = Stroke(width = 10f))
                    }
                }
                if (keyPreviewEnabled) {
                    val b = previewBubbleState.value
                    if (b != null) {
                        val bubbleW = (b.widthPx * 1.45f).coerceAtLeast(44.dp.toPx())
                        val bubbleH = 50.dp.toPx()
                        val left = (b.centerX - bubbleW * 0.5f).coerceIn(2.dp.toPx(), (size.width - bubbleW - 2.dp.toPx()).coerceAtLeast(2f))
                        val top = (b.topY - bubbleH - 4.dp.toPx()).coerceAtLeast(2.dp.toPx())
                        drawRoundRect(
                            color = bubbleBg,
                            topLeft = Offset(left, top),
                            size = Size(bubbleW, bubbleH),
                            cornerRadius = CornerRadius(12.dp.toPx(), 12.dp.toPx()),
                        )
                        textPaint.textSize = 24.sp.toPx()
                        val fm = textPaint.fontMetrics
                        val textY = top + bubbleH * 0.5f - (fm.ascent + fm.descent) * 0.5f
                        drawIntoCanvas { canvas ->
                            canvas.nativeCanvas.drawText(b.label, left + bubbleW * 0.5f, textY, textPaint)
                        }
                    }
                }
            }
        }
    }
    }
}


/** 41-key bottom row host: collects only the hasTokens slice.
 *  Gboard-style concept (2027-01-02): ?123 | ， | 九宮格 | 注音(space) | ㄦ | ⌫ | ↵
 *  Weights sum to 10.0 (see KeyboardLayoutInvariants.DAQIAN41_BOTTOM_WEIGHTS)
 *  so the row shares the phonetic rows' width budget; total height is the
 *  same gridHeight as nine-grid, toggling never jumps. */
@Composable
private fun Daqian41ActionRowHost(
    modifier: Modifier,
    hGap: Dp,
    insetFraction: Float,
    cursorDragging: Boolean,
    enterActionLabel: String,
    keycapVisualStateFlow: StateFlow<KeycapVisualState>,
    triggerHaptic: () -> Unit,
    triggerActionHaptic: () -> Unit,
    onSwitchToNumber: () -> Unit,
    onSwitchToPunct: () -> Unit,
    onToggle41KeyMode: () -> Unit,
    onErTap: () -> Unit,
    onBackspace: () -> Unit,
    onBackspaceSwipeClear: () -> Unit,
    onCommitRawSymbol: (String) -> Unit,
    onCursorDragStateChange: (Boolean) -> Unit,
    onCursorMove: (Int) -> Unit,
    onCommitPrimaryOrSpace: () -> Unit,
    onEnter: () -> Unit,
) {
    val palette = LocalKeyboardPalette.current
    val hasTokens41 = hasTokensState(keycapVisualStateFlow)
    val w = KeyboardLayoutInvariants.DAQIAN41_BOTTOM_WEIGHTS
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .then(modifier),
        horizontalArrangement = Arrangement.spacedBy(hGap),
    ) {
        // ?123: tap = number pad, long-press = punctuation pad (符 entrance
        // also stays in the toolbar, so nothing is lost vs the old 符 key).
        ActionKeyCap(
            modifier = Modifier.weight(w[0]).fillMaxHeight(),
            label = "?123",
            fontSizeSp = 13f,
            backgroundColor = palette.keyActionSurface,
            textColor = palette.textPrimary,
            insetFraction = insetFraction,
            cornerDp = 12,
            disabled = cursorDragging,
            onTouchDownHaptic = triggerHaptic,
            onTap = onSwitchToNumber,
            onLongPress = onSwitchToPunct,
        )
        ActionKeyCap(
            modifier = Modifier.weight(w[1]).fillMaxHeight(),
            label = "，",
            fontSizeSp = 17f,
            backgroundColor = palette.keySurface,
            textColor = palette.textPrimary,
            insetFraction = insetFraction,
            cornerDp = 12,
            disabled = cursorDragging,
            onTouchDownHaptic = triggerHaptic,
            onTap = { onCommitRawSymbol("，") },
        )
        // Layout switch in the bottom row (globe-key position in the
        // reference); the toolbar duplicate is hidden in 41-key mode.
        ActionKeyCap(
            modifier = Modifier.weight(w[2]).fillMaxHeight(),
            label = "九宮格",
            fontSizeSp = 12.5f,
            backgroundColor = palette.keyActionSurface,
            textColor = palette.keyPrimaryAccent,
            insetFraction = insetFraction,
            cornerDp = 12,
            disabled = cursorDragging,
            onTouchDownHaptic = triggerHaptic,
            onTap = onToggle41KeyMode,
        )
        SpaceCursorKeyCap(
            modifier = Modifier.weight(w[3]).fillMaxHeight(),
            label = when {
                cursorDragging -> "◀ 滑動移標 ▶"
                hasTokens41 -> "空白 / 一聲"
                else -> "注音"
            },
            insetFraction = insetFraction,
            cornerDp = 12,
            allowCursorDrag = !hasTokens41,
            onTouchDownHaptic = triggerHaptic,
            onCursorDragStateChange = onCursorDragStateChange,
            onCursorMove = onCursorMove,
            onTap = onCommitPrimaryOrSpace,
        )
        // ㄦ as a real phonetic key in the bottom row (exact symbol dispatch).
        ActionKeyCap(
            modifier = Modifier.weight(w[4]).fillMaxHeight(),
            label = "ㄦ",
            fontSizeSp = 17f,
            backgroundColor = palette.keySurface,
            textColor = palette.textPrimary,
            insetFraction = insetFraction,
            cornerDp = 12,
            disabled = cursorDragging,
            onTouchDownHaptic = triggerHaptic,
            onTap = onErTap,
        )
        // Backspace moved down from row 4; hold-to-repeat + left-swipe clear kept.
        BackspaceActionKeyCap(
            modifier = Modifier.weight(w[5]).fillMaxHeight(),
            insetFraction = insetFraction,
            cornerDp = 12,
            disabled = cursorDragging,
            onTouchDownHaptic = triggerHaptic,
            onTap = onBackspace,
            onSwipeLeft = onBackspaceSwipeClear,
        )
        val idleEnter = enterActionLabel
        ActionKeyCap(
            modifier = Modifier.weight(w[6]).fillMaxHeight(),
            label = if (hasTokens41) "送出" else idleEnter,
            fontSizeSp = when {
                hasTokens41 -> 14f
                idleEnter.length >= 3 -> 12.5f
                idleEnter.length == 2 -> 14f
                else -> 18f
            },
            backgroundColor = palette.keyPrimaryAccent,
            textColor = palette.keyPrimaryOnAccent,
            insetFraction = insetFraction,
            cornerDp = 24,
            disabled = cursorDragging,
            onTouchDownHaptic = triggerActionHaptic,
            onTap = onEnter,
        )
    }
}

@Composable
private fun Daqian41KeyCap(
    modifier: Modifier,
    rowIdx: Int,
    colIdx: Int,
    label: String,
    toneId: Int,
    keycapVisualStateFlow: StateFlow<KeycapVisualState>,
    guardDownward: Boolean,
    commitOnDown: Boolean = false,
    swipeEnglishDigitsEnabled: Boolean,
    insetFraction: Float,
    bucket: Int,
    rolloverController: MultiTouchRolloverController,
    palmTouchTracker: PalmTouchTracker?,
    touchCalibrator: TouchCalibrator,
    isPrivateMode: Boolean,
    disabled: Boolean,
    onTouchDownHaptic: () -> Unit,
    onPhoneticTapAt: (Int, Int, Int, Float, Float, Float, Float) -> Unit,
    onToneTap: (Int) -> Unit,
    onRawSymbol: (String) -> Unit,
    glideEnabled: Boolean = false,
    glideRegistry: GlideGeometryRegistry? = null,
    onGlideSequence: ((List<String>) -> Unit)? = null,
    onGlideTrailPoint: ((Float, Float, Boolean) -> Unit)? = null,
    keyPreviewEnabled: Boolean = false,
    keyDimmingEnabled: Boolean = true,
    onKeyPreviewChange: ((String, String, Boolean) -> Unit)? = null,
) {
    val palette = LocalKeyboardPalette.current
    val calibrationProfile = LocalCalibrationProfile.current
    val fineCell = remember(rowIdx, colIdx, touchCalibrator) {
        touchCalibrator.fineCellFor41Key(rowIdx, colIdx, 10)
    }
    // Dimming legality is read ONLY inside Daqian41KeyLabel below. Reading it
    // here recomposed the entire keycap (Box + gesture modifier with its
    // rememberUpdatedState chain) for every key whose legality flipped —
    // in 41-key mode that is often 20+ keys per keystroke, the main visual
    // frame-drop source vs nine-grid's 11 keys. The keycap body now never
    // reads visual state, so it is skipped on every keystroke.
    val isToneKey = toneId > 0
    val normalBg = if (isToneKey) palette.keyActionSurface else palette.keySurface
    val pressedBg = palette.keySurfacePressed
    // Read ONLY inside drawBehind (Draw Phase) — ZERO recomposition on finger down/up!
    val pressedState = remember { mutableStateOf(false) }
    val keyId = remember(rowIdx, colIdx) { "41_${rowIdx}_$colIdx" }
    val swipeDownText = remember(rowIdx, colIdx, swipeEnglishDigitsEnabled) {
        if (swipeEnglishDigitsEnabled) Daqian41SwipeMap.swipeDownText(rowIdx, colIdx) else null
    }
    val swipeUpText = remember(rowIdx, colIdx, swipeEnglishDigitsEnabled) {
        if (swipeEnglishDigitsEnabled) Daqian41SwipeMap.swipeUpText(rowIdx, colIdx) else null
    }
    val onTapAt = remember(rowIdx, colIdx, bucket, toneId, onPhoneticTapAt, onToneTap) {
        { sx: Float, sy: Float, w: Float, h: Float ->
            if (toneId > 0) {
                onToneTap(toneId)
            } else {
                onPhoneticTapAt(rowIdx, colIdx, bucket, sx, sy, w, h)
            }
        }
    }
    val onSwipeDown = remember(swipeDownText, onRawSymbol) {
        swipeDownText?.let { text -> { onRawSymbol(text) } }
    }
    val onSwipeUp = remember(swipeUpText, onRawSymbol) {
        swipeUpText?.let { text -> { onRawSymbol(text) } }
    }
    val onPressedChange: (Boolean) -> Unit = remember(keyId, label, onKeyPreviewChange) {
        { p: Boolean ->
            pressedState.value = p
            onKeyPreviewChange?.invoke(keyId, label, p)
        }
    }

    Box(
        modifier = modifier
            .onPlaced { coords ->
                if ((glideEnabled || keyPreviewEnabled) && glideRegistry != null) {
                    val origin = coords.positionInRoot()
                    glideRegistry.register(
                        keyId, origin.x, origin.y,
                        origin.x + coords.size.width, origin.y + coords.size.height,
                    )
                }
            }
            .clip(RoundedCornerShape(KeyboardLayoutInvariants.DAQIAN41_KEY_CORNER_DP.dp))
            .drawBehind {
                drawRect(if (pressedState.value) pressedBg else normalBg)
            }
            .antiSlipInsetGesture(
                keyId = keyId,
                insetFraction = insetFraction,
                bucket = bucket,
                profile = calibrationProfile,
                fineCell = fineCell,
                isOuterLeftEdge = colIdx == 0,
                isOuterRightEdge = colIdx == 9,
                touchCalibrator = touchCalibrator,
                isPrivateMode = isPrivateMode,
                disabled = disabled,
                guardDownward = guardDownward,
                guardDownwardProvider = remember(guardDownward, keycapVisualStateFlow) {
                    { guardDownward && !keycapVisualStateFlow.value.hasTokens }
                },
                commitOnDown = commitOnDown,
                expandDownwardProvider = remember(toneId, keycapVisualStateFlow) {
                    {
                        if (toneId <= 0) {
                            false
                        } else {
                            val v = keycapVisualStateFlow.value
                            v.expectingTone &&
                                (!v.hasTokens ||
                                    (v.validTonesMask and (1 shl (toneId - 1))) != 0)
                        }
                    }
                },
                rolloverController = rolloverController,
                palmTouchTracker = palmTouchTracker,
                rolloverEligible = true,
                onPressedChange = onPressedChange,
                onTouchDownHaptic = onTouchDownHaptic,
                onTapAt = onTapAt,
                onLongPress = null,
                onSwipeDown = onSwipeDown,
                onSwipeUp = onSwipeUp,
                glideEnabled = glideEnabled,
                glideRegistry = glideRegistry,
                onGlideSequence = onGlideSequence,
                onGlideTrailPoint = onGlideTrailPoint,
            ),
        contentAlignment = Alignment.Center,
    ) {
        if (swipeDownText != null) {
            Text(
                text = swipeDownText,
                color = palette.textSecondary.copy(alpha = 0.55f),
                fontSize = 8.5.sp,
                lineHeight = 9.sp,
                maxLines = 1,
                softWrap = false,
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(top = 1.dp, end = 2.5.dp),
            )
        }
        Daqian41KeyLabel(
            label = label,
            toneId = toneId,
            keyDimmingEnabled = keyDimmingEnabled,
            keycapVisualStateFlow = keycapVisualStateFlow,
        )
    }
}

/** Leaf label: the only part of a 41-key cap that recomposes on a dimming
 *  flip, and only when this key's own legality actually changes. */
@Composable
private fun Daqian41KeyLabel(
    label: String,
    toneId: Int,
    keyDimmingEnabled: Boolean = true,
    keycapVisualStateFlow: StateFlow<KeycapVisualState>,
) {
    val palette = LocalKeyboardPalette.current
    val visualState = keycapVisualStateFlow.collectAsState()
    val isLegal by remember(label, toneId, keycapVisualStateFlow) {
        derivedStateOf {
            val v = visualState.value
            if (toneId > 0) {
                !v.hasTokens || (v.validTonesMask and (1 shl (toneId - 1))) != 0
            } else {
                BopomofoSymbols.isSymbolBright(v.dimmingMask, label.firstOrNull() ?: ' ')
            }
        }
    }
    Text(
        text = label,
        color = when {
            toneId > 0 && (isLegal || !keyDimmingEnabled) -> palette.keyPrimaryAccent
            isLegal || !keyDimmingEnabled -> palette.textPrimary
            // Lighter than nine-grid dimming: Gboard does not dim, and the
            // strong alpha swing read as flicker across 20+ keys.
            else -> palette.textDimmed41
        },
        fontSize = if (toneId > 0) 17.sp else 16.sp,
        fontWeight = FontWeight.Medium,
        maxLines = 1,
        softWrap = false,
    )
}

/**
 * Single-line composing bar combining clickable segments (for on-spot reading replacement &
 * session locking) with clean primary Bopomofo reading. Permanently mounted at fixed height;
 * displays on-device voice status or blank space when idle so toggling never jumps or tears down.
 */
@Composable
private fun SingleLineComposingBar(
    isComposing: Boolean,
    reading: String,
    segments: List<ComposingSegment>,
    focusStart: Int,
    focusEnd: Int,
    isPrivateMode: Boolean,
    hasTokens: Boolean,
    voiceUiState: VoiceUiState = VoiceUiState.Idle,
    onSegmentTap: (ComposingSegment) -> Unit,
    onClear: () -> Unit,
) {
    val palette = LocalKeyboardPalette.current
    val scrollState = rememberScrollState()

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(KeyboardLayoutInvariants.COMPOSING_BAR_HEIGHT_DP.dp)
            .background(palette.stripBackground)
            .padding(horizontal = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (!isComposing) {
            val voiceStatus = when (val vs = voiceUiState) {
                is VoiceUiState.Listening ->
                    if (vs.partialText.isEmpty()) "🎙 聆聽中…（再按麥克風停止）" else "🎙 ${vs.partialText}"
                is VoiceUiState.Message -> vs.text
                VoiceUiState.Idle -> null
            }
            if (voiceStatus != null) {
                Text(
                    text = voiceStatus,
                    color = if (voiceUiState is VoiceUiState.Listening) {
                        palette.keyPrimaryAccent
                    } else {
                        palette.textSecondary
                    },
                    fontSize = 13.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            return@Row
        }
        Row(
            modifier = Modifier
                .weight(1f)
                .horizontalScroll(scrollState),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            if (segments.isNotEmpty()) {
                segments.forEach { seg ->
                    val isFocused = focusStart >= 0 &&
                        seg.startToken < focusEnd && seg.endToken > focusStart ||
                        (focusStart >= 0 && focusEnd == focusStart &&
                            seg.startToken == focusStart)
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
                            .instantClickable { onSegmentTap(seg) }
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
                    .instantClickable(onClick = onClear),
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
            .height(KeyboardLayoutInvariants.TOP_STRIP_HEIGHT_DP.dp)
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
                .instantClickable(onClick = onConfirm)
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
                .instantClickable(onClick = onCancel)
                .padding(horizontal = 6.dp, vertical = 6.dp),
        )
    }
}

@Composable
private fun ToolbarTextButton(label: String, active: Boolean, onClick: () -> Unit) {
    val palette = LocalKeyboardPalette.current
    Box(
        modifier = Modifier
            .width(0.75.dp)
            .height(20.dp)
            .background(palette.hairlineDivider)
    )
    Box(
        modifier = Modifier
            .fillMaxHeight()
            .instantClickable(onClick = onClick)
            .padding(horizontal = 8.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            color = if (active) palette.keyPrimaryAccent else palette.textPrimary,
            fontSize = 13.sp,
            fontWeight = if (active) FontWeight.SemiBold else FontWeight.Medium,
            maxLines = 1,
        )
    }
}

/**
 * Toolbar microphone: the ONLY way voice recognition ever starts.
 * Fixed width in every strip state so the typing area never jumps.
 * Private/password fields show it dimmed; tapping explains it is disabled.
 */
@Composable
private fun MicToolbarButton(
    voiceUiState: VoiceUiState,
    isPrivateMode: Boolean,
    onMicTap: () -> Unit,
) {
    val palette = LocalKeyboardPalette.current
    val listening = voiceUiState is VoiceUiState.Listening
    Box(
        modifier = Modifier
            .width(0.75.dp)
            .height(20.dp)
            .background(palette.hairlineDivider)
    )
    Box(
        modifier = Modifier
            .width(44.dp)
            .fillMaxHeight()
            .background(
                if (listening) palette.keyPrimaryAccent.copy(alpha = 0.18f)
                else Color.Transparent
            )
            .instantClickable(onClick = onMicTap),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = if (listening) "■" else "🎙",
            color = when {
                listening -> palette.keyPrimaryAccent
                isPrivateMode -> palette.textDimmed
                else -> palette.textPrimary
            },
            fontSize = if (listening) 14.sp else 15.sp,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
        )
    }
}

@Composable
private fun CandidateStrip(
    candidates: List<CandidateItem>,
    nextWords: List<String>,
    matchedZhuyinShortcuts: List<TextShortcut>,
    inlineShortcut: TextShortcut?,
    clipboardSuggestion: ClipboardSuggestion?,
    is41KeyMode: Boolean,
    simplifiedOutputEnabled: Boolean,
    oneHandedMode: OneHandedMode,
    isFocusEditing: Boolean,
    isExpanded: Boolean,
    panelMode: KeyboardPanelMode,
    triggerHaptic: () -> Unit,
    onCandidateClick: (CandidateItem) -> Unit,
    onExpandCandidates: () -> Unit,
    onNextWordClick: (String) -> Unit,
    onApplyZhuyinShortcut: (TextShortcut) -> Unit,
    onApplyInlineShortcut: (TextShortcut) -> Unit,
    onApplyClipboardSuggestion: (ClipboardSuggestion) -> Unit,
    onDismissClipboardSuggestion: (ClipboardSuggestion) -> Unit,
    onCandidateLongPress: (CandidateItem) -> Unit,
    onPunctuation: (String) -> Unit,
    onToggle41KeyMode: () -> Unit,
    onToggleSimplifiedOutput: () -> Unit,
    onToggleOneHandedMode: () -> Unit,
    onToggleExpand: () -> Unit,
    onToggleNumberPad: () -> Unit,
    onTogglePunctPad: () -> Unit,
    onTogglePanel: (KeyboardPanelMode) -> Unit,
    onExitFocusEdit: () -> Unit,
    voiceUiState: VoiceUiState = VoiceUiState.Idle,
    isPrivateMode: Boolean = false,
    onMicTap: () -> Unit = {},
) {
    val palette = LocalKeyboardPalette.current
    val quickPuncts = remember { listOf("，", "。", "？", "！", "、", "：", "；", "…") }
    val listState = rememberLazyListState()
    val toolbarScrollState = rememberScrollState()
    var nextWordsDismissed by remember(nextWords) { mutableStateOf(false) }
    val firstCandText = candidates.firstOrNull()?.text

    // Snap candidate strip back to index 0 when a new keystroke updates top candidate
    // (skip when lazily expanding from 12 -> 72 where firstCandText stays identical).
    LaunchedEffect(firstCandText) {
        if (firstCandText != null && listState.firstVisibleItemIndex > 0) {
            listState.scrollToItem(0)
        }
    }

    // Lazy Top-K expansion via snapshotFlow inside LaunchedEffect — ZERO CandidateStrip
    // recomposition while scrolling the horizontal candidate strip!
    val curCandidateClick by rememberUpdatedState(onCandidateClick)
    val stableCandidateClick = remember { { item: CandidateItem -> curCandidateClick(item) } }
    val curCandidateLongPress by rememberUpdatedState(onCandidateLongPress)
    val stableCandidateLongPress = remember { { item: CandidateItem -> curCandidateLongPress(item) } }
    val curMicTap by rememberUpdatedState(onMicTap)
    val stableMicTap = remember { { curMicTap() } }
    val curToggleExpand by rememberUpdatedState(onToggleExpand)
    val stableToggleExpand = remember { { curToggleExpand() } }
    val curExpandCandidates by rememberUpdatedState(onExpandCandidates)
    LaunchedEffect(listState, candidates.size) {
        val count = candidates.size
        if (count in 8..16) {
            snapshotFlow { listState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: -1 }
                .distinctUntilChanged()
                .collect { lastVisibleIdx ->
                    if (lastVisibleIdx >= count - 3) {
                        curExpandCandidates()
                    }
                }
        }
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(KeyboardLayoutInvariants.TOP_STRIP_HEIGHT_DP.dp)
            .background(palette.stripBackground),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (candidates.isEmpty() && isFocusEditing) {
            Box(
                modifier = Modifier
                    .fillMaxHeight()
                    .instantClickable(onClick = onExitFocusEdit)
                    .padding(horizontal = 10.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = "改音✕",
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
            Spacer(modifier = Modifier.weight(1f))
            MicToolbarButton(voiceUiState, isPrivateMode, stableMicTap)
        } else if (candidates.isEmpty() && inlineShortcut != null) {
            // Phase 4: Inline text-shortcut replacement pill (e.g. typing `@@` -> email)
            Row(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight()
                    .padding(horizontal = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(16.dp))
                        .background(palette.keyPrimaryAccent.copy(alpha = 0.16f))
                        .border(1.dp, palette.keyPrimaryAccent, RoundedCornerShape(16.dp))
                        .instantClickable { onApplyInlineShortcut(inlineShortcut) }
                        .padding(horizontal = 12.dp, vertical = 6.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = "⚡ ${inlineShortcut.expansion}",
                        color = palette.keyPrimaryAccent,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        } else if (candidates.isEmpty() && nextWords.isNotEmpty() && !nextWordsDismissed) {
            // Phase 4: Post-commit Next-Word Prediction strip (personal bigram + Taiwan conversational table)
            Box(
                modifier = Modifier
                    .fillMaxHeight()
                    .instantClickable { nextWordsDismissed = true }
                    .padding(horizontal = 9.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = "☰",
                    color = palette.textSecondary,
                    fontSize = 14.sp,
                    maxLines = 1,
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
                itemsIndexed(nextWords) { idx, word ->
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
                            .instantClickable { onNextWordClick(word) }
                            .padding(horizontal = 12.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = word,
                            color = if (idx == 0) palette.keyPrimaryAccent else palette.textPrimary,
                            fontSize = 16.sp,
                            fontWeight = if (idx == 0) FontWeight.SemiBold else FontWeight.Normal,
                            maxLines = 1,
                        )
                    }
                }
            }
            MicToolbarButton(voiceUiState, isPrivateMode, stableMicTap)
        } else if (candidates.isEmpty()) {
            // Idle toolbar: optional smart clipboard OTP pill + scrollable flagship toolbar + quick punct
            Row(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight()
                    .horizontalScroll(toolbarScrollState),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (clipboardSuggestion != null) {
                    Row(
                        modifier = Modifier
                            .padding(start = 6.dp, end = 4.dp)
                            .clip(RoundedCornerShape(14.dp))
                            .background(palette.keyPrimaryAccent.copy(alpha = 0.15f))
                            .border(1.dp, palette.keyPrimaryAccent, RoundedCornerShape(14.dp))
                            .padding(horizontal = 8.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text(
                            text = clipboardSuggestion.badgeLabel,
                            color = palette.keyPrimaryAccent,
                            fontSize = 12.5.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            modifier = Modifier.instantClickable {
                                onApplyClipboardSuggestion(clipboardSuggestion)
                            },
                        )
                        Text(
                            text = "✕",
                            color = palette.textSecondary,
                            fontSize = 11.sp,
                            modifier = Modifier
                                .instantClickable { onDismissClipboardSuggestion(clipboardSuggestion) }
                                .padding(horizontal = 2.dp),
                        )
                    }
                }
                if (!is41KeyMode || panelMode != KeyboardPanelMode.ZHUYIN) Box(
                    modifier = Modifier
                        .fillMaxHeight()
                        .instantClickable(onClick = onToggle41KeyMode)
                        .padding(horizontal = 9.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = if (is41KeyMode) "九宮格" else "41鍵",
                        color = palette.keyPrimaryAccent,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                    )
                }
                if (!is41KeyMode || panelMode != KeyboardPanelMode.ZHUYIN) ToolbarTextButton(
                    label = if (panelMode == KeyboardPanelMode.NUMBER_PAD) "注音" else "123",
                    active = panelMode == KeyboardPanelMode.NUMBER_PAD,
                    onClick = onToggleNumberPad,
                )
                ToolbarTextButton(
                    label = if (panelMode == KeyboardPanelMode.PUNCTUATION_PAD) "注音" else "符",
                    active = panelMode == KeyboardPanelMode.PUNCTUATION_PAD,
                    onClick = onTogglePunctPad,
                )
                ToolbarTextButton(
                    label = if (panelMode == KeyboardPanelMode.ENGLISH) "注音" else "EN",
                    active = panelMode == KeyboardPanelMode.ENGLISH,
                    onClick = { onTogglePanel(KeyboardPanelMode.ENGLISH) },
                )
                ToolbarTextButton(
                    label = "☺",
                    active = panelMode == KeyboardPanelMode.EMOJI,
                    onClick = { onTogglePanel(KeyboardPanelMode.EMOJI) },
                )
                ToolbarTextButton(
                    label = "編輯",
                    active = panelMode == KeyboardPanelMode.TEXT_EDIT,
                    onClick = { onTogglePanel(KeyboardPanelMode.TEXT_EDIT) },
                )
                ToolbarTextButton(
                    label = "剪貼",
                    active = panelMode == KeyboardPanelMode.CLIPBOARD_HISTORY,
                    onClick = { onTogglePanel(KeyboardPanelMode.CLIPBOARD_HISTORY) },
                )
                ToolbarTextButton(
                    label = if (simplifiedOutputEnabled) "簡" else "繁",
                    active = simplifiedOutputEnabled,
                    onClick = onToggleSimplifiedOutput,
                )
                ToolbarTextButton(
                    label = "單手",
                    active = oneHandedMode != OneHandedMode.OFF,
                    onClick = onToggleOneHandedMode,
                )
                MicToolbarButton(voiceUiState, isPrivateMode, stableMicTap)
                quickPuncts.forEach { punct ->
                    Box(
                        modifier = Modifier
                            .width(0.75.dp)
                            .height(20.dp)
                            .background(palette.hairlineDivider)
                    )
                    Box(
                        modifier = Modifier
                            .fillMaxHeight()
                            .instantClickable { onPunctuation(punct) }
                            .padding(horizontal = 11.dp),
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
                        .instantClickable(onClick = onExitFocusEdit)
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
                state = listState,
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight(),
                contentPadding = PaddingValues(horizontal = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                // Phase 4: Local text-shortcut expansions matching current top candidates (e.g. 載具 -> /AB12345)
                if (matchedZhuyinShortcuts.isNotEmpty()) {
                    itemsIndexed(
                        items = matchedZhuyinShortcuts,
                        key = { idx, _ -> "sc_$idx" },
                    ) { _, sc ->
                        Box(
                            modifier = Modifier
                                .padding(end = 4.dp)
                                .clip(RoundedCornerShape(12.dp))
                                .background(palette.keyPrimaryAccent.copy(alpha = 0.14f))
                                .border(1.dp, palette.keyPrimaryAccent, RoundedCornerShape(12.dp))
                                .instantClickable { onApplyZhuyinShortcut(sc) }
                                .padding(horizontal = 10.dp, vertical = 5.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                text = "⚡ ${sc.expansion}",
                                color = palette.keyPrimaryAccent,
                                fontSize = 13.5.sp,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1,
                            )
                        }
                    }
                }
                // Slot-stable keys reuse existing CandidateChipCell nodes & pointerInput coroutines
                // across keystrokes instead of tearing down and recreating every visible cell.
                itemsIndexed(
                    items = candidates,
                    key = { idx, _ -> idx },
                ) { idx, item ->
                    if (idx > 0) {
                        Box(
                            modifier = Modifier
                                .width(1.dp)
                                .height(22.dp)
                                .background(palette.hairlineDivider)
                        )
                    }
                    CandidateChipCell(
                        slotKey = "cand_$idx",
                        item = item,
                        isPrimary = idx == 0,
                        triggerHaptic = triggerHaptic,
                        onTap = stableCandidateClick,
                        onLongPress = stableCandidateLongPress,
                    )
                }
            }
            MicToolbarButton(voiceUiState, isPrivateMode, stableMicTap)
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
                    .instantClickable(onClick = stableToggleExpand),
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

@Composable
private fun CandidateChipCell(
    slotKey: String,
    item: CandidateItem,
    isPrimary: Boolean,
    triggerHaptic: () -> Unit,
    onTap: (CandidateItem) -> Unit,
    onLongPress: (CandidateItem) -> Unit,
) {
    val palette = LocalKeyboardPalette.current
    val pressedBg = palette.keySurfacePressed
    val pressedState = remember { mutableStateOf(false) }
    val curItem by rememberUpdatedState(item)
    val curHaptic by rememberUpdatedState(triggerHaptic)
    val curTap by rememberUpdatedState(onTap)
    val curLongPress by rememberUpdatedState(onLongPress)
    val onPressedChange = remember { { p: Boolean -> pressedState.value = p } }
    val handleTap = remember {
        {
            curHaptic()
            curTap(curItem)
        }
    }
    val handleLongPress = remember {
        {
            curHaptic()
            curLongPress(curItem)
        }
    }

    Box(
        modifier = Modifier
            .fillMaxHeight()
            .drawBehind {
                if (pressedState.value) {
                    drawRect(pressedBg)
                }
            }
            .candidateTapOrLongPressGesture(
                itemKey = slotKey,
                onPressedChange = onPressedChange,
                onTap = handleTap,
                onLongPress = handleLongPress,
            )
            .padding(horizontal = 14.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = if (item.isCorrection) "${item.text}*" else item.text,
            color = if (isPrimary) palette.keyPrimaryAccent else palette.textPrimary,
            fontSize = 18.sp,
            fontWeight = if (isPrimary) FontWeight.SemiBold else FontWeight.Normal,
            maxLines = 1,
            softWrap = false,
        )
    }
}

/**
 * Expanded candidate grid categorized into 「詞組」 (phrases) and 「單字」 (single chars)
 * with a quick tone filter bar and reliable short-tap + long-press forget support.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ExpandedCandidateGrid(
    modifier: Modifier,
    candidates: List<CandidateItem>,
    isPrivateMode: Boolean,
    triggerHaptic: () -> Unit,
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
                        .instantClickable {
                            triggerHaptic()
                            selectedToneFilter = toneId
                        }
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
                    .instantClickable(onClick = onClose)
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
                        ExpandedCandidatePill(
                            item = item,
                            horizontalPad = 12.dp,
                            fontSizeSp = 16f,
                            isPrivateMode = isPrivateMode,
                            triggerHaptic = triggerHaptic,
                            onTap = onCandidateClick,
                            onLongPress = onCandidateLongPress,
                        )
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
                        ExpandedCandidatePill(
                            item = item,
                            horizontalPad = 14.dp,
                            fontSizeSp = 17f,
                            isPrivateMode = isPrivateMode,
                            triggerHaptic = triggerHaptic,
                            onTap = onCandidateClick,
                            onLongPress = onCandidateLongPress,
                        )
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

@Composable
private fun ExpandedCandidatePill(
    item: CandidateItem,
    horizontalPad: Dp,
    fontSizeSp: Float,
    isPrivateMode: Boolean,
    triggerHaptic: () -> Unit,
    onTap: (CandidateItem) -> Unit,
    onLongPress: (CandidateItem) -> Unit,
) {
    val palette = LocalKeyboardPalette.current
    // Pressed read only in drawBehind: a `var pressed by mutableStateOf`
    // read in composition recomposed the pill on finger down/up.
    val pressedState = remember { mutableStateOf(false) }
    val curItem by rememberUpdatedState(item)
    val curHaptic by rememberUpdatedState(triggerHaptic)
    val curTap by rememberUpdatedState(onTap)
    val curLongPress by rememberUpdatedState(onLongPress)
    val curPrivate by rememberUpdatedState(isPrivateMode)
    val onPressedChange = remember { { p: Boolean -> pressedState.value = p } }
    val handleTap = remember { { curHaptic(); curTap(curItem) } }
    val handleLongPress = remember {
        {
            if (!curPrivate) {
                curHaptic()
                curLongPress(curItem)
            }
        }
    }
    val normalBg = palette.keySurface
    val pressedBg = palette.keySurfacePressed

    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(8.dp))
            .drawBehind {
                drawRect(if (pressedState.value) pressedBg else normalBg)
            }
            .candidateTapOrLongPressGesture(
                // Slot-stable key: text-based keys restarted the pointerInput
                // coroutine whenever the candidate at this slot changed.
                itemKey = "exp_pill",
                onPressedChange = onPressedChange,
                onTap = handleTap,
                onLongPress = handleLongPress,
            )
            .padding(horizontal = horizontalPad, vertical = 8.dp),
    ) {
        Text(
            text = item.text,
            color = palette.textPrimary,
            fontSize = fontSizeSp.sp,
            maxLines = 1,
        )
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
    keyGap: Dp,
    insetFraction: Float,
    enterActionLabel: String = "↵",
    triggerHaptic: () -> Unit,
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
                            onTouchDownHaptic = triggerHaptic,
                            onTap = { onSymbol(d) },
                        )
                    }
                }
                when (rIdx) {
                    0 -> BackspaceActionKeyCap(
                        modifier = Modifier
                            .weight(RIGHT_ACTION_COLUMN_WEIGHT)
                            .fillMaxHeight(),
                        insetFraction = insetFraction,
                        disabled = false,
                        onTouchDownHaptic = triggerHaptic,
                        onTap = onBackspace,
                        onSwipeLeft = onBackspace,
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
                        onTouchDownHaptic = triggerHaptic,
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
                        onTouchDownHaptic = triggerHaptic,
                        onTap = onSwitchToPunct,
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
                    onTouchDownHaptic = triggerHaptic,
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
                    onTouchDownHaptic = triggerHaptic,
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
                    onTouchDownHaptic = triggerHaptic,
                    onTap = { onSymbol(" ") },
                )
            }
            ActionKeyCap(
                modifier = Modifier
                    .weight(RIGHT_ACTION_COLUMN_WEIGHT)
                    .fillMaxHeight(),
                label = enterActionLabel,
                fontSizeSp = when {
                    enterActionLabel.length >= 3 -> 13f
                    enterActionLabel.length == 2 -> 15f
                    else -> 20f
                },
                backgroundColor = palette.keyPrimaryAccent,
                textColor = palette.keyPrimaryOnAccent,
                insetFraction = insetFraction,
                onTouchDownHaptic = triggerHaptic,
                onTap = onEnter,
            )
        }
    }
}

@Composable
private fun PunctuationPadGrid(
    modifier: Modifier,
    keyGap: Dp,
    insetFraction: Float,
    triggerHaptic: () -> Unit,
    onSymbol: (String) -> Unit,
    onBackspace: () -> Unit,
    onSwitchToZhuyin: () -> Unit,
    onSwitchToNumber: () -> Unit,
) {
    val palette = LocalKeyboardPalette.current
    val rows = remember {
        listOf(
            listOf("，", "。", "？", "！", "～"),
            listOf("、", "：", "；", "…", "·"),
            listOf("「」", "（）", "『』", "\"\"", "【】"),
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
                        fontSizeSp = if (s.length >= 2) 15f else 19f,
                        backgroundColor = palette.keySurface,
                        textColor = palette.textPrimary,
                        insetFraction = insetFraction,
                        onTouchDownHaptic = triggerHaptic,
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
                onTouchDownHaptic = triggerHaptic,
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
                onTouchDownHaptic = triggerHaptic,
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
                onTouchDownHaptic = triggerHaptic,
                onTap = { onSymbol("—") },
            )
            BackspaceActionKeyCap(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight(),
                insetFraction = insetFraction,
                disabled = false,
                onTouchDownHaptic = triggerHaptic,
                onTap = onBackspace,
                onSwipeLeft = onBackspace,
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
            .height(KeyboardLayoutInvariants.TOP_STRIP_HEIGHT_DP.dp)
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
    rowIdx: Int,
    colIdx: Int,
    keycapVisualStateFlow: StateFlow<KeycapVisualState>,
    insetFraction: Float,
    bucket: Int,
    rolloverController: MultiTouchRolloverController,
    palmTouchTracker: PalmTouchTracker?,
    touchCalibrator: TouchCalibrator,
    isPrivateMode: Boolean,
    disabled: Boolean,
    onTouchDownHaptic: () -> Unit,
    onGridTapAt: (KeySpec, Int, Int, Int, Float, Float, Float, Float) -> Unit,
    onLongPressKey: (KeySpec) -> Unit,
    glideEnabled: Boolean = false,
    glideRegistry: GlideGeometryRegistry? = null,
    onGlideSequence: ((List<String>) -> Unit)? = null,
) {
    val palette = LocalKeyboardPalette.current
    val calibrationProfile = LocalCalibrationProfile.current
    val fineCell = remember(rowIdx, colIdx, touchCalibrator) {
        touchCalibrator.fineCellForNineGrid(rowIdx, colIdx)
    }
    val normalBg = palette.keySurface
    val pressedBg = palette.keySurfacePressed
    val pressedState = remember { mutableStateOf(false) }
    // Only this key's dim bits wake it; other keys' dimming changes skip it.
    val visualState = keycapVisualStateFlow.collectAsState()
    val keyDimBits by remember(keySpec) {
        derivedStateOf {
            BopomofoSymbols.keyDimBits(visualState.value.dimmingMask, keySpec.symbols)
        }
    }
    val keyId = remember(keySpec.keyByte) { "9g_${keySpec.keyByte}" }
    val onPressedChange = remember { { p: Boolean -> pressedState.value = p } }
    val onTapAt = remember(keySpec, rowIdx, colIdx, bucket, onGridTapAt) {
        { sx: Float, sy: Float, w: Float, h: Float ->
            onGridTapAt(keySpec, rowIdx, colIdx, bucket, sx, sy, w, h)
        }
    }
    val onLongPress = remember(keySpec, onLongPressKey) { { onLongPressKey(keySpec) } }

    Box(
        modifier = modifier
            .onPlaced { coords ->
                if (glideEnabled && glideRegistry != null) {
                    val origin = coords.positionInRoot()
                    glideRegistry.register(
                        keyId, origin.x, origin.y,
                        origin.x + coords.size.width, origin.y + coords.size.height,
                    )
                }
            }
            .clip(RoundedCornerShape(10.dp))
            .drawBehind {
                drawRect(if (pressedState.value) pressedBg else normalBg)
            }
            .antiSlipInsetGesture(
                keyId = keyId,
                insetFraction = insetFraction,
                bucket = bucket,
                profile = calibrationProfile,
                fineCell = fineCell,
                isOuterLeftEdge = false,
                isOuterRightEdge = false,
                touchCalibrator = touchCalibrator,
                isPrivateMode = isPrivateMode,
                disabled = disabled,
                guardDownward = false,
                rolloverController = rolloverController,
                palmTouchTracker = palmTouchTracker,
                rolloverEligible = true,
                onPressedChange = onPressedChange,
                onTouchDownHaptic = onTouchDownHaptic,
                onTapAt = onTapAt,
                onLongPress = onLongPress,
                glideEnabled = glideEnabled,
                glideRegistry = glideRegistry,
                onGlideSequence = onGlideSequence,
            ),
        contentAlignment = Alignment.Center,
    ) {
        Row(
            horizontalArrangement = Arrangement.spacedBy(1.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            keySpec.symbols.forEachIndexed { idx, ch ->
                val isLegal = (keyDimBits and (1 shl idx)) != 0
                Text(
                    text = ch.toString(),
                    color = if (isLegal) palette.textPrimary else palette.textDimmed,
                    fontSize = KeyboardLayoutInvariants.symbolFontSizeSp(keySpec.symbols.length).sp,
                    // Fixed weight: Medium<->Normal changed glyph widths and
                    // re-measured the whole row every keystroke (visible flicker).
                    fontWeight = FontWeight.Medium,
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
    onTouchDownHaptic: () -> Unit,
    onTap: () -> Unit,
) {
    val palette = LocalKeyboardPalette.current
    val normalBg = palette.keyActionSurface
    val pressedBg = palette.keySurfacePressed
    val pressedState = remember { mutableStateOf(false) }
    val onPressedChange = remember { { p: Boolean -> pressedState.value = p } }
    val toneLabels = remember { listOf(1 to "一", 2 to "二", 3 to "三", 4 to "四", 5 to "輕") }

    Box(
        modifier = modifier
            .clip(RoundedCornerShape(10.dp))
            .drawBehind {
                drawRect(if (pressedState.value) pressedBg else normalBg)
            }
            .antiSlipInsetGesture(
                insetFraction = insetFraction,
                bucket = -1,
                touchCalibrator = null,
                isPrivateMode = true,
                disabled = disabled,
                guardDownward = false,
                onPressedChange = onPressedChange,
                onTouchDownHaptic = onTouchDownHaptic,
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
                horizontalArrangement = Arrangement.spacedBy(0.5.dp),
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
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Medium,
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
    cornerDp: Int = 10,
    allowCursorDrag: Boolean,
    onTouchDownHaptic: () -> Unit,
    onCursorDragStateChange: (Boolean) -> Unit,
    onCursorMove: (Int) -> Unit,
    onTap: () -> Unit,
) {
    val palette = LocalKeyboardPalette.current
    val normalBg = palette.keyActionSurface
    val pressedBg = palette.keySurfacePressed
    val pressedState = remember { mutableStateOf(false) }
    val stepPx = with(LocalDensity.current) { 14.dp.toPx() }
    val curHaptic by rememberUpdatedState(onTouchDownHaptic)
    val curDragState by rememberUpdatedState(onCursorDragStateChange)
    val curMove by rememberUpdatedState(onCursorMove)
    val curTap by rememberUpdatedState(onTap)

    Box(
        modifier = modifier
            .clip(RoundedCornerShape(cornerDp.dp))
            .drawBehind {
                drawRect(if (pressedState.value) pressedBg else normalBg)
            }
            .pointerInput(insetFraction, allowCursorDrag, stepPx) {
                awaitEachGesture {
                    val down = awaitFirstDown(
                        requireUnconsumed = false,
                        pass = PointerEventPass.Initial,
                    )
                    val w = size.width.toFloat().coerceAtLeast(1f)
                    val h = size.height.toFloat().coerceAtLeast(1f)
                    val insetX = w * insetFraction
                    val insetY = h * insetFraction
                    if (down.position.x < insetX || down.position.x > w - insetX ||
                        down.position.y < insetY || down.position.y > h - insetY
                    ) {
                        return@awaitEachGesture
                    }

                    pressedState.value = true
                    curHaptic()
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
                                curDragState(true)
                            }

                            if (inCursorMode) {
                                change.consume()
                                val dx = cur.x - lastX
                                lastX = cur.x
                                accumDx += dx
                                if (abs(accumDx) >= stepPx) {
                                    val steps = (accumDx / stepPx).toInt()
                                    if (steps != 0) {
                                        curMove(steps)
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
                                    curTap()
                                }
                                break
                            }
                        }
                    } finally {
                        pressedState.value = false
                        if (inCursorMode) {
                            curDragState(false)
                        }
                    }
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            color = palette.textPrimary,
            fontSize = 14.sp,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
        )
    }
}

/**
 * Hold-to-repeat timing for the backspace key.
 *
 * Regression fix (2027-01-01 screen recording): long-press used to fire the
 * swipe-clear action once at 360ms, so holding delete never kept deleting.
 * Now a quick tap deletes once (on release, as before), holding past
 * [INITIAL_DELAY_MS] deletes repeatedly, and left-swipe still clears.
 */
internal object BackspaceRepeatPolicy {
    const val INITIAL_DELAY_MS = 400L
    const val REPEAT_INTERVAL_MS = 70L
    const val FAST_REPEAT_INTERVAL_MS = 40L
    const val FAST_AFTER_REPEATS = 12

    fun intervalMs(repeatCount: Int): Long =
        if (repeatCount >= FAST_AFTER_REPEATS) FAST_REPEAT_INTERVAL_MS else REPEAT_INTERVAL_MS
}

/**
 * Backspace key: tap deletes once, press-and-hold deletes repeatedly,
 * left-swipe (>= 36dp) quick-clears / deletes a word.
 */
@Composable
private fun BackspaceActionKeyCap(
    modifier: Modifier,
    insetFraction: Float,
    cornerDp: Int = 10,
    disabled: Boolean,
    onTouchDownHaptic: () -> Unit,
    onTap: () -> Unit,
    onSwipeLeft: () -> Unit,
) {
    val palette = LocalKeyboardPalette.current
    val normalBg = palette.keyActionSurface
    val pressedBg = palette.keySurfacePressed
    val pressedState = remember { mutableStateOf(false) }
    val swipeThresholdPx = with(LocalDensity.current) { 36.dp.toPx() }
    val curHaptic by rememberUpdatedState(onTouchDownHaptic)
    val curTap by rememberUpdatedState(onTap)
    val curSwipe by rememberUpdatedState(onSwipeLeft)

    Box(
        modifier = modifier
            .clip(RoundedCornerShape(cornerDp.dp))
            .drawBehind {
                drawRect(if (pressedState.value) pressedBg else normalBg)
            }
            .pointerInput(insetFraction, disabled, swipeThresholdPx) {
                awaitEachGesture {
                    val down = awaitFirstDown(
                        requireUnconsumed = false,
                        pass = PointerEventPass.Initial,
                    )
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

                    pressedState.value = true
                    curHaptic()
                    val downTime = down.uptimeMillis
                    val downX = down.position.x
                    val downY = down.position.y
                    var swipeFired = false
                    var repeatCount = 0
                    var nextRepeatAt = downTime + BackspaceRepeatPolicy.INITIAL_DELAY_MS
                    var lastEventTime = downTime

                    try {
                        while (true) {
                            val waitMs = (nextRepeatAt - lastEventTime).coerceAtLeast(1L)
                            val event = withTimeoutOrNull(waitMs) {
                                awaitPointerEvent(PointerEventPass.Main)
                            }
                            if (event == null) {
                                // Held past the initial delay with no pointer
                                // event: delete once per interval until release.
                                curTap()
                                repeatCount++
                                lastEventTime = nextRepeatAt
                                nextRepeatAt += BackspaceRepeatPolicy.intervalMs(repeatCount)
                                continue
                            }
                            val change = event.changes.firstOrNull { it.id == down.id } ?: break
                            lastEventTime = change.uptimeMillis
                            val dx = change.position.x - downX
                            val dy = change.position.y - downY

                            if (!swipeFired && dx <= -swipeThresholdPx && abs(dy) < swipeThresholdPx) {
                                swipeFired = true
                                change.consume()
                                curHaptic()
                                curSwipe()
                                break
                            }
                            // Pointer events kept arriving while held (finger
                            // micro-movement): fire any repeats that are due.
                            while (change.pressed && lastEventTime >= nextRepeatAt) {
                                curTap()
                                repeatCount++
                                nextRepeatAt += BackspaceRepeatPolicy.intervalMs(repeatCount)
                            }
                            if (!change.pressed) {
                                if (!swipeFired && repeatCount == 0) {
                                    curTap()
                                }
                                break
                            }
                        }
                    } finally {
                        pressedState.value = false
                    }
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = "⌫",
            color = palette.textPrimary,
            fontSize = 19.sp,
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
    cornerDp: Int = 10,
    fontSizeSp: Float = 15f,
    disabled: Boolean = false,
    onTouchDownHaptic: () -> Unit,
    onTap: () -> Unit,
    onLongPress: (() -> Unit)? = null,
) {
    val palette = LocalKeyboardPalette.current
    val pressedBg = palette.keySurfacePressed
    val pressedState = remember { mutableStateOf(false) }
    val onPressedChange = remember { { p: Boolean -> pressedState.value = p } }

    Box(
        modifier = modifier
            .clip(RoundedCornerShape(cornerDp.dp))
            .drawBehind {
                drawRect(if (pressedState.value) pressedBg else backgroundColor)
            }
            .antiSlipInsetGesture(
                insetFraction = insetFraction,
                bucket = -1,
                touchCalibrator = null,
                isPrivateMode = true,
                disabled = disabled,
                guardDownward = false,
                onPressedChange = onPressedChange,
                onTouchDownHaptic = onTouchDownHaptic,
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
 * Reliable short-tap + long-press gesture for candidate items inside `LazyRow` and `FlowRow`.
 *
 * Phase 3B: Implemented as a direct `@Composable` Modifier extension (zero `Modifier.composed`
 * sub-composition allocation overhead) paired with slot-stable keys so candidate nodes and
 * pointerInput coroutines are reused across keystrokes.
 */
@Composable
private fun Modifier.candidateTapOrLongPressGesture(
    itemKey: String,
    onPressedChange: (Boolean) -> Unit,
    onTap: () -> Unit,
    onLongPress: () -> Unit,
): Modifier {
    val touchSlop = LocalViewConfiguration.current.touchSlop
    val curPressed by rememberUpdatedState(onPressedChange)
    val curTap by rememberUpdatedState(onTap)
    val curLongPress by rememberUpdatedState(onLongPress)

    return this.pointerInput(itemKey, touchSlop) {
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false)
            val downX = down.position.x
            val downY = down.position.y
            val downTime = down.uptimeMillis
            val slopLimit = touchSlop * 1.4f
            var movedPastSlop = false
            var longPressFired = false
            curPressed(true)

            try {
                while (true) {
                    val event = if (!movedPastSlop && !longPressFired) {
                        val remaining = (420L - (currentEvent.changes.firstOrNull()?.uptimeMillis?.minus(downTime) ?: 0L))
                            .coerceAtLeast(1L)
                        withTimeoutOrNull(remaining) {
                            awaitPointerEvent(PointerEventPass.Main)
                        }
                    } else {
                        awaitPointerEvent(PointerEventPass.Main)
                    }

                    if (event == null) {
                        if (!movedPastSlop && !longPressFired) {
                            longPressFired = true
                            curLongPress()
                        }
                        continue
                    }

                    val change = event.changes.firstOrNull { it.id == down.id } ?: break
                    val dx = change.position.x - downX
                    val dy = change.position.y - downY
                    if (!movedPastSlop && (abs(dx) > slopLimit || abs(dy) > slopLimit)) {
                        movedPastSlop = true
                        curPressed(false)
                    }
                    if (!change.pressed) {
                        if (!movedPastSlop && !longPressFired) {
                            change.consume()
                            curTap()
                        }
                        break
                    }
                }
            } finally {
                curPressed(false)
            }
        }
    }
}

/**
 * Custom zero-subcomposition pointer gesture modifier (Phase 3B) combining:
 * 1. Instant `ACTION_DOWN` (`PointerEventPass.Initial`) linear haptic + draw-phase pressed state.
 * 2. Palm rejection (abnormal contact major axis & Android 12+/13+ system `FLAG_CANCELED`).
 * 3. True Multi-Touch Rollover keyed by persistent `PointerId` (second finger down immediately
 *    early-commits first finger with frozen stable contact coordinates — zero double-fire).
 * 4. 4-bucket unordered Gaussian spatial touch offset compensation (`TouchCalibrator.adjustX/Y`).
 * 5. Invisible hitbox inset + dynamic Row 1 tone downward guard/expansion (`expectingTone`).
 * 6. Lift-off anti-slip hysteresis + dual displacement/velocity vertical swipe English/digits.
 * 7. Direct `@Composable` Modifier (replaces deprecated `Modifier.composed`) so unchanged keycaps
 *    are 100% skipped by Compose during 120Hz typing.
 */
@Composable
private fun Modifier.antiSlipInsetGesture(
    insetFraction: Float,
    bucket: Int,
    touchCalibrator: TouchCalibrator?,
    isPrivateMode: Boolean,
    disabled: Boolean,
    guardDownward: Boolean,
    onPressedChange: (Boolean) -> Unit,
    onTouchDownHaptic: () -> Unit,
    onTap: () -> Unit = {},
    onLongPress: (() -> Unit)? = null,
    keyId: String = "",
    profile: Int = -1,
    fineCell: Int = -1,
    isOuterLeftEdge: Boolean = true,
    isOuterRightEdge: Boolean = true,
    commitOnDown: Boolean = false,
    // Evaluated once at finger-down (not read in composition): the 41-key
    // tone expansion/guard depend on live visual state, and reading them in
    // the keycap body would recompose the whole keycap on every dimming flip.
    guardDownwardProvider: (() -> Boolean)? = null,
    expandDownwardProvider: () -> Boolean = { false },
    rolloverController: MultiTouchRolloverController? = null,
    palmTouchTracker: PalmTouchTracker? = null,
    rolloverEligible: Boolean = false,
    onTapAt: ((stableX: Float, stableY: Float, keyW: Float, keyH: Float) -> Unit)? = null,
    onSwipeDown: (() -> Unit)? = null,
    onSwipeUp: (() -> Unit)? = null,
    glideEnabled: Boolean = false,
    glideRegistry: GlideGeometryRegistry? = null,
    onGlideSequence: ((List<String>) -> Unit)? = null,
    onGlideTrailPoint: ((Float, Float, Boolean) -> Unit)? = null,
): Modifier {
    val densityPx = LocalDensity.current.density.coerceAtLeast(1f)
    val maxThumbMajorPx = PalmTouchTracker.MAX_THUMB_MAJOR_DP * densityPx
    val curPressed by rememberUpdatedState(onPressedChange)
    val curHaptic by rememberUpdatedState(onTouchDownHaptic)
    val curTap by rememberUpdatedState(onTap)
    val curTapAt by rememberUpdatedState(onTapAt)
    val curLongPress by rememberUpdatedState(onLongPress)
    val curSwipeDown by rememberUpdatedState(onSwipeDown)
    val curSwipeUp by rememberUpdatedState(onSwipeUp)
    val curGuardDownward by rememberUpdatedState(guardDownward)
    val curGuardDownwardProvider by rememberUpdatedState(guardDownwardProvider)
    val curExpandDownward by rememberUpdatedState(expandDownwardProvider)
    val curGlideEnabled by rememberUpdatedState(glideEnabled)
    val curGlideSequence by rememberUpdatedState(onGlideSequence)
    val curGlideTrail by rememberUpdatedState(onGlideTrailPoint)

    return this.pointerInput(
        insetFraction,
        bucket,
        profile,
        fineCell,
        isOuterLeftEdge,
        isOuterRightEdge,
        commitOnDown,
        isPrivateMode,
        disabled,
        rolloverController,
        rolloverEligible,
        glideEnabled,
        glideRegistry,
    ) {
        awaitEachGesture {
            val down = awaitFirstDown(
                requireUnconsumed = false,
                pass = PointerEventPass.Initial,
            )
            if (disabled) return@awaitEachGesture
            val w = size.width.toFloat().coerceAtLeast(1f)
            val h = size.height.toFloat().coerceAtLeast(1f)
            val expandDown = curExpandDownward()
            val guardDown = (curGuardDownwardProvider?.invoke() ?: curGuardDownward) && !expandDown
            val insetX = w * insetFraction
            val topInsetY = h * insetFraction
            val bottomInsetY = when {
                expandDown -> 0f
                guardDown -> h * maxOf(insetFraction, 0.14f)
                else -> h * insetFraction
            }

            val rawX = down.position.x
            val rawY = down.position.y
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

            // Phase 5 Gap Boundary Rescue:
            // - Spatial phonetic keys (`curTapAt != null`): keep outer screen-bezel rejection
            //   (prevents thin-bezel / curved-edge palm mistouches), but NEVER swallow taps on
            //   interior key-to-key seams — pass them to Spatial41/NineGridSpatialModel so the
            //   2D Gaussian × LM resolves straddled borders instead of dropping a keystroke!
            // - Non-spatial action keys: keep full 4-side invisible hitbox inset.
            val hasSpatialResolver = curTapAt != null
            val rejectLeft = (!hasSpatialResolver || isOuterLeftEdge) && adjX < insetX
            val rejectRight = (!hasSpatialResolver || isOuterRightEdge) && adjX > w - insetX
            val rejectTop = !hasSpatialResolver && adjY < topInsetY
            val rejectBottom = (!hasSpatialResolver || guardDown) && adjY > h - bottomInsetY
            if (rejectLeft || rejectRight || rejectTop || rejectBottom) {
                return@awaitEachGesture
            }

            val pointerId = down.id.value
            val downTime = down.uptimeMillis
            val downMajorPx = palmTouchTracker?.touchMajorAt(downTime) ?: 0f

            // Glide typing state: created lazily on real movement only, so
            // plain taps pay nothing. Path lives only for this gesture.
            var glideTracker: GlideTracker? = null
            var glideDispatched = false
            var pendingFlick = VerticalSwipeDirection.NONE

            fun dispatchGlideIfActive(): Boolean {
                val tracker = glideTracker ?: return false
                if (!tracker.isGlide || glideDispatched) return false
                glideDispatched = true
                val seq = tracker.sequenceSnapshot()
                tracker.clear()
                curGlideTrail?.invoke(0f, 0f, false)
                curGlideSequence?.invoke(seq)
                return true
            }

            fun commitKeyAt(stableX: Float, stableY: Float) {
                // Rollover early-commit of a gliding finger dispatches the
                // whole crossed sequence, preserving typing order.
                if (dispatchGlideIfActive()) return
                if (touchCalibrator != null && bucket >= 0) {
                    val dxNorm = (stableX - w * 0.5f) / w
                    val dyNorm = (stableY - h * 0.5f) / h
                    // Phase 5 committed-only calibration: stage now, discard on backspace,
                    // learn only after the user confirms text.
                    touchCalibrator.stageTap(profile, fineCell, bucket, dxNorm, dyNorm, isPrivateMode)
                }
                val tapAt = curTapAt
                if (tapAt != null) {
                    tapAt(stableX, stableY, w, h)
                } else {
                    curTap()
                }
            }

            // Phase 5.5 Instant-Precision Commit-on-Down fast path (0ms wait for finger lift!):
            // Active on 41-key INSTANT_PRECISION (or when no long-press/swipe/glide gesture competes).
            // Eliminates the 70-110ms lift wait and completely prevents thumb-roll slip drops!
            val instantCommitOnDown = commitOnDown &&
                curLongPress == null &&
                curSwipeDown == null &&
                curSwipeUp == null &&
                !curGlideEnabled
            if (instantCommitOnDown) {
                if (downMajorPx > maxThumbMajorPx) {
                    return@awaitEachGesture
                }
                curPressed(true)
                curHaptic()
                commitKeyAt(rawX, rawY)
                try {
                    while (true) {
                        val event = awaitPointerEvent(PointerEventPass.Main)
                        val change = event.changes.firstOrNull { it.id == down.id } ?: break
                        if (!change.pressed) break
                    }
                } finally {
                    curPressed(false)
                }
                return@awaitEachGesture
            }

            // Register contact with Multi-Touch Rollover & Palm Rejection controller.
            // If a prior finger is still held on another phonetic key, it is early-committed now!
            if (rolloverController != null) {
                val accepted = rolloverController.onPointerDown(
                    pointerId = pointerId,
                    keyId = keyId,
                    x = rawX,
                    y = rawY,
                    timeMs = downTime,
                    touchMajorPx = downMajorPx,
                    maxMajorPx = maxThumbMajorPx,
                    rolloverEligible = rolloverEligible,
                    onEarlyCommit = { sx, sy -> commitKeyAt(sx, sy) },
                    onReleaseVisual = { curPressed(false) },
                )
                if (!accepted) {
                    return@awaitEachGesture
                }
            } else if (downMajorPx > maxThumbMajorPx) {
                return@awaitEachGesture
            }

            var longPressTriggered = false
            var swipeTriggered = false
            // Immediate ACTION_DOWN feedback — never waits for finger lift or Rust JNI!
            curPressed(true)
            curHaptic()

            // Phase 5.5: Widened lift-off slip margin (65%) so natural thumb roll on narrow
            // 34-38dp 41-key caps never silently swallows valid keystrokes.
            val slipMarginX = w * 0.65f
            val slipTopY = h * 0.65f
            val slipBottomY = when {
                expandDown -> h * 0.70f
                guardDown -> h * 0.22f
                else -> h * 0.65f
            }
            var withinHysteresis = true
            var lastX = rawX
            var lastY = rawY

            try {
                while (true) {
                    val lp = curLongPress
                    val alreadyEarly = rolloverController?.isCommittedEarly(pointerId) == true
                    val event = if (lp != null && !longPressTriggered && !swipeTriggered && !alreadyEarly) {
                        val elapsed = (currentEvent.changes.firstOrNull()?.uptimeMillis ?: downTime) - downTime
                        val remaining = (320L - elapsed).coerceAtLeast(1L)
                        withTimeoutOrNull(remaining) {
                            awaitPointerEvent(PointerEventPass.Main)
                        }
                    } else {
                        awaitPointerEvent(PointerEventPass.Main)
                    }

                    if (event == null) {
                        val moved = hypot((lastX - rawX).toDouble(), (lastY - rawY).toDouble())
                        if (lp != null &&
                            !swipeTriggered &&
                            rolloverController?.isCommittedEarly(pointerId) != true &&
                            GlideGestureArbitrator.shouldFireLongPress(
                                glideActivated = glideTracker?.isGlide == true,
                                movedPx = moved,
                                alreadyFired = longPressTriggered,
                            )
                        ) {
                            longPressTriggered = true
                            rolloverController?.markGestureConsumed(pointerId)
                            curHaptic()
                            lp()
                            break
                        }
                        continue
                    }

                    val change = event.changes.firstOrNull { it.id == down.id } ?: break
                    val curX = change.position.x
                    val curY = change.position.y
                    lastX = curX
                    lastY = curY
                    rolloverController?.onPointerMove(pointerId, curX, curY, change.uptimeMillis)

                    withinHysteresis = curX >= -slipMarginX &&
                        curX <= w + slipMarginX &&
                        curY >= -slipTopY &&
                        curY <= h + slipBottomY

                    // Glide typing: deep neighbour entry (35% of key size)
                    // appends to the in-memory sequence; dispatch happens
                    // on release / rollover early-commit, never mid-glide.
                    if (curGlideEnabled && curGlideSequence != null &&
                        glideRegistry != null && !longPressTriggered &&
                        !swipeTriggered && change.pressed &&
                        rolloverController?.isCommittedEarly(pointerId) != true
                    ) {
                        if (glideTracker == null &&
                            hypot(
                                (curX - rawX).toDouble(),
                                (curY - rawY).toDouble(),
                            ) > 12.0 * densityPx
                        ) {
                            val ownCell = glideRegistry.cell(keyId)
                            if (ownCell != null) {
                                glideTracker = GlideTracker(
                                    cells = glideRegistry.snapshot(),
                                    startKeyId = keyId,
                                    startX = ownCell.left + rawX,
                                    startY = ownCell.top + rawY,
                                )
                            }
                        }
                        val tracker = glideTracker
                        val ownCell = glideRegistry.cell(keyId)
                        if (tracker != null && ownCell != null) {
                            val rootX = ownCell.left + curX
                            val rootY = ownCell.top + curY
                            if (tracker.onMove(rootX, rootY)) {
                                // Glide wins over a pending short flick.
                                pendingFlick = VerticalSwipeDirection.NONE
                                curHaptic()
                            }
                            if (tracker.isGlide) {
                                curGlideTrail?.invoke(rootX, rootY, true)
                            }
                        }
                    }

                    // 41-key vertical swipe English / Digits with dual displacement + velocity gate
                    val swDown = curSwipeDown
                    val swUp = curSwipeUp
                    if ((swDown != null || swUp != null) &&
                        !longPressTriggered &&
                        !swipeTriggered &&
                        rolloverController?.isCommittedEarly(pointerId) != true
                    ) {
                        val dxDp = (curX - rawX) / densityPx
                        val dyDp = (curY - rawY) / densityPx
                        val elapsedMs = (change.uptimeMillis - downTime).coerceAtLeast(1L)
                        val flickDir = SwipeGestureGate.evaluate(dxDp, dyDp, elapsedMs)
                        if (flickDir != VerticalSwipeDirection.NONE &&
                            curGlideEnabled && curGlideSequence != null &&
                            glideTracker?.isGlide != true
                        ) {
                            // Hold the flick pending until release: a deep
                            // neighbour entry turns this into a glide
                            // instead (vertical row-crossing glides must not
                            // be eaten as English/digit flicks).
                            pendingFlick = flickDir
                        } else {
                            when (flickDir) {
                                VerticalSwipeDirection.DOWN -> if (swDown != null) {
                                    swipeTriggered = true
                                    rolloverController?.markGestureConsumed(pointerId)
                                    change.consume()
                                    curHaptic()
                                    swDown()
                                    break
                                }
                                VerticalSwipeDirection.UP -> if (swUp != null) {
                                    swipeTriggered = true
                                    rolloverController?.markGestureConsumed(pointerId)
                                    change.consume()
                                    curHaptic()
                                    swUp()
                                    break
                                }
                                VerticalSwipeDirection.NONE -> Unit
                            }
                        }
                    }

                    if (!change.pressed) {
                        val palmCanceled = palmTouchTracker?.wasCanceledAt(change.uptimeMillis) == true
                        if (!palmCanceled && !longPressTriggered && !swipeTriggered &&
                            rolloverController?.isCommittedEarly(pointerId) != true &&
                            dispatchGlideIfActive()
                        ) {
                            // Glide sequence dispatched in order on release.
                        } else if (!palmCanceled && !longPressTriggered && !swipeTriggered &&
                            rolloverController?.isCommittedEarly(pointerId) != true &&
                            pendingFlick != VerticalSwipeDirection.NONE
                        ) {
                            if (GlideGestureArbitrator.shouldFirePendingFlick(
                                    glideActivated = glideTracker?.isGlide == true,
                                    flickPending = true,
                                    downTimeMs = downTime,
                                    upTimeMs = change.uptimeMillis,
                                )
                            ) {
                                curHaptic()
                                if (pendingFlick == VerticalSwipeDirection.DOWN) {
                                    curSwipeDown?.invoke()
                                } else {
                                    curSwipeUp?.invoke()
                                }
                            }
                            // Expired pending flick: suppress the tap too —
                            // the finger travelled, it was not a tap.
                        } else if (rolloverController != null) {
                            val result = rolloverController.onPointerUp(
                                pointerId = pointerId,
                                cancelledByPalm = palmCanceled,
                                withinHysteresis = withinHysteresis,
                            )
                            if (result.resolution == PointerResolution.COMMIT_NOW &&
                                !longPressTriggered &&
                                !swipeTriggered
                            ) {
                                commitKeyAt(result.stableX, result.stableY)
                            }
                        } else if (!longPressTriggered && !swipeTriggered && !palmCanceled && withinHysteresis) {
                            commitKeyAt(rawX, rawY)
                        }
                        break
                    }
                }
            } finally {
                glideTracker?.clear()
                glideTracker = null
                curGlideTrail?.invoke(0f, 0f, false)
                rolloverController?.onPointerCancel(pointerId)
                curPressed(false)
            }
        }
    }
}

/**
 * English QWERTY panel (same height as the zhuyin grid, so switching never
 * resizes the keyboard). Plain letter commit, no prediction; shift toggles
 * uppercase, double-tap shift for caps lock.
 */
@Composable
private fun EnglishKeyboardGrid(
    modifier: Modifier,
    insetFraction: Float,
    englishNumberRowEnabled: Boolean = true,
    doubleSpacePeriodEnabled: Boolean = true,
    smartInputPanel: SafeInputConnection.SmartInputPanel = SafeInputConnection.SmartInputPanel.ZHUYIN,
    enterActionLabel: String = "↵",
    triggerHaptic: () -> Unit,
    onSymbol: (String) -> Unit,
    onDoubleSpacePeriod: () -> Unit = {},
    onBackspace: () -> Unit,
    onBackspaceSwipeClear: () -> Unit,
    onEnter: () -> Unit,
    onSwitchToZhuyin: () -> Unit,
    onSwitchToNumber: () -> Unit,
) {
    val palette = LocalKeyboardPalette.current
    var shiftState by remember { mutableIntStateOf(0) } // 0 off, 1 one-shot, 2 caps lock
    var lastShiftTapMs by remember { mutableStateOf(0L) }
    var lastSpaceTapMs by remember { mutableStateOf(0L) }
    var lastTypedWordChar by remember { mutableStateOf(false) }
    val digitsRow = remember { listOf("1", "2", "3", "4", "5", "6", "7", "8", "9", "0") }
    val rows = remember { listOf("qwertyuiop", "asdfghjkl", "zxcvbnm") }
    val gap = 4.dp

    fun letterKey(ch: Char): String =
        if (shiftState > 0) ch.uppercaseChar().toString() else ch.toString()

    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(4.dp)) {
        if (englishNumberRowEnabled) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(0.78f),
                horizontalArrangement = Arrangement.spacedBy(gap),
            ) {
                digitsRow.forEach { d ->
                    ActionKeyCap(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxHeight(),
                        label = d,
                        fontSizeSp = 14.5f,
                        backgroundColor = palette.keyActionSurface,
                        textColor = palette.textPrimary,
                        insetFraction = insetFraction,
                        onTouchDownHaptic = triggerHaptic,
                        onTap = {
                            lastTypedWordChar = true
                            lastSpaceTapMs = 0L
                            onSymbol(d)
                        },
                    )
                }
            }
        }
        rows.forEachIndexed { rowIdx, letters ->
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
                horizontalArrangement = Arrangement.spacedBy(gap),
            ) {
                if (rowIdx == 2) {
                    ActionKeyCap(
                        modifier = Modifier
                            .weight(1.5f)
                            .fillMaxHeight(),
                        label = if (shiftState == 2) "⇪" else "⇧",
                        fontSizeSp = 17f,
                        backgroundColor = if (shiftState > 0) palette.keyPrimaryAccent else palette.keyActionSurface,
                        textColor = if (shiftState > 0) palette.keyPrimaryOnAccent else palette.textPrimary,
                        insetFraction = insetFraction,
                        onTouchDownHaptic = triggerHaptic,
                        onTap = {
                            val now = System.currentTimeMillis()
                            shiftState = when {
                                shiftState == 2 -> 0
                                now - lastShiftTapMs < 350L -> 2
                                shiftState == 1 -> 0
                                else -> 1
                            }
                            lastShiftTapMs = now
                        },
                    )
                }
                if (rowIdx == 1) Spacer(modifier = Modifier.weight(0.5f))
                letters.forEachIndexed { colIdx, ch ->
                    val longPressDigit = if (rowIdx == 0 && colIdx < digitsRow.size) digitsRow[colIdx] else null
                    ActionKeyCap(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxHeight(),
                        label = letterKey(ch),
                        fontSizeSp = 17f,
                        backgroundColor = palette.keySurface,
                        textColor = palette.textPrimary,
                        insetFraction = insetFraction,
                        onTouchDownHaptic = triggerHaptic,
                        onTap = {
                            lastTypedWordChar = true
                            lastSpaceTapMs = 0L
                            onSymbol(letterKey(ch))
                            if (shiftState == 1) shiftState = 0
                        },
                        onLongPress = longPressDigit?.let { digit ->
                            {
                                triggerHaptic()
                                lastTypedWordChar = true
                                lastSpaceTapMs = 0L
                                onSymbol(digit)
                            }
                        },
                    )
                }
                if (rowIdx == 1) Spacer(modifier = Modifier.weight(0.5f))
                if (rowIdx == 2) {
                    BackspaceActionKeyCap(
                        modifier = Modifier
                            .weight(1.5f)
                            .fillMaxHeight(),
                        insetFraction = insetFraction,
                        disabled = false,
                        onTouchDownHaptic = triggerHaptic,
                        onTap = {
                            lastSpaceTapMs = 0L
                            onBackspace()
                        },
                        onSwipeLeft = {
                            lastSpaceTapMs = 0L
                            onBackspaceSwipeClear()
                        },
                    )
                }
            }
        }
        val leftPunct = when (smartInputPanel) {
            SafeInputConnection.SmartInputPanel.ENGLISH_EMAIL -> "@"
            SafeInputConnection.SmartInputPanel.ENGLISH_URI -> "/"
            else -> ","
        }
        val rightPunct = when (smartInputPanel) {
            SafeInputConnection.SmartInputPanel.ENGLISH_EMAIL,
            SafeInputConnection.SmartInputPanel.ENGLISH_URI,
            -> ".com"
            else -> "."
        }
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f),
            horizontalArrangement = Arrangement.spacedBy(gap),
        ) {
            ActionKeyCap(
                modifier = Modifier
                    .weight(1.5f)
                    .fillMaxHeight(),
                label = "注音",
                fontSizeSp = 14f,
                backgroundColor = palette.keyActionSurface,
                textColor = palette.keyPrimaryAccent,
                insetFraction = insetFraction,
                onTouchDownHaptic = triggerHaptic,
                onTap = onSwitchToZhuyin,
            )
            ActionKeyCap(
                modifier = Modifier
                    .weight(1.15f)
                    .fillMaxHeight(),
                label = "123",
                fontSizeSp = 13.5f,
                backgroundColor = palette.keyActionSurface,
                textColor = palette.textPrimary,
                insetFraction = insetFraction,
                onTouchDownHaptic = triggerHaptic,
                onTap = onSwitchToNumber,
            )
            ActionKeyCap(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight(),
                label = leftPunct,
                fontSizeSp = 16.5f,
                backgroundColor = palette.keySurface,
                textColor = palette.textPrimary,
                insetFraction = insetFraction,
                onTouchDownHaptic = triggerHaptic,
                onTap = {
                    lastTypedWordChar = false
                    lastSpaceTapMs = 0L
                    onSymbol(leftPunct)
                },
            )
            SpaceCursorKeyCap(
                modifier = Modifier
                    .weight(3.6f)
                    .fillMaxHeight(),
                label = "space",
                insetFraction = insetFraction,
                allowCursorDrag = false,
                onTouchDownHaptic = triggerHaptic,
                onCursorDragStateChange = {},
                onCursorMove = {},
                onTap = {
                    val now = System.currentTimeMillis()
                    if (doubleSpacePeriodEnabled &&
                        lastTypedWordChar &&
                        lastSpaceTapMs > 0L &&
                        now - lastSpaceTapMs <= 420L
                    ) {
                        lastSpaceTapMs = 0L
                        lastTypedWordChar = false
                        onDoubleSpacePeriod()
                    } else {
                        lastSpaceTapMs = if (lastTypedWordChar) now else 0L
                        onSymbol(" ")
                    }
                },
            )
            ActionKeyCap(
                modifier = Modifier
                    .weight(if (rightPunct.length > 1) 1.35f else 1f)
                    .fillMaxHeight(),
                label = rightPunct,
                fontSizeSp = if (rightPunct.length > 1) 13f else 17f,
                backgroundColor = palette.keySurface,
                textColor = palette.textPrimary,
                insetFraction = insetFraction,
                onTouchDownHaptic = triggerHaptic,
                onTap = {
                    lastTypedWordChar = false
                    lastSpaceTapMs = 0L
                    onSymbol(rightPunct)
                },
            )
            ActionKeyCap(
                modifier = Modifier
                    .weight(1.55f)
                    .fillMaxHeight(),
                label = enterActionLabel,
                fontSizeSp = when {
                    enterActionLabel.length >= 3 -> 12.5f
                    enterActionLabel.length == 2 -> 14f
                    else -> 18f
                },
                backgroundColor = palette.keyPrimaryAccent,
                textColor = palette.keyPrimaryOnAccent,
                insetFraction = insetFraction,
                onTouchDownHaptic = triggerHaptic,
                onTap = {
                    lastSpaceTapMs = 0L
                    lastTypedWordChar = false
                    onEnter()
                },
            )
        }
    }
}

private val EMOJI_LIST = listOf(
    "😀", "😂", "🤣", "😊", "😍", "😘", "😎", "🤔", "😴", "😭",
    "😡", "🥺", "😱", "🤯", "🥳", "😇", "🙏", "👍", "👎", "👏",
    "💪", "🔥", "❤️", "💔", "✨", "🎉", "🎂", "🌸", "🍈", "🍉",
    "☀️", "🌧️", "⭐", "🌙", "💰", "🧧", "🚗", "🏠", "📱", "💻",
    "✅", "❌", "⚠️", "❓", "❗", "💯", "🆗", "🙂", "😅", "🤝",
)

/**
 * Emoji & Taiwan Kaomoji panel (Phase 4): Recent MRU + Emoji + Kaomoji tabs,
 * same grid height as zhuyin (zero resize jump). Pure Unicode text commit.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun EmojiPadGrid(
    modifier: Modifier,
    insetFraction: Float,
    recentEmojis: List<String> = emptyList(),
    triggerHaptic: () -> Unit,
    onSymbol: (String) -> Unit,
    onBackspace: () -> Unit,
    onSwitchToZhuyin: () -> Unit,
) {
    val palette = LocalKeyboardPalette.current
    // 0 = 最近, 1 = 表情, 2 = 顏文字 (default to 表情 if recent is empty)
    var activeTab by remember { mutableIntStateOf(if (recentEmojis.isNotEmpty()) 0 else 1) }

    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            listOf(0 to "最近", 1 to "表情", 2 to "顏文字").forEach { (id, title) ->
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(8.dp))
                        .background(
                            if (activeTab == id) palette.keyPrimaryAccent else palette.keyActionSurface
                        )
                        .clickable {
                            triggerHaptic()
                            activeTab = id
                        }
                        .padding(horizontal = 12.dp, vertical = 5.dp),
                ) {
                    Text(
                        text = title,
                        color = if (activeTab == id) palette.keyPrimaryOnAccent else palette.textPrimary,
                        fontSize = 12.5.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                    )
                }
            }
        }

        val itemsToShow = when (activeTab) {
            0 -> recentEmojis
            2 -> RecentEmojiStore.TAIWAN_KAOMOJI
            else -> EMOJI_LIST
        }

        if (activeTab == 0 && itemsToShow.isEmpty()) {
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = "尚無最近使用的表情或顏文字",
                    color = palette.textSecondary,
                    fontSize = 13.sp,
                )
            }
        } else {
            FlowRow(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(5.dp),
                verticalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                itemsToShow.forEach { sym ->
                    val isKaomoji = sym.length > 3 || sym.any { it.code in 0x21..0x7E }
                    Box(
                        modifier = Modifier
                            .then(
                                if (isKaomoji) {
                                    Modifier.height(40.dp)
                                } else {
                                    Modifier.width(50.dp).height(44.dp)
                                }
                            )
                            .clip(RoundedCornerShape(10.dp))
                            .background(palette.keySurface)
                            .clickable {
                                triggerHaptic()
                                onSymbol(sym)
                            }
                            .padding(horizontal = if (isKaomoji) 10.dp else 0.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = sym,
                            color = palette.textPrimary,
                            fontSize = if (isKaomoji) 14.sp else 23.sp,
                            maxLines = 1,
                        )
                    }
                }
            }
        }

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(44.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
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
                onTouchDownHaptic = triggerHaptic,
                onTap = onSwitchToZhuyin,
            )
            ActionKeyCap(
                modifier = Modifier
                    .weight(2f)
                    .fillMaxHeight(),
                label = "空白",
                fontSizeSp = 15f,
                backgroundColor = palette.keyActionSurface,
                textColor = palette.textPrimary,
                insetFraction = insetFraction,
                onTouchDownHaptic = triggerHaptic,
                onTap = { onSymbol(" ") },
            )
            BackspaceActionKeyCap(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight(),
                insetFraction = insetFraction,
                disabled = false,
                onTouchDownHaptic = triggerHaptic,
                onTap = onBackspace,
                onSwipeLeft = onBackspace,
            )
        }
    }
}

/**
 * Clipboard + input-history panel.
 * - Clipboard tab reads the system clipboard only while this panel is open
 *   (IME is foreground then); tap to paste, button to clear the clipboard.
 * - History tab shows the transparent on-device input history (newest first);
 *   tap to paste again, 複製 to copy, 清除全部 wipes it. Private fields are
 *   never recorded, and the panel says so instead of showing history there.
 */
@Composable
private fun ClipboardHistoryPanel(
    modifier: Modifier,
    isPrivateMode: Boolean,
    historyEnabled: Boolean,
    clipboardTextProvider: () -> String?,
    historyProvider: () -> List<String>,
    triggerHaptic: () -> Unit,
    onPasteText: (String) -> Unit,
    onCopyToClipboard: (String) -> Unit,
    onClearClipboard: () -> Unit,
    onClearHistory: () -> Unit,
    onClose: () -> Unit,
) {
    val palette = LocalKeyboardPalette.current
    var tab by remember { mutableIntStateOf(0) } // 0 clipboard, 1 history
    var refreshTick by remember { mutableIntStateOf(0) }
    val clipboardText = remember(refreshTick, tab) {
        if (tab == 0) clipboardTextProvider() else null
    }
    val history = remember(refreshTick, tab) {
        if (tab == 1) historyProvider() else emptyList()
    }

    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            listOf(0 to "剪貼簿", 1 to "輸入歷史").forEach { (id, label) ->
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(8.dp))
                        .background(if (tab == id) palette.keyPrimaryAccent else palette.keyActionSurface)
                        .clickable {
                            triggerHaptic()
                            tab = id
                            refreshTick++
                        }
                        .padding(horizontal = 14.dp, vertical = 7.dp),
                ) {
                    Text(
                        text = label,
                        color = if (tab == id) palette.keyPrimaryOnAccent else palette.textPrimary,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                    )
                }
            }
            Spacer(modifier = Modifier.weight(1f))
            Text(
                text = "重新整理",
                color = palette.textSecondary,
                fontSize = 12.sp,
                modifier = Modifier
                    .clickable {
                        triggerHaptic()
                        refreshTick++
                    }
                    .padding(horizontal = 6.dp, vertical = 4.dp),
            )
            Text(
                text = "關閉",
                color = palette.textSecondary,
                fontSize = 12.sp,
                modifier = Modifier
                    .clickable(onClick = onClose)
                    .padding(horizontal = 6.dp, vertical = 4.dp),
            )
        }

        if (tab == 0) {
            if (clipboardText.isNullOrEmpty()) {
                Text(
                    text = "剪貼簿目前是空的。在其他 App 複製文字後，回來這裡就能貼上。",
                    color = palette.textSecondary,
                    fontSize = 13.sp,
                    modifier = Modifier.padding(top = 10.dp),
                )
            } else {
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    HistoryRow(
                        text = clipboardText,
                        actionLabel = "貼上",
                        triggerHaptic = triggerHaptic,
                        onTap = { onPasteText(clipboardText) },
                        onAction = { onPasteText(clipboardText) },
                    )
                }
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    PanelActionButton("清除剪貼簿") {
                        triggerHaptic()
                        onClearClipboard()
                        refreshTick++
                    }
                }
            }
        } else {
            when {
                isPrivateMode -> Text(
                    text = "目前是密碼／無痕欄位，不紀錄也不顯示輸入歷史。",
                    color = palette.textSecondary,
                    fontSize = 13.sp,
                    modifier = Modifier.padding(top = 10.dp),
                )
                !historyEnabled -> Text(
                    text = "輸入歷史已在設定關閉。開啟後會紀錄最近 100 段上字內容，只存在本機、可隨時清除。",
                    color = palette.textSecondary,
                    fontSize = 13.sp,
                    modifier = Modifier.padding(top = 10.dp),
                )
                history.isEmpty() -> Text(
                    text = "還沒有紀錄。打字上字後會出現在這裡（最近 100 段，只存本機）。",
                    color = palette.textSecondary,
                    fontSize = 13.sp,
                    modifier = Modifier.padding(top = 10.dp),
                )
                else -> {
                    LazyColumn(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        itemsIndexed(history, key = { idx, text -> "${idx}_$text" }) { _, text ->
                            HistoryRow(
                                text = text,
                                actionLabel = "複製",
                                triggerHaptic = triggerHaptic,
                                onTap = { onPasteText(text) },
                                onAction = {
                                    onCopyToClipboard(text)
                                    refreshTick++
                                },
                            )
                        }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        PanelActionButton("清除全部歷史") {
                            triggerHaptic()
                            onClearHistory()
                            refreshTick++
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun PanelActionButton(label: String, onClick: () -> Unit) {
    val palette = LocalKeyboardPalette.current
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(8.dp))
            .background(palette.keyActionSurface)
            .clickable(onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 8.dp),
    ) {
        Text(text = label, color = palette.textPrimary, fontSize = 13.sp, maxLines = 1)
    }
}

@Composable
private fun HistoryRow(
    text: String,
    actionLabel: String,
    triggerHaptic: () -> Unit,
    onTap: () -> Unit,
    onAction: () -> Unit,
) {
    val palette = LocalKeyboardPalette.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .background(palette.keySurface)
            .clickable {
                triggerHaptic()
                onTap()
            }
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = text,
            color = palette.textPrimary,
            fontSize = 15.sp,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        Text(
            text = actionLabel,
            color = palette.keyPrimaryAccent,
            fontSize = 13.sp,
            fontWeight = FontWeight.SemiBold,
            modifier = Modifier
                .clickable {
                    triggerHaptic()
                    onAction()
                }
                .padding(horizontal = 8.dp, vertical = 4.dp),
        )
    }
}

/**
 * Phase 4: Precision text-editing pad (Gboard / Sogou style) with 4-way cursor arrows,
 * selection toggle, line start/end, Select All, Copy, Cut, Paste, and Backspace.
 * Uses the exact same height as the Zhuyin grid so toggling never jumps.
 */
@Composable
private fun TextEditPadGrid(
    modifier: Modifier,
    insetFraction: Float,
    triggerHaptic: () -> Unit,
    onEditAction: (SafeInputConnection.TextEditAction, Boolean) -> Unit,
    onBackspace: () -> Unit,
    onClose: () -> Unit,
) {
    val palette = LocalKeyboardPalette.current
    var selecting by remember { mutableStateOf(false) }
    val gap = 6.dp

    Row(
        modifier = modifier,
        horizontalArrangement = Arrangement.spacedBy(gap),
    ) {
        // Left D-Pad (3x3 directional + selection toggle + line start/end)
        Column(
            modifier = Modifier
                .weight(2.2f)
                .fillMaxHeight(),
            verticalArrangement = Arrangement.spacedBy(gap),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth().weight(1f),
                horizontalArrangement = Arrangement.spacedBy(gap),
            ) {
                ActionKeyCap(
                    modifier = Modifier.weight(1f).fillMaxHeight(),
                    label = "行首",
                    fontSizeSp = 13.5f,
                    backgroundColor = palette.keyActionSurface,
                    textColor = palette.textPrimary,
                    insetFraction = insetFraction,
                    onTouchDownHaptic = triggerHaptic,
                    onTap = { onEditAction(SafeInputConnection.TextEditAction.LINE_START, selecting) },
                )
                ActionKeyCap(
                    modifier = Modifier.weight(1f).fillMaxHeight(),
                    label = "▲",
                    fontSizeSp = 18f,
                    backgroundColor = palette.keySurface,
                    textColor = palette.textPrimary,
                    insetFraction = insetFraction,
                    onTouchDownHaptic = triggerHaptic,
                    onTap = { onEditAction(SafeInputConnection.TextEditAction.UP, selecting) },
                )
                ActionKeyCap(
                    modifier = Modifier.weight(1f).fillMaxHeight(),
                    label = "行尾",
                    fontSizeSp = 13.5f,
                    backgroundColor = palette.keyActionSurface,
                    textColor = palette.textPrimary,
                    insetFraction = insetFraction,
                    onTouchDownHaptic = triggerHaptic,
                    onTap = { onEditAction(SafeInputConnection.TextEditAction.LINE_END, selecting) },
                )
            }
            Row(
                modifier = Modifier.fillMaxWidth().weight(1f),
                horizontalArrangement = Arrangement.spacedBy(gap),
            ) {
                ActionKeyCap(
                    modifier = Modifier.weight(1f).fillMaxHeight(),
                    label = "◀",
                    fontSizeSp = 18f,
                    backgroundColor = palette.keySurface,
                    textColor = palette.textPrimary,
                    insetFraction = insetFraction,
                    onTouchDownHaptic = triggerHaptic,
                    onTap = { onEditAction(SafeInputConnection.TextEditAction.LEFT, selecting) },
                )
                ActionKeyCap(
                    modifier = Modifier.weight(1f).fillMaxHeight(),
                    label = if (selecting) "選取中" else "選取",
                    fontSizeSp = 13.5f,
                    backgroundColor = if (selecting) palette.keyPrimaryAccent else palette.keyActionSurface,
                    textColor = if (selecting) palette.keyPrimaryOnAccent else palette.textPrimary,
                    insetFraction = insetFraction,
                    onTouchDownHaptic = triggerHaptic,
                    onTap = { selecting = !selecting },
                )
                ActionKeyCap(
                    modifier = Modifier.weight(1f).fillMaxHeight(),
                    label = "▶",
                    fontSizeSp = 18f,
                    backgroundColor = palette.keySurface,
                    textColor = palette.textPrimary,
                    insetFraction = insetFraction,
                    onTouchDownHaptic = triggerHaptic,
                    onTap = { onEditAction(SafeInputConnection.TextEditAction.RIGHT, selecting) },
                )
            }
            Row(
                modifier = Modifier.fillMaxWidth().weight(1f),
                horizontalArrangement = Arrangement.spacedBy(gap),
            ) {
                ActionKeyCap(
                    modifier = Modifier.weight(1f).fillMaxHeight(),
                    label = "注音",
                    fontSizeSp = 14f,
                    backgroundColor = palette.keyActionSurface,
                    textColor = palette.keyPrimaryAccent,
                    insetFraction = insetFraction,
                    onTouchDownHaptic = triggerHaptic,
                    onTap = onClose,
                )
                ActionKeyCap(
                    modifier = Modifier.weight(1f).fillMaxHeight(),
                    label = "▼",
                    fontSizeSp = 18f,
                    backgroundColor = palette.keySurface,
                    textColor = palette.textPrimary,
                    insetFraction = insetFraction,
                    onTouchDownHaptic = triggerHaptic,
                    onTap = { onEditAction(SafeInputConnection.TextEditAction.DOWN, selecting) },
                )
                BackspaceActionKeyCap(
                    modifier = Modifier.weight(1f).fillMaxHeight(),
                    insetFraction = insetFraction,
                    disabled = false,
                    onTouchDownHaptic = triggerHaptic,
                    onTap = onBackspace,
                    onSwipeLeft = onBackspace,
                )
            }
        }
        // Right utility column: Select All, Copy, Cut, Paste
        Column(
            modifier = Modifier
                .weight(1.0f)
                .fillMaxHeight(),
            verticalArrangement = Arrangement.spacedBy(gap),
        ) {
            ActionKeyCap(
                modifier = Modifier.fillMaxWidth().weight(1f),
                label = "全選",
                fontSizeSp = 14f,
                backgroundColor = palette.keyActionSurface,
                textColor = palette.textPrimary,
                insetFraction = insetFraction,
                onTouchDownHaptic = triggerHaptic,
                onTap = { onEditAction(SafeInputConnection.TextEditAction.SELECT_ALL, false) },
            )
            ActionKeyCap(
                modifier = Modifier.fillMaxWidth().weight(1f),
                label = "複製",
                fontSizeSp = 14f,
                backgroundColor = palette.keyActionSurface,
                textColor = palette.textPrimary,
                insetFraction = insetFraction,
                onTouchDownHaptic = triggerHaptic,
                onTap = { onEditAction(SafeInputConnection.TextEditAction.COPY, false) },
            )
            ActionKeyCap(
                modifier = Modifier.fillMaxWidth().weight(1f),
                label = "剪下",
                fontSizeSp = 14f,
                backgroundColor = palette.keyActionSurface,
                textColor = palette.textPrimary,
                insetFraction = insetFraction,
                onTouchDownHaptic = triggerHaptic,
                onTap = { onEditAction(SafeInputConnection.TextEditAction.CUT, false) },
            )
            ActionKeyCap(
                modifier = Modifier.fillMaxWidth().weight(1f),
                label = "貼上",
                fontSizeSp = 14f,
                backgroundColor = palette.keyPrimaryAccent,
                textColor = palette.keyPrimaryOnAccent,
                insetFraction = insetFraction,
                onTouchDownHaptic = triggerHaptic,
                onTap = { onEditAction(SafeInputConnection.TextEditAction.PASTE, false) },
            )
        }
    }
}

/**
 * Phase 4: One-handed mode side gutter with big thumb-friendly Flip Left/Right (`⇄`) and
 * Expand Full Width (`⤢`) controls.
 */
@Composable
private fun OneHandedSideGutter(
    modifier: Modifier,
    isLeftAligned: Boolean,
    triggerHaptic: () -> Unit,
    onFlipSide: () -> Unit,
    onExpandFull: () -> Unit,
) {
    val palette = LocalKeyboardPalette.current
    Column(
        modifier = modifier.padding(horizontal = 4.dp, vertical = 16.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(16.dp, Alignment.CenterVertically),
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(48.dp)
                .clip(RoundedCornerShape(12.dp))
                .background(palette.keyActionSurface)
                .clickable {
                    triggerHaptic()
                    onFlipSide()
                },
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = if (isLeftAligned) "▶" else "◀",
                color = palette.textPrimary,
                fontSize = 18.sp,
                fontWeight = FontWeight.SemiBold,
            )
        }
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(48.dp)
                .clip(RoundedCornerShape(12.dp))
                .background(palette.keyActionSurface)
                .clickable {
                    triggerHaptic()
                    onExpandFull()
                },
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = "⤢",
                color = palette.keyPrimaryAccent,
                fontSize = 20.sp,
                fontWeight = FontWeight.Bold,
            )
        }
    }
}
