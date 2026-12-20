package com.example

import android.graphics.Rect
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import com.example.knowledge.VerificationStatus
import com.example.math.MathSolveResult
import com.example.math.ProblemSource
import com.example.math.SubjectCategory
import com.example.scanner.AnswerInteractionGateway
import com.example.scanner.AnswerSelectionCoordinator
import com.example.scanner.AnswerSelectionDiagnostic
import com.example.scanner.AnswerSelectionOutcome
import com.example.scanner.AnswerTargetCandidate
import com.example.scanner.AutoSelectStatus
import com.example.scanner.ClickTargetInspection
import com.example.scanner.CoordinateConverter
import com.example.scanner.ExternalFocusState
import com.example.scanner.OcrBoxedText
import com.example.scanner.PostClickWindowObservation
import com.example.scanner.ScannerStatus
import com.example.scanner.ScannerUiSnapshot
import com.example.scanner.ScreenFrameChangeResult
import com.example.scanner.ScreenMetricsSnapshot
import com.example.scanner.SelectionInputSnapshot
import com.example.ui.screens.ScannerScreen
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class AnswerSelectionVerificationTest {

    @get:Rule
    val composeRule = createComposeRule()

    private class FakeInteractionGateway : AnswerInteractionGateway {
        var autoSelectEnabled: Boolean = true
        var a11yConnected: Boolean = true
        var quizPilotForeground: Boolean = false
        var metrics: ScreenMetricsSnapshot = ScreenMetricsSnapshot(
            rawWidthPx = 1080,
            rawHeightPx = 2400,
            captureWidthPx = 1080,
            captureHeightPx = 2400,
            density = 3.0f,
            densityDpi = 480
        )
        var overlayRects: List<Rect> = emptyList()
        var focusState: ExternalFocusState = ExternalFocusState(
            focusedPackage = "com.quiz.app",
            focusedWindowBoundsScreen = Rect(0, 0, 1080, 2400),
            isExternalAppFocused = true
        )
        var a11yOption: ClickTargetInspection? = null
        var nodeClickResults: ArrayDeque<Boolean> = ArrayDeque()
        var gestureTapResults: ArrayDeque<Boolean> = ArrayDeque()
        var postObservations: ArrayDeque<PostClickWindowObservation> = ArrayDeque()
        var frameChangeResult: ScreenFrameChangeResult = ScreenFrameChangeResult.UNAVAILABLE

        var nodeClickCalls = 0
        var gestureTapCalls = 0
        val gesturePoints = mutableListOf<Pair<Float, Float>>()

        var onNodeClickHook: (() -> Unit)? = null
        var onGestureTapHook: (() -> Unit)? = null

        override fun isAutoSelectEnabled(): Boolean = autoSelectEnabled
        override fun isAccessibilityConnected(): Boolean = a11yConnected
        override fun isQuizPilotInForeground(): Boolean = quizPilotForeground
        override fun getCurrentScreenMetrics(): ScreenMetricsSnapshot = metrics
        override fun getOverlayVisibleRectsScreen(): List<Rect> = overlayRects
        override fun getExternalFocusState(): ExternalFocusState = focusState

        override fun findMatchingAccessibilityOption(
            solution: MathSolveResult.Success,
            questionScreenRect: Rect?,
            overlayScreenRects: List<Rect>,
            preferredScreenPoint: Pair<Float, Float>?
        ): ClickTargetInspection? = a11yOption

        override suspend fun performNodeClick(target: ClickTargetInspection): Boolean {
            nodeClickCalls++
            onNodeClickHook?.invoke()
            return if (nodeClickResults.isNotEmpty()) nodeClickResults.removeFirst() else true
        }

        override suspend fun performGestureTap(
            screenX: Float,
            screenY: Float,
            overlayScreenRects: List<Rect>
        ): Boolean {
            gestureTapCalls++
            gesturePoints.add(screenX to screenY)
            onGestureTapHook?.invoke()
            return if (gestureTapResults.isNotEmpty()) gestureTapResults.removeFirst() else true
        }

        override fun observePostClickState(
            solution: MathSolveResult.Success,
            target: AnswerTargetCandidate,
            questionScreenRect: Rect?,
            overlayScreenRects: List<Rect>
        ): PostClickWindowObservation {
            return if (postObservations.isNotEmpty()) {
                postObservations.removeFirst()
            } else {
                PostClickWindowObservation(
                    stillFocused = focusState.isExternalAppFocused,
                    focusedPackage = focusState.focusedPackage,
                    targetStillPresent = true,
                    targetNowSelectedOrChecked = false,
                    targetStillEnabled = true,
                    observedQuestionTextChanged = false
                )
            }
        }

        override suspend fun checkFrameChangedAfterClick(
            target: AnswerTargetCandidate,
            expectedFingerprint: String
        ): ScreenFrameChangeResult = frameChangeResult
    }

    private fun sampleSolution(
        expr: String = "18 ÷ 3",
        answer: String = "B) 6",
        fingerprint: String = "fp_18_div_3",
        confidence: Float = 0.96f,
        isUncertain: Boolean = false,
        verificationStatus: VerificationStatus = VerificationStatus.LOCAL_DETERMINISTIC
    ): MathSolveResult.Success = MathSolveResult.Success(
        rawInput = expr,
        interpretedExpression = expr,
        answer = answer,
        steps = listOf("$expr = 6"),
        confidence = confidence,
        source = ProblemSource.SCREEN_SCAN,
        subject = SubjectCategory.MATHEMATICS,
        isUncertain = isUncertain,
        verificationStatus = verificationStatus,
        fingerprint = fingerprint
    )

    private fun sampleInput(
        solution: MathSolveResult.Success = sampleSolution(),
        ocrConf: Float = 0.94f,
        isLowConf: Boolean = false,
        needsConfirm: Boolean = false,
        ambiguousOp: Boolean = false,
        isAnswerValid: Boolean = true,
        questionBox: Rect = Rect(100, 260, 900, 360),
        optionBounds: Rect = Rect(120, 960, 480, 1080),
        bmpW: Int = 1080,
        bmpH: Int = 2400
    ): SelectionInputSnapshot = SelectionInputSnapshot(
        solution = solution,
        ocrLines = listOf(
            solution.rawInput to questionBox,
            "A) 5" to Rect(120, 800, 480, 920),
            solution.answer to optionBounds,
            "C) 9" to Rect(120, 1120, 480, 1240)
        ),
        answerTokens = listOf(
            OcrBoxedText("A) 5", Rect(120, 800, 480, 920), parentLineText = "A) 5"),
            OcrBoxedText(solution.answer, optionBounds, parentLineText = solution.answer),
            OcrBoxedText("C) 9", Rect(120, 1120, 480, 1240), parentLineText = "C) 9")
        ),
        questionBoxInBitmap = questionBox,
        bitmapWidth = bmpW,
        bitmapHeight = bmpH,
        ocrAverageConfidence = ocrConf,
        isOcrLowConfidence = isLowConf,
        needsUserConfirmation = needsConfirm,
        hasAmbiguousOperator = ambiguousOp,
        isAnswerValid = isAnswerValid
    )

    @Test
    fun `coordinate converter accurately transforms screen window dp and rejects rotated frames`() {
        val metrics = ScreenMetricsSnapshot(
            rawWidthPx = 1080,
            rawHeightPx = 2400,
            captureWidthPx = 540,
            captureHeightPx = 1200,
            density = 3.0f,
            densityDpi = 480
        )
        val bmpRect = Rect(60, 480, 240, 540)
        val screenRect = CoordinateConverter.bitmapRectToScreenRect(bmpRect, 540, 1200, metrics)!!
        assertEquals(Rect(120, 960, 480, 1080), screenRect)

        // Split-screen or cutout shifted window at top=120, left=0
        val winBounds = Rect(0, 120, 1080, 2280)
        val winRect = CoordinateConverter.screenRectToWindowRect(screenRect, winBounds)
        assertEquals(Rect(120, 840, 480, 960), winRect)
        assertEquals(screenRect, CoordinateConverter.windowRectToScreenRect(winRect, winBounds))

        val (winX, winY) = CoordinateConverter.screenPointToWindowPoint(300f, 1020f, winBounds)
        assertEquals(300f, winX, 0.01f)
        assertEquals(900f, winY, 0.01f)

        val (dpX, dpY) = CoordinateConverter.screenPointToDpPoint(300f, 1020f, metrics)
        assertEquals(100f, dpX, 0.01f)
        assertEquals(340f, dpY, 0.01f)
        assertEquals(300f, CoordinateConverter.dpToScreenPx(dpX, metrics.density), 0.01f)

        // Rotated landscape frame on portrait display must be rejected cleanly
        val landscapeMetrics = ScreenMetricsSnapshot(
            rawWidthPx = 2400,
            rawHeightPx = 1080,
            captureWidthPx = 1200,
            captureHeightPx = 540,
            density = 2.0f
        )
        assertNull(CoordinateConverter.bitmapRectToScreenRect(bmpRect, 540, 1200, landscapeMetrics))
    }

    @Test
    fun `answer selection is blocked when OCR confidence is low or verification uncertain`() = runBlocking {
        val gateway = FakeInteractionGateway()
        val coordinator = AnswerSelectionCoordinator(gateway, settleDelayMs = 0L, retryDelayMs = 0L)

        // 1) Low OCR confidence
        val lowOcr = coordinator.attemptAutoSelect(sampleInput(ocrConf = 0.55f, isLowConf = true))
        assertTrue(lowOcr is AnswerSelectionOutcome.Ineligible)
        assertEquals(AutoSelectStatus.AWAITING_VERIFICATION, lowOcr.diagnostic.status)
        assertTrue(lowOcr.diagnostic.failureReason!!.contains("OCR confidence", ignoreCase = true))

        // 2) Ambiguous operator requiring confirmation (e.g. unclear ÷ vs +)
        val confirmNeeded = coordinator.attemptAutoSelect(sampleInput(needsConfirm = true, ambiguousOp = true))
        assertTrue(confirmNeeded is AnswerSelectionOutcome.Ineligible)
        assertTrue(confirmNeeded.diagnostic.failureReason!!.contains("confirmation", ignoreCase = true))

        // 3) Answer verification disagreement / uncertainty
        val uncertainSol = sampleSolution(
            isUncertain = true,
            verificationStatus = VerificationStatus.DISAGREEMENT_UNCERTAIN
        )
        val uncertainOutcome = coordinator.attemptAutoSelect(sampleInput(solution = uncertainSol))
        assertTrue(uncertainOutcome is AnswerSelectionOutcome.Ineligible)
        assertTrue(uncertainOutcome.diagnostic.failureReason!!.contains("uncertain", ignoreCase = true))

        assertEquals(0, gateway.nodeClickCalls)
        assertEquals(0, gateway.gestureTapCalls)
    }

    @Test
    fun `verified click succeeds across different positions overlay placements and orientations with full diagnostics`() = runBlocking {
        // Test A: Portrait with split-screen offset window and overlay in multiple positions
        val gateway = FakeInteractionGateway().apply {
            focusState = ExternalFocusState(
                focusedPackage = "com.quiz.app",
                focusedWindowBoundsScreen = Rect(0, 100, 1080, 2300),
                isExternalAppFocused = true
            )
            overlayRects = listOf(Rect(20, 40, 560, 120), Rect(600, 1800, 1060, 2100))
            a11yOption = ClickTargetInspection(
                matchedLabel = "B) 6",
                boundsInScreen = Rect(580, 1300, 980, 1440),
                windowBoundsInScreen = Rect(0, 100, 1080, 2300),
                packageName = "com.quiz.app",
                isSelectedOrChecked = false,
                isClickable = true,
                isEnabled = true
            )
            postObservations.add(
                PostClickWindowObservation(
                    stillFocused = true,
                    focusedPackage = "com.quiz.app",
                    targetStillPresent = true,
                    targetNowSelectedOrChecked = true,
                    targetStillEnabled = true,
                    observedQuestionTextChanged = false
                )
            )
        }
        val coordinator = AnswerSelectionCoordinator(gateway, settleDelayMs = 0L, retryDelayMs = 0L)

        val outcome = coordinator.attemptAutoSelect(
            sampleInput(
                solution = sampleSolution(fingerprint = "fp_right_side_option"),
                optionBounds = Rect(580, 1300, 980, 1440)
            )
        )
        assertTrue(outcome is AnswerSelectionOutcome.Verified)
        val diag = outcome.diagnostic
        assertEquals(AutoSelectStatus.VERIFIED, diag.status)
        assertEquals("fp_right_side_option", diag.questionFingerprint)
        assertEquals("B) 6", diag.answerText)
        assertEquals("ACTION_CLICK_DISPATCHED", diag.attemptResult)
        assertEquals("VERIFIED_OPTION_SELECTED", diag.verificationResult)
        assertNull(diag.failureReason)
        assertEquals(780f, diag.targetScreenX, 0.5f)
        assertEquals(1370f, diag.targetScreenY, 0.5f)
        assertTrue(diag.targetWindowCoords.contains("780, 1270")) // 1370 - 100 window offset
        assertTrue(diag.targetDpCoords.contains("260.0, 456.7")) // 780/3, 1370/3

        // Duplicate attempt for same fingerprint is blocked!
        val duplicate = coordinator.attemptAutoSelect(
            sampleInput(
                solution = sampleSolution(fingerprint = "fp_right_side_option"),
                optionBounds = Rect(580, 1300, 980, 1440)
            )
        )
        assertTrue(duplicate is AnswerSelectionOutcome.DuplicateBlocked)
        assertEquals("DUPLICATE_PREVENTED", duplicate.diagnostic.attemptResult)
        assertEquals(1, gateway.nodeClickCalls)

        // Test B: Landscape orientation with non-accessibility Canvas/WebView gesture tap + question change verification
        gateway.metrics = ScreenMetricsSnapshot(
            rawWidthPx = 2400,
            rawHeightPx = 1080,
            captureWidthPx = 1200,
            captureHeightPx = 540,
            density = 2.0f,
            densityDpi = 320
        )
        gateway.focusState = ExternalFocusState(
            focusedPackage = "com.quiz.browser",
            focusedWindowBoundsScreen = Rect(0, 0, 2400, 1080),
            isExternalAppFocused = true
        )
        gateway.a11yOption = null
        gateway.postObservations.add(
            PostClickWindowObservation(
                stillFocused = true,
                focusedPackage = "com.quiz.browser",
                targetStillPresent = false,
                observedQuestionTextChanged = true
            )
        )

        val landscapeOutcome = coordinator.attemptAutoSelect(
            sampleInput(
                solution = sampleSolution(expr = "18 × 3", answer = "54", fingerprint = "fp_landscape_q"),
                questionBox = Rect(120, 60, 1060, 160),
                optionBounds = Rect(700, 320, 900, 400),
                bmpW = 1200,
                bmpH = 540
            )
        )
        assertTrue(landscapeOutcome is AnswerSelectionOutcome.Verified)
        assertEquals(1, gateway.gestureTapCalls)
        // Scaled 2x from 1200x540 -> 2400x1080: center (800, 360) -> (1600, 720)
        assertEquals(1600f, gateway.gesturePoints.first().first, 1f)
        assertEquals(720f, gateway.gesturePoints.first().second, 1f)
        assertEquals("VERIFIED_QUESTION_CHANGED", landscapeOutcome.diagnostic.verificationResult)
        assertTrue(landscapeOutcome.diagnostic.targetDpCoords.contains("800.0, 360.0"))
    }

    @Test
    fun `rejected click retries strictly within limit and stops with exact diagnostics`() = runBlocking {
        val gateway = FakeInteractionGateway().apply {
            a11yOption = ClickTargetInspection(
                matchedLabel = "B) 6",
                boundsInScreen = Rect(120, 960, 480, 1080),
                packageName = "com.quiz.app",
                isSelectedOrChecked = false,
                isClickable = true,
                isEnabled = true
            )
            // Attempt 1 ignored -> safe retry attempt 2 switches to gesture tap -> also ignored -> MUST stop at 2!
            postObservations.add(
                PostClickWindowObservation(
                    stillFocused = true,
                    focusedPackage = "com.quiz.app",
                    targetStillPresent = true,
                    targetNowSelectedOrChecked = false,
                    targetStillEnabled = true,
                    observedQuestionTextChanged = false
                )
            )
            postObservations.add(
                PostClickWindowObservation(
                    stillFocused = true,
                    focusedPackage = "com.quiz.app",
                    targetStillPresent = true,
                    targetNowSelectedOrChecked = false,
                    targetStillEnabled = true,
                    observedQuestionTextChanged = false
                )
            )
        }
        val coordinator = AnswerSelectionCoordinator(gateway, settleDelayMs = 0L, retryDelayMs = 0L)
        val input = sampleInput(solution = sampleSolution(fingerprint = "fp_rejected_app"))

        val failed = coordinator.attemptAutoSelect(input)
        assertTrue(failed is AnswerSelectionOutcome.Failed)
        assertEquals(AutoSelectStatus.FAILED, failed.diagnostic.status)
        assertEquals(2, failed.diagnostic.attemptCount)
        assertEquals(1, gateway.nodeClickCalls)
        assertEquals(1, gateway.gestureTapCalls)
        assertEquals("APP_REJECTED_INTERACTION", failed.diagnostic.verificationResult)
        assertNotNull(failed.diagnostic.failureReason)

        // Subsequent scan cycle without user Retry / question change MUST NOT keep tapping forever!
        val secondPass = coordinator.attemptAutoSelect(input)
        assertTrue(secondPass is AnswerSelectionOutcome.DuplicateBlocked)
        assertEquals(1, gateway.nodeClickCalls)
        assertEquals(1, gateway.gestureTapCalls)
    }

    @Test
    fun `safe retry succeeds on attempt 2 when initial node click was ignored but gesture tap works`() = runBlocking {
        val gateway = FakeInteractionGateway().apply {
            a11yOption = ClickTargetInspection(
                matchedLabel = "B) 6",
                boundsInScreen = Rect(120, 960, 480, 1080),
                packageName = "com.quiz.app",
                isClickable = true,
                isEnabled = true
            )
            postObservations.add(
                PostClickWindowObservation(
                    stillFocused = true,
                    focusedPackage = "com.quiz.app",
                    targetStillPresent = true,
                    targetNowSelectedOrChecked = false,
                    observedQuestionTextChanged = false
                )
            )
            postObservations.add(
                PostClickWindowObservation(
                    stillFocused = true,
                    focusedPackage = "com.quiz.app",
                    targetStillPresent = true,
                    targetNowSelectedOrChecked = true,
                    observedQuestionTextChanged = false
                )
            )
        }
        val coordinator = AnswerSelectionCoordinator(gateway, settleDelayMs = 0L, retryDelayMs = 0L)
        val res = coordinator.attemptAutoSelect(sampleInput(solution = sampleSolution(fingerprint = "fp_retry_win")))

        assertTrue(res is AnswerSelectionOutcome.Verified)
        assertEquals(2, res.diagnostic.attemptCount)
        assertEquals("GESTURE_TAP_DISPATCHED", res.diagnostic.attemptResult)
        assertEquals("VERIFIED_OPTION_SELECTED", res.diagnostic.verificationResult)
    }

    @Test
    fun `immediate cancellation on disable question change focus loss invalidation and unverified failure`() = runBlocking {
        // 1) User disables Auto Select mid-flight
        run {
            val gw = FakeInteractionGateway().apply {
                a11yOption = ClickTargetInspection("B) 6", Rect(120, 960, 480, 1080), packageName = "com.quiz.app")
            }
            val coord = AnswerSelectionCoordinator(gw, settleDelayMs = 200L, retryDelayMs = 0L)
            val deferred = async { coord.attemptAutoSelect(sampleInput(solution = sampleSolution(fingerprint = "fp_c1"))) }
            delay(30L)
            gw.autoSelectEnabled = false
            coord.onAutoSelectToggled(false)
            val res = deferred.await()
            assertTrue(res is AnswerSelectionOutcome.Cancelled)
            assertTrue(res.diagnostic.failureReason!!.contains("disabled", ignoreCase = true))
        }

        // 2) Delayed response finishes just as question changes mid-settle
        run {
            val gw = FakeInteractionGateway().apply {
                a11yOption = ClickTargetInspection("B) 6", Rect(120, 960, 480, 1080), packageName = "com.quiz.app")
            }
            val coord = AnswerSelectionCoordinator(gw, settleDelayMs = 200L, retryDelayMs = 0L)
            val deferred = async { coord.attemptAutoSelect(sampleInput(solution = sampleSolution(fingerprint = "fp_c2"))) }
            delay(30L)
            coord.onQuestionChanged("fp_next_question")
            val res = deferred.await()
            assertTrue(res is AnswerSelectionOutcome.Cancelled)
            assertTrue(res.diagnostic.failureReason!!.contains("Question changed", ignoreCase = true))
        }

        // 3) Target application loses focus
        run {
            val gw = FakeInteractionGateway().apply {
                a11yOption = ClickTargetInspection("B) 6", Rect(120, 960, 480, 1080), packageName = "com.quiz.app")
            }
            val coord = AnswerSelectionCoordinator(gw, settleDelayMs = 200L, retryDelayMs = 0L)
            val deferred = async { coord.attemptAutoSelect(sampleInput(solution = sampleSolution(fingerprint = "fp_c3"))) }
            delay(30L)
            gw.focusState = ExternalFocusState(focusedPackage = "com.android.launcher", isExternalAppFocused = true)
            coord.onTargetFocusLost("com.android.launcher")
            val res = deferred.await()
            assertTrue(res is AnswerSelectionOutcome.Cancelled)
            assertTrue(res.diagnostic.failureReason!!.contains("lost focus", ignoreCase = true))
        }

        // 4) Answer becomes invalid
        run {
            val gw = FakeInteractionGateway().apply {
                a11yOption = ClickTargetInspection("B) 6", Rect(120, 960, 480, 1080), packageName = "com.quiz.app")
            }
            val coord = AnswerSelectionCoordinator(gw, settleDelayMs = 200L, retryDelayMs = 0L)
            val deferred = async { coord.attemptAutoSelect(sampleInput(solution = sampleSolution(fingerprint = "fp_c4"))) }
            delay(30L)
            coord.onAnswerInvalidated("User edited expression")
            val res = deferred.await()
            assertTrue(res is AnswerSelectionOutcome.Cancelled)
            assertTrue(res.diagnostic.failureReason!!.contains("User edited expression"))
        }
    }

    @Test
    fun `scanner ui exposes explicit auto select toggle status and diagnostics`() {
        var toggledState = true
        val diag = AnswerSelectionDiagnostic(
            status = AutoSelectStatus.VERIFIED,
            questionFingerprint = "fp_18_div_3_abc",
            answerText = "B) 6",
            targetScreenCoords = "(300, 1020) px [120,960 - 480,1080]",
            targetWindowCoords = "win (300, 900) px [120,840 - 480,960]",
            targetDpCoords = "(100.0, 340.0) dp @ 3.00x",
            attemptCount = 1,
            attemptResult = "ACTION_CLICK_DISPATCHED",
            verificationResult = "VERIFIED_OPTION_SELECTED",
            failureReason = null
        )

        composeRule.setContent {
            MaterialTheme {
                ScannerScreen(
                    scannerSnapshot = ScannerUiSnapshot(
                        status = ScannerStatus.RESULT_FOUND,
                        autoSelectStatus = AutoSelectStatus.VERIFIED,
                        autoSelectDiagnostic = diag
                    ),
                    manualInput = "",
                    manualError = null,
                    activeSolution = null,
                    hasOverlayPermission = true,
                    hasNotificationPermission = true,
                    hasAccessibilityPermission = true,
                    autoSelectEnabled = toggledState,
                    scanIntervalSeconds = 5,
                    onStartScanning = {},
                    onPauseResume = {},
                    onStopScanning = {},
                    onScanNow = {},
                    onRequestOverlayPermission = {},
                    onRequestNotificationPermission = {},
                    onRequestAccessibilityPermission = {},
                    onManualInputChange = {},
                    onAppendToken = {},
                    onSolveManual = {},
                    onAutoSelectChange = { toggledState = it },
                    onCopyAnswer = {},
                    onCorrectOcrExpression = {}
                )
            }
        }

        composeRule.onNodeWithTag("scanner_list")
            .performScrollToNode(hasTestTag("auto_select_control_card"))
        composeRule.onNodeWithTag("auto_select_control_card").assertIsDisplayed()
        composeRule.onNodeWithTag("scanner_auto_select_switch").assertIsDisplayed()
        composeRule.onNodeWithTag("scanner_auto_select_status").assertIsDisplayed()
        composeRule.onNodeWithTag("scanner_auto_select_diagnostics").assertIsDisplayed()
        composeRule.onNodeWithText("Answer: B) 6").assertIsDisplayed()
        composeRule.onNodeWithTag("scanner_auto_select_switch").performClick()
        assertFalse(toggledState)
    }
}
