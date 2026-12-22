package com.example.scanner

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.accessibilityservice.GestureDescription
import android.content.ComponentName
import android.content.Context
import android.graphics.Path
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityManager
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import com.example.math.MathSolveResult
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import java.lang.ref.WeakReference
import kotlin.coroutines.resume
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Tracks live connection status, external window focus, and verified option click / inspection
 * helpers for [MathPilotAccessibilityService].
 */
object AccessibilityServiceState {

    private val _isConnected = MutableStateFlow(false)
    val isConnected: StateFlow<Boolean> = _isConnected.asStateFlow()

    private val _activeExternalFocus = MutableStateFlow(ExternalFocusState())
    val activeExternalFocus: StateFlow<ExternalFocusState> = _activeExternalFocus.asStateFlow()

    @Volatile
    private var focusChangedListener: ((ExternalFocusState) -> Unit)? = null

    @Volatile
    private var serviceRef: WeakReference<MathPilotAccessibilityService>? = null

    fun setFocusChangedListener(listener: ((ExternalFocusState) -> Unit)?) {
        focusChangedListener = listener
    }

    internal fun attach(service: MathPilotAccessibilityService) {
        serviceRef = WeakReference(service)
        _isConnected.value = true
        runCatching { updateExternalFocus(service.readExternalFocusState()) }
    }

    internal fun detach(service: MathPilotAccessibilityService) {
        if (serviceRef?.get() === service) {
            serviceRef = null
            _isConnected.value = false
            updateExternalFocus(ExternalFocusState())
        }
    }

    internal fun updateExternalFocus(state: ExternalFocusState) {
        val prev = _activeExternalFocus.value
        _activeExternalFocus.value = state
        if (prev.focusedPackage != state.focusedPackage || prev.isExternalAppFocused != state.isExternalAppFocused) {
            focusChangedListener?.invoke(state)
        }
    }

    fun isEnabledInSettings(context: Context): Boolean {
        if (_isConnected.value && serviceRef?.get() != null) return true
        val expectedComponent = ComponentName(context, MathPilotAccessibilityService::class.java)
        val expectedFlat = expectedComponent.flattenToString()
        val expectedShort = expectedComponent.flattenToShortString()

        val managerMatched = runCatching {
            val am = context.getSystemService(Context.ACCESSIBILITY_SERVICE) as? AccessibilityManager
            am?.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK)
                ?.any { info ->
                    val id = info.id ?: return@any false
                    ComponentName.unflattenFromString(id) == expectedComponent ||
                        id.equals(expectedFlat, ignoreCase = true) ||
                        id.equals(expectedShort, ignoreCase = true)
                } == true
        }.getOrDefault(false)
        if (managerMatched) return true

        val enabled = runCatching {
            Settings.Secure.getString(
                context.contentResolver,
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
            )
        }.getOrNull() ?: return false
        return enabled.split(':').any { rawEntry ->
            val entry = rawEntry.trim()
            if (entry.isEmpty()) return@any false
            ComponentName.unflattenFromString(entry) == expectedComponent ||
                entry.equals(expectedFlat, ignoreCase = true) ||
                entry.equals(expectedShort, ignoreCase = true)
        }
    }

    fun getExternalFocusState(): ExternalFocusState {
        val service = serviceRef?.get() ?: return ExternalFocusState()
        val fresh = service.readExternalFocusState()
        updateExternalFocus(fresh)
        return fresh
    }

    fun findMatchingOption(
        solution: MathSolveResult.Success,
        questionScreenRect: Rect?,
        overlayScreenRects: List<Rect>,
        preferredScreenPoint: Pair<Float, Float>? = null
    ): ClickTargetInspection? {
        val service = serviceRef?.get() ?: return null
        return service.inspectMatchingAnswerNode(
            solution = solution,
            questionScreenRect = questionScreenRect,
            overlayScreenRects = overlayScreenRects,
            preferredScreenPoint = preferredScreenPoint
        )
    }

    fun performNodeClick(target: ClickTargetInspection): Boolean {
        val service = serviceRef?.get() ?: return false
        return service.performClickOnInspectedTarget(target)
    }

    fun observePostClickState(
        solution: MathSolveResult.Success,
        target: AnswerTargetCandidate,
        questionScreenRect: Rect?,
        overlayScreenRects: List<Rect>
    ): PostClickWindowObservation {
        val service = serviceRef?.get() ?: return PostClickWindowObservation(stillFocused = false)
        return service.observePostClickStateInternal(
            solution = solution,
            target = target,
            questionScreenRect = questionScreenRect,
            overlayScreenRects = overlayScreenRects
        )
    }

    suspend fun tapAt(
        screenX: Float,
        screenY: Float,
        overlayScreenRects: List<Rect> = emptyList()
    ): Boolean {
        val service = serviceRef?.get() ?: return false
        return service.dispatchTapGestureSafe(screenX, screenY, overlayScreenRects)
    }

    fun findAndClickAnswerNode(
        solution: MathSolveResult.Success,
        questionScreenRect: Rect?,
        overlayScreenRect: Rect? = null,
        overlayScreenRects: List<Rect> = listOfNotNull(overlayScreenRect)
    ): String? {
        val service = serviceRef?.get() ?: return null
        return service.clickMatchingAnswerNode(solution, questionScreenRect, overlayScreenRects)
    }
}

/**
 * Lightweight user-enabled AccessibilityService used solely to inspect, tap/click,
 * and verify the matching answer choice on screen when Auto-Select Answer is active.
 */
class MathPilotAccessibilityService : AccessibilityService() {

    private val mainHandler = Handler(Looper.getMainLooper())

    override fun onServiceConnected() {
        super.onServiceConnected()
        AccessibilityServiceState.attach(this)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        val type = event?.eventType ?: return
        if (type == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED ||
            type == AccessibilityEvent.TYPE_WINDOWS_CHANGED
        ) {
            runCatching {
                AccessibilityServiceState.updateExternalFocus(readExternalFocusState())
            }
        }
    }

    override fun onInterrupt() {
        // Keep service bound and responsive on interrupt
    }

    override fun onUnbind(intent: android.content.Intent?): Boolean {
        AccessibilityServiceState.detach(this)
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        AccessibilityServiceState.detach(this)
        super.onDestroy()
    }

    internal fun readExternalFocusState(): ExternalFocusState {
        val activeRoot = runCatching { rootInActiveWindow }.getOrNull()
        val activePkg = runCatching { activeRoot?.packageName?.toString() }.getOrNull()
        val windowList = runCatching { windows }.getOrNull().orEmpty()

        // Prefer focused TYPE_APPLICATION external window bounds
        val focusedAppWindow = windowList.firstOrNull { w ->
            w.type == AccessibilityWindowInfo.TYPE_APPLICATION &&
                w.isFocused &&
                runCatching { w.root?.packageName?.toString() }.getOrNull() != packageName
        } ?: windowList.firstOrNull { w ->
            w.type == AccessibilityWindowInfo.TYPE_APPLICATION &&
                runCatching { w.root?.packageName?.toString() }.getOrNull() != packageName
        }

        if (activePkg == packageName && focusedAppWindow == null) {
            return ExternalFocusState(
                focusedPackage = packageName,
                focusedWindowBoundsScreen = null,
                isExternalAppFocused = false
            )
        }

        val winRect = focusedAppWindow?.let { w ->
            Rect().also { r -> runCatching { w.getBoundsInScreen(r) } }.takeIf { !it.isEmpty }
        } ?: activeRoot?.let { root ->
            Rect().also { r -> runCatching { root.getBoundsInScreen(r) } }.takeIf { !it.isEmpty }
        }

        val resolvedPkg = focusedAppWindow?.let { w ->
            runCatching { w.root?.packageName?.toString() }.getOrNull()
        } ?: activePkg?.takeIf { it != packageName }

        val externalFocused = !resolvedPkg.isNullOrBlank() &&
            resolvedPkg != packageName &&
            !isNonQuizSystemOverlayPackage(resolvedPkg)

        return ExternalFocusState(
            focusedPackage = resolvedPkg,
            focusedWindowBoundsScreen = winRect,
            isExternalAppFocused = externalFocused
        )
    }

    private fun isNonQuizSystemOverlayPackage(pkg: String): Boolean {
        return pkg == "com.android.systemui"
    }

    internal suspend fun dispatchTapGestureSafe(
        screenX: Float,
        screenY: Float,
        overlayScreenRects: List<Rect> = emptyList()
    ): Boolean {
        if (!screenX.isFinite() || !screenY.isFinite() || screenX < 0f || screenY < 0f) return false
        val (screenW, screenH) = DisplayBoundsProvider.getScreenBounds(this)
        if (screenW > 0 && screenH > 0) {
            if (screenX >= screenW.toFloat() || screenY >= screenH.toFloat()) {
                return false
            }
        }
        val xi = screenX.toInt()
        val yi = screenY.toInt()
        if (overlayScreenRects.any { it.contains(xi, yi) }) {
            // Never tap through QuizPilot's own floating controls.
            return false
        }

        val focus = readExternalFocusState()
        if (!focus.isExternalAppFocused) {
            return false
        }
        focus.focusedWindowBoundsScreen?.let { winBounds ->
            if (!winBounds.isEmpty && !winBounds.contains(xi, yi)) {
                return false
            }
        }

        return dispatchTapGesture(screenX, screenY)
    }

    private suspend fun dispatchTapGesture(screenX: Float, screenY: Float): Boolean {
        val path = Path().apply { moveTo(screenX, screenY) }
        val stroke = GestureDescription.StrokeDescription(path, 0L, 60L)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()

        return withTimeoutOrNull(GESTURE_CALLBACK_TIMEOUT_MS) {
            suspendCancellableCoroutine { cont ->
                val dispatched = runCatching {
                    dispatchGesture(
                        gesture,
                        object : GestureResultCallback() {
                            override fun onCompleted(gestureDescription: GestureDescription?) {
                                if (cont.isActive) cont.resume(true)
                            }

                            override fun onCancelled(gestureDescription: GestureDescription?) {
                                if (cont.isActive) cont.resume(false)
                            }
                        },
                        mainHandler
                    )
                }.getOrDefault(false)
                if (!dispatched && cont.isActive) {
                    cont.resume(false)
                }
            }
        } ?: false
    }

    private data class CandidateNodeMatch(
        val label: String,
        val node: AccessibilityNodeInfo,
        val boundsInScreen: Rect,
        val windowBoundsInScreen: Rect?,
        val packageName: String?,
        val isClickable: Boolean,
        val isEnabled: Boolean,
        val isSelectedOrChecked: Boolean,
        val score: Int
    )

    internal fun inspectMatchingAnswerNode(
        solution: MathSolveResult.Success,
        questionScreenRect: Rect?,
        overlayScreenRects: List<Rect>,
        preferredScreenPoint: Pair<Float, Float>? = null
    ): ClickTargetInspection? {
        val target = AnswerOptionFinder.buildTargetSpec(solution) ?: return null
        val windowsWithRoots = collectExternalAppRootsWithWindows()
        if (windowsWithRoots.isEmpty()) return null

        val matches = collectScoredNodeMatches(
            windowsWithRoots = windowsWithRoots,
            target = target,
            questionScreenRect = questionScreenRect,
            overlayScreenRects = overlayScreenRects,
            preferredScreenPoint = preferredScreenPoint
        )
        val best = matches.firstOrNull() ?: return null
        return ClickTargetInspection(
            matchedLabel = best.label,
            boundsInScreen = Rect(best.boundsInScreen),
            windowBoundsInScreen = best.windowBoundsInScreen?.let { Rect(it) },
            packageName = best.packageName,
            isSelectedOrChecked = best.isSelectedOrChecked,
            isClickable = best.isClickable,
            isEnabled = best.isEnabled,
            nodeSignature = buildNodeSignature(best.label, best.boundsInScreen, best.packageName),
            score = best.score
        )
    }

    internal fun performClickOnInspectedTarget(target: ClickTargetInspection): Boolean {
        val windowsWithRoots = collectExternalAppRootsWithWindows()
        if (windowsWithRoots.isEmpty()) return false
        val node = findLiveNodeForInspection(windowsWithRoots, target) ?: return false
        return performClickUpTree(node)
    }

    internal fun observePostClickStateInternal(
        solution: MathSolveResult.Success,
        target: AnswerTargetCandidate,
        questionScreenRect: Rect?,
        overlayScreenRects: List<Rect>
    ): PostClickWindowObservation {
        val focus = readExternalFocusState()
        AccessibilityServiceState.updateExternalFocus(focus)
        if (!focus.isExternalAppFocused) {
            return PostClickWindowObservation(stillFocused = false, focusedPackage = focus.focusedPackage)
        }
        if (target.targetPackageName != null &&
            focus.focusedPackage != null &&
            focus.focusedPackage != target.targetPackageName
        ) {
            return PostClickWindowObservation(stillFocused = false, focusedPackage = focus.focusedPackage)
        }

        val windowsWithRoots = collectExternalAppRootsWithWindows()
        if (windowsWithRoots.isEmpty()) {
            return PostClickWindowObservation(
                stillFocused = true,
                focusedPackage = focus.focusedPackage,
                targetStillPresent = false,
                observedQuestionTextChanged = false
            )
        }

        val allTexts = ArrayList<String>(24)
        for ((root, _) in windowsWithRoots) {
            collectVisibleTexts(root, allTexts)
        }
        val combinedSignature = allTexts.joinToString("|").take(512)

        // Check if the previous primary question stem disappeared from the screen
        val preQ = target.preClickQuestionText.trim()
        val preQClean = preQ.lowercase().filter { it.isLetterOrDigit() || it.isWhitespace() }.trim()
        val questionStillVisible = if (preQClean.length >= 4) {
            allTexts.any { txt ->
                val cleanTxt = txt.lowercase().filter { it.isLetterOrDigit() || it.isWhitespace() }.trim()
                cleanTxt == preQClean || cleanTxt.contains(preQClean) || preQClean.contains(cleanTxt) && cleanTxt.length >= 6
            }
        } else {
            true
        }
        val questionTextChanged = allTexts.isNotEmpty() && preQClean.length >= 4 && !questionStillVisible

        // Locate the previously targeted option node (by inspection signature or coordinates/label)
        val liveNode = target.a11yInspection?.let { insp ->
            findLiveNodeForInspection(windowsWithRoots, insp)
        } ?: findClosestOptionNodeByBounds(windowsWithRoots, target, solution, questionScreenRect, overlayScreenRects)

        return if (liveNode != null) {
            PostClickWindowObservation(
                stillFocused = true,
                focusedPackage = focus.focusedPackage,
                targetStillPresent = true,
                targetNowSelectedOrChecked = isNodeOrAncestorSelectedOrChecked(liveNode),
                targetStillEnabled = isNodeAndAncestorsEnabled(liveNode),
                observedQuestionTextChanged = questionTextChanged,
                observedScreenTextSignature = combinedSignature
            )
        } else {
            PostClickWindowObservation(
                stillFocused = true,
                focusedPackage = focus.focusedPackage,
                targetStillPresent = false,
                targetNowSelectedOrChecked = false,
                targetStillEnabled = false,
                observedQuestionTextChanged = questionTextChanged,
                observedScreenTextSignature = combinedSignature
            )
        }
    }

    fun clickMatchingAnswerNode(
        solution: MathSolveResult.Success,
        questionScreenRect: Rect?,
        overlayScreenRect: Rect?
    ): String? = clickMatchingAnswerNode(solution, questionScreenRect, listOfNotNull(overlayScreenRect))

    fun clickMatchingAnswerNode(
        solution: MathSolveResult.Success,
        questionScreenRect: Rect?,
        overlayScreenRects: List<Rect>
    ): String? {
        val target = AnswerOptionFinder.buildTargetSpec(solution) ?: return null
        val windowsWithRoots = collectExternalAppRootsWithWindows()
        if (windowsWithRoots.isEmpty()) return null
        val matches = collectScoredNodeMatches(
            windowsWithRoots = windowsWithRoots,
            target = target,
            questionScreenRect = questionScreenRect,
            overlayScreenRects = overlayScreenRects,
            preferredScreenPoint = null
        )
        for (match in matches) {
            if (performClickUpTree(match.node)) {
                return match.label
            }
        }
        return null
    }

    private fun collectScoredNodeMatches(
        windowsWithRoots: List<Pair<AccessibilityNodeInfo, Rect?>>,
        target: TargetAnswerSpec,
        questionScreenRect: Rect?,
        overlayScreenRects: List<Rect>,
        preferredScreenPoint: Pair<Float, Float>?
    ): List<CandidateNodeMatch> {
        val found = ArrayList<Triple<String, AccessibilityNodeInfo, Rect?>>()
        for ((root, winBounds) in windowsWithRoots) {
            collectMatchingNodes(root, winBounds, target, questionScreenRect, overlayScreenRects, found)
        }
        if (found.isEmpty()) return emptyList()

        return found.map { (label, node, winBounds) ->
            val bounds = Rect()
            node.getBoundsInScreen(bounds)
            var score = 0
            val clickableUp = findClickableNodeUpTree(node)
            if (clickableUp != null) {
                score += if (clickableUp === node) 25 else 20
            }
            val letter = AnswerOptionFinder.extractOptionLetter(label)
            if (target.preferredOptionLabel != null && letter != null) {
                if (letter.equals(target.preferredOptionLabel, ignoreCase = true)) {
                    score += 40
                } else {
                    score -= 35
                }
            } else if (letter != null) {
                score += 12
            }
            if (questionScreenRect != null && bounds.top >= questionScreenRect.bottom - 10) {
                score += 30
            }
            if (preferredScreenPoint != null) {
                val (px, py) = preferredScreenPoint
                if (bounds.contains(px.toInt(), py.toInt())) {
                    score += 45
                } else {
                    val dist = abs(bounds.exactCenterX() - px) + abs(bounds.exactCenterY() - py)
                    if (dist < 140f) score += 20
                }
            }
            CandidateNodeMatch(
                label = label,
                node = node,
                boundsInScreen = bounds,
                windowBoundsInScreen = winBounds,
                packageName = node.packageName?.toString(),
                isClickable = clickableUp != null,
                isEnabled = isNodeAndAncestorsEnabled(node),
                isSelectedOrChecked = isNodeOrAncestorSelectedOrChecked(node),
                score = score
            )
        }.sortedByDescending { it.score }
    }

    private fun findLiveNodeForInspection(
        windowsWithRoots: List<Pair<AccessibilityNodeInfo, Rect?>>,
        target: ClickTargetInspection
    ): AccessibilityNodeInfo? {
        val candidates = ArrayList<AccessibilityNodeInfo>()
        for ((root, _) in windowsWithRoots) {
            collectNodesNearBoundsOrSignature(root, target, candidates)
        }
        if (candidates.isEmpty()) return null
        return candidates.minByOrNull { node ->
            val r = Rect()
            node.getBoundsInScreen(r)
            abs(r.centerX() - target.boundsInScreen.centerX()) +
                abs(r.centerY() - target.boundsInScreen.centerY())
        }
    }

    private fun findClosestOptionNodeByBounds(
        windowsWithRoots: List<Pair<AccessibilityNodeInfo, Rect?>>,
        target: AnswerTargetCandidate,
        solution: MathSolveResult.Success,
        questionScreenRect: Rect?,
        overlayScreenRects: List<Rect>
    ): AccessibilityNodeInfo? {
        val spec = AnswerOptionFinder.buildTargetSpec(solution) ?: return null
        val matches = collectScoredNodeMatches(
            windowsWithRoots = windowsWithRoots,
            target = spec,
            questionScreenRect = questionScreenRect,
            overlayScreenRects = overlayScreenRects,
            preferredScreenPoint = target.targetScreenX to target.targetScreenY
        )
        return matches.firstOrNull { m ->
            m.boundsInScreen.contains(target.targetScreenX.toInt(), target.targetScreenY.toInt()) ||
                Rect.intersects(m.boundsInScreen, target.screenBounds)
        }?.node
    }

    private fun collectNodesNearBoundsOrSignature(
        node: AccessibilityNodeInfo,
        target: ClickTargetInspection,
        out: MutableList<AccessibilityNodeInfo>
    ) {
        val visible = runCatching { node.isVisibleToUser }.getOrDefault(false)
        if (!visible) return
        val bounds = Rect()
        if (!runCatching { node.getBoundsInScreen(bounds); true }.getOrDefault(false)) return
        val txt = runCatching { node.text?.toString()?.trim() }.getOrNull().orEmpty()
        val desc = runCatching { node.contentDescription?.toString()?.trim() }.getOrNull().orEmpty()
        val sig = buildNodeSignature(txt.ifEmpty { desc }, bounds, node.packageName?.toString())
        val labelMatches = txt.equals(target.matchedLabel, ignoreCase = true) ||
            desc.equals(target.matchedLabel, ignoreCase = true)
        val centerClose = abs(bounds.centerX() - target.boundsInScreen.centerX()) <= 48 &&
            abs(bounds.centerY() - target.boundsInScreen.centerY()) <= 48
        if (sig == target.nodeSignature || (labelMatches && centerClose)) {
            out.add(node)
        }
        val count = runCatching { node.childCount }.getOrDefault(0)
        for (i in 0 until count) {
            val child = runCatching { node.getChild(i) }.getOrNull() ?: continue
            collectNodesNearBoundsOrSignature(child, target, out)
        }
    }

    private fun buildNodeSignature(label: String, bounds: Rect, pkg: String?): String {
        return "${pkg.orEmpty()}|$label|${bounds.left},${bounds.top},${bounds.right},${bounds.bottom}"
    }

    private fun collectVisibleTexts(node: AccessibilityNodeInfo, out: MutableList<String>) {
        if (!runCatching { node.isVisibleToUser }.getOrDefault(false)) return
        val txt = runCatching { node.text?.toString()?.trim() }.getOrNull()
        if (!txt.isNullOrBlank()) out.add(txt)
        val desc = runCatching { node.contentDescription?.toString()?.trim() }.getOrNull()
        if (!desc.isNullOrBlank() && desc != txt) out.add(desc)
        val count = runCatching { node.childCount }.getOrDefault(0)
        for (i in 0 until count) {
            val child = runCatching { node.getChild(i) }.getOrNull() ?: continue
            collectVisibleTexts(child, out)
        }
    }

    private fun collectExternalAppRootsWithWindows(): List<Pair<AccessibilityNodeInfo, Rect?>> {
        val result = ArrayList<Pair<AccessibilityNodeInfo, Rect?>>(2)
        val windowList = runCatching { windows }.getOrNull().orEmpty()
        for (window in windowList) {
            if (window.type == AccessibilityWindowInfo.TYPE_APPLICATION) {
                val wRoot = runCatching { window.root }.getOrNull() ?: continue
                val pkg = runCatching { wRoot.packageName?.toString() }.getOrNull()
                if (pkg != packageName && !pkg.isNullOrBlank() && !isNonQuizSystemOverlayPackage(pkg)) {
                    val wRect = Rect().also { r -> runCatching { window.getBoundsInScreen(r) } }
                        .takeIf { !it.isEmpty }
                    if (result.none { it.first === wRoot }) {
                        result.add(wRoot to wRect)
                    }
                }
            }
        }
        val active = runCatching { rootInActiveWindow }.getOrNull()
        val activePkg = runCatching { active?.packageName?.toString() }.getOrNull()
        if (active != null && activePkg != packageName && !activePkg.isNullOrBlank() &&
            !isNonQuizSystemOverlayPackage(activePkg) && result.none { it.first === active }
        ) {
            val r = Rect().also { rect -> runCatching { active.getBoundsInScreen(rect) } }.takeIf { !it.isEmpty }
            result.add(active to r)
        }
        return result
    }

    private fun collectMatchingNodes(
        node: AccessibilityNodeInfo,
        windowBounds: Rect?,
        target: TargetAnswerSpec,
        questionScreenRect: Rect?,
        overlayScreenRects: List<Rect>,
        out: MutableList<Triple<String, AccessibilityNodeInfo, Rect?>>
    ) {
        if (!runCatching { node.isVisibleToUser }.getOrDefault(false)) return
        val bounds = Rect()
        if (!runCatching { node.getBoundsInScreen(bounds); true }.getOrDefault(false)) return
        if (isInsideAnyOverlay(bounds, overlayScreenRects)) {
            return
        }

        val text = runCatching { node.text?.toString()?.trim() }.getOrNull().orEmpty()
        val desc = runCatching { node.contentDescription?.toString()?.trim() }.getOrNull().orEmpty()
        var candidateText = when {
            text.isNotEmpty() && AnswerOptionFinder.matchesTarget(text, target) -> text
            desc.isNotEmpty() && AnswerOptionFinder.matchesTarget(desc, target) -> desc
            else -> null
        }

        // Handle option cards whose label ("C =") and value ("24") reside in sibling children of a clickable container
        val count = runCatching { node.childCount }.getOrDefault(0)
        if (candidateText == null && runCatching { node.isClickable }.getOrDefault(false) && count in 2..4) {
            val childTexts = ArrayList<String>(4)
            collectBriefCardTexts(node, childTexts)
            val combined = childTexts.joinToString(" ").trim()
            if (combined.isNotEmpty() && combined.length <= 64 && AnswerOptionFinder.matchesTarget(combined, target)) {
                candidateText = combined
            }
        }

        if (candidateText != null) {
            val insideQuestion = questionScreenRect != null &&
                questionScreenRect.contains(bounds.centerX(), bounds.centerY())
            if (!insideQuestion) {
                out.add(Triple(candidateText, node, windowBounds))
                return
            }
        }

        for (i in 0 until count) {
            val child = runCatching { node.getChild(i) }.getOrNull() ?: continue
            collectMatchingNodes(child, windowBounds, target, questionScreenRect, overlayScreenRects, out)
        }
    }

    private fun collectBriefCardTexts(node: AccessibilityNodeInfo, out: MutableList<String>, depth: Int = 0) {
        if (depth > 2 || out.size >= 4 || !runCatching { node.isVisibleToUser }.getOrDefault(false)) return
        val t = runCatching { node.text?.toString()?.trim() }.getOrNull()
        if (!t.isNullOrEmpty() && t.length <= 40) out.add(t)
        val d = runCatching { node.contentDescription?.toString()?.trim() }.getOrNull()
        if (!d.isNullOrEmpty() && d != t && d.length <= 40) out.add(d)
        val count = runCatching { node.childCount }.getOrDefault(0)
        for (i in 0 until count) {
            val child = runCatching { node.getChild(i) }.getOrNull() ?: continue
            collectBriefCardTexts(child, out, depth + 1)
        }
    }

    private fun isInsideAnyOverlay(bounds: Rect, overlayScreenRects: List<Rect>): Boolean {
        if (overlayScreenRects.isEmpty()) return false
        for (rect in overlayScreenRects) {
            if (rect.contains(bounds.centerX(), bounds.centerY())) return true
            val interLeft = max(rect.left, bounds.left)
            val interTop = max(rect.top, bounds.top)
            val interRight = min(rect.right, bounds.right)
            val interBottom = min(rect.bottom, bounds.bottom)
            if (interLeft < interRight && interTop < interBottom) {
                val interArea = (interRight - interLeft).toLong() * (interBottom - interTop).toLong()
                val boxArea = (bounds.width().toLong() * bounds.height().toLong()).coerceAtLeast(1L)
                if (interArea.toFloat() / boxArea.toFloat() > 0.25f) return true
            }
        }
        return false
    }

    private fun isNodeOrAncestorSelectedOrChecked(node: AccessibilityNodeInfo): Boolean {
        var current: AccessibilityNodeInfo? = node
        var depth = 0
        while (current != null && depth < 5) {
            if (current.isSelected || current.isChecked) return true
            current = current.parent
            depth++
        }
        return false
    }

    private fun isNodeAndAncestorsEnabled(node: AccessibilityNodeInfo): Boolean {
        var current: AccessibilityNodeInfo? = node
        var depth = 0
        while (current != null && depth < 5) {
            if (!current.isEnabled) return false
            current = current.parent
            depth++
        }
        return true
    }

    private fun findClickableNodeUpTree(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        var current: AccessibilityNodeInfo? = node
        var depth = 0
        while (current != null && depth < 6) {
            if (current.isClickable && current.isEnabled) return current
            current = current.parent
            depth++
        }
        return null
    }

    private fun performClickUpTree(node: AccessibilityNodeInfo): Boolean {
        var current: AccessibilityNodeInfo? = node
        var depth = 0
        while (current != null && depth < 6) {
            val clickable = runCatching { current.isClickable && current.isEnabled }.getOrDefault(false)
            if (clickable) {
                if (runCatching { current.performAction(AccessibilityNodeInfo.ACTION_CLICK) }.getOrDefault(false)) {
                    return true
                }
            }
            current = runCatching { current.parent }.getOrNull()
            depth++
        }
        return false
    }

    companion object {
        private const val GESTURE_CALLBACK_TIMEOUT_MS = 800L
    }
}
