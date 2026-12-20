package com.example.scanner

import android.content.Context
import android.graphics.Rect
import android.graphics.RectF
import android.os.Build
import android.util.DisplayMetrics
import android.view.WindowManager
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Authoritative physical screen and capture surface metrics shared explicitly between
 * [FloatingOverlayController] (OverlayController), [SelectionController], and
 * [ScreenAnalysisController].
 *
 * Always derived from the real display bounds (`maximumWindowMetrics` on API 30+,
 * `getRealMetrics` on API 25-29) so overlay, selection, OCR, and Accessibility tap
 * validation share one consistent screen coordinate space.
 */
data class ScreenMetricsSnapshot(
    val rawWidthPx: Int = 1,
    val rawHeightPx: Int = 1,
    val captureWidthPx: Int = 1,
    val captureHeightPx: Int = 1,
    val density: Float = 1f,
    val densityDpi: Int = DisplayMetrics.DENSITY_MEDIUM
) {
    fun containsScreenPoint(x: Float, y: Float): Boolean {
        if (!x.isFinite() || !y.isFinite()) return false
        return x >= 0f && y >= 0f && x < rawWidthPx.toFloat() && y < rawHeightPx.toFloat()
    }
}

/**
 * Immutable snapshot of the floating overlay's own screen bounds.
 * Completely independent from [SelectionBoundsSnapshot].
 */
data class OverlayBoundsSnapshot(
    val rootBoundsScreen: Rect? = null,
    val visibleRectsScreen: List<Rect> = emptyList(),
    val barBoundsScreen: Rect? = null,
    val isCollapsed: Boolean = false,
    val isVisible: Boolean = false,
    val updatedAtMillis: Long = System.currentTimeMillis()
)

/**
 * Immutable snapshot of the OCR selection rectangle's own normalized and screen bounds.
 * Completely independent from [OverlayBoundsSnapshot].
 */
data class SelectionBoundsSnapshot(
    val mode: SelectionMode = SelectionMode.NONE,
    val normalizedRect: RectF? = null,
    val screenRect: Rect? = null,
    val isDrawMode: Boolean = false,
    val isEditMode: Boolean = false,
    val updatedAtMillis: Long = System.currentTimeMillis()
) {
    val isActive: Boolean get() = mode != SelectionMode.NONE && normalizedRect != null
}

/**
 * Snapshot of the most recent overlay touch-to-action trace for the optional
 * visual Coordinate Diagnostics Mode.
 */
data class TouchDiagnosticSnapshot(
    val controlId: String = "",
    val touchAction: String = "",
    val touchScreenX: Float = Float.NaN,
    val touchScreenY: Float = Float.NaN,
    val touchLocalX: Float = Float.NaN,
    val touchLocalY: Float = Float.NaN,
    val buttonHitboxScreen: Rect? = null,
    val eventReceived: Boolean = false,
    val callbackExecuted: Boolean = false,
    val actionResult: String = "",
    val detail: String = "",
    val timestampMillis: Long = System.currentTimeMillis()
)

/**
 * Live state snapshot rendered by the optional non-interactive Coordinate Diagnostics overlay.
 */
data class CoordinateDiagnosticsData(
    val enabled: Boolean = false,
    val screenMetrics: ScreenMetricsSnapshot = ScreenMetricsSnapshot(),
    val overlayBounds: OverlayBoundsSnapshot = OverlayBoundsSnapshot(),
    val selectionBounds: SelectionBoundsSnapshot = SelectionBoundsSnapshot(),
    val lastTouch: TouchDiagnosticSnapshot = TouchDiagnosticSnapshot()
) {
    /**
     * Returns true when both rectangles exist and do not overlap at all, making it visually
     * obvious when the overlay is placed completely outside the selected OCR rectangle.
     */
    fun isOverlayOutsideSelection(): Boolean {
        val ov = overlayBounds.rootBoundsScreen ?: return false
        val sel = selectionBounds.screenRect ?: return false
        return !Rect.intersects(ov, sel)
    }

    fun relationshipLabel(): String {
        val ov = overlayBounds.rootBoundsScreen
        val sel = selectionBounds.screenRect
        return when {
            ov == null && sel == null -> "NO RECT"
            ov != null && sel == null -> "OVERLAY ONLY"
            ov == null && sel != null -> "SELECTION ONLY"
            ov != null && sel != null && !Rect.intersects(ov, sel) -> "SEPARATE (OK)"
            ov != null && sel != null && sel.contains(ov) -> "INSIDE SEL"
            else -> "OVERLAP"
        }
    }
}

/**
 * Centralized state holder for the optional Coordinate Diagnostics Mode.
 * Disabled by default so normal interaction and low-RAM performance are unaffected.
 */
object CoordinateDiagnosticsState {

    private val _enabled = MutableStateFlow(false)
    val enabled: StateFlow<Boolean> = _enabled.asStateFlow()

    private val _state = MutableStateFlow(CoordinateDiagnosticsData())
    val state: StateFlow<CoordinateDiagnosticsData> = _state.asStateFlow()

    fun setEnabled(enabled: Boolean) {
        _enabled.value = enabled
        _state.value = _state.value.copy(enabled = enabled)
    }

    fun updateScreenMetrics(metrics: ScreenMetricsSnapshot) {
        val current = _state.value
        if (current.screenMetrics == metrics) return
        _state.value = current.copy(screenMetrics = metrics)
    }

    fun updateOverlayBounds(bounds: OverlayBoundsSnapshot) {
        val current = _state.value
        _state.value = current.copy(
            overlayBounds = bounds.copy(
                rootBoundsScreen = bounds.rootBoundsScreen?.let { Rect(it) },
                visibleRectsScreen = bounds.visibleRectsScreen.map { Rect(it) },
                barBoundsScreen = bounds.barBoundsScreen?.let { Rect(it) }
            )
        )
    }

    fun updateSelectionBounds(bounds: SelectionBoundsSnapshot) {
        val current = _state.value
        _state.value = current.copy(
            selectionBounds = bounds.copy(
                normalizedRect = bounds.normalizedRect?.let { RectF(it) },
                screenRect = bounds.screenRect?.let { Rect(it) }
            )
        )
    }

    fun recordTouchEvent(snapshot: TouchDiagnosticSnapshot) {
        val current = _state.value
        _state.value = current.copy(
            lastTouch = snapshot.copy(
                buttonHitboxScreen = snapshot.buttonHitboxScreen?.let { Rect(it) }
            )
        )
    }

    fun resetForTest() {
        _enabled.value = false
        _state.value = CoordinateDiagnosticsData()
    }
}

/**
 * Shared helper returning authoritative full-screen physical bounds across all Android versions
 * (API 25–36+), matching MediaProjection capture space and Accessibility gesture space.
 */
object DisplayBoundsProvider {

    fun getScreenBounds(context: Context): Pair<Int, Int> {
        val metrics = getScreenMetrics(context)
        return metrics.rawWidthPx to metrics.rawHeightPx
    }

    fun getScreenMetrics(
        context: Context,
        captureWidthPx: Int? = null,
        captureHeightPx: Int? = null
    ): ScreenMetricsSnapshot {
        val wm = context.getSystemService(Context.WINDOW_SERVICE) as? WindowManager
        val resDm = context.resources.displayMetrics
        var rawW = resDm.widthPixels.coerceAtLeast(1)
        var rawH = resDm.heightPixels.coerceAtLeast(1)
        var density = resDm.density.takeIf { it > 0f } ?: 1f
        var densityDpi = resDm.densityDpi.takeIf { it > 0 } ?: DisplayMetrics.DENSITY_MEDIUM

        if (wm != null) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val b = runCatching { wm.maximumWindowMetrics.bounds }.getOrNull()
                if (b != null && b.width() > 0 && b.height() > 0) {
                    rawW = b.width()
                    rawH = b.height()
                }
            } else {
                val realDm = DisplayMetrics()
                val ok = runCatching {
                    @Suppress("DEPRECATION")
                    wm.defaultDisplay?.getRealMetrics(realDm)
                    realDm.widthPixels > 0 && realDm.heightPixels > 0
                }.getOrDefault(false)
                if (ok) {
                    rawW = realDm.widthPixels
                    rawH = realDm.heightPixels
                    if (realDm.density > 0f) density = realDm.density
                    if (realDm.densityDpi > 0) densityDpi = realDm.densityDpi
                }
            }
        }

        val capW = (captureWidthPx ?: rawW).coerceAtLeast(1)
        val capH = (captureHeightPx ?: rawH).coerceAtLeast(1)
        val snapshot = ScreenMetricsSnapshot(
            rawWidthPx = rawW,
            rawHeightPx = rawH,
            captureWidthPx = capW,
            captureHeightPx = capH,
            density = density,
            densityDpi = densityDpi
        )
        CoordinateDiagnosticsState.updateScreenMetrics(snapshot)
        return snapshot
    }
}

/**
 * Pure, orientation- and density-aware coordinate conversions between:
 * - Capture bitmap coordinates ([bitmapWidth] x [bitmapHeight])
 * - Physical screen coordinates ([ScreenMetricsSnapshot.rawWidthPx] x [ScreenMetricsSnapshot.rawHeightPx])
 * - Target window coordinates (relative to [windowBoundsScreen])
 * - Density-independent coordinates (`dp` using [ScreenMetricsSnapshot.density])
 *
 * Overlay bounds are never used as an origin or reference frame for any of these conversions.
 */
object CoordinateConverter {

    fun isOrientationCompatible(
        bitmapWidth: Int,
        bitmapHeight: Int,
        metrics: ScreenMetricsSnapshot,
        tolerance: Float = 0.18f
    ): Boolean {
        if (bitmapWidth <= 0 || bitmapHeight <= 0 || metrics.rawWidthPx <= 0 || metrics.rawHeightPx <= 0) {
            return false
        }
        val bitmapLandscape = bitmapWidth > bitmapHeight
        val screenLandscape = metrics.rawWidthPx > metrics.rawHeightPx
        if (bitmapWidth != bitmapHeight && metrics.rawWidthPx != metrics.rawHeightPx && bitmapLandscape != screenLandscape) {
            return false
        }
        val bmpAspect = bitmapWidth.toFloat() / bitmapHeight.toFloat()
        val scrAspect = metrics.rawWidthPx.toFloat() / metrics.rawHeightPx.toFloat()
        return kotlin.math.abs(bmpAspect - scrAspect) <= tolerance
    }

    fun bitmapRectToScreenRect(
        bitmapRect: Rect?,
        bitmapWidth: Int,
        bitmapHeight: Int,
        metrics: ScreenMetricsSnapshot
    ): Rect? {
        val box = bitmapRect ?: return null
        if (!isOrientationCompatible(bitmapWidth, bitmapHeight, metrics)) return null
        val sx = metrics.rawWidthPx.toFloat() / bitmapWidth.toFloat()
        val sy = metrics.rawHeightPx.toFloat() / bitmapHeight.toFloat()
        val left = (box.left * sx).toInt().coerceIn(0, metrics.rawWidthPx)
        val top = (box.top * sy).toInt().coerceIn(0, metrics.rawHeightPx)
        val right = (box.right * sx).toInt().coerceIn(0, metrics.rawWidthPx)
        val bottom = (box.bottom * sy).toInt().coerceIn(0, metrics.rawHeightPx)
        return if (right > left && bottom > top) Rect(left, top, right, bottom) else null
    }

    fun bitmapPointToScreenPoint(
        bitmapX: Float,
        bitmapY: Float,
        bitmapWidth: Int,
        bitmapHeight: Int,
        metrics: ScreenMetricsSnapshot
    ): Pair<Float, Float>? {
        if (!bitmapX.isFinite() || !bitmapY.isFinite()) return null
        if (!isOrientationCompatible(bitmapWidth, bitmapHeight, metrics)) return null
        val sx = metrics.rawWidthPx.toFloat() / bitmapWidth.toFloat()
        val sy = metrics.rawHeightPx.toFloat() / bitmapHeight.toFloat()
        val screenX = (bitmapX * sx).coerceIn(0f, (metrics.rawWidthPx - 1).coerceAtLeast(0).toFloat())
        val screenY = (bitmapY * sy).coerceIn(0f, (metrics.rawHeightPx - 1).coerceAtLeast(0).toFloat())
        return screenX to screenY
    }

    fun screenRectToWindowRect(screenRect: Rect, windowBoundsScreen: Rect?): Rect {
        val win = windowBoundsScreen ?: return Rect(screenRect)
        return Rect(
            screenRect.left - win.left,
            screenRect.top - win.top,
            screenRect.right - win.left,
            screenRect.bottom - win.top
        )
    }

    fun windowRectToScreenRect(windowRect: Rect, windowBoundsScreen: Rect?): Rect {
        val win = windowBoundsScreen ?: return Rect(windowRect)
        return Rect(
            windowRect.left + win.left,
            windowRect.top + win.top,
            windowRect.right + win.left,
            windowRect.bottom + win.top
        )
    }

    fun screenPointToWindowPoint(screenX: Float, screenY: Float, windowBoundsScreen: Rect?): Pair<Float, Float> {
        val win = windowBoundsScreen ?: return screenX to screenY
        return (screenX - win.left.toFloat()) to (screenY - win.top.toFloat())
    }

    fun screenPxToDp(px: Float, density: Float): Float {
        val d = density.takeIf { it.isFinite() && it > 0f } ?: 1f
        return px / d
    }

    fun dpToScreenPx(dp: Float, density: Float): Float {
        val d = density.takeIf { it.isFinite() && it > 0f } ?: 1f
        return dp * d
    }

    fun screenPointToDpPoint(screenX: Float, screenY: Float, metrics: ScreenMetricsSnapshot): Pair<Float, Float> {
        return screenPxToDp(screenX, metrics.density) to screenPxToDp(screenY, metrics.density)
    }

    fun screenRectToDpRect(screenRect: Rect, metrics: ScreenMetricsSnapshot): RectF {
        val d = metrics.density.takeIf { it.isFinite() && it > 0f } ?: 1f
        return RectF(
            screenRect.left / d,
            screenRect.top / d,
            screenRect.right / d,
            screenRect.bottom / d
        )
    }
}

enum class AutoSelectStatus(val label: String) {
    DISABLED("Off"),
    NEEDS_PERMISSION("Needs A11y"),
    READY("Ready"),
    AWAITING_VERIFICATION("Waiting Verification"),
    SELECTING("Selecting"),
    VERIFYING("Verifying"),
    VERIFIED("Verified"),
    CANCELLED("Cancelled"),
    FAILED("Failed")
}

data class AnswerSelectionDiagnostic(
    val status: AutoSelectStatus = AutoSelectStatus.READY,
    val questionFingerprint: String = "",
    val answerText: String = "",
    val targetScreenCoords: String = "",
    val targetWindowCoords: String = "",
    val targetDpCoords: String = "",
    val targetScreenX: Float = Float.NaN,
    val targetScreenY: Float = Float.NaN,
    val targetScreenBounds: Rect? = null,
    val targetPackageName: String? = null,
    val attemptCount: Int = 0,
    val attemptResult: String = "NOT_ATTEMPTED",
    val verificationResult: String = "NOT_VERIFIED",
    val failureReason: String? = null,
    val timestampMillis: Long = System.currentTimeMillis()
)

