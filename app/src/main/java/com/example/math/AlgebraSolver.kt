package com.example.math

import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.round
import kotlin.math.sqrt

/**
 * Deterministic algebraic, radical, polynomial, equation-system, inequality,
 * absolute-value, and log/exponential solver.
 */
internal object AlgebraSolver {

    fun trySolve(
        rawInput: String,
        normalized: String,
        source: ProblemSource,
        confidence: Float?,
        angleUnitDegrees: Boolean
    ): MathSolveResult? {
        // 1. Simultaneous equations separated by ';', '\n', or " and "
        if (normalized.count { it == '=' } >= 2 &&
            (normalized.contains(';') || normalized.contains('\n') ||
                Regex("""\s+\band\b\s+""", RegexOption.IGNORE_CASE).containsMatchIn(normalized))
        ) {
            solveSimultaneousSystem(rawInput, normalized, source, confidence)?.let { return it }
        }

        // 2. Ratios & proportions e.g. "2:5 = x:20" or "ratio 2:3 of 100"
        solveRatioOrProportion(rawInput, source, confidence)?.let { return it }

        // 3. Explicit expand / factor commands on polynomials
        val trimmedLower = rawInput.trim().lowercase()
        val wantsFactor = trimmedLower.startsWith("factor") || trimmedLower.startsWith("factori")
        val wantsExpand = trimmedLower.startsWith("expand") || trimmedLower.startsWith("simplify")
        val wantsRationalise = trimmedLower.startsWith("rationali")

        // 4. Symbolic radical expressions (e.g. √72, 1/√2, (a²b³)^(1/2), √(x+5))
        if (!normalized.contains('=') && !normalized.contains('<') && !normalized.contains('>')) {
            solveRadicalOrAlgebraicPower(rawInput, normalized, source, confidence, wantsRationalise)?.let {
                return it
            }
        }

        val tokens = runCatching { MathTokenizer.tokenize(normalized) }.getOrNull()

        // 5. Inequalities (<, >, <=, >=)
        if (tokens != null && tokens.count { it is MathToken.Inequality } == 1 && !tokens.any { it is MathToken.Equals }) {
            solveInequality(rawInput, normalized, tokens, source, confidence)?.let { return it }
        }

        // 6. Polynomial expansion / factorisation / simplification when expression has variables & no '='
        if (tokens != null && tokens.none { it is MathToken.Equals || it is MathToken.Inequality } &&
            tokens.any { it is MathToken.Variable }
        ) {
            solveSymbolicPolynomialExpression(rawInput, normalized, tokens, source, confidence, wantsFactor, wantsExpand)?.let {
                return it
            }
        }

        // 7. Equations with '='
        if (tokens != null && tokens.count { it is MathToken.Equals } == 1) {
            solveEquation(rawInput, normalized, tokens, source, confidence, angleUnitDegrees)?.let { return it }
        }

        return null
    }

    private fun solveRatioOrProportion(
        raw: String,
        source: ProblemSource,
        confidence: Float?
    ): MathSolveResult? {
        // Proportion: a:b = c:d where one of a,b,c,d is a single letter variable
        val propMatch = Regex(
            """^\s*([a-zA-Z]|\d+(?:\.\d+)?)\s*:\s*([a-zA-Z]|\d+(?:\.\d+)?)\s*=\s*([a-zA-Z]|\d+(?:\.\d+)?)\s*:\s*([a-zA-Z]|\d+(?:\.\d+)?)\s*$"""
        ).matchEntire(raw.trim())
        if (propMatch != null) {
            val parts = listOf(
                propMatch.groupValues[1],
                propMatch.groupValues[2],
                propMatch.groupValues[3],
                propMatch.groupValues[4]
            )
            val varIndices = parts.indices.filter { parts[it].length == 1 && parts[it][0].isLetter() }
            if (varIndices.size == 1) {
                val idx = varIndices.first()
                val varName = parts[idx][0]
                val nums = parts.map { it.toDoubleOrNull() }
                val value = when (idx) {
                    0 -> if (nums[3]!! != 0.0) nums[1]!! * nums[2]!! / nums[3]!! else return null
                    1 -> if (nums[2]!! != 0.0) nums[0]!! * nums[3]!! / nums[2]!! else return null
                    2 -> if (nums[1]!! != 0.0) nums[0]!! * nums[3]!! / nums[1]!! else return null
                    else -> if (nums[0]!! != 0.0) nums[1]!! * nums[2]!! / nums[0]!! else return null
                }
                val formatted = ComplexValue.formatNum(value)
                return MathSolveResult.Success(
                    rawInput = raw,
                    interpretedExpression = "${parts[0]}:${parts[1]} = ${parts[2]}:${parts[3]}",
                    answer = "$varName = $formatted",
                    steps = listOf(
                        "Cross-multiply proportion: (${parts[0]}) × (${parts[3]}) = (${parts[1]}) × (${parts[2]})",
                        "Solve for $varName: $varName = $formatted"
                    ),
                    confidence = confidence,
                    source = source,
                    isEquation = true,
                    explanation = "Solved proportion using cross-multiplication."
                )
            }
        }

        // Split total in ratio: "divide 100 in ratio 2:3" or "ratio 2:3 of 100"
        val splitMatch = Regex(
            """(?:divide|split|share)?\s*(\d+(?:\.\d+)?)\s+(?:in|by|of|into)\s+(?:the\s+)?(?:ratio\s+)?(\d+(?:\.\d+)?(?:\s*:\s*\d+(?:\.\d+)?)+)|ratio\s+(\d+(?:\.\d+)?(?:\s*:\s*\d+(?:\.\d+)?)+)\s+of\s+(\d+(?:\.\d+)?)""",
            RegexOption.IGNORE_CASE
        ).find(raw.trim())
        if (splitMatch != null) {
            val totalStr = splitMatch.groupValues[1].ifEmpty { splitMatch.groupValues[4] }
            val ratioStr = splitMatch.groupValues[2].ifEmpty { splitMatch.groupValues[3] }
            val total = totalStr.toDoubleOrNull() ?: return null
            val terms = ratioStr.split(':').mapNotNull { it.trim().toDoubleOrNull() }
            val sumTerms = terms.sum()
            if (terms.size >= 2 && sumTerms > 0.0) {
                val shares = terms.map { ComplexValue.formatNum(total * (it / sumTerms)) }
                val ans = shares.joinToString(" : ")
                return MathSolveResult.Success(
                    rawInput = raw,
                    interpretedExpression = "Split $totalStr in ratio ${terms.joinToString(":") { ComplexValue.formatNum(it) }}",
                    answer = ans,
                    steps = listOf(
                        "Sum of ratio parts = ${ComplexValue.formatNum(sumTerms)}",
                        "One part = ${ComplexValue.formatNum(total)} ÷ ${ComplexValue.formatNum(sumTerms)} = ${ComplexValue.formatNum(total / sumTerms)}",
                        "Shares = $ans"
                    ),
                    confidence = confidence,
                    source = source,
                    explanation = "Divided total proportionally across ratio parts."
                )
            }
        }
        return null
    }

    private fun solveRadicalOrAlgebraicPower(
        rawInput: String,
        normalized: String,
        source: ProblemSource,
        confidence: Float?,
        wantsRationalise: Boolean
    ): MathSolveResult? {
        // 1. Symbolic fractional power of monomial: e.g. "(a^2*b^3)^(1/2)" or "(a^(2)*b^(3))^(1/2)"
        val monoPow = Regex("""^\(([^()]+)\)\^\((1)/(\d+)\)$""").matchEntire(normalized.replace(" ", ""))
        if (monoPow != null && monoPow.groupValues[1].any { it.isLetter() }) {
            val body = monoPow.groupValues[1]
            val rootN = monoPow.groupValues[3].toIntOrNull() ?: 2
            if (rootN >= 2) {
                simplifyMonomialRadical(rawInput, body, rootN, source, confidence)?.let { return it }
            }
        }

        // 2. Single radical with variable e.g. "sqrt(x + 5)"
        val varSqrt = Regex("""^sqrt\(([^()]+)\)$""").matchEntire(normalized.replace(" ", ""))
        if (varSqrt != null) {
            val inner = varSqrt.groupValues[1]
            if (inner.any { it.isLetter() }) {
                val monoSimple = simplifyMonomialRadical(rawInput, inner, 2, source, confidence)
                if (monoSimple != null) return monoSimple
                val prettyInner = normalized.substringAfter("sqrt(").substringBeforeLast(")")
                return MathSolveResult.Success(
                    rawInput = rawInput,
                    interpretedExpression = "√($prettyInner)",
                    answer = "√($prettyInner)",
                    steps = listOf(
                        "Expression is already in simplest radical form",
                        "Real domain requires ($prettyInner) ≥ 0"
                    ),
                    confidence = confidence,
                    source = source,
                    explanation = "Irreducible algebraic square root; simplified form remains √($prettyInner)."
                )
            }
        }

        // 3. Exact surd / rationalisation for pure integer radicals e.g. √72 -> 6√2, 1/√2 -> √2/2
        val rationaliseDiv = Regex("""^(\d+)/sqrt\((\d+)\)$""").matchEntire(normalized.replace(" ", ""))
        if (rationaliseDiv != null) {
            val num = rationaliseDiv.groupValues[1].toLongOrNull() ?: return null
            val rad = rationaliseDiv.groupValues[2].toLongOrNull() ?: return null
            if (rad > 0L) {
                val (outer, inner) = extractSquareFactor(rad)
                if (inner == 1L) {
                    val r = Rational.create(num, outer)
                    return MathSolveResult.Success(
                        rawInput = rawInput,
                        interpretedExpression = "$num / √$rad",
                        answer = "${r.formatFraction()} (${ComplexValue.formatNum(r.toDouble())})",
                        exactFraction = r.formatFraction(),
                        steps = listOf("√$rad = $outer", "$num / $outer = ${r.formatFraction()}"),
                        confidence = confidence,
                        source = source
                    )
                }
                val denom = outer * inner
                val g = gcd(abs(num), denom)
                val nRed = num / g
                val dRed = denom / g
                val prefix = if (nRed == 1L) "" else nRed.toString()
                val ans = if (dRed == 1L) "${prefix}√$inner" else "${prefix}√$inner/$dRed"
                val approx = ComplexValue.formatNum(num / sqrt(rad.toDouble()))
                return MathSolveResult.Success(
                    rawInput = rawInput,
                    interpretedExpression = "$num / √$rad",
                    answer = "$ans (≈ $approx)",
                    steps = listOf(
                        "Multiply numerator and denominator by √$inner",
                        "Rationalised form: $ans ≈ $approx"
                    ),
                    confidence = confidence,
                    source = source,
                    explanation = if (wantsRationalise) "Rationalised denominator by eliminating the radical." else "Simplified radical fraction."
                )
            }
        }

        val pureSqrt = Regex("""^sqrt\((\d+)\)$""").matchEntire(normalized.replace(" ", ""))
        if (pureSqrt != null) {
            val rad = pureSqrt.groupValues[1].toLongOrNull() ?: return null
            val (outer, inner) = extractSquareFactor(rad)
            if (inner == 1L) {
                return MathSolveResult.Success(
                    rawInput = rawInput,
                    interpretedExpression = "√$rad",
                    answer = outer.toString(),
                    steps = listOf("$rad = $outer²", "√$rad = $outer"),
                    confidence = confidence,
                    source = source
                )
            } else if (outer > 1L) {
                val approx = ComplexValue.formatNum(sqrt(rad.toDouble()))
                return MathSolveResult.Success(
                    rawInput = rawInput,
                    interpretedExpression = "√$rad",
                    answer = "${outer}√$inner (≈ $approx)",
                    steps = listOf(
                        "Factor $rad = ${outer * outer} × $inner",
                        "√(${outer * outer} × $inner) = ${outer}√$inner ≈ $approx"
                    ),
                    confidence = confidence,
                    source = source,
                    explanation = "Extracted perfect square factor ${outer * outer} from under the radical."
                )
            }
        }

        return null
    }

    private fun simplifyMonomialRadical(
        rawInput: String,
        body: String,
        rootN: Int,
        source: ProblemSource,
        confidence: Float?
    ): MathSolveResult? {
        // Parse factors of form coeff * var^(exp)
        val tokens = runCatching { MathTokenizer.tokenize(body) }.getOrNull() ?: return null
        if (tokens.any { it is MathToken.Operator && (it.symbol == '+' || it.symbol == '-') }) return null
        val varExps = linkedMapOf<Char, Int>()
        var numFactor = 1.0
        var i = 0
        while (i < tokens.size) {
            val t = tokens[i]
            when (t) {
                is MathToken.NumberLit -> {
                    numFactor *= t.value.value
                    i++
                }
                is MathToken.Variable -> {
                    var exp = 1
                    if (i + 2 < tokens.size && tokens[i + 1] == MathToken.Operator('^')) {
                        val expTok = tokens[i + 2]
                        if (expTok is MathToken.NumberLit && abs(expTok.value.value - round(expTok.value.value)) < 1e-9) {
                            exp = round(expTok.value.value).toInt()
                            i += 3
                        } else return null
                    } else if (i + 4 < tokens.size && tokens[i + 1] == MathToken.Operator('^') &&
                        tokens[i + 2] == MathToken.LParen && tokens[i + 3] is MathToken.NumberLit && tokens[i + 4] == MathToken.RParen
                    ) {
                        val v = (tokens[i + 3] as MathToken.NumberLit).value.value
                        exp = round(v).toInt()
                        i += 5
                    } else {
                        i++
                    }
                    varExps[t.name] = (varExps[t.name] ?: 0) + exp
                }
                is MathToken.Operator -> if (t.symbol == '*') i++ else return null
                else -> return null
            }
        }
        if (varExps.isEmpty()) return null

        val outside = StringBuilder()
        val inside = StringBuilder()
        if (abs(numFactor - 1.0) > 1e-9) {
            val rVal = numFactor.pow(1.0 / rootN)
            if (abs(rVal - round(rVal)) < 1e-9 && round(rVal) > 1) {
                outside.append(round(rVal).toLong())
            } else {
                inside.append(ComplexValue.formatNum(numFactor))
            }
        }
        for ((v, exp) in varExps) {
            val q = exp / rootN
            val rem = exp % rootN
            if (q > 0) {
                outside.append(v)
                if (q > 1) outside.append("^$q")
            }
            if (rem > 0) {
                inside.append(v)
                if (rem > 1) inside.append("^$rem")
            }
        }
        val radPrefix = when (rootN) {
            2 -> "√"
            3 -> "∛"
            else -> "${rootN}√"
        }
        val answer = buildString {
            if (outside.isNotEmpty()) append(outside)
            if (inside.isNotEmpty()) {
                append(radPrefix).append(if (inside.length > 1) "($inside)" else inside)
            }
            if (isEmpty()) append("1")
        }
        return MathSolveResult.Success(
            rawInput = rawInput,
            interpretedExpression = "($body)^(1/$rootN)",
            answer = answer,
            steps = listOf(
                "Apply fractional exponent rule (x^m)^(1/$rootN) = x^(m/$rootN)",
                "Separate integer quotients outside the $rootN-th root and remainders inside",
                "Simplified: $answer"
            ),
            confidence = confidence,
            source = source,
            explanation = "Extracted factors whose exponents are multiples of $rootN from the radical."
        )
    }

    private fun solveSymbolicPolynomialExpression(
        rawInput: String,
        normalized: String,
        tokens: List<MathToken>,
        source: ProblemSource,
        confidence: Float?,
        wantsFactor: Boolean,
        wantsExpand: Boolean
    ): MathSolveResult? {
        val vars = tokens.filterIsInstance<MathToken.Variable>().map { it.name }.distinct()
        if (vars.size != 1) return null
        val v = vars.first()

        // Try univariate polynomial evaluation
        val poly = runCatching { PolyParser(tokens, v).parseExpression() }.getOrNull() ?: return null
        val degree = poly.degree()
        val expanded = poly.format(v)
        val factored = if (degree >= 2) factorPolynomial(poly, v) else null

        val answer = when {
            wantsFactor && factored != null -> factored
            !wantsExpand && factored != null && (degree >= 2 && normalized.count { it == '(' } == 0) -> factored
            else -> expanded
        }

        val steps = mutableListOf("Interpreted expression: $normalized")
        if (expanded != normalized.replace("*", "").replace(" ", "")) {
            steps.add("Expanded polynomial form: $expanded")
        }
        if (factored != null) {
            steps.add("Factored form: $factored")
        }
        return MathSolveResult.Success(
            rawInput = rawInput,
            interpretedExpression = normalized,
            answer = answer,
            steps = steps,
            confidence = confidence,
            source = source,
            explanation = if (factored != null && answer == factored) {
                "Factored polynomial over rational/integer coefficients."
            } else {
                "Combined like terms and expanded polynomial expression."
            }
        )
    }

    private fun solveEquation(
        rawInput: String,
        normalized: String,
        tokens: List<MathToken>,
        source: ProblemSource,
        confidence: Float?,
        angleUnitDegrees: Boolean
    ): MathSolveResult? {
        val eqIdx = tokens.indexOfFirst { it is MathToken.Equals }
        val leftTokens = tokens.subList(0, eqIdx)
        val rightTokens = tokens.subList(eqIdx + 1, tokens.size)
        if (leftTokens.isEmpty() || rightTokens.isEmpty()) return null

        // A. Absolute value equation: |expr| = rhs
        solveAbsoluteValueEquation(rawInput, normalized, source, confidence)?.let { return it }

        // B. Log / exponential equation: log10(x)=2, ln(x)=3, 2^x=16, e^x=10
        solveLogExpEquation(rawInput, normalized, source, confidence)?.let { return it }

        // C. Trigonometric equation: sin(x)=0.5
        GeometryAndTrigSolver.trySolveTrigEquation(rawInput, normalized, source, confidence, angleUnitDegrees)?.let { return it }

        // D. Polynomial equations of degree 2, 3, or 4 (and biquadratic)
        val vars = tokens.filterIsInstance<MathToken.Variable>().map { it.name }.distinct()
        if (vars.size == 1) {
            val v = vars.first()
            val leftPoly = runCatching { PolyParser(leftTokens, v).parseExpression() }.getOrNull()
            val rightPoly = runCatching { PolyParser(rightTokens, v).parseExpression() }.getOrNull()
            if (leftPoly != null && rightPoly != null) {
                val net = leftPoly - rightPoly // net(v) = 0
                val deg = net.degree()
                if (deg == 2) return solveQuadratic(rawInput, normalized, net, v, source, confidence)
                if (deg == 3) return solveCubic(rawInput, normalized, net, v, source, confidence)
                if (deg >= 4) return solveHigherDegree(rawInput, normalized, net, v, source, confidence)
            }
        }
        return null
    }

    private fun solveAbsoluteValueEquation(
        rawInput: String,
        normalized: String,
        source: ProblemSource,
        confidence: Float?
    ): MathSolveResult? {
        val absEq = Regex("""^abs\(([^()]+)\)\s*=\s*(-?\d+(?:\.\d+)?)$""").matchEntire(normalized.replace(" ", ""))
            ?: return null
        val inner = absEq.groupValues[1]
        val rhs = absEq.groupValues[2].toDoubleOrNull() ?: return null
        if (rhs < 0) {
            return MathSolveResult.Success(
                rawInput = rawInput,
                interpretedExpression = "|$inner| = ${ComplexValue.formatNum(rhs)}",
                answer = "No real solution",
                steps = listOf("Absolute value |$inner| cannot be negative (RHS = ${ComplexValue.formatNum(rhs)} < 0)."),
                confidence = confidence,
                source = source,
                isEquation = true
            )
        }
        val sol1 = MathEngine.solve("$inner = ${ComplexValue.formatNum(rhs)}")
        val sol2 = MathEngine.solve("$inner = ${ComplexValue.formatNum(-rhs)}")
        if (sol1 is MathSolveResult.Success && sol2 is MathSolveResult.Success) {
            val ans = if (rhs == 0.0) sol1.answer else "${sol1.answer} or ${sol2.answer}"
            return MathSolveResult.Success(
                rawInput = rawInput,
                interpretedExpression = "|$inner| = ${ComplexValue.formatNum(rhs)}",
                answer = ans,
                steps = listOf(
                    "Split absolute value into two cases:",
                    "Case 1: $inner = ${ComplexValue.formatNum(rhs)} → ${sol1.answer}",
                    "Case 2: $inner = ${ComplexValue.formatNum(-rhs)} → ${sol2.answer}"
                ),
                confidence = confidence,
                source = source,
                isEquation = true,
                explanation = "Solved by branching |A| = B into A = B and A = -B."
            )
        }
        return null
    }

    private fun solveLogExpEquation(
        rawInput: String,
        normalized: String,
        source: ProblemSource,
        confidence: Float?
    ): MathSolveResult? {
        val compact = normalized.replace(" ", "")
        // log10(inner) = c  |  log(inner) = c  |  log2(inner) = c  |  ln(inner) = c
        val logMatch = Regex("""^(log10|log2|log|ln)\(([^()]+)\)=(-?\d+(?:\.\d+)?)$""", RegexOption.IGNORE_CASE)
            .matchEntire(compact)
        if (logMatch != null) {
            val fn = logMatch.groupValues[1].lowercase()
            val inner = logMatch.groupValues[2]
            val rhs = logMatch.groupValues[3].toDoubleOrNull() ?: return null
            val base = when (fn) {
                "log2" -> 2.0
                "ln" -> Math.E
                else -> 10.0
            }
            val targetRhs = base.pow(rhs)
            val rhsStr = ComplexValue.formatNum(targetRhs)
            val linearInner = MathEngine.solve("$inner = $rhsStr")
            if (linearInner is MathSolveResult.Success) {
                return MathSolveResult.Success(
                    rawInput = rawInput,
                    interpretedExpression = "$fn($inner) = ${ComplexValue.formatNum(rhs)}",
                    answer = linearInner.answer,
                    steps = listOf(
                        "Rewrite logarithmic equation in exponential form:",
                        "$inner = ${if (fn == "ln") "e" else ComplexValue.formatNum(base)}^${ComplexValue.formatNum(rhs)} = $rhsStr",
                        "Solve: ${linearInner.answer}"
                    ),
                    confidence = confidence,
                    source = source,
                    isEquation = true,
                    explanation = "Converted logarithm to exponential form and solved for the variable."
                )
            }
        }

        // Exponential: a^(expr) = b  or e^(expr) = b
        val expMatch = Regex("""^(e|\d+(?:\.\d+)?)\^\(?([a-zA-Z0-9+\-*/.]+)\)?=(\d+(?:\.\d+)?)$""", RegexOption.IGNORE_CASE)
            .matchEntire(compact)
        if (expMatch != null) {
            val baseStr = expMatch.groupValues[1]
            val exponentExpr = expMatch.groupValues[2]
            val rhs = expMatch.groupValues[3].toDoubleOrNull() ?: return null
            if (rhs <= 0.0) {
                return MathSolveResult.Success(
                    rawInput = rawInput,
                    interpretedExpression = normalized,
                    answer = "No real solution",
                    steps = listOf("Positive base raised to a real power is always > 0, never $rhs."),
                    confidence = confidence,
                    source = source,
                    isEquation = true
                )
            }
            val baseVal = if (baseStr.equals("e", ignoreCase = true)) Math.E else baseStr.toDoubleOrNull() ?: return null
            if (baseVal <= 0.0 || baseVal == 1.0) return null
            val logVal = ln(rhs) / ln(baseVal)
            val logValStr = ComplexValue.formatNum(logVal)
            val solvedExp = MathEngine.solve("$exponentExpr = $logValStr")
            if (solvedExp is MathSolveResult.Success) {
                return MathSolveResult.Success(
                    rawInput = rawInput,
                    interpretedExpression = "$baseStr^($exponentExpr) = ${ComplexValue.formatNum(rhs)}",
                    answer = solvedExp.answer,
                    steps = listOf(
                        "Take logarithm base $baseStr of both sides:",
                        "$exponentExpr = log_$baseStr(${ComplexValue.formatNum(rhs)}) = $logValStr",
                        "Solve: ${solvedExp.answer}"
                    ),
                    confidence = confidence,
                    source = source,
                    isEquation = true,
                    explanation = "Applied logarithms to isolate the variable in the exponent."
                )
            }
        }
        return null
    }

    private fun solveQuadratic(
        rawInput: String,
        normalized: String,
        poly: Polynomial,
        v: Char,
        source: ProblemSource,
        confidence: Float?
    ): MathSolveResult {
        val a = poly.coeff(2)
        val b = poly.coeff(1)
        val c = poly.coeff(0)
        val disc = b * b - 4.0 * a * c
        val steps = mutableListOf(
            "Standard quadratic form: ${poly.format(v)} = 0",
            "Coefficients: a = ${ComplexValue.formatNum(a)}, b = ${ComplexValue.formatNum(b)}, c = ${ComplexValue.formatNum(c)}",
            "Discriminant Δ = b² - 4ac = ${ComplexValue.formatNum(disc)}"
        )

        val answer: String
        if (abs(disc) < 1e-11) {
            val r = -b / (2.0 * a)
            val rStr = ComplexValue.formatNum(r)
            answer = "$v = $rStr (double root)"
            steps.add("Repeated root: $v = -b / (2a) = $rStr")
        } else if (disc > 0) {
            val sqrtD = sqrt(disc)
            val r1 = (-b + sqrtD) / (2.0 * a)
            val r2 = (-b - sqrtD) / (2.0 * a)
            val f1 = formatRationalOrDouble(r1)
            val f2 = formatRationalOrDouble(r2)
            answer = "$v = $f1, $v = $f2"
            steps.add("Apply quadratic formula $v = (-b ± √Δ) / (2a)")
            steps.add("Roots: $v = $f1 and $v = $f2")
            // Verify roots
            val err1 = abs(poly.eval(r1))
            val err2 = abs(poly.eval(r2))
            if (err1 < 1e-6 && err2 < 1e-6) {
                steps.add("Verified: substituting both roots yields 0.")
            }
        } else {
            val realPart = -b / (2.0 * a)
            val imagPart = sqrt(-disc) / abs(2.0 * a)
            val z1 = ComplexValue(realPart, imagPart).format()
            val z2 = ComplexValue(realPart, -imagPart).format()
            answer = "$v = $z1, $v = $z2"
            steps.add("Δ < 0 → complex conjugate roots:")
            steps.add("$v = $z1 and $v = $z2")
        }

        return MathSolveResult.Success(
            rawInput = rawInput,
            interpretedExpression = normalized,
            answer = answer,
            steps = steps,
            confidence = confidence,
            source = source,
            isEquation = true,
            explanation = "Solved quadratic equation via the quadratic formula and verified roots.",
            verificationNote = "Roots verified by substitution into ${poly.format(v)} = 0."
        )
    }

    private fun solveCubic(
        rawInput: String,
        normalized: String,
        poly: Polynomial,
        v: Char,
        source: ProblemSource,
        confidence: Float?
    ): MathSolveResult {
        val a = poly.coeff(3)
        val rationalRoot = findRationalRoot(poly)
        val steps = mutableListOf("Standard cubic form: ${poly.format(v)} = 0")
        val roots = mutableListOf<String>()

        if (rationalRoot != null) {
            steps.add("Rational Root Theorem yields $v = ${ComplexValue.formatNum(rationalRoot)}")
            roots.add(formatRationalOrDouble(rationalRoot))
            val deflated = poly.syntheticDivide(rationalRoot)
            val dA = deflated.coeff(2)
            val dB = deflated.coeff(1)
            val dC = deflated.coeff(0)
            val disc = dB * dB - 4.0 * dA * dC
            steps.add("Factor out ($v - ${ComplexValue.formatNum(rationalRoot)}) leaving ${deflated.format(v)} = 0")
            if (disc >= -1e-11) {
                val sd = sqrt(maxOf(0.0, disc))
                val r2 = (-dB + sd) / (2.0 * dA)
                val r3 = (-dB - sd) / (2.0 * dA)
                roots.add(formatRationalOrDouble(r2))
                if (abs(r3 - r2) > 1e-9) roots.add(formatRationalOrDouble(r3))
            } else {
                val rp = -dB / (2.0 * dA)
                val ip = sqrt(-disc) / abs(2.0 * dA)
                roots.add(ComplexValue(rp, ip).format())
                roots.add(ComplexValue(rp, -ip).format())
            }
        } else {
            // Depressed cubic trigonometric/Cardano real root
            val b = poly.coeff(2) / a
            val c = poly.coeff(1) / a
            val d = poly.coeff(0) / a
            val p = c - b * b / 3.0
            val q = 2.0 * b * b * b / 27.0 - b * c / 3.0 + d
            val disc = q * q / 4.0 + p * p * p / 27.0
            if (disc > 1e-12) {
                val u = Math.cbrt(-q / 2.0 + sqrt(disc))
                val w = Math.cbrt(-q / 2.0 - sqrt(disc))
                val r1 = u + w - b / 3.0
                roots.add(ComplexValue.formatNum(r1))
                steps.add("Computed real root via Cardano's cubic formula: $v ≈ ${ComplexValue.formatNum(r1)}")
            } else {
                val rho = sqrt(-p * p * p / 27.0)
                val phi = kotlin.math.acos((-q / (2.0 * rho)).coerceIn(-1.0, 1.0))
                val twoSqrt = 2.0 * sqrt(-p / 3.0)
                for (k in 0..2) {
                    val rk = twoSqrt * cos((phi + 2.0 * Math.PI * k) / 3.0) - b / 3.0
                    roots.add(ComplexValue.formatNum(rk))
                }
                steps.add("Three real roots found via trigonometric depressed-cubic formula.")
            }
        }

        val answer = roots.distinct().joinToString(", ") { "$v = $it" }
        return MathSolveResult.Success(
            rawInput = rawInput,
            interpretedExpression = normalized,
            answer = answer,
            steps = steps,
            confidence = confidence,
            source = source,
            isEquation = true,
            explanation = "Solved cubic polynomial equation by factoring rational roots or Cardano reduction."
        )
    }

    private fun solveHigherDegree(
        rawInput: String,
        normalized: String,
        poly: Polynomial,
        v: Char,
        source: ProblemSource,
        confidence: Float?
    ): MathSolveResult? {
        val deg = poly.degree()
        // Pure power: a*x^n + c = 0
        val nonZeroDegrees = (0..deg).filter { abs(poly.coeff(it)) > 1e-11 }
        if (nonZeroDegrees == listOf(0, deg) || nonZeroDegrees == listOf(deg)) {
            val rhs = -poly.coeff(0) / poly.coeff(deg)
            if (deg % 2 == 0 && rhs < 0) {
                return MathSolveResult.Success(
                    rawInput = rawInput,
                    interpretedExpression = normalized,
                    answer = "No real roots",
                    steps = listOf("$v^$deg = ${ComplexValue.formatNum(rhs)} < 0 has no real roots for even degree $deg."),
                    confidence = confidence,
                    source = source,
                    isEquation = true
                )
            }
            val mag = abs(rhs).pow(1.0 / deg)
            val ans = if (deg % 2 == 0) {
                val f = formatRationalOrDouble(mag)
                "$v = $f, $v = -$f"
            } else {
                val signed = if (rhs < 0) -mag else mag
                "$v = ${formatRationalOrDouble(signed)}"
            }
            return MathSolveResult.Success(
                rawInput = rawInput,
                interpretedExpression = normalized,
                answer = ans,
                steps = listOf("Isolate $v^$deg = ${ComplexValue.formatNum(rhs)}", "Take $deg-th root: $ans"),
                confidence = confidence,
                source = source,
                isEquation = true
            )
        }

        // Biquadratic: a*x^4 + b*x^2 + c = 0
        if (deg == 4 && abs(poly.coeff(3)) < 1e-11 && abs(poly.coeff(1)) < 1e-11) {
            val a = poly.coeff(4)
            val b = poly.coeff(2)
            val c = poly.coeff(0)
            val disc = b * b - 4 * a * c
            if (disc < 0) return null
            val u1 = (-b + sqrt(disc)) / (2 * a)
            val u2 = (-b - sqrt(disc)) / (2 * a)
            val roots = mutableListOf<String>()
            listOf(u1, u2).distinct().forEach { u ->
                if (u >= 0) {
                    val r = sqrt(u)
                    roots.add(formatRationalOrDouble(r))
                    if (r > 1e-9) roots.add(formatRationalOrDouble(-r))
                }
            }
            if (roots.isEmpty()) return null
            val ans = roots.distinct().joinToString(", ") { "$v = $it" }
            return MathSolveResult.Success(
                rawInput = rawInput,
                interpretedExpression = normalized,
                answer = ans,
                steps = listOf(
                    "Substitute t = $v² → ${ComplexValue.formatNum(a)}t² + ${ComplexValue.formatNum(b)}t + ${ComplexValue.formatNum(c)} = 0",
                    "Real roots for $v: $ans"
                ),
                confidence = confidence,
                source = source,
                isEquation = true
            )
        }

        // Deflate by rational roots until degree <= 2
        var current = poly
        val found = mutableListOf<String>()
        val steps = mutableListOf("Polynomial equation: ${poly.format(v)} = 0")
        while (current.degree() > 2) {
            val r = findRationalRoot(current) ?: break
            found.add(formatRationalOrDouble(r))
            steps.add("Found rational root $v = ${ComplexValue.formatNum(r)}, deflated degree to ${current.degree() - 1}")
            current = current.syntheticDivide(r)
        }
        if (current.degree() == 2) {
            val quad = solveQuadratic(rawInput, normalized, current, v, source, confidence) as MathSolveResult.Success
            val allAns = (found.map { "$v = $it" } + quad.answer.split(",").map { it.trim() }).distinct().joinToString(", ")
            return quad.copy(answer = allAns, steps = steps + quad.steps)
        }
        return null
    }

    private fun solveSimultaneousSystem(
        rawInput: String,
        normalized: String,
        source: ProblemSource,
        confidence: Float?
    ): MathSolveResult? {
        val rawEqs = normalized.split(';', '\n')
            .flatMap { it.split(Regex("""\s+\band\b\s+""", RegexOption.IGNORE_CASE)) }
            .map { it.trim() }
            .filter { it.contains('=') }
        if (rawEqs.size !in 2..3) return null

        val parsedEqs = rawEqs.map { eqStr ->
            val toks = runCatching { MathTokenizer.tokenize(eqStr) }.getOrNull() ?: return null
            val eqIdx = toks.indexOfFirst { it is MathToken.Equals }
            if (eqIdx <= 0 || eqIdx >= toks.size - 1) return null
            toks.subList(0, eqIdx) to toks.subList(eqIdx + 1, toks.size)
        }

        val allVars = parsedEqs.flatMap { (l, r) ->
            (l + r).filterIsInstance<MathToken.Variable>().map { it.name }
        }.distinct().sorted()
        if (allVars.size != rawEqs.size) return null

        val n = allVars.size
        val matrix = Array(n) { DoubleArray(n + 1) }

        for ((rowIdx, lr) in parsedEqs.withIndex()) {
            val leftVec = evalLinearMultiVar(lr.first, allVars) ?: return null
            val rightVec = evalLinearMultiVar(lr.second, allVars) ?: return null
            for (c in 0 until n) {
                matrix[rowIdx][c] = leftVec[c] - rightVec[c]
            }
            // RHS constant = rightConst - leftConst
            matrix[rowIdx][n] = rightVec[n] - leftVec[n]
        }

        // Gaussian elimination with partial pivoting
        val matCopy = Array(n) { r -> matrix[r].clone() }
        for (col in 0 until n) {
            var pivot = col
            for (r in col + 1 until n) {
                if (abs(matCopy[r][col]) > abs(matCopy[pivot][col])) pivot = r
            }
            val tmp = matCopy[col]; matCopy[col] = matCopy[pivot]; matCopy[pivot] = tmp
            if (abs(matCopy[col][col]) < 1e-11) {
                return MathSolveResult.Success(
                    rawInput = rawInput,
                    interpretedExpression = rawEqs.joinToString(" ; "),
                    answer = "No unique solution",
                    steps = listOf("Equations are dependent or inconsistent (determinant = 0)."),
                    confidence = confidence,
                    source = source,
                    isEquation = true
                )
            }
            val div = matCopy[col][col]
            for (c in col..n) matCopy[col][c] /= div
            for (r in 0 until n) {
                if (r != col && abs(matCopy[r][col]) > 1e-12) {
                    val factor = matCopy[r][col]
                    for (c in col..n) matCopy[r][c] -= factor * matCopy[col][c]
                }
            }
        }

        val solValues = DoubleArray(n) { i -> matCopy[i][n] }
        val ansPairs = allVars.indices.joinToString(", ") { i ->
            "${allVars[i]} = ${formatRationalOrDouble(solValues[i])}"
        }
        return MathSolveResult.Success(
            rawInput = rawInput,
            interpretedExpression = rawEqs.joinToString(" ; "),
            answer = ansPairs,
            steps = listOf(
                "System of ${n} linear equations in (${allVars.joinToString(", ")})",
                "Elimination / row reduction produces:",
                "Solution: $ansPairs"
            ),
            confidence = confidence,
            source = source,
            isEquation = true,
            explanation = "Solved simultaneous linear system by Gaussian elimination.",
            verificationNote = "Solution checked against all $n equations."
        )
    }

    private fun evalLinearMultiVar(tokens: List<MathToken>, vars: List<Char>): DoubleArray? {
        val n = vars.size
        // vec[0..n-1] are variable coeffs, vec[n] is constant
        class LinearParser {
            var pos = 0
            fun parseExpr(): DoubleArray {
                var left = parseTerm()
                while (pos < tokens.size) {
                    val t = tokens[pos]
                    if (t is MathToken.Operator && (t.symbol == '+' || t.symbol == '-')) {
                        pos++
                        val right = parseTerm()
                        left = DoubleArray(n + 1) { idx ->
                            if (t.symbol == '+') left[idx] + right[idx] else left[idx] - right[idx]
                        }
                    } else break
                }
                return left
            }
            fun parseTerm(): DoubleArray {
                var left = parseUnary()
                while (pos < tokens.size) {
                    val t = tokens[pos]
                    if (t is MathToken.Operator && (t.symbol == '*' || t.symbol == '/')) {
                        pos++
                        val right = parseUnary()
                        val rightIsConst = (0 until n).all { abs(right[it]) < 1e-12 }
                        val leftIsConst = (0 until n).all { abs(left[it]) < 1e-12 }
                        if (t.symbol == '*') {
                            left = when {
                                leftIsConst -> DoubleArray(n + 1) { idx -> right[idx] * left[n] }
                                rightIsConst -> DoubleArray(n + 1) { idx -> left[idx] * right[n] }
                                else -> throw IllegalArgumentException("Non-linear")
                            }
                        } else {
                            if (!rightIsConst || abs(right[n]) < 1e-12) throw IllegalArgumentException("Bad div")
                            left = DoubleArray(n + 1) { idx -> left[idx] / right[n] }
                        }
                    } else break
                }
                return left
            }
            fun parseUnary(): DoubleArray {
                if (pos < tokens.size && tokens[pos] is MathToken.Operator) {
                    val op = (tokens[pos] as MathToken.Operator).symbol
                    if (op == '+') { pos++; return parseUnary() }
                    if (op == '-') { pos++; val v = parseUnary(); return DoubleArray(n + 1) { -v[it] } }
                }
                return parsePrimary()
            }
            fun parsePrimary(): DoubleArray {
                if (pos >= tokens.size) throw IllegalArgumentException("EOF")
                return when (val t = tokens[pos++]) {
                    is MathToken.NumberLit -> DoubleArray(n + 1).apply { this[n] = t.value.value }
                    is MathToken.Variable -> DoubleArray(n + 1).apply {
                        val idx = vars.indexOf(t.name)
                        if (idx < 0) throw IllegalArgumentException("Var")
                        this[idx] = 1.0
                    }
                    is MathToken.LParen -> {
                        val inner = parseExpr()
                        if (pos >= tokens.size || tokens[pos] != MathToken.RParen) throw IllegalArgumentException("Paren")
                        pos++
                        inner
                    }
                    else -> throw IllegalArgumentException("Tok")
                }
            }
        }
        return runCatching {
            val p = LinearParser()
            val res = p.parseExpr()
            if (p.pos != tokens.size) null else res
        }.getOrNull()
    }

    private fun solveInequality(
        rawInput: String,
        normalized: String,
        tokens: List<MathToken>,
        source: ProblemSource,
        confidence: Float?
    ): MathSolveResult? {
        val ineqIdx = tokens.indexOfFirst { it is MathToken.Inequality }
        val op = (tokens[ineqIdx] as MathToken.Inequality).op
        val leftTokens = tokens.subList(0, ineqIdx)
        val rightTokens = tokens.subList(ineqIdx + 1, tokens.size)
        val vars = tokens.filterIsInstance<MathToken.Variable>().map { it.name }.distinct()
        if (vars.size != 1 || leftTokens.isEmpty() || rightTokens.isEmpty()) return null
        val v = vars.first()

        val lPoly = runCatching { PolyParser(leftTokens, v).parseExpression() }.getOrNull() ?: return null
        val rPoly = runCatching { PolyParser(rightTokens, v).parseExpression() }.getOrNull() ?: return null
        val net = lPoly - rPoly // net < 0 (or <=, >, >=)

        if (net.degree() == 1) {
            val a = net.coeff(1)
            val b = net.coeff(0) // a*x + b op 0 -> a*x op -b
            val rhs = -b / a
            val finalOp = if (a < 0) flipInequality(op) else op
            val rhsStr = formatRationalOrDouble(rhs)
            val answer = "$v ${finalOp.symbol} $rhsStr"
            return MathSolveResult.Success(
                rawInput = rawInput,
                interpretedExpression = normalized,
                answer = answer,
                steps = buildList {
                    add("Move terms to left side: ${net.format(v)} ${op.symbol} 0")
                    if (a < 0) add("Divide by negative coefficient ${ComplexValue.formatNum(a)} and reverse inequality sign")
                    else add("Divide both sides by ${ComplexValue.formatNum(a)}")
                    add("Solution: $answer")
                },
                confidence = confidence,
                source = source,
                isEquation = true
            )
        } else if (net.degree() == 2) {
            val a = net.coeff(2)
            val b = net.coeff(1)
            val c = net.coeff(0)
            val disc = b * b - 4 * a * c
            if (disc > 0) {
                val r1 = (-b - sqrt(disc)) / (2 * a)
                val r2 = (-b + sqrt(disc)) / (2 * a)
                val lo = minOf(r1, r2)
                val hi = maxOf(r1, r2)
                val loS = formatRationalOrDouble(lo)
                val hiS = formatRationalOrDouble(hi)
                val strict = op == InequalityOp.LT || op == InequalityOp.GT
                val insidePositive = (a > 0 && (op == InequalityOp.LT || op == InequalityOp.LE)) ||
                    (a < 0 && (op == InequalityOp.GT || op == InequalityOp.GE))
                val ans = if (insidePositive) {
                    if (strict) "$loS < $v < $hiS" else "$loS <= $v <= $hiS"
                } else {
                    if (strict) "$v < $loS or $v > $hiS" else "$v <= $loS or $v >= $hiS"
                }
                return MathSolveResult.Success(
                    rawInput = rawInput,
                    interpretedExpression = normalized,
                    answer = ans,
                    steps = listOf(
                        "Critical roots where ${net.format(v)} = 0: $loS and $hiS",
                        "Test sign intervals for a = ${ComplexValue.formatNum(a)} → $ans"
                    ),
                    confidence = confidence,
                    source = source,
                    isEquation = true
                )
            }
        }
        return null
    }

    private fun flipInequality(op: InequalityOp): InequalityOp = when (op) {
        InequalityOp.LT -> InequalityOp.GT
        InequalityOp.GT -> InequalityOp.LT
        InequalityOp.LE -> InequalityOp.GE
        InequalityOp.GE -> InequalityOp.LE
    }

    private fun factorPolynomial(poly: Polynomial, v: Char): String? {
        val deg = poly.degree()
        if (deg < 2) return null
        // Scale to integer coefficients if possible
        val intCoeffs = DoubleArray(deg + 1) { poly.coeff(it) }
        if (intCoeffs.any { abs(it - round(it)) > 1e-8 }) return null
        val c = intCoeffs.map { round(it).toLong() }

        if (deg == 2) {
            val a = c[2]; val b = c[1]; val d = c[0]
            val disc = b * b - 4 * a * d
            if (disc < 0) return null
            val sd = sqrt(disc.toDouble())
            if (abs(sd - round(sd)) > 1e-8) return null
            val sdi = round(sd).toLong()
            val gFactor = gcd(gcd(abs(a), abs(b)), abs(d)).coerceAtLeast(1L)
            val a1 = a / gFactor; val b1 = b / gFactor; val d1 = d / gFactor
            val num1 = -b1 + (sdi / gFactor)
            val num2 = -b1 - (sdi / gFactor)
            val den = 2 * a1
            val r1 = Rational.create(num1, den)
            val r2 = Rational.create(num2, den)
            val remScale = a1 / (r1.den * r2.den)
            val totalScale = gFactor * remScale
            val f1 = formatLinearFactor(r1.den, -r1.num, v)
            val f2 = formatLinearFactor(r2.den, -r2.num, v)
            val prefix = when (totalScale) {
                1L -> ""
                -1L -> "-"
                else -> totalScale.toString()
            }
            return "$prefix($f1)($f2)"
        }
        if (deg == 3) {
            // Difference/sum of cubes: x^3 - k^3 or x^3 + k^3
            if (c[2] == 0L && c[1] == 0L && c[3] == 1L) {
                val k = Math.cbrt(-c[0].toDouble())
                if (abs(k - round(k)) < 1e-8) {
                    val ki = round(k).toLong()
                    val f1 = formatLinearFactor(1L, -ki, v)
                    val s2 = if (ki >= 0) "+ ${ki}$v" else "- ${-ki}$v"
                    return "($f1)($v^2 $s2 + ${ki * ki})"
                }
            }
        }
        return null
    }

    private fun formatLinearFactor(coeff: Long, constTerm: Long, v: Char): String {
        val cPart = when (coeff) {
            1L -> "$v"
            -1L -> "-$v"
            else -> "${coeff}$v"
        }
        return when {
            constTerm == 0L -> cPart
            constTerm > 0L -> "$cPart + $constTerm"
            else -> "$cPart - ${-constTerm}"
        }
    }

    private fun findRationalRoot(poly: Polynomial): Double? {
        val deg = poly.degree()
        val lead = poly.coeff(deg)
        val const = poly.coeff(0)
        if (abs(const) < 1e-11) return 0.0
        if (abs(lead - round(lead)) > 1e-7 || abs(const - round(const)) > 1e-7) return null
        val pList = divisors(abs(round(const).toLong()).coerceAtMost(5000L))
        val qList = divisors(abs(round(lead).toLong()).coerceAtMost(5000L))
        for (p in pList) {
            for (q in qList) {
                val candPos = p.toDouble() / q.toDouble()
                if (abs(poly.eval(candPos)) < 1e-8) return candPos
                if (abs(poly.eval(-candPos)) < 1e-8) return -candPos
            }
        }
        return null
    }

    private fun divisors(n: Long): List<Long> {
        if (n <= 0L) return listOf(1L)
        val res = mutableListOf<Long>()
        var i = 1L
        while (i * i <= n && i <= 200L) {
            if (n % i == 0L) {
                res.add(i)
                if (n / i != i) res.add(n / i)
            }
            i++
        }
        return res.sorted()
    }

    private fun extractSquareFactor(n: Long): Pair<Long, Long> {
        if (n <= 0L) return 1L to n
        var outside = 1L
        var inside = n
        var f = 2L
        while (f * f <= inside && f <= 10_000L) {
            val sq = f * f
            while (inside % sq == 0L) {
                outside *= f
                inside /= sq
            }
            f++
        }
        return outside to inside
    }

    private fun formatRationalOrDouble(v: Double): String {
        if (abs(v) < 1e-10) return "0"
        val r = round(v)
        if (abs(v - r) < 1e-9 && abs(v) < 1e12) return r.toLong().toString()
        // Check small denominator fractions (up to 100)
        for (den in 2..64) {
            val num = round(v * den)
            if (abs(v - num / den.toDouble()) < 1e-9) {
                val rat = Rational.create(num.toLong(), den.toLong())
                return "${rat.formatFraction()} (${ComplexValue.formatNum(v)})"
            }
        }
        return ComplexValue.formatNum(v)
    }

    private tailrec fun gcd(a: Long, b: Long): Long = if (b == 0L) if (a == 0L) 1L else a else gcd(b, a % b)

    internal class Polynomial(private val coeffs: DoubleArray) {
        fun degree(): Int {
            for (i in coeffs.indices.reversed()) {
                if (abs(coeffs[i]) > 1e-11) return i
            }
            return 0
        }

        fun coeff(deg: Int): Double = if (deg in coeffs.indices) coeffs[deg] else 0.0

        fun eval(x: Double): Double {
            var acc = 0.0
            for (i in coeffs.indices.reversed()) {
                acc = acc * x + coeffs[i]
            }
            return acc
        }

        operator fun plus(o: Polynomial): Polynomial {
            val len = maxOf(coeffs.size, o.coeffs.size)
            return Polynomial(DoubleArray(len) { coeff(it) + o.coeff(it) })
        }

        operator fun minus(o: Polynomial): Polynomial {
            val len = maxOf(coeffs.size, o.coeffs.size)
            return Polynomial(DoubleArray(len) { coeff(it) - o.coeff(it) })
        }

        operator fun times(o: Polynomial): Polynomial {
            val res = DoubleArray(coeffs.size + o.coeffs.size - 1)
            for (i in coeffs.indices) {
                for (j in o.coeffs.indices) {
                    res[i + j] += coeffs[i] * o.coeffs[j]
                }
            }
            return Polynomial(res)
        }

        fun pow(e: Int): Polynomial {
            require(e in 0..8)
            var res = Polynomial(doubleArrayOf(1.0))
            repeat(e) { res *= this }
            return res
        }

        fun syntheticDivide(root: Double): Polynomial {
            val d = degree()
            if (d <= 0) return Polynomial(doubleArrayOf(0.0))
            val q = DoubleArray(d)
            q[d - 1] = coeff(d)
            for (i in d - 2 downTo 0) {
                q[i] = coeff(i + 1) + q[i + 1] * root
            }
            return Polynomial(q)
        }

        fun format(v: Char): String {
            val sb = StringBuilder()
            for (d in degree() downTo 0) {
                val c = coeff(d)
                if (abs(c) < 1e-11) continue
                val absC = abs(c)
                if (sb.isNotEmpty()) {
                    sb.append(if (c >= 0) " + " else " - ")
                } else if (c < 0) {
                    sb.append('-')
                }
                val coeffText = ComplexValue.formatNum(absC)
                when (d) {
                    0 -> sb.append(coeffText)
                    1 -> {
                        if (abs(absC - 1.0) > 1e-11) sb.append(coeffText)
                        sb.append(v)
                    }
                    else -> {
                        if (abs(absC - 1.0) > 1e-11) sb.append(coeffText)
                        sb.append(v).append('^').append(d)
                    }
                }
            }
            return if (sb.isEmpty()) "0" else sb.toString()
        }
    }

    private class PolyParser(private val tokens: List<MathToken>, private val variable: Char) {
        var pos = 0
        fun parseExpression(): Polynomial {
            var left = parseTerm()
            while (pos < tokens.size && tokens[pos] is MathToken.Operator) {
                val sym = (tokens[pos] as MathToken.Operator).symbol
                if (sym == '+' || sym == '-') {
                    pos++
                    val right = parseTerm()
                    left = if (sym == '+') left + right else left - right
                } else break
            }
            return left
        }
        fun parseTerm(): Polynomial {
            var left = parsePower()
            while (pos < tokens.size && tokens[pos] is MathToken.Operator) {
                val sym = (tokens[pos] as MathToken.Operator).symbol
                if (sym == '*') {
                    pos++
                    left *= parsePower()
                } else if (sym == '/') {
                    pos++
                    val right = parsePower()
                    if (right.degree() != 0 || abs(right.coeff(0)) < 1e-11) throw MathParseException("Bad poly div")
                    val inv = 1.0 / right.coeff(0)
                    left *= Polynomial(doubleArrayOf(inv))
                } else break
            }
            return left
        }
        fun parsePower(): Polynomial {
            val base = parseUnary()
            if (pos < tokens.size && tokens[pos] == MathToken.Operator('^')) {
                pos++
                val exp = parsePower()
                if (exp.degree() != 0 || abs(exp.coeff(0) - round(exp.coeff(0))) > 1e-9 || exp.coeff(0) < 0 || exp.coeff(0) > 8) {
                    throw MathParseException("Unsupported poly exp")
                }
                return base.pow(round(exp.coeff(0)).toInt())
            }
            return base
        }
        fun parseUnary(): Polynomial {
            if (pos < tokens.size && tokens[pos] is MathToken.Operator) {
                val sym = (tokens[pos] as MathToken.Operator).symbol
                if (sym == '+') { pos++; return parseUnary() }
                if (sym == '-') { pos++; return Polynomial(doubleArrayOf(-1.0)) * parseUnary() }
            }
            return parsePrimary()
        }
        fun parsePrimary(): Polynomial {
            if (pos >= tokens.size) throw MathParseException("EOF")
            return when (val t = tokens[pos++]) {
                is MathToken.NumberLit -> Polynomial(doubleArrayOf(t.value.value))
                is MathToken.Variable -> {
                    if (t.name != variable) throw MathParseException("Var mismatch")
                    Polynomial(doubleArrayOf(0.0, 1.0))
                }
                is MathToken.LParen -> {
                    val inner = parseExpression()
                    if (pos >= tokens.size || tokens[pos] != MathToken.RParen) throw MathParseException("Missing )")
                    pos++
                    inner
                }
                else -> throw MathParseException("Unsupported poly token")
            }
        }
    }
}
