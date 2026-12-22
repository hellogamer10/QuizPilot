package com.example.scanner

import android.content.Context
import android.graphics.Rect
import android.graphics.RectF
import android.os.SystemClock
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Role of an interactive selection rectangle on screen.
 */
enum class SelectionAreaRole(val shortCode: String, val displayLabel: String) {
    QUESTION("QA", "Question Area"),
    ANSWER("AA", "Answer Area")
}

/**
 * Selection restriction mode for QA / AA areas.
 */
enum class SelectionMode(val displayLabel: String) {
    NONE("Off"),
    PERMANENT("Permanent"),
    TEMPORARY("Temporary")
}

/**
 * Represents ONE full rectangular OCR selection zone stored in normalized screen ratios [0f..1f]
 * so display density, overlay movement, and orientation changes keep coordinates aligned.
 */
data class SelectionZone(
    val leftRatio: Float,
    val topRatio: Float,
    val rightRatio: Float,
    val bottomRatio: Float,
    val mode: SelectionMode,
    val ownerQuestionFingerprint: String? = null,
    val updatedAtMillis: Long = System.currentTimeMillis()
) {
    fun normalizedClamped(): SelectionZone {
        val l = min(leftRatio, rightRatio).coerceIn(0f, 1f)
        val r = max(leftRatio, rightRatio).coerceIn(0f, 1f)
        val t = min(topRatio, bottomRatio).coerceIn(0f, 1f)
        val b = max(topRatio, bottomRatio).coerceIn(0f, 1f)
        return copy(leftRatio = l, topRatio = t, rightRatio = r, bottomRatio = b)
    }

    fun isValid(minSpanRatio: Float = 0.03f): Boolean {
        if (mode == SelectionMode.NONE) return false
        val n = normalizedClamped()
        return (n.rightRatio - n.leftRatio) >= minSpanRatio &&
            (n.bottomRatio - n.topRatio) >= minSpanRatio
    }

    fun toBitmapRect(bitmapWidth: Int, bitmapHeight: Int): Rect {
        val n = normalizedClamped()
        val l = (n.leftRatio * bitmapWidth).roundToInt().coerceIn(0, (bitmapWidth - 1).coerceAtLeast(0))
        val t = (n.topRatio * bitmapHeight).roundToInt().coerceIn(0, (bitmapHeight - 1).coerceAtLeast(0))
        val r = (n.rightRatio * bitmapWidth).roundToInt().coerceIn((l + 1).coerceAtMost(bitmapWidth.coerceAtLeast(1)), bitmapWidth.coerceAtLeast(1))
        val b = (n.bottomRatio * bitmapHeight).roundToInt().coerceIn((t + 1).coerceAtMost(bitmapHeight.coerceAtLeast(1)), bitmapHeight.coerceAtLeast(1))
        return Rect(l, t, r, b)
    }

    fun toScreenRectF(screenWidth: Int, screenHeight: Int): RectF {
        val n = normalizedClamped()
        return RectF(
            n.leftRatio * screenWidth,
            n.topRatio * screenHeight,
            n.rightRatio * screenWidth,
            n.bottomRatio * screenHeight
        )
    }

    fun identityKey(): String {
        if (mode == SelectionMode.NONE) return "FULL"
        val n = normalizedClamped()
        return "${mode.name}:${pct(n.leftRatio)}_${pct(n.topRatio)}_${pct(n.rightRatio)}_${pct(n.bottomRatio)}"
    }

    fun overlaps(other: Rect, screenWidth: Int, screenHeight: Int): Boolean {
        if (screenWidth <= 0 || screenHeight <= 0) return false
        val s = toScreenRectF(screenWidth, screenHeight)
        return RectF.intersects(s, RectF(other))
    }

    private fun pct(v: Float): Int = (v * 100f).roundToInt()
}

sealed interface SelectButtonPressOutcome {
    /** No active zone for this role — open interactive drawing mode so user can draw one rectangle. */
    data object OpenDrawMode : SelectButtonPressOutcome

    /** First press while a zone is active — warns user a second press clears, or opens edit via popup. */
    data class FirstPressArmed(val mode: SelectionMode) : SelectButtonPressOutcome

    /** Second press on QA/AA button within window — clears and deactivates active zone. */
    data class ClearedZone(val previousMode: SelectionMode) : SelectButtonPressOutcome
}

data class OverlayUiPrefs(
    val lastX: Int = Int.MIN_VALUE,
    val lastY: Int = Int.MIN_VALUE,
    val isCollapsed: Boolean = false
)

/**
 * Single source of truth for QuizPilot's dual OCR selection rectangles:
 * - QA ([SelectionAreaRole.QUESTION]): Question Area (Permanent green / Temporary red)
 * - AA ([SelectionAreaRole.ANSWER]): Answer Area (Permanent green / Temporary red)
 * and persisted overlay position/collapsed state.
 *
 * Rules enforced independently for both QA and AA:
 * - Permanent (GREEN corners): stays active across question changes; clears ONLY on explicit
 *   double-press of its button (or explicit clearZone(role)).
 * - Temporary (RED corners): stays active during current question (survives OCR refresh, overlay
 *   movement, identical question re-scan); auto-clears ONLY when a genuinely new question fingerprint
 *   arrives, or on double-press of its button.
 */
object SelectionZoneManager {

    const val PREFS_NAME = "quizpilot_overlay_state"
    const val ANSWER_NOT_HERE_MESSAGE = "Answer not here"
    const val DOUBLE_PRESS_WINDOW_MS = 1800L

    // Question Area (QA) keys (+ legacy fallback sel_*)
    private const val KEY_MODE = "sel_mode"
    private const val KEY_LEFT = "sel_left"
    private const val KEY_TOP = "sel_top"
    private const val KEY_RIGHT = "sel_right"
    private const val KEY_BOTTOM = "sel_bottom"
    private const val KEY_OWNER_FP = "sel_owner_fp"

    // Answer Area (AA) keys
    private const val KEY_ANS_MODE = "sel_ans_mode"
    private const val KEY_ANS_LEFT = "sel_ans_left"
    private const val KEY_ANS_TOP = "sel_ans_top"
    private const val KEY_ANS_RIGHT = "sel_ans_right"
    private const val KEY_ANS_BOTTOM = "sel_ans_bottom"
    private const val KEY_ANS_OWNER_FP = "sel_ans_owner_fp"

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var lastQuestionPressMs: Long = -1L

    @Volatile
    private var lastAnswerPressMs: Long = -1L

    private val _questionZone = MutableStateFlow<SelectionZone?>(null)
    val questionZone: StateFlow<SelectionZone?> = _questionZone.asStateFlow()

    private val _answerZone = MutableStateFlow<SelectionZone?>(null)
    val answerZone: StateFlow<SelectionZone?> = _answerZone.asStateFlow()

    private val _activeZone = MutableStateFlow<SelectionZone?>(null)
    val activeZone: StateFlow<SelectionZone?> = _activeZone.asStateFlow()

    private val _activeDrawRole = MutableStateFlow<SelectionAreaRole?>(null)
    val activeDrawRole: StateFlow<SelectionAreaRole?> = _activeDrawRole.asStateFlow()

    private val _isDrawModeActive = MutableStateFlow(false)
    val isDrawModeActive: StateFlow<Boolean> = _isDrawModeActive.asStateFlow()

    private val _isEditModeActive = MutableStateFlow(false)
    val isEditModeActive: StateFlow<Boolean> = _isEditModeActive.asStateFlow()

    val overlayPrefs: StateFlow<OverlayUiPrefs> get() = OverlayPositionStore.prefs

    fun attach(context: Context) {
        val ctx = context.applicationContext
        OverlayPositionStore.attach(ctx)
        if (appContext != null) return
        appContext = ctx
        loadFromPrefs(ctx)
    }

    fun getQuestionZone(): SelectionZone? = _questionZone.value?.takeIf { it.isValid() }

    fun getAnswerZone(): SelectionZone? = _answerZone.value?.takeIf { it.isValid() }

    fun getCurrentZone(role: SelectionAreaRole? = null): SelectionZone? = when (role) {
        SelectionAreaRole.QUESTION -> getQuestionZone()
        SelectionAreaRole.ANSWER -> getAnswerZone()
        null -> getQuestionZone() ?: getAnswerZone()
    }

    fun combinedIdentityKey(): String {
        val qKey = getQuestionZone()?.identityKey() ?: "FULL"
        val aKey = getAnswerZone()?.identityKey() ?: "AUTO"
        return "Q[$qKey]|A[$aKey]"
    }

    fun setZoneFromScreenRect(
        rect: RectF,
        screenWidth: Int,
        screenHeight: Int,
        mode: SelectionMode,
        ownerQuestionFingerprint: String? = null,
        role: SelectionAreaRole = SelectionAreaRole.QUESTION
    ): SelectionZone? {
        if (mode == SelectionMode.NONE || screenWidth <= 0 || screenHeight <= 0) {
            clearZone(role)
            return null
        }
        val zone = SelectionZone(
            leftRatio = (min(rect.left, rect.right) / screenWidth.toFloat()).coerceIn(0f, 1f),
            topRatio = (min(rect.top, rect.bottom) / screenHeight.toFloat()).coerceIn(0f, 1f),
            rightRatio = (max(rect.left, rect.right) / screenWidth.toFloat()).coerceIn(0f, 1f),
            bottomRatio = (max(rect.top, rect.bottom) / screenHeight.toFloat()).coerceIn(0f, 1f),
            mode = mode,
            ownerQuestionFingerprint = if (mode == SelectionMode.TEMPORARY) ownerQuestionFingerprint else null,
            updatedAtMillis = System.currentTimeMillis()
        ).normalizedClamped()

        if (!zone.isValid()) return null
        when (role) {
            SelectionAreaRole.QUESTION -> {
                _questionZone.value = zone
                lastQuestionPressMs = -1L
            }
            SelectionAreaRole.ANSWER -> {
                _answerZone.value = zone
                lastAnswerPressMs = -1L
            }
        }
        syncLegacyActiveZone()
        _isDrawModeActive.value = false
        _isEditModeActive.value = false
        _activeDrawRole.value = null
        persistZone(role, zone)
        return zone
    }

    fun setZoneDirect(zone: SelectionZone?, role: SelectionAreaRole = SelectionAreaRole.QUESTION) {
        if (zone == null || !zone.isValid()) {
            clearZone(role)
            return
        }
        val normalized = zone.normalizedClamped().copy(
            ownerQuestionFingerprint = if (zone.mode == SelectionMode.TEMPORARY) zone.ownerQuestionFingerprint else null,
            updatedAtMillis = System.currentTimeMillis()
        )
        when (role) {
            SelectionAreaRole.QUESTION -> _questionZone.value = normalized
            SelectionAreaRole.ANSWER -> _answerZone.value = normalized
        }
        syncLegacyActiveZone()
        _isDrawModeActive.value = false
        _isEditModeActive.value = false
        _activeDrawRole.value = null
        persistZone(role, normalized)
    }

    fun updateZoneRect(
        rect: RectF,
        screenWidth: Int,
        screenHeight: Int,
        role: SelectionAreaRole = _activeDrawRole.value ?: defaultEditableRole()
    ): SelectionZone? {
        val current = getCurrentZone(role) ?: return null
        if (screenWidth <= 0 || screenHeight <= 0) return current
        val updated = current.copy(
            leftRatio = (min(rect.left, rect.right) / screenWidth.toFloat()).coerceIn(0f, 1f),
            topRatio = (min(rect.top, rect.bottom) / screenHeight.toFloat()).coerceIn(0f, 1f),
            rightRatio = (max(rect.left, rect.right) / screenWidth.toFloat()).coerceIn(0f, 1f),
            bottomRatio = (max(rect.top, rect.bottom) / screenHeight.toFloat()).coerceIn(0f, 1f),
            updatedAtMillis = System.currentTimeMillis()
        ).normalizedClamped()
        if (!updated.isValid()) return current
        when (role) {
            SelectionAreaRole.QUESTION -> _questionZone.value = updated
            SelectionAreaRole.ANSWER -> _answerZone.value = updated
        }
        syncLegacyActiveZone()
        persistZone(role, updated)
        return updated
    }

    fun updateMode(
        mode: SelectionMode,
        currentQuestionFingerprint: String? = null,
        role: SelectionAreaRole = SelectionAreaRole.QUESTION
    ) {
        val current = getCurrentZone(role) ?: return
        if (mode == SelectionMode.NONE) {
            clearZone(role)
            return
        }
        val updated = current.copy(
            mode = mode,
            ownerQuestionFingerprint = if (mode == SelectionMode.TEMPORARY) {
                currentQuestionFingerprint ?: current.ownerQuestionFingerprint
            } else null,
            updatedAtMillis = System.currentTimeMillis()
        )
        when (role) {
            SelectionAreaRole.QUESTION -> _questionZone.value = updated
            SelectionAreaRole.ANSWER -> _answerZone.value = updated
        }
        syncLegacyActiveZone()
        persistZone(role, updated)
    }

    fun enterDrawMode(role: SelectionAreaRole = SelectionAreaRole.QUESTION) {
        _activeDrawRole.value = role
        _isEditModeActive.value = false
        _isDrawModeActive.value = true
    }

    fun enterEditMode(role: SelectionAreaRole = defaultEditableRole()) {
        if (getCurrentZone(role) == null) {
            enterDrawMode(role)
            return
        }
        _activeDrawRole.value = role
        _isDrawModeActive.value = false
        _isEditModeActive.value = true
    }

    fun exitInteractiveModes() {
        _isDrawModeActive.value = false
        _isEditModeActive.value = false
        _activeDrawRole.value = null
    }

    /**
     * Explicit button-based press handler for QA (Question Area) or AA (Answer Area):
     * - No active zone for that role: opens single-rectangle draw mode for that role.
     * - Active zone, 1st press: arms clearing (caller shows toast "Press QA/AA again to clear").
     * - Active zone, 2nd press within [DOUBLE_PRESS_WINDOW_MS]: clears & deactivates that zone.
     */
    fun onAreaButtonPressed(
        role: SelectionAreaRole,
        nowElapsedMs: Long = SystemClock.elapsedRealtime()
    ): SelectButtonPressOutcome {
        val current = getCurrentZone(role)
        if (current == null) {
            if (role == SelectionAreaRole.QUESTION) lastQuestionPressMs = -1L else lastAnswerPressMs = -1L
            enterDrawMode(role)
            return SelectButtonPressOutcome.OpenDrawMode
        }
        val prev = if (role == SelectionAreaRole.QUESTION) lastQuestionPressMs else lastAnswerPressMs
        if (prev >= 0L && abs(nowElapsedMs - prev) <= DOUBLE_PRESS_WINDOW_MS) {
            val prevMode = current.mode
            clearZone(role)
            return SelectButtonPressOutcome.ClearedZone(prevMode)
        }
        if (role == SelectionAreaRole.QUESTION) {
            lastQuestionPressMs = nowElapsedMs
        } else {
            lastAnswerPressMs = nowElapsedMs
        }
        return SelectButtonPressOutcome.FirstPressArmed(current.mode)
    }

    fun onQuestionAreaButtonPressed(nowElapsedMs: Long = SystemClock.elapsedRealtime()): SelectButtonPressOutcome =
        onAreaButtonPressed(SelectionAreaRole.QUESTION, nowElapsedMs)

    fun onAnswerAreaButtonPressed(nowElapsedMs: Long = SystemClock.elapsedRealtime()): SelectButtonPressOutcome =
        onAreaButtonPressed(SelectionAreaRole.ANSWER, nowElapsedMs)

    fun onSelectAreaButtonPressed(nowElapsedMs: Long = SystemClock.elapsedRealtime()): SelectButtonPressOutcome =
        onAreaButtonPressed(SelectionAreaRole.QUESTION, nowElapsedMs)

    fun clearZone(role: SelectionAreaRole? = null) {
        when (role) {
            SelectionAreaRole.QUESTION -> {
                _questionZone.value = null
                lastQuestionPressMs = -1L
                if (_activeDrawRole.value == SelectionAreaRole.QUESTION) {
                    _isDrawModeActive.value = false
                    _isEditModeActive.value = false
                    _activeDrawRole.value = null
                }
                persistZone(SelectionAreaRole.QUESTION, null)
            }
            SelectionAreaRole.ANSWER -> {
                _answerZone.value = null
                lastAnswerPressMs = -1L
                if (_activeDrawRole.value == SelectionAreaRole.ANSWER) {
                    _isDrawModeActive.value = false
                    _isEditModeActive.value = false
                    _activeDrawRole.value = null
                }
                persistZone(SelectionAreaRole.ANSWER, null)
            }
            null -> {
                _questionZone.value = null
                _answerZone.value = null
                _isDrawModeActive.value = false
                _isEditModeActive.value = false
                _activeDrawRole.value = null
                lastQuestionPressMs = -1L
                lastAnswerPressMs = -1L
                persistZone(SelectionAreaRole.QUESTION, null)
                persistZone(SelectionAreaRole.ANSWER, null)
            }
        }
        syncLegacyActiveZone()
    }

    /**
     * Called when a question fingerprint is detected inside the OCR pipeline.
     * - PERMANENT zones (QA and/or AA): NEVER auto-cleared.
     * - TEMPORARY zones (QA and/or AA): bind to the first detected question fingerprint; auto-clear
     *   independently ONLY when a genuinely DIFFERENT non-blank fingerprint arrives.
     *
     * Returns true if at least one Temporary zone was automatically cleared.
     */
    fun onQuestionFingerprintDetected(newFingerprint: String?): Boolean {
        val fp = newFingerprint?.takeIf { it.isNotBlank() } ?: return false
        var clearedAny = false

        fun checkRole(role: SelectionAreaRole, zone: SelectionZone?) {
            if (zone == null || zone.mode != SelectionMode.TEMPORARY) return
            val owner = zone.ownerQuestionFingerprint?.takeIf { it.isNotBlank() }
            if (owner == null) {
                val bound = zone.copy(ownerQuestionFingerprint = fp)
                when (role) {
                    SelectionAreaRole.QUESTION -> _questionZone.value = bound
                    SelectionAreaRole.ANSWER -> _answerZone.value = bound
                }
                persistZone(role, bound)
            } else if (owner != fp) {
                clearZone(role)
                clearedAny = true
            }
        }

        checkRole(SelectionAreaRole.QUESTION, getQuestionZone())
        checkRole(SelectionAreaRole.ANSWER, getAnswerZone())
        syncLegacyActiveZone()
        return clearedAny
    }

    fun saveOverlayPosition(x: Int, y: Int) {
        OverlayPositionStore.savePosition(x, y)
    }

    fun saveOverlayCollapsed(collapsed: Boolean) {
        OverlayPositionStore.saveCollapsed(collapsed)
    }

    private fun defaultEditableRole(): SelectionAreaRole {
        return when {
            getQuestionZone() != null -> SelectionAreaRole.QUESTION
            getAnswerZone() != null -> SelectionAreaRole.ANSWER
            else -> SelectionAreaRole.QUESTION
        }
    }

    private fun syncLegacyActiveZone() {
        _activeZone.value = getQuestionZone() ?: getAnswerZone()
    }

    private fun loadFromPrefs(ctx: Context) {
        val prefs = ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        _questionZone.value = readZoneFromPrefs(prefs, KEY_MODE, KEY_LEFT, KEY_TOP, KEY_RIGHT, KEY_BOTTOM, KEY_OWNER_FP)
        _answerZone.value = readZoneFromPrefs(prefs, KEY_ANS_MODE, KEY_ANS_LEFT, KEY_ANS_TOP, KEY_ANS_RIGHT, KEY_ANS_BOTTOM, KEY_ANS_OWNER_FP)
        syncLegacyActiveZone()
    }

    private fun readZoneFromPrefs(
        prefs: android.content.SharedPreferences,
        keyMode: String,
        keyLeft: String,
        keyTop: String,
        keyRight: String,
        keyBottom: String,
        keyOwnerFp: String
    ): SelectionZone? {
        val modeName = prefs.getString(keyMode, SelectionMode.NONE.name) ?: SelectionMode.NONE.name
        val mode = runCatching { SelectionMode.valueOf(modeName) }.getOrDefault(SelectionMode.NONE)
        if (mode == SelectionMode.NONE) return null
        val loaded = SelectionZone(
            leftRatio = prefs.getFloat(keyLeft, 0f),
            topRatio = prefs.getFloat(keyTop, 0f),
            rightRatio = prefs.getFloat(keyRight, 0f),
            bottomRatio = prefs.getFloat(keyBottom, 0f),
            mode = mode,
            ownerQuestionFingerprint = prefs.getString(keyOwnerFp, null)
        ).normalizedClamped()
        return loaded.takeIf { it.isValid() }
    }

    private fun persistZone(role: SelectionAreaRole, zone: SelectionZone?) {
        val editor = appContext?.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)?.edit() ?: return
        val keyMode = if (role == SelectionAreaRole.QUESTION) KEY_MODE else KEY_ANS_MODE
        val keyLeft = if (role == SelectionAreaRole.QUESTION) KEY_LEFT else KEY_ANS_LEFT
        val keyTop = if (role == SelectionAreaRole.QUESTION) KEY_TOP else KEY_ANS_TOP
        val keyRight = if (role == SelectionAreaRole.QUESTION) KEY_RIGHT else KEY_ANS_RIGHT
        val keyBottom = if (role == SelectionAreaRole.QUESTION) KEY_BOTTOM else KEY_ANS_BOTTOM
        val keyFp = if (role == SelectionAreaRole.QUESTION) KEY_OWNER_FP else KEY_ANS_OWNER_FP

        if (zone == null || !zone.isValid()) {
            editor.putString(keyMode, SelectionMode.NONE.name)
                .remove(keyLeft)
                .remove(keyTop)
                .remove(keyRight)
                .remove(keyBottom)
                .remove(keyFp)
                .apply()
        } else {
            editor.putString(keyMode, zone.mode.name)
                .putFloat(keyLeft, zone.leftRatio)
                .putFloat(keyTop, zone.topRatio)
                .putFloat(keyRight, zone.rightRatio)
                .putFloat(keyBottom, zone.bottomRatio)
                .putString(keyFp, zone.ownerQuestionFingerprint)
                .apply()
        }
    }

    fun resetForTest() {
        _questionZone.value = null
        _answerZone.value = null
        _activeZone.value = null
        _activeDrawRole.value = null
        _isDrawModeActive.value = false
        _isEditModeActive.value = false
        lastQuestionPressMs = -1L
        lastAnswerPressMs = -1L
        persistZone(SelectionAreaRole.QUESTION, null)
        persistZone(SelectionAreaRole.ANSWER, null)
        OverlayPositionStore.resetForTest()
    }
}
