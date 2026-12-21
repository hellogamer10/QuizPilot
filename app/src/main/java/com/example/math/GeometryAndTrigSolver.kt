package com.example.math

import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.asin
import kotlin.math.atan
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tan

/**
 * Deterministic Geometry (2D/3D/Coordinate) and Trigonometry (identities,
 * degrees/radians evaluation, reciprocal functions, and basic trig equations) solver.
 */
internal object GeometryAndTrigSolver {

    fun trySolve(
        rawInput: String,
        source: ProblemSource,
        confidence: Float?,
        angleUnitDegrees: Boolean
    ): MathSolveResult? {
        val lower = rawInput.trim().lowercase()

        // 1. Known trigonometric identities & verifications
        solveTrigIdentity(rawInput, lower, source, confidence)?.let { return it }

        // 2. Coordinate geometry: distance, midpoint, slope between two points (x1, y1) and (x2, y2)
        solveCoordinateGeometry(rawInput, lower, source, confidence)?.let { return it }

        // 3. Triangle angles, Pythagoras, Heron's area, 2D & 3D Geometry formulas
        solveGeometryPrompt(rawInput, lower, source, confidence)?.let { return it }

        return null
    }

    fun trySolveTrigEquation(
        rawInput: String,
        normalized: String,
        source: ProblemSource,
        confidence: Float?,
        angleUnitDegrees: Boolean
    ): MathSolveResult? {
        val compact = normalized.replace(" ", "")
        val match = Regex("""^(sin|cos|tan)\(([a-zA-Z])\)=([+-]?\d+(?:\.\d+)?)$""")
            .matchEntire(compact) ?: return null
        val fn = match.groupValues[1].lowercase()
        val v = match.groupValues[2][0]
        val rhs = match.groupValues[3].toDoubleOrNull() ?: return null

        if ((fn == "sin" || fn == "cos") && abs(rhs) > 1.0 + 1e-9) {
            return MathSolveResult.Success(
                rawInput = rawInput,
                interpretedExpression = "$fn($v) = ${ComplexValue.formatNum(rhs)}",
                answer = "No real solution",
                steps = listOf("$fn($v) ranges between -1 and 1 for real angles."),
                confidence = confidence,
                source = source,
                isEquation = true
            )
        }

        val clamped = if (fn == "tan") rhs else rhs.coerceIn(-1.0, 1.0)
        val rad = when (fn) {
            "sin" -> asin(clamped)
            "cos" -> acos(clamped)
            else -> atan(clamped)
        }
        val deg = Math.toDegrees(rad)
        val ans = if (angleUnitDegrees) {
            val secondDeg = when (fn) {
                "sin" -> 180.0 - deg
                "cos" -> 360.0 - deg
                else -> deg + 180.0
            }
            val norm1 = ((deg % 360.0) + 360.0) % 360.0
            val norm2 = ((secondDeg % 360.0) + 360.0) % 360.0
            if (abs(norm1 - norm2) < 1e-6) "$v = ${ComplexValue.formatNum(norm1)}° (+ 360°k)"
            else "$v = ${ComplexValue.formatNum(norm1)}°, ${ComplexValue.formatNum(norm2)}° (in [0°, 360°))"
        } else {
            "$v = ${ComplexValue.formatNum(rad)} rad"
        }
        return MathSolveResult.Success(
            rawInput = rawInput,
            interpretedExpression = "$fn($v) = ${ComplexValue.formatNum(rhs)}",
            answer = ans,
            steps = listOf(
                "Take inverse $fn⁻¹(${ComplexValue.formatNum(rhs)})",
                "Principal value: ${ComplexValue.formatNum(deg)}° (${ComplexValue.formatNum(rad)} rad)",
                "Solution: $ans"
            ),
            confidence = confidence,
            source = source,
            isEquation = true,
            explanation = "Solved elementary trigonometric equation for principal angle values."
        )
    }

    private fun solveTrigIdentity(
        raw: String,
        lower: String,
        source: ProblemSource,
        confidence: Float?
    ): MathSolveResult? {
        val compact = lower.replace(" ", "").replace("θ", "x")
        return when {
            compact.contains("sin^2") && compact.contains("cos^2") &&
                Regex("""sin\^2\(?[a-z]\)?\+cos\^2\(?[a-z]\)?""").containsMatchIn(compact) ->
                MathSolveResult.Success(
                    rawInput = raw,
                    interpretedExpression = "sin²(x) + cos²(x)",
                    answer = "1",
                    steps = listOf("Fundamental Pythagorean trigonometric identity: sin²(x) + cos²(x) ≡ 1"),
                    confidence = confidence,
                    source = source,
                    explanation = "By the unit circle definition x² + y² = 1, cos²(θ) + sin²(θ) = 1 for all angles."
                )
            Regex("""1\+tan\^2\(?[a-z]\)?""").matches(compact) ->
                MathSolveResult.Success(
                    rawInput = raw,
                    interpretedExpression = "1 + tan²(x)",
                    answer = "sec²(x)",
                    steps = listOf("Divide sin²(x) + cos²(x) = 1 by cos²(x) → tan²(x) + 1 = sec²(x)"),
                    confidence = confidence,
                    source = source,
                    explanation = "Pythagorean tangent-secant identity."
                )
            Regex("""1\+cot\^2\(?[a-z]\)?""").matches(compact) ->
                MathSolveResult.Success(
                    rawInput = raw,
                    interpretedExpression = "1 + cot²(x)",
                    answer = "csc²(x)",
                    steps = listOf("Divide sin²(x) + cos²(x) = 1 by sin²(x) → 1 + cot²(x) = csc²(x)"),
                    confidence = confidence,
                    source = source,
                    explanation = "Pythagorean cotangent-cosecant identity."
                )
            else -> null
        }
    }

    private fun solveCoordinateGeometry(
        raw: String,
        lower: String,
        source: ProblemSource,
        confidence: Float?
    ): MathSolveResult? {
        val pts = Regex("""\(\s*(-?\d+(?:\.\d+)?)\s*,\s*(-?\d+(?:\.\d+)?)\s*\)""").findAll(raw).toList()
        if (pts.size != 2) return null
        val x1 = pts[0].groupValues[1].toDouble()
        val y1 = pts[0].groupValues[2].toDouble()
        val x2 = pts[1].groupValues[1].toDouble()
        val y2 = pts[1].groupValues[2].toDouble()

        return when {
            lower.contains("distance") -> {
                val dx = x2 - x1
                val dy = y2 - y1
                val d = hypot(dx, dy)
                MathSolveResult.Success(
                    rawInput = raw,
                    interpretedExpression = "distance((${ComplexValue.formatNum(x1)}, ${ComplexValue.formatNum(y1)}), (${ComplexValue.formatNum(x2)}, ${ComplexValue.formatNum(y2)}))",
                    answer = ComplexValue.formatNum(d),
                    steps = listOf(
                        "Apply distance formula d = √((x₂ - x₁)² + (y₂ - y₁)²)",
                        "dx = ${ComplexValue.formatNum(dx)}, dy = ${ComplexValue.formatNum(dy)}",
                        "d = √(${ComplexValue.formatNum(dx * dx + dy * dy)}) = ${ComplexValue.formatNum(d)}"
                    ),
                    confidence = confidence,
                    source = source,
                    explanation = "Euclidean distance in 2D Cartesian coordinates."
                )
            }
            lower.contains("midpoint") -> {
                val mx = (x1 + x2) / 2.0
                val my = (y1 + y2) / 2.0
                val ans = "(${ComplexValue.formatNum(mx)}, ${ComplexValue.formatNum(my)})"
                MathSolveResult.Success(
                    rawInput = raw,
                    interpretedExpression = "midpoint((${ComplexValue.formatNum(x1)}, ${ComplexValue.formatNum(y1)}), (${ComplexValue.formatNum(x2)}, ${ComplexValue.formatNum(y2)}))",
                    answer = ans,
                    steps = listOf(
                        "Midpoint M = ((x₁ + x₂)/2, (y₁ + y₂)/2)",
                        "M = $ans"
                    ),
                    confidence = confidence,
                    source = source
                )
            }
            lower.contains("slope") || lower.contains("gradient") -> {
                val dx = x2 - x1
                val dy = y2 - y1
                val ans = if (abs(dx) < 1e-12) "Undefined (vertical line)" else ComplexValue.formatNum(dy / dx)
                MathSolveResult.Success(
                    rawInput = raw,
                    interpretedExpression = "slope((${ComplexValue.formatNum(x1)}, ${ComplexValue.formatNum(y1)}), (${ComplexValue.formatNum(x2)}, ${ComplexValue.formatNum(y2)}))",
                    answer = ans,
                    steps = listOf(
                        "Slope m = (y₂ - y₁) / (x₂ - x₁) = ${ComplexValue.formatNum(dy)} / ${ComplexValue.formatNum(dx)}",
                        "m = $ans"
                    ),
                    confidence = confidence,
                    source = source
                )
            }
            else -> null
        }
    }

    private fun solveGeometryPrompt(
        raw: String,
        lower: String,
        source: ProblemSource,
        confidence: Float?
    ): MathSolveResult? {
        val nums = Regex("""-?\d+(?:\.\d+)?""").findAll(lower).mapNotNull { it.value.toDoubleOrNull() }.toList()
        val hasNamedParam = { key: String ->
            Regex("""(?:$key)\s*[=:]?\s*(-?\d+(?:\.\d+)?)""").find(lower)?.groupValues?.get(1)?.toDoubleOrNull()
        }

        // Triangle interior angle sum: "triangle angles 50 and 60 find third"
        if (lower.contains("triangle") && lower.contains("angle") && nums.size == 2) {
            val third = 180.0 - nums[0] - nums[1]
            if (third > 0) {
                return MathSolveResult.Success(
                    rawInput = raw,
                    interpretedExpression = "180° - (${ComplexValue.formatNum(nums[0])}° + ${ComplexValue.formatNum(nums[1])}°)",
                    answer = "${ComplexValue.formatNum(third)}°",
                    steps = listOf(
                        "Interior angles of a triangle sum to 180°",
                        "Third angle = 180° - ${ComplexValue.formatNum(nums[0])}° - ${ComplexValue.formatNum(nums[1])}° = ${ComplexValue.formatNum(third)}°"
                    ),
                    confidence = confidence,
                    source = source
                )
            }
        }

        // Polygon interior angle sum: "sum of interior angles of a pentagon / 7-sided polygon"
        if (lower.contains("polygon") || lower.contains("pentagon") || lower.contains("hexagon") || lower.contains("octagon")) {
            val n = when {
                lower.contains("pentagon") -> 5
                lower.contains("hexagon") -> 6
                lower.contains("heptagon") -> 7
                lower.contains("octagon") -> 8
                lower.contains("nonagon") -> 9
                lower.contains("decagon") -> 10
                else -> nums.firstOrNull()?.toInt()
            }
            if (n != null && n >= 3 && (lower.contains("angle") || lower.contains("interior"))) {
                val sum = (n - 2) * 180
                val each = sum.toDouble() / n
                return MathSolveResult.Success(
                    rawInput = raw,
                    interpretedExpression = "($n - 2) × 180°",
                    answer = if (lower.contains("each") || lower.contains("regular")) "${ComplexValue.formatNum(each)}° (total ${sum}°)" else "${sum}°",
                    steps = listOf(
                        "Interior angle sum = (n - 2) × 180° = ($n - 2) × 180° = $sum°",
                        "Each angle of a regular $n-gon = $sum° ÷ $n = ${ComplexValue.formatNum(each)}°"
                    ),
                    confidence = confidence,
                    source = source
                )
            }
        }

        // Pythagoras / right triangle
        if ((lower.contains("hypotenuse") || lower.contains("pythagor")) && nums.size >= 2) {
            val a = nums[0]; val b = nums[1]
            val c = hypot(a, b)
            return MathSolveResult.Success(
                rawInput = raw,
                interpretedExpression = "√(${ComplexValue.formatNum(a)}² + ${ComplexValue.formatNum(b)}²)",
                answer = ComplexValue.formatNum(c),
                steps = listOf(
                    "Pythagorean theorem: c = √(a² + b²)",
                    "c = √(${ComplexValue.formatNum(a * a)} + ${ComplexValue.formatNum(b * b)}) = ${ComplexValue.formatNum(c)}"
                ),
                confidence = confidence,
                source = source
            )
        }

        // Circle: area or circumference
        if (lower.contains("circle") && nums.isNotEmpty()) {
            val r = hasNamedParam("r|radius") ?: if (lower.contains("diameter")) nums.first() / 2.0 else nums.first()
            if (r > 0) {
                return if (lower.contains("circumference") || lower.contains("perimeter")) {
                    val c = 2.0 * Math.PI * r
                    MathSolveResult.Success(
                        rawInput = raw,
                        interpretedExpression = "2π × ${ComplexValue.formatNum(r)}",
                        answer = "${ComplexValue.formatNum(c)} (${ComplexValue.formatNum(2 * r)}π)",
                        steps = listOf("Circumference C = 2πr = 2 × π × ${ComplexValue.formatNum(r)} ≈ ${ComplexValue.formatNum(c)}"),
                        confidence = confidence,
                        source = source
                    )
                } else if (lower.contains("area")) {
                    val a = Math.PI * r * r
                    MathSolveResult.Success(
                        rawInput = raw,
                        interpretedExpression = "π × ${ComplexValue.formatNum(r)}²",
                        answer = "${ComplexValue.formatNum(a)} (${ComplexValue.formatNum(r * r)}π)",
                        steps = listOf("Area A = πr² = π × ${ComplexValue.formatNum(r)}² ≈ ${ComplexValue.formatNum(a)}"),
                        confidence = confidence,
                        source = source
                    )
                } else null
            }
        }

        // Triangle area (Heron's formula with 3 sides, or 1/2 * b * h)
        if (lower.contains("triangle") && lower.contains("area")) {
            val b = hasNamedParam("b|base")
            val h = hasNamedParam("h|height")
            if (b != null && h != null) {
                val area = 0.5 * b * h
                return MathSolveResult.Success(
                    rawInput = raw,
                    interpretedExpression = "½ × ${ComplexValue.formatNum(b)} × ${ComplexValue.formatNum(h)}",
                    answer = ComplexValue.formatNum(area),
                    steps = listOf("Area = ½ × base × height = 0.5 × $b × $h = ${ComplexValue.formatNum(area)}"),
                    confidence = confidence,
                    source = source
                )
            } else if (nums.size == 3 && lower.contains("side")) {
                val a = nums[0]; val sideB = nums[1]; val c = nums[2]
                val s = (a + sideB + c) / 2.0
                val sq = s * (s - a) * (s - sideB) * (s - c)
                if (sq >= 0) {
                    val area = sqrt(sq)
                    return MathSolveResult.Success(
                        rawInput = raw,
                        interpretedExpression = "Heron($a, $sideB, $c)",
                        answer = ComplexValue.formatNum(area),
                        steps = listOf(
                            "Semi-perimeter s = ($a + $sideB + $c) / 2 = ${ComplexValue.formatNum(s)}",
                            "Area = √(s(s-a)(s-b)(s-c)) = ${ComplexValue.formatNum(area)}"
                        ),
                        confidence = confidence,
                        source = source
                    )
                }
            } else if (nums.size == 2) {
                val area = 0.5 * nums[0] * nums[1]
                return MathSolveResult.Success(
                    rawInput = raw,
                    interpretedExpression = "½ × ${nums[0]} × ${nums[1]}",
                    answer = ComplexValue.formatNum(area),
                    steps = listOf("Area = ½ × ${nums[0]} × ${nums[1]} = ${ComplexValue.formatNum(area)}"),
                    confidence = confidence,
                    source = source
                )
            }
        }

        // Rectangle / Square
        if (lower.contains("rectangle") && nums.size >= 2) {
            val l = hasNamedParam("l|length") ?: nums[0]
            val w = hasNamedParam("w|width|breadth|b") ?: nums[1]
            return if (lower.contains("perimeter")) {
                val p = 2 * (l + w)
                MathSolveResult.Success(raw, "2 × ($l + $w)", ComplexValue.formatNum(p), steps = listOf("Perimeter = 2(l + w) = ${ComplexValue.formatNum(p)}"), confidence = confidence, source = source)
            } else if (lower.contains("area")) {
                val a = l * w
                MathSolveResult.Success(raw, "$l × $w", ComplexValue.formatNum(a), steps = listOf("Area = l × w = ${ComplexValue.formatNum(a)}"), confidence = confidence, source = source)
            } else null
        }

        if (lower.contains("square") && !lower.contains("root") && nums.size == 1) {
            val s = nums[0]
            return if (lower.contains("perimeter")) {
                MathSolveResult.Success(raw, "4 × $s", ComplexValue.formatNum(4 * s), steps = listOf("Perimeter = 4 × side = ${ComplexValue.formatNum(4 * s)}"), confidence = confidence, source = source)
            } else if (lower.contains("area")) {
                MathSolveResult.Success(raw, "$s²", ComplexValue.formatNum(s * s), steps = listOf("Area = side² = ${ComplexValue.formatNum(s * s)}"), confidence = confidence, source = source)
            } else null
        }

        // 3D Volume & Surface Area: Sphere, Cube, Cylinder, Cone, Cuboid
        if (lower.contains("sphere") && nums.isNotEmpty()) {
            val r = hasNamedParam("r|radius") ?: nums.first()
            return if (lower.contains("surface")) {
                val sa = 4.0 * Math.PI * r * r
                MathSolveResult.Success(raw, "4π × $r²", "${ComplexValue.formatNum(sa)} (${ComplexValue.formatNum(4 * r * r)}π)", steps = listOf("Surface area = 4πr² ≈ ${ComplexValue.formatNum(sa)}"), confidence = confidence, source = source)
            } else if (lower.contains("volume")) {
                val v = (4.0 / 3.0) * Math.PI * r * r * r
                MathSolveResult.Success(raw, "(4/3)π × $r³", ComplexValue.formatNum(v), steps = listOf("Volume = (4/3)πr³ ≈ ${ComplexValue.formatNum(v)}"), confidence = confidence, source = source)
            } else null
        }

        if (lower.contains("cylinder") && nums.size >= 2) {
            val r = hasNamedParam("r|radius") ?: nums[0]
            val h = hasNamedParam("h|height") ?: nums[1]
            return if (lower.contains("surface")) {
                val sa = 2.0 * Math.PI * r * (r + h)
                MathSolveResult.Success(raw, "2πr(r + h)", ComplexValue.formatNum(sa), steps = listOf("Total surface area = 2πr(r + h) ≈ ${ComplexValue.formatNum(sa)}"), confidence = confidence, source = source)
            } else if (lower.contains("volume")) {
                val v = Math.PI * r * r * h
                MathSolveResult.Success(raw, "π × $r² × $h", "${ComplexValue.formatNum(v)} (${ComplexValue.formatNum(r * r * h)}π)", steps = listOf("Volume = πr²h ≈ ${ComplexValue.formatNum(v)}"), confidence = confidence, source = source)
            } else null
        }

        if (lower.contains("cone") && nums.size >= 2 && lower.contains("volume")) {
            val r = hasNamedParam("r|radius") ?: nums[0]
            val h = hasNamedParam("h|height") ?: nums[1]
            val v = (1.0 / 3.0) * Math.PI * r * r * h
            return MathSolveResult.Success(raw, "(1/3)π × $r² × $h", ComplexValue.formatNum(v), steps = listOf("Volume of cone = (1/3)πr²h ≈ ${ComplexValue.formatNum(v)}"), confidence = confidence, source = source)
        }

        if (lower.contains("cube") && nums.size == 1) {
            val a = nums[0]
            return if (lower.contains("surface")) {
                MathSolveResult.Success(raw, "6 × $a²", ComplexValue.formatNum(6 * a * a), steps = listOf("Surface area = 6a² = ${ComplexValue.formatNum(6 * a * a)}"), confidence = confidence, source = source)
            } else if (lower.contains("volume")) {
                MathSolveResult.Success(raw, "$a³", ComplexValue.formatNum(a * a * a), steps = listOf("Volume = a³ = ${ComplexValue.formatNum(a * a * a)}"), confidence = confidence, source = source)
            } else null
        }

        return null
    }
}
