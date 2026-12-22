package com.example.scanner

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.media.Image
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.Text
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.TextRecognizer
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import kotlinx.coroutines.suspendCancellableCoroutine
import java.nio.ByteBuffer
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

internal data class OcrExtractionOutput(
    val lines: List<Pair<String, Rect?>>,
    val lineConfidences: Map<String, Float>,
    val answerTokens: List<OcrBoxedText>,
    val bitmapWidth: Int,
    val bitmapHeight: Int,
    val skippedDuplicate: Boolean,
    val averageConfidence: Float = 0.72f,
    val isLowConfidence: Boolean = false,
    val needsUserConfirmation: Boolean = false,
    val mathValidationWarning: String? = null,
    val usedSecondPass: Boolean = false,
    val wasCroppedToSelection: Boolean = false,
    val selectionCropRect: Rect? = null,
    val originalRecognizedLines: List<String> = emptyList(),
    val hasAmbiguousOperator: Boolean = false,
    val usedDedicatedAnswersPass: Boolean = false,
    val pass2AnswerTokensCount: Int = 0
)

internal data class PreparedCapturedFrame(
    val maskedBitmap: Bitmap?,
    val bitmapWidth: Int,
    val bitmapHeight: Int,
    val skippedDuplicate: Boolean
) {
    fun recycle() {
        val bmp = maskedBitmap
        if (bmp != null && !bmp.isRecycled) {
            bmp.recycle()
        }
    }
}

/**
 * Memory-conscious sequential two-stage OCR helper optimized for 2 GB RAM devices:
 * - Stage 1 ([runQuestionAreaOcr]): Crops strictly to QA ([SelectionAreaRole.QUESTION]) BEFORE running
 *   ML Kit and recognizes the question stem so the solver can calculate the answer FIRST.
 * - Stage 2 ([runAnswerAreaOcr]): Called ONLY AFTER the answer has been calculated. Crops strictly to
 *   AA ([SelectionAreaRole.ANSWER]) (or the lower/remaining options region if AA is unset) and runs a
 *   dedicated upscaled high-contrast OCR pass on answer options (`A..D`, `1..4`, etc.).
 * - Uses a 16x24 luma fingerprint on the raw Image buffer (plus active QA+AA identity) so static
 *   screens skip ML Kit while digit or zone changes always trigger fresh recognition.
 * - Recycles all intermediate Bitmaps immediately after OCR.
 */
internal class FrameOcrProcessor {

    private var recognizer: TextRecognizer? = null
    private var lastFrameFingerprint: Long? = null
    private var lastSelectionIdentity: String = "Q[FULL]|A[AUTO]"

    fun resetDeduplication() {
        lastFrameFingerprint = null
        lastSelectionIdentity = "Q[FULL]|A[AUTO]"
    }

    fun release() {
        lastFrameFingerprint = null
        lastSelectionIdentity = "Q[FULL]|A[AUTO]"
        try {
            recognizer?.close()
        } catch (_: Exception) {
        } finally {
            recognizer = null
        }
    }

    private fun getOrCreateRecognizer(): TextRecognizer {
        return recognizer ?: TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS).also {
            recognizer = it
        }
    }

    fun prepareCapturedFrame(
        image: Image,
        forceScan: Boolean,
        overlayRectsInBitmap: List<Rect> = emptyList(),
        selectionIdentityKey: String = "Q[FULL]|A[AUTO]"
    ): PreparedCapturedFrame {
        val plane = image.planes.firstOrNull()
            ?: return PreparedCapturedFrame(null, 0, 0, skippedDuplicate = false)
        val buffer = plane.buffer
        val pixelStride = plane.pixelStride
        val rowStride = plane.rowStride
        val width = image.width
        val height = image.height
        if (width <= 0 || height <= 0) {
            return PreparedCapturedFrame(null, 0, 0, skippedDuplicate = false)
        }

        val fingerprint = computeFingerprint(buffer, width, height, pixelStride, rowStride)
        if (!forceScan && lastFrameFingerprint != null &&
            lastFrameFingerprint == fingerprint &&
            lastSelectionIdentity == selectionIdentityKey
        ) {
            return PreparedCapturedFrame(
                maskedBitmap = null,
                bitmapWidth = width,
                bitmapHeight = height,
                skippedDuplicate = true
            )
        }
        lastFrameFingerprint = fingerprint
        lastSelectionIdentity = selectionIdentityKey

        val baseBitmap = copyImageToBoundedBitmap(buffer, width, height, pixelStride, rowStride)
        val maskedBitmap = maskOverlayRegionsOnBitmap(baseBitmap, overlayRectsInBitmap)
        return PreparedCapturedFrame(
            maskedBitmap = maskedBitmap,
            bitmapWidth = maskedBitmap.width,
            bitmapHeight = maskedBitmap.height,
            skippedDuplicate = false
        )
    }

    suspend fun runQuestionAreaOcr(
        frame: PreparedCapturedFrame,
        questionZone: SelectionZone?,
        overlayRectsInBitmap: List<Rect> = emptyList()
    ): OcrExtractionOutput {
        val maskedBitmap = frame.maskedBitmap ?: return OcrExtractionOutput(
            lines = emptyList(),
            lineConfidences = emptyMap(),
            answerTokens = emptyList(),
            bitmapWidth = frame.bitmapWidth,
            bitmapHeight = frame.bitmapHeight,
            skippedDuplicate = frame.skippedDuplicate
        )
        val bmpW = maskedBitmap.width
        val bmpH = maskedBitmap.height
        val activeQZone = questionZone?.takeIf { it.isValid() }
        val cropResult = OcrImagePreprocessor.cropToSelection(maskedBitmap, activeQZone)
        return try {
            val rec = getOrCreateRecognizer()
            val pass1Prep = OcrImagePreprocessor.preparePrimaryPass(cropResult)
            val pass1Output = try {
                val vision1 = recognizeAwait(rec, InputImage.fromBitmap(pass1Prep.bitmap, 0))
                extractStructuredOcr(
                    visionText = vision1,
                    bitmapWidth = bmpW,
                    bitmapHeight = bmpH,
                    overlayRectsInBitmap = overlayRectsInBitmap,
                    pass = pass1Prep,
                    wasCroppedToSelection = cropResult.wasCropped,
                    selectionCropRect = if (cropResult.wasCropped) cropResult.cropRectInSource else null,
                    usedSecondPass = false
                )
            } finally {
                pass1Prep.recycleIfOwned()
            }

            // Retry enhanced contrast/sharpened pass only if confidence is low, math looks suspicious, or '÷' vs '+' is ambiguous.
            val shouldRetry = pass1Output.isLowConfidence ||
                pass1Output.needsUserConfirmation ||
                pass1Output.hasAmbiguousOperator ||
                (cropResult.wasCropped && pass1Output.lines.isEmpty())
            if (!shouldRetry) {
                pass1Output
            } else {
                val retryPrep = OcrImagePreprocessor.prepareEnhancedRetryPass(cropResult)
                val retryOutput = try {
                    val visionRetry = recognizeAwait(rec, InputImage.fromBitmap(retryPrep.bitmap, 0))
                    extractStructuredOcr(
                        visionText = visionRetry,
                        bitmapWidth = bmpW,
                        bitmapHeight = bmpH,
                        overlayRectsInBitmap = overlayRectsInBitmap,
                        pass = retryPrep,
                        wasCroppedToSelection = cropResult.wasCropped,
                        selectionCropRect = if (cropResult.wasCropped) cropResult.cropRectInSource else null,
                        usedSecondPass = true
                    )
                } finally {
                    retryPrep.recycleIfOwned()
                }

                val report1 = MathOcrValidator.evaluate(
                    pass1Output.lines.map { it.first },
                    emptyList(),
                    pass1Output.lineConfidences
                )
                val reportRetry = MathOcrValidator.evaluate(
                    retryOutput.lines.map { it.first },
                    emptyList(),
                    retryOutput.lineConfidences
                )
                if (MathOcrValidator.scoreOcrPass(retryOutput.lines.map { it.first }, reportRetry) >
                    MathOcrValidator.scoreOcrPass(pass1Output.lines.map { it.first }, report1)
                ) {
                    retryOutput
                } else {
                    pass1Output
                }
            }
        } finally {
            cropResult.recycleIfOwned()
        }
    }

    /**
     * Stage 2 OCR executed ONLY AFTER the answer has been calculated from [runQuestionAreaOcr]:
     * crops strictly to [answerZone] (AA) when set, or to the remaining/lower answers region
     * when AA is unset, and runs high-contrast upscaled recognition on the answer choices.
     */
    suspend fun runAnswerAreaOcr(
        frame: PreparedCapturedFrame,
        answerZone: SelectionZone?,
        questionZone: SelectionZone? = null,
        primaryQuestionBox: Rect? = null,
        overlayRectsInBitmap: List<Rect> = emptyList()
    ): OcrExtractionOutput {
        val maskedBitmap = frame.maskedBitmap ?: return OcrExtractionOutput(
            lines = emptyList(),
            lineConfidences = emptyMap(),
            answerTokens = emptyList(),
            bitmapWidth = frame.bitmapWidth,
            bitmapHeight = frame.bitmapHeight,
            skippedDuplicate = false
        )
        val bmpW = maskedBitmap.width
        val bmpH = maskedBitmap.height
        val activeAZone = answerZone?.takeIf { it.isValid() }
        val activeQZone = questionZone?.takeIf { it.isValid() }

        val answersCrop = if (activeAZone != null) {
            OcrImagePreprocessor.cropToSelection(maskedBitmap, activeAZone)
        } else {
            OcrImagePreprocessor.cropAnswersRegion(
                source = maskedBitmap,
                zone = activeQZone,
                questionBoxInSource = primaryQuestionBox
            )
        }
        val answersPrep = try {
            OcrImagePreprocessor.prepareAnswersPass(answersCrop)
        } catch (e: Throwable) {
            answersCrop.recycleIfOwned()
            throw e
        }
        return try {
            val rec = getOrCreateRecognizer()
            val visionAnswers = recognizeAwait(rec, InputImage.fromBitmap(answersPrep.bitmap, 0))
            extractStructuredOcr(
                visionText = visionAnswers,
                bitmapWidth = bmpW,
                bitmapHeight = bmpH,
                overlayRectsInBitmap = overlayRectsInBitmap,
                pass = answersPrep,
                wasCroppedToSelection = answersCrop.wasCropped,
                selectionCropRect = if (answersCrop.wasCropped) answersCrop.cropRectInSource else null,
                usedSecondPass = true
            ).copy(usedDedicatedAnswersPass = true)
        } finally {
            answersPrep.recycleIfOwned()
            answersCrop.recycleIfOwned()
        }
    }

    suspend fun processImage(
        image: Image,
        forceScan: Boolean,
        overlayRectInBitmap: Rect? = null,
        overlayRectsInBitmap: List<Rect> = emptyList(),
        selectionZone: SelectionZone? = null,
        answerZone: SelectionZone? = null
    ): OcrExtractionOutput {
        val excludedRects = buildList {
            if (overlayRectInBitmap != null) add(overlayRectInBitmap)
            addAll(overlayRectsInBitmap)
        }
        val activeQZone = selectionZone?.takeIf { it.isValid() }
        val activeAZone = answerZone?.takeIf { it.isValid() }
        val identityKey = "Q[${activeQZone?.identityKey() ?: "FULL"}]|A[${activeAZone?.identityKey() ?: "AUTO"}]"

        val frame = prepareCapturedFrame(
            image = image,
            forceScan = forceScan,
            overlayRectsInBitmap = excludedRects,
            selectionIdentityKey = identityKey
        )
        if (frame.skippedDuplicate) {
            return OcrExtractionOutput(
                lines = emptyList(),
                lineConfidences = emptyMap(),
                answerTokens = emptyList(),
                bitmapWidth = frame.bitmapWidth,
                bitmapHeight = frame.bitmapHeight,
                skippedDuplicate = true,
                wasCroppedToSelection = activeQZone != null
            )
        }
        return try {
            val pass1Best = runQuestionAreaOcr(frame, activeQZone, excludedRects)
            if (pass1Best.lines.isEmpty()) {
                pass1Best
            } else {
                val questionDetection = MainQuestionDetector.detectMainQuestion(
                    lines = pass1Best.lines,
                    frameWidth = frame.bitmapWidth,
                    frameHeight = frame.bitmapHeight,
                    lineConfidences = pass1Best.lineConfidences,
                    respectSelectionBounds = activeQZone != null
                )
                val primaryQuestionBox = when (questionDetection) {
                    is MainQuestionSelection.Single -> questionDetection.primary.boundingBox
                    is MainQuestionSelection.Ambiguous -> questionDetection.candidates.firstOrNull()?.boundingBox
                    MainQuestionSelection.None -> null
                }
                val pass2Answers = runAnswerAreaOcr(
                    frame = frame,
                    answerZone = activeAZone,
                    questionZone = activeQZone,
                    primaryQuestionBox = primaryQuestionBox,
                    overlayRectsInBitmap = excludedRects
                )
                mergeQuestionAndAnswersPasses(
                    pass1Question = pass1Best,
                    pass2Answers = pass2Answers,
                    primaryQuestionBox = if (activeAZone != null) null else primaryQuestionBox
                )
            }
        } finally {
            frame.recycle()
        }
    }

    internal fun maskOverlayRegionsOnBitmap(source: Bitmap, overlayRects: List<Rect>): Bitmap {
        if (overlayRects.isEmpty()) return source
        val mutable = if (source.isMutable) {
            source
        } else {
            val copied = source.copy(Bitmap.Config.ARGB_8888, true)
            if (!source.isRecycled) source.recycle()
            copied
        }
        val canvas = Canvas(mutable)
        val maskPaint = Paint().apply {
            color = Color.rgb(15, 23, 42)
            style = Paint.Style.FILL
        }
        for (rect in overlayRects) {
            val clamped = Rect(
                rect.left.coerceIn(0, mutable.width),
                rect.top.coerceIn(0, mutable.height),
                rect.right.coerceIn(0, mutable.width),
                rect.bottom.coerceIn(0, mutable.height)
            )
            if (clamped.width() > 0 && clamped.height() > 0) {
                canvas.drawRect(clamped, maskPaint)
            }
        }
        return mutable
    }

    private fun copyImageToBoundedBitmap(
        buffer: ByteBuffer,
        width: Int,
        height: Int,
        pixelStride: Int,
        rowStride: Int
    ): Bitmap {
        val rowPadding = rowStride - pixelStride * width
        val paddedWidth = width + (rowPadding / pixelStride.coerceAtLeast(1))
        buffer.rewind()
        val fullBitmap = Bitmap.createBitmap(paddedWidth, height, Bitmap.Config.ARGB_8888)
        fullBitmap.copyPixelsFromBuffer(buffer)

        val cropped = if (paddedWidth != width) {
            val c = Bitmap.createBitmap(fullBitmap, 0, 0, width, height)
            fullBitmap.recycle()
            c
        } else {
            fullBitmap
        }

        // Keep up to 1600px edge so 720p phones run at native 1:1 resolution and 1080p symbols stay crisp
        val maxEdge = maxOf(cropped.width, cropped.height)
        return if (maxEdge > MAX_CAPTURE_EDGE_PX) {
            val scale = MAX_CAPTURE_EDGE_PX.toFloat() / maxEdge.toFloat()
            val targetW = (cropped.width * scale).toInt().coerceAtLeast(1)
            val targetH = (cropped.height * scale).toInt().coerceAtLeast(1)
            val scaled = Bitmap.createScaledBitmap(cropped, targetW, targetH, true)
            if (scaled !== cropped) cropped.recycle()
            scaled
        } else {
            cropped
        }
    }

    private fun computeFingerprint(
        buffer: ByteBuffer,
        width: Int,
        height: Int,
        pixelStride: Int,
        rowStride: Int
    ): Long {
        var hash = -0x340d631b7bdddcdbL
        val stepX = (width / 16).coerceAtLeast(1)
        val stepY = (height / 24).coerceAtLeast(1)
        val limit = buffer.limit()
        var y = stepY / 2
        while (y < height) {
            var x = stepX / 2
            while (x < width) {
                val offset = y * rowStride + x * pixelStride
                if (offset + 2 < limit) {
                    val r = buffer.get(offset).toInt() and 0xFF
                    val g = buffer.get(offset + 1).toInt() and 0xFF
                    val b = buffer.get(offset + 2).toInt() and 0xFF
                    val bucket = ((r * 30 + g * 59 + b * 11) / 100) shr 2
                    hash = (hash xor bucket.toLong()) * 0x100000001b3L
                }
                x += stepX
            }
            y += stepY
        }
        return hash
    }

    fun hasFrameChangedSinceLastScan(image: Image): Boolean? {
        val baseline = lastFrameFingerprint ?: return null
        val plane = image.planes.firstOrNull() ?: return null
        val width = image.width
        val height = image.height
        if (width <= 0 || height <= 0) return null
        val current = computeFingerprint(
            buffer = plane.buffer,
            width = width,
            height = height,
            pixelStride = plane.pixelStride,
            rowStride = plane.rowStride
        )
        return current != baseline
    }

    private fun extractStructuredOcr(
        visionText: Text,
        bitmapWidth: Int,
        bitmapHeight: Int,
        overlayRectsInBitmap: List<Rect>,
        pass: OcrImagePreprocessor.PreparedPass,
        wasCroppedToSelection: Boolean,
        selectionCropRect: Rect?,
        usedSecondPass: Boolean
    ): OcrExtractionOutput {
        val statusBarBottom = if (wasCroppedToSelection) 0 else (bitmapHeight * 0.036f).toInt()
        val rawLines = ArrayList<Pair<String, Rect?>>(visionText.textBlocks.size * 2)
        val originalRecognizedLines = ArrayList<String>(visionText.textBlocks.size * 2)
        val confidences = HashMap<String, Float>()
        val answerTokens = ArrayList<OcrBoxedText>(visionText.textBlocks.size * 4)
        val operatorWarnings = ArrayList<String>()
        var hasAmbiguousOperator = false

        for (block in visionText.textBlocks) {
            for (line in block.lines) {
                val rawRecognizedText = line.text.trim()
                val lineBox = line.boundingBox?.let { pass.toSourceRect(it) }
                if (rawRecognizedText.isEmpty()) continue
                if (isOverlayChromeText(rawRecognizedText)) continue
                if (isExcludedBox(lineBox, statusBarBottom, overlayRectsInBitmap)) continue

                val elementPairsInPass = ArrayList<Pair<String, Rect>>(line.elements.size)
                for (element in line.elements) {
                    val elText = element.text.trim()
                    val elPassBox = element.boundingBox
                    val elSourceBox = elPassBox?.let { pass.toSourceRect(it) }
                    if (elText.isNotEmpty() && !isExcludedBox(elSourceBox, statusBarBottom, overlayRectsInBitmap) && elPassBox != null) {
                        elementPairsInPass.add(elText to elPassBox)
                    }
                }

                // Preserve raw recognized expression before operator disambiguation/normalization
                originalRecognizedLines.add(rawRecognizedText)

                // Pixel-geometry verification distinguishes `÷` from `+` without ever turning `÷` into `+`
                val disambiguated = DivisionSymbolAnalyzer.disambiguateLine(
                    lineText = rawRecognizedText,
                    lineBoxInPass = line.boundingBox,
                    elementPairsInPass = elementPairsInPass,
                    passBitmap = pass.bitmap
                )
                val text = disambiguated.disambiguatedText
                if (disambiguated.hasAmbiguousOperator) {
                    hasAmbiguousOperator = true
                    disambiguated.warningMessage?.let { operatorWarnings.add(it) }
                }

                rawLines.add(text to lineBox)
                val elementAvgConf = line.elements
                    .map { it.confidence }
                    .filter { it > 0f }
                    .takeIf { it.isNotEmpty() }
                    ?.average()
                    ?.toFloat()
                    ?: 0f
                val baseLineConf = if (line.confidence > 0f) line.confidence else elementAvgConf
                val verifiedObelus = disambiguated.verifiedObelusConfidence
                if (disambiguated.hasAmbiguousOperator) {
                    val capped = if (baseLineConf > 0f) {
                        min(baseLineConf, MathOcrValidator.CONFIRMATION_THRESHOLD - 0.05f)
                    } else {
                        MathOcrValidator.CONFIRMATION_THRESHOLD - 0.05f
                    }
                    confidences[text] = max(confidences[text] ?: 0f, capped)
                } else if (baseLineConf > 0f || verifiedObelus != null) {
                    val boosted = if (verifiedObelus != null) {
                        max(baseLineConf, min(0.92f, verifiedObelus))
                    } else {
                        baseLineConf
                    }
                    confidences[text] = max(confidences[text] ?: 0f, boosted)
                }
                answerTokens.add(
                    OcrBoxedText(
                        text = text,
                        boundingBox = lineBox,
                        isStandaloneElement = false,
                        parentLineText = text
                    )
                )

                val lineElements = ArrayList<Pair<String, Rect>>()
                for (element in line.elements) {
                    val elText = element.text.trim()
                    val elBox = element.boundingBox?.let { pass.toSourceRect(it) }
                    if (elText.isNotEmpty() && !isExcludedBox(elBox, statusBarBottom, overlayRectsInBitmap)) {
                        answerTokens.add(
                            OcrBoxedText(
                                text = elText,
                                boundingBox = elBox,
                                isStandaloneElement = true,
                                parentLineText = text
                            )
                        )
                        if (elBox != null) {
                            lineElements.add(elText to elBox)
                        }
                    }
                }

                // Reconstruct split negative signs (e.g. "-" followed closely by "7" -> "-7")
                for (idx in 0 until lineElements.size - 1) {
                    val (currTxt, currBox) = lineElements[idx]
                    val (nextTxt, nextBox) = lineElements[idx + 1]
                    if ((currTxt == "-" || currTxt == "−") && nextTxt.firstOrNull()?.isDigit() == true) {
                        val gap = nextBox.left - currBox.right
                        if (gap <= max(currBox.height(), nextBox.height()) * 1.2f) {
                            val combinedRect = Rect(currBox).apply { union(nextBox) }
                            answerTokens.add(
                                OcrBoxedText(
                                    text = "-$nextTxt",
                                    boundingBox = combinedRect,
                                    isStandaloneElement = true,
                                    parentLineText = text
                                )
                            )
                        }
                    }
                }
            }
        }

        pairSplitOptionLabelTokens(rawLines, answerTokens)
        val stackedFractions = extractStackedFractions(rawLines, confidences)
        val mergedRowsRaw = mergeSameRowLines(rawLines)
        val mergedRows = mergedRowsRaw.map { (mergedText, mergedSourceBox) ->
            val passBox = mergedSourceBox?.let { sourceRectToPassRect(it, pass) }
            val matchingTokensInPass = rawLines.mapNotNull { (t, r) ->
                if (r != null && mergedSourceBox != null && Rect.intersects(r, mergedSourceBox)) {
                    t to sourceRectToPassRect(r, pass)
                } else null
            }
            val res = DivisionSymbolAnalyzer.disambiguateLine(
                lineText = mergedText,
                lineBoxInPass = passBox,
                elementPairsInPass = matchingTokensInPass,
                passBitmap = pass.bitmap
            )
            if (res.hasAmbiguousOperator) {
                hasAmbiguousOperator = true
                res.warningMessage?.let { operatorWarnings.add(it) }
            }
            res.disambiguatedText to mergedSourceBox
        }
        for ((mergedText, _) in mergedRows) {
            if (!confidences.containsKey(mergedText)) {
                val parts = rawLines.filter { mergedText.contains(it.first) }
                val avgConf = parts.mapNotNull { confidences[it.first] }.takeIf { it.isNotEmpty() }?.average()?.toFloat()
                if (avgConf != null) confidences[mergedText] = avgConf
            }
        }
        // Raw & horizontally merged rows rank BEFORE synthetic stacked fractions so real "7 + 7" is never shadowed.
        val combinedLines = (mergedRows + rawLines + stackedFractions).distinctBy { "${it.first}@${it.second?.toShortString()}" }
        val validation = MathOcrValidator.evaluate(
            rawLines = rawLines.map { it.first },
            mergedOrSyntheticLines = (mergedRows + stackedFractions).map { it.first },
            lineConfidences = confidences,
            operatorAmbiguityWarnings = operatorWarnings
        )

        return OcrExtractionOutput(
            lines = combinedLines,
            lineConfidences = confidences,
            answerTokens = answerTokens,
            bitmapWidth = bitmapWidth,
            bitmapHeight = bitmapHeight,
            skippedDuplicate = false,
            averageConfidence = validation.averageConfidence,
            isLowConfidence = validation.isLowConfidence,
            needsUserConfirmation = validation.needsUserConfirmation,
            mathValidationWarning = validation.warningMessage,
            usedSecondPass = usedSecondPass,
            wasCroppedToSelection = wasCroppedToSelection,
            selectionCropRect = selectionCropRect,
            originalRecognizedLines = originalRecognizedLines,
            hasAmbiguousOperator = hasAmbiguousOperator
        )
    }

    private fun sourceRectToPassRect(sourceRect: Rect, pass: OcrImagePreprocessor.PreparedPass): Rect {
        val l = ((sourceRect.left - pass.offsetX) * pass.scaleX).toInt()
        val t = ((sourceRect.top - pass.offsetY) * pass.scaleY).toInt()
        val r = ((sourceRect.right - pass.offsetX) * pass.scaleX).toInt()
        val b = ((sourceRect.bottom - pass.offsetY) * pass.scaleY).toInt()
        return Rect(l, t, max(l + 1, r), max(t + 1, b))
    }

    private fun isOverlayChromeText(text: String): Boolean {
        return OVERLAY_UI_NOISE.matches(text.trim())
    }

    private fun isExcludedBox(
        box: Rect?,
        statusBarBottom: Int,
        overlayRectsInBitmap: List<Rect>
    ): Boolean {
        if (box == null) return false
        if (statusBarBottom > 0 && box.bottom <= statusBarBottom) return true
        for (overlayRect in overlayRectsInBitmap) {
            if (overlayRect.contains(box.centerX(), box.centerY())) return true
            val interLeft = max(overlayRect.left, box.left)
            val interTop = max(overlayRect.top, box.top)
            val interRight = min(overlayRect.right, box.right)
            val interBottom = min(overlayRect.bottom, box.bottom)
            if (interLeft < interRight && interTop < interBottom) {
                val interArea = (interRight - interLeft).toLong() * (interBottom - interTop).toLong()
                val boxArea = (box.width().toLong() * box.height().toLong()).coerceAtLeast(1L)
                if (interArea.toFloat() / boxArea.toFloat() > 0.15f) return true
            }
        }
        return false
    }

    private suspend fun recognizeAwait(
        recognizer: TextRecognizer,
        image: InputImage
    ): Text = suspendCancellableCoroutine { cont ->
        recognizer.process(image)
            .addOnSuccessListener { result ->
                if (cont.isActive) cont.resume(result)
            }
            .addOnFailureListener { exc ->
                if (cont.isActive) cont.resumeWithException(exc)
            }
    }

    companion object {
        const val MAX_CAPTURE_EDGE_PX = 1600

        private val OVERLAY_UI_NOISE = Regex(
            """^(?:Tap:\s*.+|QuizPilot(?:\s+Auto-Select)?|Offline\s*•\s*Math\s*Only|Online\s*•\s*(?:Connected|No\s*Internet)|Offline|Online|No\s*Net|Online\s*req|Select\s*Q|No\s*Q|Scan\s*Now|Solving\.{0,3}|Recognizing\.{0,3}|Scanning\.{0,3}|Paused|Ready|Copy|Exp|Edit\s*Q|Retry|Area|P-Area|T-Area|Edit\s*Area|QA|AA|Q-P|Q-T|A-P|A-T|Auto:(?:ON|OFF|A11y|OK|Fail|Stop|\.{3})|OCR\s+\d+%|CACHED|PERM|TEMP|Q-PERM|Q-TEMP|A-PERM|A-TEMP|Answer\s+not\s+here|\d{2}:\d{2}(?::\d{2})?|REC(?:\s+\d{1,2}:\d{2})?|Recording\.{0,3}|Screen\s+recorder|Tap\s+to\s+stop)$""",
            RegexOption.IGNORE_CASE
        )
        private val MCQ_OPTION_START = Regex("""^\(?[A-Da-d1-4]\s*[.):\]=]\s+.+$""")
        private val BARE_OPTION_LABEL_MARKER = Regex("""^\(?[A-Da-d]\s*[.):\]=]?$|^\(?[1-4]\s*[.):\]=]$""")
        private val BARE_NUMBER_ONLY = Regex("""^\(?[+\-−]?\s*\d+(?:\.\d+)?\)?$""")

        /**
         * Associates standalone split option markers (e.g. a circular "C" or "C =" badge)
         * with their adjacent option value inside horizontal or stacked cards so neither
         * option detection nor Auto-Select loses the label association.
         */
        internal fun pairSplitOptionLabelTokens(
            rawLines: MutableList<Pair<String, Rect?>>,
            answerTokens: MutableList<OcrBoxedText>
        ) {
            val boxed = rawLines.mapNotNull { (txt, box) ->
                if (box == null || box.width() <= 0 || box.height() <= 0) null else txt.trim() to box
            }
            if (boxed.size < 2) return

            val additions = mutableListOf<Pair<String, Rect>>()
            for (i in boxed.indices) {
                val (lblText, lblBox) = boxed[i]
                if (!BARE_OPTION_LABEL_MARKER.matches(lblText)) continue
                val lblH = lblBox.height().toFloat()
                val lblCy = lblBox.centerY()
                val lblCx = lblBox.centerX()

                // 1. Horizontal neighbor directly to the right on same option row
                val rightPartner = boxed.withIndex()
                    .filter { (j, pair) ->
                        j != i &&
                            pair.second.left >= lblBox.right - lblH * 0.2f &&
                            !BARE_OPTION_LABEL_MARKER.matches(pair.first) &&
                            abs(pair.second.centerY() - lblCy) <= max(lblH, pair.second.height().toFloat()) * 0.75f &&
                            (pair.second.left - lblBox.right) <= max(lblH * 4.5f, pair.second.width().toFloat() * 1.5f)
                    }
                    .minByOrNull { it.value.second.left - lblBox.right }
                    ?.value

                // 2. Stacked card neighbor directly below label badge
                val belowPartner = if (rightPartner == null) {
                    boxed.withIndex()
                        .filter { (j, pair) ->
                            j != i &&
                                pair.second.top >= lblBox.bottom - lblH * 0.2f &&
                                !BARE_OPTION_LABEL_MARKER.matches(pair.first) &&
                                (pair.second.top - lblBox.bottom) <= max(lblH, pair.second.height().toFloat()) * 2.2f &&
                                abs(pair.second.centerX() - lblCx) <= max(lblBox.width(), pair.second.width()) * 0.9f + lblH
                        }
                        .minByOrNull { it.value.second.top - lblBox.bottom }
                        ?.value
                } else null

                val partner = rightPartner ?: belowPartner ?: continue
                val formattedLabel = if (lblText.length == 1 && lblText[0].uppercaseChar() in 'A'..'D') {
                    "${lblText[0].uppercaseChar()})"
                } else {
                    lblText
                }
                val combinedText = "$formattedLabel ${partner.first}"
                val unionRect = Rect(lblBox).apply { union(partner.second) }
                additions.add(combinedText to unionRect)
            }

            for ((combinedText, unionRect) in additions) {
                rawLines.add(combinedText to unionRect)
                answerTokens.add(
                    OcrBoxedText(
                        text = combinedText,
                        boundingBox = unionRect,
                        isStandaloneElement = true,
                        parentLineText = combinedText
                    )
                )
            }
        }

        /**
         * Merges horizontally adjacent OCR lines that sit on the same visual row
         * (common when quiz UIs render numbers and operators in separate tiles),
         * while keeping distinct side-by-side MCQ options separated.
         */
        internal fun mergeSameRowLines(lines: List<Pair<String, Rect?>>): List<Pair<String, Rect?>> {
            val boxed = lines.mapNotNull { (txt, box) ->
                if (box == null || box.height() <= 0) null else txt to box
            }
            if (boxed.size < 2) return emptyList()

            val sortedByY = boxed.sortedBy { it.second.centerY() }
            val rows = mutableListOf<MutableList<Pair<String, Rect>>>()
            for (item in sortedByY) {
                val targetRow = rows.firstOrNull { row ->
                    row.any { (_, refBox) ->
                        val maxH = max(refBox.height(), item.second.height()).toFloat()
                        val verticalOverlap = min(refBox.bottom, item.second.bottom) > max(refBox.top, item.second.top)
                        verticalOverlap || abs(refBox.centerY() - item.second.centerY()) <= maxH * 0.65f
                    }
                }
                if (targetRow != null) {
                    targetRow.add(item)
                } else {
                    rows.add(mutableListOf(item))
                }
            }

            val merged = mutableListOf<Pair<String, Rect?>>()
            for (row in rows) {
                if (row.size < 2) continue
                val ordered = row.sortedBy { it.second.left }
                val maxH = ordered.maxOf { it.second.height() }.toFloat()
                val clusters = mutableListOf<MutableList<Pair<String, Rect>>>()
                var current = mutableListOf(ordered.first())
                for (i in 1 until ordered.size) {
                    val prev = current.last()
                    val next = ordered[i]
                    val gap = next.second.left - prev.second.right
                    val prevTrim = prev.first.trim()
                    val nextTrim = next.first.trim()
                    val eitherIsOption = MCQ_OPTION_START.matches(prevTrim) || MCQ_OPTION_START.matches(nextTrim)
                    val bothBareNumbers = BARE_NUMBER_ONLY.matches(prevTrim) && BARE_NUMBER_ONLY.matches(nextTrim)
                    val shouldMerge = !eitherIsOption &&
                        (!bothBareNumbers || gap <= maxH * 0.65f) &&
                        gap <= maxH * 1.45f
                    if (shouldMerge) {
                        current.add(next)
                    } else {
                        clusters.add(current)
                        current = mutableListOf(next)
                    }
                }
                clusters.add(current)

                for (cluster in clusters) {
                    if (cluster.size >= 2) {
                        val combinedText = cluster.joinToString(" ") { it.first }
                        val unionRect = Rect(cluster.first().second)
                        for (j in 1 until cluster.size) {
                            unionRect.union(cluster[j].second)
                        }
                        merged.add(combinedText to unionRect)
                    }
                }
            }
            return merged
        }

        private val FRACTION_BAR_REGEX = Regex("""^[\-_—–=]{1,20}$""")
        private val FRACTION_TERM_REGEX = Regex("""^[+\-−]?\s*(?:[a-zA-Z0-9().^√π+\-−*\s]{1,18})$""")

        /**
         * Reconstructs stacked fractions ONLY when an actual horizontal fraction bar sits between
         * numerator and denominator and both operands pass [MathOcrValidator.isPlausibleStackedFraction].
         * Eliminates false positives like fabricating `((547)/(25))` from vertically stacked unrelated numbers.
         */
        internal fun extractStackedFractions(
            lines: List<Pair<String, Rect?>>,
            confidences: Map<String, Float> = emptyMap()
        ): List<Pair<String, Rect?>> {
            val boxed = lines.mapNotNull { (txt, box) ->
                if (box == null || (box.bottom - box.top) <= 0 || (box.right - box.left) <= 0) null
                else txt.trim() to box
            }
            if (boxed.size < 2) return emptyList()

            val results = mutableListOf<Pair<String, Rect?>>()
            for (i in boxed.indices) {
                val (numText, numBox) = boxed[i]
                if (FRACTION_BAR_REGEX.matches(numText) || numText.length > 18) continue
                if (!FRACTION_TERM_REGEX.matches(numText) || numText.none { it.isDigit() || it.isLetter() }) continue

                val numH = numBox.bottom - numBox.top
                val numW = numBox.right - numBox.left
                val numCx = (numBox.left + numBox.right) / 2
                val numCy = (numBox.top + numBox.bottom) / 2

                for (j in boxed.indices) {
                    if (i == j) continue
                    val (denText, denBox) = boxed[j]
                    if (FRACTION_BAR_REGEX.matches(denText) || denText.length > 18) continue
                    if (!FRACTION_TERM_REGEX.matches(denText) || denText.none { it.isDigit() || it.isLetter() }) continue
                    if (denBox.top <= numCy) continue

                    val denH = denBox.bottom - denBox.top
                    val denW = denBox.right - denBox.left
                    val denCx = (denBox.left + denBox.right) / 2

                    val avgH = (numH + denH) / 2.0f
                    val gap = denBox.top - numBox.bottom
                    if (gap < -avgH * 0.2f || gap > avgH * 2.0f) continue

                    val maxW = max(numW, denW).toFloat()
                    if (abs(numCx - denCx) > maxW * 0.65f + avgH * 0.5f) continue

                    val hasBarBetween = boxed.any { (midText, midBox) ->
                        val midCy = (midBox.top + midBox.bottom) / 2
                        val midCx = (midBox.left + midBox.right) / 2
                        FRACTION_BAR_REGEX.matches(midText) &&
                            midCy in numBox.bottom.minus(avgH.toInt() / 2)..denBox.top.plus(avgH.toInt() / 2) &&
                            abs(midCx - (numCx + denCx) / 2) <= maxW + avgH * 0.6f
                    }
                    val numConf = confidences[numText] ?: 0.72f
                    val denConf = confidences[denText] ?: 0.72f
                    if (MathOcrValidator.isPlausibleStackedFraction(
                            numText = numText,
                            denText = denText,
                            hasHorizontalBarEvidence = hasBarBetween,
                            numConfidence = numConf,
                            denConfidence = denConf
                        )
                    ) {
                        val union = Rect(
                            min(numBox.left, denBox.left),
                            min(numBox.top, denBox.top),
                            max(numBox.right, denBox.right),
                            max(numBox.bottom, denBox.bottom)
                        )
                        results.add("(($numText)/($denText))" to union)
                    }
                }
            }
            return results
        }

        /**
         * Merges Pass-1 (question recognition) with Pass-2 (dedicated answer-options recognition on A/B/C/D):
         * - Preserves Pass-1 question stem lines and math-operator validation verbatim.
         * - Excludes Pass-2 lines/tokens that overlap [primaryQuestionBox] so the stem cannot contaminate options.
         * - Appends/merges sharper Pass-2 option lines & [OcrBoxedText] tokens (replacing redundant blurry duplicates)
         *   so both MCQ label formatting (`B) 40`) and click coordinate matching use the clearest answer detections.
         */
        internal fun mergeQuestionAndAnswersPasses(
            pass1Question: OcrExtractionOutput,
            pass2Answers: OcrExtractionOutput,
            primaryQuestionBox: Rect?
        ): OcrExtractionOutput {
            fun overlapsQuestionStem(box: Rect?): Boolean {
                if (primaryQuestionBox == null || box == null) return false
                val pad = max(2, primaryQuestionBox.height() / 16)
                val expanded = Rect(
                    primaryQuestionBox.left - pad,
                    primaryQuestionBox.top - pad,
                    primaryQuestionBox.right + pad,
                    primaryQuestionBox.bottom + pad
                )
                if (expanded.contains(box.centerX(), box.centerY())) return true
                val il = max(expanded.left, box.left)
                val it = max(expanded.top, box.top)
                val ir = min(expanded.right, box.right)
                val ib = min(expanded.bottom, box.bottom)
                if (il >= ir || it >= ib) return false
                val interArea = (ir - il).toLong() * (ib - it).toLong()
                val boxArea = (box.width().toLong() * box.height().toLong()).coerceAtLeast(1L)
                return interArea.toFloat() / boxArea.toFloat() > 0.25f
            }

            fun isNearSameRect(a: Rect?, b: Rect?): Boolean {
                if (a == null || b == null) return false
                val il = max(a.left, b.left)
                val it = max(a.top, b.top)
                val ir = min(a.right, b.right)
                val ib = min(a.bottom, b.bottom)
                if (il >= ir || it >= ib) return false
                val interArea = (ir - il).toLong() * (ib - it).toLong()
                val minArea = min(
                    (a.width().toLong() * a.height().toLong()).coerceAtLeast(1L),
                    (b.width().toLong() * b.height().toLong()).coerceAtLeast(1L)
                )
                return interArea.toFloat() / minArea.toFloat() > 0.65f
            }

            val filteredPass2Tokens = pass2Answers.answerTokens.filterNot { tok ->
                overlapsQuestionStem(tok.boundingBox)
            }
            val filteredPass2Lines = pass2Answers.lines.filter { (txt, box) ->
                !overlapsQuestionStem(box) &&
                    (AnswerOptionFinder.extractOptionLabel(txt) != null ||
                        !pass1Question.lines.any { (pTxt, pBox) ->
                            pTxt.equals(txt, ignoreCase = true) || isNearSameRect(pBox, box)
                        })
            }

            val mergedLines = ArrayList<Pair<String, Rect?>>(pass1Question.lines.size + filteredPass2Lines.size)
            for (p1 in pass1Question.lines) {
                val p1IsStem = overlapsQuestionStem(p1.second)
                val betterPass2Option = if (!p1IsStem) {
                    filteredPass2Lines.firstOrNull { (p2Txt, p2Box) ->
                        isNearSameRect(p1.second, p2Box) &&
                            (AnswerOptionFinder.extractOptionLabel(p2Txt) != null || p2Txt.length >= p1.first.length)
                    }
                } else null
                mergedLines.add(betterPass2Option ?: p1)
            }
            for (p2 in filteredPass2Lines) {
                if (mergedLines.none { it.first.equals(p2.first, ignoreCase = true) && isNearSameRect(it.second, p2.second) }) {
                    mergedLines.add(p2)
                }
            }

            // Place crisp Pass-2 answer tokens first alongside any non-duplicate Pass-1 tokens
            val mergedTokens = ArrayList<OcrBoxedText>(filteredPass2Tokens.size + pass1Question.answerTokens.size)
            mergedTokens.addAll(filteredPass2Tokens)
            for (p1Tok in pass1Question.answerTokens) {
                val dupInPass2 = filteredPass2Tokens.any { p2Tok ->
                    p2Tok.text.equals(p1Tok.text, ignoreCase = true) &&
                        isNearSameRect(p2Tok.boundingBox, p1Tok.boundingBox)
                }
                if (!dupInPass2) {
                    mergedTokens.add(p1Tok)
                }
            }

            val mergedConf = HashMap<String, Float>(pass1Question.lineConfidences)
            for ((k, v) in pass2Answers.lineConfidences) {
                mergedConf[k] = max(mergedConf[k] ?: 0f, v)
            }

            return pass1Question.copy(
                lines = mergedLines.distinctBy { "${it.first}@${it.second?.toShortString()}" },
                lineConfidences = mergedConf,
                answerTokens = mergedTokens,
                usedSecondPass = true,
                usedDedicatedAnswersPass = true,
                pass2AnswerTokensCount = filteredPass2Tokens.size
            )
        }
    }
}
