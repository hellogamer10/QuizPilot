package com.example.scanner

/**
 * Validates mathematical OCR outputs before solving so misreads like `"7 + 7"` -> `"547/25"`
 * are caught, retried with enhanced contrast preprocessing, and surfaced for confirmation
 * rather than silently rewritten or answered incorrectly.
 */
object MathOcrValidator {

    data class ValidationReport(
        val averageConfidence: Float,
        val isLowConfidence: Boolean,
        val needsUserConfirmation: Boolean,
        val warningMessage: String? = null,
        val flaggedTokens: List<String> = emptyList()
    )

    data class ExpressionValidationResult(
        val isValid: Boolean,
        val errorMessage: String? = null,
        val warningMessage: String? = null
    )

    private val SUSPICIOUS_FRACTION_REGEX = Regex("""(?:\(\()?(\d{2,})\s*\)*\s*/\s*\(*(\d{2,})(?:\)\))?""")
    private val MISSING_OPERATOR_PAIR_REGEX = Regex("""^\s*(\d+)\s+(\d+)\s*$""")
    private val EXPLICIT_BINARY_OP_REGEX = Regex("""\d\s*[+\-−×÷*/^]\s*\d""")
    private val DOUBLE_OPERATOR_REGEX = Regex("""[+×÷*/]{2,}|\d\s*[+×÷*/]\s*[+×÷*/=]\s*\d""")
    private val TRAILING_OPERATOR_REGEX = Regex("""^\s*.*\d\s*[+×÷*/−]\s*$""")
    private val LEADING_BINARY_OP_REGEX = Regex("""^\s*[×÷*/^=]\s*\d.*$""")
    private val AMBIGUOUS_COLON_MATH_REGEX = Regex("""\d+\s*:\s*\d+(?:\s*=\s*\d+)?""")
    private val LETTER_DIGIT_CONFUSION_REGEX = Regex("""(?<=\d)[OlIS](?=\d|[+\-−×÷*/=])|(?<=[+\-−×÷*/=])[OlIS](?=\d)""")
    private val STRANGE_DECIMAL_REGEX = Regex("""\d+\.\d+\.\d+""")

    fun evaluate(
        rawLines: List<String>,
        mergedOrSyntheticLines: List<String>,
        lineConfidences: Map<String, Float>,
        operatorAmbiguityWarnings: List<String> = emptyList()
    ): ValidationReport {
        val questionRelevantValues = rawLines.mapNotNull { line ->
            val trimmed = line.trim()
            val conf = lineConfidences[line] ?: lineConfidences[trimmed]
            val isShortDecorativeLabel = trimmed.length <= 10 &&
                trimmed.none { it.isDigit() } &&
                !EXPLICIT_BINARY_OP_REGEX.containsMatchIn(trimmed)
            if (conf != null && conf in 0f..1f && !isShortDecorativeLabel) conf else null
        }
        val confValues = if (questionRelevantValues.isNotEmpty()) {
            questionRelevantValues
        } else {
            lineConfidences.values.filter { it in 0f..1f }
        }
        val avgConf = if (confValues.isNotEmpty()) confValues.average().toFloat() else 0.72f
        val flagged = mutableListOf<String>()
        var warning: String? = operatorAmbiguityWarnings.firstOrNull()
        if (operatorAmbiguityWarnings.isNotEmpty()) {
            flagged += operatorAmbiguityWarnings
        }

        val allLines = (rawLines + mergedOrSyntheticLines).distinct()

        // 1. Flag suspicious fabricated or improbable multi-digit fractions (e.g. 547/25 when no bar existed)
        val rawHasSimpleOp = rawLines.any { EXPLICIT_BINARY_OP_REGEX.containsMatchIn(it) && !it.contains("/") }
        for (line in allLines) {
            val fracMatch = SUSPICIOUS_FRACTION_REGEX.find(line)
            if (fracMatch != null) {
                val conf = lineConfidences[line] ?: avgConf
                val num = fracMatch.groupValues[1]
                val den = fracMatch.groupValues[2]
                val isSynthetic = line.startsWith("((") && line.endsWith("))")
                val rawContainsSlash = rawLines.any { it.contains("$num/$den") || it.contains("$num / $den") }
                if (isSynthetic && !rawContainsSlash) {
                    flagged += line
                    warning = warning ?: "Suspicious fraction \"$num/$den\" detected without a clear bar — please confirm."
                } else if (rawHasSimpleOp && conf < 0.85f) {
                    flagged += line
                    warning = warning ?: "Ambiguous fraction \"$num/$den\" alongside operator expression — please confirm."
                } else if ((num.length >= 3 || den.length >= 2) && conf < 0.78f) {
                    flagged += line
                    warning = warning ?: "Low-confidence fraction \"$num/$den\" — please verify digits."
                }
            }

            if (DOUBLE_OPERATOR_REGEX.containsMatchIn(line)) {
                flagged += line
                warning = warning ?: "Repeated math operator detected in \"$line\" — please confirm."
            }

            if (STRANGE_DECIMAL_REGEX.containsMatchIn(line)) {
                flagged += line
                warning = warning ?: "Malformed decimal number in \"$line\" — please confirm."
            }

            if (LETTER_DIGIT_CONFUSION_REGEX.containsMatchIn(line)) {
                flagged += line
                warning = warning ?: "Possible letter/digit confusion in \"$line\" — please confirm."
            }

            if (TRAILING_OPERATOR_REGEX.matches(line) || LEADING_BINARY_OP_REGEX.matches(line)) {
                flagged += line
                warning = warning ?: "Incomplete expression \"$line\" — please recapture or edit."
            }
        }

        // 2. Detect short numeric lines where an operator like +, -, ×, ÷ may have been dropped (e.g. "7 7")
        for (line in rawLines) {
            if (MISSING_OPERATOR_PAIR_REGEX.matches(line.trim())) {
                val conf = lineConfidences[line] ?: avgConf
                if (conf < 0.86f) {
                    flagged += line
                    warning = warning ?: "Missing operator in \"${line.trim()}\" — please confirm expression."
                }
            }
        }

        val isLowConf = avgConf < LOW_CONFIDENCE_THRESHOLD || flagged.isNotEmpty()
        val needsConfirm = avgConf < CONFIRMATION_THRESHOLD || flagged.isNotEmpty()
        return ValidationReport(
            averageConfidence = avgConf.coerceIn(0f, 1f),
            isLowConfidence = isLowConf,
            needsUserConfirmation = needsConfirm,
            warningMessage = warning,
            flaggedTokens = flagged.distinct()
        )
    }

    /**
     * Pre-solve structural validation for direct mathematical expressions so incomplete or
     * ambiguous expressions fail with a helpful review message instead of silently producing
     * a wrong result.
     */
    fun validateBeforeSolving(rawExpression: String): ExpressionValidationResult {
        val trimmed = rawExpression.trim()
        if (trimmed.isEmpty()) {
            return ExpressionValidationResult(false, "No expression provided.")
        }

        // Check balanced parentheses
        var depth = 0
        for (ch in trimmed) {
            when (ch) {
                '(', '[', '{' -> depth++
                ')', ']', '}' -> {
                    depth--
                    if (depth < 0) {
                        return ExpressionValidationResult(
                            isValid = false,
                            errorMessage = "Unmatched closing bracket in \"$trimmed\". Please edit or recapture."
                        )
                    }
                }
            }
        }
        if (depth != 0) {
            return ExpressionValidationResult(
                isValid = false,
                errorMessage = "Unclosed opening bracket in \"$trimmed\". Please edit or recapture."
            )
        }

        if (DOUBLE_OPERATOR_REGEX.containsMatchIn(trimmed)) {
            return ExpressionValidationResult(
                isValid = false,
                errorMessage = "Ambiguous repeated operator in \"$trimmed\". Please confirm expression."
            )
        }

        // Strip trailing `= ?` or `=` when checking dangling operator
        val withoutBlankEq = trimmed
            .replace(Regex("""\s*=?\s*(?:\?+|_+)\s*$"""), "")
            .trim()
            .removeSuffix("=")
            .trim()

        if (TRAILING_OPERATOR_REGEX.matches(withoutBlankEq) || LEADING_BINARY_OP_REGEX.matches(withoutBlankEq)) {
            return ExpressionValidationResult(
                isValid = false,
                errorMessage = "Incomplete mathematical expression \"$trimmed\". Please recapture or complete it."
            )
        }

        if (STRANGE_DECIMAL_REGEX.containsMatchIn(withoutBlankEq)) {
            return ExpressionValidationResult(
                isValid = false,
                errorMessage = "Malformed decimal number in \"$trimmed\". Please verify digits."
            )
        }

        val pureNumericWarning = if (AMBIGUOUS_COLON_MATH_REGEX.containsMatchIn(withoutBlankEq) &&
            !withoutBlankEq.contains("ratio", ignoreCase = true)
        ) {
            "Colon detected in \"$trimmed\" — verify whether this is a ratio or division ('÷')."
        } else null

        return ExpressionValidationResult(
            isValid = true,
            warningMessage = pureNumericWarning
        )
    }

    /**
     * Guard used by stacked-fraction builder: never invent `((num)/(den))` when the tokens
     * look like a misread simple expression (e.g. `"547"` over `"25"` without a confirmed bar)
     * or when any operand is multi-digit junk from separate UI rows.
     */
    fun isPlausibleStackedFraction(
        numText: String,
        denText: String,
        hasHorizontalBarEvidence: Boolean,
        numConfidence: Float,
        denConfidence: Float
    ): Boolean {
        val n = numText.trim()
        val d = denText.trim()
        if (n.isEmpty() || d.isEmpty()) return false
        if (n.length > 4 || d.length > 4) return false
        if (d == "0") return false
        // Without an actual horizontal fraction bar between numerator and denominator,
        // NEVER fabricate a fraction from vertically stacked numbers (prevents 547/25 false positives).
        if (!hasHorizontalBarEvidence) return false
        if (numConfidence < 0.55f || denConfidence < 0.55f) return false
        return true
    }

    /**
     * Chooses the better OCR pass between primary and contrast-enhanced retry.
     */
    fun scoreOcrPass(
        lines: List<String>,
        report: ValidationReport
    ): Float {
        if (lines.isEmpty()) return -1f
        val base = report.averageConfidence * 100f
        val penalty = report.flaggedTokens.size * 22f
        val operatorBonus = if (lines.any { EXPLICIT_BINARY_OP_REGEX.containsMatchIn(it) }) 8f else 0f
        val divisionBonus = if (lines.any { it.contains('÷') }) 6f else 0f
        return base - penalty + operatorBonus + divisionBonus
    }

    const val LOW_CONFIDENCE_THRESHOLD = 0.72f
    const val CONFIRMATION_THRESHOLD = 0.65f
}
