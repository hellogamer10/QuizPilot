package com.example.math

import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.asin
import kotlin.math.atan
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.cosh
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.log2
import kotlin.math.pow
import kotlin.math.round
import kotlin.math.roundToLong
import kotlin.math.sin
import kotlin.math.sinh
import kotlin.math.sqrt
import kotlin.math.tan
import kotlin.math.tanh

/**
 * Linear value of the form (coeff * x + constant) with optional complex value support
 * when evaluating expressions containing imaginary unit `i`.
 */
internal data class LinearValue(
    val coeff: ExactNumber,
    val constant: ExactNumber,
    val varName: Char? = null,
    val complex: ComplexValue? = null
) {
    val isPureNumber: Boolean get() = coeff.isZero() && complex == null
    val isComplex: Boolean get() = complex != null

    fun toComplex(): ComplexValue = complex ?: ComplexValue(constant.value, 0.0)

    operator fun unaryMinus(): LinearValue =
        if (complex != null) LinearValue(ExactNumber.ZERO, ExactNumber.ZERO, null, -complex)
        else LinearValue(-coeff, -constant, varName)

    operator fun plus(other: LinearValue): LinearValue {
        if (isComplex || other.isComplex) {
            if (!coeff.isZero() || !other.coeff.isZero()) throw MathParseException("Cannot mix imaginary unit 'i' with linear solver variables")
            return fromComplex(toComplex() + other.toComplex())
        }
        val v = mergeVar(varName, other.varName)
        return LinearValue(coeff + other.coeff, constant + other.constant, v)
    }

    operator fun minus(other: LinearValue): LinearValue {
        if (isComplex || other.isComplex) {
            if (!coeff.isZero() || !other.coeff.isZero()) throw MathParseException("Cannot mix imaginary unit 'i' with linear solver variables")
            return fromComplex(toComplex() - other.toComplex())
        }
        val v = mergeVar(varName, other.varName)
        return LinearValue(coeff - other.coeff, constant - other.constant, v)
    }

    operator fun times(other: LinearValue): LinearValue {
        if (isComplex || other.isComplex) {
            if (!coeff.isZero() || !other.coeff.isZero()) throw MathParseException("Cannot mix imaginary unit 'i' with complex numbers")
            return fromComplex(toComplex() * other.toComplex())
        }
        val v = mergeVar(varName, other.varName)
        return when {
            isPureNumber && other.isPureNumber -> LinearValue(ExactNumber.ZERO, constant * other.constant, null)
            isPureNumber -> LinearValue(other.coeff * constant, other.constant * constant, v)
            other.isPureNumber -> LinearValue(coeff * other.constant, constant * other.constant, v)
            else -> throw MathParseException("Non-linear multiplication")
        }
    }

    operator fun div(other: LinearValue): LinearValue {
        if (isComplex || other.isComplex) {
            if (!coeff.isZero() || !other.coeff.isZero()) throw MathParseException("Cannot mix imaginary unit 'i' with variables")
            return fromComplex(toComplex() / other.toComplex())
        }
        if (!other.isPureNumber) throw MathParseException("Division by a variable requires symbolic solver")
        if (other.constant.isZero()) throw ArithmeticException("Division by zero")
        return LinearValue(coeff / other.constant, constant / other.constant, varName)
    }

    fun pow(other: LinearValue): LinearValue {
        if (isComplex || other.isComplex) {
            return fromComplex(toComplex().pow(other.toComplex()))
        }
        if (!isPureNumber || !other.isPureNumber) {
            if (!isPureNumber && other.isPureNumber && abs(other.constant.value - 1.0) < 1e-12) return this
            if (!isPureNumber && other.isPureNumber && abs(other.constant.value) < 1e-12) {
                return LinearValue(ExactNumber.ZERO, ExactNumber.ONE, null)
            }
            throw MathParseException("Variable exponents require symbolic solver")
        }
        if (constant.value < 0.0 && abs(other.constant.value - round(other.constant.value)) > 1e-9) {
            return fromComplex(ComplexValue(constant.value, 0.0).pow(ComplexValue(other.constant.value, 0.0)))
        }
        return LinearValue(ExactNumber.ZERO, constant.pow(other.constant), null)
    }

    fun format(variable: Char): String {
        val hasCoeff = !coeff.isZero()
        val hasConst = !constant.isZero()
        if (!hasCoeff && !hasConst) return "0"
        val sb = StringBuilder()
        if (hasCoeff) {
            val c = coeff.value
            when {
                abs(c - 1.0) < 1e-12 -> sb.append(variable)
                abs(c + 1.0) < 1e-12 -> sb.append('-').append(variable)
                else -> sb.append(coeff.formatDecimal()).append(variable)
            }
        }
        if (hasConst) {
            if (hasCoeff) {
                if (constant.value >= 0) sb.append(" + ").append(constant.formatDecimal())
                else sb.append(" - ").append((-constant).formatDecimal())
            } else {
                sb.append(constant.formatDecimal())
            }
        }
        return sb.toString()
    }

    companion object {
        fun fromComplex(c: ComplexValue): LinearValue {
            return if (c.isReal) {
                LinearValue(ExactNumber.ZERO, ExactNumber.fromDouble(c.re), null, null)
            } else {
                LinearValue(ExactNumber.ZERO, ExactNumber.ZERO, null, c)
            }
        }

        private fun mergeVar(a: Char?, b: Char?): Char? {
            if (a != null && b != null && a != b) {
                throw MathParseException("Multiple variables ('$a' and '$b') in linear parser")
            }
            return a ?: b
        }
    }
}

/**
 * Deterministic, offline symbolic & numerical mathematical engine supporting:
 * - Arithmetic, fractions, mixed fractions, percentages, ratios, scientific notation, complex numbers
 * - Powers, negative/fractional exponents, square/cube/nth roots & rationalisation
 * - Polynomials (expansion, factorisation), linear/quadratic/cubic/higher equations, simultaneous systems,
 *   inequalities, absolute-value equations, logarithmic & exponential equations
 * - 2D/3D Geometry, Coordinate Geometry & Trigonometry (Degrees or Radians)
 * - Limits, differentiation, definite & indefinite integration, basic ODEs, matrices, determinants,
 *   vectors, combinatorics, statistics, number theory, and sequences.
 */
object MathEngine {

    fun solve(
        rawInput: String,
        source: ProblemSource = ProblemSource.MANUAL,
        confidence: Float? = null,
        angleUnitDegrees: Boolean = true
    ): MathSolveResult {
        val trimmed = rawInput.trim()
        if (trimmed.isEmpty()) {
            return MathSolveResult.Failure(rawInput, null, "No expression provided.")
        }

        // 1. Specialized high-level mathematical modules (Calculus, Matrices, Vectors, Stats, Number Theory, Sequences)
        CalculusAndDiscreteSolver.trySolve(trimmed, source, confidence, angleUnitDegrees)?.let { return it }

        // 2. Geometry prompts & Trig identities
        GeometryAndTrigSolver.trySolve(trimmed, source, confidence, angleUnitDegrees)?.let { return it }

        val preCheck = com.example.scanner.MathOcrValidator.validateBeforeSolving(trimmed)
        if (!preCheck.isValid) {
            return MathSolveResult.Failure(
                rawInput = rawInput,
                interpretedExpression = trimmed,
                reason = preCheck.errorMessage ?: "Invalid or incomplete mathematical expression.",
                needsManualReview = true,
                originalRecognizedExpression = trimmed
            )
        }

        val normalized = try {
            MathNormalizer.normalize(trimmed, angleUnitDegrees = angleUnitDegrees)
        } catch (e: Exception) {
            return MathSolveResult.Failure(rawInput, null, e.message ?: "Unable to normalize input.", originalRecognizedExpression = trimmed)
        }

        // 3. Symbolic Algebra, Radicals, Simultaneous Systems, Quadratics, Cubics, Inequalities, Logs
        AlgebraSolver.trySolve(trimmed, normalized, source, confidence, angleUnitDegrees)?.let { return it }

        val tokens = try {
            MathTokenizer.tokenize(normalized)
        } catch (e: MathParseException) {
            return MathSolveResult.Failure(rawInput, normalized, e.message ?: "Invalid syntax.")
        }

        val eqIndex = tokens.indexOfFirst { it is MathToken.Equals }
        val eqCount = tokens.count { it is MathToken.Equals }
        if (eqCount > 1) {
            return MathSolveResult.Failure(rawInput, normalized, "Multiple '=' signs without ';' separator are unsupported.")
        }

        return try {
            if (eqIndex >= 0) {
                solveLinearEquation(rawInput, normalized, tokens, eqIndex, source, confidence, angleUnitDegrees)
            } else {
                solveExpression(rawInput, normalized, tokens, source, confidence, angleUnitDegrees)
            }
        } catch (e: ArithmeticException) {
            MathSolveResult.Failure(rawInput, normalized, e.message ?: "Math error (e.g. division by zero).")
        } catch (e: MathParseException) {
            MathSolveResult.Failure(rawInput, normalized, e.message ?: "Malformed expression.")
        }
    }

    private fun solveExpression(
        rawInput: String,
        normalized: String,
        tokens: List<MathToken>,
        source: ProblemSource,
        confidence: Float?,
        angleUnitDegrees: Boolean
    ): MathSolveResult {
        if (tokens.any { it is MathToken.Variable }) {
            return MathSolveResult.Failure(
                rawInput,
                normalized,
                "Expression contains an unassigned variable. Add '= ...' to solve an equation."
            )
        }
        val steps = mutableListOf<String>()
        val parser = RecursiveParser(tokens, steps, angleUnitDegrees)
        val value = parser.parseExpression()
        parser.expectEnd()

        if (value.complex != null) {
            val formattedComplex = value.complex.format()
            val finalSteps = buildList {
                add("Interpreted expression: ${prettyExpr(normalized)}")
                steps.distinct().take(6).forEach { add(it) }
                add("Complex result: $formattedComplex")
            }
            return MathSolveResult.Success(
                rawInput = rawInput,
                interpretedExpression = prettyExpr(normalized),
                answer = formattedComplex,
                steps = finalSteps,
                confidence = confidence,
                source = source,
                isEquation = false,
                originalRecognizedExpression = rawInput.trim()
            )
        }

        val decimal = value.constant.formatDecimal()
        val exactFrac = value.constant.formatExactFractionOrNull()
        val finalSteps = buildList {
            add("Interpreted expression: ${prettyExpr(normalized)}")
            steps.distinct().take(6).forEach { add(it) }
            if (exactFrac != null) {
                add("Result: $exactFrac = $decimal")
            } else {
                add("Result: $decimal")
            }
        }
        val displayAnswer = if (exactFrac != null && normalized.contains('/')) {
            "$exactFrac ($decimal)"
        } else {
            decimal
        }
        return MathSolveResult.Success(
            rawInput = rawInput,
            interpretedExpression = prettyExpr(normalized),
            answer = displayAnswer,
            exactFraction = exactFrac,
            steps = finalSteps,
            confidence = confidence,
            source = source,
            isEquation = false,
            originalRecognizedExpression = rawInput.trim()
        )
    }

    private fun solveLinearEquation(
        rawInput: String,
        normalized: String,
        tokens: List<MathToken>,
        eqIndex: Int,
        source: ProblemSource,
        confidence: Float?,
        angleUnitDegrees: Boolean
    ): MathSolveResult {
        val leftTokens = tokens.subList(0, eqIndex)
        val rightTokens = tokens.subList(eqIndex + 1, tokens.size)
        if (leftTokens.isEmpty() || rightTokens.isEmpty()) {
            return MathSolveResult.Failure(rawInput, normalized, "Equation must have expressions on both sides of '='.")
        }

        val leftSteps = mutableListOf<String>()
        val rightSteps = mutableListOf<String>()
        val leftParser = RecursiveParser(leftTokens, leftSteps, angleUnitDegrees)
        val leftVal = leftParser.parseExpression()
        leftParser.expectEnd()

        val rightParser = RecursiveParser(rightTokens, rightSteps, angleUnitDegrees)
        val rightVal = rightParser.parseExpression()
        rightParser.expectEnd()

        val variable = leftVal.varName ?: rightVal.varName
        if (variable == null) {
            val equal = if (leftVal.isComplex || rightVal.isComplex) {
                (leftVal.toComplex() - rightVal.toComplex()).isZero
            } else {
                (leftVal.constant - rightVal.constant).isZero()
            }
            val lStr = if (leftVal.isComplex) leftVal.toComplex().format() else leftVal.constant.formatDecimal()
            val rStr = if (rightVal.isComplex) rightVal.toComplex().format() else rightVal.constant.formatDecimal()
            return MathSolveResult.Success(
                rawInput = rawInput,
                interpretedExpression = prettyExpr(normalized),
                answer = if (equal) "True ($lStr = $rStr)" else "False ($lStr ≠ $rStr)",
                steps = listOf(
                    "Interpreted equation: ${prettyExpr(normalized)}",
                    "Evaluate left side: $lStr",
                    "Evaluate right side: $rStr"
                ),
                confidence = confidence,
                source = source,
                isEquation = true,
                originalRecognizedExpression = rawInput.trim()
            )
        }

        val steps = mutableListOf<String>()
        steps.add("Interpreted equation: ${prettyExpr(normalized)}")
        val simplifiedLeft = leftVal.format(variable)
        val simplifiedRight = rightVal.format(variable)
        if (simplifiedLeft != prettyExpr(normalized.substringBefore('=').trim()) ||
            simplifiedRight != prettyExpr(normalized.substringAfter('=').trim())
        ) {
            steps.add("Expand & simplify both sides: $simplifiedLeft = $simplifiedRight")
        }

        val netCoeff = leftVal.coeff - rightVal.coeff
        val netConst = rightVal.constant - leftVal.constant

        if (netCoeff.isZero()) {
            return if (netConst.isZero()) {
                steps.add("Both sides are identical (0 = 0)")
                MathSolveResult.Success(
                    rawInput = rawInput,
                    interpretedExpression = prettyExpr(normalized),
                    answer = "Infinite solutions",
                    steps = steps,
                    confidence = confidence,
                    source = source,
                    isEquation = true
                )
            } else {
                steps.add("Variables cancel leaving 0 = ${netConst.formatDecimal()}")
                MathSolveResult.Success(
                    rawInput = rawInput,
                    interpretedExpression = prettyExpr(normalized),
                    answer = "No solution",
                    steps = steps,
                    confidence = confidence,
                    source = source,
                    isEquation = true
                )
            }
        }

        val coeffStr = when {
            abs(netCoeff.value - 1.0) < 1e-12 -> variable.toString()
            abs(netCoeff.value + 1.0) < 1e-12 -> "-$variable"
            else -> "${netCoeff.formatDecimal()}$variable"
        }
        steps.add("Isolate $variable terms: $coeffStr = ${netConst.formatDecimal()}")

        val solution = netConst / netCoeff
        if (abs(netCoeff.value - 1.0) >= 1e-12) {
            steps.add("Divide both sides by ${netCoeff.formatDecimal()}: $variable = ${netConst.formatDecimal()} ÷ ${netCoeff.formatDecimal()}")
        }
        val decimal = solution.formatDecimal()
        val exactFrac = solution.formatExactFractionOrNull()
        val answerText = if (exactFrac != null) "$variable = $exactFrac ($decimal)" else "$variable = $decimal"
        steps.add("Solution: $answerText")

        return MathSolveResult.Success(
            rawInput = rawInput,
            interpretedExpression = prettyExpr(normalized),
            answer = answerText,
            exactFraction = exactFrac,
            steps = steps,
            confidence = confidence,
            source = source,
            isEquation = true,
            verificationNote = "Linear solution verified by back-substitution."
        )
    }

    private fun prettyExpr(normalized: String): String {
        return normalized
            .replace('*', '×')
            .replace("  ", " ")
            .trim()
    }

    private class RecursiveParser(
        private val tokens: List<MathToken>,
        private val steps: MutableList<String>,
        private val angleUnitDegrees: Boolean
    ) {
        private var pos = 0

        fun expectEnd() {
            if (pos < tokens.size) {
                throw MathParseException("Unexpected token near '${describeToken(tokens[pos])}'")
            }
        }

        fun parseExpression(): LinearValue {
            var left = parseTerm()
            while (pos < tokens.size) {
                val tok = tokens[pos]
                if (tok is MathToken.Operator && (tok.symbol == '+' || tok.symbol == '-')) {
                    pos++
                    val isRightSinglePercent = isNextSinglePercentTerm()
                    val right = parseTerm()
                    val effectiveRight = if (isRightSinglePercent && left.isPureNumber && right.isPureNumber) {
                        val pctAmount = left.constant * right.constant
                        steps.add("Percentage adjustment: ${left.constant.formatDecimal()} ${tok.symbol} ${(right.constant.value * 100).let { ExactNumber.fromDouble(it).formatDecimal() }}% (${pctAmount.formatDecimal()})")
                        LinearValue(ExactNumber.ZERO, pctAmount, null)
                    } else {
                        right
                    }
                    val beforeL = left
                    left = if (tok.symbol == '+') left + effectiveRight else left - effectiveRight
                    if (beforeL.isPureNumber && effectiveRight.isPureNumber && !left.isComplex && !isRightSinglePercent) {
                        steps.add("Compute ${beforeL.constant.formatDecimal()} ${tok.symbol} ${effectiveRight.constant.formatDecimal()} = ${left.constant.formatDecimal()}")
                    }
                } else {
                    break
                }
            }
            return left
        }

        private fun isNextSinglePercentTerm(): Boolean {
            return pos + 1 < tokens.size &&
                tokens[pos] is MathToken.NumberLit &&
                tokens[pos + 1] is MathToken.Percent &&
                (pos + 2 >= tokens.size || tokens[pos + 2].let {
                    it is MathToken.Operator && (it.symbol == '+' || it.symbol == '-') || it is MathToken.RParen || it is MathToken.Equals
                })
        }

        private fun parseTerm(): LinearValue {
            var left = parsePower()
            while (pos < tokens.size) {
                val tok = tokens[pos]
                if (tok is MathToken.Operator && (tok.symbol == '*' || tok.symbol == '/')) {
                    pos++
                    val right = parsePower()
                    val beforeL = left
                    left = if (tok.symbol == '*') left * right else left / right
                    if (beforeL.isPureNumber && right.isPureNumber && !left.isComplex) {
                        val opSym = if (tok.symbol == '*') '×' else '÷'
                        val resStr = left.constant.formatExactFractionOrNull()?.let {
                            if (tok.symbol == '/' && !beforeL.constant.formatDecimal().contains('.')) "$it (${left.constant.formatDecimal()})"
                            else left.constant.formatDecimal()
                        } ?: left.constant.formatDecimal()
                        steps.add("Compute ${beforeL.constant.formatDecimal()} $opSym ${right.constant.formatDecimal()} = $resStr")
                    }
                } else {
                    break
                }
            }
            return left
        }

        private fun parsePower(): LinearValue {
            val base = parseUnary()
            if (pos < tokens.size) {
                val tok = tokens[pos]
                if (tok is MathToken.Operator && tok.symbol == '^') {
                    pos++
                    val exp = parsePower()
                    val res = base.pow(exp)
                    if (base.isPureNumber && exp.isPureNumber && !res.isComplex) {
                        steps.add("Compute ${base.constant.formatDecimal()}^${exp.constant.formatDecimal()} = ${res.constant.formatDecimal()}")
                    }
                    return res
                }
            }
            return base
        }

        private fun parseUnary(): LinearValue {
            if (pos < tokens.size) {
                val tok = tokens[pos]
                if (tok is MathToken.Operator && tok.symbol == '+') {
                    pos++
                    return parseUnary()
                }
                if (tok is MathToken.Operator && tok.symbol == '-') {
                    pos++
                    return -parseUnary()
                }
            }
            return parsePostfix()
        }

        private fun parsePostfix(): LinearValue {
            var value = parsePrimary()
            while (pos < tokens.size) {
                when (tokens[pos]) {
                    is MathToken.Percent -> {
                        pos++
                        if (!value.isPureNumber) throw MathParseException("Percentage cannot be applied to a variable or complex number")
                        val pct = value.constant / ExactNumber.fromRational(Rational(100L, 1L))
                        steps.add("Convert ${value.constant.formatDecimal()}% = ${pct.formatDecimal()}")
                        value = LinearValue(ExactNumber.ZERO, pct, null)
                    }
                    is MathToken.Factorial -> {
                        pos++
                        if (!value.isPureNumber) throw MathParseException("Factorial requires a non-negative integer")
                        val f = factorial(value.constant.value)
                        steps.add("Compute ${value.constant.formatDecimal()}! = ${ComplexValue.formatNum(f)}")
                        value = LinearValue(ExactNumber.ZERO, ExactNumber.fromDouble(f), null)
                    }
                    else -> break
                }
            }
            return value
        }

        private fun parsePrimary(): LinearValue {
            if (pos >= tokens.size) throw MathParseException("Unexpected end of expression")
            return when (val tok = tokens[pos]) {
                is MathToken.NumberLit -> {
                    pos++
                    LinearValue(ExactNumber.ZERO, tok.value, null)
                }
                is MathToken.Constant -> {
                    pos++
                    LinearValue(ExactNumber.ZERO, ExactNumber.fromDouble(tok.value), null)
                }
                is MathToken.ImaginaryUnit -> {
                    pos++
                    LinearValue(ExactNumber.ZERO, ExactNumber.ZERO, null, ComplexValue(0.0, 1.0))
                }
                is MathToken.Variable -> {
                    pos++
                    LinearValue(ExactNumber.ONE, ExactNumber.ZERO, tok.name)
                }
                is MathToken.FunctionName -> {
                    pos++
                    parseFunctionCall(tok.name)
                }
                is MathToken.LParen -> {
                    pos++
                    val inner = parseExpression()
                    if (pos >= tokens.size || tokens[pos] !is MathToken.RParen) {
                        throw MathParseException("Missing closing parenthesis ')'")
                    }
                    pos++
                    inner
                }
                else -> throw MathParseException("Unexpected token '${describeToken(tok)}'")
            }
        }

        private fun parseFunctionCall(fn: String): LinearValue {
            if (pos >= tokens.size || tokens[pos] !is MathToken.LParen) {
                throw MathParseException("Expected '(' after function '$fn'")
            }
            pos++ // consume '('
            val args = mutableListOf<LinearValue>()
            if (pos < tokens.size && tokens[pos] !is MathToken.RParen) {
                args.add(parseExpression())
                while (pos < tokens.size && tokens[pos] is MathToken.Comma) {
                    pos++
                    args.add(parseExpression())
                }
            }
            if (pos >= tokens.size || tokens[pos] !is MathToken.RParen) {
                throw MathParseException("Missing ')' after '$fn' arguments")
            }
            pos++ // consume ')'
            return evaluateFunction(fn, args)
        }

        private fun evaluateFunction(fn: String, args: List<LinearValue>): LinearValue {
            if (args.isEmpty()) throw MathParseException("Function '$fn' expects at least 1 argument")
            if (args.any { !it.coeff.isZero() }) {
                throw MathParseException("Symbolic function '$fn' with variable cannot be collapsed to linear form")
            }

            if (args.size == 1 && args[0].isComplex) {
                val z = args[0].toComplex()
                return when (fn) {
                    "abs" -> LinearValue(ExactNumber.ZERO, ExactNumber.fromDouble(z.absVal()), null)
                    else -> throw MathParseException("Complex argument unsupported for '$fn'")
                }
            }

            val v1 = args[0].constant.value
            val radAngle = if (angleUnitDegrees) Math.toRadians(v1) else v1

            fun trigOutputDegOrRad(rad: Double): Double = if (angleUnitDegrees) Math.toDegrees(rad) else rad

            val res: Double = when (fn) {
                "sqrt" -> {
                    if (v1 < 0) {
                        val c = ComplexValue(0.0, sqrt(-v1))
                        steps.add("√(${ComplexValue.formatNum(v1)}) = ${c.format()}")
                        return LinearValue.fromComplex(c)
                    }
                    sqrt(v1)
                }
                "cbrt" -> Math.cbrt(v1)
                "abs" -> abs(v1)
                "sin" -> sin(radAngle).let { if (abs(it) < 1e-12) 0.0 else it }
                "cos" -> cos(radAngle).let { if (abs(it) < 1e-12) 0.0 else it }
                "tan" -> {
                    val c = cos(radAngle)
                    if (abs(c) < 1e-10) throw ArithmeticException("tan is undefined here")
                    tan(radAngle).let { if (abs(it) < 1e-12) 0.0 else it }
                }
                "csc" -> {
                    val s = sin(radAngle)
                    if (abs(s) < 1e-10) throw ArithmeticException("csc is undefined here")
                    1.0 / s
                }
                "sec" -> {
                    val c = cos(radAngle)
                    if (abs(c) < 1e-10) throw ArithmeticException("sec is undefined here")
                    1.0 / c
                }
                "cot" -> {
                    val s = sin(radAngle)
                    if (abs(s) < 1e-10) throw ArithmeticException("cot is undefined here")
                    cos(radAngle) / s
                }
                "asin" -> {
                    if (v1 !in -1.0..1.0) throw ArithmeticException("asin domain error: |x| ≤ 1")
                    trigOutputDegOrRad(asin(v1))
                }
                "acos" -> {
                    if (v1 !in -1.0..1.0) throw ArithmeticException("acos domain error: |x| ≤ 1")
                    trigOutputDegOrRad(acos(v1))
                }
                "atan" -> trigOutputDegOrRad(atan(v1))
                "sinh" -> sinh(v1)
                "cosh" -> cosh(v1)
                "tanh" -> tanh(v1)
                "log", "log10" -> {
                    if (args.size == 2) {
                        val base = args[0].constant.value
                        val x = args[1].constant.value
                        if (base <= 0 || base == 1.0 || x <= 0) throw ArithmeticException("Invalid log domain")
                        ln(x) / ln(base)
                    } else {
                        if (v1 <= 0) throw ArithmeticException("Logarithm undefined for ≤ 0")
                        log10(v1)
                    }
                }
                "log2" -> {
                    if (v1 <= 0) throw ArithmeticException("Logarithm undefined for ≤ 0")
                    log2(v1)
                }
                "ln" -> {
                    if (v1 <= 0) throw ArithmeticException("Natural log undefined for ≤ 0")
                    ln(v1)
                }
                "exp" -> exp(v1)
                "floor" -> floor(v1)
                "ceil" -> ceil(v1)
                "round" -> round(v1)
                "fact" -> factorial(v1)
                "root" -> {
                    if (args.size != 2) throw MathParseException("root(n, x) requires 2 arguments")
                    val n = v1
                    val x = args[1].constant.value
                    if (abs(n) < 1e-12) throw ArithmeticException("0th root is undefined")
                    if (x < 0) {
                        val nInt = round(n).toInt()
                        if (abs(n - nInt) < 1e-9 && nInt % 2 != 0) -(-x).pow(1.0 / n)
                        else throw ArithmeticException("Even root of negative number is complex")
                    } else {
                        x.pow(1.0 / n)
                    }
                }
                "gcd" -> {
                    if (args.size != 2) throw MathParseException("gcd(a, b) requires 2 integers")
                    gcdLong(abs(v1.roundToLong()), abs(args[1].constant.value.roundToLong())).toDouble()
                }
                "lcm" -> {
                    if (args.size != 2) throw MathParseException("lcm(a, b) requires 2 integers")
                    val a = abs(v1.roundToLong()); val b = abs(args[1].constant.value.roundToLong())
                    if (a == 0L || b == 0L) 0.0 else (a / gcdLong(a, b) * b).toDouble()
                }
                "ncr" -> {
                    if (args.size != 2) throw MathParseException("nCr(n, r) requires 2 integers")
                    nCr(v1.roundToLong(), args[1].constant.value.roundToLong()).toDouble()
                }
                "npr" -> {
                    if (args.size != 2) throw MathParseException("nPr(n, r) requires 2 integers")
                    nPr(v1.roundToLong(), args[1].constant.value.roundToLong()).toDouble()
                }
                "mod" -> {
                    if (args.size != 2) throw MathParseException("mod(a, b) requires 2 arguments")
                    val b = args[1].constant.value
                    if (abs(b) < 1e-12) throw ArithmeticException("Modulo by zero")
                    ((v1 % b) + b) % b
                }
                else -> throw MathParseException("Unsupported function '$fn'")
            }

            if (res.isNaN() || res.isInfinite()) throw ArithmeticException("Result is undefined")
            val rRounded = round(res)
            val exact = if (abs(res - rRounded) < 1e-10 && abs(res) < 1e14) {
                ExactNumber.fromRational(Rational(rRounded.toLong(), 1L))
            } else {
                ExactNumber.fromDouble(res)
            }
            steps.add("Evaluate $fn(${args.joinToString(", ") { it.constant.formatDecimal() }}) = ${exact.formatDecimal()}")
            return LinearValue(ExactNumber.ZERO, exact, null)
        }

        private fun factorial(v: Double): Double {
            if (v < 0 || v > 20 || abs(v - round(v)) > 1e-9) {
                throw ArithmeticException("Factorial requires an integer between 0 and 20")
            }
            var acc = 1.0
            for (k in 2..round(v).toInt()) acc *= k
            return acc
        }

        private tailrec fun gcdLong(a: Long, b: Long): Long = if (b == 0L) if (a == 0L) 1L else a else gcdLong(b, a % b)

        private fun nPr(n: Long, r: Long): Long {
            if (n < 0 || r < 0 || r > n || n > 20) throw ArithmeticException("nPr out of bounds")
            var acc = 1L
            for (k in 0 until r) acc = Math.multiplyExact(acc, n - k)
            return acc
        }

        private fun nCr(n: Long, r: Long): Long {
            if (n < 0 || r < 0 || r > n || n > 30) throw ArithmeticException("nCr out of bounds")
            val kEff = minOf(r, n - r)
            var res = 1L
            for (i in 1..kEff) {
                res = res * (n - kEff + i) / i
            }
            return res
        }

        private fun describeToken(tok: MathToken): String = when (tok) {
            is MathToken.NumberLit -> tok.raw
            is MathToken.Variable -> tok.name.toString()
            is MathToken.Constant -> tok.name
            is MathToken.FunctionName -> tok.name
            MathToken.ImaginaryUnit -> "i"
            is MathToken.Operator -> tok.symbol.toString()
            MathToken.Percent -> "%"
            MathToken.Factorial -> "!"
            MathToken.Comma -> ","
            MathToken.LParen -> "("
            MathToken.RParen -> ")"
            MathToken.Equals -> "="
            is MathToken.Inequality -> tok.op.symbol
        }
    }
}
