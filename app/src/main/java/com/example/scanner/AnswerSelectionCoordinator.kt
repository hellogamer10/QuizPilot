package com.example.scanner

import android.graphics.Rect
import android.graphics.RectF
import com.example.knowledge.VerificationStatus
import com.example.math.MathSolveResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.security.MessageDigest
import java.util.Locale
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.ensureActive
import kotlin.math.abs

data class ExternalFocusState(
    val focusedPackage: String? = null,
    val focusedWindowBoundsScreen: Rect? = null,
    val isExternalAppFocused: Boolean = false
)

data class ClickTargetInspection(
    val matchedLabel: String,
    val boundsInScreen: Rect,
    val windowBoundsInScreen: Rect? = null,
    val packageName: String? = null,
    val isSelectedOrChecked: Boolean = false,
    val isClickable: Boolean = true,
    val isEnabled: Boolean = true,
    val nodeSignature: String? = null,
    val score: Int = 0
)

data class PostClickWindowObservation(
    val stillFocused: Boolean,
    val focusedPackage: String? = null,
    val targetStillPresent: Boolean = false,
    val targetNowSelectedOrChecked: Boolean = false,
    val targetStillEnabled: Boolean = true,
    val observedQuestionTextChanged: Boolean = false,
    val observedScreenTextSignature: String? = null
)

enum class ScreenFrameChangeResult {
    CHANGED,
    UNCHANGED,
    UNAVAILABLE
}

data class AnswerTargetCandidate(
    val matchedText: String,
    val screenBounds: Rect,
    val windowBounds: Rect,
    val dpBounds: RectF,
    val targetScreenX: Float,
    val targetScreenY: Float,
    val windowLocalX: Float,
    val windowLocalY: Float,
    val targetDpX: Float,
    val targetDpY: Float,
    val targetPackageName: String?,
    val targetWindowBoundsScreen: Rect?,
    val a11yInspection: ClickTargetInspection? = null,
    val preClickScreenSignature: String? = null,
    val preClickQuestionText: String = "",
    val score: Int = 0
)

interface AnswerInteractionGateway {
    fun isAutoSelectEnabled(): Boolean
    fun isAccessibilityConnected(): Boolean
    fun isQuizPilotInForeground(): Boolean
    fun getCurrentScreenMetrics(): ScreenMetricsSnapshot
    fun getOverlayVisibleRectsScreen(): List<Rect>
    fun getExternalFocusState(): ExternalFocusState
    fun findMatchingAccessibilityOption(
        solution: MathSolveResult.Success,
        questionScreenRect: Rect?,
        overlayScreenRects: List<Rect>,
        preferredScreenPoint: Pair<Float, Float>? = null
    ): ClickTargetInspection?

    suspend fun performNodeClick(target: ClickTargetInspection): Boolean
    suspend fun performGestureTap(
        screenX: Float,
        screenY: Float,
        overlayScreenRects: List<Rect>
    ): Boolean

    fun observePostClickState(
        solution: MathSolveResult.Success,
        target: AnswerTargetCandidate,
        questionScreenRect: Rect?,
        overlayScreenRects: List<Rect>
    ): PostClickWindowObservation

    suspend fun checkFrameChangedAfterClick(
        target: AnswerTargetCandidate,
        expectedFingerprint: String
    ): ScreenFrameChangeResult = ScreenFrameChangeResult.UNAVAILABLE
}

sealed interface AnswerSelectionOutcome {
    val diagnostic: AnswerSelectionDiagnostic

    data class Verified(
        val selectedLabel: String,
        override val diagnostic: AnswerSelectionDiagnostic
    ) : AnswerSelectionOutcome

    data class DuplicateBlocked(
        override val diagnostic: AnswerSelectionDiagnostic
    ) : AnswerSelectionOutcome

    data class Ineligible(
        override val diagnostic: AnswerSelectionDiagnostic
    ) : AnswerSelectionOutcome

    data class Cancelled(
        override val diagnostic: AnswerSelectionDiagnostic
    ) : AnswerSelectionOutcome

    data class Failed(
        override val diagnostic: AnswerSelectionDiagnostic
    ) : AnswerSelectionOutcome
}

data class SelectionInputSnapshot(
    val solution: MathSolveResult.Success,
    val ocrLines: List<Pair<String, Rect?>>,
    val answerTokens: List<OcrBoxedText>,
    val questionBoxInBitmap: Rect?,
    val bitmapWidth: Int,
    val bitmapHeight: Int,
    val ocrAverageConfidence: Float,
    val isOcrLowConfidence: Boolean,
    val needsUserConfirmation: Boolean,
    val hasAmbiguousOperator: Boolean = false,
    val preClickScreenSignature: String? = null,
    val isAnswerValid: Boolean = true
)

/**
 * Coordinates user-controlled, confidence-gated, orientation-aware, verified, and cancellable
 * automatic answer selection.
 *
 * Guarantees:
 * - Starts only after OCR confirmation checks and answer verification have succeeded.
 * - Resolves screen, window, and dp coordinates strictly independently from floating overlay position.
 * - Enforces single-flight & per-fingerprint duplicate prevention + bounded retries ([MAX_ATTEMPTS]).
 * - Cancels immediately when Auto-Select is disabled, the question changes, the answer becomes invalid,
 *   the target app loses focus, orientation changes, or verification fails.
 * - Records full diagnostics for every attempt, verification outcome, cancellation, and failure.
 */
class AnswerSelectionCoordinator(
    private val gateway: AnswerInteractionGateway,
    private val analysisController: ScreenAnalysisController = ScreenAnalysisController(),
    private val settleDelayMs: Long = DEFAULT_SETTLE_DELAY_MS,
    private val retryDelayMs: Long = DEFAULT_RETRY_DELAY_MS,
    private val minOcrConfidence: Float = MIN_OCR_CONFIDENCE,
    private val minSolutionConfidence: Float = MIN_SOLUTION_CONFIDENCE,
    private val onDiagnosticUpdated: (AnswerSelectionDiagnostic) -> Unit = {}
) {
    private val _latestDiagnostic = MutableStateFlow(AnswerSelectionDiagnostic())
    val latestDiagnostic: StateFlow<AnswerSelectionDiagnostic> = _latestDiagnostic.asStateFlow()

    private val lock = Any()
    private val verifiedFingerprints = LinkedHashSet<String>()
    private val exhaustedFingerprints = LinkedHashSet<String>()

    @Volatile
    private var activeFingerprint: String? = null

    @Volatile
    private var cancellationReason: String? = null

    @Volatile
    private var currentObservedQuestionFingerprint: String? = null

    @Volatile
    private var answerInvalidated: Boolean = false

    fun onAutoSelectToggled(enabled: Boolean) {
        if (!enabled) {
            synchronized(lock) {
                cancellationReason = "Auto Select disabled by user"
                exhaustedFingerprints.clear()
            }
            val current = _latestDiagnostic.value
            val updated = if (activeFingerprint != null ||
                current.status == AutoSelectStatus.SELECTING ||
                current.status == AutoSelectStatus.VERIFYING
            ) {
                current.copy(
                    status = AutoSelectStatus.CANCELLED,
                    verificationResult = "CANCELLED",
                    failureReason = "Auto Select disabled by user",
                    timestampMillis = System.currentTimeMillis()
                )
            } else {
                current.copy(
                    status = AutoSelectStatus.DISABLED,
                    failureReason = null,
                    timestampMillis = System.currentTimeMillis()
                )
            }
            emitDiagnostic(updated)
        } else {
            synchronized(lock) {
                cancellationReason = null
                exhaustedFingerprints.clear()
            }
            val nextStatus = if (gateway.isAccessibilityConnected()) {
                AutoSelectStatus.READY
            } else {
                AutoSelectStatus.NEEDS_PERMISSION
            }
            emitDiagnostic(
                _latestDiagnostic.value.copy(
                    status = nextStatus,
                    failureReason = null,
                    timestampMillis = System.currentTimeMillis()
                )
            )
        }
    }

    fun onQuestionChanged(newFingerprint: String?) {
        val normalized = newFingerprint?.takeIf { it.isNotBlank() }
        synchronized(lock) {
            val prevObserved = currentObservedQuestionFingerprint
            currentObservedQuestionFingerprint = normalized
            if (activeFingerprint != null && normalized != null && normalized != activeFingerprint) {
                cancellationReason = "Question changed during selection"
            } else if (prevObserved != null && normalized != null && normalized != prevObserved) {
                exhaustedFingerprints.remove(prevObserved)
            }
        }
    }

    fun onAnswerInvalidated(reason: String = "Answer became invalid") {
        synchronized(lock) {
            answerInvalidated = true
            if (activeFingerprint != null) {
                cancellationReason = reason
            }
        }
    }

    fun onTargetFocusLost(newPackageName: String?) {
        synchronized(lock) {
            if (activeFingerprint != null) {
                cancellationReason = if (newPackageName.isNullOrBlank()) {
                    "Target application lost focus"
                } else {
                    "Target application lost focus ($newPackageName)"
                }
            }
        }
    }

    fun resetFingerprintState(fingerprint: String? = null) {
        synchronized(lock) {
            if (fingerprint.isNullOrBlank()) {
                verifiedFingerprints.clear()
                exhaustedFingerprints.clear()
            } else {
                verifiedFingerprints.remove(fingerprint)
                exhaustedFingerprints.remove(fingerprint)
            }
            cancellationReason = null
            answerInvalidated = false
        }
    }

    suspend fun attemptAutoSelect(input: SelectionInputSnapshot): AnswerSelectionOutcome {
        val fingerprint = resolveQuestionFingerprint(input.solution, input.ocrLines)
        val answerText = input.solution.answer.trim()

        synchronized(lock) {
            currentObservedQuestionFingerprint = fingerprint
            answerInvalidated = !input.isAnswerValid
            if (cancellationReason?.startsWith("Question changed") == true ||
                cancellationReason?.startsWith("Answer became invalid") == true ||
                cancellationReason?.startsWith("Target application lost focus") == true
            ) {
                cancellationReason = null
            }
        }

        // 1. User toggle & permission & verification/confidence gate
        val gateError = checkEligibility(input, fingerprint)
        if (gateError != null) {
            val (status, reason) = gateError
            val diag = AnswerSelectionDiagnostic(
                status = status,
                questionFingerprint = fingerprint,
                answerText = answerText,
                attemptResult = "SKIPPED",
                verificationResult = "NOT_VERIFIED",
                failureReason = reason
            )
            emitDiagnostic(diag)
            return if (status == AutoSelectStatus.CANCELLED) {
                AnswerSelectionOutcome.Cancelled(diag)
            } else {
                AnswerSelectionOutcome.Ineligible(diag)
            }
        }

        // 2. Duplicate / exhausted prevention
        synchronized(lock) {
            if (verifiedFingerprints.contains(fingerprint)) {
                val diag = AnswerSelectionDiagnostic(
                    status = AutoSelectStatus.VERIFIED,
                    questionFingerprint = fingerprint,
                    answerText = answerText,
                    targetScreenCoords = _latestDiagnostic.value.targetScreenCoords,
                    targetWindowCoords = _latestDiagnostic.value.targetWindowCoords,
                    targetDpCoords = _latestDiagnostic.value.targetDpCoords,
                    targetScreenX = _latestDiagnostic.value.targetScreenX,
                    targetScreenY = _latestDiagnostic.value.targetScreenY,
                    targetScreenBounds = _latestDiagnostic.value.targetScreenBounds,
                    targetPackageName = _latestDiagnostic.value.targetPackageName,
                    attemptCount = _latestDiagnostic.value.attemptCount,
                    attemptResult = "DUPLICATE_PREVENTED",
                    verificationResult = "ALREADY_VERIFIED",
                    failureReason = null
                )
                return AnswerSelectionOutcome.DuplicateBlocked(diag)
            }
            if (exhaustedFingerprints.contains(fingerprint)) {
                val diag = AnswerSelectionDiagnostic(
                    status = AutoSelectStatus.FAILED,
                    questionFingerprint = fingerprint,
                    answerText = answerText,
                    attemptResult = "SKIPPED_RETRY_LIMIT_REACHED",
                    verificationResult = "UNVERIFIED",
                    failureReason = "Selection previously failed verification for this question; retry limit enforced."
                )
                emitDiagnostic(diag)
                return AnswerSelectionOutcome.DuplicateBlocked(diag)
            }
            if (activeFingerprint != null) {
                val diag = AnswerSelectionDiagnostic(
                    status = AutoSelectStatus.CANCELLED,
                    questionFingerprint = fingerprint,
                    answerText = answerText,
                    attemptResult = "SKIPPED_IN_FLIGHT",
                    verificationResult = "NOT_VERIFIED",
                    failureReason = "Another selection attempt is currently in progress."
                )
                return AnswerSelectionOutcome.Cancelled(diag)
            }
            activeFingerprint = fingerprint
        }

        try {
            // Check immediate cancellation before resolving target
            checkActiveCancellation(fingerprint, input.bitmapWidth, input.bitmapHeight)?.let { reason ->
                return buildCancelled(fingerprint, answerText, target = null, attemptCount = 0, reason = reason)
            }

            // 3. Target & coordinate resolution
            val targetResolution = resolveTargetCandidate(input)
            if (targetResolution.candidate == null) {
                val failReason = targetResolution.failureReason ?: "Matching answer option could not be located on screen."
                val diag = AnswerSelectionDiagnostic(
                    status = AutoSelectStatus.FAILED,
                    questionFingerprint = fingerprint,
                    answerText = answerText,
                    targetPackageName = gateway.getExternalFocusState().focusedPackage,
                    attemptCount = 0,
                    attemptResult = "TARGET_NOT_RESOLVED",
                    verificationResult = "NOT_VERIFIED",
                    failureReason = failReason
                )
                emitDiagnostic(diag)
                return AnswerSelectionOutcome.Failed(diag)
            }

            val candidate = targetResolution.candidate
            val initialFocusPkg = candidate.targetPackageName

            // Pre-compute coordinate strings for diagnostics
            val screenCoordsLabel = formatScreenCoords(candidate.targetScreenX, candidate.targetScreenY, candidate.screenBounds)
            val windowCoordsLabel = formatWindowCoords(candidate.windowLocalX, candidate.windowLocalY, candidate.windowBounds)
            val dpCoordsLabel = formatDpCoords(candidate.targetDpX, candidate.targetDpY, gateway.getCurrentScreenMetrics().density)

            var lastAttemptResult = "NOT_ATTEMPTED"
            var lastVerificationResult = "NOT_VERIFIED"
            var lastFailureReason: String? = null
            var attemptsPerformed = 0

            val questionScreenRect = CoordinateConverter.bitmapRectToScreenRect(
                bitmapRect = input.questionBoxInBitmap,
                bitmapWidth = input.bitmapWidth,
                bitmapHeight = input.bitmapHeight,
                metrics = gateway.getCurrentScreenMetrics()
            )

            // 4. Controlled click + verification with strict bounded retry (MAX_ATTEMPTS = 2)
            for (attempt in 1..MAX_ATTEMPTS) {
                checkActiveCancellation(
                    expectedFingerprint = fingerprint,
                    bitmapWidth = input.bitmapWidth,
                    bitmapHeight = input.bitmapHeight,
                    expectedFocusPackage = initialFocusPkg
                )?.let { reason ->
                    return buildCancelled(
                        fingerprint = fingerprint,
                        answerText = answerText,
                        target = candidate,
                        attemptCount = attemptsPerformed,
                        attemptResult = lastAttemptResult,
                        reason = reason
                    )
                }

                attemptsPerformed = attempt
                val useNodeClickFirst = if (attempt == 1) {
                    val insp = candidate.a11yInspection
                    insp != null && insp.isClickable && insp.isEnabled
                } else {
                    // On safe retry, switch strategy if node click failed/ignored -> gesture tap, or vice versa
                    !lastAttemptResult.startsWith("ACTION_CLICK") && candidate.a11yInspection?.let { it.isClickable && it.isEnabled } == true
                }

                emitDiagnostic(
                    AnswerSelectionDiagnostic(
                        status = AutoSelectStatus.SELECTING,
                        questionFingerprint = fingerprint,
                        answerText = candidate.matchedText,
                        targetScreenCoords = screenCoordsLabel,
                        targetWindowCoords = windowCoordsLabel,
                        targetDpCoords = dpCoordsLabel,
                        targetScreenX = candidate.targetScreenX,
                        targetScreenY = candidate.targetScreenY,
                        targetScreenBounds = Rect(candidate.screenBounds),
                        targetPackageName = candidate.targetPackageName,
                        attemptCount = attemptsPerformed,
                        attemptResult = if (useNodeClickFirst) "DISPATCHING_ACTION_CLICK" else "DISPATCHING_GESTURE_TAP",
                        verificationResult = "PENDING",
                        failureReason = null
                    )
                )

                val overlayRects = gateway.getOverlayVisibleRectsScreen()
                if (isPointInsideAnyRect(candidate.targetScreenX, candidate.targetScreenY, overlayRects)) {
                    val reason = "Cancelled: Floating overlay now overlaps target option coordinates"
                    return buildCancelled(fingerprint, answerText, candidate, attemptsPerformed, "BLOCKED_BY_OVERLAY", reason)
                }

                val dispatched = if (useNodeClickFirst && candidate.a11yInspection != null) {
                    val ok = gateway.performNodeClick(candidate.a11yInspection)
                    lastAttemptResult = if (ok) "ACTION_CLICK_DISPATCHED" else "ACTION_CLICK_REJECTED"
                    ok
                } else {
                    val ok = gateway.performGestureTap(candidate.targetScreenX, candidate.targetScreenY, overlayRects)
                    lastAttemptResult = if (ok) "GESTURE_TAP_DISPATCHED" else "GESTURE_TAP_REJECTED"
                    ok
                }

                checkActiveCancellation(
                    expectedFingerprint = fingerprint,
                    bitmapWidth = input.bitmapWidth,
                    bitmapHeight = input.bitmapHeight,
                    expectedFocusPackage = initialFocusPkg
                )?.let { reason ->
                    return buildCancelled(fingerprint, answerText, candidate, attemptsPerformed, lastAttemptResult, reason)
                }

                emitDiagnostic(
                    AnswerSelectionDiagnostic(
                        status = AutoSelectStatus.VERIFYING,
                        questionFingerprint = fingerprint,
                        answerText = candidate.matchedText,
                        targetScreenCoords = screenCoordsLabel,
                        targetWindowCoords = windowCoordsLabel,
                        targetDpCoords = dpCoordsLabel,
                        targetScreenX = candidate.targetScreenX,
                        targetScreenY = candidate.targetScreenY,
                        targetScreenBounds = Rect(candidate.screenBounds),
                        targetPackageName = candidate.targetPackageName,
                        attemptCount = attemptsPerformed,
                        attemptResult = lastAttemptResult,
                        verificationResult = "CHECKING",
                        failureReason = null
                    )
                )

                if (settleDelayMs > 0L) {
                    delay(settleDelayMs)
                }

                checkActiveCancellation(
                    expectedFingerprint = fingerprint,
                    bitmapWidth = input.bitmapWidth,
                    bitmapHeight = input.bitmapHeight,
                    expectedFocusPackage = initialFocusPkg
                )?.let { reason ->
                    return buildCancelled(fingerprint, answerText, candidate, attemptsPerformed, lastAttemptResult, reason)
                }

                val post = gateway.observePostClickState(
                    solution = input.solution,
                    target = candidate,
                    questionScreenRect = questionScreenRect,
                    overlayScreenRects = gateway.getOverlayVisibleRectsScreen()
                )

                if (!post.stillFocused) {
                    return buildCancelled(
                        fingerprint = fingerprint,
                        answerText = answerText,
                        target = candidate,
                        attemptCount = attemptsPerformed,
                        attemptResult = lastAttemptResult,
                        reason = "Cancelled: Target application lost focus after click (${post.focusedPackage ?: "unknown"})"
                    )
                }

                val verification = evaluatePostClickVerification(
                    candidate = candidate,
                    dispatched = dispatched,
                    post = post,
                    expectedFingerprint = fingerprint
                )

                lastVerificationResult = verification.outcomeCode
                if (verification.verified) {
                    synchronized(lock) {
                        recordVerifiedLocked(fingerprint)
                    }
                    val verifiedDiag = AnswerSelectionDiagnostic(
                        status = AutoSelectStatus.VERIFIED,
                        questionFingerprint = fingerprint,
                        answerText = candidate.matchedText,
                        targetScreenCoords = screenCoordsLabel,
                        targetWindowCoords = windowCoordsLabel,
                        targetDpCoords = dpCoordsLabel,
                        targetScreenX = candidate.targetScreenX,
                        targetScreenY = candidate.targetScreenY,
                        targetScreenBounds = Rect(candidate.screenBounds),
                        targetPackageName = candidate.targetPackageName,
                        attemptCount = attemptsPerformed,
                        attemptResult = lastAttemptResult,
                        verificationResult = lastVerificationResult,
                        failureReason = null
                    )
                    emitDiagnostic(verifiedDiag)
                    return AnswerSelectionOutcome.Verified(candidate.matchedText, verifiedDiag)
                }

                lastFailureReason = verification.failureReason
                if (attempt < MAX_ATTEMPTS) {
                    if (retryDelayMs > 0L) {
                        delay(retryDelayMs)
                    }
                    // Before retrying, ensure screen did not rotate or option become disabled permanently
                    checkActiveCancellation(
                        expectedFingerprint = fingerprint,
                        bitmapWidth = input.bitmapWidth,
                        bitmapHeight = input.bitmapHeight,
                        expectedFocusPackage = initialFocusPkg
                    )?.let { reason ->
                        return buildCancelled(fingerprint, answerText, candidate, attemptsPerformed, lastAttemptResult, reason)
                    }
                    if (!post.targetStillEnabled) {
                        lastFailureReason = "Target option became disabled or non-interactive."
                        break
                    }
                }
            }

            synchronized(lock) {
                recordExhaustedLocked(fingerprint)
            }
            val finalReason = lastFailureReason ?: "Selection could not be verified after $attemptsPerformed attempt(s)."
            val failedDiag = AnswerSelectionDiagnostic(
                status = AutoSelectStatus.FAILED,
                questionFingerprint = fingerprint,
                answerText = candidate.matchedText,
                targetScreenCoords = screenCoordsLabel,
                targetWindowCoords = windowCoordsLabel,
                targetDpCoords = dpCoordsLabel,
                targetScreenX = candidate.targetScreenX,
                targetScreenY = candidate.targetScreenY,
                targetScreenBounds = Rect(candidate.screenBounds),
                targetPackageName = candidate.targetPackageName,
                attemptCount = attemptsPerformed,
                attemptResult = lastAttemptResult,
                verificationResult = lastVerificationResult,
                failureReason = finalReason
            )
            emitDiagnostic(failedDiag)
            return AnswerSelectionOutcome.Failed(failedDiag)
        } catch (ce: CancellationException) {
            val diag = AnswerSelectionDiagnostic(
                status = AutoSelectStatus.CANCELLED,
                questionFingerprint = fingerprint,
                answerText = answerText,
                attemptResult = "CANCELLED",
                verificationResult = "CANCELLED",
                failureReason = cancellationReason ?: "Selection coroutine cancelled"
            )
            emitDiagnostic(diag)
            throw ce
        } finally {
            synchronized(lock) {
                if (activeFingerprint == fingerprint) {
                    activeFingerprint = null
                }
            }
        }
    }

    private fun checkEligibility(
        input: SelectionInputSnapshot,
        fingerprint: String
    ): Pair<AutoSelectStatus, String>? {
        if (!gateway.isAutoSelectEnabled()) {
            return AutoSelectStatus.DISABLED to "Auto Select is disabled."
        }
        if (!gateway.isAccessibilityConnected()) {
            return AutoSelectStatus.NEEDS_PERMISSION to "QuizPilot Accessibility service is not enabled."
        }
        if (gateway.isQuizPilotInForeground()) {
            return AutoSelectStatus.CANCELLED to "Target application is not focused (QuizPilot is in foreground)."
        }
        if (!input.isAnswerValid || input.solution.answer.isBlank()) {
            return AutoSelectStatus.AWAITING_VERIFICATION to "Answer is invalid or empty."
        }
        if (input.needsUserConfirmation || input.hasAmbiguousOperator) {
            return AutoSelectStatus.AWAITING_VERIFICATION to "OCR requires confirmation or detected ambiguous operators — auto-select blocked."
        }
        if (input.isOcrLowConfidence || input.ocrAverageConfidence < minOcrConfidence) {
            val pct = (input.ocrAverageConfidence * 100f).toInt()
            return AutoSelectStatus.AWAITING_VERIFICATION to "Insufficient OCR confidence ($pct% < ${(minOcrConfidence * 100f).toInt()}%) — auto-select blocked."
        }
        if (input.solution.isUncertain || input.solution.verificationStatus == VerificationStatus.DISAGREEMENT_UNCERTAIN) {
            return AutoSelectStatus.AWAITING_VERIFICATION to "Answer verification is uncertain — auto-select blocked."
        }
        val solConf = input.solution.confidence ?: 1f
        if (solConf < minSolutionConfidence) {
            val pct = (solConf * 100f).toInt()
            return AutoSelectStatus.AWAITING_VERIFICATION to "Insufficient answer confidence ($pct% < ${(minSolutionConfidence * 100f).toInt()}%) — auto-select blocked."
        }
        if (fingerprint.isBlank()) {
            return AutoSelectStatus.FAILED to "Question fingerprint missing."
        }
        return null
    }

    private suspend fun checkActiveCancellation(
        expectedFingerprint: String,
        bitmapWidth: Int,
        bitmapHeight: Int,
        expectedFocusPackage: String? = null
    ): String? {
        coroutineContext.ensureActive()
        synchronized(lock) {
            cancellationReason?.let { return it }
            if (answerInvalidated) return "Cancelled: Answer became invalid"
            val curQ = currentObservedQuestionFingerprint
            if (curQ != null && curQ != expectedFingerprint) {
                return "Cancelled: Question changed"
            }
        }
        if (!gateway.isAutoSelectEnabled()) {
            return "Cancelled: User disabled Auto Select"
        }
        if (!gateway.isAccessibilityConnected()) {
            return "Cancelled: Accessibility service disconnected"
        }
        if (gateway.isQuizPilotInForeground()) {
            return "Cancelled: Target application lost focus (QuizPilot active)"
        }
        val focus = gateway.getExternalFocusState()
        if (!focus.isExternalAppFocused) {
            return "Cancelled: Target application lost focus"
        }
        if (expectedFocusPackage != null && focus.focusedPackage != null && focus.focusedPackage != expectedFocusPackage) {
            return "Cancelled: Target application switched (${focus.focusedPackage})"
        }
        val metricsNow = gateway.getCurrentScreenMetrics()
        if (!CoordinateConverter.isOrientationCompatible(bitmapWidth, bitmapHeight, metricsNow)) {
            return "Cancelled: Screen orientation or dimensions changed"
        }
        return null
    }

    private data class TargetResolutionResult(
        val candidate: AnswerTargetCandidate? = null,
        val failureReason: String? = null
    )

    private fun resolveTargetCandidate(input: SelectionInputSnapshot): TargetResolutionResult {
        val metrics = gateway.getCurrentScreenMetrics()
        if (!CoordinateConverter.isOrientationCompatible(input.bitmapWidth, input.bitmapHeight, metrics)) {
            return TargetResolutionResult(failureReason = "Capture frame orientation no longer matches current display.")
        }

        val focus = gateway.getExternalFocusState()
        if (!focus.isExternalAppFocused) {
            return TargetResolutionResult(failureReason = "No focused external target application window.")
        }

        val overlayRects = gateway.getOverlayVisibleRectsScreen()
        val overlaySnap = OverlayBoundsSnapshot(
            visibleRectsScreen = overlayRects,
            isVisible = overlayRects.isNotEmpty()
        )
        val ocrMatch = analysisController.resolveAnswerTarget(
            solution = input.solution,
            questionBoxInBitmap = input.questionBoxInBitmap,
            tokens = input.answerTokens,
            bitmapWidth = input.bitmapWidth,
            bitmapHeight = input.bitmapHeight,
            metrics = metrics,
            overlayBounds = overlaySnap
        )
        if (ocrMatch != null && ocrMatch.hasAmbiguousRunnerUp) {
            return TargetResolutionResult(failureReason = "Multiple identical answer options matched ambiguously on screen.")
        }

        val questionScreenRect = CoordinateConverter.bitmapRectToScreenRect(
            bitmapRect = input.questionBoxInBitmap,
            bitmapWidth = input.bitmapWidth,
            bitmapHeight = input.bitmapHeight,
            metrics = metrics
        )
        val preferredPt = ocrMatch?.let { it.screenX to it.screenY }
        val a11yTarget = gateway.findMatchingAccessibilityOption(
            solution = input.solution,
            questionScreenRect = questionScreenRect,
            overlayScreenRects = overlayRects,
            preferredScreenPoint = preferredPt
        )

        val resolvedBounds: Rect?
        val matchedLabel: String
        val targetPackage: String?
        val windowBounds: Rect?
        val score: Int

        when {
            a11yTarget != null && a11yTarget.boundsInScreen.width() > 2 && a11yTarget.boundsInScreen.height() > 2 -> {
                resolvedBounds = Rect(a11yTarget.boundsInScreen)
                matchedLabel = ocrMatch?.matchedText?.takeIf { it.isNotBlank() } ?: a11yTarget.matchedLabel
                targetPackage = a11yTarget.packageName ?: focus.focusedPackage
                windowBounds = a11yTarget.windowBoundsInScreen ?: focus.focusedWindowBoundsScreen
                score = maxOf(a11yTarget.score, ocrMatch?.score ?: 0)
            }
            ocrMatch != null -> {
                resolvedBounds = if (ocrMatch.screenBounds.width() > 0 && ocrMatch.screenBounds.height() > 0) {
                    Rect(ocrMatch.screenBounds)
                } else {
                    CoordinateConverter.bitmapRectToScreenRect(
                        bitmapRect = ocrMatch.captureRect,
                        bitmapWidth = input.bitmapWidth,
                        bitmapHeight = input.bitmapHeight,
                        metrics = metrics
                    )
                }
                matchedLabel = ocrMatch.matchedText
                targetPackage = focus.focusedPackage
                windowBounds = focus.focusedWindowBoundsScreen
                score = ocrMatch.score
            }
            else -> {
                return TargetResolutionResult(
                    failureReason = "No matching option found on screen for answer \"${input.solution.answer}\"."
                )
            }
        }

        if (resolvedBounds == null || resolvedBounds.width() <= 0 || resolvedBounds.height() <= 0) {
            return TargetResolutionResult(failureReason = "Resolved answer option has invalid empty bounds.")
        }

        val tapX = resolvedBounds.exactCenterX()
        val tapY = resolvedBounds.exactCenterY()

        // Ensure safe distance from screen edges using density-independent margin
        val minMarginPx = CoordinateConverter.dpToScreenPx(2f, metrics.density)
        if (!metrics.containsScreenPoint(tapX, tapY) ||
            tapX < minMarginPx || tapX > metrics.rawWidthPx - minMarginPx ||
            tapY < minMarginPx || tapY > metrics.rawHeightPx - minMarginPx
        ) {
            return TargetResolutionResult(failureReason = "Target option coordinates ($tapX, $tapY) fall outside safe screen bounds.")
        }

        if (windowBounds != null && !windowBounds.isEmpty && !windowBounds.contains(tapX.toInt(), tapY.toInt())) {
            return TargetResolutionResult(
                failureReason = "Target option ($tapX, $tapY) lies outside focused app window $windowBounds."
            )
        }

        if (isPointInsideAnyRect(tapX, tapY, overlayRects)) {
            return TargetResolutionResult(failureReason = "Target option overlaps QuizPilot floating overlay.")
        }

        if (questionScreenRect != null && questionScreenRect.contains(tapX.toInt(), tapY.toInt())) {
            return TargetResolutionResult(failureReason = "Target coordinates fall inside question stem bounds.")
        }

        val winRect = CoordinateConverter.screenRectToWindowRect(resolvedBounds, windowBounds)
        val (winX, winY) = CoordinateConverter.screenPointToWindowPoint(tapX, tapY, windowBounds)
        val dpRect = CoordinateConverter.screenRectToDpRect(resolvedBounds, metrics)
        val (dpX, dpY) = CoordinateConverter.screenPointToDpPoint(tapX, tapY, metrics)

        val primaryQuestionText = input.ocrLines.firstOrNull()?.first?.trim()
            ?: input.solution.rawInput.trim()

        return TargetResolutionResult(
            candidate = AnswerTargetCandidate(
                matchedText = matchedLabel,
                screenBounds = resolvedBounds,
                windowBounds = winRect,
                dpBounds = dpRect,
                targetScreenX = tapX,
                targetScreenY = tapY,
                windowLocalX = winX,
                windowLocalY = winY,
                targetDpX = dpX,
                targetDpY = dpY,
                targetPackageName = targetPackage,
                targetWindowBoundsScreen = windowBounds,
                a11yInspection = a11yTarget,
                preClickScreenSignature = input.preClickScreenSignature,
                preClickQuestionText = primaryQuestionText,
                score = score
            )
        )
    }

    private data class PostVerificationDecision(
        val verified: Boolean,
        val outcomeCode: String,
        val failureReason: String? = null
    )

    private suspend fun evaluatePostClickVerification(
        candidate: AnswerTargetCandidate,
        dispatched: Boolean,
        post: PostClickWindowObservation,
        expectedFingerprint: String
    ): PostVerificationDecision {
        if (post.targetNowSelectedOrChecked) {
            return PostVerificationDecision(
                verified = true,
                outcomeCode = "VERIFIED_OPTION_SELECTED"
            )
        }
        if (post.observedQuestionTextChanged) {
            return PostVerificationDecision(
                verified = true,
                outcomeCode = "VERIFIED_QUESTION_CHANGED"
            )
        }
        if (candidate.a11yInspection != null && !post.targetStillPresent) {
            // Option disappeared after click in native/compose accessibility tree (question advanced or drawer closed)
            return PostVerificationDecision(
                verified = true,
                outcomeCode = "VERIFIED_QUESTION_CHANGED"
            )
        }
        if (candidate.a11yInspection == null) {
            // Non-accessibility canvas / WebView: check frame diff / question change if supported
            when (gateway.checkFrameChangedAfterClick(candidate, expectedFingerprint)) {
                ScreenFrameChangeResult.CHANGED -> {
                    return PostVerificationDecision(
                        verified = true,
                        outcomeCode = "VERIFIED_SCREEN_UPDATED"
                    )
                }
                ScreenFrameChangeResult.UNCHANGED -> {
                    return PostVerificationDecision(
                        verified = false,
                        outcomeCode = if (dispatched) "APP_REJECTED_INTERACTION" else "DISPATCH_FAILED",
                        failureReason = if (dispatched) {
                            "Target app ignored click: screen and question remained unchanged."
                        } else {
                            "Touch gesture dispatch failed and screen remained unchanged."
                        }
                    )
                }
                ScreenFrameChangeResult.UNAVAILABLE -> {
                    return PostVerificationDecision(
                        verified = false,
                        outcomeCode = if (dispatched) "UNVERIFIED_NO_STATE_CHANGE" else "DISPATCH_FAILED",
                        failureReason = "Selection could not be verified: no option state or question change observed."
                    )
                }
            }
        }
        val reason = if (!dispatched) {
            "App rejected or failed click dispatch; option remains unselected."
        } else if (!post.targetStillEnabled) {
            "Target option became disabled without entering selected state."
        } else {
            "Target option remained unselected and question remained unchanged."
        }
        return PostVerificationDecision(
            verified = false,
            outcomeCode = "APP_REJECTED_INTERACTION",
            failureReason = reason
        )
    }

    private fun buildCancelled(
        fingerprint: String,
        answerText: String,
        target: AnswerTargetCandidate?,
        attemptCount: Int,
        attemptResult: String = "CANCELLED",
        reason: String
    ): AnswerSelectionOutcome.Cancelled {
        val density = gateway.getCurrentScreenMetrics().density
        val diag = AnswerSelectionDiagnostic(
            status = AutoSelectStatus.CANCELLED,
            questionFingerprint = fingerprint,
            answerText = target?.matchedText ?: answerText,
            targetScreenCoords = target?.let { formatScreenCoords(it.targetScreenX, it.targetScreenY, it.screenBounds) } ?: "",
            targetWindowCoords = target?.let { formatWindowCoords(it.windowLocalX, it.windowLocalY, it.windowBounds) } ?: "",
            targetDpCoords = target?.let { formatDpCoords(it.targetDpX, it.targetDpY, density) } ?: "",
            targetScreenX = target?.targetScreenX ?: Float.NaN,
            targetScreenY = target?.targetScreenY ?: Float.NaN,
            targetScreenBounds = target?.screenBounds?.let { Rect(it) },
            targetPackageName = target?.targetPackageName,
            attemptCount = attemptCount,
            attemptResult = attemptResult,
            verificationResult = "CANCELLED",
            failureReason = reason
        )
        emitDiagnostic(diag)
        return AnswerSelectionOutcome.Cancelled(diag)
    }

    private fun recordVerifiedLocked(fingerprint: String) {
        verifiedFingerprints.add(fingerprint)
        exhaustedFingerprints.remove(fingerprint)
        while (verifiedFingerprints.size > MAX_TRACKED_FINGERPRINTS) {
            val first = verifiedFingerprints.firstOrNull() ?: break
            verifiedFingerprints.remove(first)
        }
    }

    private fun recordExhaustedLocked(fingerprint: String) {
        exhaustedFingerprints.add(fingerprint)
        while (exhaustedFingerprints.size > MAX_TRACKED_FINGERPRINTS) {
            val first = exhaustedFingerprints.firstOrNull() ?: break
            exhaustedFingerprints.remove(first)
        }
    }

    private fun emitDiagnostic(diag: AnswerSelectionDiagnostic) {
        _latestDiagnostic.value = diag
        onDiagnosticUpdated(diag)
    }

    private fun isPointInsideAnyRect(x: Float, y: Float, rects: List<Rect>): Boolean {
        val xi = x.toInt()
        val yi = y.toInt()
        return rects.any { it.contains(xi, yi) }
    }

    private fun resolveQuestionFingerprint(
        solution: MathSolveResult.Success,
        ocrLines: List<Pair<String, Rect?>>
    ): String {
        solution.fingerprint?.takeIf { it.isNotBlank() }?.let { return it }
        val raw = "${solution.interpretedExpression}|${solution.answer}|${ocrLines.firstOrNull()?.first.orEmpty()}"
        val digest = MessageDigest.getInstance("SHA-256").digest(raw.toByteArray())
        return digest.take(12).joinToString("") { "%02x".format(it) }
    }

    private fun formatScreenCoords(x: Float, y: Float, bounds: Rect): String {
        return String.format(
            Locale.US,
            "(%d, %d) px [%d,%d - %d,%d]",
            x.toInt(),
            y.toInt(),
            bounds.left,
            bounds.top,
            bounds.right,
            bounds.bottom
        )
    }

    private fun formatWindowCoords(x: Float, y: Float, bounds: Rect): String {
        return String.format(
            Locale.US,
            "win (%d, %d) px [%d,%d - %d,%d]",
            x.toInt(),
            y.toInt(),
            bounds.left,
            bounds.top,
            bounds.right,
            bounds.bottom
        )
    }

    private fun formatDpCoords(xDp: Float, yDp: Float, density: Float): String {
        return String.format(
            Locale.US,
            "(%.1f, %.1f) dp @ %.2fx",
            xDp,
            yDp,
            abs(density)
        )
    }

    companion object {
        const val MIN_OCR_CONFIDENCE = 0.70f
        const val MIN_SOLUTION_CONFIDENCE = 0.70f
        const val MAX_ATTEMPTS = 2
        const val DEFAULT_SETTLE_DELAY_MS = 180L
        const val DEFAULT_RETRY_DELAY_MS = 120L
        private const val MAX_TRACKED_FINGERPRINTS = 16
    }
}
