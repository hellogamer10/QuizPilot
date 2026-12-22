package com.example.scanner

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Pixel-geometry disambiguator that distinguishes the division obelus (`÷`) from `+` and `−`
 * directly from the captured bitmap.
 *
 * Why this exists:
 * - Standard Latin OCR models frequently misread `÷` as `+` (or `:` / whitespace) on mobile fonts.
 * - Geometrically inside its ink bounding box:
 *   - `÷` has a horizontal middle bar with clear low-ink gap rows separating BOTH a compact upper dot
 *     and a compact lower dot, and NO continuous central vertical stem piercing those gaps.
 *   - `+` has a continuous vertical stem crossing right through the middle horizontal bar from top
 *     to bottom with no separating gap rows.
 *   - `−` has only a horizontal middle bar with neither upper/lower dots nor a vertical stem.
 *
 * Safety invariant:
 * - An expression already recognized as `÷` is NEVER silently rewritten to `+`.
 */
object DivisionSymbolAnalyzer {

    enum class OperatorVerdict {
        OBELUS_DIVISION,
        PLUS,
        MINUS,
        AMBIGUOUS,
        INSUFFICIENT_DATA
    }

    data class PatchAnalysisResult(
        val verdict: OperatorVerdict,
        val confidence: Float,
        val detail: String = ""
    )

    data class LineDisambiguationResult(
        val originalRecognizedText: String,
        val disambiguatedText: String,
        val replacedWithDivision: Boolean,
        val hasAmbiguousOperator: Boolean,
        val warningMessage: String? = null,
        val verifiedObelusConfidence: Float? = null
    )

    private val PLUS_OR_CONFUSABLE_OP_REGEX = Regex("""(\d+(?:\.\d+)?|\))\s*([+÷:])\s*(\(?\s*\d+(?:\.\d+)?)""")

    fun analyzeOperatorPatch(bitmap: Bitmap, patchRect: Rect): PatchAnalysisResult {
        if (bitmap.isRecycled || bitmap.width <= 0 || bitmap.height <= 0) {
            return PatchAnalysisResult(OperatorVerdict.INSUFFICIENT_DATA, 0f, "invalid_bitmap")
        }
        val clamped = Rect(
            patchRect.left.coerceIn(0, bitmap.width - 1),
            patchRect.top.coerceIn(0, bitmap.height - 1),
            patchRect.right.coerceIn(1, bitmap.width),
            patchRect.bottom.coerceIn(1, bitmap.height)
        )
        val w = clamped.width()
        val h = clamped.height()
        if (w < 4 || h < 5) {
            return PatchAnalysisResult(OperatorVerdict.INSUFFICIENT_DATA, 0f, "patch_too_small_${w}x${h}")
        }

        val pixels = IntArray(w * h)
        bitmap.getPixels(pixels, 0, w, clamped.left, clamped.top, w, h)

        val lumas = IntArray(w * h)
        for (i in pixels.indices) {
            val px = pixels[i]
            lumas[i] = (Color.red(px) * 299 + Color.green(px) * 587 + Color.blue(px) * 114) / 1000
        }

        // Estimate local background luminance from top & bottom rows (median-like robust estimate)
        val borderLumas = IntArray(w * 2)
        for (x in 0 until w) {
            borderLumas[x] = lumas[x]
            borderLumas[w + x] = lumas[(h - 1) * w + x]
        }
        borderLumas.sort()
        val bgLuma = borderLumas[borderLumas.size / 2]

        var maxContrast = 0
        var extremeLuma = bgLuma
        for (l in lumas) {
            val diff = abs(l - bgLuma)
            if (diff > maxContrast) {
                maxContrast = diff
                extremeLuma = l
            }
        }
        if (maxContrast < 28) {
            return PatchAnalysisResult(OperatorVerdict.AMBIGUOUS, 0.42f, "low_contrast_$maxContrast")
        }

        val darkInkOnLight = extremeLuma < bgLuma
        val thresholdDelta = max(18, (maxContrast * 0.38f).roundToInt())
        val isInk = BooleanArray(w * h)
        for (i in lumas.indices) {
            val d = if (darkInkOnLight) bgLuma - lumas[i] else lumas[i] - bgLuma
            isInk[i] = d >= thresholdDelta
        }

        // Isolate inner ink columns away from possible edge bleed of adjacent digits
        val xStart = if (w >= 10) (w * 0.08f).toInt() else 0
        val xEnd = if (w >= 10) (w * 0.92f).toInt().coerceAtLeast(xStart + 3) else w

        val rowInkCounts = IntArray(h)
        var inkTop = h
        var inkBottom = -1
        for (y in 0 until h) {
            var count = 0
            val rowOff = y * w
            for (x in xStart until xEnd) {
                if (isInk[rowOff + x]) count++
            }
            rowInkCounts[y] = count
            if (count > 0) {
                if (y < inkTop) inkTop = y
                inkBottom = y
            }
        }

        if (inkBottom < 0 || inkBottom - inkTop < 1) {
            return PatchAnalysisResult(OperatorVerdict.INSUFFICIENT_DATA, 0.3f, "no_ink_bounds")
        }

        val inkH = inkBottom - inkTop + 1
        val spanW = (xEnd - xStart).coerceAtLeast(1)

        // Locate the horizontal middle bar row range within the central 25%..75% of ink height
        val barSearchTop = inkTop + (inkH * 0.22f).toInt()
        val barSearchBottom = (inkTop + (inkH * 0.78f).toInt()).coerceAtMost(inkBottom)
        var peakBarRow = -1
        var peakBarCount = -1
        for (y in barSearchTop..barSearchBottom) {
            if (rowInkCounts[y] > peakBarCount) {
                peakBarCount = rowInkCounts[y]
                peakBarRow = y
            }
        }
        if (peakBarRow < 0 || peakBarCount < max(3, (spanW * 0.30f).toInt())) {
            return PatchAnalysisResult(OperatorVerdict.AMBIGUOUS, 0.45f, "no_horizontal_bar")
        }

        // Expand vertically around peakBarRow to find full bar thickness
        val barThreshold = max(3, (peakBarCount * 0.55f).roundToInt())
        var barTop = peakBarRow
        while (barTop > inkTop && rowInkCounts[barTop - 1] >= barThreshold) {
            barTop--
        }
        var barBottom = peakBarRow
        while (barBottom < inkBottom && rowInkCounts[barBottom + 1] >= barThreshold) {
            barBottom++
        }

        // Compute horizontal bounds and center of the detected bar
        var barLeft = xEnd
        var barRight = xStart - 1
        for (y in barTop..barBottom) {
            val rowOff = y * w
            for (x in xStart until xEnd) {
                if (isInk[rowOff + x]) {
                    if (x < barLeft) barLeft = x
                    if (x > barRight) barRight = x
                }
            }
        }
        val barWidth = (barRight - barLeft + 1).coerceAtLeast(3)
        val barCenterX = (barLeft + barRight) / 2
        val stemHalfW = max(1, (barWidth * 0.18f).roundToInt())
        val stemLeft = max(xStart, barCenterX - stemHalfW)
        val stemRight = min(xEnd - 1, barCenterX + stemHalfW)

        // For each row inside [inkTop..inkBottom], check ink in the stem band vs anywhere near bar center
        val stemBandCounts = IntArray(h)
        for (y in inkTop..inkBottom) {
            var sCount = 0
            val rowOff = y * w
            for (x in stemLeft..stemRight) {
                if (isInk[rowOff + x]) sCount++
            }
            stemBandCounts[y] = sCount
        }

        // Check above-bar and below-bar regions
        val aboveRowsCount = (barTop - inkTop).coerceAtLeast(0)
        val belowRowsCount = (inkBottom - barBottom).coerceAtLeast(0)

        if (aboveRowsCount == 0 && belowRowsCount == 0) {
            return PatchAnalysisResult(OperatorVerdict.MINUS, 0.90f, "bar_only")
        }

        // Count low-ink separator gap rows between inkTop..barTop and barBottom..inkBottom
        var upperGapRows = 0
        var hasUpperInkAboveGap = false
        var minGapAboveY = barTop
        for (y in (barTop - 1) downTo inkTop) {
            if (stemBandCounts[y] == 0 && rowInkCounts[y] <= max(1, (barWidth * 0.12f).toInt())) {
                upperGapRows++
                minGapAboveY = y
            } else if (upperGapRows > 0) {
                break
            }
        }
        var upperDotRows = 0
        var upperDotMaxWidth = 0
        if (upperGapRows > 0) {
            for (y in inkTop until minGapAboveY) {
                if (stemBandCounts[y] > 0) {
                    upperDotRows++
                    upperDotMaxWidth = max(upperDotMaxWidth, rowInkCounts[y])
                }
            }
            hasUpperInkAboveGap = upperDotRows > 0
        }

        var lowerGapRows = 0
        var hasLowerInkBelowGap = false
        var maxGapBelowY = barBottom
        for (y in (barBottom + 1)..inkBottom) {
            if (stemBandCounts[y] == 0 && rowInkCounts[y] <= max(1, (barWidth * 0.12f).toInt())) {
                lowerGapRows++
                maxGapBelowY = y
            } else if (lowerGapRows > 0) {
                break
            }
        }
        var lowerDotRows = 0
        var lowerDotMaxWidth = 0
        if (lowerGapRows > 0) {
            for (y in (maxGapBelowY + 1)..inkBottom) {
                if (stemBandCounts[y] > 0) {
                    lowerDotRows++
                    lowerDotMaxWidth = max(lowerDotMaxWidth, rowInkCounts[y])
                }
            }
            hasLowerInkBelowGap = lowerDotRows > 0
        }

        // Check if vertical stem is continuous across both bar boundaries (classic '+')
        val continuousAbove = (barTop - 1 downTo inkTop).count { stemBandCounts[it] > 0 }
        val continuousBelow = (barBottom + 1..inkBottom).count { stemBandCounts[it] > 0 }

        val upperDotsOk = upperGapRows >= 1 && hasUpperInkAboveGap
        val lowerDotsOk = lowerGapRows >= 1 && hasLowerInkBelowGap
        val dotsCompactRelativeToBar =
            upperDotMaxWidth <= (barWidth * 0.72f).roundToInt().coerceAtLeast(3) &&
                lowerDotMaxWidth <= (barWidth * 0.72f).roundToInt().coerceAtLeast(3)

        if (upperDotsOk && lowerDotsOk && dotsCompactRelativeToBar) {
            val gapStrength = min(upperGapRows, lowerGapRows)
            val conf = (0.86f + min(0.12f, gapStrength * 0.03f)).coerceIn(0.84f, 0.98f)
            return PatchAnalysisResult(
                verdict = OperatorVerdict.OBELUS_DIVISION,
                confidence = conf,
                detail = "dots_detected(gaps=${upperGapRows}/${lowerGapRows},barW=$barWidth)"
            )
        }

        // Continuous '+' stem: zero separating gaps and ink extends continuously above AND below bar
        if (upperGapRows == 0 && lowerGapRows == 0 &&
            continuousAbove >= max(2, (inkH * 0.16f).toInt()) &&
            continuousBelow >= max(2, (inkH * 0.16f).toInt())
        ) {
            val plusMaxStemAbove = (inkTop until barTop).maxOfOrNull { rowInkCounts[it] } ?: 0
            val plusMaxStemBelow = (barBottom + 1..inkBottom).maxOfOrNull { rowInkCounts[it] } ?: 0
            // Plus stem should also be much narrower than the horizontal bar
            if (plusMaxStemAbove <= (barWidth * 0.65f).roundToInt().coerceAtLeast(3) &&
                plusMaxStemBelow <= (barWidth * 0.65f).roundToInt().coerceAtLeast(3)
            ) {
                return PatchAnalysisResult(
                    verdict = OperatorVerdict.PLUS,
                    confidence = 0.92f,
                    detail = "continuous_cross(above=$continuousAbove,below=$continuousBelow)"
                )
            }
        }

        // One clear dot gap on one side + partial/faint/touching dot on the other side -> DO NOT guess '+'
        if (upperDotsOk || lowerDotsOk) {
            return PatchAnalysisResult(
                verdict = OperatorVerdict.AMBIGUOUS,
                confidence = 0.50f,
                detail = "partial_obelus_cues(u=$upperDotsOk,l=$lowerDotsOk)"
            )
        }

        return PatchAnalysisResult(
            verdict = OperatorVerdict.AMBIGUOUS,
            confidence = 0.52f,
            detail = "unclear_geometry(gaps=$upperGapRows/$lowerGapRows,cont=$continuousAbove/$continuousBelow)"
        )
    }

    /**
     * Disambiguates binary arithmetic operators on a recognized OCR line using pixel patches
     * in [passBitmap]. [elementPairs] must be in [passBitmap] coordinates.
     *
     * Rules enforced:
     * 1. Never auto-replaces an already-recognized `÷` with `+`.
     * 2. Replaces misread `+` or `:` with `÷` when bitmap pixel geometry proves `OBELUS_DIVISION`.
     * 3. Flags `hasAmbiguousOperator` if contrast/dot-bar separation is ambiguous instead of guessing silently.
     */
    fun disambiguateLine(
        lineText: String,
        lineBoxInPass: Rect?,
        elementPairsInPass: List<Pair<String, Rect>>,
        passBitmap: Bitmap
    ): LineDisambiguationResult {
        if (lineText.isBlank()) {
            return LineDisambiguationResult(lineText, lineText, replacedWithDivision = false, hasAmbiguousOperator = false)
        }

        val matches = PLUS_OR_CONFUSABLE_OP_REGEX.findAll(lineText).toList()
        if (matches.isEmpty()) {
            return LineDisambiguationResult(lineText, lineText, replacedWithDivision = false, hasAmbiguousOperator = false)
        }

        val sb = StringBuilder(lineText)
        var offsetShift = 0
        var replaced = false
        var ambiguous = false
        var warning: String? = null
        var verifiedObelusConf: Float? = null

        for (m in matches) {
            val leftNum = m.groupValues[1]
            val opGroup = m.groups[2] ?: continue
            val opChar = opGroup.value
            val rightNum = m.groupValues[3].trim()

            val patchRect = locateOperatorPatch(
                opRange = opGroup.range,
                lineLength = lineText.length,
                leftOperand = leftNum,
                opChar = opChar,
                rightOperand = rightNum,
                lineBoxInPass = lineBoxInPass,
                elementPairsInPass = elementPairsInPass
            )

            // Requirement 2: Never automatically interpret "÷" as "+".
            // When ML Kit already recognized "÷", still confirm its ink geometry so low Latin-script
            // character scores on non-ASCII '÷' (e.g. 64%) do not falsely block Auto-Select.
            if (opChar == "÷") {
                if (patchRect != null) {
                    val obelusCheck = analyzeOperatorPatch(passBitmap, patchRect)
                    if (obelusCheck.verdict == OperatorVerdict.OBELUS_DIVISION) {
                        verifiedObelusConf = max(verifiedObelusConf ?: 0f, obelusCheck.confidence)
                    }
                }
                continue
            }

            if (patchRect == null) continue

            val analysis = analyzeOperatorPatch(passBitmap, patchRect)
            when (analysis.verdict) {
                OperatorVerdict.OBELUS_DIVISION -> {
                    val idx = opGroup.range.first + offsetShift
                    sb.replace(idx, idx + opChar.length, "÷")
                    offsetShift += (1 - opChar.length)
                    replaced = true
                    verifiedObelusConf = max(verifiedObelusConf ?: 0f, analysis.confidence)
                }
                OperatorVerdict.PLUS -> {
                    // Confirmed plus; keep '+' unless input was ':' (which might indicate blurry dots -> keep warning)
                    if (opChar == ":") {
                        ambiguous = true
                        warning = warning ?: "Unclear division/colon symbol in \"$lineText\" — please confirm."
                    }
                }
                OperatorVerdict.MINUS -> {
                    if (opChar == "+") {
                        ambiguous = true
                        warning = warning ?: "Ambiguous operator ('−' vs '+'/'÷') in \"$lineText\" — please verify or recapture."
                    }
                }
                OperatorVerdict.AMBIGUOUS -> {
                    if (opChar == "+" || opChar == ":") {
                        ambiguous = true
                        warning = warning ?: "Ambiguous operator ('÷' vs '+') in \"$lineText\" — please recapture or confirm expression."
                    }
                }
                OperatorVerdict.INSUFFICIENT_DATA -> Unit
            }
        }

        return LineDisambiguationResult(
            originalRecognizedText = lineText,
            disambiguatedText = sb.toString(),
            replacedWithDivision = replaced,
            hasAmbiguousOperator = ambiguous,
            warningMessage = warning,
            verifiedObelusConfidence = verifiedObelusConf
        )
    }

    private fun locateOperatorPatch(
        opRange: IntRange,
        lineLength: Int,
        leftOperand: String,
        opChar: String,
        rightOperand: String,
        lineBoxInPass: Rect?,
        elementPairsInPass: List<Pair<String, Rect>>
    ): Rect? {
        // 1. Prefer exact standalone operator element bounding box if available
        val opElementIdx = elementPairsInPass.indexOfFirst { (txt, _) -> txt.trim() == opChar }
        if (opElementIdx >= 0) {
            val opBox = elementPairsInPass[opElementIdx].second
            val padX = max(2, (opBox.width() * 0.25f).roundToInt())
            val padY = max(2, (opBox.height() * 0.25f).roundToInt())
            return Rect(
                opBox.left - padX,
                opBox.top - padY,
                opBox.right + padX,
                opBox.bottom + padY
            )
        }

        // 2. Next best: gap between adjacent left operand element and right operand element
        for (i in 0 until elementPairsInPass.size - 1) {
            val (t1, b1) = elementPairsInPass[i]
            val (t2, b2) = elementPairsInPass[i + 1]
            if (t1.contains(leftOperand) && t2.contains(rightOperand) && b2.left > b1.right) {
                val gapLeft = b1.right - max(1, b1.height() / 12)
                val gapRight = b2.left + max(1, b2.height() / 12)
                if (gapRight - gapLeft >= 4) {
                    return Rect(
                        gapLeft,
                        min(b1.top, b2.top),
                        gapRight,
                        max(b1.bottom, b2.bottom)
                    )
                }
            }
        }

        // 3. Fallback: proportional horizontal slice inside the line bounding box
        val lBox = lineBoxInPass ?: return null
        if (lBox.width() <= 0 || lBox.height() <= 0 || lineLength <= 0) return null
        val centerFrac = (opRange.first + 0.5f) / lineLength.toFloat()
        val halfSpanFrac = max(0.08f, 0.9f / lineLength.toFloat())
        val left = (lBox.left + (centerFrac - halfSpanFrac) * lBox.width()).roundToInt()
        val right = (lBox.left + (centerFrac + halfSpanFrac) * lBox.width()).roundToInt()
        return Rect(left, lBox.top, max(left + 6, right), lBox.bottom)
    }
}
