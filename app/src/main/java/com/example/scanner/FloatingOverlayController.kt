package com.example.scanner

import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Build
import android.provider.Settings
import android.text.TextUtils
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.example.MainActivity
import com.example.R
import com.example.math.MathSolveResult
import com.example.math.SubjectCategory
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.roundToInt

internal data class OverlayTouchLogEvent(
    val controlId: String,
    val stage: String,
    val consumed: Boolean,
    val detail: String = ""
)

/**
 * Diagnostic logger for every stage of an overlay control's touch-to-action lifecycle:
 * ACTION_DOWN -> ACTION_UP / ACTION_CANCEL -> CLICK_CALLBACK -> ACTION_STARTED / ACTION_SKIPPED / ERROR.
 */
internal object OverlayTouchDiagnostics {
    private const val TAG = "QuizPilotOverlayTouch"

    @Volatile
    var listener: ((OverlayTouchLogEvent) -> Unit)? = null

    fun record(controlId: String, stage: String, consumed: Boolean, detail: String = "") {
        val event = OverlayTouchLogEvent(controlId, stage, consumed, detail)
        listener?.invoke(event)
        val suffix = if (detail.isNotEmpty()) " detail=$detail" else ""
        if (stage == "ERROR") {
            Log.e(TAG, "[$controlId] stage=$stage consumed=$consumed$suffix")
        } else {
            Log.d(TAG, "[$controlId] stage=$stage consumed=$consumed$suffix")
        }
    }
}

/**
 * Compact, collapsible, freely movable floating overlay built with native Android Views
 * to keep RAM footprint tiny on 2 GB devices.
 *
 * Key reliability improvements:
 * - Uses FLAG_NOT_TOUCH_MODAL | FLAG_NOT_FOCUSABLE | FLAG_LAYOUT_IN_SCREEN so outside touches pass
 *   through cleanly while respecting Android obscured-touch protections.
 * - Eliminates stuck `isTouchInteractionActive` across cancelled gestures, focus changes, hide/show,
 *   and window detachment (fixes the > 2 second interaction freeze).
 * - Never imposes arbitrary wall-clock click lockouts; per-gesture sequence ID prevents only true
 *   duplicate callbacks within the same touch event.
 * - Remembers overlay position & collapsed state in SharedPreferences and clamps to screen bounds
 *   after rotation or density changes.
 * - Matched-width, wrapping, scrollable answer popup with Copy Ans, Copy Exp, Edit Q, Retry, Area,
 *   and Close actions, plus OCR confidence & Permanent/Temporary selection indicators.
 */
internal class FloatingOverlayController(
    private val context: Context,
    private val onScanNow: () -> Unit,
    private val onTogglePause: () -> Unit,
    private val onToggleOnlineOffline: () -> Unit = {},
    private val onToggleAutoSelect: () -> Unit = {},
    private val onQuestionAreaPressed: () -> Unit = {},
    private val onAnswerAreaPressed: () -> Unit = {},
    private val onEditAreaPressed: () -> Unit = {},
    private val onRetryFailed: () -> Unit = {},
    private val onCloseOverlay: () -> Unit,
    private val onDismissPopup: () -> Unit = {}
) {

    private val windowManager = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    internal var rootContainer: LinearLayout? = null
        private set
    internal var layoutParams: WindowManager.LayoutParams? = null
        private set
    internal var drawerContainer: FrameLayout? = null
        private set
    internal var drawerLayoutParams: WindowManager.LayoutParams? = null
        private set
    internal var lastDrawerOpenedRight: Boolean = true
        private set
    private var wasPillVisible: Boolean = false

    private var dragHandleArea: View? = null
    internal var barContainer: LinearLayout? = null
        private set
    private var collapsedBubble: LinearLayout? = null
    private var collapsedDot: View? = null
    private var statusDot: View? = null
    private var statusLabel: TextView? = null
    internal var modeToggleButton: TextView? = null
        private set
    internal var qaButtonView: TextView? = null
        private set
    internal var aaButtonView: TextView? = null
        private set
    internal var scanButtonView: ImageButton? = null
        private set
    internal var pauseButtonView: ImageButton? = null
        private set
    internal var collapseButtonView: ImageButton? = null
        private set
    internal var openButtonView: ImageButton? = null
        private set
    internal var closeButtonView: ImageButton? = null
        private set

    internal var pillContainer: LinearLayout? = null
        private set
    private var pillScrollView: ScrollView? = null
    private var pillBadgeText: TextView? = null
    private var pillExprText: TextView? = null
    private var pillAnswerText: TextView? = null
    private var pillExplanationText: TextView? = null
    private var pillWarningText: TextView? = null
    internal var pillOpenButton: LinearLayout? = null
        private set
    internal var pillCopyButton: TextView? = null
        private set
    internal var pillCopyExpButton: TextView? = null
        private set
    internal var pillEditQButton: TextView? = null
        private set
    internal var pillRetryButton: TextView? = null
        private set
    internal var pillAreaButton: TextView? = null
        private set
    internal var pillAutoSelectButton: TextView? = null
        private set
    internal var pillDismissButton: ImageButton? = null
        private set

    private var currentAnswerForCopy: String? = null
    private var currentExplanationForCopy: String? = null
    private var currentQuestionForEdit: String? = null
    private var hapticsEnabled: Boolean = true
    internal var isCollapsed: Boolean = false
        private set

    @Volatile
    private var touchSequenceId: Long = 0L
    @Volatile
    private var lastTouchDownEventTimeMs: Long = -1L
    @Volatile
    private var lastTouchRawX: Float = Float.NaN
    @Volatile
    private var lastTouchRawY: Float = Float.NaN
    private val lastClickedKeyByControl = HashMap<String, Pair<Long, Long>>()
    private var lastHitboxByControl = HashMap<String, Rect>()

    @Volatile
    internal var isTouchInteractionActive: Boolean = false
        private set
    private var stateRevision: Long = 0L
    private var pendingSnapshot: ScannerUiSnapshot? = null
    private var pendingSnapshotRevision: Long = -1L
    private var lastAppliedSnapshot: ScannerUiSnapshot = ScannerUiSnapshot()
    private var isWindowAttached: Boolean = false

    fun canDrawOverlays(): Boolean = Settings.canDrawOverlays(context)

    fun setHapticsEnabled(enabled: Boolean) {
        hapticsEnabled = enabled
    }

    @SuppressLint("ClickableViewAccessibility")
    fun show(): Boolean {
        if (!canDrawOverlays()) return false
        if (rootContainer != null) return true

        val (container, params) = buildOverlayViewTree()
        val drawerHost = detachPillIntoDrawerHost(container, params)
        val drawerLp = buildDrawerWindowParams(params)
        return try {
            windowManager.addView(container, params)
            rootContainer = container
            layoutParams = params
            if (drawerHost != null) {
                val drawerAdded = runCatching { windowManager.addView(drawerHost, drawerLp); true }.getOrDefault(false)
                if (drawerAdded) {
                    drawerContainer = drawerHost
                    drawerLayoutParams = drawerLp
                } else {
                    reattachPillToContainer(drawerHost, container)
                }
            }
            isWindowAttached = true
            syncDrawerWindow(animateEntry = false)
            publishOverlayBounds()
            OverlayTouchDiagnostics.record("overlay_root", "ATTACHED", consumed = true)
            true
        } catch (e: Exception) {
            if (drawerHost != null && drawerContainer != null) {
                runCatching { windowManager.removeView(drawerHost) }
            }
            drawerContainer = null
            drawerLayoutParams = null
            rootContainer = null
            layoutParams = null
            isWindowAttached = false
            OverlayTouchDiagnostics.record(
                "overlay_root",
                "ERROR",
                consumed = false,
                detail = "addView failed: ${e.message}"
            )
            false
        }
    }

    private fun buildDrawerWindowParams(barParams: WindowManager.LayoutParams): WindowManager.LayoutParams {
        return WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            barParams.type,
            barParams.flags and WindowManager.LayoutParams.FLAG_SECURE.inv(),
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = barParams.x
            y = barParams.y
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                layoutInDisplayCutoutMode = barParams.layoutInDisplayCutoutMode
            }
        }
    }

    private fun detachPillIntoDrawerHost(
        container: LinearLayout,
        barParams: WindowManager.LayoutParams
    ): FrameLayout? {
        val pill = pillContainer ?: return null
        (pill.parent as? ViewGroup)?.removeView(pill)
        val density = context.resources.displayMetrics.density
        val (screenW, _) = getScreenBounds()
        val drawerW = computeSideDrawerWidthPx(screenW, density)
        pill.layoutParams = FrameLayout.LayoutParams(
            drawerW,
            FrameLayout.LayoutParams.WRAP_CONTENT
        )
        return FrameLayout(context).apply {
            visibility = if (pill.visibility == View.VISIBLE && !isCollapsed) View.VISIBLE else View.GONE
            addView(pill)
            addOnLayoutChangeListener { _, _, top, _, bottom, _, _, _, _ ->
                if (visibility == View.VISIBLE && (bottom - top) > 0) {
                    syncDrawerWindow(animateEntry = false)
                    publishOverlayBounds()
                }
            }
        }
    }

    private fun reattachPillToContainer(drawerHost: FrameLayout, container: LinearLayout) {
        val pill = pillContainer ?: return
        drawerHost.removeView(pill)
        val density = context.resources.displayMetrics.density
        val (screenW, _) = getScreenBounds()
        val drawerW = computeSideDrawerWidthPx(screenW, density)
        pill.layoutParams = LinearLayout.LayoutParams(
            drawerW,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply {
            marginStart = (6f * density).roundToInt()
        }
        container.addView(pill)
    }

    /**
     * Ensures the interactive floating bar and side-drawer windows sit strictly ABOVE non-interactive
     * overlay layers (such as the locked selection rectangle indicator) in WindowManager Z-order.
     */
    fun bringToFrontInWindowManager() {
        val root = rootContainer ?: return
        val lp = layoutParams ?: return
        if (!isWindowAttached) return
        val removed = runCatching { windowManager.removeViewImmediate(root); true }.getOrDefault(false)
        if (removed) {
            isWindowAttached = runCatching { windowManager.addView(root, lp); true }.getOrDefault(false)
            val dHost = drawerContainer
            val dLp = drawerLayoutParams
            if (isWindowAttached && dHost != null && dLp != null) {
                runCatching { windowManager.removeViewImmediate(dHost) }
                runCatching { windowManager.addView(dHost, dLp) }
            }
            publishOverlayBounds()
        }
    }

    fun getCurrentWindowPosition(): Pair<Int, Int>? {
        val lp = layoutParams ?: return null
        return lp.x to lp.y
    }

    fun setWindowPosition(x: Int, y: Int, persist: Boolean = true) {
        val root = rootContainer ?: return
        val lp = layoutParams ?: return
        val (maxW, maxH) = getScreenBounds()
        val viewW = getActiveBarWidthPx(root)
        val viewH = getActiveBarHeightPx(root)
        val nx = x.coerceIn(0, (maxW - viewW).coerceAtLeast(0))
        val ny = y.coerceIn(0, (maxH - viewH).coerceAtLeast(0))
        lp.x = nx
        lp.y = ny
        if (isWindowAttached) {
            runCatching { windowManager.updateViewLayout(root, lp) }
        }
        syncDrawerWindow(animateEntry = false)
        if (persist) {
            OverlayPositionStore.savePosition(nx, ny)
        }
        publishOverlayBounds()
    }

    @SuppressLint("ClickableViewAccessibility")
    internal fun buildOverlayViewTree(): Pair<LinearLayout, WindowManager.LayoutParams> {
        OverlayPositionStore.attach(context)
        val savedPrefs = OverlayPositionStore.getCurrent()
        isCollapsed = savedPrefs.isCollapsed

        val density = context.resources.displayMetrics.density
        fun dp(v: Int): Int = (v * density).toInt()
        val (screenW, screenH) = getScreenBounds()
        val sideDrawerWidth = computeSideDrawerWidthPx(screenW, density)
        val maxPopupTextWidth = (sideDrawerWidth - dp(16)).coerceAtLeast(dp(128))

        val overlayWindowType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }

        val initialX = if (savedPrefs.lastX != Int.MIN_VALUE) {
            savedPrefs.lastX.coerceIn(0, (screenW - dp(38)).coerceAtLeast(0))
        } else dp(6)
        val initialY = if (savedPrefs.lastY != Int.MIN_VALUE) {
            savedPrefs.lastY.coerceIn(0, (screenH - dp(80)).coerceAtLeast(0))
        } else dp(76)

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            overlayWindowType,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
            PixelFormat.TRANSLUCENT
        ).apply {
            flags = flags and WindowManager.LayoutParams.FLAG_SECURE.inv()
            gravity = Gravity.TOP or Gravity.START
            x = initialX
            y = initialY
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }

        // HORIZONTAL root ensures that when pillContainer opens as a side drawer in single-container
        // layout mode, it opens strictly beside barContainer without pushing barContainer vertically or horizontally.
        // In real WindowManager mode, show() detaches pillContainer into an independent drawer window.
        val container = DraggableOverlayContainer(context, params).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.TOP or Gravity.START
            addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
                publishOverlayBounds()
            }
        }

        // ---- Collapsed compact bubble (QP + status dot) ----
        val bubble = LinearLayout(context).apply {
            tag = CTRL_COLLAPSE
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            minimumWidth = dp(36)
            minimumHeight = dp(28)
            setPadding(dp(5), dp(3), dp(5), dp(3))
            isClickable = true
            isFocusable = true
            background = createPillRippleDrawable(dp(14).toFloat(), Color.parseColor("#E60F172A")).also {
                (it.findDrawableByLayerId(android.R.id.background) as? GradientDrawable)
                    ?.setStroke(dp(1), Color.parseColor("#804F8BFF"))
            }
            visibility = if (isCollapsed) View.VISIBLE else View.GONE
            setOnClickListener { v ->
                executeControlClick(CTRL_COLLAPSE, v) {
                    setCollapsed(false)
                }
            }
        }
        val cDot = View(context).apply {
            layoutParams = LinearLayout.LayoutParams(dp(5), dp(5)).apply { marginEnd = dp(3) }
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.parseColor("#4F8BFF"))
            }
        }
        collapsedDot = cDot
        bubble.addView(cDot)
        bubble.addView(TextView(context).apply {
            text = "QP"
            setTextColor(Color.parseColor("#EEF2FF"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.5f)
            typeface = Typeface.DEFAULT_BOLD
        })
        collapsedBubble = bubble
        container.addView(bubble)

        // ---- Ultra-compact VERTICAL floating control dock ----
        val barWidthPx = dp(34)
        val bar = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            minimumWidth = dp(36)
            setPadding(dp(1), dp(3), dp(1), dp(3))
            visibility = if (isCollapsed) View.GONE else View.VISIBLE
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(14).toFloat()
                setColor(Color.parseColor("#E80F172A"))
                setStroke(dp(1), Color.parseColor("#554F8BFF"))
            }
            elevation = dp(4).toFloat()
        }
        barContainer = bar

        // Compact Top Drag Handle Cluster (App Icon + Status Dot above fixed-width status label)
        val handleCluster = LinearLayout(context).apply {
            tag = "overlay_drag_handle"
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(1), dp(1), dp(1), dp(1))
            contentDescription = "Drag QuizPilot overlay"
            layoutParams = LinearLayout.LayoutParams(
                barWidthPx,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        val iconDotRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        val iconView = ImageView(context).apply {
            setImageResource(R.drawable.img_mathpilot_icon_1797164440217)
            contentDescription = context.getString(R.string.app_name)
            scaleType = ImageView.ScaleType.CENTER_CROP
            layoutParams = LinearLayout.LayoutParams(dp(10), dp(10)).apply {
                marginEnd = dp(2)
            }
        }
        iconDotRow.addView(iconView)

        val dot = View(context).apply {
            layoutParams = LinearLayout.LayoutParams(dp(4), dp(4))
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.parseColor("#4F8BFF"))
            }
        }
        statusDot = dot
        iconDotRow.addView(dot)
        handleCluster.addView(iconDotRow)

        val statusTxt = TextView(context).apply {
            text = context.getString(R.string.status_ready)
            setTextColor(Color.parseColor("#EEF2FF"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 7f)
            gravity = Gravity.CENTER
            maxLines = 1
            // Fixed width prevents bar resizing/button hitbox drift whenever status text changes
            minWidth = dp(32)
            maxWidth = dp(32)
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(
                dp(32),
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dp(1)
            }
        }
        statusLabel = statusTxt
        handleCluster.addView(statusTxt)
        dragHandleArea = handleCluster
        bar.addView(handleCluster)

        // Compact Online / Offline Toggle Chip
        val modeBtn = createDiagnosticTextView(
            controlId = CTRL_MODE_TOGGLE,
            cornerRadiusPx = dp(7).toFloat(),
            fillColor = Color.parseColor("#34D399")
        ).apply {
            tag = CTRL_MODE_TOGGLE
            text = "Online"
            contentDescription = context.getString(R.string.overlay_mode_toggle_desc)
            setTextColor(Color.parseColor("#0F172A"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 7.5f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            minimumWidth = dp(32)
            minimumHeight = dp(20)
            setPadding(dp(1), dp(1), dp(1), dp(1))
            layoutParams = LinearLayout.LayoutParams(
                barWidthPx,
                dp(20)
            ).apply { topMargin = dp(2) }
            isClickable = true
            isFocusable = true
            setOnClickListener { v ->
                executeControlClick(CTRL_MODE_TOGGLE, v) {
                    onToggleOnlineOffline()
                }
            }
        }
        modeToggleButton = modeBtn
        bar.addView(modeBtn)

        // Compact QA (Question Area) button (Green=Permanent, Red=Temporary; double-press clears QA)
        val qaBtn = createDiagnosticTextView(
            controlId = CTRL_QA_AREA,
            cornerRadiusPx = dp(7).toFloat(),
            fillColor = Color.parseColor("#334155")
        ).apply {
            tag = CTRL_QA_AREA
            text = "QA"
            contentDescription = "Question Area (QA). Tap to draw, double-press to clear."
            setTextColor(Color.parseColor("#EEF2FF"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 7.5f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            minimumWidth = dp(32)
            minimumHeight = dp(20)
            setPadding(dp(1), dp(1), dp(1), dp(1))
            layoutParams = LinearLayout.LayoutParams(
                barWidthPx,
                dp(20)
            ).apply { topMargin = dp(2) }
            isClickable = true
            isFocusable = true
            setOnClickListener { v ->
                executeControlClick(CTRL_QA_AREA, v) {
                    onQuestionAreaPressed()
                }
            }
        }
        qaButtonView = qaBtn
        bar.addView(qaBtn)

        // Compact AA (Answer Area) button (Green=Permanent, Red=Temporary; double-press clears AA)
        val aaBtn = createDiagnosticTextView(
            controlId = CTRL_AA_AREA,
            cornerRadiusPx = dp(7).toFloat(),
            fillColor = Color.parseColor("#334155")
        ).apply {
            tag = CTRL_AA_AREA
            text = "AA"
            contentDescription = "Answer Area (AA). Tap to draw, double-press to clear."
            setTextColor(Color.parseColor("#EEF2FF"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 7.5f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            minimumWidth = dp(32)
            minimumHeight = dp(20)
            setPadding(dp(1), dp(1), dp(1), dp(1))
            layoutParams = LinearLayout.LayoutParams(
                barWidthPx,
                dp(20)
            ).apply { topMargin = dp(2) }
            isClickable = true
            isFocusable = true
            setOnClickListener { v ->
                executeControlClick(CTRL_AA_AREA, v) {
                    onAnswerAreaPressed()
                }
            }
        }
        aaButtonView = aaBtn
        bar.addView(aaBtn)

        // Scan Now
        val scanButton = createIconButton(
            controlId = CTRL_SCAN_NOW,
            resId = android.R.drawable.ic_menu_search,
            contentDesc = context.getString(R.string.scanner_scan_now),
            tintColor = Color.parseColor("#4F8BFF"),
            widthPx = barWidthPx,
            heightPx = dp(23),
            padVerticalPx = dp(4)
        ) { view ->
            executeControlClick(CTRL_SCAN_NOW, view) {
                onScanNow()
            }
        }.apply { tag = CTRL_SCAN_NOW }
        scanButtonView = scanButton
        bar.addView(scanButton)

        // Pause / Resume
        val pauseButton = createIconButton(
            controlId = CTRL_PAUSE_RESUME,
            resId = android.R.drawable.ic_media_pause,
            contentDesc = context.getString(R.string.scanner_pause),
            tintColor = Color.parseColor("#EEF2FF"),
            widthPx = barWidthPx,
            heightPx = dp(23),
            padVerticalPx = dp(4)
        ) { view ->
            executeControlClick(CTRL_PAUSE_RESUME, view) {
                onTogglePause()
            }
        }.apply { tag = CTRL_PAUSE_RESUME }
        pauseButtonView = pauseButton
        bar.addView(pauseButton)

        // Collapse button
        val collapseBtn = createIconButton(
            controlId = CTRL_COLLAPSE,
            resId = android.R.drawable.arrow_up_float,
            contentDesc = "Collapse overlay",
            tintColor = Color.parseColor("#CBD5E1"),
            widthPx = barWidthPx,
            heightPx = dp(19),
            padVerticalPx = dp(4)
        ) { view ->
            executeControlClick(CTRL_COLLAPSE, view) {
                setCollapsed(true)
            }
        }.apply { tag = CTRL_COLLAPSE }
        collapseButtonView = collapseBtn
        bar.addView(collapseBtn)

        // Open QuizPilot
        val openButton = createIconButton(
            controlId = CTRL_OPEN_APP,
            resId = android.R.drawable.ic_menu_view,
            contentDesc = "Open QuizPilot",
            tintColor = Color.parseColor("#8B7BFF"),
            widthPx = barWidthPx,
            heightPx = dp(22),
            padVerticalPx = dp(4)
        ) { view ->
            executeControlClick(CTRL_OPEN_APP, view) {
                openMainApp(openResult = false)
            }
        }.apply { tag = CTRL_OPEN_APP }
        openButtonView = openButton
        bar.addView(openButton)

        // Close Overlay
        val closeButton = createIconButton(
            controlId = CTRL_CLOSE,
            resId = android.R.drawable.ic_menu_close_clear_cancel,
            contentDesc = "Close overlay",
            tintColor = Color.parseColor("#94A3B8"),
            widthPx = barWidthPx,
            heightPx = dp(22),
            padVerticalPx = dp(4)
        ) { view ->
            executeControlClick(CTRL_CLOSE, view) {
                onCloseOverlay()
            }
        }.apply { tag = CTRL_CLOSE }
        closeButtonView = closeButton
        bar.addView(closeButton)

        container.addView(bar)

        // ---- Compact Non-Pushing Side-Drawer Answer Popup ----
        val pill = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            setPadding(dp(5), dp(4), dp(4), dp(4))
            elevation = dp(4).toFloat()
            layoutParams = LinearLayout.LayoutParams(
                sideDrawerWidth,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                marginStart = dp(3)
            }
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(10).toFloat()
                setColor(Color.parseColor("#F5141B2D"))
                setStroke(dp(1), Color.parseColor("#6634D399"))
            }
        }

        // Always-visible header/answer block (badge, expression, full wrapped answer) — never scrolled off or clipped!
        val textCol = createDiagnosticLinearLayout(CTRL_PILL_OPEN).apply {
            tag = CTRL_PILL_OPEN
            orientation = LinearLayout.VERTICAL
            isClickable = true
            isFocusable = true
            minimumHeight = dp(28)
            setPadding(dp(2), dp(1), dp(2), dp(1))
            background = createPillRippleDrawable(dp(6).toFloat(), Color.TRANSPARENT)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
            setOnClickListener { v ->
                executeControlClick(CTRL_PILL_OPEN, v) {
                    openMainApp(openResult = true)
                }
            }
        }

        val badgeTxt = TextView(context).apply {
            setTextColor(Color.parseColor("#CBD5E1"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 7.5f)
            typeface = Typeface.DEFAULT_BOLD
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            maxWidth = maxPopupTextWidth
            visibility = View.GONE
        }
        pillBadgeText = badgeTxt
        textCol.addView(badgeTxt)

        val exprTxt = TextView(context).apply {
            setTextColor(Color.parseColor("#94A3B8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 9f)
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            maxWidth = maxPopupTextWidth
        }
        pillExprText = exprTxt
        textCol.addView(exprTxt)

        val ansTxt = TextView(context).apply {
            setTextColor(Color.parseColor("#34D399"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            typeface = Typeface.DEFAULT_BOLD
            maxLines = Int.MAX_VALUE
            maxWidth = maxPopupTextWidth
        }
        pillAnswerText = ansTxt
        textCol.addView(ansTxt)

        pillOpenButton = textCol
        pill.addView(textCol)

        // Scrollable explanation/warning container capped cleanly for compact drawer footprint
        val scroll = object : ScrollView(context) {
            override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
                if (!canScrollVertically(1) && !canScrollVertically(-1)) {
                    return false
                }
                return super.onInterceptTouchEvent(ev)
            }
        }.apply {
            isVerticalScrollBarEnabled = true
            isFillViewport = false
            isNestedScrollingEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        val detailCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }

        val warnTxt = TextView(context).apply {
            setTextColor(Color.parseColor("#FBBF24"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 8.5f)
            maxLines = Int.MAX_VALUE
            visibility = View.GONE
            setPadding(0, dp(1), 0, 0)
        }
        pillWarningText = warnTxt
        detailCol.addView(warnTxt)

        val expTxt = TextView(context).apply {
            setTextColor(Color.parseColor("#CBD5E1"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 8.5f)
            maxLines = Int.MAX_VALUE
            visibility = View.GONE
            setPadding(0, dp(1), 0, dp(1))
        }
        pillExplanationText = expTxt
        detailCol.addView(expTxt)

        scroll.addView(detailCol)
        pillScrollView = scroll
        pill.addView(scroll)

        // Compact horizontally scrollable action chips with right-pinned 48dp dismiss button
        val actionRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(2) }
        }

        val chipsScroll = HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            layoutParams = LinearLayout.LayoutParams(
                0,
                LinearLayout.LayoutParams.WRAP_CONTENT,
                1f
            )
        }
        val chipsRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val copyBtn = makePopupActionChip(CTRL_PILL_COPY, context.getString(R.string.result_copy), "#4F8BFF") {
            copyCurrentAnswer()
        }
        pillCopyButton = copyBtn
        chipsRow.addView(copyBtn)

        val copyExpBtn = makePopupActionChip(CTRL_PILL_COPY_EXP, "Exp", "#60A5FA") {
            copyCurrentExplanation()
        }.apply { visibility = View.GONE }
        pillCopyExpButton = copyExpBtn
        chipsRow.addView(copyExpBtn)

        val editQBtn = makePopupActionChip(CTRL_PILL_EDIT_Q, "Edit Q", "#A78BFA") {
            openMainApp(openResult = true, editQuery = currentQuestionForEdit)
        }
        pillEditQButton = editQBtn
        chipsRow.addView(editQBtn)

        val retryBtn = makePopupActionChip(CTRL_PILL_RETRY, "Retry", "#FBBF24") {
            onRetryFailed()
        }.apply { visibility = View.GONE }
        pillRetryButton = retryBtn
        chipsRow.addView(retryBtn)

        val areaEditBtn = makePopupActionChip(CTRL_PILL_EDIT_AREA, "Area", "#94A3B8") {
            onEditAreaPressed()
        }
        pillAreaButton = areaEditBtn
        chipsRow.addView(areaEditBtn)

        val autoSelectChip = makePopupActionChip(CTRL_PILL_AUTO_SELECT, "Auto", "#34D399") {
            onToggleAutoSelect()
        }
        pillAutoSelectButton = autoSelectChip
        chipsRow.addView(autoSelectChip)

        chipsScroll.addView(chipsRow)
        actionRow.addView(chipsScroll)

        val dismissPill = createIconButton(
            controlId = CTRL_PILL_DISMISS,
            resId = android.R.drawable.ic_menu_close_clear_cancel,
            contentDesc = "Dismiss result",
            tintColor = Color.parseColor("#94A3B8"),
            widthPx = dp(48),
            heightPx = dp(48),
            padVerticalPx = dp(12)
        ) { view ->
            executeControlClick(CTRL_PILL_DISMISS, view) {
                setPillVisible(visible = false, animateEntry = false)
                onDismissPopup()
            }
        }.apply { tag = CTRL_PILL_DISMISS }
        pillDismissButton = dismissPill
        actionRow.addView(dismissPill)

        pill.addView(actionRow)
        pillContainer = pill
        container.addView(pill)

        rootContainer = container
        layoutParams = params
        wasPillVisible = false
        applyStateNow(lastAppliedSnapshot)
        syncPopupMaxHeight()
        return container to params
    }

    private fun computeSideDrawerWidthPx(screenW: Int, density: Float): Int {
        val reservedForBar = (46f * density).roundToInt()
        val maxAvailable = (screenW - reservedForBar).coerceAtLeast((124f * density).roundToInt())
        return minOf((156f * density).roundToInt(), maxAvailable)
    }

    private fun getActiveBarWidthPx(root: View): Int {
        val active = if (isCollapsed) collapsedBubble else barContainer
        val measured = active?.measuredWidth?.takeIf { it > 0 } ?: active?.width?.takeIf { it > 0 }
        return measured ?: root.width.coerceAtLeast(1)
    }

    private fun getActiveBarHeightPx(root: View): Int {
        val active = if (isCollapsed) collapsedBubble else barContainer
        val measured = active?.measuredHeight?.takeIf { it > 0 } ?: active?.height?.takeIf { it > 0 }
        return measured ?: root.height.coerceAtLeast(1)
    }

    private fun setPillVisible(visible: Boolean, animateEntry: Boolean) {
        val pill = pillContainer ?: return
        val effectiveVisible = visible && !isCollapsed
        val transitioningOpen = effectiveVisible && (!wasPillVisible || pill.visibility != View.VISIBLE)
        pill.visibility = if (effectiveVisible) View.VISIBLE else View.GONE
        wasPillVisible = effectiveVisible
        if (!effectiveVisible) {
            pill.animate().cancel()
            pill.translationX = 0f
            pill.alpha = 1f
        }
        syncDrawerWindow(animateEntry = animateEntry && transitioningOpen)
        publishOverlayBounds()
    }

    internal fun syncDrawerWindow(animateEntry: Boolean) {
        val barLp = layoutParams ?: return
        val pill = pillContainer ?: return
        val dHost = drawerContainer
        val dLp = drawerLayoutParams
        val density = context.resources.displayMetrics.density
        val (screenW, screenH) = getScreenBounds()
        val barW = barContainer?.width?.takeIf { it > 0 }
            ?: barContainer?.measuredWidth?.takeIf { it > 0 }
            ?: (36f * density).roundToInt()
        val drawerW = computeSideDrawerWidthPx(screenW, density)
        val gap = (3f * density).roundToInt()

        val rightSpace = screenW - (barLp.x + barW + gap)
        val leftSpace = barLp.x - gap
        val openOnRight = rightSpace >= drawerW || rightSpace >= leftSpace
        lastDrawerOpenedRight = openOnRight

        val shouldShow = !isCollapsed && pill.visibility == View.VISIBLE
        if (dHost != null && dLp != null) {
            if (!shouldShow) {
                if (dHost.visibility != View.GONE) {
                    dHost.visibility = View.GONE
                    if (isWindowAttached) {
                        runCatching { windowManager.updateViewLayout(dHost, dLp) }
                    }
                }
                return
            }

            val wasHidden = dHost.visibility != View.VISIBLE
            if (wasHidden) {
                dHost.visibility = View.VISIBLE
            }
            val lpPill = pill.layoutParams
            if (lpPill != null && lpPill.width != drawerW) {
                lpPill.width = drawerW
                pill.layoutParams = lpPill
            }
            val drawerH = dHost.height.takeIf { it > 0 }
                ?: dHost.measuredHeight.takeIf { it > 0 }
                ?: pill.measuredHeight.takeIf { it > 0 }
                ?: (140f * density).roundToInt()

            val targetX = if (openOnRight) {
                (barLp.x + barW + gap).coerceIn(0, (screenW - drawerW).coerceAtLeast(0))
            } else {
                (barLp.x - drawerW - gap).coerceIn(0, (screenW - drawerW).coerceAtLeast(0))
            }
            val targetY = barLp.y.coerceIn(0, (screenH - drawerH).coerceAtLeast(0))
            val posChanged = dLp.x != targetX || dLp.y != targetY
            dLp.x = targetX
            dLp.y = targetY
            // Strictly NEVER touch `layoutParams` (barLp) or `rootContainer`: drawer never pushes the bar!
            if (isWindowAttached && (wasHidden || posChanged)) {
                runCatching { windowManager.updateViewLayout(dHost, dLp) }
            }
        }

        if (shouldShow && animateEntry) {
            val startShift = (if (openOnRight) -18f else 18f) * density
            pill.animate().cancel()
            pill.translationX = startShift
            pill.alpha = 0.85f
            pill.animate()
                .translationX(0f)
                .alpha(1f)
                .setDuration(180L)
                .setInterpolator(DecelerateInterpolator())
                .start()
        }
    }

    private fun makePopupActionChip(
        controlId: String,
        label: String,
        textColorHex: String,
        onClick: () -> Unit
    ): TextView {
        val density = context.resources.displayMetrics.density
        fun dp(v: Int): Int = (v * density).toInt()
        return createDiagnosticTextView(
            controlId = controlId,
            cornerRadiusPx = dp(6).toFloat(),
            fillColor = Color.parseColor("#26FFFFFF")
        ).apply {
            tag = controlId
            text = label
            setTextColor(Color.parseColor(textColorHex))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 8.5f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            minimumWidth = dp(30)
            minimumHeight = dp(26)
            setPadding(dp(5), dp(3), dp(5), dp(3))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                dp(26)
            ).apply { marginEnd = dp(2) }
            isClickable = true
            isFocusable = true
            setOnClickListener { v ->
                executeControlClick(controlId, v, onClick)
            }
        }
    }

    private fun syncPopupMaxHeight() {
        val scroll = pillScrollView ?: return
        val density = context.resources.displayMetrics.density
        val (_, screenH) = getScreenBounds()
        val maxH = (screenH * 0.12f).roundToInt().coerceIn((44 * density).toInt(), (84 * density).toInt())
        scroll.post {
            val child = scroll.getChildAt(0)
            if (child != null) {
                child.measure(
                    View.MeasureSpec.makeMeasureSpec(scroll.width.coerceAtLeast(1), View.MeasureSpec.AT_MOST),
                    View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
                )
                val lp = scroll.layoutParams
                val desired = if (child.measuredHeight > maxH) maxH else LinearLayout.LayoutParams.WRAP_CONTENT
                if (lp.height != desired) {
                    lp.height = desired
                    scroll.layoutParams = lp
                }
            }
        }
    }

    fun setCollapsed(collapsed: Boolean) {
        isCollapsed = collapsed
        OverlayPositionStore.saveCollapsed(collapsed)
        barContainer?.visibility = if (collapsed) View.GONE else View.VISIBLE
        collapsedBubble?.visibility = if (collapsed) View.VISIBLE else View.GONE
        if (collapsed) {
            setPillVisible(visible = false, animateEntry = false)
        } else if (!lastAppliedSnapshot.isPopupDismissed &&
            (lastAppliedSnapshot.status == ScannerStatus.RESULT_FOUND ||
                lastAppliedSnapshot.status == ScannerStatus.PAUSED) &&
            lastAppliedSnapshot.latestResult != null
        ) {
            setPillVisible(visible = true, animateEntry = true)
        } else {
            syncDrawerWindow(animateEntry = false)
        }
        clampPositionToScreen()
        publishOverlayBounds()
    }

    fun clampPositionToScreen() {
        val root = rootContainer ?: return
        val lp = layoutParams ?: return
        val (maxW, maxH) = getScreenBounds()
        val viewW = getActiveBarWidthPx(root)
        val viewH = getActiveBarHeightPx(root)
        val nx = lp.x.coerceIn(0, (maxW - viewW).coerceAtLeast(0))
        val ny = lp.y.coerceIn(0, (maxH - viewH).coerceAtLeast(0))
        if (nx != lp.x || ny != lp.y) {
            lp.x = nx
            lp.y = ny
            if (isWindowAttached) {
                runCatching { windowManager.updateViewLayout(root, lp) }
            }
            OverlayPositionStore.savePosition(nx, ny)
        }
        syncDrawerWindow(animateEntry = false)
        publishOverlayBounds()
    }

    /**
     * Resets any lingering gesture flag (e.g. if Android cancelled a touch outside our container).
     */
    fun resetTouchState() {
        isTouchInteractionActive = false
        val deferred = pendingSnapshot
        if (deferred != null && pendingSnapshotRevision == stateRevision) {
            pendingSnapshot = null
            applyStateNow(deferred)
        }
    }

    private fun executeControlClick(controlId: String, view: View, action: () -> Unit) {
        val seq = touchSequenceId
        val downTime = lastTouchDownEventTimeMs
        val prev = lastClickedKeyByControl[controlId]
        // Only suppress a true duplicate callback fired for the exact same gesture down event.
        // Never drop synthetic clicks, accessibility clicks, or new taps whose eventTime differs.
        if (seq > 0L && downTime > 0L && prev != null && prev.first == seq && prev.second == downTime) {
            OverlayTouchDiagnostics.record(
                controlId,
                "ACTION_SKIPPED",
                consumed = false,
                detail = "duplicate_callback_seq=$seq,down=$downTime"
            )
            recordDiagTouch(
                controlId = controlId,
                action = "ACTION_SKIPPED",
                view = view,
                eventReceived = true,
                callbackExecuted = false,
                result = "SKIPPED_DUP",
                detail = "seq=$seq"
            )
            return
        }
        if (seq > 0L && downTime > 0L) {
            lastClickedKeyByControl[controlId] = seq to downTime
        }
        OverlayTouchDiagnostics.record(
            controlId,
            "CLICK_CALLBACK",
            consumed = true,
            detail = "seq=$seq"
        )
        performHaptic(view)
        try {
            action()
            OverlayTouchDiagnostics.record(
                controlId,
                "ACTION_STARTED",
                consumed = true,
                detail = "seq=$seq"
            )
            recordDiagTouch(
                controlId = controlId,
                action = "CLICK_EXECUTED",
                view = view,
                eventReceived = true,
                callbackExecuted = true,
                result = "OK",
                detail = "seq=$seq"
            )
        } catch (e: Exception) {
            OverlayTouchDiagnostics.record(
                controlId,
                "ERROR",
                consumed = true,
                detail = "action failed: ${e.message}"
            )
            recordDiagTouch(
                controlId = controlId,
                action = "ERROR",
                view = view,
                eventReceived = true,
                callbackExecuted = true,
                result = "ERROR",
                detail = e.message.orEmpty()
            )
        }
    }

    private fun recordDiagTouch(
        controlId: String,
        action: String,
        view: View?,
        eventReceived: Boolean,
        callbackExecuted: Boolean,
        result: String,
        localX: Float = Float.NaN,
        localY: Float = Float.NaN,
        rawX: Float = lastTouchRawX,
        rawY: Float = lastTouchRawY,
        detail: String = ""
    ) {
        if (!CoordinateDiagnosticsState.enabled.value) return
        val hitbox = if (view != null) {
            val dHost = drawerContainer
            val dLp = drawerLayoutParams
            val root = rootContainer
            if (dHost != null && dLp != null && isDescendantOf(view, dHost)) {
                computeViewScreenRect(view, dHost, dLp)
            } else if (root != null) {
                computeViewScreenRect(view, root, layoutParams)
            } else null
        } else {
            lastHitboxByControl[controlId]
        }
        if (hitbox != null) {
            lastHitboxByControl[controlId] = hitbox
        }
        CoordinateDiagnosticsState.recordTouchEvent(
            TouchDiagnosticSnapshot(
                controlId = controlId,
                touchAction = action,
                touchScreenX = rawX,
                touchScreenY = rawY,
                touchLocalX = localX,
                touchLocalY = localY,
                buttonHitboxScreen = hitbox,
                eventReceived = eventReceived,
                callbackExecuted = callbackExecuted,
                actionResult = result,
                detail = detail
            )
        )
    }

    private inner class DraggableOverlayContainer(
        ctx: Context,
        private val params: WindowManager.LayoutParams
    ) : LinearLayout(ctx) {
        private val touchSlop = ViewConfiguration.get(ctx).scaledTouchSlop.coerceAtLeast(8)
        private var activePointerId = MotionEvent.INVALID_POINTER_ID
        private var initialX = 0
        private var initialY = 0
        private var initialTouchX = 0f
        private var initialTouchY = 0f
        private var startedOnClickableChild = false
        private var startedControlId: String = "overlay_drag_handle"
        private var isDragging = false

        private var initialPointerOffsetX = 0f
        private var initialPointerOffsetY = 0f

        private fun pointerRawCoords(ev: MotionEvent, pointerIndex: Int): Pair<Float, Float> {
            return if (pointerIndex == 0) {
                ev.rawX to ev.rawY
            } else {
                // Convert non-primary pointer local coordinates to window/screen coordinates safely.
                (params.x + ev.getX(pointerIndex)) to (params.y + ev.getY(pointerIndex))
            }
        }

        override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
            if (ev.actionMasked == MotionEvent.ACTION_DOWN) {
                // Guarantee clean sequence tracking even if a child overrides interception.
                lastTouchDownEventTimeMs = ev.downTime
                lastTouchRawX = ev.rawX
                lastTouchRawY = ev.rawY
            }
            val handled = super.dispatchTouchEvent(ev)
            // Guarantee gesture lock always clears when the terminal event finishes dispatch,
            // even if a child consumed ACTION_DOWN/ACTION_UP/ACTION_CANCEL directly.
            if (ev.actionMasked == MotionEvent.ACTION_UP || ev.actionMasked == MotionEvent.ACTION_CANCEL) {
                if (isTouchInteractionActive) {
                    finishInteraction(flushDeferredImmediately = false)
                }
            }
            return handled
        }

        override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    touchSequenceId++
                    lastTouchDownEventTimeMs = ev.downTime
                    isTouchInteractionActive = true
                    activePointerId = ev.getPointerId(0)
                    initialX = params.x
                    initialY = params.y
                    initialTouchX = ev.rawX
                    initialTouchY = ev.rawY
                    initialPointerOffsetX = ev.getX(0)
                    initialPointerOffsetY = ev.getY(0)
                    lastTouchRawX = ev.rawX
                    lastTouchRawY = ev.rawY
                    val hitChild = findClickableChildAt(this, ev.x, ev.y)
                    startedOnClickableChild = hitChild != null
                    startedControlId = hitChild?.tag?.toString() ?: "overlay_drag_handle"
                    isDragging = false
                }
                MotionEvent.ACTION_MOVE -> {
                    val idx = ev.findPointerIndex(activePointerId)
                    if (idx >= 0) {
                        val (rx, ry) = pointerRawCoords(ev, idx)
                        val dx = abs(rx - initialTouchX)
                        val dy = abs(ry - initialTouchY)
                        val distance = hypot(dx, dy)
                        val threshold = if (startedOnClickableChild) touchSlop * 2.5f else touchSlop.toFloat()
                        if (distance > threshold) {
                            isDragging = true
                            OverlayTouchDiagnostics.record(
                                startedControlId,
                                "ACTION_MOVE_DRAG",
                                consumed = true,
                                detail = "dist=${distance.toInt()} thresh=${threshold.toInt()}"
                            )
                            return true
                        }
                    }
                }
                MotionEvent.ACTION_POINTER_UP -> {
                    val pointerIndex = ev.actionIndex
                    if (ev.getPointerId(pointerIndex) == activePointerId) {
                        val newIndex = if (pointerIndex == 0) 1 else 0
                        if (newIndex < ev.pointerCount) {
                            activePointerId = ev.getPointerId(newIndex)
                            val (nrx, nry) = pointerRawCoords(ev, newIndex)
                            initialX = params.x
                            initialY = params.y
                            initialTouchX = nrx
                            initialTouchY = nry
                            initialPointerOffsetX = ev.getX(newIndex)
                            initialPointerOffsetY = ev.getY(newIndex)
                        }
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (!isDragging) {
                        finishInteraction(flushDeferredImmediately = false)
                    } else {
                        finishInteraction(flushDeferredImmediately = true)
                    }
                }
            }
            return false
        }

        @SuppressLint("ClickableViewAccessibility")
        override fun onTouchEvent(event: MotionEvent): Boolean {
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    isTouchInteractionActive = true
                    activePointerId = event.getPointerId(0)
                    initialX = params.x
                    initialY = params.y
                    initialTouchX = event.rawX
                    initialTouchY = event.rawY
                    initialPointerOffsetX = event.getX(0)
                    initialPointerOffsetY = event.getY(0)
                    lastTouchRawX = event.rawX
                    lastTouchRawY = event.rawY
                    isDragging = false
                    OverlayTouchDiagnostics.record("overlay_drag_handle", "ACTION_DOWN", consumed = true)
                    return true
                }
                MotionEvent.ACTION_MOVE -> {
                    val idx = event.findPointerIndex(activePointerId)
                    if (idx >= 0) {
                        val (rx, ry) = pointerRawCoords(event, idx)
                        val dx = (rx - initialTouchX).toInt()
                        val dy = (ry - initialTouchY).toInt()
                        val distance = hypot(dx.toFloat(), dy.toFloat())
                        val threshold = if (startedOnClickableChild) touchSlop * 2.5f else touchSlop.toFloat()
                        if (!isDragging && distance > threshold) {
                            isDragging = true
                        }
                        if (isDragging) {
                            val (maxW, maxH) = getScreenBounds()
                            val viewW = getActiveBarWidthPx(this)
                            val viewH = getActiveBarHeightPx(this)
                            params.x = (initialX + dx).coerceIn(0, (maxW - viewW).coerceAtLeast(0))
                            params.y = (initialY + dy).coerceIn(0, (maxH - viewH).coerceAtLeast(0))
                            if (isWindowAttached && layoutParams is WindowManager.LayoutParams) {
                                runCatching { windowManager.updateViewLayout(this, params) }
                            }
                            syncDrawerWindow(animateEntry = false)
                            publishOverlayBounds()
                            return true
                        }
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    val wasDragging = isDragging
                    if (wasDragging) {
                        OverlayPositionStore.savePosition(params.x, params.y)
                        syncDrawerWindow(animateEntry = false)
                        publishOverlayBounds()
                    }
                    OverlayTouchDiagnostics.record(
                        "overlay_drag_handle",
                        if (event.actionMasked == MotionEvent.ACTION_UP) "ACTION_UP" else "ACTION_CANCEL",
                        consumed = wasDragging
                    )
                    finishInteraction(flushDeferredImmediately = true)
                    return wasDragging
                }
            }
            return super.onTouchEvent(event)
        }

        override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
            super.onWindowFocusChanged(hasWindowFocus)
            if (!hasWindowFocus && isTouchInteractionActive) {
                finishInteraction(flushDeferredImmediately = true)
            }
        }

        override fun onVisibilityChanged(changedView: View, visibility: Int) {
            super.onVisibilityChanged(changedView, visibility)
            if (visibility != View.VISIBLE && isTouchInteractionActive) {
                finishInteraction(flushDeferredImmediately = false)
            }
        }

        override fun onDetachedFromWindow() {
            isTouchInteractionActive = false
            isDragging = false
            startedOnClickableChild = false
            activePointerId = MotionEvent.INVALID_POINTER_ID
            super.onDetachedFromWindow()
        }

        private fun finishInteraction(flushDeferredImmediately: Boolean) {
            isDragging = false
            startedOnClickableChild = false
            activePointerId = MotionEvent.INVALID_POINTER_ID
            isTouchInteractionActive = false
            val deferred = pendingSnapshot
            val deferredRev = pendingSnapshotRevision
            if (deferred != null) {
                val applyPending = Runnable {
                    if (pendingSnapshot === deferred && pendingSnapshotRevision == stateRevision && deferredRev == stateRevision) {
                        pendingSnapshot = null
                        applyStateNow(deferred)
                    }
                }
                if (flushDeferredImmediately) {
                    applyPending.run()
                } else {
                    // Defer past View.PerformClick posted on ACTION_UP so clicks never lose their target view.
                    post(applyPending)
                }
            }
        }

        private fun findClickableChildAt(group: ViewGroup, localX: Float, localY: Float): View? {
            for (i in group.childCount - 1 downTo 0) {
                val child = group.getChildAt(i)
                if (child.visibility != View.VISIBLE) continue
                val rect = Rect()
                child.getDrawingRect(rect)
                val inside = runCatching {
                    offsetDescendantRectToMyCoords(child, rect)
                    rect.contains(localX.toInt(), localY.toInt())
                }.getOrDefault(false)
                if (!inside) continue
                if (child is ViewGroup) {
                    findClickableChildAt(child, localX, localY)?.let { return it }
                }
                if (child.isClickable && child.isEnabled) {
                    return child
                }
            }
            return null
        }
    }

    private fun isDescendantOf(target: View, ancestor: ViewGroup): Boolean {
        var cur: Any? = target
        while (cur is View) {
            if (cur === ancestor) return true
            cur = cur.parent
        }
        return false
    }

    private fun getScreenBounds(): Pair<Int, Int> {
        return DisplayBoundsProvider.getScreenBounds(context)
    }

    private fun publishOverlayBounds() {
        val root = rootContainer
        if (root == null || root.visibility != View.VISIBLE) {
            CoordinateDiagnosticsState.updateOverlayBounds(OverlayBoundsSnapshot(isVisible = false))
            return
        }
        val visibleRects = getOverlayVisibleRectsOnScreen()
        val unionRect = getOverlayBoundsOnScreen()
        val barRect = barContainer?.takeIf { it.visibility == View.VISIBLE }?.let {
            computeViewScreenRect(it, root, layoutParams)
        }
        CoordinateDiagnosticsState.updateOverlayBounds(
            OverlayBoundsSnapshot(
                rootBoundsScreen = unionRect,
                visibleRectsScreen = visibleRects,
                barBoundsScreen = barRect,
                isCollapsed = isCollapsed,
                isVisible = true
            )
        )
    }

    private fun computeViewScreenRect(target: View, root: View, params: WindowManager.LayoutParams?): Rect? {
        if (target.visibility != View.VISIBLE || target.width <= 0 || target.height <= 0) return null
        val loc = IntArray(2)
        target.getLocationOnScreen(loc)
        // Prefer authoritative WindowManager.LayoutParams when view isn't laid out on screen yet
        // (including legitimate (0,0) dock positions!).
        if ((!target.isAttachedToWindow || (loc[0] == 0 && loc[1] == 0)) && params != null) {
            val offsetRect = Rect()
            target.getDrawingRect(offsetRect)
            if (root is ViewGroup) {
                runCatching { root.offsetDescendantRectToMyCoords(target, offsetRect) }
            }
            val left = params.x + offsetRect.left
            val top = params.y + offsetRect.top
            return Rect(left, top, left + target.width, top + target.height)
        }
        return Rect(loc[0], loc[1], loc[0] + target.width, loc[1] + target.height)
    }

    fun getOverlayVisibleRectsOnScreen(): List<Rect> {
        val root = rootContainer ?: return emptyList()
        if (root.visibility != View.VISIBLE) return emptyList()
        val lp = layoutParams
        val rects = ArrayList<Rect>(2)
        if (isCollapsed) {
            collapsedBubble?.let { b ->
                if (b.visibility == View.VISIBLE) {
                    computeViewScreenRect(b, root, lp)?.let { rects.add(it) }
                }
            }
        } else {
            barContainer?.let { bar ->
                if (bar.visibility == View.VISIBLE) {
                    computeViewScreenRect(bar, root, lp)?.let { rects.add(it) }
                }
            }
            pillContainer?.let { pill ->
                if (pill.visibility == View.VISIBLE) {
                    val drawerHost = drawerContainer
                    val drawerLp = drawerLayoutParams
                    val pillRoot: View = if (drawerHost != null && drawerLp != null && isDescendantOf(pill, drawerHost)) {
                        drawerHost
                    } else {
                        root
                    }
                    val pillParams = if (pillRoot === drawerHost) drawerLp else lp
                    computeViewScreenRect(pill, pillRoot, pillParams)?.let { rects.add(it) }
                }
            }
        }
        if (rects.isEmpty()) {
            computeViewScreenRect(root, root, lp)?.let { rects.add(it) }
        }
        return rects
    }

    fun getOverlayBoundsOnScreen(): Rect? {
        val visible = getOverlayVisibleRectsOnScreen()
        if (visible.isEmpty()) return null
        return Rect(visible.first()).apply {
            for (i in 1 until visible.size) union(visible[i])
        }
    }

    fun getOverlayVisibleRectsInBitmap(
        bitmapWidth: Int,
        bitmapHeight: Int,
        screenWidth: Int,
        screenHeight: Int
    ): List<Rect> {
        if (bitmapWidth <= 0 || bitmapHeight <= 0 || screenWidth <= 0 || screenHeight <= 0) return emptyList()
        val scaleX = bitmapWidth.toFloat() / screenWidth.toFloat()
        val scaleY = bitmapHeight.toFloat() / screenHeight.toFloat()
        val pad = 6
        return getOverlayVisibleRectsOnScreen().mapNotNull { screenRect ->
            val r = Rect(
                ((screenRect.left * scaleX).toInt() - pad).coerceAtLeast(0),
                ((screenRect.top * scaleY).toInt() - pad).coerceAtLeast(0),
                ((screenRect.right * scaleX).toInt() + pad).coerceAtMost(bitmapWidth),
                ((screenRect.bottom * scaleY).toInt() + pad).coerceAtMost(bitmapHeight)
            )
            if (r.width() > 0 && r.height() > 0) r else null
        }
    }

    fun getOverlayBoundsInBitmap(
        bitmapWidth: Int,
        bitmapHeight: Int,
        screenWidth: Int,
        screenHeight: Int
    ): Rect? {
        val rects = getOverlayVisibleRectsInBitmap(bitmapWidth, bitmapHeight, screenWidth, screenHeight)
        if (rects.isEmpty()) return null
        return Rect(rects.first()).apply {
            for (i in 1 until rects.size) union(rects[i])
        }
    }

    fun updateState(snapshot: ScannerUiSnapshot) {
        stateRevision++
        lastAppliedSnapshot = snapshot
        if (isTouchInteractionActive) {
            pendingSnapshot = snapshot
            pendingSnapshotRevision = stateRevision
            return
        }
        pendingSnapshot = null
        applyStateNow(snapshot)
    }

    private fun applyStateNow(snapshot: ScannerUiSnapshot) {
        val label = when (snapshot.status) {
            ScannerStatus.READY -> context.getString(R.string.status_ready)
            ScannerStatus.REQUESTING_PERMISSION -> context.getString(R.string.status_requesting)
            ScannerStatus.SCANNING -> snapshot.lastSelectedAnswer?.let { "Tap: $it" }
                ?: context.getString(R.string.status_scanning)
            ScannerStatus.RECOGNISING -> context.getString(R.string.status_recognising)
            ScannerStatus.SOLVING -> context.getString(R.string.status_solving)
            ScannerStatus.RESULT_FOUND -> if (snapshot.ambiguousCandidates.size >= 2) "Select Q" else context.getString(R.string.status_result_found)
            ScannerStatus.NO_QUESTION_DETECTED -> if (snapshot.statusDetail == SelectionZoneManager.ANSWER_NOT_HERE_MESSAGE) "None" else "No Q"
            ScannerStatus.RECOGNITION_FAILED -> snapshot.lastFailure?.errorType?.let {
                when (it) {
                    com.example.knowledge.QuizErrorType.OFFLINE_SUBJECT_REQUIRES_ONLINE -> "Online req"
                    com.example.knowledge.QuizErrorType.NO_INTERNET -> "No Net"
                    else -> "Error"
                }
            } ?: "Error"
            ScannerStatus.PAUSED -> context.getString(R.string.status_paused)
        }
        if (statusLabel?.text?.toString() != label) {
            statusLabel?.text = label
        }

        val dotColor = when (snapshot.status) {
            ScannerStatus.SCANNING, ScannerStatus.RECOGNISING, ScannerStatus.SOLVING -> "#4F8BFF"
            ScannerStatus.RESULT_FOUND -> "#34D399"
            ScannerStatus.PAUSED -> "#FBBF24"
            ScannerStatus.RECOGNITION_FAILED -> "#F87171"
            else -> "#94A3B8"
        }
        val dotColorInt = Color.parseColor(dotColor)
        (statusDot?.background as? GradientDrawable)?.setColor(dotColorInt)
        (collapsedDot?.background as? GradientDrawable)?.setColor(
            when (snapshot.activeSelectionMode) {
                SelectionMode.PERMANENT -> SelectionOverlayView.COLOR_PERMANENT_GREEN
                SelectionMode.TEMPORARY -> SelectionOverlayView.COLOR_TEMPORARY_RED
                SelectionMode.NONE -> dotColorInt
            }
        )

        // Synchronized Online / Offline toggle button appearance
        modeToggleButton?.let { btn ->
            val (modeText, bgHex, txtHex) = when {
                snapshot.offlineOnlyMode -> Triple("Offline", "#FBBF24", "#0F172A")
                !snapshot.isInternetConnected -> Triple("No Net", "#F87171", "#0F172A")
                else -> Triple("Online", "#34D399", "#0F172A")
            }
            if (btn.text?.toString() != modeText) {
                btn.text = modeText
            }
            btn.setTextColor(Color.parseColor(txtHex))
            updateChipColor(btn.background, Color.parseColor(bgHex))
        }

        // QA (Question Area) & AA (Answer Area) active mode indicators (Green = Permanent, Red = Temporary, Slate = Off)
        val hasDualModes = snapshot.questionSelectionMode != SelectionMode.NONE ||
            snapshot.answerSelectionMode != SelectionMode.NONE
        val qMode = if (hasDualModes) snapshot.questionSelectionMode else snapshot.activeSelectionMode
        val aMode = snapshot.answerSelectionMode
        qaButtonView?.let { btn ->
            val (qaText, bgColor, txtColor) = when (qMode) {
                SelectionMode.PERMANENT -> Triple("Q-P", SelectionOverlayView.COLOR_PERMANENT_GREEN, Color.parseColor("#0F172A"))
                SelectionMode.TEMPORARY -> Triple("Q-T", SelectionOverlayView.COLOR_TEMPORARY_RED, Color.WHITE)
                SelectionMode.NONE -> Triple("QA", Color.parseColor("#334155"), Color.parseColor("#EEF2FF"))
            }
            if (btn.text?.toString() != qaText) {
                btn.text = qaText
            }
            btn.setTextColor(txtColor)
            updateChipColor(btn.background, bgColor)
        }
        aaButtonView?.let { btn ->
            val (aaText, bgColor, txtColor) = when (aMode) {
                SelectionMode.PERMANENT -> Triple("A-P", SelectionOverlayView.COLOR_PERMANENT_GREEN, Color.parseColor("#0F172A"))
                SelectionMode.TEMPORARY -> Triple("A-T", SelectionOverlayView.COLOR_TEMPORARY_RED, Color.WHITE)
                SelectionMode.NONE -> Triple("AA", Color.parseColor("#334155"), Color.parseColor("#EEF2FF"))
            }
            if (btn.text?.toString() != aaText) {
                btn.text = aaText
            }
            btn.setTextColor(txtColor)
            updateChipColor(btn.background, bgColor)
        }

        pauseButtonView?.setImageResource(
            if (snapshot.isPaused) android.R.drawable.ic_media_play
            else android.R.drawable.ic_media_pause
        )
        pauseButtonView?.contentDescription = context.getString(
            if (snapshot.isPaused) R.string.scanner_resume else R.string.scanner_pause
        )

        pillAutoSelectButton?.let { autoBtn ->
            val (labelTxt, colorHex) = when (snapshot.autoSelectStatus) {
                AutoSelectStatus.DISABLED -> "Auto:OFF" to "#94A3B8"
                AutoSelectStatus.NEEDS_PERMISSION -> "Auto:A11y" to "#FBBF24"
                AutoSelectStatus.VERIFIED -> "Auto:OK" to "#34D399"
                AutoSelectStatus.FAILED -> "Auto:Fail" to "#F87171"
                AutoSelectStatus.CANCELLED -> "Auto:Stop" to "#FBBF24"
                AutoSelectStatus.SELECTING, AutoSelectStatus.VERIFYING -> "Auto:..." to "#60A5FA"
                else -> "Auto:ON" to "#34D399"
            }
            if (autoBtn.text?.toString() != labelTxt) {
                autoBtn.text = labelTxt
            }
            autoBtn.setTextColor(Color.parseColor(colorHex))
        }

        if (isCollapsed) return

        val result = snapshot.latestResult
        when {
            snapshot.isPopupDismissed -> {
                setPillVisible(visible = false, animateEntry = false)
            }
            (snapshot.status == ScannerStatus.RESULT_FOUND || snapshot.status == ScannerStatus.PAUSED) &&
                result != null -> showAnswerPill(result, snapshot)
            snapshot.status == ScannerStatus.NO_QUESTION_DETECTED &&
                snapshot.statusDetail == SelectionZoneManager.ANSWER_NOT_HERE_MESSAGE -> {
                currentAnswerForCopy = null
                currentExplanationForCopy = null
                currentQuestionForEdit = null
                pillBadgeText?.text = when (snapshot.activeSelectionMode) {
                    SelectionMode.PERMANENT -> "PERMANENT AREA (GREEN)"
                    SelectionMode.TEMPORARY -> "TEMPORARY AREA (RED)"
                    SelectionMode.NONE -> "SELECTION AREA"
                }
                pillBadgeText?.visibility = View.VISIBLE
                val evalNote = snapshot.lastOcrWarning?.takeIf { it.isNotBlank() }
                pillExprText?.text = evalNote
                    ?: "No matching question or option found inside selected rectangle."
                pillAnswerText?.text = SelectionZoneManager.ANSWER_NOT_HERE_MESSAGE
                pillAnswerText?.setTextColor(Color.parseColor("#F87171"))
                pillExplanationText?.visibility = View.GONE
                pillWarningText?.visibility = View.GONE
                pillCopyButton?.visibility = View.GONE
                pillCopyExpButton?.visibility = View.GONE
                pillRetryButton?.visibility = View.VISIBLE
                setPillVisible(visible = true, animateEntry = true)
                syncPopupMaxHeight()
            }
            snapshot.status == ScannerStatus.RECOGNITION_FAILED && snapshot.lastFailure != null -> {
                currentAnswerForCopy = null
                currentExplanationForCopy = null
                currentQuestionForEdit = snapshot.lastFailure.rawInput
                pillBadgeText?.visibility = View.GONE
                pillExprText?.text = snapshot.lastFailure.errorType?.title ?: "Solve issue"
                pillAnswerText?.text = snapshot.lastFailure.reason
                pillAnswerText?.setTextColor(Color.parseColor("#F87171"))
                pillExplanationText?.visibility = View.GONE
                pillWarningText?.text = snapshot.lastOcrWarning
                pillWarningText?.visibility = if (!snapshot.lastOcrWarning.isNullOrBlank()) View.VISIBLE else View.GONE
                pillCopyButton?.visibility = View.GONE
                pillCopyExpButton?.visibility = View.GONE
                pillRetryButton?.visibility = View.VISIBLE
                setPillVisible(visible = true, animateEntry = true)
                syncPopupMaxHeight()
            }
            result == null ||
                snapshot.status == ScannerStatus.READY ||
                snapshot.status == ScannerStatus.NO_QUESTION_DETECTED -> {
                currentAnswerForCopy = null
                currentExplanationForCopy = null
                currentQuestionForEdit = null
                setPillVisible(visible = false, animateEntry = false)
            }
        }
    }

    private fun updateChipColor(drawable: android.graphics.drawable.Drawable?, color: Int) {
        when (drawable) {
            is GradientDrawable -> drawable.setColor(color)
            is RippleDrawable -> {
                val base = drawable.findDrawableByLayerId(android.R.id.background) as? GradientDrawable
                    ?: (drawable.numberOfLayers.takeIf { it > 0 }?.let { drawable.getDrawable(0) as? GradientDrawable })
                base?.setColor(color)
            }
        }
    }

    private fun showAnswerPill(result: MathSolveResult.Success, snapshot: ScannerUiSnapshot) {
        if (snapshot.isPopupDismissed) {
            setPillVisible(visible = false, animateEntry = false)
            return
        }
        currentAnswerForCopy = result.answer
        val expBody = buildString {
            if (!result.explanation.isNullOrBlank()) append(result.explanation)
            if (result.steps.isNotEmpty()) {
                if (isNotEmpty()) append("\n")
                append(result.steps.joinToString("\n"))
            }
        }.trim()
        currentExplanationForCopy = expBody.ifBlank { null }
        currentQuestionForEdit = result.rawInput.ifBlank { result.interpretedExpression }

        val badgeParts = mutableListOf<String>()
        val hasDualBadge = snapshot.questionSelectionMode != SelectionMode.NONE ||
            snapshot.answerSelectionMode != SelectionMode.NONE
        val qModeBadge = if (hasDualBadge) snapshot.questionSelectionMode else snapshot.activeSelectionMode
        if (qModeBadge != SelectionMode.NONE) {
            badgeParts += if (qModeBadge == SelectionMode.PERMANENT) "Q:P" else "Q:T"
        }
        if (snapshot.answerSelectionMode != SelectionMode.NONE) {
            badgeParts += if (snapshot.answerSelectionMode == SelectionMode.PERMANENT) "A:P" else "A:T"
        }
        snapshot.lastOcrConfidence?.let { conf ->
            badgeParts += "${(conf * 100f).roundToInt()}%"
        }
        badgeParts += when (snapshot.autoSelectStatus) {
            AutoSelectStatus.VERIFIED -> "Auto:OK"
            AutoSelectStatus.AWAITING_VERIFICATION -> "Wait"
            else -> snapshot.autoSelectStatus.label
        }
        pillBadgeText?.text = badgeParts.joinToString(" • ")
        pillBadgeText?.visibility = if (badgeParts.isNotEmpty()) View.VISIBLE else View.GONE

        val subjTag = if (result.subject != SubjectCategory.MATHEMATICS && result.subject != SubjectCategory.AUTO) {
            "[${result.subject.displayName}] "
        } else ""
        pillExprText?.text = "$subjTag${result.interpretedExpression}"
        pillAnswerText?.text = "= ${result.answer}"
        pillAnswerText?.setTextColor(Color.parseColor("#34D399"))

        val compactDrawerExp = buildString {
            if (!result.explanation.isNullOrBlank()) append(result.explanation)
            val conciseSteps = result.steps.filterNot {
                it.startsWith("Interpreted expression:", ignoreCase = true) ||
                    it.startsWith("Interpreted equation:", ignoreCase = true) ||
                    it.startsWith("Result:", ignoreCase = true)
            }
            if (conciseSteps.isNotEmpty()) {
                if (isNotEmpty()) append("\n")
                append(conciseSteps.joinToString("\n"))
            }
        }.trim()

        val autoDiagWarning = snapshot.autoSelectDiagnostic.failureReason
            ?.takeIf {
                snapshot.autoSelectStatus == AutoSelectStatus.FAILED ||
                    snapshot.autoSelectStatus == AutoSelectStatus.CANCELLED ||
                    snapshot.autoSelectStatus == AutoSelectStatus.AWAITING_VERIFICATION
            }
        val combinedWarning = listOfNotNull(
            snapshot.lastOcrWarning?.takeIf { it.isNotBlank() },
            autoDiagWarning
        ).joinToString("\n").takeIf { it.isNotBlank() }

        if (combinedWarning != null) {
            pillWarningText?.text = combinedWarning
            pillWarningText?.visibility = View.VISIBLE
        } else {
            pillWarningText?.visibility = View.GONE
        }

        if (compactDrawerExp.isNotBlank()) {
            pillExplanationText?.text = compactDrawerExp
            pillExplanationText?.visibility = View.VISIBLE
            pillCopyExpButton?.visibility = if (expBody.isNotBlank()) View.VISIBLE else View.GONE
        } else {
            pillExplanationText?.visibility = View.GONE
            pillCopyExpButton?.visibility = if (expBody.isNotBlank()) View.VISIBLE else View.GONE
        }
        pillCopyButton?.visibility = View.VISIBLE
        pillRetryButton?.visibility = if (snapshot.needsQuestionConfirmation ||
            snapshot.autoSelectStatus == AutoSelectStatus.FAILED
        ) View.VISIBLE else View.GONE
        setPillVisible(visible = true, animateEntry = true)
        syncPopupMaxHeight()
    }

    private fun copyCurrentAnswer() {
        val text = currentAnswerForCopy?.takeIf { it.isNotBlank() } ?: run {
            OverlayTouchDiagnostics.record(CTRL_PILL_COPY, "ACTION_SKIPPED", consumed = true, detail = "empty_answer")
            return
        }
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("QuizPilot Answer", text))
        Toast.makeText(context, context.getString(R.string.result_copied), Toast.LENGTH_SHORT).show()
    }

    private fun copyCurrentExplanation() {
        val text = currentExplanationForCopy?.takeIf { it.isNotBlank() } ?: return
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("QuizPilot Explanation", text))
        Toast.makeText(context, "Explanation copied", Toast.LENGTH_SHORT).show()
    }

    private fun openMainApp(openResult: Boolean = false, editQuery: String? = null) {
        val intent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                Intent.FLAG_ACTIVITY_SINGLE_TOP or
                Intent.FLAG_ACTIVITY_REORDER_TO_FRONT
            putExtra(EXTRA_OPEN_RESULT, openResult)
            if (!editQuery.isNullOrBlank()) {
                putExtra(EXTRA_EDIT_QUERY, editQuery)
            }
        }
        runCatching {
            context.startActivity(intent)
        }.onFailure { e ->
            OverlayTouchDiagnostics.record(
                if (openResult) CTRL_PILL_OPEN else CTRL_OPEN_APP,
                "ERROR",
                consumed = true,
                detail = "startActivity failed: ${e.message}"
            )
        }
    }

    fun hide() {
        val view = rootContainer
        if (view != null) {
            runCatching { windowManager.removeView(view) }
        }
        val drawerHost = drawerContainer
        if (drawerHost != null) {
            runCatching { windowManager.removeView(drawerHost) }
        }
        isWindowAttached = false
        wasPillVisible = false
        isTouchInteractionActive = false
        touchSequenceId = 0L
        lastTouchDownEventTimeMs = -1L
        lastClickedKeyByControl.clear()
        lastHitboxByControl.clear()
        pendingSnapshot = null
        rootContainer = null
        layoutParams = null
        drawerContainer = null
        drawerLayoutParams = null
        CoordinateDiagnosticsState.updateOverlayBounds(OverlayBoundsSnapshot(isVisible = false))
        dragHandleArea = null
        barContainer = null
        collapsedBubble = null
        collapsedDot = null
        statusDot = null
        statusLabel = null
        modeToggleButton = null
        qaButtonView = null
        aaButtonView = null
        scanButtonView = null
        pauseButtonView = null
        collapseButtonView = null
        openButtonView = null
        closeButtonView = null
        pillContainer = null
        pillScrollView = null
        pillBadgeText = null
        pillExprText = null
        pillAnswerText = null
        pillExplanationText = null
        pillWarningText = null
        pillOpenButton = null
        pillCopyButton = null
        pillCopyExpButton = null
        pillEditQButton = null
        pillRetryButton = null
        pillAreaButton = null
        pillAutoSelectButton = null
        pillDismissButton = null
    }

    private fun createIconButton(
        controlId: String,
        resId: Int,
        contentDesc: String,
        tintColor: Int,
        widthPx: Int,
        heightPx: Int,
        padVerticalPx: Int,
        onClick: (View) -> Unit
    ): ImageButton {
        return object : ImageButton(context) {
            override fun dispatchTouchEvent(event: MotionEvent): Boolean {
                val handled = super.dispatchTouchEvent(event)
                logControlMotionEvent(controlId, event, handled)
                return handled
            }
        }.apply {
            setImageResource(resId)
            setColorFilter(tintColor)
            background = createPillRippleDrawable((widthPx / 2f), Color.TRANSPARENT)
            contentDescription = contentDesc
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            setPadding(widthPx / 6, padVerticalPx, widthPx / 6, padVerticalPx)
            layoutParams = LinearLayout.LayoutParams(widthPx, heightPx)
            setOnClickListener(onClick)
        }
    }

    private fun createDiagnosticTextView(
        controlId: String,
        cornerRadiusPx: Float,
        fillColor: Int
    ): TextView {
        return object : TextView(context) {
            override fun dispatchTouchEvent(event: MotionEvent): Boolean {
                val handled = super.dispatchTouchEvent(event)
                logControlMotionEvent(controlId, event, handled)
                return handled
            }
        }.apply {
            background = createPillRippleDrawable(cornerRadiusPx, fillColor)
        }
    }

    private fun createDiagnosticLinearLayout(controlId: String): LinearLayout {
        return object : LinearLayout(context) {
            override fun dispatchTouchEvent(event: MotionEvent): Boolean {
                val handled = super.dispatchTouchEvent(event)
                logControlMotionEvent(controlId, event, handled)
                return handled
            }
        }
    }

    private fun createPillRippleDrawable(cornerRadiusPx: Float, fillColor: Int): RippleDrawable {
        val content = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = cornerRadiusPx
            setColor(fillColor)
        }
        val mask = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = cornerRadiusPx
            setColor(Color.WHITE)
        }
        return RippleDrawable(
            ColorStateList.valueOf(Color.parseColor("#4DFFFFFF")),
            content,
            mask
        )
    }

    private fun logControlMotionEvent(controlId: String, event: MotionEvent, consumed: Boolean) {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                val actionStr = MotionEvent.actionToString(event.actionMasked)
                OverlayTouchDiagnostics.record(
                    controlId = controlId,
                    stage = actionStr,
                    consumed = consumed,
                    detail = "x=${event.x.toInt()},y=${event.y.toInt()}"
                )
                val targetView = findControlViewById(controlId)
                recordDiagTouch(
                    controlId = controlId,
                    action = actionStr,
                    view = targetView,
                    eventReceived = true,
                    callbackExecuted = false,
                    result = if (consumed) "CONSUMED" else "UNCONSUMED",
                    localX = event.x,
                    localY = event.y,
                    rawX = event.rawX,
                    rawY = event.rawY
                )
            }
        }
    }

    private fun findControlViewById(controlId: String): View? = when (controlId) {
        CTRL_MODE_TOGGLE -> modeToggleButton
        CTRL_QA_AREA -> qaButtonView
        CTRL_AA_AREA -> aaButtonView
        CTRL_SCAN_NOW -> scanButtonView
        CTRL_PAUSE_RESUME -> pauseButtonView
        CTRL_COLLAPSE -> if (isCollapsed) collapsedBubble else collapseButtonView
        CTRL_OPEN_APP -> openButtonView
        CTRL_CLOSE -> closeButtonView
        CTRL_PILL_OPEN -> pillOpenButton
        CTRL_PILL_COPY -> pillCopyButton
        CTRL_PILL_COPY_EXP -> pillCopyExpButton
        CTRL_PILL_EDIT_Q -> pillEditQButton
        CTRL_PILL_RETRY -> pillRetryButton
        CTRL_PILL_EDIT_AREA -> pillAreaButton
        CTRL_PILL_AUTO_SELECT -> pillAutoSelectButton
        CTRL_PILL_DISMISS -> pillDismissButton
        else -> null
    }

    private fun performHaptic(view: View) {
        if (hapticsEnabled) {
            view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
        }
    }

    companion object {
        const val EXTRA_OPEN_RESULT = "extra_open_result"
        const val EXTRA_EDIT_QUERY = "extra_edit_query"
        const val CTRL_MODE_TOGGLE = "overlay_mode_toggle"
        const val CTRL_QA_AREA = "overlay_qa_area"
        const val CTRL_AA_AREA = "overlay_aa_area"
        const val CTRL_SCAN_NOW = "overlay_scan_now"
        const val CTRL_PAUSE_RESUME = "overlay_pause_resume"
        const val CTRL_COLLAPSE = "overlay_collapse"
        const val CTRL_OPEN_APP = "overlay_open_app"
        const val CTRL_CLOSE = "overlay_close"
        const val CTRL_PILL_OPEN = "overlay_pill_open"
        const val CTRL_PILL_COPY = "overlay_pill_copy"
        const val CTRL_PILL_COPY_EXP = "overlay_pill_copy_exp"
        const val CTRL_PILL_EDIT_Q = "overlay_pill_edit_q"
        const val CTRL_PILL_RETRY = "overlay_pill_retry"
        const val CTRL_PILL_EDIT_AREA = "overlay_pill_edit_area"
        const val CTRL_PILL_AUTO_SELECT = "overlay_pill_auto_select"
        const val CTRL_PILL_DISMISS = "overlay_pill_dismiss"
    }
}
