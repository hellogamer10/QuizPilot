package com.example.scanner

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Paint
import android.graphics.Rect
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Lightweight, 2 GB RAM-safe OCR image preprocessor.
 *
 * Key properties:
 * - Strictly crops to [SelectionZone] BEFORE running ML Kit so text outside the selected rectangle
 *   can never be read and memory footprint shrinks dramatically.
 * - Upscales small regions so digits, decimal points, fractions, and math operators stay crisp.
 * - Provides a single enhanced grayscale + contrast/brightness retry pass for low-confidence frames.
 * - Every allocated bitmap is marked [owned] so callers recycle immediately after recognition.
 */
object OcrImagePreprocessor {

    private const val MAX_OUTPUT_EDGE_PX = 1600
    private const val SMALL_REGION_THRESHOLD_PX = 760
    private const val TINY_HEIGHT_THRESHOLD_PX = 180

    data class CropResult(
        val bitmap: Bitmap,
        val cropRectInSource: Rect,
        val wasCropped: Boolean,
        val owned: Boolean
    ) {
        fun recycleIfOwned() {
            if (owned && !bitmap.isRecycled) {
                bitmap.recycle()
            }
        }
    }

    data class PreparedPass(
        val bitmap: Bitmap,
        val scaleX: Float,
        val scaleY: Float,
        val offsetX: Int,
        val offsetY: Int,
        val owned: Boolean
    ) {
        fun toSourceRect(rectInPrepared: Rect): Rect {
            val l = (rectInPrepared.left / scaleX).roundToInt() + offsetX
            val t = (rectInPrepared.top / scaleY).roundToInt() + offsetY
            val r = (rectInPrepared.right / scaleX).roundToInt() + offsetX
            val b = (rectInPrepared.bottom / scaleY).roundToInt() + offsetY
            return Rect(l, t, r.coerceAtLeast(l + 1), b.coerceAtLeast(t + 1))
        }

        fun recycleIfOwned() {
            if (owned && !bitmap.isRecycled) {
                bitmap.recycle()
            }
        }
    }

    fun cropToSelection(source: Bitmap, zone: SelectionZone?): CropResult {
        if (zone == null || !zone.isValid()) {
            return CropResult(
                bitmap = source,
                cropRectInSource = Rect(0, 0, source.width, source.height),
                wasCropped = false,
                owned = false
            )
        }
        val rect = zone.toBitmapRect(source.width, source.height)
        val safeW = rect.width().coerceAtLeast(1).coerceAtMost(source.width - rect.left)
        val safeH = rect.height().coerceAtLeast(1).coerceAtMost(source.height - rect.top)
        if (safeW <= 0 || safeH <= 0) {
            return CropResult(
                bitmap = source,
                cropRectInSource = Rect(0, 0, source.width, source.height),
                wasCropped = false,
                owned = false
            )
        }
        val cropped = Bitmap.createBitmap(source, rect.left, rect.top, safeW, safeH)
        return CropResult(
            bitmap = cropped,
            cropRectInSource = Rect(rect.left, rect.top, rect.left + safeW, rect.top + safeH),
            wasCropped = true,
            owned = true
        )
    }

    /**
     * Crops a dedicated Pass-2 sub-region focused on the multiple-choice answer options (`A`, `B`, `C`, `D`,
     * or `1..4`) after Pass 1 has located the primary question stem bounding box.
     * - Respects active [SelectionZone] boundaries strictly when set.
     * - Usually crops below [questionBoxInSource] (with a slight padding overlap in case the top option edge sits near
     *   the stem bottom); falls back to the remaining/lower band for side-by-side layouts or when no stem box exists.
     */
    fun cropAnswersRegion(
        source: Bitmap,
        zone: SelectionZone?,
        questionBoxInSource: Rect?
    ): CropResult {
        val baseRect = if (zone != null && zone.isValid()) {
            zone.toBitmapRect(source.width, source.height)
        } else {
            Rect(0, 0, source.width, source.height)
        }
        val baseW = baseRect.width().coerceAtLeast(1)
        val baseH = baseRect.height().coerceAtLeast(1)

        var cropLeft = baseRect.left
        var cropTop = baseRect.top
        var cropRight = baseRect.right
        var cropBottom = baseRect.bottom

        if (questionBoxInSource != null) {
            val stemH = questionBoxInSource.height().coerceAtLeast(16)
            val overlapPad = max(4, stemH / 6)
            val belowTop = (questionBoxInSource.bottom - overlapPad).coerceIn(baseRect.top, baseRect.bottom)
            val remainingBottomHeight = baseRect.bottom - belowTop
            val isSideBySideLeftStem = remainingBottomHeight < (baseH * 0.16f).roundToInt() &&
                questionBoxInSource.right < baseRect.right - (baseW * 0.28f).roundToInt()

            if (isSideBySideLeftStem) {
                // Options sit beside the stem on the right half
                cropLeft = (questionBoxInSource.right - overlapPad).coerceIn(baseRect.left, baseRect.right - 1)
            } else if (remainingBottomHeight >= max(28, (baseH * 0.14f).roundToInt())) {
                // Standard vertical stacked quiz: answers sit below the question stem
                cropTop = belowTop
            } else {
                // Stem box sits near the bottom (e.g. options rendered above or around it): scan whole area cleanly
                cropTop = baseRect.top
            }
        } else if (baseH >= 96) {
            // No explicit stem box detected: focus Pass 2 on the lower 72% where options normally live
            cropTop = (baseRect.top + (baseH * 0.28f).roundToInt()).coerceIn(baseRect.top, baseRect.bottom - 1)
        }

        val safeW = (cropRight - cropLeft).coerceIn(1, source.width - cropLeft.coerceAtLeast(0))
        val safeH = (cropBottom - cropTop).coerceIn(1, source.height - cropTop.coerceAtLeast(0))
        if (safeW <= 0 || safeH <= 0) {
            return cropToSelection(source, zone)
        }
        val cropped = Bitmap.createBitmap(source, cropLeft.coerceAtLeast(0), cropTop.coerceAtLeast(0), safeW, safeH)
        return CropResult(
            bitmap = cropped,
            cropRectInSource = Rect(
                cropLeft.coerceAtLeast(0),
                cropTop.coerceAtLeast(0),
                cropLeft.coerceAtLeast(0) + safeW,
                cropTop.coerceAtLeast(0) + safeH
            ),
            wasCropped = true,
            owned = true
        )
    }

    /**
     * Pass 1: Upscale small text crops cleanly with bilinear filtering (capped at [MAX_OUTPUT_EDGE_PX]).
     */
    fun preparePrimaryPass(crop: CropResult): PreparedPass {
        val src = crop.bitmap
        val w = src.width.coerceAtLeast(1)
        val h = src.height.coerceAtLeast(1)
        val maxEdge = max(w, h)

        val desiredScale = when {
            h < TINY_HEIGHT_THRESHOLD_PX -> 2.4f
            crop.wasCropped && maxEdge < SMALL_REGION_THRESHOLD_PX -> 2.0f
            maxEdge < 520 -> 1.8f
            else -> 1.0f
        }
        val maxAllowedScale = MAX_OUTPUT_EDGE_PX.toFloat() / maxEdge.toFloat()
        val scale = min(desiredScale, maxAllowedScale).coerceAtLeast(0.5f)

        if (scale in 0.96f..1.04f) {
            return PreparedPass(
                bitmap = src,
                scaleX = 1f,
                scaleY = 1f,
                offsetX = crop.cropRectInSource.left,
                offsetY = crop.cropRectInSource.top,
                owned = false
            )
        }

        val outW = (w * scale).roundToInt().coerceAtLeast(1)
        val outH = (h * scale).roundToInt().coerceAtLeast(1)
        val scaled = Bitmap.createScaledBitmap(src, outW, outH, true)
        return PreparedPass(
            bitmap = scaled,
            scaleX = outW.toFloat() / w.toFloat(),
            scaleY = outH.toFloat() / h.toFloat(),
            offsetX = crop.cropRectInSource.left,
            offsetY = crop.cropRectInSource.top,
            owned = scaled !== src
        )
    }

    /**
     * Pass 2 (low-confidence / operator-ambiguity retry): Grayscale + high contrast + lightweight unsharp
     * crispening so small dots on `÷` remain cleanly separated from the horizontal bar on 2 GB RAM devices.
     * Inverts dark-background quizzes automatically so dark UI text reads crisply in ML Kit.
     */
    fun prepareEnhancedRetryPass(crop: CropResult): PreparedPass {
        return prepareEnhancedPassInternal(crop, minScale = 1.0f)
    }

    /**
     * Dedicated Pass 2 preparation for answer options (`A`, `B`, `C`, `D` / `1..4` cards):
     * gently upscales option badges & digits (`>= 1.8x` within [MAX_OUTPUT_EDGE_PX]) and enhances
     * contrast/edges for both light and dark themes so small answer labels read sharply.
     */
    fun prepareAnswersPass(crop: CropResult): PreparedPass {
        return prepareEnhancedPassInternal(crop, minScale = 1.8f)
    }

    private fun prepareEnhancedPassInternal(crop: CropResult, minScale: Float): PreparedPass {
        val primary = if (minScale > 1.05f) {
            val src = crop.bitmap
            val w = src.width.coerceAtLeast(1)
            val h = src.height.coerceAtLeast(1)
            val maxEdge = max(w, h)
            val targetScale = min(max(minScale, if (maxEdge < SMALL_REGION_THRESHOLD_PX) 2.2f else 1.8f), MAX_OUTPUT_EDGE_PX.toFloat() / maxEdge.toFloat())
                .coerceAtLeast(0.5f)
            if (targetScale in 0.96f..1.04f) {
                PreparedPass(src, 1f, 1f, crop.cropRectInSource.left, crop.cropRectInSource.top, owned = false)
            } else {
                val outW = (w * targetScale).roundToInt().coerceAtLeast(1)
                val outH = (h * targetScale).roundToInt().coerceAtLeast(1)
                val scaled = Bitmap.createScaledBitmap(src, outW, outH, true)
                PreparedPass(
                    bitmap = scaled,
                    scaleX = outW.toFloat() / w.toFloat(),
                    scaleY = outH.toFloat() / h.toFloat(),
                    offsetX = crop.cropRectInSource.left,
                    offsetY = crop.cropRectInSource.top,
                    owned = scaled !== src
                )
            }
        } else {
            preparePrimaryPass(crop)
        }
        val base = primary.bitmap
        val w = base.width.coerceAtLeast(1)
        val h = base.height.coerceAtLeast(1)

        val avgLuma = sampleAverageLuminance(base)
        val invertForDarkBg = avgLuma < 105f

        val enhanced = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(enhanced)
        val paint = Paint(Paint.FILTER_BITMAP_FLAG)

        val gray = ColorMatrix().apply { setSaturation(0f) }
        val contrast = if (invertForDarkBg) 1.65f else 1.55f
        val translate = if (invertForDarkBg) -38f else -32f
        val adjust = ColorMatrix(
            if (invertForDarkBg) {
                floatArrayOf(
                    -contrast, 0f, 0f, 0f, 255f + translate,
                    0f, -contrast, 0f, 0f, 255f + translate,
                    0f, 0f, -contrast, 0f, 255f + translate,
                    0f, 0f, 0f, 1f, 0f
                )
            } else {
                floatArrayOf(
                    contrast, 0f, 0f, 0f, translate,
                    0f, contrast, 0f, 0f, translate,
                    0f, 0f, contrast, 0f, translate,
                    0f, 0f, 0f, 1f, 0f
                )
            }
        )
        gray.postConcat(adjust)
        paint.colorFilter = ColorMatrixColorFilter(gray)
        canvas.drawBitmap(base, 0f, 0f, paint)

        applyLightweightDotSharpening(enhanced)

        val offsetX = primary.offsetX
        val offsetY = primary.offsetY
        val sx = primary.scaleX
        val sy = primary.scaleY
        primary.recycleIfOwned()

        return PreparedPass(
            bitmap = enhanced,
            scaleX = sx,
            scaleY = sy,
            offsetX = offsetX,
            offsetY = offsetY,
            owned = true
        )
    }

    /**
     * In-place vertical/horizontal edge crispening using 3 rolling rows (negligible RAM overhead),
     * preventing small `÷` dots from bleeding into `+` or smudging during upscaling.
     */
    private fun applyLightweightDotSharpening(bitmap: Bitmap) {
        val w = bitmap.width
        val h = bitmap.height
        if (w < 6 || h < 6 || w * h > 1_800_000) return

        val prevRow = IntArray(w)
        val currRow = IntArray(w)
        val nextRow = IntArray(w)
        val outRow = IntArray(w)

        bitmap.getPixels(prevRow, 0, w, 0, 0, w, 1)
        bitmap.getPixels(currRow, 0, w, 0, 1, w, 1)

        for (y in 1 until h - 1) {
            bitmap.getPixels(nextRow, 0, w, 0, y + 1, w, 1)
            outRow[0] = currRow[0]
            outRow[w - 1] = currRow[w - 1]
            for (x in 1 until w - 1) {
                val c = Color.red(currRow[x])
                val avgNeighbors = (
                    Color.red(currRow[x - 1]) +
                        Color.red(currRow[x + 1]) +
                        Color.red(prevRow[x]) +
                        Color.red(nextRow[x])
                    ) shr 2
                // Gentle unsharp boost (amount = 0.55) to crispen small dots without blowing out digits
                val sharpened = (c + ((c - avgNeighbors) * 55) / 100).coerceIn(0, 255)
                outRow[x] = Color.rgb(sharpened, sharpened, sharpened)
            }
            bitmap.setPixels(outRow, 0, w, 0, y, w, 1)
            System.arraycopy(currRow, 0, prevRow, 0, w)
            System.arraycopy(nextRow, 0, currRow, 0, w)
        }
    }

    private fun sampleAverageLuminance(bitmap: Bitmap): Float {
        val stepX = (bitmap.width / 16).coerceAtLeast(1)
        val stepY = (bitmap.height / 16).coerceAtLeast(1)
        var sum = 0L
        var count = 0
        var y = 0
        while (y < bitmap.height) {
            var x = 0
            while (x < bitmap.width) {
                val px = bitmap.getPixel(x, y)
                val luma = (Color.red(px) * 299 + Color.green(px) * 587 + Color.blue(px) * 114) / 1000
                sum += luma
                count++
                x += stepX
            }
            y += stepY
        }
        return if (count == 0) 128f else sum.toFloat() / count.toFloat()
    }
}
