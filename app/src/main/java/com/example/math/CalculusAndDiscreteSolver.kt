package com.example.math

import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.round
import kotlin.math.sqrt

/**
 * Deterministic Calculus (limits, symbolic derivatives, polynomial/elementary integrals,
 * basic separable ODEs), Matrices & Determinants, Vectors, Statistics, Number Theory,
 * and Sequences/Series solver.
 */
internal object CalculusAndDiscreteSolver {

    fun trySolve(
        rawInput: String,
        source: ProblemSource,
        confidence: Float?,
        angleUnitDegrees: Boolean
    ): MathSolveResult? {
        val trimmed = rawInput.trim()
        val lower = trimmed.lowercase()

        // 1. Matrix operations & determinant: det([[1,2],[3,4]]), [[1,2],[3,4]] * [[5,6],[7,8]]
        solveMatrix(trimmed, source, confidence)?.let { return it }

        // 2. Vectors: dot([1,2,3], [4,5,6]), cross([1,0,0],[0,1,0]), mag([3,4])
        solveVector(trimmed, lower, source, confidence)?.let { return it }

        // 3. Calculus: Limits, Symbolic Differentiation, Integrals, Basic ODEs
        solveCalculus(trimmed, lower, source, confidence, angleUnitDegrees)?.let { return it }

        // 4. Statistics: mean(...), median(...), mode(...), variance(...), std(...)
        solveStatistics(trimmed, lower, source, confidence)?.let { return it }

        // 5. Number theory: isprime(n), primefactors(n), fib(n)
        solveNumberTheory(trimmed, lower, source, confidence)?.let { return it }

        // 6. Sequences & Series: next term or nth term / sum of AP or GP
        solveSequences(trimmed, lower, source, confidence)?.let { return it }

        return null
    }

    private fun parseMatrixLiteral(raw: String): List<List<Double>>? {
        val cleaned = raw.trim()
        if (!cleaned.startsWith("[[") || !cleaned.endsWith("]]")) return null
        val inner = cleaned.removePrefix("[[").removeSuffix("]]")
        val rowStrings = inner.split(Regex("""\]\s*,\s*\["""))
        val rows = rowStrings.map { rowStr ->
            rowStr.split(',').mapNotNull { it.trim().toDoubleOrNull() }
        }
        if (rows.isEmpty() || rows.any { it.isEmpty() || it.size != rows[0].size }) return null
        return rows
    }

    private fun determinant(m: List<List<Double>>): Double {
        val n = m.size
        require(n == m[0].size) { "Determinant requires square matrix" }
        if (n == 1) return m[0][0]
        if (n == 2) return m[0][0] * m[1][1] - m[0][1] * m[1][0]
        if (n == 3) {
            return m[0][0] * (m[1][1] * m[2][2] - m[1][2] * m[2][1]) -
                m[0][1] * (m[1][0] * m[2][2] - m[1][2] * m[2][0]) +
                m[0][2] * (m[1][0] * m[2][1] - m[1][1] * m[2][0])
        }
        // Gaussian elimination determinant
        val a = Array(n) { r -> m[r].toDoubleArray() }
        var det = 1.0
        for (i in 0 until n) {
            var pivot = i
            for (r in i + 1 until n) if (abs(a[r][i]) > abs(a[pivot][i])) pivot = r
            if (pivot != i) {
                val tmp = a[i]; a[i] = a[pivot]; a[pivot] = tmp; det = -det
            }
            if (abs(a[i][i]) < 1e-12) return 0.0
            det *= a[i][i]
            for (r in i + 1 until n) {
                val f = a[r][i] / a[i][i]
                for (c in i until n) a[r][c] -= f * a[i][c]
            }
        }
        return det
    }

    private fun formatMatrix(m: List<List<Double>>): String =
        m.joinToString(", ", "[", "]") { row ->
            row.joinToString(", ", "[", "]") { ComplexValue.formatNum(it) }
        }

    private fun solveMatrix(trimmed: String, source: ProblemSource, confidence: Float?): MathSolveResult? {
        val detMatch = Regex("""^(?:det|determinant)\s*\(\s*(\[\[.+?\]\])\s*\)$""", RegexOption.IGNORE_CASE)
            .matchEntire(trimmed)
        if (detMatch != null) {
            val mat = parseMatrixLiteral(detMatch.groupValues[1]) ?: return null
            if (mat.size != mat[0].size) return null
            val d = determinant(mat)
            return MathSolveResult.Success(
                rawInput = trimmed,
                interpretedExpression = "det(${formatMatrix(mat)})",
                answer = ComplexValue.formatNum(d),
                steps = listOf("Computed ${mat.size}×${mat.size} determinant via cofactor/elimination = ${ComplexValue.formatNum(d)}"),
                confidence = confidence,
                source = source
            )
        }

        val transMatch = Regex("""^(?:transpose|T)\s*\(\s*(\[\[.+?\]\])\s*\)$""", RegexOption.IGNORE_CASE)
            .matchEntire(trimmed)
        if (transMatch != null) {
            val mat = parseMatrixLiteral(transMatch.groupValues[1]) ?: return null
            val rows = mat.size; val cols = mat[0].size
            val res = List(cols) { c -> List(rows) { r -> mat[r][c] } }
            return MathSolveResult.Success(
                rawInput = trimmed,
                interpretedExpression = "transpose(${formatMatrix(mat)})",
                answer = formatMatrix(res),
                steps = listOf("Swapped rows and columns (${rows}×${cols} → ${cols}×${rows})"),
                confidence = confidence,
                source = source
            )
        }

        val invMatch = Regex("""^(?:inv|inverse)\s*\(\s*(\[\[.+?\]\])\s*\)$""", RegexOption.IGNORE_CASE)
            .matchEntire(trimmed)
        if (invMatch != null) {
            val mat = parseMatrixLiteral(invMatch.groupValues[1]) ?: return null
            if (mat.size != 2 || mat[0].size != 2) return null
            val det = determinant(mat)
            if (abs(det) < 1e-12) {
                return MathSolveResult.Success(trimmed, "inv(${formatMatrix(mat)})", "Singular (no inverse, det = 0)", steps = listOf("Determinant = 0, matrix is not invertible."), confidence = confidence, source = source)
            }
            val inv = listOf(
                listOf(mat[1][1] / det, -mat[0][1] / det),
                listOf(-mat[1][0] / det, mat[0][0] / det)
            )
            return MathSolveResult.Success(
                rawInput = trimmed,
                interpretedExpression = "inv(${formatMatrix(mat)})",
                answer = formatMatrix(inv),
                steps = listOf("det = ${ComplexValue.formatNum(det)}", "A⁻¹ = (1/det) × [[d, -b], [-c, a]] = ${formatMatrix(inv)}"),
                confidence = confidence,
                source = source
            )
        }

        val binMat = Regex("""^(\[\[.+?\]\])\s*([+\-*×])\s*(\[\[.+?\]\])$""").matchEntire(trimmed)
        if (binMat != null) {
            val a = parseMatrixLiteral(binMat.groupValues[1]) ?: return null
            val op = binMat.groupValues[2]
            val b = parseMatrixLiteral(binMat.groupValues[3]) ?: return null
            val result: List<List<Double>>? = when (op) {
                "+", "-" -> if (a.size == b.size && a[0].size == b[0].size) {
                    List(a.size) { r -> List(a[0].size) { c -> if (op == "+") a[r][c] + b[r][c] else a[r][c] - b[r][c] } }
                } else null
                "*", "×" -> if (a[0].size == b.size) {
                    List(a.size) { r ->
                        List(b[0].size) { c ->
                            (0 until a[0].size).sumOf { k -> a[r][k] * b[k][c] }
                        }
                    }
                } else null
                else -> null
            }
            if (result != null) {
                return MathSolveResult.Success(
                    rawInput = trimmed,
                    interpretedExpression = "${formatMatrix(a)} $op ${formatMatrix(b)}",
                    answer = formatMatrix(result),
                    steps = listOf("Matrix operation result (${result.size}×${result[0].size}): ${formatMatrix(result)}"),
                    confidence = confidence,
                    source = source
                )
            }
        }
        return null
    }

    private fun parseVector(raw: String): List<Double>? {
        val cleaned = raw.trim().removeSurrounding("[", "]").removeSurrounding("<", ">").removeSurrounding("(", ")")
        val nums = cleaned.split(',').mapNotNull { it.trim().toDoubleOrNull() }
        return if (nums.size >= 2) nums else null
    }

    private fun solveVector(trimmed: String, lower: String, source: ProblemSource, confidence: Float?): MathSolveResult? {
        val dotMatch = Regex("""^(?:dot)\s*\(\s*(\[[^\]]+\])\s*,\s*(\[[^\]]+\])\s*\)$""", RegexOption.IGNORE_CASE).matchEntire(trimmed)
        if (dotMatch != null) {
            val u = parseVector(dotMatch.groupValues[1]) ?: return null
            val v = parseVector(dotMatch.groupValues[2]) ?: return null
            if (u.size != v.size) return null
            val d = u.indices.sumOf { u[it] * v[it] }
            return MathSolveResult.Success(
                rawInput = trimmed,
                interpretedExpression = "$u · $v",
                answer = ComplexValue.formatNum(d),
                steps = listOf("Dot product = Σ(uᵢ × vᵢ) = ${ComplexValue.formatNum(d)}"),
                confidence = confidence,
                source = source
            )
        }
        val crossMatch = Regex("""^(?:cross)\s*\(\s*(\[[^\]]+\])\s*,\s*(\[[^\]]+\])\s*\)$""", RegexOption.IGNORE_CASE).matchEntire(trimmed)
        if (crossMatch != null) {
            val u = parseVector(crossMatch.groupValues[1]) ?: return null
            val v = parseVector(crossMatch.groupValues[2]) ?: return null
            if (u.size != 3 || v.size != 3) return null
            val c = listOf(
                u[1] * v[2] - u[2] * v[1],
                u[2] * v[0] - u[0] * v[2],
                u[0] * v[1] - u[1] * v[0]
            )
            val ans = c.joinToString(", ", "[", "]") { ComplexValue.formatNum(it) }
            return MathSolveResult.Success(trimmed, "$u × $v", ans, steps = listOf("Cross product u × v = $ans"), confidence = confidence, source = source)
        }
        val magMatch = Regex("""^(?:mag|magnitude|norm)\s*\(\s*(\[[^\]]+\])\s*\)$""", RegexOption.IGNORE_CASE).matchEntire(trimmed)
        if (magMatch != null) {
            val u = parseVector(magMatch.groupValues[1]) ?: return null
            val mag = sqrt(u.sumOf { it * it })
            return MathSolveResult.Success(trimmed, "|$u|", ComplexValue.formatNum(mag), steps = listOf("Magnitude |v| = √(Σvᵢ²) = ${ComplexValue.formatNum(mag)}"), confidence = confidence, source = source)
        }
        return null
    }

    private fun solveCalculus(
        trimmed: String,
        lower: String,
        source: ProblemSource,
        confidence: Float?,
        angleUnitDegrees: Boolean
    ): MathSolveResult? {
        // A. Symbolic derivative: d/dx(expr) or derivative of expr
        val derivMatch = Regex("""^(?:d/d([a-z])|diff(?:erentiate)?)\s*\(?(.+?)\)?$""", RegexOption.IGNORE_CASE).matchEntire(trimmed)
        if (derivMatch != null) {
            val v = derivMatch.groupValues[1].firstOrNull()?.lowercaseChar() ?: 'x'
            var expr = derivMatch.groupValues[2].trim()
            if (expr.startsWith("(") && expr.endsWith(")")) expr = expr.drop(1).dropLast(1).trim()
            val norm = runCatching { MathNormalizer.normalize(expr, angleUnitDegrees = false) }.getOrNull() ?: expr
            differentiatePolynomialOrElementary(norm, v)?.let { (derivStr, stepList) ->
                return MathSolveResult.Success(
                    rawInput = trimmed,
                    interpretedExpression = "d/d$v ($norm)",
                    answer = derivStr,
                    steps = stepList,
                    confidence = confidence,
                    source = source,
                    explanation = "Differentiated term-by-term with standard power/elementary calculus rules."
                )
            }
        }

        // B. Definite integral: integral from a to b of expr  |  integrate(expr, a, b)
        val defIntMatch = Regex(
            """^(?:definite\s+)?integral\s+from\s+(-?\d+(?:\.\d+)?)\s+to\s+(-?\d+(?:\.\d+)?)\s+(?:of\s+)?(.+?)(?:\s*d([a-z]))?$""",
            RegexOption.IGNORE_CASE
        ).matchEntire(trimmed)
        if (defIntMatch != null) {
            val a = defIntMatch.groupValues[1].toDoubleOrNull() ?: return null
            val b = defIntMatch.groupValues[2].toDoubleOrNull() ?: return null
            val body = defIntMatch.groupValues[3].trim()
            val v = defIntMatch.groupValues[4].firstOrNull()?.lowercaseChar() ?: 'x'
            val valNum = simpsonIntegral(body, v, a, b)
            if (valNum != null) {
                return MathSolveResult.Success(
                    rawInput = trimmed,
                    interpretedExpression = "∫[$a to $b] ($body) d$v",
                    answer = ComplexValue.formatNum(valNum),
                    steps = listOf(
                        "Evaluate definite integral of $body from $a to $b",
                        "Result ≈ ${ComplexValue.formatNum(valNum)}"
                    ),
                    confidence = confidence,
                    source = source
                )
            }
        }

        // C. Indefinite integral: ∫(expr)dx or integrate(expr)
        val indefMatch = Regex("""^(?:∫|integrate|integral(?:\s+of)?)\s*\(?(.+?)\)?(?:\s*d([a-z]))?$""", RegexOption.IGNORE_CASE)
            .matchEntire(trimmed)
        if (indefMatch != null) {
            var body = indefMatch.groupValues[1].trim()
            if (body.startsWith("(") && body.endsWith(")")) body = body.drop(1).dropLast(1).trim()
            val v = indefMatch.groupValues[2].firstOrNull()?.lowercaseChar() ?: 'x'
            integratePolynomialOrElementary(body, v)?.let { (antideriv, stepList) ->
                return MathSolveResult.Success(
                    rawInput = trimmed,
                    interpretedExpression = "∫($body) d$v",
                    answer = "$antideriv + C",
                    steps = stepList,
                    confidence = confidence,
                    source = source,
                    explanation = "Applied elementary antiderivative / power rules with constant of integration C."
                )
            }
        }

        // D. Separable basic ODE: dy/dx = expr(x) or dy/dx = k*y
        val odeMatch = Regex("""^dy/dx\s*=\s*(.+)$""", RegexOption.IGNORE_CASE).matchEntire(trimmed)
        if (odeMatch != null) {
            val rhs = odeMatch.groupValues[1].trim()
            val kyMatch = Regex("""^(-?\d*(?:\.\d+)?)?\s*\*?\s*y$""").matchEntire(rhs)
            if (kyMatch != null) {
                val kStr = kyMatch.groupValues[1]
                val k = when (kStr) { "", "+" -> "1"; "-" -> "-1"; else -> kStr }
                return MathSolveResult.Success(
                    rawInput = trimmed,
                    interpretedExpression = "dy/dx = $rhs",
                    answer = "y = C·e^(${if (k == "1") "" else k}x)",
                    steps = listOf("Separate variables: dy/y = ${k}dx", "Integrate both sides: ln|y| = ${k}x + C₁ → y = C·e^(${if (k == "1") "" else k}x)"),
                    confidence = confidence,
                    source = source,
                    isEquation = true
                )
            }
            if (!rhs.contains('y')) {
                integratePolynomialOrElementary(rhs, 'x')?.let { (anti, steps) ->
                    return MathSolveResult.Success(
                        rawInput = trimmed,
                        interpretedExpression = "dy/dx = $rhs",
                        answer = "y = $anti + C",
                        steps = listOf("Integrate both sides directly with respect to x") + steps,
                        confidence = confidence,
                        source = source,
                        isEquation = true
                    )
                }
            }
        }

        // E. Limit: lim x->a (expr) or limit x->a of expr
        val limMatch = Regex("""^lim(?:it)?\s*(?:_\{)?\s*([a-z])\s*->\s*(-?\d+(?:\.\d+)?)\s*\}?\s*(?:of\s+)?(.+)$""", RegexOption.IGNORE_CASE)
            .matchEntire(trimmed)
        if (limMatch != null) {
            val v = limMatch.groupValues[1].lowercase()[0]
            val a = limMatch.groupValues[2].toDoubleOrNull() ?: return null
            val body = limMatch.groupValues[3].trim()
            val norm = runCatching { MathNormalizer.normalize(body, angleUnitDegrees = false) }.getOrNull() ?: body
            val leftH = evalAt(norm, v, a - 1e-6)
            val rightH = evalAt(norm, v, a + 1e-6)
            val leftH2 = evalAt(norm, v, a - 1e-5)
            val rightH2 = evalAt(norm, v, a + 1e-5)
            if (leftH != null && rightH != null && leftH2 != null && rightH2 != null &&
                leftH.isFinite() && rightH.isFinite() && abs(leftH - rightH) < 1e-3 && abs(leftH - leftH2) < 1e-2
            ) {
                val limitVal = (leftH + rightH) / 2.0
                return MathSolveResult.Success(
                    rawInput = trimmed,
                    interpretedExpression = "lim($v → ${ComplexValue.formatNum(a)}) $body",
                    answer = ComplexValue.formatNum(limitVal),
                    steps = listOf(
                        "Left-hand approach (${ComplexValue.formatNum(a)} - 10⁻⁶): ${ComplexValue.formatNum(leftH)}",
                        "Right-hand approach (${ComplexValue.formatNum(a)} + 10⁻⁶): ${ComplexValue.formatNum(rightH)}",
                        "Limit converges to ${ComplexValue.formatNum(limitVal)}"
                    ),
                    confidence = confidence,
                    source = source,
                    explanation = "Evaluated two-sided convergence near $v = ${ComplexValue.formatNum(a)}."
                )
            }
        }
        return null
    }

    private fun differentiatePolynomialOrElementary(normExpr: String, v: Char): Pair<String, List<String>>? {
        val compact = normExpr.replace(" ", "")
        when (compact) {
            "sin($v)" -> return "cos($v)" to listOf("d/d$v [sin($v)] = cos($v)")
            "cos($v)" -> return "-sin($v)" to listOf("d/d$v [cos($v)] = -sin($v)")
            "tan($v)" -> return "sec^2($v)" to listOf("d/d$v [tan($v)] = sec²($v)")
            "ln($v)" -> return "1/$v" to listOf("d/d$v [ln($v)] = 1/$v")
            "e^($v)", "e^$v", "exp($v)" -> return "e^$v" to listOf("d/d$v [e^$v] = e^$v")
        }
        // Polynomial differentiation
        val tokens = runCatching { MathTokenizer.tokenize(normExpr) }.getOrNull() ?: return null
        val coeffs = extractPolynomialCoeffs(tokens, v) ?: return null
        val steps = mutableListOf("Apply power rule d/d$v [c·$v^n] = c·n·$v^(n-1)")
        val derivCoeffs = DoubleArray(maxOf(1, coeffs.size - 1))
        for (deg in 1 until coeffs.size) {
            derivCoeffs[deg - 1] = coeffs[deg] * deg
        }
        val polyStr = AlgebraSolver.Polynomial(derivCoeffs).format(v)
        steps.add("Result: $polyStr")
        return polyStr to steps
    }

    private fun integratePolynomialOrElementary(body: String, v: Char): Pair<String, List<String>>? {
        val norm = runCatching { MathNormalizer.normalize(body, angleUnitDegrees = false) }.getOrNull() ?: body
        val compact = norm.replace(" ", "")
        when (compact) {
            "sin($v)" -> return "-cos($v)" to listOf("∫sin($v) d$v = -cos($v) + C")
            "cos($v)" -> return "sin($v)" to listOf("∫cos($v) d$v = sin($v) + C")
            "1/$v" -> return "ln|$v|" to listOf("∫(1/$v) d$v = ln|$v| + C")
            "e^$v", "e^($v)", "exp($v)" -> return "e^$v" to listOf("∫e^$v d$v = e^$v + C")
        }
        val tokens = runCatching { MathTokenizer.tokenize(norm) }.getOrNull() ?: return null
        val coeffs = extractPolynomialCoeffs(tokens, v) ?: return null
        val intCoeffs = DoubleArray(coeffs.size + 1)
        for (deg in coeffs.indices) {
            intCoeffs[deg + 1] = coeffs[deg] / (deg + 1).toDouble()
        }
        val polyStr = AlgebraSolver.Polynomial(intCoeffs).format(v)
        return polyStr to listOf(
            "Apply power rule ∫c·$v^n d$v = c·$v^(n+1) / (n+1)",
            "Antiderivative: $polyStr + C"
        )
    }

    private fun extractPolynomialCoeffs(tokens: List<MathToken>, v: Char): DoubleArray? {
        if (tokens.any { it is MathToken.FunctionName || it is MathToken.Equals }) return null
        val maxDeg = 6
        if (tokens.filterIsInstance<MathToken.Variable>().any { it.name != v }) return null

        class PolyCoeffParser {
            var pos = 0

            fun parseExpr(): DoubleArray {
                var left = parseTerm()
                while (pos < tokens.size && tokens[pos] is MathToken.Operator) {
                    val op = (tokens[pos] as MathToken.Operator).symbol
                    if (op == '+' || op == '-') {
                        pos++
                        val r = parseTerm()
                        left = DoubleArray(maxDeg + 1) { if (op == '+') left[it] + r[it] else left[it] - r[it] }
                    } else break
                }
                return left
            }

            fun parseTerm(): DoubleArray {
                var left = parsePower()
                while (pos < tokens.size && tokens[pos] is MathToken.Operator) {
                    val op = (tokens[pos] as MathToken.Operator).symbol
                    if (op == '*') {
                        pos++
                        val r = parsePower()
                        val prod = DoubleArray(maxDeg + 1)
                        for (i in 0..maxDeg) {
                            for (j in 0..maxDeg) {
                                if (i + j <= maxDeg) prod[i + j] += left[i] * r[j]
                            }
                        }
                        left = prod
                    } else if (op == '/') {
                        pos++
                        val r = parsePower()
                        if ((1..maxDeg).any { abs(r[it]) > 1e-11 } || abs(r[0]) < 1e-11) throw IllegalArgumentException()
                        left = DoubleArray(maxDeg + 1) { left[it] / r[0] }
                    } else break
                }
                return left
            }

            fun parsePower(): DoubleArray {
                val base = parseUnary()
                if (pos < tokens.size && tokens[pos] == MathToken.Operator('^')) {
                    pos++
                    val e = parsePower()
                    if ((1..maxDeg).any { abs(e[it]) > 1e-11 } || e[0] < 0 || e[0] > maxDeg || abs(e[0] - round(e[0])) > 1e-9) {
                        throw IllegalArgumentException()
                    }
                    val n = round(e[0]).toInt()
                    var res = DoubleArray(maxDeg + 1).apply { this[0] = 1.0 }
                    repeat(n) {
                        val tmp = DoubleArray(maxDeg + 1)
                        for (i in 0..maxDeg) {
                            for (j in 0..maxDeg) {
                                if (i + j <= maxDeg) tmp[i + j] += res[i] * base[j]
                            }
                        }
                        res = tmp
                    }
                    return res
                }
                return base
            }

            fun parseUnary(): DoubleArray {
                if (pos < tokens.size && tokens[pos] is MathToken.Operator) {
                    val op = (tokens[pos] as MathToken.Operator).symbol
                    if (op == '+') { pos++; return parseUnary() }
                    if (op == '-') { pos++; val u = parseUnary(); return DoubleArray(maxDeg + 1) { -u[it] } }
                }
                return parsePrimary()
            }

            fun parsePrimary(): DoubleArray {
                if (pos >= tokens.size) throw IllegalArgumentException()
                return when (val t = tokens[pos++]) {
                    is MathToken.NumberLit -> DoubleArray(maxDeg + 1).apply { this[0] = t.value.value }
                    is MathToken.Variable -> DoubleArray(maxDeg + 1).apply { this[1] = 1.0 }
                    is MathToken.LParen -> {
                        val inner = parseExpr()
                        if (pos >= tokens.size || tokens[pos] != MathToken.RParen) throw IllegalArgumentException()
                        pos++
                        inner
                    }
                    else -> throw IllegalArgumentException()
                }
            }
        }

        return runCatching {
            val parser = PolyCoeffParser()
            val c = parser.parseExpr()
            if (parser.pos != tokens.size) null else c
        }.getOrNull()
    }

    private fun evalAt(normExpr: String, v: Char, xVal: Double): Double? {
        val substituted = normExpr.replace(Regex("""(?<![a-zA-Z])$v(?![a-zA-Z])"""), "(${xVal})")
        val res = MathEngine.solve(substituted, angleUnitDegrees = false)
        return (res as? MathSolveResult.Success)?.answer?.substringAfterLast('(')?.removeSuffix(")")?.toDoubleOrNull()
            ?: (res as? MathSolveResult.Success)?.answer?.toDoubleOrNull()
    }

    private fun simpsonIntegral(body: String, v: Char, a: Double, b: Double): Double? {
        val norm = runCatching { MathNormalizer.normalize(body, angleUnitDegrees = false) }.getOrNull() ?: return null
        val n = 200
        val h = (b - a) / n
        val f0 = evalAt(norm, v, a) ?: return null
        val fn = evalAt(norm, v, b) ?: return null
        var sum = f0 + fn
        for (i in 1 until n) {
            val fx = evalAt(norm, v, a + i * h) ?: return null
            sum += if (i % 2 == 0) 2.0 * fx else 4.0 * fx
        }
        return sum * h / 3.0
    }

    private fun solveStatistics(trimmed: String, lower: String, source: ProblemSource, confidence: Float?): MathSolveResult? {
        val statMatch = Regex("""^(mean|average|avg|median|mode|variance|std|stddev)\s*\(([^()]+)\)$""", RegexOption.IGNORE_CASE)
            .matchEntire(trimmed) ?: return null
        val fn = statMatch.groupValues[1].lowercase()
        val nums = statMatch.groupValues[2].split(',').mapNotNull { it.trim().toDoubleOrNull() }
        if (nums.isEmpty()) return null
        val sorted = nums.sorted()
        val mean = nums.average()
        val median = if (sorted.size % 2 == 1) sorted[sorted.size / 2] else (sorted[sorted.size / 2 - 1] + sorted[sorted.size / 2]) / 2.0
        val variance = nums.sumOf { (it - mean) * (it - mean) } / nums.size.toDouble()
        val std = sqrt(variance)
        val counts = nums.groupingBy { it }.eachCount()
        val maxCount = counts.values.maxOrNull() ?: 1
        val modes = counts.filterValues { it == maxCount }.keys.sorted()

        val (ans, step) = when (fn) {
            "mean", "average", "avg" -> ComplexValue.formatNum(mean) to "Sum = ${ComplexValue.formatNum(nums.sum())}, Count = ${nums.size} → Mean = ${ComplexValue.formatNum(mean)}"
            "median" -> ComplexValue.formatNum(median) to "Sorted: ${sorted.joinToString(", ") { ComplexValue.formatNum(it) }} → Median = ${ComplexValue.formatNum(median)}"
            "mode" -> (if (maxCount == 1) "No unique mode" else modes.joinToString(", ") { ComplexValue.formatNum(it) }) to "Highest frequency = $maxCount"
            "variance" -> ComplexValue.formatNum(variance) to "Population variance σ² = Σ(x - μ)² / N = ${ComplexValue.formatNum(variance)}"
            else -> ComplexValue.formatNum(std) to "Population std dev σ = √σ² = ${ComplexValue.formatNum(std)}"
        }
        return MathSolveResult.Success(
            rawInput = trimmed,
            interpretedExpression = "$fn(${nums.joinToString(", ") { ComplexValue.formatNum(it) }})",
            answer = ans,
            steps = listOf(step),
            confidence = confidence,
            source = source
        )
    }

    private fun solveNumberTheory(trimmed: String, lower: String, source: ProblemSource, confidence: Float?): MathSolveResult? {
        val primeCheck = Regex("""^(?:isprime|prime)\s*\(\s*(\d+)\s*\)$""", RegexOption.IGNORE_CASE).matchEntire(trimmed)
        if (primeCheck != null) {
            val n = primeCheck.groupValues[1].toLongOrNull() ?: return null
            val prime = isPrime(n)
            return MathSolveResult.Success(trimmed, "isPrime($n)", if (prime) "Prime" else "Composite", steps = listOf(if (prime) "$n has no divisors other than 1 and $n." else "$n is divisible by smaller factors."), confidence = confidence, source = source)
        }
        val factorsMatch = Regex("""^(?:primefactors|factors)\s*\(\s*(\d+)\s*\)$""", RegexOption.IGNORE_CASE).matchEntire(trimmed)
        if (factorsMatch != null) {
            val n = factorsMatch.groupValues[1].toLongOrNull() ?: return null
            if (n < 2) return null
            val facs = primeFactors(n)
            val ans = facs.joinToString(" × ")
            return MathSolveResult.Success(trimmed, "primeFactors($n)", ans, steps = listOf("Prime factorisation of $n = $ans"), confidence = confidence, source = source)
        }
        val fibMatch = Regex("""^(?:fib|fibonacci)\s*\(\s*(\d+)\s*\)$""", RegexOption.IGNORE_CASE).matchEntire(trimmed)
        if (fibMatch != null) {
            val n = fibMatch.groupValues[1].toIntOrNull() ?: return null
            if (n !in 0..80) return null
            var a = 0L; var b = 1L
            repeat(n) { val c = a + b; a = b; b = c }
            return MathSolveResult.Success(trimmed, "Fibonacci($n)", a.toString(), steps = listOf("F(0)=0, F(1)=1, F($n) = $a"), confidence = confidence, source = source)
        }
        return null
    }

    private fun solveSequences(trimmed: String, lower: String, source: ProblemSource, confidence: Float?): MathSolveResult? {
        // Pattern: "2, 5, 8, 11, ..." or "next term in 2, 6, 18, 54"
        if (!lower.contains("sequence") && !lower.contains("next") && !trimmed.contains("...")) return null
        val nums = Regex("""-?\d+(?:\.\d+)?""").findAll(trimmed).mapNotNull { it.value.toDoubleOrNull() }.toList()
        if (nums.size < 3) return null
        val diffs = (1 until nums.size).map { nums[it] - nums[it - 1] }
        if (diffs.all { abs(it - diffs[0]) < 1e-9 }) {
            val d = diffs[0]
            val next = nums.last() + d
            return MathSolveResult.Success(
                rawInput = trimmed,
                interpretedExpression = "Arithmetic sequence (${nums.joinToString(", ") { ComplexValue.formatNum(it) }})",
                answer = ComplexValue.formatNum(next),
                steps = listOf("Common difference d = ${ComplexValue.formatNum(d)}", "Next term = ${ComplexValue.formatNum(nums.last())} + ${ComplexValue.formatNum(d)} = ${ComplexValue.formatNum(next)}"),
                confidence = confidence,
                source = source
            )
        }
        if (nums.all { abs(it) > 1e-12 }) {
            val ratios = (1 until nums.size).map { nums[it] / nums[it - 1] }
            if (ratios.all { abs(it - ratios[0]) < 1e-9 }) {
                val r = ratios[0]
                val next = nums.last() * r
                return MathSolveResult.Success(
                    rawInput = trimmed,
                    interpretedExpression = "Geometric sequence (${nums.joinToString(", ") { ComplexValue.formatNum(it) }})",
                    answer = ComplexValue.formatNum(next),
                    steps = listOf("Common ratio r = ${ComplexValue.formatNum(r)}", "Next term = ${ComplexValue.formatNum(nums.last())} × ${ComplexValue.formatNum(r)} = ${ComplexValue.formatNum(next)}"),
                    confidence = confidence,
                    source = source
                )
            }
        }
        return null
    }

    private fun isPrime(n: Long): Boolean {
        if (n < 2L) return false
        if (n == 2L) return true
        if (n % 2L == 0L) return false
        var i = 3L
        while (i * i <= n) {
            if (n % i == 0L) return false
            i += 2L
        }
        return true
    }

    private fun primeFactors(n: Long): List<Long> {
        var rem = n
        val res = mutableListOf<Long>()
        var f = 2L
        while (f * f <= rem) {
            while (rem % f == 0L) {
                res.add(f)
                rem /= f
            }
            f++
        }
        if (rem > 1L) res.add(rem)
        return res
    }
}
