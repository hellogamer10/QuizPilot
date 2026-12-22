package com.example.scanner

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Full-screen helper overlay for drawing, previewing, and editing ONE full rectangular OCR selection zone.
 *
 * - Locked indicator mode: non-touchable; renders crisp L-shaped corner brackets:
 *   - GREEN (#22C55E) for Permanent mode
 *   - RED (#EF4444) for Temporary mode
 * - Draw mode: user drags a single continuous rectangle, then taps Permanent (Green) or Temporary (Red).
 * - Edit mode: user drags the interior to move or any corner handle to resize the existing rectangle.
 */
class SelectionOverlayView(
    context: Context,
    private val onModeChosen: (role: SelectionAreaRole, rect: RectF, screenW: Int, screenH: Int, mode: SelectionMode) -> Unit,
    private val onEditSaved: (role: SelectionAreaRole, rect: RectF, screenW: Int, screenH: Int) -> Unit,
    private val onCancelled: () -> Unit
) : FrameLayout(context) {

    private enum class DragHandle {
        NONE, DRAW_NEW, MOVE_BODY, TOP_LEFT, TOP_RIGHT, BOTTOM_LEFT, BOTTOM_RIGHT
    }

    private var interactive: Boolean = false
    private var editingExisting: Boolean = false
    private var targetRole: SelectionAreaRole = SelectionAreaRole.QUESTION
    private var questionZone: SelectionZone? = null
    private var answerZone: SelectionZone? = null
    private val workingRect = RectF()
    private var hasWorkingRect = false
    private var dragHandle = DragHandle.NONE
    private var anchorX = 0f
    private var anchorY = 0f
    private var lastMoveX = 0f
    private var lastMoveY = 0f
    private var diagnosticsData: CoordinateDiagnosticsData? = null

    private val density = context.resources.displayMetrics.density
    private fun dp(v: Float): Float = v * density
    private fun dpInt(v: Float): Int = (v * density).toInt()

    private val scrimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(65, 10, 14, 24)
        style = Paint.Style.FILL
    }
    private val dimBoxPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(18, 255, 255, 255)
        style = Paint.Style.FILL
    }
    private val outlinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(2f)
    }
    private val dashedOutlinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(2f)
        pathEffect = DashPathEffect(floatArrayOf(dp(8f), dp(5f)), 0f)
    }
    private val cornerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(4.5f)
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val handleFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.WHITE
    }
    private val badgeBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val badgeTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = dp(10.5f)
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
    }
    private val diagOverlayOutlinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#38BDF8")
        style = Paint.Style.STROKE
        strokeWidth = dp(2f)
        pathEffect = DashPathEffect(floatArrayOf(dp(6f), dp(4f)), 0f)
    }
    private val diagHitboxPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#F59E0B")
        style = Paint.Style.STROKE
        strokeWidth = dp(2f)
    }
    private val diagTouchPointPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#F43F5E")
        style = Paint.Style.FILL
    }
    private val diagPanelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(220, 15, 23, 42)
        style = Paint.Style.FILL
    }
    private val diagTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#E2E8F0")
        textSize = dp(9.5f)
        typeface = Typeface.MONOSPACE
    }
    private val diagAccentTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#34D399")
        textSize = dp(10f)
        typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
    }

    private val drawSurface: View
    private val actionBar: LinearLayout
    private val hintLabel: TextView
    private val btnPermanent: TextView
    private val btnTemporary: TextView
    private val btnSaveEdit: TextView
    private val btnRedraw: TextView
    private val btnCancel: TextView

    init {
        setWillNotDraw(true)
        isClickable = false
        isFocusable = false

        drawSurface = object : View(context) {
            override fun onDraw(canvas: Canvas) {
                super.onDraw(canvas)
                renderRectangle(canvas, width, height)
                renderDiagnosticsOverlay(canvas, width, height)
            }
        }
        addView(drawSurface, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))

        hintLabel = TextView(context).apply {
            text = roleDrawHint(targetRole)
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dpInt(10f), dpInt(5f), dpInt(10f), dpInt(5f))
            setBackgroundColor(Color.argb(215, 15, 23, 42))
            visibility = GONE
        }
        addView(
            hintLabel,
            LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
                gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
                topMargin = dpInt(52f)
            }
        )

        actionBar = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dpInt(8f), dpInt(6f), dpInt(8f), dpInt(6f))
            setBackgroundColor(Color.argb(235, 15, 23, 42))
            visibility = GONE
        }

        btnPermanent = makePillButton("Permanent", COLOR_PERMANENT_GREEN) {
            if (hasWorkingRect && width > 0 && height > 0) {
                onModeChosen(targetRole, RectF(workingRect), width, height, SelectionMode.PERMANENT)
            }
        }
        btnTemporary = makePillButton("Temporary", COLOR_TEMPORARY_RED) {
            if (hasWorkingRect && width > 0 && height > 0) {
                onModeChosen(targetRole, RectF(workingRect), width, height, SelectionMode.TEMPORARY)
            }
        }
        btnSaveEdit = makePillButton("Save", Color.parseColor("#3B82F6")) {
            if (hasWorkingRect && width > 0 && height > 0) {
                onEditSaved(targetRole, RectF(workingRect), width, height)
            }
        }
        btnRedraw = makePillButton("Redraw", Color.parseColor("#475569")) {
            editingExisting = false
            hasWorkingRect = false
            workingRect.setEmpty()
            syncActionButtons()
            hintLabel.text = roleDrawHint(targetRole)
            drawSurface.invalidate()
        }
        btnCancel = makePillButton("Cancel", Color.parseColor("#334155")) {
            onCancelled()
        }

        actionBar.addView(btnPermanent)
        actionBar.addView(btnTemporary)
        actionBar.addView(btnSaveEdit)
        actionBar.addView(btnRedraw)
        actionBar.addView(btnCancel)

        addView(
            actionBar,
            LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
                gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
                bottomMargin = dpInt(64f)
            }
        )
    }

    private fun makePillButton(label: String, bgColor: Int, onClick: () -> Unit): TextView {
        return TextView(context).apply {
            text = label
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            minWidth = dpInt(48f)
            minHeight = dpInt(48f)
            setPadding(dpInt(10f), dpInt(6f), dpInt(10f), dpInt(6f))
            setBackgroundColor(bgColor)
            val lp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                marginStart = dpInt(4f)
                marginEnd = dpInt(4f)
            }
            layoutParams = lp
            setOnClickListener { onClick() }
        }
    }

    private fun roleDrawHint(role: SelectionAreaRole): String = when (role) {
        SelectionAreaRole.QUESTION -> "Drag rectangle around QUESTION (QA)"
        SelectionAreaRole.ANSWER -> "Drag rectangle around ANSWERS (AA)"
    }

    private fun currentRoleZone(): SelectionZone? = when (targetRole) {
        SelectionAreaRole.QUESTION -> questionZone
        SelectionAreaRole.ANSWER -> answerZone
    }

    fun updateState(
        questionZone: SelectionZone?,
        answerZone: SelectionZone?,
        activeRole: SelectionAreaRole?,
        drawMode: Boolean,
        editMode: Boolean
    ) {
        val wasInteractive = interactive
        val wasEditing = editingExisting
        val prevRole = targetRole
        this.questionZone = questionZone
        this.answerZone = answerZone
        val nextRole = activeRole ?: SelectionAreaRole.QUESTION
        targetRole = nextRole
        val roleZone = currentRoleZone()

        interactive = drawMode || editMode
        editingExisting = editMode && roleZone != null

        if (drawMode && (!wasInteractive || wasEditing || prevRole != nextRole)) {
            hasWorkingRect = false
            workingRect.setEmpty()
            hintLabel.text = roleDrawHint(nextRole)
        } else if (editMode && roleZone != null && (!wasEditing || !hasWorkingRect || prevRole != nextRole)) {
            if (width > 0 && height > 0) {
                workingRect.set(roleZone.toScreenRectF(width, height))
                hasWorkingRect = true
            }
            hintLabel.text = "Edit ${nextRole.shortCode}: drag corners or box"
        } else if (!interactive) {
            hasWorkingRect = false
            workingRect.setEmpty()
        }

        hintLabel.visibility = if (interactive) VISIBLE else GONE
        actionBar.visibility = if (interactive) VISIBLE else GONE
        syncActionButtons()
        drawSurface.invalidate()
    }

    fun updateState(
        zone: SelectionZone?,
        drawMode: Boolean,
        editMode: Boolean
    ) {
        updateState(
            questionZone = zone,
            answerZone = null,
            activeRole = SelectionAreaRole.QUESTION,
            drawMode = drawMode,
            editMode = editMode
        )
    }

    fun updateDiagnostics(data: CoordinateDiagnosticsData?) {
        diagnosticsData = data?.takeIf { it.enabled }
        drawSurface.invalidate()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        val roleZone = currentRoleZone()
        if (editingExisting && roleZone != null && w > 0 && h > 0) {
            workingRect.set(roleZone.toScreenRectF(w, h))
            hasWorkingRect = true
        }
        drawSurface.invalidate()
    }

    private fun syncActionButtons() {
        btnPermanent.visibility = if (interactive && !editingExisting && hasWorkingRect) VISIBLE else GONE
        btnTemporary.visibility = if (interactive && !editingExisting && hasWorkingRect) VISIBLE else GONE
        btnSaveEdit.visibility = if (interactive && editingExisting && hasWorkingRect) VISIBLE else GONE
        btnRedraw.visibility = if (interactive && hasWorkingRect) VISIBLE else GONE
        btnCancel.visibility = if (interactive) VISIBLE else GONE
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!interactive) return false
        val x = event.x.coerceIn(0f, width.toFloat().coerceAtLeast(1f))
        val y = event.y.coerceIn(0f, height.toFloat().coerceAtLeast(1f))

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                anchorX = x
                anchorY = y
                lastMoveX = x
                lastMoveY = y
                dragHandle = if (hasWorkingRect) detectHandle(x, y) else DragHandle.DRAW_NEW
                if (dragHandle == DragHandle.DRAW_NEW) {
                    workingRect.set(x, y, x, y)
                    hasWorkingRect = false
                }
                drawSurface.invalidate()
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                val dx = x - lastMoveX
                val dy = y - lastMoveY
                lastMoveX = x
                lastMoveY = y
                when (dragHandle) {
                    DragHandle.DRAW_NEW -> {
                        workingRect.set(min(anchorX, x), min(anchorY, y), max(anchorX, x), max(anchorY, y))
                        hasWorkingRect = workingRect.width() > dp(24f) && workingRect.height() > dp(24f)
                    }
                    DragHandle.MOVE_BODY -> {
                        val w = workingRect.width()
                        val h = workingRect.height()
                        val nl = (workingRect.left + dx).coerceIn(0f, (width - w).coerceAtLeast(0f))
                        val nt = (workingRect.top + dy).coerceIn(0f, (height - h).coerceAtLeast(0f))
                        workingRect.set(nl, nt, nl + w, nt + h)
                    }
                    DragHandle.TOP_LEFT -> {
                        workingRect.left = x.coerceIn(0f, workingRect.right - dp(36f))
                        workingRect.top = y.coerceIn(0f, workingRect.bottom - dp(36f))
                    }
                    DragHandle.TOP_RIGHT -> {
                        workingRect.right = x.coerceIn(workingRect.left + dp(36f), width.toFloat())
                        workingRect.top = y.coerceIn(0f, workingRect.bottom - dp(36f))
                    }
                    DragHandle.BOTTOM_LEFT -> {
                        workingRect.left = x.coerceIn(0f, workingRect.right - dp(36f))
                        workingRect.bottom = y.coerceIn(workingRect.top + dp(36f), height.toFloat())
                    }
                    DragHandle.BOTTOM_RIGHT -> {
                        workingRect.right = x.coerceIn(workingRect.left + dp(36f), width.toFloat())
                        workingRect.bottom = y.coerceIn(workingRect.top + dp(36f), height.toFloat())
                    }
                    DragHandle.NONE -> Unit
                }
                syncActionButtons()
                drawSurface.invalidate()
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (dragHandle == DragHandle.DRAW_NEW) {
                    hasWorkingRect = workingRect.width() > dp(28f) && workingRect.height() > dp(28f)
                    if (hasWorkingRect) {
                        hintLabel.text = "Choose Permanent (Green) or Temporary (Red)"
                    }
                }
                dragHandle = DragHandle.NONE
                syncActionButtons()
                drawSurface.invalidate()
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    private fun detectHandle(x: Float, y: Float): DragHandle {
        val tol = dp(28f)
        if (abs(x - workingRect.left) <= tol && abs(y - workingRect.top) <= tol) return DragHandle.TOP_LEFT
        if (abs(x - workingRect.right) <= tol && abs(y - workingRect.top) <= tol) return DragHandle.TOP_RIGHT
        if (abs(x - workingRect.left) <= tol && abs(y - workingRect.bottom) <= tol) return DragHandle.BOTTOM_LEFT
        if (abs(x - workingRect.right) <= tol && abs(y - workingRect.bottom) <= tol) return DragHandle.BOTTOM_RIGHT
        if (workingRect.contains(x, y)) return DragHandle.MOVE_BODY
        return if (editingExisting) DragHandle.NONE else DragHandle.DRAW_NEW
    }

    private fun renderRectangle(canvas: Canvas, w: Int, h: Int) {
        if (w <= 0 || h <= 0) return

        if (interactive) {
            canvas.drawRect(0f, 0f, w.toFloat(), h.toFloat(), scrimPaint)
            // Render the OTHER locked zone faintly so the user can align QA and AA cleanly
            val otherZone = if (targetRole == SelectionAreaRole.QUESTION) answerZone else questionZone
            val otherPrefix = if (targetRole == SelectionAreaRole.QUESTION) "A" else "Q"
            if (otherZone != null && otherZone.isValid()) {
                val otherColor = if (otherZone.mode == SelectionMode.PERMANENT) COLOR_PERMANENT_GREEN else COLOR_TEMPORARY_RED
                val otherLabel = "$otherPrefix-${if (otherZone.mode == SelectionMode.PERMANENT) "PERM" else "TEMP"}"
                drawZoneBox(canvas, w, h, otherZone.toScreenRectF(w, h), otherColor, otherLabel, dashed = false, showHandles = false)
            }
            if (!hasWorkingRect && workingRect.width() < 4f) return
            val roleZone = currentRoleZone()
            val color = when {
                editingExisting && roleZone?.mode == SelectionMode.PERMANENT -> COLOR_PERMANENT_GREEN
                editingExisting && roleZone?.mode == SelectionMode.TEMPORARY -> COLOR_TEMPORARY_RED
                else -> COLOR_DRAW_ACCENT
            }
            val label = if (editingExisting) {
                "EDIT ${targetRole.shortCode} ${roleZone?.mode?.displayLabel?.uppercase() ?: ""}"
            } else {
                "DRAW ${targetRole.shortCode}"
            }
            drawZoneBox(canvas, w, h, workingRect, color, label, dashed = true, showHandles = hasWorkingRect)
        } else {
            questionZone?.takeIf { it.isValid() }?.let { qz ->
                val color = if (qz.mode == SelectionMode.PERMANENT) COLOR_PERMANENT_GREEN else COLOR_TEMPORARY_RED
                val label = if (qz.mode == SelectionMode.PERMANENT) "Q-PERM" else "Q-TEMP"
                drawZoneBox(canvas, w, h, qz.toScreenRectF(w, h), color, label, dashed = false, showHandles = false)
            }
            answerZone?.takeIf { it.isValid() }?.let { az ->
                val color = if (az.mode == SelectionMode.PERMANENT) COLOR_PERMANENT_GREEN else COLOR_TEMPORARY_RED
                val label = if (az.mode == SelectionMode.PERMANENT) "A-PERM" else "A-TEMP"
                drawZoneBox(canvas, w, h, az.toScreenRectF(w, h), color, label, dashed = false, showHandles = false)
            }
        }
    }

    private fun drawZoneBox(
        canvas: Canvas,
        w: Int,
        h: Int,
        rect: RectF,
        color: Int,
        label: String,
        dashed: Boolean,
        showHandles: Boolean
    ) {
        canvas.drawRect(rect, dimBoxPaint)
        outlinePaint.color = Color.argb(145, Color.red(color), Color.green(color), Color.blue(color))
        if (dashed) {
            dashedOutlinePaint.color = color
            canvas.drawRect(rect, dashedOutlinePaint)
        } else {
            canvas.drawRect(rect, outlinePaint)
        }

        // Crisp L-shaped corners around the rectangle
        cornerPaint.color = color
        val arm = dp(20f).coerceAtMost(min(rect.width(), rect.height()) * 0.42f)
        canvas.drawLine(rect.left, rect.top, rect.left + arm, rect.top, cornerPaint)
        canvas.drawLine(rect.left, rect.top, rect.left, rect.top + arm, cornerPaint)
        canvas.drawLine(rect.right, rect.top, rect.right - arm, rect.top, cornerPaint)
        canvas.drawLine(rect.right, rect.top, rect.right, rect.top + arm, cornerPaint)
        canvas.drawLine(rect.left, rect.bottom, rect.left + arm, rect.bottom, cornerPaint)
        canvas.drawLine(rect.left, rect.bottom, rect.left, rect.bottom - arm, cornerPaint)
        canvas.drawLine(rect.right, rect.bottom, rect.right - arm, rect.bottom, cornerPaint)
        canvas.drawLine(rect.right, rect.bottom, rect.right, rect.bottom - arm, cornerPaint)

        if (showHandles) {
            val r = dp(7f)
            val corners = listOf(
                rect.left to rect.top,
                rect.right to rect.top,
                rect.left to rect.bottom,
                rect.right to rect.bottom
            )
            corners.forEach { (cx, cy) ->
                canvas.drawCircle(cx, cy, r, handleFillPaint)
                outlinePaint.color = color
                canvas.drawCircle(cx, cy, r, outlinePaint)
            }
        }

        val padH = dp(5f)
        val tw = badgeTextPaint.measureText(label)
        val bw = tw + padH * 2
        val bh = dp(15f)
        val by = if (rect.top - bh - dp(2f) >= 0f) rect.top - bh - dp(2f) else rect.top + dp(3f)
        val bx = rect.left.coerceIn(0f, (w - bw).coerceAtLeast(0f))
        badgeBgPaint.color = color
        canvas.drawRoundRect(bx, by, bx + bw, by + bh, dp(4f), dp(4f), badgeBgPaint)
        canvas.drawText(label, bx + padH, by + bh - dp(3.5f), badgeTextPaint)
    }

    private fun renderDiagnosticsOverlay(canvas: Canvas, w: Int, h: Int) {
        val diag = diagnosticsData ?: return
        if (!diag.enabled || w <= 0 || h <= 0) return

        // Outline overlay bounds distinctly in cyan dashes.
        diag.overlayBounds.rootBoundsScreen?.let { ov ->
            canvas.drawRect(ov.left.toFloat(), ov.top.toFloat(), ov.right.toFloat(), ov.bottom.toFloat(), diagOverlayOutlinePaint)
            badgeBgPaint.color = Color.parseColor("#0284C7")
            val lbl = "OVERLAY"
            val lw = badgeTextPaint.measureText(lbl) + dp(8f)
            val lh = dp(14f)
            val ly = (ov.top - lh - dp(2f)).coerceAtLeast(0f)
            canvas.drawRoundRect(ov.left.toFloat(), ly, ov.left + lw, ly + lh, dp(3f), dp(3f), badgeBgPaint)
            canvas.drawText(lbl, ov.left + dp(4f), ly + lh - dp(3f), badgeTextPaint)
        }

        // Outline last pressed button hitbox in amber and touch coordinate dot in rose.
        val lt = diag.lastTouch
        lt.buttonHitboxScreen?.let { hb ->
            canvas.drawRect(hb.left.toFloat(), hb.top.toFloat(), hb.right.toFloat(), hb.bottom.toFloat(), diagHitboxPaint)
        }
        if (lt.touchScreenX.isFinite() && lt.touchScreenY.isFinite()) {
            canvas.drawCircle(lt.touchScreenX, lt.touchScreenY, dp(4.5f), diagTouchPointPaint)
        }

        // Compact non-interactive diagnostic readout positioned away from the bottom action bar.
        val selStr = diag.selectionBounds.screenRect?.let {
            "[${it.left},${it.top}-${it.right},${it.bottom}] ${diag.selectionBounds.mode.name}"
        } ?: "NONE"
        val ovStr = diag.overlayBounds.rootBoundsScreen?.let {
            "[${it.left},${it.top}-${it.right},${it.bottom}]"
        } ?: "HIDDEN"
        val touchStr = if (lt.touchScreenX.isFinite() && lt.touchScreenY.isFinite()) {
            "(${lt.touchScreenX.toInt()},${lt.touchScreenY.toInt()}) ${lt.controlId}"
        } else {
            "waiting"
        }
        val hitStr = lt.buttonHitboxScreen?.let {
            "[${it.left},${it.top}-${it.right},${it.bottom}]"
        } ?: "-"
        val lines = listOf(
            "COORDS: ${diag.relationshipLabel()}",
            "OVL: $ovStr",
            "SEL: $selStr",
            "SCR: ${diag.screenMetrics.rawWidthPx}x${diag.screenMetrics.rawHeightPx} d=${"%.2f".format(diag.screenMetrics.density)} (${diag.screenMetrics.densityDpi}dpi)",
            "TCH: $touchStr",
            "HIT: $hitStr",
            "EVT:${if (lt.eventReceived) "Y" else "N"} CB:${if (lt.callbackExecuted) "Y" else "N"} ACT:${lt.actionResult.ifBlank { "-" }}"
        )

        val lineH = dp(12.5f)
        val pad = dp(6f)
        val panelW = (w - dp(16f)).coerceAtMost(dp(320f))
        val panelH = lines.size * lineH + pad * 2
        val px = dp(8f)
        val py = (h - panelH - dp(10f)).coerceAtLeast(dp(8f))
        canvas.drawRoundRect(px, py, px + panelW, py + panelH, dp(6f), dp(6f), diagPanelPaint)

        diagAccentTextPaint.color = if (diag.isOverlayOutsideSelection()) {
            Color.parseColor("#34D399")
        } else if (diag.selectionBounds.isActive && diag.overlayBounds.isVisible) {
            Color.parseColor("#FBBF24")
        } else {
            Color.parseColor("#38BDF8")
        }

        lines.forEachIndexed { idx, text ->
            val y = py + pad + (idx + 1) * lineH - dp(2.5f)
            canvas.drawText(text, px + pad, y, if (idx == 0) diagAccentTextPaint else diagTextPaint)
        }
    }

    companion object {
        val COLOR_PERMANENT_GREEN: Int = Color.parseColor("#22C55E")
        val COLOR_TEMPORARY_RED: Int = Color.parseColor("#EF4444")
        val COLOR_DRAW_ACCENT: Int = Color.parseColor("#38BDF8")
    }
}
