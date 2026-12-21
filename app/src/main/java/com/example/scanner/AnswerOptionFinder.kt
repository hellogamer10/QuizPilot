package com.example.scanner

import android.graphics.Rect
import com.example.math.ExactNumber
import com.example.math.MathSolveResult
import com.example.math.Rational
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

data class OcrBoxedText(
    val text: String,
    val boundingBox: Rect?,
    val isStandaloneElement: Boolean = false,
    val parentLineText: String? = null
)

data class AnswerMatch(
    val matchedText: String,
    val captureRect: Rect,
    val screenX: Float,
    val screenY: Float,
    val score: Int,
    val screenBounds: Rect = Rect(),
    val hasAmbiguousRunnerUp: Boolean = false
)

data class TargetAnswerSpec(
    val exactStrings: Set<String>,
    val numericValue: Double?,
    val booleanText: String?,
    val preferredOptionLabel: String? = null
)

/**
 * Matches a solved [MathSolveResult.Success] against on-screen OCR tokens/lines
 * (such as multiple-choice answer buttons, True/False, or text/numeric options) or Accessibility node texts,
 * excluding the question stem's own bounding box and QuizPilot's floating overlay rects.
 */
object AnswerOptionFinder {

    private val OPTION_PREFIX = Regex("""^(?:\(?([A-Da-d])\s*[.):\]=]\s*|([A-Da-d])\s+(?=[+\-−]?\d))""")
    private val LEADING_LETTER_CAPTURE = Regex("""^\(?([A-Da-d])\s*[.):\]=]\s*""")
    private val NUMERIC_PREFIX = Regex("""^(?:\(?([1-4])\s*[):\]=]\s*|([1-4])\.\s+)""")
    private val ANY_OPTION_LABEL_CAPTURE = Regex("""^(?:\(?([A-Da-d])\s*[.):\]=]\s*|\(?([1-4])\s*[):\]=]\s*|([1-4])\.\s+)""")
    private val EQUALS_PREFIX = Regex("""^=\s*""")
    private val SURROUNDING_BRACKETS = Regex("""^[\[(\{]|[\])\}.,]$""")
    private val QUESTION_NUMBER_MARKER = Regex("""^\d{1,2}\.$""")
    private val SIMPLE_NUMBER = Regex("""^[+-]?\d+(?:\.\d+)?$""")
    private val SIMPLE_FRACTION = Regex("""^([+-]?\d+)\s*/\s*(\d+)$""")
    private val MIXED_FRACTION = Regex("""^([+-]?\d+)\s+(\d+)\s*/\s*(\d+)$""")
    private val SIMPLE_VAR_VALUE = Regex("""^[a-zA-Z]\s*=\s*(.+)$""")
    private val TRAILING_UNIT_SUFFIX = Regex(
        """(?:\s*(?:km/hr|km/h|m/s|cm/s|mph|°c|°f|°k|cm²|m²|km²|cm³|m³|cm2|m2|cm3|m3|kg|mg|km|cm|mm|hrs?|min|sec|kcal|cal|kpa|pa|mol|ohm|khz|mhz|hz|kj|kw|ml|units?|[°cfghjlmnvwkΩ]))+$""",
        RegexOption.IGNORE_CASE
    )
    private val CHROME_PARENT_LINE = Regex(
        """\b(?:score|level|lives|timer|pts|xp|coins|page|streak|progress|quizpilot|correct|wrong)\b""",
        RegexOption.IGNORE_CASE
    )

    fun findBestAnswerOption(
        solution: MathSolveResult.Success,
        questionBox: Rect?,
        tokens: List<OcrBoxedText>,
        bitmapWidth: Int,
        bitmapHeight: Int,
        screenWidth: Int,
        screenHeight: Int,
        overlayScreenRect: Rect? = null,
        overlayScreenRects: List<Rect> = listOfNotNull(overlayScreenRect)
    ): AnswerMatch? {
        if (bitmapWidth <= 0 || bitmapHeight <= 0 || screenWidth <= 0 || screenHeight <= 0) {
            return null
        }

        val metrics = ScreenMetricsSnapshot(
            rawWidthPx = screenWidth,
            rawHeightPx = screenHeight,
            captureWidthPx = bitmapWidth,
            captureHeightPx = bitmapHeight
        )
        // Revalidate aspect ratio & orientation to reject stale frames after orientation/screen rotation
        if (!CoordinateConverter.isOrientationCompatible(bitmapWidth, bitmapHeight, metrics)) {
            return null
        }

        val target = buildTargetSpec(solution) ?: return null
        val scaleX = screenWidth.toFloat() / bitmapWidth.toFloat()
        val scaleY = screenHeight.toFloat() / bitmapHeight.toFloat()

        val candidates = ArrayList<AnswerMatch>()

        for (token in tokens) {
            val box = token.boundingBox ?: continue
            if (box.width() <= 2 || box.height() <= 2) continue
            if (isOverlappingQuestion(box, questionBox)) continue

            val screenBounds = CoordinateConverter.bitmapRectToScreenRect(
                bitmapRect = box,
                bitmapWidth = bitmapWidth,
                bitmapHeight = bitmapHeight,
                metrics = metrics
            ) ?: continue

            val screenX = (box.centerX() * scaleX).coerceIn(0f, screenWidth.toFloat())
            val screenY = (box.centerY() * scaleY).coerceIn(0f, screenHeight.toFloat())
            if (screenX < 4f || screenX > screenWidth - 4f || screenY < 4f || screenY > screenHeight - 4f) {
                continue
            }
            if (isInsideAnyOverlayRect(screenX.toInt(), screenY.toInt(), overlayScreenRects)) {
                continue
            }

            if (!matchesTarget(token.text, target)) continue

            var score = 10
            val parentLine = token.parentLineText?.trim()
            if (parentLine != null && CHROME_PARENT_LINE.containsMatchIn(parentLine)) {
                // Skip score/timer/page counters unless this line literally is an explicit A)-D) choice
                if (!LEADING_LETTER_CAPTURE.containsMatchIn(parentLine)) {
                    score -= 60
                }
            }
            if (QUESTION_NUMBER_MARKER.matches(token.text.trim())) {
                score -= 35
            }

            if (token.isStandaloneElement) {
                val cleanOptionContext = parentLine == null ||
                    LEADING_LETTER_CAPTURE.containsMatchIn(parentLine) ||
                    parentLine.length <= 28
                score += if (cleanOptionContext) 25 else 6
            }

            // Score option prefix match against preferredOptionLabel (e.g. "B) 60")
            val tokenOrParentPrefix = extractOptionLetter(token.text)
                ?: parentLine?.let { extractOptionLetter(it) }
            if (target.preferredOptionLabel != null && tokenOrParentPrefix != null) {
                if (tokenOrParentPrefix.equals(target.preferredOptionLabel, ignoreCase = true)) {
                    score += 40
                } else {
                    score -= 35
                }
            } else if (tokenOrParentPrefix != null) {
                score += 12
            }

            if (questionBox != null) {
                if (box.top >= questionBox.bottom - (questionBox.height() / 4)) {
                    score += 30
                } else if (box.bottom <= questionBox.top) {
                    score -= 12
                }
            }
            val relHeight = box.height().toFloat() / bitmapHeight.toFloat()
            if (relHeight in 0.014f..0.18f) score += 15

            if (score > 0) {
                candidates.add(
                    AnswerMatch(
                        matchedText = token.text.trim(),
                        captureRect = Rect(box),
                        screenX = screenX,
                        screenY = screenY,
                        score = score,
                        screenBounds = screenBounds
                    )
                )
            }
        }

        if (candidates.isEmpty()) return null
        val sorted = candidates.sortedByDescending { it.score }
        val best = sorted.first()
        val distinctRunnerUp = sorted.drop(1).firstOrNull { other ->
            !Rect.intersects(best.screenBounds, other.screenBounds)
        }
        val ambiguousTie = distinctRunnerUp != null &&
            (best.score - distinctRunnerUp.score) <= 2
        return best.copy(hasAmbiguousRunnerUp = ambiguousTie)
    }

    private fun isInsideAnyOverlayRect(x: Int, y: Int, rects: List<Rect>): Boolean {
        for (rect in rects) {
            if (rect.contains(x, y)) return true
        }
        return false
    }

    fun extractOptionLetter(text: String): String? {
        val m = LEADING_LETTER_CAPTURE.find(text.trim()) ?: return null
        return m.groupValues[1].uppercase().takeIf { it.isNotEmpty() }
    }

    fun extractOptionLabel(text: String): String? {
        val m = ANY_OPTION_LABEL_CAPTURE.find(text.trim()) ?: return null
        return sequenceOf(1, 2, 3)
            .mapNotNull { idx -> m.groupValues.getOrNull(idx)?.takeIf { it.isNotEmpty() } }
            .firstOrNull()
            ?.uppercase()
    }

    fun countDistinctOptionCandidates(tokens: List<OcrBoxedText>, questionBox: Rect?): Int {
        val seenLabels = HashSet<String>()
        for (token in tokens) {
            val box = token.boundingBox
            if (box != null && isOverlappingQuestion(box, questionBox)) continue
            val lbl = extractOptionLabel(token.text)
            if (lbl != null) {
                seenLabels.add(lbl)
            }
        }
        return seenLabels.size
    }

    fun buildTargetSpec(solution: MathSolveResult.Success): TargetAnswerSpec? {
        var ans = solution.answer.trim()
        val preferredLetter = extractOptionLetter(ans)
        // If formatted as "B) Mitochondria", allow matching both "B) Mitochondria" and "Mitochondria"
        val optionStripped = OPTION_PREFIX.replace(ans, "").trim()

        if (optionStripped.startsWith("True", ignoreCase = true) || ans.startsWith("True", ignoreCase = true)) {
            return TargetAnswerSpec(setOf("true"), null, "true", preferredLetter)
        }
        if (optionStripped.startsWith("False", ignoreCase = true) || ans.startsWith("False", ignoreCase = true)) {
            return TargetAnswerSpec(setOf("false"), null, "false", preferredLetter)
        }
        if (ans.equals("Infinite solutions", ignoreCase = true) ||
            ans.equals("No solution", ignoreCase = true)
        ) {
            return TargetAnswerSpec(setOf(ans.lowercase()), null, null, preferredLetter)
        }

        val exactStrings = HashSet<String>()
        exactStrings.add(normalizeCompareString(ans))
        if (optionStripped.isNotEmpty() && optionStripped != ans) {
            exactStrings.add(normalizeCompareString(optionStripped))
            ans = optionStripped
        }

        val rhs = SIMPLE_VAR_VALUE.matchEntire(ans)?.groupValues?.get(1)?.trim() ?: ans
        if (rhs != ans) {
            exactStrings.add(normalizeCompareString(rhs))
        }

        val parenSplit = Regex("""^(.+?)\s*\(([^)]+)\)$""").matchEntire(rhs)
        val primaryPart = parenSplit?.groupValues?.get(1)?.trim() ?: rhs
        val secondaryPart = parenSplit?.groupValues?.get(2)?.trim()

        exactStrings.add(normalizeCompareString(primaryPart))
        if (secondaryPart != null) {
            exactStrings.add(normalizeCompareString(secondaryPart))
        }
        solution.exactFraction?.let { frac ->
            exactStrings.add(normalizeCompareString(frac))
        }

        val numericValue = parseSimpleValue(secondaryPart ?: primaryPart)
            ?: parseSimpleValue(primaryPart)

        return TargetAnswerSpec(exactStrings, numericValue, null, preferredLetter)
    }

    fun matchesTarget(rawToken: String, target: TargetAnswerSpec): Boolean {
        var cleaned = rawToken.trim()
        if (cleaned.isEmpty() || cleaned.length > 72) return false

        val normalizedFull = normalizeCompareString(cleaned)
        if (target.exactStrings.contains(normalizedFull)) return true

        cleaned = cleaned
            .replace('−', '-')
            .replace('–', '-')
            .replace('—', '-')
            .replace(",", "")
            .trim()

        cleaned = OPTION_PREFIX.replace(cleaned, "").trim()
        cleaned = NUMERIC_PREFIX.replace(cleaned, "").trim()
        cleaned = EQUALS_PREFIX.replace(cleaned, "").trim()
        while (cleaned.length > 1 && SURROUNDING_BRACKETS.containsMatchIn(cleaned.take(1))) {
            cleaned = cleaned.drop(1).trim()
        }
        while (cleaned.length > 1 && SURROUNDING_BRACKETS.containsMatchIn(cleaned.takeLast(1))) {
            cleaned = cleaned.dropLast(1).trim()
        }
        if (cleaned.isEmpty()) return false

        if (target.booleanText != null) {
            return cleaned.equals(target.booleanText, ignoreCase = true)
        }

        val normalizedCmp = normalizeCompareString(cleaned)
        if (target.exactStrings.contains(normalizedCmp)) {
            return true
        }

        val varMatch = SIMPLE_VAR_VALUE.matchEntire(cleaned)
        if (varMatch != null) {
            val rhsClean = varMatch.groupValues[1].trim()
            if (target.exactStrings.contains(normalizeCompareString(rhsClean))) return true
            val rhsVal = parseSimpleValue(rhsClean)
            if (rhsVal != null && target.numericValue != null &&
                abs(rhsVal - target.numericValue) < 1e-6
            ) {
                return true
            }
        }

        val candidateVal = parseSimpleValue(cleaned) ?: return false
        val targetVal = target.numericValue ?: return false
        return abs(candidateVal - targetVal) < 1e-6
    }

    private fun parseSimpleValue(text: String): Double? {
        val withoutUnits = TRAILING_UNIT_SUFFIX.replace(text.replace(",", "").trim(), "").trim()
        if (withoutUnits.isEmpty()) return null

        MIXED_FRACTION.matchEntire(withoutUnits)?.let { mixed ->
            val whole = mixed.groupValues[1].toLongOrNull() ?: return null
            val num = mixed.groupValues[2].toLongOrNull() ?: return null
            val den = mixed.groupValues[3].toLongOrNull() ?: return null
            if (den == 0L) return null
            val sign = if (whole < 0L || withoutUnits.startsWith("-")) -1L else 1L
            val absWhole = abs(whole)
            return ExactNumber.fromRational(Rational(sign * (absWhole * den + num), den)).value
        }

        val compact = withoutUnits.replace(" ", "")
        if (SIMPLE_NUMBER.matches(compact)) {
            return compact.toDoubleOrNull()
        }
        val frac = SIMPLE_FRACTION.matchEntire(compact)
        if (frac != null) {
            val num = frac.groupValues[1].toLongOrNull() ?: return null
            val den = frac.groupValues[2].toLongOrNull() ?: return null
            if (den == 0L) return null
            return ExactNumber.fromRational(Rational(num, den)).value
        }
        return null
    }

    private fun normalizeCompareString(s: String): String {
        val mapped = buildString(s.length) {
            for (ch in s) {
                when (ch) {
                    '⁰', '₀' -> append('0')
                    '¹', '₁' -> append('1')
                    '²', '₂' -> append('2')
                    '³', '₃' -> append('3')
                    '⁴', '₄' -> append('4')
                    '⁵', '₅' -> append('5')
                    '⁶', '₆' -> append('6')
                    '⁷', '₇' -> append('7')
                    '⁸', '₈' -> append('8')
                    '⁹', '₉' -> append('9')
                    '−', '–', '—' -> append('-')
                    '½' -> append("1/2")
                    '¼' -> append("1/4")
                    '¾' -> append("3/4")
                    ',' -> Unit
                    else -> if (!ch.isWhitespace()) append(ch.lowercaseChar())
                }
            }
        }
        return mapped
    }

    private fun isOverlappingQuestion(box: Rect, questionBox: Rect?): Boolean {
        if (questionBox == null) return false
        val pad = max(2, questionBox.height() / 16)
        val expanded = Rect(
            questionBox.left - pad,
            questionBox.top - pad,
            questionBox.right + pad,
            questionBox.bottom + pad
        )
        if (expanded.contains(box.centerX(), box.centerY())) return true
        val interLeft = max(expanded.left, box.left)
        val interTop = max(expanded.top, box.top)
        val interRight = min(expanded.right, box.right)
        val interBottom = min(expanded.bottom, box.bottom)
        if (interLeft >= interRight || interTop >= interBottom) return false
        val interArea = (interRight - interLeft).toLong() * (interBottom - interTop).toLong()
        val boxArea = (box.width().toLong() * box.height().toLong()).coerceAtLeast(1L)
        return interArea.toFloat() / boxArea.toFloat() > 0.25f
    }
}
