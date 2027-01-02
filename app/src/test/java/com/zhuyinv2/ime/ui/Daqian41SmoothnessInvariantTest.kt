package com.zhuyinv2.ime.ui

import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Regression guards for the 41-key smoothness batch (2027-01-02): the user
 * reported candidate selection on 41-key felt frame-droppy vs other IMEs.
 * Root cause was composition work per keystroke, not decoding (desktop
 * bench: 41 spatial-mix top12 p95 ~1.0ms, same as nine-grid). These source
 * invariants keep the hot path from regressing:
 * 1. Daqian41KeyCap body must not read visual state (dimming flips often
 *    touch 20+ of 41 keys; only the leaf label may recompose).
 * 2. The 41 host must not collectAsState the visual flow, and the action
 *    row lives in its own host so hasTokens flips don't wake the grid.
 * 3. Glide trail + preview bubble share ONE overlay Canvas layer.
 * 4. Expanded candidate pills keep pressed in draw phase with slot-stable
 *    gesture keys, and the tone filter has no ripple.
 */
class Daqian41SmoothnessInvariantTest {

    private fun keyboardUiSource(): String {
        val candidates = listOf(
            File("src/main/java/com/zhuyinv2/ime/ui/ZhuyinKeyboardUi.kt"),
            File("app/src/main/java/com/zhuyinv2/ime/ui/ZhuyinKeyboardUi.kt"),
        )
        val file = candidates.firstOrNull { it.exists() }
        assertNotNull("ZhuyinKeyboardUi.kt not found from ${File(".").absolutePath}", file)
        return file!!.readText()
    }

    private fun functionBody(src: String, signature: String): String {
        val start = src.indexOf(signature)
        assertTrue("missing $signature", start >= 0)
        val rest = src.substring(start)
        val next = rest.indexOf("\n@Composable\nprivate fun ", signature.length)
        return if (next > 0) rest.substring(0, next) else rest
    }

    @Test
    fun keyCapBodyDoesNotReadVisualState() {
        val src = keyboardUiSource()
        val cap = functionBody(src, "private fun Daqian41KeyCap(")
        assertTrue(
            "keycap body must not collectAsState visual flow",
            !cap.contains("collectAsState()"),
        )
        assertTrue(
            "dimming legality belongs to the leaf label",
            cap.contains("Daqian41KeyLabel("),
        )
        val label = functionBody(src, "private fun Daqian41KeyLabel(")
        assertTrue(label.contains("derivedStateOf"))
    }

    @Test
    fun hostDoesNotCollectVisualFlowAndActionRowIsIsolated() {
        val src = keyboardUiSource()
        val host = functionBody(src, "private fun Daqian41KeyboardHost(")
        assertTrue(
            "host must read StateFlow.value at tap time, not collect",
            !host.contains("keycapVisualStateFlow.collectAsState()"),
        )
        assertTrue(host.contains("Daqian41ActionRowHost("))
        assertTrue(
            "hasTokens read belongs to the action-row host",
            !host.contains("hasTokensState(keycapVisualStateFlow)"),
        )
    }

    @Test
    fun singleOverlayCanvasForTrailAndPreview() {
        val src = keyboardUiSource()
        val host = functionBody(src, "private fun Daqian41KeyboardHost(")
        val canvasCount = host.split("Canvas(modifier = Modifier.fillMaxSize())").size - 1
        assertTrue(
            "expected exactly one fillMaxSize overlay Canvas, got $canvasCount",
            canvasCount == 1,
        )
    }

    @Test
    fun expandedPillPressedIsDrawPhaseAndFilterHasNoRipple() {
        val src = keyboardUiSource()
        val pill = functionBody(src, "private fun ExpandedCandidatePill(")
        assertTrue(!pill.contains("var pressed by remember"))
        assertTrue(pill.contains("drawBehind"))
        assertTrue(pill.contains("itemKey = \"exp_pill\""))
        val grid = functionBody(src, "private fun ExpandedCandidateGrid(")
        assertTrue(
            "tone filter / close must not run ripple animation",
            !grid.contains(".clickable"),
        )
    }
}
