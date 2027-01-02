package com.zhuyinv2.ime.service

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.inputmethodservice.InputMethodService
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.Window
import android.view.inputmethod.EditorInfo
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import com.zhuyinv2.ime.bridge.DecodeSnapshot
import com.zhuyinv2.ime.bridge.DecoderSessionCoordinator
import com.zhuyinv2.ime.bridge.LatencyRecorder
import com.zhuyinv2.ime.prefs.ImePreferences
import com.zhuyinv2.ime.prefs.TouchCalibrator
import com.zhuyinv2.ime.ui.PalmTouchTracker
import com.zhuyinv2.ime.ui.ZhuyinKeyboardRoot
import com.zhuyinv2.ime.ui.ZhuyinV2Theme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import java.io.File

/**
 * Layer 1 Android InputMethodService hosting Jetpack Compose UI over
 * Layer 2 DecoderSessionCoordinator and Layer 3/4 Rust mmap engine.
 *
 * Phase 3B hot-path guarantees:
 * - Isolated StateFlows (`candidateBarState` vs `keycapVisualState`) with zero `Modifier.composed`
 *   and draw-phase press highlight so keycaps never recompose on candidate or press updates.
 * - Coalesced & deduplicated `setComposingText` Binder IPC with `IC_COMPOSING` latency tracking.
 * - Zero-IPC local [LeftContextMirror] seeded from `EditorInfoCompat.getInitialTextBeforeCursor`.
 * - Candidate selection commits text synchronously via [CandidateCommitController] +
 *   [SafeInputConnection] so taps are never swallowed or dropped by async Session IDs.
 * - Maintenance I/O runs strictly on Dispatchers.IO off the keystroke hot path.
 */
class ZhuyinV2InputMethodService : InputMethodService() {

    private val lifecycleOwner = KeyboardViewLifecycleOwner()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val maintenanceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val navBarBottomPx = mutableIntStateOf(0)
    private val touchCalibrator = TouchCalibrator()
    private val leftContextMirror = LeftContextMirror()
    private val palmTouchTracker = PalmTouchTracker()

    private var rootComposeView: ComposeView? = null

    /** On-device-only voice; started solely by the toolbar mic tap. */
    private val voiceUiState = MutableStateFlow<VoiceUiState>(VoiceUiState.Idle)
    private val voiceController: VoiceInputController by lazy {
        VoiceInputController(
            context = this,
            onStateChange = { state -> voiceUiState.value = state },
            onFinalText = { text -> commitVoiceText(text) },
        )
    }
    private var lastMaintenanceRevision: Long = -1L
    private var lastSentComposingPreview: String? = null
    private val pendingComposingPreview = java.util.concurrent.atomic.AtomicReference<String?>(null)
    private val composingFlushScheduled = java.util.concurrent.atomic.AtomicBoolean(false)
    private val composingFlushRunnable = Runnable {
        composingFlushScheduled.set(false)
        val preview = pendingComposingPreview.getAndSet(null) ?: return@Runnable
        val normalized = preview.ifEmpty { null }
        if (normalized == lastSentComposingPreview) return@Runnable
        lastSentComposingPreview = normalized
        val t0 = System.nanoTime()
        SafeInputConnection.setComposing(currentInputConnection, preview)
        LatencyRecorder.recordNs(LatencyRecorder.Stage.IC_COMPOSING, t0)
    }
    private lateinit var personalLexiconFile: File
    private lateinit var touchCalibrationFile: File
    private lateinit var preferences: ImePreferences
    private lateinit var coordinator: DecoderSessionCoordinator
    private lateinit var commitController: CandidateCommitController
    private lateinit var historyStore: InputHistoryStore

    /** Raw-typed run (English letters etc.) buffered until a word boundary for history. */
    private val pendingRawHistory = StringBuilder()

    private val editorCommitSink = object : EditorCommitSink {
        override fun commitText(text: CharSequence): Boolean {
            resetComposingShadow()
            val ok = SafeInputConnection.commitText(currentInputConnection, text)
            if (ok) {
                leftContextMirror.onCommitted(text, System.currentTimeMillis(), isCandidateCommit = true)
                recordCommittedSegment(text.toString())
            }
            return ok
        }

        override fun setComposing(text: CharSequence): Boolean {
            val preview = text.toString()
            lastSentComposingPreview = preview.ifEmpty { null }
            val t0 = System.nanoTime()
            val ok = SafeInputConnection.setComposing(currentInputConnection, text)
            LatencyRecorder.recordNs(LatencyRecorder.Stage.IC_COMPOSING, t0)
            return ok
        }

        override fun commitAndUpdateComposing(
            committed: CharSequence,
            remainingComposing: CharSequence,
        ): Boolean {
            resetComposingShadow()
            val ok = SafeInputConnection.commitAndUpdateComposing(
                currentInputConnection,
                committed = committed,
                remainingComposing = remainingComposing,
            )
            if (ok) {
                if (remainingComposing.isNotEmpty()) {
                    lastSentComposingPreview = remainingComposing.toString()
                }
                leftContextMirror.onCommitted(committed, System.currentTimeMillis(), isCandidateCommit = true)
                recordCommittedSegment(committed.toString())
            }
            return ok
        }

        override fun finishComposing(): Boolean {
            resetComposingShadow()
            return SafeInputConnection.finishComposing(currentInputConnection)
        }

        override fun onAfterCommit() {
            pushMirroredLeftContextIfAllowed()
        }
    }

    override fun onCreate() {
        super.onCreate()
        CrashLogStore.install(this)
        lifecycleOwner.onCreate()
        preferences = ImePreferences(this)
        personalLexiconFile = File(filesDir, DecoderSessionCoordinator.PERSONAL_LEXICON_FILE_NAME)
        touchCalibrationFile = File(filesDir, TouchCalibrator.CALIBRATION_FILE_NAME)
        lastMaintenanceRevision = preferences.settings.value.maintenanceRevision

        historyStore = InputHistoryStore(File(filesDir, InputHistoryStore.FILE_NAME))
        maintenanceScope.launch { historyStore.load() }

        coordinator = DecoderSessionCoordinator()
        commitController = CandidateCommitController(
            coordinator = coordinator,
            sink = editorCommitSink,
            runOnMain = { block -> mainHandler.post(block) },
        )

        // Non-blocking mmap lexicon load + async personal lexicon hydration off main thread.
        coordinator.initializeFromAssets(
            assets = assets,
            initialLayout = preferences.settings.value.layout,
            personalLexiconFile = personalLexiconFile,
        )
        maintenanceScope.launch {
            touchCalibrator.loadFromFile(touchCalibrationFile)
        }
    }

    override fun onConfigureWindow(win: Window, isFullscreen: Boolean, isCandidatesOnly: Boolean) {
        super.onConfigureWindow(win, isFullscreen, isCandidatesOnly)
        configureEdgeToEdgeWindow(win)
    }

    @android.annotation.SuppressLint("ClickableViewAccessibility")
    override fun onCreateInputView(): View {
        val imeWindow = window?.window
        configureEdgeToEdgeWindow(imeWindow)
        lifecycleOwner.attachToDecorView(imeWindow?.decorView)

        val composeView = ComposeView(this).apply {
            setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnViewTreeLifecycleDestroyed)

            // Non-consuming observer for raw MotionEvent palm signals (touchMajor & FLAG_CANCELED).
            setOnTouchListener { _, event ->
                palmTouchTracker.observe(event)
                false
            }

            // Single authoritative source for bottom navigation bar + display cutout insets
            // on Android 15–17 / HyperOS 4 Edge-to-Edge IME windows.
            ViewCompat.setOnApplyWindowInsetsListener(this) { _, insets ->
                val navBottom = insets.getInsets(WindowInsetsCompat.Type.navigationBars()).bottom
                val cutoutBottom = insets.getInsets(WindowInsetsCompat.Type.displayCutout()).bottom
                navBarBottomPx.intValue = maxOf(navBottom, cutoutBottom)
                insets
            }
            addOnAttachStateChangeListener(
                object : View.OnAttachStateChangeListener {
                    override fun onViewAttachedToWindow(v: View) {
                        ViewCompat.requestApplyInsets(v)
                    }

                    override fun onViewDetachedFromWindow(v: View) = Unit
                }
            )

            setContent {
                val settings by preferences.settings.collectAsState()
                val isPrivate by coordinator.privateMode.collectAsState()
                val voiceState by voiceUiState.collectAsState()
                val bottomInsetPx by navBarBottomPx

                ZhuyinV2Theme(themeMode = settings.themeMode) {
                    ZhuyinKeyboardRoot(
                        layout = settings.layout,
                        hitboxInsetPercent = settings.hitboxInsetPercent,
                        keyboardHeightDp = settings.keyboardHeightDp,
                        extraBottomMarginDp = settings.extraBottomMarginDp,
                        hapticEnabled = settings.hapticEnabled,
                        swipeEnglishDigitsEnabled = settings.swipeEnglishDigitsEnabled,
                        swipeTypingEnabled = settings.swipeTypingEnabled,
                        glideTrailEnabled = settings.glideTrailEnabled,
                        voiceUiState = voiceState,
                        onMicTap = {
                            voiceController.onMicTap(
                                isPrivateField = coordinator.privateMode.value,
                            )
                        },
                        palmTouchTracker = palmTouchTracker,
                        touchCalibrator = touchCalibrator,
                        candidateBarStateFlow = coordinator.candidateBarState,
                        keycapVisualStateFlow = coordinator.keycapVisualState,
                        isPrivateMode = isPrivate,
                        navBarBottomPx = bottomInsetPx,
                        onFuzzyKey = { keyChar ->
                            coordinator.pushFuzzyKey(keyChar) { updated ->
                                syncComposingOnMain(updated)
                            }
                        },
                        onExactSymbol = { symId ->
                            coordinator.pushExactSymbol(symId) { updated ->
                                syncComposingOnMain(updated)
                            }
                        },
                        onSpatial41Key = { symIds, logProbsMilli, count ->
                            coordinator.pushSpatial41(symIds, logProbsMilli, count) { updated ->
                                syncComposingOnMain(updated)
                            }
                        },
                        onSpatialKey = { keyBytes, logProbsMilli, count ->
                            coordinator.pushSpatialKey(keyBytes, logProbsMilli, count) { updated ->
                                syncComposingOnMain(updated)
                            }
                        },
                        onPushTone = { toneId ->
                            if (coordinator.snapshot.value.tokenCount > 0) {
                                coordinator.pushTone(toneId) { updated ->
                                    syncComposingOnMain(updated)
                                }
                            } else {
                                val toneChar = when (toneId) {
                                    2 -> "ˊ"
                                    3 -> "ˇ"
                                    4 -> "ˋ"
                                    5 -> "˙"
                                    else -> " "
                                }
                                commitDirectRaw(toneChar)
                            }
                        },
                        onGlideTone = { toneId ->
                            // Queued unconditionally: a glide burst's tone
                            // must apply to the syllable just queued, even
                            // if the snapshot has not caught up yet.
                            coordinator.pushTone(toneId) { updated ->
                                syncComposingOnMain(updated)
                            }
                        },
                        onCycleTone = {
                            if (coordinator.snapshot.value.tokenCount > 0) {
                                coordinator.cycleTone { updated ->
                                    syncComposingOnMain(updated)
                                }
                            } else {
                                commitDirectRaw(" ")
                            }
                        },
                        onLockHeadSyllable = { syllableId, endToken ->
                            coordinator.lockHeadSyllable(syllableId, endToken) { updated ->
                                syncComposingOnMain(updated)
                            }
                        },
                        onToggle41KeyMode = {
                            val current = coordinator.snapshot.value
                            if (current.tokenCount > 0) {
                                resetComposingShadow()
                                SafeInputConnection.clearComposing(currentInputConnection)
                            }
                            val nextLayout = preferences.toggle41KeyMode()
                            coordinator.setLayout(nextLayout) { updated ->
                                syncComposingOnMain(updated)
                            }
                        },
                        onCandidateClick = { candidate ->
                            commitController.onCandidateSelected(candidate)
                        },
                        onExpandCandidates = {
                            coordinator.expandCandidates()
                        },
                        onForgetCandidate = { text ->
                            coordinator.forgetCandidate(text) { updated ->
                                syncComposingOnMain(updated)
                            }
                        },
                        onSegmentTap = { seg ->
                            val cur = coordinator.snapshot.value
                            if (cur.focusStart == seg.startToken && cur.focusEnd == seg.endToken) {
                                coordinator.clearFocusSpan()
                            } else {
                                coordinator.setFocusSpan(seg.startToken, seg.endToken)
                            }
                        },
                        onClearFocusSpan = {
                            coordinator.clearFocusSpan()
                        },
                        onBackspace = {
                            if (coordinator.snapshot.value.tokenCount > 0) {
                                coordinator.backspace { updated ->
                                    syncComposingOnMain(updated)
                                }
                            } else {
                                SafeInputConnection.deleteBackwardWhenNotComposing(
                                    currentInputConnection
                                )
                                if (pendingRawHistory.isNotEmpty()) {
                                    pendingRawHistory.deleteCharAt(pendingRawHistory.length - 1)
                                }
                                if (leftContextMirror.onDeletedBackward(1, System.currentTimeMillis())) {
                                    coordinator.revertRecentCommit()
                                }
                                pushMirroredLeftContextIfAllowed()
                            }
                        },
                        onBackspaceSwipeClear = {
                            if (coordinator.snapshot.value.tokenCount > 0) {
                                resetComposingShadow()
                                SafeInputConnection.setComposing(currentInputConnection, "")
                                coordinator.clear()
                            } else {
                                SafeInputConnection.deleteWordBackwardWhenNotComposing(
                                    currentInputConnection
                                )
                                if (leftContextMirror.onDeletedBackward(4, System.currentTimeMillis())) {
                                    coordinator.revertRecentCommit()
                                }
                                pushMirroredLeftContextIfAllowed()
                            }
                        },
                        onClearComposing = {
                            resetComposingShadow()
                            SafeInputConnection.setComposing(currentInputConnection, "")
                            coordinator.clear()
                        },
                        onCommitPrimaryOrSpace = {
                            val current = coordinator.snapshot.value
                            val top = current.candidates.firstOrNull()
                            when {
                                current.tokenCount > 0 && top != null ->
                                    commitController.onCandidateSelected(top)
                                // Composing but nothing decodable yet (e.g.
                                // mid-retype): space must not leak into the
                                // editor or auto-commit the raw reading.
                                current.tokenCount > 0 -> Unit
                                else -> commitDirectRaw(" ")
                            }
                        },
                        onCursorMove = { delta ->
                            if (coordinator.snapshot.value.tokenCount == 0) {
                                SafeInputConnection.moveCursor(currentInputConnection, delta)
                                leftContextMirror.onCursorMoved(delta)
                            }
                        },
                        onEnter = {
                            val current = coordinator.snapshot.value
                            val top = current.candidates.firstOrNull()
                            if (current.tokenCount > 0 && top != null) {
                                commitController.onCandidateSelected(top)
                            } else if (current.tokenCount > 0) {
                                // No candidate (mid-retype): Enter commits
                                // the composing preview as-is, explicitly.
                                commitController.onCommitComposingAsIs()
                            } else {
                                SafeInputConnection.performEnterOrAction(
                                    currentInputConnection,
                                    currentInputEditorInfo,
                                )
                                leftContextMirror.onCommitted(
                                    "\n",
                                    System.currentTimeMillis(),
                                    isCandidateCommit = false,
                                )
                                pushMirroredLeftContextIfAllowed()
                            }
                        },
                        onCommitRawSymbol = { rawText ->
                            if (coordinator.snapshot.value.tokenCount > 0) {
                                commitController.onCommitPrimaryAndRawSymbol(rawText)
                            } else {
                                commitDirectRaw(rawText)
                            }
                        },
                        clipboardTextProvider = { readClipboardText() },
                        historyProvider = { historyStore.snapshot() },
                        historyEnabled = settings.inputHistoryEnabled,
                        onClearHistory = {
                            historyStore.clear()
                            pendingRawHistory.setLength(0)
                        },
                        onCopyToClipboard = { text -> writeClipboardText(text) },
                        onClearClipboard = { writeClipboardText("") },
                        onPasteText = { text ->
                            // Paste commits without re-recording into history.
                            if (coordinator.snapshot.value.tokenCount > 0) {
                                resetComposingShadow()
                                SafeInputConnection.clearComposing(currentInputConnection)
                                coordinator.clear()
                            }
                            if (SafeInputConnection.commitText(currentInputConnection, text)) {
                                leftContextMirror.onCommitted(
                                    text,
                                    System.currentTimeMillis(),
                                    isCandidateCommit = false,
                                )
                                pushMirroredLeftContextIfAllowed()
                            }
                        },
                    )
                }
            }
        }
        rootComposeView = composeView
        return composeView
    }

    override fun onStartInput(attribute: EditorInfo?, restarting: Boolean) {
        super.onStartInput(attribute, restarting)
        if (!::coordinator.isInitialized) return
        val isPrivate = SafeInputConnection.isPrivateEditor(attribute)
        coordinator.setPrivateMode(isPrivate)
        if (isPrivate) voiceController.stop()
        if (isPrivate) {
            leftContextMirror.clear()
            coordinator.setLeftContext("")
        } else {
            seedLeftContextMirror(attribute)
        }
    }

    override fun onStartInputView(info: EditorInfo?, restarting: Boolean) {
        super.onStartInputView(info, restarting)
        val imeWindow = window?.window
        configureEdgeToEdgeWindow(imeWindow)
        lifecycleOwner.attachToDecorView(imeWindow?.decorView)
        lifecycleOwner.onStartInputView()
        rootComposeView?.let { view ->
            ViewCompat.getRootWindowInsets(view)?.let { insets ->
                val navBottom = insets.getInsets(WindowInsetsCompat.Type.navigationBars()).bottom
                val cutoutBottom = insets.getInsets(WindowInsetsCompat.Type.displayCutout()).bottom
                navBarBottomPx.intValue = maxOf(navBottom, cutoutBottom)
            }
            ViewCompat.requestApplyInsets(view)
        }
        preferences.refresh()
        val settings = preferences.settings.value

        // If user imported personal lexicon or reset touch calibration in Settings, reload off main thread.
        if (settings.maintenanceRevision != lastMaintenanceRevision) {
            lastMaintenanceRevision = settings.maintenanceRevision
            coordinator.reloadPersonalLexiconAsync(personalLexiconFile)
            maintenanceScope.launch { historyStore.load() }
            maintenanceScope.launch {
                if (touchCalibrationFile.exists()) {
                    touchCalibrator.loadFromFile(touchCalibrationFile)
                } else {
                    touchCalibrator.reset()
                }
            }
        }

        resetComposingShadow()
        val isPrivate = SafeInputConnection.isPrivateEditor(info)
        coordinator.setPrivateMode(isPrivate)
        coordinator.setLayout(settings.layout)
        coordinator.clear()

        if (!isPrivate) {
            seedLeftContextMirror(info)
        } else {
            leftContextMirror.clear()
            coordinator.setLeftContext("")
        }
    }

    override fun onUpdateSelection(
        oldSelStart: Int,
        oldSelEnd: Int,
        newSelStart: Int,
        newSelEnd: Int,
        candidatesStart: Int,
        candidatesEnd: Int,
    ) {
        super.onUpdateSelection(
            oldSelStart,
            oldSelEnd,
            newSelStart,
            newSelEnd,
            candidatesStart,
            candidatesEnd,
        )
        if (!::coordinator.isInitialized || coordinator.privateMode.value) return
        if (leftContextMirror.shouldResyncOnSelection(newSelStart, newSelEnd, candidatesStart, candidatesEnd)) {
            val ic = currentInputConnection ?: return
            // Asynchronous out-of-band resync off the main UI frame when user manually jumped cursor.
            maintenanceScope.launch {
                val before = SafeInputConnection.readLeftContext(ic, LeftContextMirror.MAX_CONTEXT_CHARS)
                mainHandler.post {
                    if (!coordinator.privateMode.value) {
                        leftContextMirror.applyAsyncResync(before, newSelStart, newSelEnd)
                        coordinator.setLeftContext(leftContextMirror.currentContext())
                    }
                }
            }
        }
    }

    override fun onFinishInputView(finishingInput: Boolean) {
        super.onFinishInputView(finishingInput)
        voiceController.stop()
        // Never auto-commit an unselected composition when the keyboard closes.
        resetComposingShadow()
        SafeInputConnection.clearComposing(currentInputConnection)
        flushPendingRawHistory()
        coordinator.clear()
        // Flush personal lexicon and spatial calibration strictly off the hot path on Dispatchers.IO.
        if (!coordinator.privateMode.value) {
            coordinator.flushPersonalLexiconAsync(personalLexiconFile)
            maintenanceScope.launch {
                touchCalibrator.flushToFileIfDirty(touchCalibrationFile)
            }
        }
        lifecycleOwner.onFinishInputView()
    }

    override fun onDestroy() {
        voiceController.destroy()
        rootComposeView?.let { ViewCompat.setOnApplyWindowInsetsListener(it, null) }
        rootComposeView = null
        lifecycleOwner.onDestroy()
        maintenanceScope.cancel()
        if (::preferences.isInitialized) {
            preferences.release()
        }
        if (::coordinator.isInitialized) {
            coordinator.close()
        }
        super.onDestroy()
    }

    /**
     * Final on-device voice result: commit any pending composition's top
     * candidate first, then the recognised text as one segment. Never
     * reached in private fields (mic is disabled there by the guard).
     */
    private fun commitVoiceText(text: String) {
        if (coordinator.privateMode.value || text.isBlank()) return
        if (coordinator.snapshot.value.tokenCount > 0) {
            commitController.onCommitPrimaryAndRawSymbol(text)
        } else {
            commitDirectRaw(text)
        }
    }

    private fun commitDirectRaw(text: String) {
        if (SafeInputConnection.commitText(currentInputConnection, text)) {
            leftContextMirror.onCommitted(text, System.currentTimeMillis(), isCandidateCommit = false)
            recordRawTyped(text)
            pushMirroredLeftContextIfAllowed()
        }
    }

    /**
     * Zero-IPC initial seeding using `EditorInfoCompat.getInitialTextBeforeCursor`.
     * Only falls back to an off-frame async read when legacy editors omit initial text.
     */
    private fun seedLeftContextMirror(info: EditorInfo?) {
        val selStart = info?.initialSelStart ?: -1
        val selEnd = info?.initialSelEnd ?: -1
        val initial = SafeInputConnection.readInitialLeftContext(
            info,
            LeftContextMirror.MAX_CONTEXT_CHARS,
        )
        if (initial != null) {
            leftContextMirror.resetFromInitial(initial, selStart, selEnd)
            coordinator.setLeftContext(leftContextMirror.currentContext())
        } else {
            leftContextMirror.resetFromInitial(null, selStart, selEnd)
            val ic = currentInputConnection
            if (ic != null) {
                maintenanceScope.launch {
                    val before = SafeInputConnection.readLeftContext(
                        ic,
                        LeftContextMirror.MAX_CONTEXT_CHARS,
                    )
                    mainHandler.post {
                        if (!coordinator.privateMode.value) {
                            leftContextMirror.applyAsyncResync(before, selStart, selEnd)
                            coordinator.setLeftContext(leftContextMirror.currentContext())
                        }
                    }
                }
            } else {
                coordinator.setLeftContext("")
            }
        }
    }

    private fun historyRecordingAllowed(): Boolean =
        ::historyStore.isInitialized &&
            ::preferences.isInitialized &&
            preferences.settings.value.inputHistoryEnabled &&
            !coordinator.privateMode.value

    /** Candidate / phrase commits: one history entry per committed segment. */
    private fun recordCommittedSegment(text: String) {
        if (!historyRecordingAllowed()) return
        flushPendingRawHistory()
        val segment = text.trim().trimEnd { it.toString() in HISTORY_BOUNDARY_PUNCT }
        if (segment.isNotEmpty() && historyStore.record(segment)) {
            maintenanceScope.launch { historyStore.persist() }
        }
    }

    /**
     * Raw typing (English, digits, punctuation, emoji): buffer letter/digit
     * runs and flush at word boundaries so history holds words, not keystrokes.
     * CJK/emoji commits flush immediately as their own entry.
     */
    private fun recordRawTyped(text: String) {
        if (!historyRecordingAllowed()) {
            pendingRawHistory.setLength(0)
            return
        }
        val isWordChar = text.length == 1 && (text[0].isLetterOrDigit() || text[0] == '\'' || text[0] == '-')
        when {
            isWordChar && text[0].code < 128 -> pendingRawHistory.append(text)
            text.isBlank() || text in HISTORY_BOUNDARY_PUNCT -> flushPendingRawHistory()
            else -> {
                flushPendingRawHistory()
                if (historyStore.record(text)) {
                    maintenanceScope.launch { historyStore.persist() }
                }
            }
        }
    }

    private fun flushPendingRawHistory() {
        if (pendingRawHistory.isEmpty()) return
        val word = pendingRawHistory.toString()
        pendingRawHistory.setLength(0)
        if (historyRecordingAllowed() && historyStore.record(word)) {
            maintenanceScope.launch { historyStore.persist() }
        }
    }

    private fun readClipboardText(): String? {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return null
        val clip = runCatching { cm.primaryClip }.getOrNull() ?: return null
        if (clip.itemCount == 0) return null
        return clip.getItemAt(0)?.coerceToText(this)?.toString()?.takeIf { it.isNotEmpty() }
    }

    private fun writeClipboardText(text: String) {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
        runCatching { cm.setPrimaryClip(ClipData.newPlainText("ZhuyinV2", text)) }
    }

    private fun configureEdgeToEdgeWindow(win: Window?) {
        win?.let {
            WindowCompat.setDecorFitsSystemWindows(it, false)
        }
    }

    /** Zero-IPC left-context update pushed from our local shadow mirror to the Rust core. */
    private fun pushMirroredLeftContextIfAllowed() {
        if (!coordinator.privateMode.value) {
            coordinator.setLeftContext(leftContextMirror.currentContext())
        }
    }

    companion object {
        private val HISTORY_BOUNDARY_PUNCT = setOf(
            "，", "。", "？", "！", "、", "：", "；", "…", ",", ".", "?", "!", ":", ";",
        )
    }

    private fun resetComposingShadow() {
        pendingComposingPreview.set(null)
        composingFlushScheduled.set(false)
        mainHandler.removeCallbacks(composingFlushRunnable)
        lastSentComposingPreview = null
    }

    /**
     * Phase 3B lock-free coalesced & deduplicated composing sync:
     * Overwrites the latest preview atomically and schedules at most ONE reusable Runnable on
     * mainHandler per frame — zero Runnable allocations and at most 1 Binder IPC per UI frame.
     */
    private fun syncComposingOnMain(snapshot: DecodeSnapshot) {
        pendingComposingPreview.set(CandidateCommitController.previewForSnapshot(snapshot))
        if (composingFlushScheduled.compareAndSet(false, true)) {
            mainHandler.post(composingFlushRunnable)
        }
    }
}
