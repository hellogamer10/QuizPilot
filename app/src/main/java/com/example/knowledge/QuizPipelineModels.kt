package com.example.knowledge

import android.graphics.Rect
import com.example.math.MathNormalizer
import kotlin.math.abs
import kotlin.math.max

/**
 * Specific, user-facing failure categories so QuizPilot never collapses distinct errors
 * (Offline block vs No Internet vs Paid model blocked vs Rate limit) into generic messages.
 */
enum class QuizErrorType(val title: String) {
    NO_QUESTION_DETECTED("No Question Detected"),
    OCR_FAILED("Text Recognition Failed"),
    OFFLINE_SUBJECT_REQUIRES_ONLINE("Online Mode Required"),
    NO_INTERNET("No Internet Connection"),
    VISUAL_DIAGRAM_UNREADABLE("Diagram Required"),
    MATH_SYNTAX_UNSUPPORTED("Unsupported Math Syntax"),
    MULTIPLE_CANDIDATE_QUESTIONS("Multiple Questions Found"),
    IRRELEVANT_SEARCH_RESULTS("No Relevant Match"),
    NO_RELIABLE_ANSWER("No Verified Answer"),
    DISAGREEMENT_UNCERTAIN("Online Verification Disagreement"),
    MISSING_API_KEY("API Key Not Configured"),
    INVALID_API_KEY("Invalid API Key"),
    RATE_LIMIT_EXCEEDED("Rate Limit Reached"),
    FREE_QUOTA_EXHAUSTED("Free Quota Exhausted"),
    MODEL_UNAVAILABLE("Free Model Unavailable"),
    PAID_MODEL_BLOCKED("Paid Model Blocked"),
    PROVIDER_UNAVAILABLE("Provider Unavailable"),
    UNKNOWN_ERROR("Unable to Solve")
}

/**
 * Persistent question-cache lifecycle state machine (Part 8).
 */
enum class QuestionLifecycleState {
    DETECTED,
    PROCESSING,
    SOLVED,
    FAILED,
    INVALIDATED
}

/**
 * Truthfulness & provenance indicator displayed cleanly on result cards.
 */
enum class VerificationStatus(val badgeLabel: String) {
    LOCAL_DETERMINISTIC("Verified Locally"),
    LOCAL_AND_ONLINE_VERIFIED("Local + Online Verified"),
    ONLINE_PUBLIC_VERIFIED("Public Source Verified"),
    ONLINE_AI_ASSISTED("AI Assisted (Free Tier)"),
    DISAGREEMENT_UNCERTAIN("Check Needed (Disagreement)")
}

/**
 * Spatial OCR block candidate representing a coherent main question on screen.
 */
data class QuestionCandidate(
    val rawText: String,
    val normalizedStem: String,
    val score: Int,
    val boundingBox: Rect? = null,
    val confidence: Float? = null
)

/**
 * Cleans OCR recognition artifacts and obvious misspellings while strictly preserving
 * academic and mathematical meaning.
 */
object OcrTextCleaner {

    private val COMMON_OCR_TYPOS = listOf(
        Regex("""\bphotosynthes[li1]s\b""", RegexOption.IGNORE_CASE) to "photosynthesis",
        Regex("""\bpoten[t]?[i1]a[l1]\s+en[e3]rgy\b""", RegexOption.IGNORE_CASE) to "potential energy",
        Regex("""\bk[i1]net[i1]c\s+en[e3]rgy\b""", RegexOption.IGNORE_CASE) to "kinetic energy",
        Regex("""\beq[au][a]?t[i1]on\b""", RegexOption.IGNORE_CASE) to "equation",
        Regex("""\bavearge\b|\bav[e3]rage\b""", RegexOption.IGNORE_CASE) to "average",
        Regex("""\bm[i1]tochondr[i1]a\b""", RegexOption.IGNORE_CASE) to "mitochondria",
        Regex("""\bcarbn\s+d[i1]ox[i1]de\b""", RegexOption.IGNORE_CASE) to "carbon dioxide"
    )

    fun cleanPreservingMeaning(raw: String): String {
        if (raw.isBlank()) return ""
        var text = raw
            .replace("\r\n", "\n")
            .replace('\r', '\n')
            .replace('“', '"')
            .replace('”', '"')
            .replace('’', '\'')
            .replace('‘', '\'')
            .replace('—', '-')
            .replace('–', '-')
            .replace('\u00A0', ' ')

        // Normalize OCR spaced noise inside lines while keeping line breaks intact for MCQ options
        val cleanedLines = text.lines().mapNotNull { line ->
            var l = line.replace(Regex("""[ \t]+"""), " ").trim()
            if (l.isEmpty()) return@mapNotNull null

            // Fix common OCR symbol slips inside obvious numeric pairs only (e.g. "12 O km" -> "120 km", "5 x 12" -> "5 × 12")
            l = l.replace(Regex("""(?<=\d)\s*[xX]\s*(?=\d)"""), " × ")
            l = l.replace(Regex("""(?<=\d)[Oo](?=\d|\s*(?:km|m|cm|kg|g|hours?|hrs?|min|s)\b)"""), "0")
            for ((regex, replacement) in COMMON_OCR_TYPOS) {
                l = regex.replace(l) { match ->
                    val found = match.value
                    if (found.equals(replacement, ignoreCase = true)) {
                        found
                    } else if (found.firstOrNull()?.isUpperCase() == true) {
                        replacement.replaceFirstChar { it.uppercase() }
                    } else {
                        replacement
                    }
                }
            }
            l.trim()
        }
        return cleanedLines.joinToString("\n").trim()
    }
}

/**
 * Compares two math/numeric answers semantically across formatting differences
 * (e.g. "x = 5" vs "5", "0.5" vs "1/2", "60 km/h" vs "60 km/hr", "25.0" vs "25").
 */
object MathematicalAnswerComparator {

    fun areEquivalent(localAnswer: String, onlineAnswer: String): Boolean {
        val normA = normalizeAnswerToken(localAnswer)
        val normB = normalizeAnswerToken(onlineAnswer)
        if (normA.isEmpty() || normB.isEmpty()) return false
        if (normA == normB) return true

        val numA = extractNumericValue(normA)
        val numB = extractNumericValue(normB)
        if (numA != null && numB != null) {
            val scale = max(1.0, max(abs(numA), abs(numB)))
            if (abs(numA - numB) <= 1e-3 * scale) {
                return true
            }
        }
        return normA.contains(normB) || normB.contains(normA)
    }

    private fun normalizeAnswerToken(ans: String): String {
        var s = ans.trim()
            .replace(Regex("""^[A-Da-d]\s*[.):\]]\s*"""), "")
            .substringAfterLast('=')
            .lowercase()
            .replace(",", "")
            .replace("−", "-")
            .replace(Regex("""\s+"""), " ")
            .trim()
        s = MathNormalizer.normalize(s).lowercase().trim()
        return s
    }

    private fun extractNumericValue(s: String): Double? {
        val cleaned = s.replace(Regex("""[a-zA-Z°Ω/%]+$"""), "").trim()
        cleaned.toDoubleOrNull()?.let { return it }
        val fracMatch = Regex("""^(-?\d+(?:\.\d+)?)\s*/\s*(-?\d+(?:\.\d+)?)$""").matchEntire(cleaned)
        if (fracMatch != null) {
            val n = fracMatch.groupValues[1].toDoubleOrNull() ?: return null
            val d = fracMatch.groupValues[2].toDoubleOrNull() ?: return null
            if (d != 0.0) return n / d
        }
        val firstNum = Regex("""-?\d+(?:\.\d+)?""").find(cleaned)?.value?.toDoubleOrNull()
        return firstNum?.takeIf { cleaned.length - it.toString().length <= 8 }
    }
}
