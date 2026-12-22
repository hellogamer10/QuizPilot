package com.example

import android.content.ComponentName
import android.content.Context
import android.graphics.Rect
import android.os.Looper
import android.provider.Settings
import android.view.View
import android.view.WindowManager
import android.widget.HorizontalScrollView
import androidx.test.core.app.ApplicationProvider
import com.example.knowledge.QuizSolverCoordinator
import com.example.knowledge.SubjectClassifier
import com.example.math.MathEngine
import com.example.math.MathSolveResult
import com.example.scanner.AccessibilityServiceState
import com.example.scanner.AnswerOptionFinder
import com.example.scanner.AutoSelectStatus
import com.example.scanner.FloatingOverlayController
import com.example.scanner.MainQuestionDetector
import com.example.scanner.MainQuestionSelection
import com.example.scanner.MathPilotAccessibilityService
import com.example.scanner.OcrBoxedText
import com.example.scanner.ScannerSessionRepository
import com.example.scanner.ScannerStatus
import com.example.scanner.ScreenCaptureService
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
}
