package com.zhuyinv2.ime.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.speech.SpeechRecognizer
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.view.inputmethod.InputMethodManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.zhuyinv2.ime.bridge.DecoderSessionCoordinator
import com.zhuyinv2.ime.bridge.KeyboardLayout
import com.zhuyinv2.ime.bridge.LatencyBenchmarkResult
import com.zhuyinv2.ime.bridge.LatencyRecorder
import com.zhuyinv2.ime.prefs.Daqian41TouchMode
import com.zhuyinv2.ime.prefs.HapticStrength
import com.zhuyinv2.ime.prefs.ImePreferences
import com.zhuyinv2.ime.prefs.KeyboardHeightPreset
import com.zhuyinv2.ime.prefs.OneHandedMode
import com.zhuyinv2.ime.prefs.TextShortcut
import com.zhuyinv2.ime.prefs.TextShortcutsStore
import com.zhuyinv2.ime.prefs.ThemeMode
import com.zhuyinv2.ime.prefs.TouchCalibrator
import com.zhuyinv2.ime.service.CrashLogStore
import com.zhuyinv2.ime.service.InputHistoryStore
import androidx.core.content.ContextCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.math.roundToInt

/**
 * Clean settings, SAF backup/restore, touch calibration reset, text shortcuts, and latency playground.
 */
class MainActivity : ComponentActivity() {

    private lateinit var preferences: ImePreferences
    private lateinit var benchmarkCoordinator: DecoderSessionCoordinator
    private lateinit var personalLexiconFile: File
    private lateinit var touchCalibrationFile: File
    private lateinit var textShortcutsStore: TextShortcutsStore

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        CrashLogStore.install(this)
        enableEdgeToEdge()
        preferences = ImePreferences(this)
        personalLexiconFile = File(filesDir, DecoderSessionCoordinator.PERSONAL_LEXICON_FILE_NAME)
        touchCalibrationFile = File(filesDir, TouchCalibrator.CALIBRATION_FILE_NAME)
        textShortcutsStore = TextShortcutsStore(File(filesDir, TextShortcutsStore.FILE_NAME)).apply {
            load()
        }

        benchmarkCoordinator = DecoderSessionCoordinator()
        benchmarkCoordinator.initializeFromAssets(
            assets = assets,
            initialLayout = preferences.settings.value.layout,
            personalLexiconFile = personalLexiconFile,
        )

        setContent {
            val settings by preferences.settings.collectAsState()
            val engineReady by benchmarkCoordinator.isInitialized.collectAsState()
            val scope = rememberCoroutineScope()

            var statusMessage by remember { mutableStateOf<String?>(null) }
            var calibrationSamples by remember {
                mutableIntStateOf(readCalibrationSampleCount(touchCalibrationFile))
            }
            var crashLogText by remember {
                mutableStateOf(CrashLogStore.readLatest(this@MainActivity))
            }
            var historyCount by remember {
                mutableIntStateOf(
                    InputHistoryStore(File(filesDir, InputHistoryStore.FILE_NAME))
                        .apply { load() }.size()
                )
            }
            var shortcuts by remember { mutableStateOf(textShortcutsStore.snapshot()) }

            val exportLauncher = rememberLauncherForActivityResult(
                contract = ActivityResultContracts.CreateDocument("application/json"),
            ) { uri: Uri? ->
                if (uri != null) {
                    scope.launch {
                        val msg = exportPersonalLexiconToUri(uri)
                        statusMessage = msg
                    }
                }
            }

            val importLauncher = rememberLauncherForActivityResult(
                contract = ActivityResultContracts.OpenDocument(),
            ) { uri: Uri? ->
                if (uri != null) {
                    scope.launch {
                        val msg = importPersonalLexiconFromUri(uri)
                        statusMessage = msg
                    }
                }
            }

            ZhuyinV2Theme(themeMode = settings.themeMode) {
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = MaterialTheme.colorScheme.background,
                ) {
                    val micPermissionLauncher = rememberLauncherForActivityResult(
                        contract = ActivityResultContracts.RequestPermission(),
                    ) { granted ->
                        statusMessage = if (granted) {
                            "麥克風權限已開啟：工具列按 🎙 即可本機語音輸入"
                        } else {
                            "未開啟麥克風權限，本機語音維持停用"
                        }
                    }
                    val hasMicPermission = ContextCompat.checkSelfPermission(
                        this@MainActivity, Manifest.permission.RECORD_AUDIO,
                    ) == PackageManager.PERMISSION_GRANTED
                    val onDeviceVoiceAvailable =
                        Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                            runCatching {
                                SpeechRecognizer.isOnDeviceRecognitionAvailable(this@MainActivity)
                            }.getOrDefault(false)
                    SettingsScreen(
                        currentLayout = settings.layout,
                        hitboxInsetPercent = settings.hitboxInsetPercent,
                        themeMode = settings.themeMode,
                        keyboardHeight = settings.keyboardHeight,
                        customKeyboardHeightDp = settings.customKeyboardHeightDp,
                        extraBottomMarginDp = settings.extraBottomMarginDp,
                        hapticEnabled = settings.hapticEnabled,
                        hapticStrength = settings.hapticStrength,
                        keySoundEnabled = settings.keySoundEnabled,
                        oneHandedMode = settings.oneHandedMode,
                        keyPreviewEnabled = settings.keyPreviewEnabled,
                        gboardComposingPreviewEnabled = settings.gboardComposingPreviewEnabled,
                        keyDimmingEnabled = settings.keyDimmingEnabled,
                        nextWordPredictionEnabled = settings.nextWordPredictionEnabled,
                        smartInputTypeSwitchEnabled = settings.smartInputTypeSwitchEnabled,
                        englishNumberRowEnabled = settings.englishNumberRowEnabled,
                        doubleSpacePeriodEnabled = settings.doubleSpacePeriodEnabled,
                        simplifiedOutputEnabled = settings.simplifiedOutputEnabled,
                        daqian41TouchMode = settings.daqian41TouchMode,
                        swipeEnglishDigitsEnabled = settings.swipeEnglishDigitsEnabled,
                        swipeTypingEnabled = settings.swipeTypingEnabled,
                        glideTrailEnabled = settings.glideTrailEnabled,
                        shortcuts = shortcuts,
                        voiceStatusText = when {
                            !onDeviceVoiceAvailable ->
                                "此裝置無本機語音辨識，語音已停用（不使用雲端）"
                            hasMicPermission ->
                                "已授權。只在按工具列 🎙 時啟動，辨識完即停，不保存錄音，密碼欄停用"
                            else ->
                                "尚未授權麥克風。只用本機辨識、不上雲、不保存錄音"
                        },
                        latencyDiagnosticsEnabled = settings.latencyDiagnosticsEnabled,
                        inputHistoryEnabled = settings.inputHistoryEnabled,
                        historyCount = historyCount,
                        calibrationSamples = calibrationSamples,
                        crashLogText = crashLogText,
                        statusMessage = statusMessage,
                        engineReady = engineReady,
                        onOpenImeSettings = {
                            startActivity(Intent(Settings.ACTION_INPUT_METHOD_SETTINGS))
                        },
                        onOpenImePicker = {
                            val imm = getSystemService(INPUT_METHOD_SERVICE) as? InputMethodManager
                            imm?.showInputMethodPicker()
                        },
                        onSelectLayout = { preferences.setLayout(it) },
                        onChangeHitboxInset = { preferences.setHitboxInsetPercent(it) },
                        onSelectTheme = { preferences.setThemeMode(it) },
                        onSelectHeight = { preferences.setKeyboardHeight(it) },
                        onChangeCustomHeight = { preferences.setCustomKeyboardHeightDp(it) },
                        onChangeExtraBottom = { preferences.setExtraBottomMarginDp(it) },
                        onToggleHaptic = { preferences.setHapticEnabled(it) },
                        onSelectHapticStrength = { preferences.setHapticStrength(it) },
                        onToggleKeySound = { preferences.setKeySoundEnabled(it) },
                        onSelectOneHandedMode = { preferences.setOneHandedMode(it) },
                        onToggleKeyPreview = { preferences.setKeyPreviewEnabled(it) },
                        onToggleGboardPreview = { preferences.setGboardComposingPreviewEnabled(it) },
                        onToggleKeyDimming = { preferences.setKeyDimmingEnabled(it) },
                        onToggleNextWordPrediction = { preferences.setNextWordPredictionEnabled(it) },
                        onToggleSmartInputTypeSwitch = { preferences.setSmartInputTypeSwitchEnabled(it) },
                        onToggleEnglishNumberRow = { preferences.setEnglishNumberRowEnabled(it) },
                        onToggleDoubleSpacePeriod = { preferences.setDoubleSpacePeriodEnabled(it) },
                        onToggleSimplifiedOutput = { preferences.setSimplifiedOutputEnabled(it) },
                        onSelectDaqian41TouchMode = { preferences.setDaqian41TouchMode(it) },
                        onToggleSwipeEnglishDigits = { preferences.setSwipeEnglishDigitsEnabled(it) },
                        onToggleSwipeTyping = { preferences.setSwipeTypingEnabled(it) },
                        onToggleGlideTrail = { preferences.setGlideTrailEnabled(it) },
                        onAddShortcut = { trigger, expansion ->
                            if (textShortcutsStore.upsert(trigger, expansion)) {
                                shortcuts = textShortcutsStore.snapshot()
                                preferences.bumpMaintenanceRevision()
                                statusMessage = "已新增快捷片語「$trigger」"
                            } else {
                                statusMessage = "請輸入有效的簡碼與展開文字"
                            }
                        },
                        onRemoveShortcut = { trigger ->
                            if (textShortcutsStore.remove(trigger)) {
                                shortcuts = textShortcutsStore.snapshot()
                                preferences.bumpMaintenanceRevision()
                                statusMessage = "已刪除快捷片語「$trigger」"
                            }
                        },
                        onRequestMicPermission = {
                            micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                        },
                        onToggleLatencyDiagnostics = { preferences.setLatencyDiagnosticsEnabled(it) },
                        onToggleInputHistory = { preferences.setInputHistoryEnabled(it) },
                        onClearInputHistory = {
                            scope.launch {
                                withContext(Dispatchers.IO) {
                                    InputHistoryStore(
                                        File(filesDir, InputHistoryStore.FILE_NAME)
                                    ).clear()
                                }
                                preferences.bumpMaintenanceRevision()
                                historyCount = 0
                                statusMessage = "已清除輸入歷史"
                            }
                        },
                        onCopyLatencyReport = {
                            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                            cm?.setPrimaryClip(
                                ClipData.newPlainText("ZhuyinV2 Latency Report", LatencyRecorder.buildReport())
                            )
                            statusMessage = "已複製延遲診斷報告（只有數字，不含輸入內容）"
                        },
                        onResetTouchCalibration = {
                            scope.launch {
                                withContext(Dispatchers.IO) {
                                    if (touchCalibrationFile.exists()) {
                                        touchCalibrationFile.delete()
                                    }
                                }
                                preferences.bumpMaintenanceRevision()
                                calibrationSamples = 0
                                statusMessage = "已重置觸控落點校正資料"
                            }
                        },
                        onExportPersonalLexicon = {
                            exportLauncher.launch("zhuyinv2_personal_lexicon.json")
                        },
                        onImportPersonalLexicon = {
                            importLauncher.launch(arrayOf("application/json", "text/plain", "*/*"))
                        },
                        onCopyCrashLog = {
                            val log = crashLogText
                            if (!log.isNullOrBlank()) {
                                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                                cm?.setPrimaryClip(ClipData.newPlainText("ZhuyinV2 Crash Log", log))
                                statusMessage = "已複製最近一次崩潰日誌至剪貼簿"
                            }
                        },
                        onClearCrashLog = {
                            CrashLogStore.clear(this@MainActivity)
                            crashLogText = null
                            statusMessage = "已清除本機崩潰日誌"
                        },
                        onRunBenchmark = { benchmarkCoordinator.runLatencySelfTest(settings.layout) },
                    )
                }
            }
        }
    }

    private fun readCalibrationSampleCount(file: File): Int {
        val cal = TouchCalibrator()
        cal.loadFromFile(file)
        return cal.totalSamples()
    }

    private suspend fun exportPersonalLexiconToUri(uri: Uri): String = withContext(Dispatchers.IO) {
        val json = runCatching {
            if (personalLexiconFile.exists()) {
                personalLexiconFile.readText(Charsets.UTF_8)
            } else {
                benchmarkCoordinator.exportPersonalJson()
                    ?: "{\"version\":1,\"clock\":0,\"entries\":[],\"excluded\":[]}"
            }
        }.getOrNull() ?: return@withContext "匯出失敗：無法讀取個人詞庫"

        runCatching {
            contentResolver.openOutputStream(uri)?.use { out ->
                out.write(json.toByteArray(Charsets.UTF_8))
                out.flush()
            } ?: error("無法開啟輸出串流")
            "個人詞庫已匯出（${json.toByteArray(Charsets.UTF_8).size} bytes）"
        }.getOrElse { e ->
            "匯出失敗：${e.localizedMessage ?: "未知錯誤"}"
        }
    }

    private suspend fun importPersonalLexiconFromUri(uri: Uri): String = withContext(Dispatchers.IO) {
        val raw = runCatching {
            contentResolver.openInputStream(uri)?.use { input ->
                input.readBytes().toString(Charsets.UTF_8)
            }
        }.getOrNull() ?: return@withContext "匯入失敗：無法讀取所選檔案"

        val imported = benchmarkCoordinator.importPersonalJson(raw, replace = false)
        if (imported < 0) {
            return@withContext "匯入失敗：JSON 格式無效"
        }
        val mergedJson = benchmarkCoordinator.exportPersonalJson() ?: raw
        runCatching {
            personalLexiconFile.parentFile?.mkdirs()
            val tmp = File(personalLexiconFile.parentFile, "${personalLexiconFile.name}.tmp")
            tmp.writeText(mergedJson, Charsets.UTF_8)
            tmp.renameTo(personalLexiconFile)
        }
        preferences.bumpMaintenanceRevision()
        "個人詞庫已匯入並合併（共處理 $imported 筆）"
    }

    override fun onDestroy() {
        preferences.release()
        benchmarkCoordinator.close()
        super.onDestroy()
    }
}

@Composable
private fun SettingsScreen(
    currentLayout: KeyboardLayout,
    hitboxInsetPercent: Int,
    themeMode: ThemeMode,
    keyboardHeight: KeyboardHeightPreset,
    customKeyboardHeightDp: Int?,
    extraBottomMarginDp: Int,
    hapticEnabled: Boolean,
    hapticStrength: HapticStrength,
    keySoundEnabled: Boolean,
    oneHandedMode: OneHandedMode,
    keyPreviewEnabled: Boolean,
    gboardComposingPreviewEnabled: Boolean,
    keyDimmingEnabled: Boolean,
    nextWordPredictionEnabled: Boolean,
    smartInputTypeSwitchEnabled: Boolean,
    englishNumberRowEnabled: Boolean,
    doubleSpacePeriodEnabled: Boolean,
    simplifiedOutputEnabled: Boolean,
    daqian41TouchMode: Daqian41TouchMode,
    swipeEnglishDigitsEnabled: Boolean,
    swipeTypingEnabled: Boolean,
    glideTrailEnabled: Boolean,
    shortcuts: List<TextShortcut>,
    voiceStatusText: String,
    latencyDiagnosticsEnabled: Boolean,
    inputHistoryEnabled: Boolean,
    historyCount: Int,
    calibrationSamples: Int,
    crashLogText: String?,
    statusMessage: String?,
    engineReady: Boolean,
    onOpenImeSettings: () -> Unit,
    onOpenImePicker: () -> Unit,
    onSelectLayout: (KeyboardLayout) -> Unit,
    onChangeHitboxInset: (Int) -> Unit,
    onSelectTheme: (ThemeMode) -> Unit,
    onSelectHeight: (KeyboardHeightPreset) -> Unit,
    onChangeCustomHeight: (Int) -> Unit,
    onChangeExtraBottom: (Int) -> Unit,
    onToggleHaptic: (Boolean) -> Unit,
    onSelectHapticStrength: (HapticStrength) -> Unit,
    onToggleKeySound: (Boolean) -> Unit,
    onSelectOneHandedMode: (OneHandedMode) -> Unit,
    onToggleKeyPreview: (Boolean) -> Unit,
    onToggleGboardPreview: (Boolean) -> Unit,
    onToggleKeyDimming: (Boolean) -> Unit,
    onToggleNextWordPrediction: (Boolean) -> Unit,
    onToggleSmartInputTypeSwitch: (Boolean) -> Unit,
    onToggleEnglishNumberRow: (Boolean) -> Unit,
    onToggleDoubleSpacePeriod: (Boolean) -> Unit,
    onToggleSimplifiedOutput: (Boolean) -> Unit,
    onSelectDaqian41TouchMode: (Daqian41TouchMode) -> Unit,
    onToggleSwipeEnglishDigits: (Boolean) -> Unit,
    onToggleSwipeTyping: (Boolean) -> Unit,
    onToggleGlideTrail: (Boolean) -> Unit,
    onAddShortcut: (String, String) -> Unit,
    onRemoveShortcut: (String) -> Unit,
    onRequestMicPermission: () -> Unit,
    onToggleLatencyDiagnostics: (Boolean) -> Unit,
    onToggleInputHistory: (Boolean) -> Unit,
    onClearInputHistory: () -> Unit,
    onCopyLatencyReport: () -> Unit,
    onResetTouchCalibration: () -> Unit,
    onExportPersonalLexicon: () -> Unit,
    onImportPersonalLexicon: () -> Unit,
    onCopyCrashLog: () -> Unit,
    onClearCrashLog: () -> Unit,
    onRunBenchmark: suspend () -> LatencyBenchmarkResult?,
) {
    val scope = rememberCoroutineScope()
    var testInput by remember { mutableStateOf("") }
    var benchmarkResult by remember { mutableStateOf<LatencyBenchmarkResult?>(null) }
    var benchmarkRunning by remember { mutableStateOf(false) }
    var latencyRefreshTick by remember { mutableIntStateOf(0) }
    var advancedExpanded by remember { mutableStateOf(false) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .safeDrawingPadding()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Text(
            text = "九宮格注音 v2",
            style = MaterialTheme.typography.headlineSmall,
            fontWeight = FontWeight.Bold,
        )
        Text(
            text = "零聯網・Rust mmap 15 萬碰撞 Bigram ＋ 九宮格 ⇄ 41 鍵雙模",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        if (!statusMessage.isNullOrBlank()) {
            ElevatedCard(modifier = Modifier.fillMaxWidth()) {
                Text(
                    text = statusMessage,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.padding(12.dp),
                )
            }
        }

        // 1. Activation Guide
        ElevatedCard(modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    text = "啟用引導",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    text = "本輸入法與舊版獨立並存（com.zhuyinv2.ime）。請先在系統設定勾選「九宮格注音 v2」，再切換為目前輸入法。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Button(onClick = onOpenImeSettings, modifier = Modifier.weight(1f)) {
                        Text("1. 啟用鍵盤")
                    }
                    OutlinedButton(onClick = onOpenImePicker, modifier = Modifier.weight(1f)) {
                        Text("2. 切換輸入法")
                    }
                }
            }
        }

        // 2. Layout Switcher (Nine-Grid + 41-Key Daqian)
        ElevatedCard(modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "鍵盤模式與鍵位配置",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                    )
                    FilterChip(
                        selected = currentLayout.is41Key,
                        onClick = {
                            if (currentLayout.is41Key) {
                                onSelectLayout(KeyboardLayout.DAQIAN_11)
                            } else {
                                onSelectLayout(KeyboardLayout.DAQIAN_41)
                            }
                        },
                        label = { Text(if (currentLayout.is41Key) "目前：41 鍵" else "切至 41 鍵") },
                    )
                }
                KeyboardLayout.entries.forEach { layout ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 2.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        RadioButton(
                            selected = currentLayout == layout,
                            onClick = { onSelectLayout(layout) },
                        )
                        Column(modifier = Modifier.padding(start = 6.dp)) {
                            Text(
                                text = layout.displayName,
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = FontWeight.Medium,
                            )
                            Text(
                                text = layout.subtitle,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }
        }

        // 3. Keyboard Height, Extra Bottom Margin & Haptics
        ElevatedCard(modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    text = "鍵盤高度與手感微調",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    KeyboardHeightPreset.entries.forEach { preset ->
                        FilterChip(
                            selected = customKeyboardHeightDp == null && keyboardHeight == preset,
                            onClick = { onSelectHeight(preset) },
                            label = { Text("${preset.label} ${preset.gridHeightDp}") },
                        )
                    }
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "自訂鍵盤高度",
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    Text(
                        text = "${customKeyboardHeightDp ?: keyboardHeight.gridHeightDp} dp",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
                Slider(
                    value = (customKeyboardHeightDp ?: keyboardHeight.gridHeightDp).toFloat(),
                    onValueChange = { onChangeCustomHeight(it.roundToInt()) },
                    valueRange = KeyboardHeightPreset.MIN_CUSTOM_DP.toFloat()..
                        KeyboardHeightPreset.MAX_CUSTOM_DP.toFloat(),
                    steps = (KeyboardHeightPreset.MAX_CUSTOM_DP -
                        KeyboardHeightPreset.MIN_CUSTOM_DP) / 2 - 1,
                )

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "全面屏額外底距微調",
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    Text(
                        text = "+${extraBottomMarginDp} dp",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
                Slider(
                    value = extraBottomMarginDp.toFloat(),
                    onValueChange = { onChangeExtraBottom(it.roundToInt()) },
                    valueRange = 0f..24f,
                    steps = 23,
                )

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "線性馬達按鍵震動",
                            style = MaterialTheme.typography.bodyMedium,
                        )
                        Text(
                            text = "使用系統原生 KEYBOARD_TAP 觸覺回饋",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Switch(
                        checked = hapticEnabled,
                        onCheckedChange = onToggleHaptic,
                    )
                }

                Column(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        text = "41 鍵觸控手感",
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.Medium,
                    )
                    Text(
                        text = if (daqian41TouchMode == Daqian41TouchMode.INSTANT_PRECISION) {
                            "極速精準（推薦）：按下瞬間 0ms 觸發輸入、不誤觸滑行／上下滑英數，僅極端鍵邊微調，最跟手且零誤判"
                        } else {
                            "手勢全開：保留 41 鍵上下滑直出英數與滑動輸入（抬指觸發，已放寬 65% 防滑不漏鍵）"
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Daqian41TouchMode.entries.forEach { mode ->
                            val selected = daqian41TouchMode == mode
                            if (selected) {
                                Button(
                                    onClick = { onSelectDaqian41TouchMode(mode) },
                                    modifier = Modifier.weight(1f),
                                ) {
                                    Text(mode.label)
                                }
                            } else {
                                OutlinedButton(
                                    onClick = { onSelectDaqian41TouchMode(mode) },
                                    modifier = Modifier.weight(1f),
                                ) {
                                    Text(mode.label)
                                }
                            }
                        }
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "41 鍵上下滑直出英數",
                            style = MaterialTheme.typography.bodyMedium,
                        )
                        Text(
                            text = "切換至「手勢全開」時生效：首排下滑數字 1–0、按鍵下滑小寫英文、上滑大寫／符號",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Switch(
                        checked = swipeEnglishDigitsEnabled,
                        enabled = daqian41TouchMode == Daqian41TouchMode.GESTURE_FULL,
                        onCheckedChange = onToggleSwipeEnglishDigits,
                    )
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "滑動輸入（九宮格＋41 鍵）",
                            style = MaterialTheme.typography.bodyMedium,
                        )
                        Text(
                            text = "按住滑過相鄰鍵、放開依序輸入；深入鄰鍵 35% 才算滑到，點按／短滑／長按不受影響。路徑不記錄、不上傳",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Switch(
                        checked = swipeTypingEnabled,
                        onCheckedChange = onToggleSwipeTyping,
                    )
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "41 鍵滑動軌跡線",
                            style = MaterialTheme.typography.bodyMedium,
                        )
                        Text(
                            text = "滑動時顯示手指軌跡，放開即消失",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Switch(
                        checked = glideTrailEnabled,
                        onCheckedChange = onToggleGlideTrail,
                    )
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "本機語音輸入",
                            style = MaterialTheme.typography.bodyMedium,
                        )
                        Text(
                            text = voiceStatusText,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    OutlinedButton(onClick = onRequestMicPermission) {
                        Text("授權麥克風")
                    }
                }
            }
        }

        // 4. Hitbox Inset & 4-Bucket Spatial Touch Calibration
        ElevatedCard(modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "不可見熱區內縮",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        text = "${hitboxInsetPercent}%",
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
                Text(
                    text = "保持 100% 視覺大鍵帽，內縮邊界搭配 4 分桶本機高斯落點校正（上限 800 次，不存文字順序）。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Slider(
                    value = hitboxInsetPercent.toFloat(),
                    onValueChange = { onChangeHitboxInset(it.roundToInt()) },
                    valueRange = 0f..20f,
                    steps = 19,
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "落點校正樣本：$calibrationSamples / ${TouchCalibrator.MAX_TOTAL_SAMPLES}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    OutlinedButton(onClick = onResetTouchCalibration) {
                        Text("重置落點校正")
                    }
                }
            }
        }

        // 5. Personal Lexicon SAF Backup / Restore
        ElevatedCard(modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    text = "個人詞庫備份與還原（SAF JSON）",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    text = "個人學習包含習慣詞與詞和詞的連接（例如常打的搭配），只存在本機、不上傳、不備份，密碼／無痕欄位不學習。長按候選詞可主動遺忘排除（連接一併忘記）。可手動匯出／匯入 JSON 查看與保留，匯出內容包含學到的詞與連接。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    OutlinedButton(
                        onClick = onExportPersonalLexicon,
                        modifier = Modifier.weight(1f),
                    ) {
                        Text("匯出 JSON")
                    }
                    OutlinedButton(
                        onClick = onImportPersonalLexicon,
                        modifier = Modifier.weight(1f),
                    ) {
                        Text("匯入 JSON")
                    }
                }
            }
        }

        // 5b. Input history (user-requested, transparent, on-device only)
        ElevatedCard(modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "輸入歷史",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold,
                        )
                        Text(
                            text = "紀錄最近 ${InputHistoryStore.MAX_ENTRIES} 段上字內容，只存在本機、不上傳、不備份。" +
                                "密碼／無痕欄位絕不紀錄。鍵盤工具列「剪貼」可查看、貼上或清除。目前 $historyCount 段。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Switch(
                        checked = inputHistoryEnabled,
                        onCheckedChange = onToggleInputHistory,
                    )
                }
                OutlinedButton(
                    onClick = onClearInputHistory,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text("清除全部輸入歷史")
                }
            }
        }

        // 5b. Phase 4 Smart Experience, One-Handed & Haptic/Sound Controls
        ElevatedCard(modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    text = "智慧輸入與進階手感",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    text = "單手模式（寬度 82%）",
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.Medium,
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    OneHandedMode.entries.forEach { mode ->
                        FilterChip(
                            selected = oneHandedMode == mode,
                            onClick = { onSelectOneHandedMode(mode) },
                            label = { Text(mode.label) },
                        )
                    }
                }
                if (hapticEnabled) {
                    Text(
                        text = "震動強度（一般鍵／功能鍵分級觸感）",
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.Medium,
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        HapticStrength.entries.forEach { strength ->
                            FilterChip(
                                selected = hapticStrength == strength,
                                onClick = { onSelectHapticStrength(strength) },
                                label = { Text(strength.label) },
                            )
                        }
                    }
                }
                SettingsToggleRow(
                    title = "系統原生按鍵音效",
                    subtitle = "呼叫系統按鍵點擊音，自動跟隨靜音／震動模式",
                    checked = keySoundEnabled,
                    onCheckedChange = onToggleKeySound,
                )
                SettingsToggleRow(
                    title = "41 鍵按鍵彈出預覽氣泡",
                    subtitle = "按壓時於鍵帽上方浮現放大注音（繪製層零重組）",
                    checked = keyPreviewEnabled,
                    onCheckedChange = onToggleKeyPreview,
                )
                SettingsToggleRow(
                    title = "41 鍵組字猜測預覽（Gboard 式）",
                    subtitle = "輸入框即時顯示首選猜測（底線組字），原始注音在組字列；關閉切回原始注音。九宮格不受影響",
                    checked = gboardComposingPreviewEnabled,
                    onCheckedChange = onToggleGboardPreview,
                )
                SettingsToggleRow(
                    title = "注音合法性灰化",
                    subtitle = "不合法的注音符號變淡提示；41 鍵已改淡，關閉則完全不灰化（同 Gboard）",
                    checked = keyDimmingEnabled,
                    onCheckedChange = onToggleKeyDimming,
                )
                SettingsToggleRow(
                    title = "送字後下一詞聯想",
                    subtitle = "結合個人 Bigram 與台灣常用詞組，送字後直接於候選列浮出下一詞",
                    checked = nextWordPredictionEnabled,
                    onCheckedChange = onToggleNextWordPrediction,
                )
                SettingsToggleRow(
                    title = "欄位智慧自動切換",
                    subtitle = "數字／電話欄自動開數字盤，密碼／Email／網址欄自動開英文鍵盤",
                    checked = smartInputTypeSwitchEnabled,
                    onCheckedChange = onToggleSmartInputTypeSwitch,
                )
                SettingsToggleRow(
                    title = "英文鍵盤頂部數字列",
                    subtitle = "英文模式上方常駐 1–0 數字列，中英混打免來回切換",
                    checked = englishNumberRowEnabled,
                    onCheckedChange = onToggleEnglishNumberRow,
                )
                SettingsToggleRow(
                    title = "英文雙擊空白補句點（. ）",
                    subtitle = "英文模式連續按兩下空白鍵自動轉為句點加空格",
                    checked = doubleSpacePeriodEnabled,
                    onCheckedChange = onToggleDoubleSpacePeriod,
                )
                SettingsToggleRow(
                    title = "輸出簡體中文（繁 ⇄ 簡）",
                    subtitle = "純本機字表轉換，也可於鍵盤工具列一鍵切換",
                    checked = simplifiedOutputEnabled,
                    onCheckedChange = onToggleSimplifiedOutput,
                )
            }
        }

        // 5c. Phase 4 Text Shortcuts / Replacement (Pure local)
        var shortcutTrigger by remember { mutableStateOf("") }
        var shortcutExpansion by remember { mutableStateOf("") }
        ElevatedCard(modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    text = "替代文字與快捷片語（純本機）",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    text = "輸入簡碼（如 @@、載具、地址）時，候選列立即浮出展開文字一鍵送出。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    OutlinedTextField(
                        value = shortcutTrigger,
                        onValueChange = { shortcutTrigger = it },
                        modifier = Modifier.weight(0.38f),
                        label = { Text("簡碼") },
                        placeholder = { Text("載具") },
                        singleLine = true,
                    )
                    OutlinedTextField(
                        value = shortcutExpansion,
                        onValueChange = { shortcutExpansion = it },
                        modifier = Modifier.weight(0.62f),
                        label = { Text("展開文字") },
                        placeholder = { Text("/AB12345") },
                        singleLine = true,
                    )
                }
                OutlinedButton(
                    onClick = {
                        onAddShortcut(shortcutTrigger, shortcutExpansion)
                        if (shortcutTrigger.isNotBlank() && shortcutExpansion.isNotBlank()) {
                            shortcutTrigger = ""
                            shortcutExpansion = ""
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text("新增快捷片語")
                }
                if (shortcuts.isEmpty()) {
                    Text(
                        text = "尚未新增任何快捷片語。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else {
                    shortcuts.forEach { item ->
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = "${item.trigger}  →  ${item.expansion}",
                                style = MaterialTheme.typography.bodySmall,
                                modifier = Modifier.weight(1f),
                            )
                            Text(
                                text = "刪除",
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.error,
                                modifier = Modifier
                                    .clickable { onRemoveShortcut(item.trigger) }
                                    .padding(horizontal = 8.dp, vertical = 4.dp),
                            )
                        }
                    }
                }
            }
        }

        // 6. Theme Switcher
        ElevatedCard(modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    text = "外觀主題",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    ThemeMode.entries.forEach { mode ->
                        FilterChip(
                            selected = themeMode == mode,
                            onClick = { onSelectTheme(mode) },
                            label = { Text(mode.label) },
                        )
                    }
                }
            }
        }

        // 7. Latency Test Zone
        ElevatedCard(modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    text = "輸入與延遲測試區",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                )
                OutlinedTextField(
                    value = testInput,
                    onValueChange = { testInput = it },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text("點此使用「九宮格注音 v2」試打") },
                    placeholder = { Text("試試：今天晚上一起去台北車站吃晚餐") },
                    minLines = 2,
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = if (engineReady) "Rust mmap v2 引擎已就緒" else "引擎載入中…",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    OutlinedButton(
                        enabled = engineReady && !benchmarkRunning,
                        onClick = {
                            benchmarkRunning = true
                            scope.launch {
                                benchmarkResult = onRunBenchmark()
                                benchmarkRunning = false
                            }
                        },
                    ) {
                        Text(if (benchmarkRunning) "測試中…" else "執行 JNI 延遲基準")
                    }
                }
                benchmarkResult?.let { res ->
                    val avgMs = res.avgMicros / 1000.0
                    val p95Ms = res.p95Micros / 1000.0
                    Text(
                        text = "解碼結果：${res.decodedText}\n" +
                            "樣本數：${res.sampleCount} 鍵｜平均：${"%.2f".format(avgMs)} ms｜P95：${"%.2f".format(p95Ms)} ms",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
            }
        }


        // 7b. Advanced & diagnostics (collapsed by default)
        ElevatedCard(modifier = Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { advancedExpanded = !advancedExpanded }
                    .padding(16.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "進階與診斷",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        text = "延遲診斷與本機閃退紀錄，平常不用打開。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Text(
                    text = if (advancedExpanded) "⌃" else "⌄",
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        if (advancedExpanded) {
        ElevatedCard(modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "延遲診斷",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold,
                        )
                        Text(
                            text = "只記各段耗時數字，不記輸入內容、不存檔不上傳，程序重啟清空。關閉會一併清除已收集樣本。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Switch(
                        checked = latencyDiagnosticsEnabled,
                        onCheckedChange = {
                            onToggleLatencyDiagnostics(it)
                            latencyRefreshTick++
                        },
                    )
                }
                if (latencyDiagnosticsEnabled) {
                    val report = remember(latencyRefreshTick) { LatencyRecorder.buildReport() }
                    Text(
                        text = report,
                        style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        OutlinedButton(
                            onClick = { latencyRefreshTick++ },
                            modifier = Modifier.weight(1f),
                        ) {
                            Text("重新整理")
                        }
                        OutlinedButton(
                            onClick = onCopyLatencyReport,
                            modifier = Modifier.weight(1f),
                        ) {
                            Text("複製報告")
                        }
                        OutlinedButton(
                            onClick = {
                                LatencyRecorder.clear()
                                latencyRefreshTick++
                            },
                            modifier = Modifier.weight(1f),
                        ) {
                            Text("清除")
                        }
                    }
                }
            }
        }

        // 8. Offline Local Crash Diagnostic Viewer (zero network, no typed text)
        ElevatedCard(modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = "本機閃退診斷（完全離線）",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                )
                if (crashLogText.isNullOrBlank()) {
                    Text(
                        text = "無異常紀錄。若未來發生閃退，系統僅會在本機私有目錄記錄例外類別與堆疊（絕不含輸入文字）。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else {
                    val previewLines = crashLogText.lines().take(12).joinToString("\n")
                    Text(
                        text = previewLines,
                        style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                        color = MaterialTheme.colorScheme.error,
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        OutlinedButton(
                            onClick = onCopyCrashLog,
                            modifier = Modifier.weight(1f),
                        ) {
                            Text("複製崩潰日誌")
                        }
                        OutlinedButton(
                            onClick = onClearCrashLog,
                            modifier = Modifier.weight(1f),
                        ) {
                            Text("清除紀錄")
                        }
                    }
                }
            }
        }

        }
        Spacer(modifier = Modifier.height(12.dp))
    }
}

@Composable
private fun SettingsToggleRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.Medium,
            )
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
        )
    }
}
