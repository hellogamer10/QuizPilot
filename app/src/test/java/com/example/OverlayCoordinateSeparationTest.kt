package com.example

import android.content.Context
import android.graphics.Rect
import android.graphics.RectF
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.activity.ComponentActivity
import androidx.test.core.app.ApplicationProvider
import com.example.math.MathEngine
import com.example.math.MathSolveResult
import com.example.scanner.CoordinateDiagnosticsState
import com.example.scanner.FloatingOverlayController
import com.example.scanner.OcrBoxedText
import com.example.scanner.OverlayBoundsSnapshot
import com.example.scanner.OverlayPositionStore
import com.example.scanner.ScannerStatus
import com.example.scanner.ScannerUiSnapshot
import com.example.scanner.ScreenAnalysisController
import com.example.scanner.ScreenMetricsSnapshot
import com.example.scanner.SelectionController
import com.example.scanner.SelectionMode
import com.example.scanner.SelectionZoneManager
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class OverlayCoordinateSeparationTest {

    private lateinit var context: Context
    private lateinit var hostActivity: ComponentActivity
    private lateinit var hostParent: ViewGroup
    private val analysisController = ScreenAnalysisController()

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        SelectionController.attach(context)
        OverlayPositionStore.attach(context)
        SelectionZoneManager.resetForTest()
        CoordinateDiagnosticsState.resetForTest()
        hostActivity = Robolectric.buildActivity(ComponentActivity::class.java).setup().get()
        hostParent = hostActivity.findViewById(android.R.id.content)
    }

    @After
    fun tearDown() {
        SelectionZoneManager.resetForTest()
        CoordinateDiagnosticsState.resetForTest()
    }

    private data class Harness(
        val controller: FloatingOverlayController,
        val root: ViewGroup,
        val lp: android.view.WindowManager.LayoutParams,
        val scanCount: AtomicInteger,
        val pauseCount: AtomicInteger,
        val modeCount: AtomicInteger,
        val qaAreaCount: AtomicInteger,
        val aaAreaCount: AtomicInteger,
        val closeCount: AtomicInteger
    )

    private fun createHarness(screenW: Int = 1080, screenH: Int = 2400): Harness {
        val scanCount = AtomicInteger(0)
        val pauseCount = AtomicInteger(0)
        val modeCount = AtomicInteger(0)
        val qaAreaCount = AtomicInteger(0)
        val aaAreaCount = AtomicInteger(0)
        val closeCount = AtomicInteger(0)

        val controller = FloatingOverlayController(
            context = context,
            onScanNow = { scanCount.incrementAndGet() },
            onTogglePause = { pauseCount.incrementAndGet() },
            onToggleOnlineOffline = { modeCount.incrementAndGet() },
            onQuestionAreaPressed = { qaAreaCount.incrementAndGet() },
            onAnswerAreaPressed = { aaAreaCount.incrementAndGet() },
            onCloseOverlay = { closeCount.incrementAndGet() }
        )
        val (root, lp) = controller.buildOverlayViewTree()
        hostParent.addView(
            root,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT
            )
        )
        measureAndLayout(root, lp.x, lp.y, screenW, screenH)
        return Harness(controller, root, lp, scanCount, pauseCount, modeCount, qaAreaCount, aaAreaCount, closeCount)
    }

    private fun measureAndLayout(root: ViewGroup, x: Int, y: Int, screenW: Int, screenH: Int) {
        root.measure(
            View.MeasureSpec.makeMeasureSpec(screenW, View.MeasureSpec.AT_MOST),
            View.MeasureSpec.makeMeasureSpec(screenH, View.MeasureSpec.AT_MOST)
        )
        val w = root.measuredWidth.coerceAtLeast(48)
        val h = root.measuredHeight.coerceAtLeast(96)
        root.layout(x, y, x + w, y + h)
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun moveOverlay(harness: Harness, x: Int, y: Int, screenW: Int = 1080, screenH: Int = 2400) {
        harness.lp.x = x
        harness.lp.y = y
        harness.root.offsetLeftAndRight(x - harness.root.left)
        harness.root.offsetTopAndBottom(y - harness.root.top)
        OverlayPositionStore.savePosition(x, y)
        measureAndLayout(harness.root, x, y, screenW, screenH)
    }

    private fun childCenterInRoot(root: ViewGroup, target: View): Pair<Float, Float> {
        val r = Rect()
        target.getDrawingRect(r)
        root.offsetDescendantRectToMyCoords(target, r)
        return r.exactCenterX() to r.exactCenterY()
    }

    private fun dispatchTap(root: ViewGroup, target: View, downTimeMs: Long, upOffsetMs: Long = 35L) {
        val (lx, ly) = childCenterInRoot(root, target)
        val down = MotionEvent.obtain(downTimeMs, downTimeMs, MotionEvent.ACTION_DOWN, lx, ly, 0)
        val up = MotionEvent.obtain(downTimeMs, downTimeMs + upOffsetMs, MotionEvent.ACTION_UP, lx, ly, 0)
        root.dispatchTouchEvent(down)
        root.dispatchTouchEvent(up)
        down.recycle()
        up.recycle()
        shadowOf(Looper.getMainLooper()).idle()
    }

    @Test
    fun `100 valid tap attempts per button execute 100 of 100 across independent overlay positions`() {
        val screenW = 1080
        val screenH = 2400
        // Selection locked in middle-lower band [120, 1000 - 960, 1750]
        val zone = SelectionController.setSelectionFromScreenRect(
            rect = RectF(120f, 1000f, 960f, 1750f),
            screenWidth = screenW,
            screenHeight = screenH,
            mode = SelectionMode.PERMANENT
        )!!
        val harness = createHarness(screenW, screenH)

        // Mix of inside, completely outside, above, below, left, and right positions relative to selection.
        val positions = listOf(
            20 to 40,       // completely outside & above
            160 to 1120,    // inside
            20 to 1920,     // completely outside & below
            0 to 1150,      // left edge outside
            520 to 1200,    // right side
            10 to 80,       // top-left corner outside
            300 to 2100,    // bottom outside
            40 to 600,      // upper-mid outside
            220 to 1820,    // just below selection
            80 to 240       // top band outside
        )

        var t = 10_000L
        val scanBtn = harness.controller.scanButtonView!!
        val pauseBtn = harness.controller.pauseButtonView!!
        val modeBtn = harness.controller.modeToggleButton!!
        val qaBtn = harness.controller.qaButtonView!!
        val aaBtn = harness.controller.aaButtonView!!
        val closeBtn = harness.controller.closeButtonView!!

        for (i in 0 until 100) {
            val (px, py) = positions[i % positions.size]
            moveOverlay(harness, px, py, screenW, screenH)
            dispatchTap(harness.root, scanBtn, t); t += 120L
            dispatchTap(harness.root, pauseBtn, t); t += 120L
            dispatchTap(harness.root, modeBtn, t); t += 120L
            dispatchTap(harness.root, qaBtn, t); t += 120L
            dispatchTap(harness.root, aaBtn, t); t += 120L
            dispatchTap(harness.root, closeBtn, t); t += 120L
        }

        // Verify selection rectangle NEVER moved when overlay moved 100 times!
        val zoneAfter = SelectionController.getCurrentZone()!!
        assertEquals(zone.leftRatio, zoneAfter.leftRatio, 0.0001f)
        assertEquals(zone.topRatio, zoneAfter.topRatio, 0.0001f)
        assertEquals(zone.rightRatio, zoneAfter.rightRatio, 0.0001f)
        assertEquals(zone.bottomRatio, zoneAfter.bottomRatio, 0.0001f)

        println(
            "100-tap verification results: " +
                "scan=${harness.scanCount.get()}/100, " +
                "pause=${harness.pauseCount.get()}/100, " +
                "mode=${harness.modeCount.get()}/100, " +
                "qa=${harness.qaAreaCount.get()}/100, " +
                "aa=${harness.aaAreaCount.get()}/100, " +
                "close=${harness.closeCount.get()}/100"
        )

        assertEquals(100, harness.scanCount.get())
        assertEquals(100, harness.pauseCount.get())
        assertEquals(100, harness.modeCount.get())
        assertEquals(100, harness.qaAreaCount.get())
        assertEquals(100, harness.aaAreaCount.get())
        assertEquals(100, harness.closeCount.get())
    }

    @Test
    fun `all 6 relative overlay positions work independently of selection rectangle`() {
        val screenW = 1080
        val screenH = 2400
        // Centered selection box so overlay can be placed inside, outside, above, below, left, right.
        SelectionController.setSelectionFromScreenRect(
            rect = RectF(320f, 800f, 760f, 1400f),
            screenWidth = screenW,
            screenHeight = screenH,
            mode = SelectionMode.PERMANENT
        )
        val selRect = SelectionController.snapshot(ScreenMetricsSnapshot(screenW, screenH)).screenRect!!
        val harness = createHarness(screenW, screenH)
        val scanBtn = harness.controller.scanButtonView!!

        val scenarios = listOf(
            "inside" to (350 to 900),
            "completely_outside" to (20 to 1800),
            "above" to (120 to 100),
            "below" to (120 to 1700),
            "left" to (0 to 950),
            "right" to (780 to 950)
        )

        var t = 50_000L
        scenarios.forEachIndexed { idx, (label, pos) ->
            moveOverlay(harness, pos.first, pos.second, screenW, screenH)
            val before = harness.scanCount.get()
            dispatchTap(harness.root, scanBtn, t)
            t += 500L
            assertEquals("Tap failed when overlay positioned $label at $pos", before + 1, harness.scanCount.get())

            // For non-overlapping positions, verify diagnostics explicitly classifies them as separate
            val ovRect = Rect(harness.root.left, harness.root.top, harness.root.right, harness.root.bottom)
            if (label == "above" || label == "below" || label == "completely_outside") {
                assertFalse("Expected $label overlay $ovRect not to intersect $selRect", Rect.intersects(ovRect, selRect))
            }
        }
        assertEquals(scenarios.size, harness.scanCount.get())
    }

    @Test
    fun `idle intervals 0_5s 1s 2s 2_1s 5s 10s and 30s never break clicking`() {
        val harness = createHarness()
        val scanBtn = harness.controller.scanButtonView!!
        val pauseBtn = harness.controller.pauseButtonView!!
        val intervalsMs = listOf(500L, 1_000L, 2_000L, 2_100L, 5_000L, 10_000L, 30_000L)

        var t = 1_000L
        intervalsMs.forEachIndexed { idx, waitMs ->
            t += waitMs
            val sb = harness.scanCount.get()
            val pb = harness.pauseCount.get()
            dispatchTap(harness.root, scanBtn, t)
            dispatchTap(harness.root, pauseBtn, t + 100L)
            assertEquals("Scan tap failed after idle ${waitMs}ms (step $idx)", sb + 1, harness.scanCount.get())
            assertEquals("Pause tap failed after idle ${waitMs}ms (step $idx)", pb + 1, harness.pauseCount.get())
        }
    }

    @Test
    fun `dragging versus tapping keeps overlay and selection strictly decoupled`() {
        val screenW = 1080
        val screenH = 2400
        val initialZone = SelectionController.setSelectionFromScreenRect(
            rect = RectF(100f, 900f, 980f, 1600f),
            screenWidth = screenW,
            screenHeight = screenH,
            mode = SelectionMode.PERMANENT
        )!!
        val harness = createHarness(screenW, screenH)
        val scanBtn = harness.controller.scanButtonView!!

        // Drag from handle well beyond touch slop -> must NOT trigger scan click, must move overlay only.
        val downT = 20_000L
        val down = MotionEvent.obtain(downT, downT, MotionEvent.ACTION_DOWN, 20f, 20f, 0)
        val move = MotionEvent.obtain(downT, downT + 40L, MotionEvent.ACTION_MOVE, 240f, 380f, 0)
        val up = MotionEvent.obtain(downT, downT + 80L, MotionEvent.ACTION_UP, 240f, 380f, 0)
        harness.root.dispatchTouchEvent(down)
        harness.root.dispatchTouchEvent(move)
        harness.root.dispatchTouchEvent(up)
        down.recycle(); move.recycle(); up.recycle()
        shadowOf(Looper.getMainLooper()).idle()

        assertEquals(0, harness.scanCount.get())
        assertEquals(initialZone.leftRatio, SelectionController.getCurrentZone()!!.leftRatio, 0.0001f)
        assertEquals(initialZone.topRatio, SelectionController.getCurrentZone()!!.topRatio, 0.0001f)

        // Immediately tap Scan -> MUST fire 1/1.
        dispatchTap(harness.root, scanBtn, downT + 200L)
        assertEquals(1, harness.scanCount.get())

        // Now move selection repeatedly -> overlay position MUST NOT move!
        val ovXBefore = harness.lp.x
        val ovYBefore = harness.lp.y
        SelectionController.updateSelectionRect(RectF(50f, 200f, 500f, 700f), screenW, screenH)
        SelectionController.updateSelectionRect(RectF(400f, 1200f, 1000f, 2100f), screenW, screenH)
        assertEquals(ovXBefore, harness.lp.x)
        assertEquals(ovYBefore, harness.lp.y)
    }

    @Test
    fun `status text recomposition and repeated updates while overlay is open do not shift button hitboxes`() {
        val harness = createHarness()
        val scanBtn = harness.controller.scanButtonView!!
        val beforeLeft = scanBtn.left
        val beforeRight = scanBtn.right

        val statuses = listOf(
            ScannerUiSnapshot(status = ScannerStatus.READY),
            ScannerUiSnapshot(status = ScannerStatus.RECOGNISING),
            ScannerUiSnapshot(status = ScannerStatus.SCANNING, lastSelectedAnswer = "B9"),
            ScannerUiSnapshot(status = ScannerStatus.SOLVING),
            ScannerUiSnapshot(status = ScannerStatus.NO_QUESTION_DETECTED, statusDetail = SelectionZoneManager.ANSWER_NOT_HERE_MESSAGE),
            ScannerUiSnapshot(status = ScannerStatus.PAUSED, isPaused = true)
        )

        var t = 30_000L
        statuses.forEach { snap ->
            harness.controller.updateState(snap)
            measureAndLayout(harness.root, harness.lp.x, harness.lp.y, 1080, 2400)
            assertEquals("Scan button left shifted for status ${snap.status}", beforeLeft, scanBtn.left)
            assertEquals("Scan button right shifted for status ${snap.status}", beforeRight, scanBtn.right)
            val before = harness.scanCount.get()
            dispatchTap(harness.root, scanBtn, t)
            t += 150L
            assertEquals(before + 1, harness.scanCount.get())
        }
    }

    @Test
    fun `orientation and density changes preserve normalized selection bounds and authoritative answer coordinates`() {
        // Draw selection on portrait 1080x2400 (density 3.0)
        SelectionController.setSelectionFromScreenRect(
            rect = RectF(108f, 960f, 972f, 1680f),
            screenWidth = 1080,
            screenHeight = 2400,
            mode = SelectionMode.PERMANENT
        )
        val portraitZone = SelectionController.getCurrentZone()!!
        assertEquals(0.10f, portraitZone.leftRatio, 0.002f)
        assertEquals(0.40f, portraitZone.topRatio, 0.002f)

        // Simulate landscape 2400x1080 (different orientation & density 2.0)
        val landscapeMetrics = ScreenMetricsSnapshot(
            rawWidthPx = 2400,
            rawHeightPx = 1080,
            captureWidthPx = 1280,
            captureHeightPx = 576,
            density = 2.0f,
            densityDpi = 320
        )
        val snap = SelectionController.snapshot(landscapeMetrics)
        assertEquals(240, snap.screenRect?.left)
        assertEquals(432, snap.screenRect?.top)

        // Verify ScreenAnalysisController produces identical answer screen coordinates regardless of where overlay sits!
        val sol = MathEngine.solve("7 * 8") as MathSolveResult.Success
        val tokens = listOf(
            OcrBoxedText(text = "56", boundingBox = Rect(600, 320, 680, 360), isStandaloneElement = true, parentLineText = "56")
        )
        val targetWithOverlayTop = analysisController.resolveAnswerTarget(
            solution = sol,
            questionBoxInBitmap = Rect(200, 100, 800, 180),
            tokens = tokens,
            bitmapWidth = 1280,
            bitmapHeight = 576,
            metrics = landscapeMetrics,
            overlayBounds = OverlayBoundsSnapshot(visibleRectsScreen = listOf(Rect(0, 0, 400, 80)), isVisible = true)
        )
        val targetWithOverlayBottom = analysisController.resolveAnswerTarget(
            solution = sol,
            questionBoxInBitmap = Rect(200, 100, 800, 180),
            tokens = tokens,
            bitmapWidth = 1280,
            bitmapHeight = 576,
            metrics = landscapeMetrics,
            overlayBounds = OverlayBoundsSnapshot(visibleRectsScreen = listOf(Rect(1800, 960, 2380, 1060)), isVisible = true)
        )
        assertNotNull(targetWithOverlayTop)
        assertNotNull(targetWithOverlayBottom)
        assertEquals(targetWithOverlayTop!!.screenX, targetWithOverlayBottom!!.screenX, 0.01f)
        assertEquals(targetWithOverlayTop.screenY, targetWithOverlayBottom.screenY, 0.01f)
    }

    @Test
    fun `temporary selection resets on new question and permanent selection persists across restarts`() {
        SelectionController.setSelectionFromScreenRect(
            rect = RectF(100f, 800f, 900f, 1500f),
            screenWidth = 1080,
            screenHeight = 2400,
            mode = SelectionMode.TEMPORARY,
            ownerQuestionFingerprint = "q_1"
        )
        assertFalse(SelectionController.onQuestionFingerprintDetected("q_1"))
        assertNotNull(SelectionController.getCurrentZone())
        assertTrue(SelectionController.onQuestionFingerprintDetected("q_2"))
        assertNull(SelectionController.getCurrentZone())

        // Permanent survives question changes and persists independently from overlay position
        SelectionController.setSelectionFromScreenRect(
            rect = RectF(120f, 900f, 960f, 1700f),
            screenWidth = 1080,
            screenHeight = 2400,
            mode = SelectionMode.PERMANENT
        )
        assertFalse(SelectionController.onQuestionFingerprintDetected("q_3"))
        assertFalse(SelectionController.onQuestionFingerprintDetected("q_4"))
        OverlayPositionStore.savePosition(50, 100)
        assertEquals(SelectionMode.PERMANENT, SelectionController.getCurrentZone()!!.mode)
        assertEquals(50, OverlayPositionStore.getCurrent().lastX)
        assertEquals(100, OverlayPositionStore.getCurrent().lastY)
    }

    @Test
    fun `coordinate diagnostics mode reports separate rects and click callbacks without interfering`() {
        CoordinateDiagnosticsState.setEnabled(true)
        SelectionController.setSelectionFromScreenRect(
            rect = RectF(100f, 1100f, 980f, 1800f),
            screenWidth = 1080,
            screenHeight = 2400,
            mode = SelectionMode.PERMANENT
        )
        val harness = createHarness(1080, 2400)
        moveOverlay(harness, 20, 60, 1080, 2400)
        CoordinateDiagnosticsState.updateOverlayBounds(
            OverlayBoundsSnapshot(
                rootBoundsScreen = Rect(20, 60, 520, 160),
                visibleRectsScreen = listOf(Rect(20, 60, 520, 160)),
                isVisible = true
            )
        )
        SelectionController.snapshot(ScreenMetricsSnapshot(1080, 2400, 720, 1600, 3.0f, 480))

        dispatchTap(harness.root, harness.controller.scanButtonView!!, SystemClock.uptimeMillis() + 500L)
        assertEquals(1, harness.scanCount.get())

        val diag = CoordinateDiagnosticsState.state.value
        assertTrue(diag.enabled)
        assertTrue(diag.isOverlayOutsideSelection())
        assertEquals("SEPARATE (OK)", diag.relationshipLabel())
        assertTrue(diag.lastTouch.eventReceived)
        assertTrue(diag.lastTouch.callbackExecuted)
        assertEquals("OK", diag.lastTouch.actionResult)
    }
}
