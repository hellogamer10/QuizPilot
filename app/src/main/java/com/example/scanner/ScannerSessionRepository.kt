package com.example.scanner

import com.example.knowledge.QuestionCandidate
import com.example.math.MathSolveResult
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

enum class ScannerStatus {
    READY,
    REQUESTING_PERMISSION,
    SCANNING,
    RECOGNISING,
    SOLVING,
    RESULT_FOUND,
    NO_QUESTION_DETECTED,
    RECOGNITION_FAILED,
    PAUSED
}

data class ScannerUiSnapshot(
    val status: ScannerStatus = ScannerStatus.READY,
    val isCaptureActive: Boolean = false,
    val isPaused: Boolean = false,
    val isOverlayVisible: Boolean = false,
    val offlineOnlyMode: Boolean = false,
    val isInternetConnected: Boolean = true,
    val latestResult: MathSolveResult.Success? = null,
    val lastFailure: MathSolveResult.Failure? = null,
    val ambiguousCandidates: List<QuestionCandidate> = emptyList(),
    val detectedHighlights: List<String> = emptyList(),
    val statusDetail: String? = null,
    val lastSelectedAnswer: String? = null,
    val lastScanAtMillis: Long? = null,
    val lastOcrConfidence: Float? = null,
    val lastOcrWarning: String? = null,
    val activeSelectionMode: SelectionMode = SelectionMode.NONE,
    val needsQuestionConfirmation: Boolean = false,
    val autoSelectStatus: AutoSelectStatus = AutoSelectStatus.READY,
    val autoSelectDiagnostic: AnswerSelectionDiagnostic = AnswerSelectionDiagnostic()
)

/**
 * Shared in-memory session state between [ScreenCaptureService], [FloatingOverlayController],
 * and the Compose UI. Holds zero bitmaps or screenshots.
 */
class ScannerSessionRepository {
    private val _snapshot = MutableStateFlow(ScannerUiSnapshot())
    val snapshot: StateFlow<ScannerUiSnapshot> = _snapshot.asStateFlow()

    @Volatile
    var isAppInForeground: Boolean = false

    fun updateStatus(status: ScannerStatus, detail: String? = null) {
        _snapshot.update {
            it.copy(
                status = status,
                statusDetail = detail
            )
        }
    }

    fun setModeAndConnectivity(offlineOnly: Boolean, connected: Boolean) {
        _snapshot.update {
            it.copy(
                offlineOnlyMode = offlineOnly,
                isInternetConnected = connected
            )
        }
    }

    fun setCaptureActive(active: Boolean, paused: Boolean = false) {
        _snapshot.update {
            it.copy(
                isCaptureActive = active,
                isPaused = paused,
                lastSelectedAnswer = if (!active) null else it.lastSelectedAnswer,
                status = when {
                    !active -> ScannerStatus.READY
                    paused -> ScannerStatus.PAUSED
                    else -> ScannerStatus.SCANNING
                }
            )
        }
    }

    fun setOverlayVisible(visible: Boolean) {
        _snapshot.update { it.copy(isOverlayVisible = visible) }
    }

    fun publishSolution(
        result: MathSolveResult.Success,
        highlights: List<String>,
        statusDetail: String? = null
    ) {
        _snapshot.update {
            it.copy(
                status = ScannerStatus.RESULT_FOUND,
                latestResult = result,
                lastFailure = null,
                ambiguousCandidates = emptyList(),
                detectedHighlights = highlights.take(4),
                statusDetail = statusDetail,
                lastScanAtMillis = System.currentTimeMillis()
            )
        }
    }

    fun publishAmbiguousCandidates(candidates: List<QuestionCandidate>) {
        _snapshot.update {
            it.copy(
                status = ScannerStatus.RESULT_FOUND,
                ambiguousCandidates = candidates.take(3),
                lastFailure = null,
                detectedHighlights = candidates.map { c -> c.normalizedStem.take(48) },
                statusDetail = "Multiple questions detected on screen. Select which question to solve.",
                lastScanAtMillis = System.currentTimeMillis()
            )
        }
    }

    fun resetForNextCalculation(selectedAnswer: String) {
        _snapshot.update {
            it.copy(
                status = ScannerStatus.SCANNING,
                latestResult = null,
                lastFailure = null,
                ambiguousCandidates = emptyList(),
                detectedHighlights = emptyList(),
                lastSelectedAnswer = selectedAnswer,
                statusDetail = "Verified \"$selectedAnswer\" — calculating next from start...",
                lastScanAtMillis = System.currentTimeMillis()
            )
        }
    }

    fun publishSelectedOnly(selectedAnswer: String) {
        _snapshot.update {
            it.copy(
                lastSelectedAnswer = selectedAnswer,
                statusDetail = "Verified selection \"$selectedAnswer\" on screen."
            )
        }
    }

    fun updateAutoSelectDiagnostic(diagnostic: AnswerSelectionDiagnostic) {
        _snapshot.update {
            it.copy(
                autoSelectStatus = diagnostic.status,
                autoSelectDiagnostic = diagnostic
            )
        }
    }

    fun publishNoQuestionFound() {
        _snapshot.update {
            it.copy(
                status = ScannerStatus.NO_QUESTION_DETECTED,
                ambiguousCandidates = emptyList(),
                detectedHighlights = emptyList(),
                statusDetail = "No clear math or quiz question detected on screen.",
                lastScanAtMillis = System.currentTimeMillis()
            )
        }
    }

    fun publishTypedFailure(failure: MathSolveResult.Failure) {
        _snapshot.update {
            it.copy(
                status = ScannerStatus.RECOGNITION_FAILED,
                lastFailure = failure,
                ambiguousCandidates = emptyList(),
                statusDetail = failure.reason,
                lastScanAtMillis = System.currentTimeMillis()
            )
        }
    }

    fun publishFailure(reason: String) {
        _snapshot.update {
            it.copy(
                status = ScannerStatus.RECOGNITION_FAILED,
                statusDetail = reason,
                lastScanAtMillis = System.currentTimeMillis()
            )
        }
    }

    fun setManualOrCorrectedResult(result: MathSolveResult.Success) {
        _snapshot.update {
            it.copy(
                status = ScannerStatus.RESULT_FOUND,
                latestResult = result,
                lastFailure = null,
                ambiguousCandidates = emptyList(),
                statusDetail = null,
                lastScanAtMillis = System.currentTimeMillis()
            )
        }
    }

    fun updateOcrMetadata(confidence: Float?, warning: String?, needsConfirmation: Boolean) {
        _snapshot.update {
            it.copy(
                lastOcrConfidence = confidence,
                lastOcrWarning = warning,
                needsQuestionConfirmation = needsConfirmation
            )
        }
    }

    fun updateSelectionMode(mode: SelectionMode) {
        _snapshot.update { it.copy(activeSelectionMode = mode) }
    }

    fun publishAnswerNotHere() {
        _snapshot.update {
            it.copy(
                status = ScannerStatus.NO_QUESTION_DETECTED,
                latestResult = null,
                lastFailure = null,
                ambiguousCandidates = emptyList(),
                detectedHighlights = emptyList(),
                statusDetail = SelectionZoneManager.ANSWER_NOT_HERE_MESSAGE,
                lastScanAtMillis = System.currentTimeMillis()
            )
        }
    }

    fun trimTransientState() {
        _snapshot.update {
            it.copy(
                detectedHighlights = emptyList(),
                ambiguousCandidates = emptyList()
            )
        }
    }
}
