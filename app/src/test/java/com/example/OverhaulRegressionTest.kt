package com.example

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import android.graphics.RectF
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.ScrollView
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import com.example.data.HistoryRepository
import com.example.knowledge.ApiUsageTracker
import com.example.knowledge.QuestionFingerprint
import com.example.knowledge.QuizSolverCoordinator
import com.example.knowledge.SubjectClassifier
import com.example.math.MathSolveResult
import com.example.math.ProblemSource
import com.example.math.SubjectCategory
import com.example.scanner.FloatingOverlayController
import com.example.scanner.FrameOcrProcessor
import com.example.scanner.MathOcrValidator
import com.example.scanner.OcrImagePreprocessor
import com.example.scanner.ScannerSessionRepository
import com.example.scanner.ScannerStatus
import com.example.scanner.ScannerUiSnapshot
import com.example.scanner.SelectButtonPressOutcome
import com.example.scanner.SelectionMode
import com.example.scanner.SelectionOverlayView
import com.example.scanner.SelectionZoneManager
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class OverhaulRegressionTest {

    private lateinit var app: Application

    @Before
    fun setUp() {
        app = ApplicationProvider.getApplicationContext()
        SelectionZoneManager.attach(app)
        SelectionZoneManager.resetForTest()
        ApiUsageTracker.attach(app)
        ApiUsageTracker.reset()
    }

    @After
    fun tearDown() {
        SelectionZoneManager.resetForTest()
        ApiUsageTracker.reset()
    }

    private fun layoutOverlay(controller: FloatingOverlayController): View {
        val activity = org.robolectric.Robolectric.buildActivity(androidx.activity.ComponentActivity::class.java)
            .setup()
            .get()
        val host = android.widget.FrameLayout(activity)
        activity.setContentView(host)
        val (root, lp) = controller.buildOverlayViewTree()
        host.addView(root, lp)
        root.measure(
            View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.AT_MOST),
            View.MeasureSpec.makeMeasureSpec(2400, View.MeasureSpec.AT_MOST)
        )
        root.layout(0, 0, root.measuredWidth, root.measuredHeight)
        shadowOf(Looper.getMainLooper()).idle()
        return root
    }

    private fun sendTap(root: View, target: View, downTime: Long) {
        val rect = Rect()
        target.getDrawingRect(rect)
        (root as android.view.ViewGroup).offsetDescendantRectToMyCoords(target, rect)
        val cx = rect.exactCenterX()
        val cy = rect.exactCenterY()
        val down = MotionEvent.obtain(downTime, downTime, MotionEvent.ACTION_DOWN, cx, cy, 0)
        val up = MotionEvent.obtain(downTime, downTime + 45L, MotionEvent.ACTION_UP, cx, cy, 0)
        root.dispatchTouchEvent(down)
        root.dispatchTouchEvent(up)
        down.recycle()
        up.recycle()
        shadowOf(Looper.getMainLooper()).idle()
    }

    // 1. Overlay functional after long idle periods + cancelled gesture never freezes touch lock.
    @Test
    fun t01_overlayRemainsFunctionalAfterLongIdleAndCancel() {
        var scans = 0
        val controller = FloatingOverlayController(
            context = app,
            onScanNow = { scans++ },
            onTogglePause = {},
            onCloseOverlay = {}
        )
        val root = layoutOverlay(controller)
        val scanBtn = controller.scanButtonView!!

        // Simulate cancelled gesture
        val down = MotionEvent.obtain(100L, 100L, MotionEvent.ACTION_DOWN, 10f, 10f, 0)
        val cancel = MotionEvent.obtain(100L, 120L, MotionEvent.ACTION_CANCEL, 10f, 10f, 0)
        root.dispatchTouchEvent(down)
        root.dispatchTouchEvent(cancel)
        down.recycle()
        cancel.recycle()
        assertFalse("Touch lock must clear after ACTION_CANCEL", controller.isTouchInteractionActive)

        // Advance clock by 5 minutes idle
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMinutes(5))
        sendTap(root, scanBtn, SystemClock.uptimeMillis())
        assertEquals(1, scans)
    }

    // 2 & 3. Taps work reliably across 0.5, 1, 2, 2.1, 3, 5, 10, and 30 second intervals!
    @Test
    fun t02_t03_tapsWorkAcrossAllRequiredIntervalsUpTo30s() {
        var scans = 0
        var qaClicks = 0
        var aaClicks = 0
        var modeClicks = 0
        val controller = FloatingOverlayController(
            context = app,
            onScanNow = { scans++ },
            onTogglePause = {},
            onToggleOnlineOffline = { modeClicks++ },
            onQuestionAreaPressed = { qaClicks++ },
            onAnswerAreaPressed = { aaClicks++ },
            onCloseOverlay = {}
        )
        val root = layoutOverlay(controller)
        val intervalsMs = listOf(500L, 1000L, 2000L, 2100L, 3000L, 5000L, 10_000L, 30_000L)
        var t = SystemClock.uptimeMillis()

        // Ensure FLAG_NOT_TOUCH_MODAL is active for safe WindowManager touch separation
        val flags = controller.layoutParams!!.flags
        assertTrue((flags and WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL) != 0)
        assertTrue((flags and WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE) != 0)

        for (delta in intervalsMs) {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(delta))
            t += delta
            sendTap(root, controller.scanButtonView!!, t)
            sendTap(root, controller.qaButtonView!!, t + 80L)
            sendTap(root, controller.aaButtonView!!, t + 160L)
            sendTap(root, controller.modeToggleButton!!, t + 240L)
        }
        assertEquals("Every Scan tap must execute", intervalsMs.size, scans)
        assertEquals("Every QA tap must execute", intervalsMs.size, qaClicks)
        assertEquals("Every AA tap must execute", intervalsMs.size, aaClicks)
        assertEquals("Every Mode tap must execute", intervalsMs.size, modeClicks)
    }

    // 4. Dragging does not trigger button actions.
    @Test
    fun t04_draggingDoesNotTriggerClicks() {
        var scans = 0
        val controller = FloatingOverlayController(
            context = app,
            onScanNow = { scans++ },
            onTogglePause = {},
            onCloseOverlay = {}
        )
        val root = layoutOverlay(controller)
        val btn = controller.scanButtonView!!
        val startX = btn.left + btn.width / 2f
        val startY = btn.top + btn.height / 2f

        val t0 = SystemClock.uptimeMillis()
        val down = MotionEvent.obtain(t0, t0, MotionEvent.ACTION_DOWN, startX, startY, 0)
        val move = MotionEvent.obtain(t0, t0 + 30L, MotionEvent.ACTION_MOVE, startX + 180f, startY + 90f, 0)
        val up = MotionEvent.obtain(t0, t0 + 60L, MotionEvent.ACTION_UP, startX + 180f, startY + 90f, 0)
        root.dispatchTouchEvent(down)
        root.dispatchTouchEvent(move)
        root.dispatchTouchEvent(up)
        down.recycle()
        move.recycle()
        up.recycle()
        shadowOf(Looper.getMainLooper()).idle()

        assertEquals("Dragging across button must not trigger click", 0, scans)
        assertFalse(controller.isTouchInteractionActive)
    }

    // 5. Overlay movement does not affect OCR coordinates or SelectionZone ratio mapping.
    @Test
    fun t05_overlayMovementDoesNotAffectSelectionOcrCoordinates() {
        val zone = SelectionZoneManager.setZoneFromScreenRect(
            rect = RectF(100f, 400f, 900f, 1200f),
            screenWidth = 1000,
            screenHeight = 2000,
            mode = SelectionMode.PERMANENT
        )!!
        val beforeBitmapRect = zone.toBitmapRect(720, 1440)

        // Move overlay to multiple screen positions
        SelectionZoneManager.saveOverlayPosition(50, 120)
        SelectionZoneManager.saveOverlayPosition(640, 1500)
        SelectionZoneManager.saveOverlayPosition(0, 0)

        val afterBitmapRect = SelectionZoneManager.getCurrentZone()!!.toBitmapRect(720, 1440)
        assertEquals(beforeBitmapRect, afterBitmapRect)
        assertEquals(Rect(72, 288, 648, 864), afterBitmapRect)
    }

    // 6. Permanent rectangle stays GREEN across question changes.
    @Test
    fun t06_permanentRectangleStaysGreenAcrossQuestionChanges() {
        SelectionZoneManager.setZoneFromScreenRect(
            rect = RectF(80f, 200f, 920f, 800f),
            screenWidth = 1000,
            screenHeight = 2000,
            mode = SelectionMode.PERMANENT
        )
        assertEquals(Color.parseColor("#22C55E"), SelectionOverlayView.COLOR_PERMANENT_GREEN)

        assertFalse(SelectionZoneManager.onQuestionFingerprintDetected("fp_question_1"))
        assertFalse(SelectionZoneManager.onQuestionFingerprintDetected("fp_question_2"))
        assertFalse(SelectionZoneManager.onQuestionFingerprintDetected("fp_question_3"))

        val remaining = SelectionZoneManager.getCurrentZone()
        assertNotNull(remaining)
        assertEquals(SelectionMode.PERMANENT, remaining!!.mode)
    }

    // 7 & 8. Temporary rectangle stays RED during current question and auto-resets on genuinely new question.
    @Test
    fun t07_t08_temporaryRectangleStaysDuringSameQuestionAndResetsOnNewQuestion() {
        SelectionZoneManager.setZoneFromScreenRect(
            rect = RectF(100f, 300f, 900f, 900f),
            screenWidth = 1000,
            screenHeight = 2000,
            mode = SelectionMode.TEMPORARY,
            ownerQuestionFingerprint = "fp_q1"
        )
        assertEquals(Color.parseColor("#EF4444"), SelectionOverlayView.COLOR_TEMPORARY_RED)

        // Same question refresh & overlay movement must NOT clear
        assertFalse(SelectionZoneManager.onQuestionFingerprintDetected("fp_q1"))
        SelectionZoneManager.saveOverlayPosition(300, 900)
        assertFalse(SelectionZoneManager.onQuestionFingerprintDetected("fp_q1"))
        assertEquals(SelectionMode.TEMPORARY, SelectionZoneManager.getCurrentZone()?.mode)

        // Genuinely new question MUST auto-clear
        assertTrue(SelectionZoneManager.onQuestionFingerprintDetected("fp_q2"))
        assertNull(SelectionZoneManager.getCurrentZone())
    }

    // 9. Permanent rectangle resets only on explicit double-press of the Select Area button.
    @Test
    fun t09_permanentRectangleClearsOnlyOnDoublePressOfSelectAreaButton() {
        SelectionZoneManager.setZoneFromScreenRect(
            rect = RectF(100f, 300f, 900f, 900f),
            screenWidth = 1000,
            screenHeight = 2000,
            mode = SelectionMode.PERMANENT
        )
        val firstPress = SelectionZoneManager.onSelectAreaButtonPressed(nowElapsedMs = 1000L)
        assertTrue(firstPress is SelectButtonPressOutcome.FirstPressArmed)
        assertNotNull("Single press must NOT clear Permanent zone", SelectionZoneManager.getCurrentZone())

        val secondPress = SelectionZoneManager.onSelectAreaButtonPressed(nowElapsedMs = 1800L)
        assertTrue(secondPress is SelectButtonPressOutcome.ClearedZone)
        assertNull("Double-press of Select Area button MUST clear Permanent zone", SelectionZoneManager.getCurrentZone())
    }

    // 10. OCR strictly crops to selected rectangle and ignores text outside.
    @Test
    fun t10_ocrPreprocessorStrictlyCropsToSelectionRectangle() {
        val full = Bitmap.createBitmap(1000, 2000, Bitmap.Config.ARGB_8888)
        full.eraseColor(Color.WHITE) // outside = WHITE
        for (y in 400 until 800) {
            for (x in 200 until 600) {
                full.setPixel(x, y, Color.BLUE) // inside = BLUE
            }
        }
        val zone = SelectionZoneManager.setZoneFromScreenRect(
            rect = RectF(200f, 400f, 600f, 800f),
            screenWidth = 1000,
            screenHeight = 2000,
            mode = SelectionMode.PERMANENT
        )!!
        val crop = OcrImagePreprocessor.cropToSelection(full, zone)
        assertTrue(crop.wasCropped)
        assertEquals(400, crop.bitmap.width)
        assertEquals(400, crop.bitmap.height)
        assertEquals(Color.BLUE, crop.bitmap.getPixel(10, 10))
        assertEquals(Color.BLUE, crop.bitmap.getPixel(390, 390))

        crop.recycleIfOwned()
        assertTrue("Owned crop bitmap must be recycled", crop.bitmap.isRecycled)
        full.recycle()
    }

    // 11. Exact "Answer not here" message appears verbatim when selection has no answer.
    @Test
    fun t11_exactAnswerNotHereMessageDisplayedInOverlay() {
        val repo = ScannerSessionRepository()
        repo.updateSelectionMode(SelectionMode.PERMANENT)
        repo.publishAnswerNotHere()
        assertEquals("Answer not here", repo.snapshot.value.statusDetail)

        val controller = FloatingOverlayController(
            context = app,
            onScanNow = {},
            onTogglePause = {},
            onCloseOverlay = {}
        )
        layoutOverlay(controller)
        controller.updateState(repo.snapshot.value)

        assertEquals(View.VISIBLE, controller.pillContainer?.visibility)
        val hasExactText = collectTextViews(controller.pillContainer!!).any {
            it.text.toString() == "Answer not here"
        }
        assertTrue("Popup must show exact 'Answer not here' message", hasExactText)
    }

    // 12. 7 + 7 is NOT misread/converted into 547/25 (21.88)!
    @Test
    fun t12_sevenPlusSevenNotMisreadAs547Over25() {
        // Vertically stacked unrelated numbers WITHOUT a horizontal bar must NEVER become a fraction!
        val fakeLines = listOf(
            "547" to Rect(100, 100, 220, 150),
            "25" to Rect(110, 165, 210, 215)
        )
        val synthetic = FrameOcrProcessor.extractStackedFractions(
            fakeLines,
            mapOf("547" to 0.72f, "25" to 0.72f)
        )
        assertTrue("Must NOT fabricate ((547)/(25)) without a horizontal bar", synthetic.isEmpty())

        // Validator must flag suspicious fraction alongside simple operator or low confidence
        val report = MathOcrValidator.evaluate(
            rawLines = listOf("7 + 7", "547/25"),
            mergedOrSyntheticLines = listOf("((547)/(25))"),
            lineConfidences = mapOf("7 + 7" to 0.96f, "547/25" to 0.61f)
        )
        assertTrue(report.needsUserConfirmation)
        assertNotNull(report.warningMessage)

        // Exact math solver evaluates 7 + 7 to 14
        val solved = QuizSolverCoordinator.solveManual("7 + 7", offlineOnlyMode = true)
        assertTrue(solved is MathSolveResult.Success)
        assertEquals("14", (solved as MathSolveResult.Success).answer)
    }

    // 13 & 14. Repeated OCR reuses cached answers and creates 0 duplicate API requests.
    @Test
    fun t13_t14_repeatedQuestionsReuseCacheAndPreventDuplicateRequests() = runBlocking {
        val repo = HistoryRepository(app)
        repo.clearQuestionCache()
        ApiUsageTracker.reset()

        val first = QuizSolverCoordinator.solveQuestion(
            rawInput = "25 * 4 + 10",
            source = ProblemSource.SCREEN_SCAN,
            offlineOnlyMode = true,
            historyRepository = repo
        )
        assertTrue(first is MathSolveResult.Success)
        assertEquals("110", (first as MathSolveResult.Success).answer)
        assertFalse(first.fromCache)

        // Repeat the exact same question 5 times (simulating repeated OCR refreshes)
        repeat(5) {
            val repeated = QuizSolverCoordinator.solveQuestion(
                rawInput = "25 * 4 + 10",
                source = ProblemSource.SCREEN_SCAN,
                offlineOnlyMode = true,
                historyRepository = repo
            )
            assertTrue(repeated is MathSolveResult.Success)
            assertTrue("Repeated OCR tick must hit cache", (repeated as MathSolveResult.Success).fromCache)
        }

        val stats = ApiUsageTracker.current()
        assertEquals("Offline math must make 0 API requests", 0, stats.requestsMade)
        assertEquals("All 5 repeats must reuse cached answer", 5, stats.cachedReused)
    }

    // 15. Meaningful question changes produce distinct canonical fingerprints.
    @Test
    fun t15_meaningfulQuestionChangesProduceDistinctFingerprints() {
        val fpA = QuestionFingerprint.compute(SubjectClassifier.classify("5 + 5"))
        val fpB = QuestionFingerprint.compute(SubjectClassifier.classify("5 + 6"))
        val fpC = QuestionFingerprint.compute(SubjectClassifier.classify("A car drives 120 km in 2 hours"))
        val fpD = QuestionFingerprint.compute(SubjectClassifier.classify("A car drives 180 km in 2 hours"))
        val fpZone1 = QuestionFingerprint.compute(SubjectClassifier.classify("5 + 5"), selectionZoneKey = "PERMANENT:10_10_90_50")

        assertNotEquals(fpA, fpB)
        assertNotEquals(fpC, fpD)
        assertNotEquals(fpA, fpZone1)
    }

    // 16. Long answers fit matched-width scrollable popup without clipping.
    @Test
    fun t16_longAnswersWrapAndScrollInsideMatchedWidthPopup() {
        val longAnswer = "Photosynthesis converts light energy into chemical energy inside chloroplasts, producing glucose and releasing oxygen as a byproduct across both light-dependent and Calvin cycle reactions."
        val result = MathSolveResult.Success(
            rawInput = "Explain photosynthesis in detail",
            interpretedExpression = "Explain photosynthesis in detail",
            answer = longAnswer,
            steps = listOf("Step 1: Light reactions produce ATP and NADPH.", "Step 2: Calvin cycle fixes CO2 into glucose."),
            subject = SubjectCategory.GENERAL_KNOWLEDGE,
            explanation = "Complete multi-line explanation ensuring no text is truncated or clipped on compact screens."
        )
        val controller = FloatingOverlayController(
            context = app,
            onScanNow = {},
            onTogglePause = {},
            onCloseOverlay = {}
        )
        layoutOverlay(controller)
        controller.updateState(
            ScannerUiSnapshot(
                status = ScannerStatus.RESULT_FOUND,
                latestResult = result,
                lastOcrConfidence = 0.94f,
                activeSelectionMode = SelectionMode.PERMANENT
            )
        )
        val pill = controller.pillContainer!!
        assertEquals(View.VISIBLE, pill.visibility)
        assertTrue("Popup must contain a ScrollView for long explanations", containsScrollView(pill))
        val answerTv = collectTextViews(pill).firstOrNull { it.text.toString().contains("Photosynthesis converts") }
        assertNotNull("Full wrapped answer must be rendered without clipping", answerTv)
        assertEquals(Int.MAX_VALUE, answerTv!!.maxLines)
        assertNotNull(controller.pillCopyButton)
        assertNotNull(controller.pillCopyExpButton)
        assertNotNull(controller.pillEditQButton)
        assertNotNull(controller.pillAreaButton)
    }

    // 17. Low-memory trim keeps state compact and releases transient data cleanly.
    @Test
    fun t17_lowMemoryTrimReleasesTransientState() {
        val repo = ScannerSessionRepository()
        repo.publishSolution(
            result = MathSolveResult.Success(
                rawInput = "2 + 2",
                interpretedExpression = "2 + 2",
                answer = "4",
                steps = listOf("2 + 2 = 4")
            ),
            highlights = listOf("2 + 2", "extra 1", "extra 2")
        )
        repo.trimTransientState()
        assertTrue(repo.snapshot.value.detectedHighlights.isEmpty())
        assertTrue(repo.snapshot.value.ambiguousCandidates.isEmpty())
    }

    private fun containsScrollView(view: View): Boolean {
        if (view is ScrollView) return true
        if (view is android.view.ViewGroup) {
            for (i in 0 until view.childCount) {
                if (containsScrollView(view.getChildAt(i))) return true
            }
        }
        return false
    }

    private fun collectTextViews(view: View): List<TextView> {
        val out = mutableListOf<TextView>()
        if (view is TextView) out.add(view)
        if (view is android.view.ViewGroup) {
            for (i in 0 until view.childCount) {
                out.addAll(collectTextViews(view.getChildAt(i)))
            }
        }
        return out
    }
}
