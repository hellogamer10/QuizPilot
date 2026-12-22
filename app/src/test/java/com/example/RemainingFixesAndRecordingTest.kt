package com.example

import android.content.ComponentName
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import android.graphics.RectF
import android.os.Looper
import android.provider.Settings
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.test.core.app.ApplicationProvider
import com.example.knowledge.QuizSolverCoordinator
import com.example.knowledge.SubjectClassifier
import com.example.math.MathEngine
import com.example.math.MathSolveResult
import com.example.scanner.AccessibilityServiceState
import com.example.scanner.AnswerOptionFinder
import com.example.scanner.AutoSelectStatus
import com.example.scanner.DivisionSymbolAnalyzer
import com.example.scanner.FloatingOverlayController
import com.example.scanner.FrameOcrProcessor
import com.example.scanner.MainQuestionDetector
import com.example.scanner.MainQuestionSelection
import com.example.scanner.MathOcrValidator
import com.example.scanner.MathPilotAccessibilityService
import com.example.scanner.OcrBoxedText
import com.example.scanner.OcrExtractionOutput
import com.example.scanner.OcrImagePreprocessor
import com.example.scanner.ScannerSessionRepository
import com.example.scanner.ScannerStatus
import com.example.scanner.ScannerUiSnapshot
import com.example.scanner.ScreenCaptureService
import com.example.scanner.SelectButtonPressOutcome
import com.example.scanner.SelectionAreaRole
import com.example.scanner.SelectionMode
import com.example.scanner.SelectionZoneManager
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class RemainingFixesAndRecordingTest {

    @Test
    fun `equals style option labels A equals 20 through D equals 28 match C equals 24 and exclude overlay and stem`() {
        val rawBlock = """
            6 × 4
            A = 20
            B = 22
            C = 24
            D = 28
        """.trimIndent()

        val classified = SubjectClassifier.classify(rawBlock)
        assertEquals(4, classified.options.size)
        assertEquals("C", classified.options[2].label)
        assertEquals("24", classified.options[2].text)

        val solved = runBlocking {
            QuizSolverCoordinator.solveQuestion(rawBlock, offlineOnlyMode = true)
        }
        assertTrue(solved is MathSolveResult.Success)
        val success = solved as MathSolveResult.Success
        assertEquals("C) 24", success.answer)

        val tokens = listOf(
            OcrBoxedText("6 × 4", Rect(80, 120, 320, 190), isStandaloneElement = false, parentLineText = "6 × 4"),
            OcrBoxedText("A = 20", Rect(80, 260, 280, 340), isStandaloneElement = true, parentLineText = "A = 20"),
            OcrBoxedText("B = 22", Rect(80, 380, 280, 460), isStandaloneElement = true, parentLineText = "B = 22"),
            OcrBoxedText("C = 24", Rect(80, 500, 280, 580), isStandaloneElement = true, parentLineText = "C = 24"),
            OcrBoxedText("D = 28", Rect(80, 620, 280, 700), isStandaloneElement = true, parentLineText = "D = 28"),
            // Overlay text displaying the answer must never be selected as a screen option
            OcrBoxedText("= 24", Rect(400, 60, 660, 140), isStandaloneElement = true, parentLineText = "= 24")
        )

        val overlayRect = Rect(390, 50, 680, 160)
        val match = AnswerOptionFinder.findBestAnswerOption(
            solution = success,
            questionBox = Rect(80, 120, 320, 190),
            tokens = tokens,
            bitmapWidth = 720,
            bitmapHeight = 1280,
            screenWidth = 720,
            screenHeight = 1280,
            overlayScreenRects = listOf(overlayRect)
        )

        assertNotNull(match)
        assertEquals("C = 24", match!!.matchedText)
        assertEquals(Rect(80, 500, 280, 580), match.captureRect)
    }

    @Test
    fun `horizontal numbered and equivalent fraction options match without inventing missing options`() = runBlocking {
        val outcome = QuizSolverCoordinator.solveFromOcrLines(
            lines = listOf(
                "0.5 + 0" to Rect(100, 150, 340, 210),
                "1) 1/4" to Rect(40, 320, 180, 400),
                "2) 1/2" to Rect(200, 320, 340, 400),
                "3) 3/4" to Rect(360, 320, 500, 400),
                "4) 1" to Rect(520, 320, 660, 400)
            ),
            frameWidth = 720,
            frameHeight = 1280,
            lineConfidences = null,
            offlineOnlyMode = true
        )
        assertTrue(outcome is QuizSolverCoordinator.OcrSolveOutcome.Solved)
        val success = (outcome as QuizSolverCoordinator.OcrSolveOutcome.Solved).primary
        assertEquals("2) 1/2", success.answer)

        val match = AnswerOptionFinder.findBestAnswerOption(
            solution = success,
            questionBox = Rect(100, 150, 340, 210),
            tokens = listOf(
                OcrBoxedText("1) 1/4", Rect(40, 320, 180, 400), isStandaloneElement = true),
                OcrBoxedText("2) 1/2", Rect(200, 320, 340, 400), isStandaloneElement = true),
                OcrBoxedText("3) 3/4", Rect(360, 320, 500, 400), isStandaloneElement = true),
                OcrBoxedText("4) 1", Rect(520, 320, 660, 400), isStandaloneElement = true)
            ),
            bitmapWidth = 720,
            bitmapHeight = 1280,
            screenWidth = 720,
            screenHeight = 1280
        )
        assertNotNull(match)
        assertEquals("2) 1/2", match!!.matchedText)

        // When options inside selection zone do not contain the solved value (e.g. 24), countDistinctOptionCandidates >= 2 and match == null
        val sixTimesFour = MathEngine.solve("6 * 4") as MathSolveResult.Success
        val missingTokens = listOf(
            OcrBoxedText("A = 20", Rect(80, 260, 280, 340), isStandaloneElement = true),
            OcrBoxedText("B = 22", Rect(80, 380, 280, 460), isStandaloneElement = true),
            OcrBoxedText("D = 28", Rect(80, 620, 280, 700), isStandaloneElement = true)
        )
        assertTrue(AnswerOptionFinder.countDistinctOptionCandidates(missingTokens, null) >= 2)
        assertNull(
            AnswerOptionFinder.findBestAnswerOption(
                solution = sixTimesFour,
                questionBox = Rect(80, 120, 320, 190),
                tokens = missingTokens,
                bitmapWidth = 720,
                bitmapHeight = 1280,
                screenWidth = 720,
                screenHeight = 1280
            )
        )
    }

    @Test
    fun `screen recorder chrome and timers are excluded from main question detection`() {
        val detected = MainQuestionDetector.detectMainQuestion(
            lines = listOf(
                "REC 00:14" to Rect(540, 20, 700, 65),
                "Screen recorder" to Rect(480, 70, 700, 110),
                "Tap to stop" to Rect(480, 115, 700, 150),
                "18 ÷ 3" to Rect(120, 320, 420, 410),
                "Auto:ON" to Rect(100, 900, 240, 950)
            ),
            frameWidth = 720,
            frameHeight = 1280
        )
        assertTrue(detected is MainQuestionSelection.Single)
        val single = (detected as MainQuestionSelection.Single).primary
        assertEquals("18 ÷ 3", single.normalizedStem)
    }

    @Test
    fun `overlay layout flags disallow FLAG_SECURE, provide 48dp action targets and preserve dismissed state`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val controller = FloatingOverlayController(
            context = context,
            onScanNow = {},
            onTogglePause = {},
            onCloseOverlay = {}
        )
        val (_, lp) = controller.buildOverlayViewTree()
        assertEquals(0, lp.flags and WindowManager.LayoutParams.FLAG_SECURE)
        assertTrue((lp.flags and WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED) != 0)

        val dismissBtn = controller.pillDismissButton!!
        assertTrue(dismissBtn.layoutParams.width >= (48 * context.resources.displayMetrics.density).toInt())
        assertTrue(dismissBtn.layoutParams.height >= (48 * context.resources.displayMetrics.density).toInt())
        assertTrue(controller.pillCopyButton!!.parent?.parent is HorizontalScrollView)

        val repo = ScannerSessionRepository()
        val firstSol = MathEngine.solve("6 * 4") as MathSolveResult.Success
        val secondSol = MathEngine.solve("18 / 3") as MathSolveResult.Success

        repo.publishSolution(firstSol, listOf("6 * 4"))
        controller.updateState(repo.snapshot.value)
        assertEquals(View.VISIBLE, controller.pillContainer?.visibility)

        // Dismiss popup -> remains hidden across paused/preempted updates for same question
        repo.dismissAnswerPopup()
        controller.updateState(repo.snapshot.value)
        assertEquals(View.GONE, controller.pillContainer?.visibility)

        repo.onCapturePreemptedKeepOverlay()
        controller.updateState(repo.snapshot.value)
        assertEquals(ScannerStatus.PAUSED, repo.snapshot.value.status)
        assertTrue(repo.snapshot.value.isOverlayVisible)
        assertEquals(View.GONE, controller.pillContainer?.visibility)

        // New question replaces outdated answer and re-opens popup
        repo.publishSolution(secondSol, listOf("18 / 3"))
        controller.updateState(repo.snapshot.value)
        assertEquals(View.VISIBLE, controller.pillContainer?.visibility)

        // No question detected clears stale answer popup
        repo.publishNoQuestionFound()
        controller.updateState(repo.snapshot.value)
        assertNull(repo.snapshot.value.latestResult)
        assertEquals(View.GONE, controller.pillContainer?.visibility)

        // Selected zone missing answer publishes exact Answer not here message
        repo.publishAnswerNotHere("6 * 4 = 24")
        controller.updateState(repo.snapshot.value)
        assertEquals(SelectionZoneManager.ANSWER_NOT_HERE_MESSAGE, repo.snapshot.value.statusDetail)
        assertEquals(View.VISIBLE, controller.pillContainer?.visibility)

        controller.hide()
    }

    @Test
    fun `main activity window never sets FLAG_SECURE during launch for screen recording compatibility`() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        try {
            shadowOf(Looper.getMainLooper()).idle()
            val flags = controller.get().window.attributes.flags
            assertEquals(0, flags and WindowManager.LayoutParams.FLAG_SECURE)
        } finally {
            controller.pause().stop().destroy()
            shadowOf(Looper.getMainLooper()).idle()
        }
    }

    @Test
    fun `accessibility settings check matches short component names and overlay Auto A11y tap does not turn Auto Select off`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val component = ComponentName(context, MathPilotAccessibilityService::class.java)

        Settings.Secure.putString(
            context.contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
            component.flattenToShortString()
        )
        assertTrue(AccessibilityServiceState.isEnabledInSettings(context))

        Settings.Secure.putString(
            context.contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
            "com.other/.OtherService:${component.flattenToString()}"
        )
        assertTrue(AccessibilityServiceState.isEnabledInSettings(context))

        Settings.Secure.putString(context.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, "")
        assertFalse(AccessibilityServiceState.isEnabledInSettings(context))

        // Tapping Auto:A11y chip while Accessibility is disconnected must open Accessibility settings
        // and must NOT turn autoSelectAnswerEnabled off.
        val serviceController = Robolectric.buildService(ScreenCaptureService::class.java).create()
        try {
            val service = serviceController.get()
            val app = service.application as MathPilotApp
            runBlocking { app.settingsRepository.setAutoSelectAnswerEnabled(true) }
            shadowOf(Looper.getMainLooper()).idle()

            assertFalse(AccessibilityServiceState.isConnected.value)
            service.toggleAutoSelectFromOverlay()
            shadowOf(Looper.getMainLooper()).idle()

            assertTrue(runBlocking { app.settingsRepository.settingsFlow.first().autoSelectAnswerEnabled })
            val launched = shadowOf(app).nextStartedActivity
            assertNotNull(launched)
            assertEquals(Settings.ACTION_ACCESSIBILITY_SETTINGS, launched.action)

            // Connecting AccessibilityService transitions NEEDS_PERMISSION -> READY immediately
            val a11yController = Robolectric.buildService(MathPilotAccessibilityService::class.java).create()
            try {
                AccessibilityServiceState.attach(a11yController.get())
                shadowOf(Looper.getMainLooper()).idle()
                assertTrue(AccessibilityServiceState.isConnected.value)
                assertEquals(AutoSelectStatus.READY, app.scannerSessionRepository.snapshot.value.autoSelectStatus)
            } finally {
                AccessibilityServiceState.detach(a11yController.get())
                a11yController.destroy()
            }
        } finally {
            serviceController.destroy()
            shadowOf(Looper.getMainLooper()).idle()
        }
    }

    @Test
    fun `two-pass ocr crops answer region below stem and merges pass2 options to select 10 x 4 equals 40`() = runBlocking {
        // 1. Verify OcrImagePreprocessor.cropAnswersRegion crops below the Pass 1 question box
        val bmp = Bitmap.createBitmap(720, 1280, Bitmap.Config.ARGB_8888)
        bmp.eraseColor(Color.WHITE)
        val stemBox = Rect(120, 220, 560, 310)
        val answersCrop = OcrImagePreprocessor.cropAnswersRegion(bmp, zone = null, questionBoxInSource = stemBox)
        try {
            assertTrue(answersCrop.wasCropped)
            assertTrue("Expected answers crop to start near stem bottom, was ${answersCrop.cropRectInSource.top}", answersCrop.cropRectInSource.top >= 285)
            assertEquals(1280, answersCrop.cropRectInSource.bottom)
        } finally {
            answersCrop.recycleIfOwned()
            bmp.recycle()
        }

        // 2. Simulate Pass 1 finding ONLY stem "10 × 4" and Pass 2 finding options A..D with B = 40
        val pass1 = OcrExtractionOutput(
            lines = listOf("10 × 4" to stemBox),
            lineConfidences = mapOf("10 × 4" to 0.96f),
            answerTokens = listOf(OcrBoxedText("10 × 4", stemBox, isStandaloneElement = false, parentLineText = "10 × 4")),
            bitmapWidth = 720,
            bitmapHeight = 1280,
            skippedDuplicate = false
        )
        val optARect = Rect(90, 520, 300, 600)
        val optBRect = Rect(90, 640, 300, 720)
        val optCRect = Rect(90, 760, 300, 840)
        val optDRect = Rect(90, 880, 300, 960)
        val pass2 = OcrExtractionOutput(
            lines = listOf(
                "10 × 4" to stemBox, // stem noise must be stripped out when merging Pass 2 answers
                "A) 36" to optARect,
                "B) 40" to optBRect,
                "C) 44" to optCRect,
                "D) 48" to optDRect
            ),
            lineConfidences = mapOf("A) 36" to 0.92f, "B) 40" to 0.95f, "C) 44" to 0.91f, "D) 48" to 0.90f),
            answerTokens = listOf(
                OcrBoxedText("10 × 4", stemBox, isStandaloneElement = false, parentLineText = "10 × 4"),
                OcrBoxedText("A) 36", optARect, isStandaloneElement = false, parentLineText = "A) 36"),
                OcrBoxedText("B) 40", optBRect, isStandaloneElement = false, parentLineText = "B) 40"),
                OcrBoxedText("40", Rect(170, 640, 300, 720), isStandaloneElement = true, parentLineText = "B) 40"),
                OcrBoxedText("C) 44", optCRect, isStandaloneElement = false, parentLineText = "C) 44"),
                OcrBoxedText("D) 48", optDRect, isStandaloneElement = false, parentLineText = "D) 48")
            ),
            bitmapWidth = 720,
            bitmapHeight = 1280,
            skippedDuplicate = false,
            usedSecondPass = true
        )

        val merged = FrameOcrProcessor.mergeQuestionAndAnswersPasses(pass1, pass2, stemBox)
        assertTrue(merged.usedSecondPass)
        assertTrue(merged.usedDedicatedAnswersPass)
        assertTrue(merged.pass2AnswerTokensCount >= 4)

        val outcome = QuizSolverCoordinator.solveFromOcrLines(
            lines = merged.lines,
            frameWidth = 720,
            frameHeight = 1280,
            lineConfidences = merged.lineConfidences,
            offlineOnlyMode = true
        )
        assertTrue(outcome is QuizSolverCoordinator.OcrSolveOutcome.Solved)
        val solved = (outcome as QuizSolverCoordinator.OcrSolveOutcome.Solved).primary
        assertEquals("40", solved.answer.substringAfter(") ").trim())

        val match = AnswerOptionFinder.findBestAnswerOption(
            solution = solved,
            questionBox = stemBox,
            tokens = merged.answerTokens,
            bitmapWidth = 720,
            bitmapHeight = 1280,
            screenWidth = 720,
            screenHeight = 1280
        )
        assertNotNull(match)
        assertTrue(match!!.matchedText.contains("40"))
        assertTrue(match.screenY in 640f..720f)
    }

    @Test
    fun `vertical overlay opens side drawer on right or left without pushing vertical control bar`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val activityController = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        try {
            val hostParent = activityController.get().findViewById<ViewGroup>(android.R.id.content)
            val controller = FloatingOverlayController(
                context = context,
                onScanNow = {},
                onTogglePause = {},
                onCloseOverlay = {}
            )
            val (root, lp) = controller.buildOverlayViewTree()
            val bar = controller.barContainer!!
            val pill = controller.pillContainer!!

            // Main overlay control bar must be VERTICAL inside a HORIZONTAL side-drawer container
            assertEquals(LinearLayout.VERTICAL, bar.orientation)
            assertEquals(LinearLayout.HORIZONTAL, root.orientation)

            hostParent.addView(
                root,
                FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.WRAP_CONTENT,
                    FrameLayout.LayoutParams.WRAP_CONTENT
                )
            )
            fun layoutRoot(x: Int = 24, y: Int = 120) {
                lp.x = x
                lp.y = y
                root.measure(
                    View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.AT_MOST),
                    View.MeasureSpec.makeMeasureSpec(1920, View.MeasureSpec.AT_MOST)
                )
                root.layout(x, y, x + root.measuredWidth, y + root.measuredHeight)
                shadowOf(Looper.getMainLooper()).idle()
            }

            layoutRoot(24, 120)
            val barLeftBefore = bar.left
            val barTopBefore = bar.top
            val barRightBefore = bar.right
            val barBottomBefore = bar.bottom
            val lpXBefore = lp.x
            val lpYBefore = lp.y

            // Open long answer drawer -> sits to the SIDE of vertical bar without pushing bar coordinates at all!
            val repo = ScannerSessionRepository()
            val sol = (MathEngine.solve("10 * 4") as MathSolveResult.Success).copy(
                explanation = "Multiply 10 by 4 = 40. Long explanation text must wrap inside the side drawer cleanly without moving the overlay bar."
            )
            repo.publishSolution(sol, listOf("10 × 4"))
            controller.updateState(repo.snapshot.value)
            layoutRoot(24, 120)

            assertEquals(View.VISIBLE, pill.visibility)
            assertTrue("Drawer must open beside bar (pill.left=${pill.left} >= bar.right=${bar.right})", pill.left >= bar.right)
            assertEquals(barLeftBefore, bar.left)
            assertEquals(barTopBefore, bar.top)
            assertEquals(barRightBefore, bar.right)
            assertEquals(barBottomBefore, bar.bottom)
            assertEquals(lpXBefore, lp.x)
            assertEquals(lpYBefore, lp.y)

            // Now test real WindowManager 2-window side-drawer mode (including automatic Left flip near right screen edge)
            hostParent.removeView(root)
            controller.hide()
            val wasCanDraw = Settings.canDrawOverlays(context)
            org.robolectric.shadows.ShadowSettings.setCanDrawOverlays(true)
            assertTrue(controller.show())
            assertNotNull(controller.drawerContainer)
            assertNotNull(controller.drawerLayoutParams)

            // Position vertical bar on the LEFT side -> drawer opens on RIGHT side, bar position stays frozen
            controller.setWindowPosition(20, 140, persist = false)
            controller.updateState(repo.snapshot.value)
            val barPosRightSide = controller.getCurrentWindowPosition()!!
            assertTrue(controller.lastDrawerOpenedRight)
            assertTrue(controller.drawerLayoutParams!!.x > barPosRightSide.first)

            // Position vertical bar near the RIGHT edge -> drawer flips to LEFT side, bar position NEVER pushed!
            val screenW = com.example.scanner.DisplayBoundsProvider.getScreenBounds(context).first
            controller.setWindowPosition(screenW - 70, 140, persist = false)
            val barPosRightEdge = controller.getCurrentWindowPosition()!!
            controller.updateState(repo.snapshot.value.copy(isPopupDismissed = true))
            assertEquals(barPosRightEdge, controller.getCurrentWindowPosition())
            controller.updateState(repo.snapshot.value.copy(isPopupDismissed = false))
            assertFalse(controller.lastDrawerOpenedRight)
            assertTrue(controller.drawerLayoutParams!!.x < barPosRightEdge.first)
            assertEquals(barPosRightEdge, controller.getCurrentWindowPosition())

            controller.hide()
            org.robolectric.shadows.ShadowSettings.setCanDrawOverlays(wasCanDraw)
        } finally {
            activityController.pause().stop().destroy()
            shadowOf(Looper.getMainLooper()).idle()
        }
    }

    @Test
    fun `compact overlay removes Area button, exposes QA and AA buttons with independent Perm-Temp states, and shrinks drawer`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val density = context.resources.displayMetrics.density
        val controller = FloatingOverlayController(
            context = context,
            onScanNow = {},
            onTogglePause = {},
            onCloseOverlay = {}
        )
        val (root, _) = controller.buildOverlayViewTree()
        val bar = controller.barContainer!!
        val pill = controller.pillContainer!!

        // Assert compact dimensions
        root.measure(
            View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.AT_MOST),
            View.MeasureSpec.makeMeasureSpec(2400, View.MeasureSpec.AT_MOST)
        )
        assertTrue("Compact vertical dock width should be <= 42dp (was ${bar.measuredWidth})", bar.measuredWidth <= (42 * density).toInt() + 2)
        assertTrue("Compact vertical dock height should be <= 240dp (was ${bar.measuredHeight})", bar.measuredHeight <= (240 * density).toInt() + 2)

        // Assert "Area" button is removed and replaced with separate QA and AA buttons
        val barTexts = mutableListOf<String>()
        fun collectTexts(v: View) {
            if (v is TextView) barTexts.add(v.text.toString())
            if (v is ViewGroup) {
                for (i in 0 until v.childCount) collectTexts(v.getChildAt(i))
            }
        }
        collectTexts(bar)
        assertFalse("Old single Area button must be removed", barTexts.any { it.equals("Area", ignoreCase = true) })
        assertNotNull(controller.qaButtonView)
        assertNotNull(controller.aaButtonView)
        assertEquals("QA", controller.qaButtonView!!.text.toString())
        assertEquals("AA", controller.aaButtonView!!.text.toString())

        // AA-only Permanent state must NOT light up QA button
        controller.updateState(
            ScannerUiSnapshot(
                status = ScannerStatus.READY,
                activeSelectionMode = SelectionMode.PERMANENT,
                questionSelectionMode = SelectionMode.NONE,
                answerSelectionMode = SelectionMode.PERMANENT
            )
        )
        assertEquals("QA", controller.qaButtonView!!.text.toString())
        assertEquals("A-P", controller.aaButtonView!!.text.toString())

        // Both QA=Permanent and AA=Temporary active together
        controller.updateState(
            ScannerUiSnapshot(
                status = ScannerStatus.RESULT_FOUND,
                latestResult = MathEngine.solve("10 * 4") as MathSolveResult.Success,
                activeSelectionMode = SelectionMode.PERMANENT,
                questionSelectionMode = SelectionMode.PERMANENT,
                answerSelectionMode = SelectionMode.TEMPORARY
            )
        )
        assertEquals("Q-P", controller.qaButtonView!!.text.toString())
        assertEquals("A-T", controller.aaButtonView!!.text.toString())
        assertEquals(View.VISIBLE, pill.visibility)
        assertTrue("Compact side drawer should be <= 168dp wide (was ${pill.measuredWidth})", pill.measuredWidth <= (168 * density).toInt() + 4)
        val drawerTexts = mutableListOf<String>()
        collectTexts(pill)
        val drawerJoined = drawerTexts.also {
            fun walk(v: View) {
                if (v is TextView) it.add(v.text.toString())
                if (v is ViewGroup) for (i in 0 until v.childCount) walk(v.getChildAt(i))
            }
            walk(pill)
        }.joinToString("\n")
        assertFalse("Drawer must omit redundant Interpreted expression label", drawerJoined.contains("Interpreted expression:"))
        assertFalse("Drawer must omit redundant Result label", drawerJoined.contains("Result:"))

        controller.hide()
    }

    @Test
    fun `QA and AA support independent Permanent and Temporary modes, double-press clearing, and persistence`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        SelectionZoneManager.attach(context)
        SelectionZoneManager.resetForTest()
        try {
            val qa = SelectionZoneManager.setZoneFromScreenRect(
                rect = RectF(80f, 150f, 980f, 520f),
                screenWidth = 1080,
                screenHeight = 2400,
                mode = SelectionMode.PERMANENT,
                role = SelectionAreaRole.QUESTION
            )
            val aa = SelectionZoneManager.setZoneFromScreenRect(
                rect = RectF(80f, 700f, 980f, 1650f),
                screenWidth = 1080,
                screenHeight = 2400,
                mode = SelectionMode.TEMPORARY,
                ownerQuestionFingerprint = "fp_q1",
                role = SelectionAreaRole.ANSWER
            )
            assertNotNull(qa)
            assertNotNull(aa)
            assertEquals(qa!!.topRatio, SelectionZoneManager.getQuestionZone()!!.topRatio, 0.001f)
            assertEquals(aa!!.topRatio, SelectionZoneManager.getAnswerZone()!!.topRatio, 0.001f)
            assertEquals(SelectionMode.PERMANENT, SelectionZoneManager.getQuestionZone()?.mode)
            assertEquals(SelectionMode.TEMPORARY, SelectionZoneManager.getAnswerZone()?.mode)

            // Same question keeps Temp AA and Perm QA
            assertFalse(SelectionZoneManager.onQuestionFingerprintDetected("fp_q1"))
            assertNotNull(SelectionZoneManager.getQuestionZone())
            assertNotNull(SelectionZoneManager.getAnswerZone())

            // New question clears ONLY Temp AA, keeping Perm QA intact!
            assertTrue(SelectionZoneManager.onQuestionFingerprintDetected("fp_q2"))
            assertNotNull(SelectionZoneManager.getQuestionZone())
            assertNull(SelectionZoneManager.getAnswerZone())

            // Make AA Permanent too, then double-press QA -> clears ONLY QA, keeps AA intact
            SelectionZoneManager.setZoneFromScreenRect(
                rect = RectF(80f, 700f, 980f, 1650f),
                screenWidth = 1080,
                screenHeight = 2400,
                mode = SelectionMode.PERMANENT,
                role = SelectionAreaRole.ANSWER
            )
            val firstQa = SelectionZoneManager.onQuestionAreaButtonPressed(nowElapsedMs = 1000L)
            assertTrue(firstQa is SelectButtonPressOutcome.FirstPressArmed)
            val secondQa = SelectionZoneManager.onQuestionAreaButtonPressed(nowElapsedMs = 1500L)
            assertTrue(secondQa is SelectButtonPressOutcome.ClearedZone)
            assertNull(SelectionZoneManager.getQuestionZone())
            assertNotNull(SelectionZoneManager.getAnswerZone())

            // Restore QA as Permanent and verify SharedPreferences reload restores both QA and AA
            SelectionZoneManager.setZoneFromScreenRect(
                rect = RectF(80f, 150f, 980f, 520f),
                screenWidth = 1080,
                screenHeight = 2400,
                mode = SelectionMode.PERMANENT,
                role = SelectionAreaRole.QUESTION
            )
            SelectionZoneManager.attach(context)
            assertEquals(SelectionMode.PERMANENT, SelectionZoneManager.getQuestionZone()?.mode)
            assertEquals(SelectionMode.PERMANENT, SelectionZoneManager.getAnswerZone()?.mode)
        } finally {
            SelectionZoneManager.resetForTest()
        }
    }

    @Test
    fun `sequential QA solve first then AA matching selects option 40 or reports Answer not here`() = runBlocking {
        SelectionZoneManager.resetForTest()
        val bmp = Bitmap.createBitmap(720, 1280, Bitmap.Config.ARGB_8888)
        bmp.eraseColor(Color.WHITE)
        try {
            val qaZone = SelectionZoneManager.setZoneFromScreenRect(
                rect = RectF(60f, 120f, 660f, 340f),
                screenWidth = 720,
                screenHeight = 1280,
                mode = SelectionMode.PERMANENT,
                role = SelectionAreaRole.QUESTION
            )!!
            val aaZone = SelectionZoneManager.setZoneFromScreenRect(
                rect = RectF(60f, 500f, 660f, 1020f),
                screenWidth = 720,
                screenHeight = 1280,
                mode = SelectionMode.PERMANENT,
                role = SelectionAreaRole.ANSWER
            )!!

            // Stage 1 crop strictly matches QA region
            val qaCrop = OcrImagePreprocessor.cropToSelection(bmp, qaZone)
            assertTrue(qaCrop.wasCropped)
            assertEquals(Rect(60, 120, 660, 340), qaCrop.cropRectInSource)
            qaCrop.recycleIfOwned()

            // Stage 1 OCR solves question in QA FIRST without needing AA options yet
            val questionOutcome = QuizSolverCoordinator.solveFromOcrLines(
                lines = listOf("10 × 4" to Rect(120, 180, 420, 260)),
                frameWidth = 720,
                frameHeight = 1280,
                lineConfidences = mapOf("10 × 4" to 0.96f),
                offlineOnlyMode = true
            )
            assertTrue(questionOutcome is QuizSolverCoordinator.OcrSolveOutcome.Solved)
            val solved = (questionOutcome as QuizSolverCoordinator.OcrSolveOutcome.Solved).primary
            assertEquals("40", solved.answer)

            // Stage 2 crop strictly matches AA region ONLY after answer is solved
            val aaCrop = OcrImagePreprocessor.cropToSelection(bmp, aaZone)
            assertTrue(aaCrop.wasCropped)
            assertEquals(Rect(60, 500, 660, 1020), aaCrop.cropRectInSource)
            aaCrop.recycleIfOwned()

            // Match calculated answer "40" against options in AA
            val aaTokens = listOf(
                OcrBoxedText("A) 36", Rect(90, 540, 300, 620), isStandaloneElement = true, parentLineText = "A) 36"),
                OcrBoxedText("B) 40", Rect(90, 660, 300, 740), isStandaloneElement = true, parentLineText = "B) 40"),
                OcrBoxedText("C) 44", Rect(90, 780, 300, 860), isStandaloneElement = true, parentLineText = "C) 44"),
                OcrBoxedText("D) 48", Rect(90, 900, 300, 980), isStandaloneElement = true, parentLineText = "D) 48")
            )
            val match = AnswerOptionFinder.findBestAnswerOption(
                solution = solved,
                questionBox = Rect(120, 180, 420, 260),
                tokens = aaTokens,
                bitmapWidth = 720,
                bitmapHeight = 1280,
                screenWidth = 720,
                screenHeight = 1280
            )
            assertNotNull(match)
            assertEquals("B) 40", match!!.matchedText)
            assertTrue(match.screenY in 660f..740f)

            // If AA has options that do not contain 40, AnswerOptionFinder returns null while count >= 2 -> Answer not here
            val mismatchedTokens = listOf(
                OcrBoxedText("A) 32", Rect(90, 540, 300, 620), isStandaloneElement = true),
                OcrBoxedText("B) 36", Rect(90, 660, 300, 740), isStandaloneElement = true),
                OcrBoxedText("C) 44", Rect(90, 780, 300, 860), isStandaloneElement = true),
                OcrBoxedText("D) 48", Rect(90, 900, 300, 980), isStandaloneElement = true)
            )
            assertTrue(AnswerOptionFinder.countDistinctOptionCandidates(mismatchedTokens, null) >= 2)
            assertNull(
                AnswerOptionFinder.findBestAnswerOption(
                    solution = solved,
                    questionBox = Rect(120, 180, 420, 260),
                    tokens = mismatchedTokens,
                    bitmapWidth = 720,
                    bitmapHeight = 1280,
                    screenWidth = 720,
                    screenHeight = 1280
                )
            )
        } finally {
            bmp.recycle()
            SelectionZoneManager.resetForTest()
        }
    }

    @Test
    fun `explicit division 32 divided by 8 with clipped MATH label verifies obelus and avoids spurious confirmation block`() {
        // 1. Clipped decorative badge like "MATH" must not drag OCR confidence below CONFIRMATION_THRESHOLD
        val report = MathOcrValidator.evaluate(
            rawLines = listOf("MATH", "What is 32 ÷ 8?"),
            mergedOrSyntheticLines = emptyList(),
            lineConfidences = mapOf(
                "MATH" to 0.36f,
                "What is 32 ÷ 8?" to 0.88f
            ),
            operatorAmbiguityWarnings = emptyList()
        )
        assertFalse("Clipped decorative badge must not trigger confirmation block", report.needsUserConfirmation)
        assertFalse(report.isLowConfidence)
        assertTrue(report.averageConfidence >= 0.85f)

        // 2. Crisp obelus ('÷') in bitmap verifies obelus geometry even if ML Kit already recognized '÷'
        val w = 120
        val h = 60
        val pixels = IntArray(w * h) { Color.WHITE }
        fun fillRectPx(x0: Int, y0: Int, x1: Int, y1: Int) {
            for (y in y0.coerceIn(0, h - 1)..y1.coerceIn(0, h - 1)) {
                val off = y * w
                for (x in x0.coerceIn(0, w - 1)..x1.coerceIn(0, w - 1)) {
                    pixels[off + x] = Color.BLACK
                }
            }
        }
        fun fillDotPx(cx: Int, cy: Int, r: Int) {
            for (y in (cy - r).coerceIn(0, h - 1)..(cy + r).coerceIn(0, h - 1)) {
                val off = y * w
                for (x in (cx - r).coerceIn(0, w - 1)..(cx + r).coerceIn(0, w - 1)) {
                    val dx = x - cx
                    val dy = y - cy
                    if (dx * dx + dy * dy <= r * r) pixels[off + x] = Color.BLACK
                }
            }
        }
        fillRectPx(42, 28, 78, 31)
        fillDotPx(60, 17, 4)
        fillDotPx(60, 42, 4)
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        bmp.setPixels(pixels, 0, w, 0, 0, w, h)
        try {
            val result = DivisionSymbolAnalyzer.disambiguateLine(
                lineText = "What is 32 ÷ 8?",
                lineBoxInPass = Rect(0, 0, w, h),
                elementPairsInPass = listOf(
                    "32" to Rect(4, 10, 28, 50),
                    "÷" to Rect(36, 8, 84, 52),
                    "8?" to Rect(90, 10, 116, 50)
                ),
                passBitmap = bmp
            )
            assertEquals("What is 32 ÷ 8?", result.disambiguatedText)
            assertFalse(result.hasAmbiguousOperator)
            assertNotNull("Expected geometric obelus confirmation confidence", result.verifiedObelusConfidence)
            assertTrue(result.verifiedObelusConfidence!! >= 0.80f)
        } finally {
            bmp.recycle()
        }
    }
}
