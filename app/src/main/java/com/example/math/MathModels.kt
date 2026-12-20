package com.example.math

import com.example.knowledge.QuestionCandidate
import com.example.knowledge.QuizErrorType
import com.example.knowledge.VerificationStatus

/**
 * Source of a solved question or expression.
 */
enum class ProblemSource {
    SCREEN_SCAN,
    MANUAL
}

/**
 * Academic and general quiz subjects classified by QuizPilot.
 */
enum class SubjectCategory(val displayName: String) {
    AUTO("Auto"),
    MATHEMATICS("Mathematics"),
    PHYSICS("Physics"),
    CHEMISTRY("Chemistry"),
    BIOLOGY("Biology"),
    SCIENCE("Science"),
    HISTORY("History"),
    GEOGRAPHY("Geography"),
    CIVICS("Civics"),
    POLITICAL_SCIENCE("Political Science"),
    ECONOMICS("Economics"),
    GENERAL_KNOWLEDGE("General Knowledge"),
    COMPUTER_SCIENCE("Computer Science"),
    ENVIRONMENTAL_SCIENCE("Environmental Science"),
    ASTRONOMY("Astronomy"),
    LITERATURE("Literature"),
    GRAMMAR("Grammar"),
    LANGUAGE("Language"),
    CURRENT_AFFAIRS("Current Affairs"),
    ACADEMIC_GENERAL("Academic / General")
}

/**
 * Format/structure of the detected or entered question.
 */
enum class QuestionType(val displayName: String) {
    NUMERICAL("Numerical / Expression"),
    MCQ("Multiple Choice"),
    TRUE_FALSE("True / False"),
    FILL_IN_BLANKS("Fill in the Blanks"),
    ASSERTION_REASON("Assertion & Reason"),
    MATCH_FOLLOWING("Match the Following"),
    DEFINITION("Definition / Concept"),
    DIRECT_FACTUAL("Direct Factual"),
    SHORT_ANSWER("Short Answer"),
    LONG_ANSWER("Structured Answer"),
    VISUAL_DIAGRAM("Diagram / Chart / Map")
}

/**
 * Public verifiable source citation (used when online Wikimedia lookup is enabled).
 */
data class SourceReference(
    val title: String,
    val url: String,
    val publisher: String,
    val licenseNote: String = ""
)

/**
 * Immutable result returned by [MathEngine] and [com.example.knowledge.QuizSolverCoordinator].
 */
sealed interface MathSolveResult {
    data class Success(
        val rawInput: String,
        val interpretedExpression: String,
        val answer: String,
        val exactFraction: String? = null,
        val steps: List<String>,
        val confidence: Float? = null,
        val source: ProblemSource = ProblemSource.MANUAL,
        val isEquation: Boolean = false,
        val subject: SubjectCategory = SubjectCategory.MATHEMATICS,
        val questionType: QuestionType = QuestionType.NUMERICAL,
        val explanation: String? = null,
        val sources: List<SourceReference> = emptyList(),
        val isUncertain: Boolean = false,
        val verificationNote: String? = null,
        val isOnlineResult: Boolean = false,
        val verificationStatus: VerificationStatus = VerificationStatus.LOCAL_DETERMINISTIC,
        val fingerprint: String? = null,
        val fromCache: Boolean = false,
        val providerUsed: String? = null,
        val originalRecognizedExpression: String? = null
    ) : MathSolveResult

    data class Failure(
        val rawInput: String,
        val interpretedExpression: String?,
        val reason: String,
        val subject: SubjectCategory = SubjectCategory.MATHEMATICS,
        val questionType: QuestionType = QuestionType.NUMERICAL,
        val needsManualReview: Boolean = false,
        val errorType: QuizErrorType? = null,
        val candidates: List<QuestionCandidate> = emptyList(),
        val fingerprint: String? = null,
        val originalRecognizedExpression: String? = null
    ) : MathSolveResult
}
