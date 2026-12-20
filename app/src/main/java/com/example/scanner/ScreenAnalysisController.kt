package com.example.scanner

import android.graphics.Rect
import com.example.math.MathSolveResult

/**
 * Independent controller responsible strictly for screen-analysis coordinate transformations,
 * bounding-box mapping, and validated answer-target resolution.
 *
 * Coordinate invariants:
 * - OCR selection filtering comes strictly from [SelectionBoundsSnapshot] (never from overlay position).
 * - Bitmap-to-screen conversion uses authoritative [ScreenMetricsSnapshot] physical display bounds.
 * - Click-target coordinates are never derived relative to the overlay's position.
 * - Overlay rects are supplied explicitly solely to avoid tapping QuizPilot's own UI buttons when
 *   an answer happens to sit physically underneath them.
 */
class ScreenAnalysisController {

    fun mapBitmapRectToScreen(
        bitmapRect: Rect?,
        bitmapWidth: Int,
        bitmapHeight: Int,
        metrics: ScreenMetricsSnapshot
    ): Rect? {
        return CoordinateConverter.bitmapRectToScreenRect(
            bitmapRect = bitmapRect,
            bitmapWidth = bitmapWidth,
            bitmapHeight = bitmapHeight,
            metrics = metrics
        )
    }

    fun mapOverlayScreenRectsToBitmap(
        overlayBounds: OverlayBoundsSnapshot,
        bitmapWidth: Int,
        bitmapHeight: Int,
        metrics: ScreenMetricsSnapshot,
        padPx: Int = 2
    ): List<Rect> {
        if (!overlayBounds.isVisible ||
            bitmapWidth <= 0 ||
            bitmapHeight <= 0 ||
            metrics.rawWidthPx <= 0 ||
            metrics.rawHeightPx <= 0
        ) {
            return emptyList()
        }
        val scaleX = bitmapWidth.toFloat() / metrics.rawWidthPx.toFloat()
        val scaleY = bitmapHeight.toFloat() / metrics.rawHeightPx.toFloat()
        return overlayBounds.visibleRectsScreen.mapNotNull { screenRect ->
            val r = Rect(
                ((screenRect.left * scaleX).toInt() - padPx).coerceAtLeast(0),
                ((screenRect.top * scaleY).toInt() - padPx).coerceAtLeast(0),
                ((screenRect.right * scaleX).toInt() + padPx).coerceAtMost(bitmapWidth),
                ((screenRect.bottom * scaleY).toInt() + padPx).coerceAtMost(bitmapHeight)
            )
            if (r.width() > 0 && r.height() > 0) r else null
        }
    }

    fun resolveAnswerTarget(
        solution: MathSolveResult.Success,
        questionBoxInBitmap: Rect?,
        tokens: List<OcrBoxedText>,
        bitmapWidth: Int,
        bitmapHeight: Int,
        metrics: ScreenMetricsSnapshot,
        overlayBounds: OverlayBoundsSnapshot
    ): AnswerMatch? {
        val candidate = AnswerOptionFinder.findBestAnswerOption(
            solution = solution,
            questionBox = questionBoxInBitmap,
            tokens = tokens,
            bitmapWidth = bitmapWidth,
            bitmapHeight = bitmapHeight,
            screenWidth = metrics.rawWidthPx,
            screenHeight = metrics.rawHeightPx,
            overlayScreenRects = overlayBounds.visibleRectsScreen
        ) ?: return null

        // Strictly validate that the resolved screen point lies within physical screen bounds.
        if (!metrics.containsScreenPoint(candidate.screenX, candidate.screenY)) {
            return null
        }
        return candidate
    }
}
