package com.example

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import com.example.knowledge.HttpClientGateway
import com.example.knowledge.HttpResponseData
import com.example.knowledge.HttpTransport
import com.example.knowledge.NetworkConnectivityMonitor
import com.example.knowledge.OcrTextCleaner
import com.example.knowledge.PublicKnowledgeRouter
import com.example.knowledge.QuizSolverCoordinator
import com.example.knowledge.SubjectClassifier
import com.example.math.MathEngine
import com.example.math.MathNormalizer
import com.example.math.MathSolveResult
import com.example.math.SubjectCategory
import com.example.scanner.DivisionSymbolAnalyzer
import com.example.scanner.MathOcrValidator
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class DivisionOcrFixTest {

    @Before
    fun setUp() {
        HttpClientGateway.resetRequestCounter()
        PublicKnowledgeRouter.clearCache()
        NetworkConnectivityMonitor.testOverrideConnected = true
        HttpClientGateway.testOverrideTransport = object : HttpTransport {
            override fun get(url: String, headers: Map<String, String>, connectTimeoutMs: Int, readTimeoutMs: Int): HttpResponseData =
                HttpResponseData(200, """{"query":{"search":[]},"search":[],"results":[],"docs":[]}""")

            override fun postJson(url: String, jsonBody: String, headers: Map<String, String>, connectTimeoutMs: Int, readTimeoutMs: Int): HttpResponseData =
                HttpResponseData(200, "{}")
        }
    }

    @After
    fun tearDown() {
        HttpClientGateway.testOverrideTransport = null
        NetworkConnectivityMonitor.testOverrideConnected = null
    }

    private fun drawSymbolPatch(
        symbolType: String,
        darkOnLight: Boolean = true,
        width: Int = 44,
        height: Int = 44
    ): Pair<Bitmap, Rect> {
        val bg = if (darkOnLight) Color.WHITE else Color.rgb(20, 22, 28)
        val fg = if (darkOnLight) Color.BLACK else Color.WHITE
        val pixels = IntArray(width * height) { bg }

        fun fillRect(x0: Int, y0: Int, x1: Int, y1: Int) {
            for (y in y0.coerceIn(0, height - 1)..y1.coerceIn(0, height - 1)) {
                val off = y * width
                for (x in x0.coerceIn(0, width - 1)..x1.coerceIn(0, width - 1)) {
                    pixels[off + x] = fg
                }
            }
        }

        fun fillDot(cx: Int, cy: Int, r: Int) {
            for (y in (cy - r).coerceIn(0, height - 1)..(cy + r).coerceIn(0, height - 1)) {
                val off = y * width
                for (x in (cx - r).coerceIn(0, width - 1)..(cx + r).coerceIn(0, width - 1)) {
                    val dx = x - cx
                    val dy = y - cy
                    if (dx * dx + dy * dy <= r * r) {
                        pixels[off + x] = fg
                    }
                }
            }
        }

        val cx = width / 2
        val cy = height / 2
        when (symbolType) {
            "÷" -> {
                fillRect(8, cy - 1, width - 9, cy + 1)
                fillDot(cx, cy - 9, 3)
                fillDot(cx, cy + 9, 3)
            }
            "+" -> {
                fillRect(8, cy - 1, width - 9, cy + 1)
                fillRect(cx - 1, 8, cx + 1, height - 9)
            }
            "−" -> {
                fillRect(8, cy - 1, width - 9, cy + 1)
            }
        }
        val bmp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        bmp.setPixels(pixels, 0, width, 0, 0, width, height)
        return bmp to Rect(0, 0, width, height)
    }

    @Test
    fun `pixel geometry distinguishes division obelus from plus and minus in dark-on-light and light-on-dark`() {
        val (divLight, boxDivLight) = drawSymbolPatch("÷", darkOnLight = true)
        assertEquals(
            DivisionSymbolAnalyzer.OperatorVerdict.OBELUS_DIVISION,
            DivisionSymbolAnalyzer.analyzeOperatorPatch(divLight, boxDivLight).verdict
        )

        val (divDark, boxDivDark) = drawSymbolPatch("÷", darkOnLight = false)
        assertEquals(
            DivisionSymbolAnalyzer.OperatorVerdict.OBELUS_DIVISION,
            DivisionSymbolAnalyzer.analyzeOperatorPatch(divDark, boxDivDark).verdict
        )

        val (plusBmp, boxPlus) = drawSymbolPatch("+", darkOnLight = true)
        assertEquals(
            DivisionSymbolAnalyzer.OperatorVerdict.PLUS,
            DivisionSymbolAnalyzer.analyzeOperatorPatch(plusBmp, boxPlus).verdict
        )

        val (minusBmp, boxMinus) = drawSymbolPatch("−", darkOnLight = true)
        assertEquals(
            DivisionSymbolAnalyzer.OperatorVerdict.MINUS,
            DivisionSymbolAnalyzer.analyzeOperatorPatch(minusBmp, boxMinus).verdict
        )
    }

    @Test
    fun `disambiguateLine corrects misread 18 + 3 when bitmap shows division symbol and NEVER converts division to plus`() {
        val (divBmp, boxDiv) = drawSymbolPatch("÷", darkOnLight = true, width = 120, height = 48)
        val fixed = DivisionSymbolAnalyzer.disambiguateLine(
            lineText = "18 + 3",
            lineBoxInPass = boxDiv,
            elementPairsInPass = listOf("+" to boxDiv),
            passBitmap = divBmp
        )
        assertEquals("18 + 3", fixed.originalRecognizedText)
        assertEquals("18 ÷ 3", fixed.disambiguatedText)
        assertTrue(fixed.replacedWithDivision)
        assertFalse(fixed.hasAmbiguousOperator)

        // Even if the pixel patch looks like '+', an already-recognized '÷' MUST NEVER become '+'
        val (plusBmp, boxPlus) = drawSymbolPatch("+", darkOnLight = true, width = 120, height = 48)
        val preserved = DivisionSymbolAnalyzer.disambiguateLine(
            lineText = "18 ÷ 3",
            lineBoxInPass = boxPlus,
            elementPairsInPass = listOf("÷" to boxPlus),
            passBitmap = plusBmp
        )
        assertTrue("÷ must never automatically become +", preserved.disambiguatedText.contains("÷"))
        assertFalse(preserved.disambiguatedText.contains("+"))
    }

    @Test
    fun `low-contrast ambiguous operator raises ambiguity warning instead of silently changing operator`() {
        val lowContrastBmp = Bitmap.createBitmap(100, 48, Bitmap.Config.ARGB_8888).apply {
            val c = Canvas(this)
            c.drawColor(Color.WHITE)
            val p = Paint().apply { color = Color.rgb(245, 245, 245) }
            c.drawRect(30f, 10f, 70f, 38f, p)
        }
        val opRect = Rect(35, 6, 65, 42)
        val res = DivisionSymbolAnalyzer.disambiguateLine(
            lineText = "18 + 3",
            lineBoxInPass = Rect(0, 0, 100, 48),
            elementPairsInPass = listOf("+" to opRect),
            passBitmap = lowContrastBmp
        )
        assertTrue(res.hasAmbiguousOperator)
        assertNotNull(res.warningMessage)
        assertEquals("18 + 3", res.disambiguatedText)

        val eval = MathOcrValidator.evaluate(
            rawLines = listOf("18 + 3"),
            mergedOrSyntheticLines = listOf("18 + 3"),
            lineConfidences = mapOf("18 + 3" to 0.88f),
            operatorAmbiguityWarnings = listOfNotNull(res.warningMessage)
        )
        assertTrue(eval.needsUserConfirmation)
        assertNotNull(eval.warningMessage)
        assertTrue(eval.warningMessage!!.contains("÷"))
    }

    @Test
    fun `mathematical expression validation rejects malformed expressions before solving and preserves original expression`() {
        val dangling = MathOcrValidator.validateBeforeSolving("18 ÷")
        assertFalse(dangling.isValid)

        val doubleOp = MathOcrValidator.validateBeforeSolving("18 ÷ + 3")
        assertFalse(doubleOp.isValid)

        val unclosedParen = MathOcrValidator.validateBeforeSolving("(18 ÷ 3")
        assertFalse(unclosedParen.isValid)

        val colonWarn = MathOcrValidator.validateBeforeSolving("18 : 3")
        assertTrue(colonWarn.isValid)
        assertNotNull(colonWarn.warningMessage)

        val ok = MathOcrValidator.validateBeforeSolving("18 ÷ 3")
        assertTrue(ok.isValid)
        assertNull(ok.warningMessage)

        val solved = MathEngine.solve("18 ÷ 3")
        assertTrue(solved is MathSolveResult.Success)
        val s = solved as MathSolveResult.Success
        assertEquals("18 ÷ 3", s.originalRecognizedExpression)
        assertEquals("6", s.answer)
    }

    @Test
    fun `regression suite - division plus slash multiplication subtraction and multi-operator expressions solve identically offline and online`() {
        val cases = listOf(
            "18 ÷ 3 = 6" to true,
            "18 ÷ 3" to "6",
            "18 + 3 = 21" to true,
            "18 + 3" to "21",
            "18 / 3 = 6" to true,
            "18 / 3" to "6",
            "18 × 3 = 54" to true,
            "18 × 3" to "54",
            "18 − 3 = 15" to true,
            "18 − 3" to "15",
            "18 ÷ 3 + 4 × 2 − 1" to "13",
            "24 ÷ 6 ÷ 2" to "2"
        )

        for ((expr, expected) in cases) {
            val cleaned = OcrTextCleaner.cleanPreservingMeaning(expr)
            if (expr.contains('÷')) {
                assertTrue("OcrTextCleaner altered ÷ in $expr -> $cleaned", cleaned.contains('÷'))
            }
            val normalized = MathNormalizer.normalize(expr)
            if (expr.contains('÷')) {
                assertFalse("MathNormalizer converted ÷ to + in $expr -> $normalized", normalized.contains('+') && !expr.contains('+'))
            }

            val classified = SubjectClassifier.classify(expr)
            assertEquals("Expected MATHEMATICS for '$expr'", SubjectCategory.MATHEMATICS, classified.subject)

            val offline = QuizSolverCoordinator.solveManual(expr, offlineOnlyMode = true)
            assertTrue("Expected offline success for '$expr', got $offline", offline is MathSolveResult.Success)
            val offOk = offline as MathSolveResult.Success
            assertEquals(expr, offOk.originalRecognizedExpression)

            val online = QuizSolverCoordinator.solveManual(expr, offlineOnlyMode = false)
            assertTrue("Expected online success for '$expr', got $online", online is MathSolveResult.Success)
            val onOk = online as MathSolveResult.Success
            assertEquals(expr, onOk.originalRecognizedExpression)

            if (expected is Boolean) {
                assertTrue(
                    "Expected verified true equation for '$expr', got ${offOk.answer}",
                    offOk.answer.contains("True", ignoreCase = true)
                )
                assertEquals(offOk.answer, onOk.answer)
            } else {
                assertEquals("Wrong offline answer for '$expr'", expected, offOk.answer)
                assertEquals("Wrong online answer for '$expr'", expected, onOk.answer)
            }
        }
    }
}
