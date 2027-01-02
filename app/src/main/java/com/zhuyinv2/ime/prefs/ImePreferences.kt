package com.zhuyinv2.ime.prefs

import android.content.Context
import android.content.SharedPreferences
import androidx.compose.runtime.Immutable
import com.zhuyinv2.ime.bridge.KeyboardLayout
import com.zhuyinv2.ime.bridge.LatencyRecorder
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

enum class ThemeMode(val id: Int, val label: String) {
    SYSTEM(0, "跟隨系統"),
    LIGHT(1, "淺色"),
    DARK_AMOLED(2, "深色 AMOLED");

    companion object {
        fun fromId(id: Int): ThemeMode = entries.firstOrNull { it.id == id } ?: SYSTEM
    }
}

enum class KeyboardHeightPreset(val id: Int, val label: String, val gridHeightDp: Int) {
    COMPACT(0, "精巧", 240),
    STANDARD(1, "標準", 282),
    TALL(2, "加高", 310);

    companion object {
        /** Custom slider range (user request 2027-01-01: not only 3 presets). */
        const val MIN_CUSTOM_DP = 200
        const val MAX_CUSTOM_DP = 340
        fun fromId(id: Int): KeyboardHeightPreset =
            entries.firstOrNull { it.id == id } ?: STANDARD
    }
}

enum class OneHandedMode(val id: Int, val label: String) {
    OFF(0, "全寬"),
    LEFT(1, "左手"),
    RIGHT(2, "右手");

    fun flipped(): OneHandedMode = when (this) {
        LEFT -> RIGHT
        RIGHT -> LEFT
        OFF -> RIGHT
    }

    companion object {
        fun fromId(id: Int): OneHandedMode = entries.firstOrNull { it.id == id } ?: OFF
    }
}

enum class HapticStrength(
    val id: Int,
    val label: String,
    val keyMs: Long,
    val actionMs: Long,
) {
    LIGHT(0, "輕巧", 8L, 14L),
    STANDARD(1, "標準", 14L, 22L),
    STRONG(2, "紮實", 22L, 32L);

    companion object {
        fun fromId(id: Int): HapticStrength = entries.firstOrNull { it.id == id } ?: STANDARD
    }
}

/**
 * Phase 5.5 41-key touch response profile:
 * - [INSTANT_PRECISION] (default): 0ms Commit-on-Down on phonetic & tone keys, disables narrow-key
 *   glide/flick mis-triggers, eliminates finger-lift wait and slip drops.
 * - [GESTURE_FULL]: keeps 41-key vertical swipe English/digits & optional glide typing (commit on lift).
 */
enum class Daqian41TouchMode(val id: Int, val label: String) {
    INSTANT_PRECISION(0, "極速精準"),
    GESTURE_FULL(1, "手勢全開");

    companion object {
        fun fromId(id: Int): Daqian41TouchMode =
            entries.firstOrNull { it.id == id } ?: INSTANT_PRECISION
    }
}

@Immutable
data class ImeSettings(
    val layout: KeyboardLayout = KeyboardLayout.DAQIAN_11,
    /** Remembers user's preferred nine-grid layout so 九宮格 ⇄ 41 鍵 toggle returns to it. */
    val lastNineGridLayout: KeyboardLayout = KeyboardLayout.DAQIAN_11,
    /** Invisible hitbox inset percentage on each edge (0..20, default 5). */
    val hitboxInsetPercent: Int = 5,
    val themeMode: ThemeMode = ThemeMode.SYSTEM,
    val keyboardHeight: KeyboardHeightPreset = KeyboardHeightPreset.STANDARD,
    /** Custom grid height in dp (200..340); null = use preset. Old prefs have no key -> preset. */
    val customKeyboardHeightDp: Int? = null,
    /** Extra full-screen bottom margin micro-adjust in dp (0..24, default 0). */
    val extraBottomMarginDp: Int = 0,
    /** Native linear motor haptic feedback on key tap. */
    val hapticEnabled: Boolean = true,
    /** Phase 4: Differentiated haptic strength preset (Light / Standard / Strong). */
    val hapticStrength: HapticStrength = HapticStrength.STANDARD,
    /** Phase 4: System native key click sound (follows device silent/vibrate mode, zero audio assets). */
    val keySoundEnabled: Boolean = false,
    /** Phase 4: One-handed mode (Off / Left / Right 82% width). */
    val oneHandedMode: OneHandedMode = OneHandedMode.OFF,
    /** Phase 4: Draw-phase key preview popup bubble on 41-key taps. */
    val keyPreviewEnabled: Boolean = true,
    /** Gboard-style composing guess in editor (41-key only; nine-grid keeps raw reading). */
    val gboardComposingPreviewEnabled: Boolean = true,
    /** Phonetic legality dimming on keycaps (41-key dimming is lighter; off = Gboard-like no dim). */
    val keyDimmingEnabled: Boolean = true,
    /** Phase 4: Next-word prediction chips in top bar after word commit. */
    val nextWordPredictionEnabled: Boolean = true,
    /** Phase 4: Auto-switch to Number / English panel based on field InputType. */
    val smartInputTypeSwitchEnabled: Boolean = true,
    /** Phase 4: Dedicated top 1–0 number row on English QWERTY panel. */
    val englishNumberRowEnabled: Boolean = true,
    /** Phase 4: Double-tap Space in English panel inserts `". "`. */
    val doubleSpacePeriodEnabled: Boolean = true,
    /** Phase 4: Convert committed Chinese output from Traditional to Simplified (繁 ⇄ 簡). */
    val simplifiedOutputEnabled: Boolean = false,
    /** In-memory latency diagnostics (durations only, never input content). Default on. */
    val latencyDiagnosticsEnabled: Boolean = true,
    /** Input history recording (user-requested). Default on; private fields never recorded. */
    val inputHistoryEnabled: Boolean = true,
    /** Phase 5.5: 41-key touch response mode (default INSTANT_PRECISION = 0ms Commit-on-Down). */
    val daqian41TouchMode: Daqian41TouchMode = Daqian41TouchMode.INSTANT_PRECISION,
    /** Phase 3A: 41-key vertical swipe down/up for direct digits & English letters (active in GESTURE_FULL). */
    val swipeEnglishDigitsEnabled: Boolean = true,
    /** Glide (swipe) typing across nine-grid / 41-key keys (in 41-key active in GESTURE_FULL). */
    val swipeTypingEnabled: Boolean = true,
    /** Optional finger trail line while glide-typing on the 41-key layout (default on). */
    val glideTrailEnabled: Boolean = true,
    /** Monotonic revision bumped whenever touch calibration, shortcuts, or personal lexicon is updated. */
    val maintenanceRevision: Long = 0L,
) {
    /** Effective grid height: custom slider value wins over preset. */
    val keyboardHeightDp: Int
        get() = (customKeyboardHeightDp ?: keyboardHeight.gridHeightDp)
            .coerceIn(KeyboardHeightPreset.MIN_CUSTOM_DP, KeyboardHeightPreset.MAX_CUSTOM_DP)
}

class ImePreferences(context: Context) {
    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private val _settings = MutableStateFlow(readSettings())
    val settings: StateFlow<ImeSettings> = _settings.asStateFlow()

    private val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ ->
        _settings.value = readSettings()
    }

    init {
        LatencyRecorder.enabled = _settings.value.latencyDiagnosticsEnabled
        prefs.registerOnSharedPreferenceChangeListener(listener)
    }

    private fun readSettings(): ImeSettings {
        val current = KeyboardLayout.fromId(prefs.getInt(KEY_LAYOUT, KeyboardLayout.DAQIAN_11.id))
        val storedNineGrid = KeyboardLayout.fromId(
            prefs.getInt(KEY_LAST_NINE_GRID_LAYOUT, KeyboardLayout.DAQIAN_11.id)
        )
        val safeNineGrid = if (storedNineGrid.isNineGrid) storedNineGrid else KeyboardLayout.DAQIAN_11
        return ImeSettings(
            layout = current,
            lastNineGridLayout = if (current.isNineGrid) current else safeNineGrid,
            hitboxInsetPercent = prefs.getInt(KEY_HITBOX_INSET, 5).coerceIn(0, 20),
            themeMode = ThemeMode.fromId(prefs.getInt(KEY_THEME, ThemeMode.SYSTEM.id)),
            keyboardHeight = KeyboardHeightPreset.fromId(
                prefs.getInt(KEY_HEIGHT_PRESET, KeyboardHeightPreset.STANDARD.id)
            ),
            customKeyboardHeightDp = prefs.getInt(KEY_CUSTOM_HEIGHT_DP, -1)
                .takeIf { it in KeyboardHeightPreset.MIN_CUSTOM_DP..KeyboardHeightPreset.MAX_CUSTOM_DP },
            extraBottomMarginDp = prefs.getInt(KEY_EXTRA_BOTTOM_DP, 0).coerceIn(0, 24),
            hapticEnabled = prefs.getBoolean(KEY_HAPTIC_ENABLED, true),
            hapticStrength = HapticStrength.fromId(
                prefs.getInt(KEY_HAPTIC_STRENGTH, HapticStrength.STANDARD.id)
            ),
            keySoundEnabled = prefs.getBoolean(KEY_KEY_SOUND, false),
            oneHandedMode = OneHandedMode.fromId(
                prefs.getInt(KEY_ONE_HANDED_MODE, OneHandedMode.OFF.id)
            ),
            keyPreviewEnabled = prefs.getBoolean(KEY_PREVIEW_ENABLED, true),
            gboardComposingPreviewEnabled = prefs.getBoolean(KEY_GBOARD_PREVIEW, true),
            keyDimmingEnabled = prefs.getBoolean(KEY_KEY_DIMMING, true),
            nextWordPredictionEnabled = prefs.getBoolean(KEY_NEXT_WORD, true),
            smartInputTypeSwitchEnabled = prefs.getBoolean(KEY_SMART_INPUT_TYPE, true),
            englishNumberRowEnabled = prefs.getBoolean(KEY_ENG_NUMBER_ROW, true),
            doubleSpacePeriodEnabled = prefs.getBoolean(KEY_DOUBLE_SPACE_PERIOD, true),
            simplifiedOutputEnabled = prefs.getBoolean(KEY_SIMPLIFIED_OUTPUT, false),
            latencyDiagnosticsEnabled = prefs.getBoolean(KEY_LATENCY_DIAGNOSTICS, true),
            inputHistoryEnabled = prefs.getBoolean(KEY_INPUT_HISTORY, true),
            daqian41TouchMode = Daqian41TouchMode.fromId(
                prefs.getInt(KEY_DAQIAN41_TOUCH_MODE, Daqian41TouchMode.INSTANT_PRECISION.id)
            ),
            swipeEnglishDigitsEnabled = prefs.getBoolean(KEY_SWIPE_ENG_DIGITS, true),
            swipeTypingEnabled = prefs.getBoolean(KEY_SWIPE_TYPING, true),
            glideTrailEnabled = prefs.getBoolean(KEY_GLIDE_TRAIL, true),
            maintenanceRevision = prefs.getLong(KEY_MAINT_REV, 0L),
        )
    }

    fun refresh() {
        _settings.value = readSettings()
    }

    fun setLayout(layout: KeyboardLayout) {
        val edit = prefs.edit().putInt(KEY_LAYOUT, layout.id)
        val nextNineGrid = if (layout.isNineGrid) {
            edit.putInt(KEY_LAST_NINE_GRID_LAYOUT, layout.id)
            layout
        } else {
            _settings.value.lastNineGridLayout
        }
        edit.apply()
        _settings.value = _settings.value.copy(
            layout = layout,
            lastNineGridLayout = nextNineGrid,
        )
    }

    /**
     * One-tap instant toggle between 41-key Daqian full keyboard and user's preferred nine-grid layout.
     */
    fun toggle41KeyMode(): KeyboardLayout {
        val cur = _settings.value
        val target = if (cur.layout.is41Key) {
            cur.lastNineGridLayout
        } else {
            KeyboardLayout.DAQIAN_41
        }
        setLayout(target)
        return target
    }

    fun setHitboxInsetPercent(percent: Int) {
        val clamped = percent.coerceIn(0, 20)
        prefs.edit().putInt(KEY_HITBOX_INSET, clamped).apply()
        _settings.value = _settings.value.copy(hitboxInsetPercent = clamped)
    }

    fun setThemeMode(mode: ThemeMode) {
        prefs.edit().putInt(KEY_THEME, mode.id).apply()
        _settings.value = _settings.value.copy(themeMode = mode)
    }

    fun setKeyboardHeight(preset: KeyboardHeightPreset) {
        prefs.edit().putInt(KEY_HEIGHT_PRESET, preset.id).remove(KEY_CUSTOM_HEIGHT_DP).apply()
        _settings.value = _settings.value.copy(keyboardHeight = preset, customKeyboardHeightDp = null)
    }

    fun setCustomKeyboardHeightDp(dp: Int) {
        val clamped = dp.coerceIn(
            KeyboardHeightPreset.MIN_CUSTOM_DP, KeyboardHeightPreset.MAX_CUSTOM_DP
        )
        prefs.edit().putInt(KEY_CUSTOM_HEIGHT_DP, clamped).apply()
        _settings.value = _settings.value.copy(customKeyboardHeightDp = clamped)
    }

    fun setExtraBottomMarginDp(dp: Int) {
        val clamped = dp.coerceIn(0, 24)
        prefs.edit().putInt(KEY_EXTRA_BOTTOM_DP, clamped).apply()
        _settings.value = _settings.value.copy(extraBottomMarginDp = clamped)
    }

    fun setHapticEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_HAPTIC_ENABLED, enabled).apply()
        _settings.value = _settings.value.copy(hapticEnabled = enabled)
    }

    fun setHapticStrength(strength: HapticStrength) {
        prefs.edit().putInt(KEY_HAPTIC_STRENGTH, strength.id).apply()
        _settings.value = _settings.value.copy(hapticStrength = strength)
    }

    fun setKeySoundEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_KEY_SOUND, enabled).apply()
        _settings.value = _settings.value.copy(keySoundEnabled = enabled)
    }

    fun setOneHandedMode(mode: OneHandedMode) {
        prefs.edit().putInt(KEY_ONE_HANDED_MODE, mode.id).apply()
        _settings.value = _settings.value.copy(oneHandedMode = mode)
    }

    fun toggleOneHandedMode(): OneHandedMode {
        val next = if (_settings.value.oneHandedMode == OneHandedMode.OFF) {
            OneHandedMode.RIGHT
        } else {
            OneHandedMode.OFF
        }
        setOneHandedMode(next)
        return next
    }

    fun setKeyPreviewEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_PREVIEW_ENABLED, enabled).apply()
        _settings.value = _settings.value.copy(keyPreviewEnabled = enabled)
    }

    fun setGboardComposingPreviewEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_GBOARD_PREVIEW, enabled).apply()
        _settings.value = _settings.value.copy(gboardComposingPreviewEnabled = enabled)
    }

    fun setKeyDimmingEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_KEY_DIMMING, enabled).apply()
        _settings.value = _settings.value.copy(keyDimmingEnabled = enabled)
    }

    fun setNextWordPredictionEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_NEXT_WORD, enabled).apply()
        _settings.value = _settings.value.copy(nextWordPredictionEnabled = enabled)
    }

    fun setSmartInputTypeSwitchEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_SMART_INPUT_TYPE, enabled).apply()
        _settings.value = _settings.value.copy(smartInputTypeSwitchEnabled = enabled)
    }

    fun setEnglishNumberRowEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_ENG_NUMBER_ROW, enabled).apply()
        _settings.value = _settings.value.copy(englishNumberRowEnabled = enabled)
    }

    fun setDoubleSpacePeriodEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_DOUBLE_SPACE_PERIOD, enabled).apply()
        _settings.value = _settings.value.copy(doubleSpacePeriodEnabled = enabled)
    }

    fun setSimplifiedOutputEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_SIMPLIFIED_OUTPUT, enabled).apply()
        _settings.value = _settings.value.copy(simplifiedOutputEnabled = enabled)
    }

    fun toggleSimplifiedOutput(): Boolean {
        val next = !_settings.value.simplifiedOutputEnabled
        setSimplifiedOutputEnabled(next)
        return next
    }

    fun setLatencyDiagnosticsEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_LATENCY_DIAGNOSTICS, enabled).apply()
        _settings.value = _settings.value.copy(latencyDiagnosticsEnabled = enabled)
        // Turning diagnostics off also wipes samples collected so far.
        LatencyRecorder.enabled = enabled
    }

    fun setInputHistoryEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_INPUT_HISTORY, enabled).apply()
        _settings.value = _settings.value.copy(inputHistoryEnabled = enabled)
    }

    fun setDaqian41TouchMode(mode: Daqian41TouchMode) {
        prefs.edit().putInt(KEY_DAQIAN41_TOUCH_MODE, mode.id).apply()
        _settings.value = _settings.value.copy(daqian41TouchMode = mode)
    }

    fun setSwipeEnglishDigitsEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_SWIPE_ENG_DIGITS, enabled).apply()
        _settings.value = _settings.value.copy(swipeEnglishDigitsEnabled = enabled)
    }

    fun setSwipeTypingEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_SWIPE_TYPING, enabled).apply()
        _settings.value = _settings.value.copy(swipeTypingEnabled = enabled)
    }

    fun setGlideTrailEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_GLIDE_TRAIL, enabled).apply()
        _settings.value = _settings.value.copy(glideTrailEnabled = enabled)
    }

    fun bumpMaintenanceRevision() {
        val next = prefs.getLong(KEY_MAINT_REV, 0L) + 1L
        prefs.edit().putLong(KEY_MAINT_REV, next).apply()
        _settings.value = _settings.value.copy(maintenanceRevision = next)
    }

    fun release() {
        prefs.unregisterOnSharedPreferenceChangeListener(listener)
    }

    companion object {
        private const val PREFS_NAME = "zhuyin_v2_prefs"
        private const val KEY_LAYOUT = "layout_id"
        private const val KEY_LAST_NINE_GRID_LAYOUT = "last_nine_grid_layout_id"
        private const val KEY_HITBOX_INSET = "hitbox_inset_pct"
        private const val KEY_THEME = "theme_mode"
        private const val KEY_HEIGHT_PRESET = "keyboard_height_preset"
        private const val KEY_CUSTOM_HEIGHT_DP = "keyboard_custom_height_dp"
        private const val KEY_EXTRA_BOTTOM_DP = "extra_bottom_dp"
        private const val KEY_HAPTIC_ENABLED = "haptic_enabled"
        private const val KEY_HAPTIC_STRENGTH = "haptic_strength"
        private const val KEY_KEY_SOUND = "key_sound_enabled"
        private const val KEY_ONE_HANDED_MODE = "one_handed_mode"
        private const val KEY_PREVIEW_ENABLED = "key_preview_enabled"
        private const val KEY_GBOARD_PREVIEW = "gboard_composing_preview_enabled"
        private const val KEY_KEY_DIMMING = "key_dimming_enabled"
        private const val KEY_NEXT_WORD = "next_word_prediction_enabled"
        private const val KEY_SMART_INPUT_TYPE = "smart_input_type_switch_enabled"
        private const val KEY_ENG_NUMBER_ROW = "english_number_row_enabled"
        private const val KEY_DOUBLE_SPACE_PERIOD = "double_space_period_enabled"
        private const val KEY_SIMPLIFIED_OUTPUT = "simplified_output_enabled"
        private const val KEY_LATENCY_DIAGNOSTICS = "latency_diagnostics_enabled"
        private const val KEY_INPUT_HISTORY = "input_history_enabled"
        private const val KEY_DAQIAN41_TOUCH_MODE = "daqian41_touch_mode"
        private const val KEY_SWIPE_ENG_DIGITS = "swipe_english_digits_enabled"
        private const val KEY_SWIPE_TYPING = "swipe_typing_enabled"
        private const val KEY_GLIDE_TRAIL = "glide_trail_enabled"
        private const val KEY_MAINT_REV = "maintenance_revision"
    }
}
