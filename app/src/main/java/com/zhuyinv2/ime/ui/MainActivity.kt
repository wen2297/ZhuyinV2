package com.zhuyinv2.ime.ui

import android.content.Intent
import android.os.Bundle
import android.provider.Settings
import android.view.inputmethod.InputMethodManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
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
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.zhuyinv2.ime.bridge.DecoderSessionCoordinator
import com.zhuyinv2.ime.bridge.KeyboardLayout
import com.zhuyinv2.ime.bridge.LatencyBenchmarkResult
import com.zhuyinv2.ime.prefs.ImePreferences
import com.zhuyinv2.ime.prefs.ThemeMode
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

/**
 * Minimal, clean settings and on-device latency test activity for 九宮格注音 v2.
 */
class MainActivity : ComponentActivity() {

    private lateinit var preferences: ImePreferences
    private lateinit var benchmarkCoordinator: DecoderSessionCoordinator

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        preferences = ImePreferences(this)
        benchmarkCoordinator = DecoderSessionCoordinator()
        benchmarkCoordinator.initializeFromAssets(
            assets = assets,
            initialLayout = preferences.settings.value.layout,
        )

        setContent {
            val settings by preferences.settings.collectAsState()
            val engineReady by benchmarkCoordinator.isInitialized.collectAsState()

            ZhuyinV2Theme(themeMode = settings.themeMode) {
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = MaterialTheme.colorScheme.background,
                ) {
                    SettingsScreen(
                        currentLayout = settings.layout,
                        hitboxInsetPercent = settings.hitboxInsetPercent,
                        themeMode = settings.themeMode,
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
                        onRunBenchmark = { benchmarkCoordinator.runLatencySelfTest(settings.layout) },
                    )
                }
            }
        }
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
    engineReady: Boolean,
    onOpenImeSettings: () -> Unit,
    onOpenImePicker: () -> Unit,
    onSelectLayout: (KeyboardLayout) -> Unit,
    onChangeHitboxInset: (Int) -> Unit,
    onSelectTheme: (ThemeMode) -> Unit,
    onRunBenchmark: suspend () -> LatencyBenchmarkResult?,
) {
    val scope = rememberCoroutineScope()
    var testInput by remember { mutableStateOf("") }
    var benchmarkResult by remember { mutableStateOf<LatencyBenchmarkResult?>(null) }
    var benchmarkRunning by remember { mutableStateOf(false) }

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
            text = "零聯網・Rust mmap 靜態詞庫 ＋ DAG-DP 聯合解碼",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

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

        // 2. Layout Switcher
        ElevatedCard(modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(
                    text = "九宮格鍵位配置",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                )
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

        // 3. Hitbox Inset Slider (0–20%, default 5%)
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
                    text = "保持 100% 視覺大鍵帽，僅內縮觸控有效邊界以降低誤觸（預設 5%）。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Slider(
                    value = hitboxInsetPercent.toFloat(),
                    onValueChange = { onChangeHitboxInset(it.roundToInt()) },
                    valueRange = 0f..20f,
                    steps = 19,
                )
            }
        }

        // 4. Theme Switcher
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

        // 5. Latency Test Zone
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
                        text = if (engineReady) "Rust mmap 引擎已就緒" else "引擎載入中…",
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

        Spacer(modifier = Modifier.height(12.dp))
    }
}
