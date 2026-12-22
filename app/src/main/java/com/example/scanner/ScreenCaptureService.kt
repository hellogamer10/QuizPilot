package com.example.scanner

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.graphics.PixelFormat
import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.view.WindowManager
import androidx.core.app.NotificationCompat
import com.example.MainActivity
import com.example.MathPilotApp
import com.example.R
import com.example.data.AppSettings
import com.example.knowledge.ApiUsageTracker
import com.example.knowledge.NetworkConnectivityMonitor
import com.example.knowledge.QuizSolverCoordinator
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Foreground service managing user-consented [MediaProjection] screen capture,
 * configurable interval OCR scanning, MainQuestionDetector + fingerprint deduplication,
 * synchronized Online/Offline toggle cancellation, automatic answer selection
 * via [MathPilotAccessibilityService], and the compact floating overlay.
 */
class ScreenCaptureService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val mainHandler = Handler(Looper.getMainLooper())

    private lateinit var app: MathPilotApp
    private val frameProcessor = FrameOcrProcessor()
    private val analysisController = ScreenAnalysisController()
    private var overlayController: FloatingOverlayController? = null

    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null

    private var scanLoopJob: Job? = null
    private var activeSolveJob: Job? = null
    private var activeSelectionJob: Job? = null
    private var settingsJob: Job? = null
    private var snapshotJob: Job? = null
    private var diagnosticsJob: Job? = null
    private var accessibilityJob: Job? = null
    private var hasSyncedInitialAutoSelect: Boolean = false

    private var currentSettings = AppSettings()
    private var isPaused = false
    private var isScanInProgress = false
    private var captureWidth = 720
    private var captureHeight = 1280
    private var displayWidth = 720
    private var displayHeight = 1280
    private var captureDensityDpi = 320

    private var lastSavedSolutionKey: String? = null
    private var pendingForceScan: Boolean = false
    private var lastOcrOutput: OcrExtractionOutput? = null
    private var lastAnswerOcrOutput: OcrExtractionOutput? = null
    private var selectionOverlayView: SelectionOverlayView? = null
    private var selectionOverlayAttached: Boolean = false
    private var selectionJob: Job? = null
    private lateinit var answerSelectionCoordinator: AnswerSelectionCoordinator
    @Volatile
    private var isOverlayPreservedOnPreempt: Boolean = false

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            mainHandler.post {
                handleSystemCaptureStoppedKeepOverlay()
            }
        }

        override fun onCapturedContentResize(width: Int, height: Int) {
            if (width > 0 && height > 0) {
                mainHandler.post {
                    // Always keep physical displayWidth/displayHeight authoritative for tap coordinates;
                    // only resize the MediaProjection capture surface.
                    val metrics = computeDisplayMetrics()
                    displayWidth = metrics.rawWidth
                    displayHeight = metrics.rawHeight
                    resizeCaptureSurface(width, height)
                }
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        app = application as MathPilotApp
        SelectionZoneManager.attach(this)
        ApiUsageTracker.attach(this)
        ensureNotificationChannel()

        answerSelectionCoordinator = AnswerSelectionCoordinator(
            gateway = object : AnswerInteractionGateway {
                override fun isAutoSelectEnabled(): Boolean = currentSettings.autoSelectAnswerEnabled
                override fun isAccessibilityConnected(): Boolean = AccessibilityServiceState.isConnected.value
                override fun isQuizPilotInForeground(): Boolean = app.scannerSessionRepository.isAppInForeground
                override fun getCurrentScreenMetrics(): ScreenMetricsSnapshot {
                    return DisplayBoundsProvider.getScreenMetrics(this@ScreenCaptureService, captureWidth, captureHeight)
                }
                override fun getOverlayVisibleRectsScreen(): List<Rect> {
                    return overlayController?.getOverlayVisibleRectsOnScreen().orEmpty()
                }
                override fun getExternalFocusState(): ExternalFocusState {
                    return AccessibilityServiceState.getExternalFocusState()
                }
                override fun findMatchingAccessibilityOption(
                    solution: com.example.math.MathSolveResult.Success,
                    questionScreenRect: Rect?,
                    overlayScreenRects: List<Rect>,
                    preferredScreenPoint: Pair<Float, Float>?
                ): ClickTargetInspection? {
                    return AccessibilityServiceState.findMatchingOption(
                        solution = solution,
                        questionScreenRect = questionScreenRect,
                        overlayScreenRects = overlayScreenRects,
                        preferredScreenPoint = preferredScreenPoint
                    )
                }
                override suspend fun performNodeClick(target: ClickTargetInspection): Boolean {
                    return AccessibilityServiceState.performNodeClick(target)
                }
                override suspend fun performGestureTap(
                    screenX: Float,
                    screenY: Float,
                    overlayScreenRects: List<Rect>
                ): Boolean {
                    return AccessibilityServiceState.tapAt(screenX, screenY, overlayScreenRects)
                }
                override fun observePostClickState(
                    solution: com.example.math.MathSolveResult.Success,
                    target: AnswerTargetCandidate,
                    questionScreenRect: Rect?,
                    overlayScreenRects: List<Rect>
                ): PostClickWindowObservation {
                    return AccessibilityServiceState.observePostClickState(
                        solution = solution,
                        target = target,
                        questionScreenRect = questionScreenRect,
                        overlayScreenRects = overlayScreenRects
                    )
                }
                override suspend fun checkFrameChangedAfterClick(
                    target: AnswerTargetCandidate,
                    expectedFingerprint: String
                ): ScreenFrameChangeResult {
                    val reader = imageReader ?: return ScreenFrameChangeResult.UNAVAILABLE
                    val verifyImg = runCatching { reader.acquireLatestImage() }.getOrNull()
                        ?: return ScreenFrameChangeResult.UNAVAILABLE
                    return try {
                        when (frameProcessor.hasFrameChangedSinceLastScan(verifyImg)) {
                            true -> ScreenFrameChangeResult.CHANGED
                            false -> ScreenFrameChangeResult.UNCHANGED
                            null -> ScreenFrameChangeResult.UNAVAILABLE
                        }
                    } finally {
                        runCatching { verifyImg.close() }
                    }
                }
            },
            analysisController = analysisController,
            onDiagnosticUpdated = { diag ->
                app.scannerSessionRepository.updateAutoSelectDiagnostic(diag)
            }
        )

        AccessibilityServiceState.setFocusChangedListener { focusState ->
            if (!focusState.isExternalAppFocused || app.scannerSessionRepository.isAppInForeground) {
                answerSelectionCoordinator.onTargetFocusLost(focusState.focusedPackage)
                activeSelectionJob?.cancel()
            }
        }

        overlayController = FloatingOverlayController(
            context = this,
            onScanNow = { triggerSingleScan(forceScan = true, forceFresh = false) },
            onTogglePause = { togglePause() },
            onToggleOnlineOffline = { toggleOnlineOfflineMode() },
            onToggleAutoSelect = { toggleAutoSelectFromOverlay() },
            onQuestionAreaPressed = { handleAreaButtonPress(SelectionAreaRole.QUESTION) },
            onAnswerAreaPressed = { handleAreaButtonPress(SelectionAreaRole.ANSWER) },
            onEditAreaPressed = {
                SelectionZoneManager.enterEditMode()
                syncSelectionOverlayWindow()
            },
            onRetryFailed = {
                answerSelectionCoordinator.resetFingerprintState(null)
                triggerSingleScan(forceScan = true, forceFresh = true)
            },
            onCloseOverlay = { stopAllAndFinish() },
            onDismissPopup = { app.scannerSessionRepository.dismissAnswerPopup() }
        )

        selectionJob = serviceScope.launch {
            combine(
                SelectionController.questionZone,
                SelectionController.answerZone
            ) { q, a -> q to a }.collectLatest { (qZone, aZone) ->
                app.scannerSessionRepository.updateSelectionModes(
                    questionMode = qZone?.mode ?: SelectionMode.NONE,
                    answerMode = aZone?.mode ?: SelectionMode.NONE
                )
                lastOcrOutput = null
                lastAnswerOcrOutput = null
                frameProcessor.resetDeduplication()
                SelectionController.snapshot(DisplayBoundsProvider.getScreenMetrics(this@ScreenCaptureService))
                syncSelectionOverlayWindow()
            }
        }

        diagnosticsJob = serviceScope.launch {
            CoordinateDiagnosticsState.state.collectLatest { diag ->
                selectionOverlayView?.updateDiagnostics(diag)
                if (diag.enabled && selectionOverlayView == null &&
                    (mediaProjection != null || isOverlayPreservedOnPreempt)
                ) {
                    syncSelectionOverlayWindow()
                }
            }
        }

        settingsJob = serviceScope.launch {
            app.settingsRepository.settingsFlow.collectLatest { settings ->
                val intervalChanged = currentSettings.scanIntervalSeconds != settings.scanIntervalSeconds
                val modeChanged = currentSettings.offlineOnlyMode != settings.offlineOnlyMode
                val diagChanged = currentSettings.coordinateDiagnosticsEnabled != settings.coordinateDiagnosticsEnabled
                val autoSelectChanged = currentSettings.autoSelectAnswerEnabled != settings.autoSelectAnswerEnabled
                currentSettings = settings
                app.aiProviderManager.refreshStates(settings)
                if (diagChanged || CoordinateDiagnosticsState.enabled.value != settings.coordinateDiagnosticsEnabled) {
                    CoordinateDiagnosticsState.setEnabled(settings.coordinateDiagnosticsEnabled)
                }

                val connected = NetworkConnectivityMonitor.isConnected(this@ScreenCaptureService)
                app.scannerSessionRepository.setModeAndConnectivity(settings.offlineOnlyMode, connected)

                if (!hasSyncedInitialAutoSelect || autoSelectChanged) {
                    hasSyncedInitialAutoSelect = true
                    answerSelectionCoordinator.onAutoSelectToggled(settings.autoSelectAnswerEnabled)
                    if (!settings.autoSelectAnswerEnabled) {
                        activeSelectionJob?.cancel()
                        activeSelectionJob = null
                    }
                } else if (!settings.autoSelectAnswerEnabled &&
                    app.scannerSessionRepository.snapshot.value.autoSelectStatus != AutoSelectStatus.DISABLED
                ) {
                    answerSelectionCoordinator.onAutoSelectToggled(false)
                }

                if (modeChanged) {
                    activeSolveJob?.cancel()
                    activeSolveJob = null
                    answerSelectionCoordinator.onAnswerInvalidated("Solver mode switched")
                    activeSelectionJob?.cancel()
                    activeSelectionJob = null
                    frameProcessor.resetDeduplication()
                }

                overlayController?.setHapticsEnabled(settings.hapticFeedbackEnabled)
                if (settings.overlayEnabled && (mediaProjection != null || isOverlayPreservedOnPreempt)) {
                    val shown = overlayController?.show() == true
                    app.scannerSessionRepository.setOverlayVisible(shown)
                    syncSelectionOverlayWindow()
                } else if (!settings.overlayEnabled) {
                    overlayController?.hide()
                    removeSelectionOverlayWindow()
                    app.scannerSessionRepository.setOverlayVisible(false)
                } else if (diagChanged) {
                    syncSelectionOverlayWindow()
                }
                if (intervalChanged && mediaProjection != null && !isPaused) {
                    restartPeriodicLoop()
                    updateNotification()
                }
            }
        }

        snapshotJob = serviceScope.launch {
            app.scannerSessionRepository.snapshot.collectLatest { snap ->
                overlayController?.updateState(snap)
            }
        }

        accessibilityJob = serviceScope.launch {
            AccessibilityServiceState.isConnected.collectLatest { connected ->
                if (!currentSettings.autoSelectAnswerEnabled) return@collectLatest
                val curStatus = app.scannerSessionRepository.snapshot.value.autoSelectStatus
                if (connected) {
                    if (curStatus == AutoSelectStatus.NEEDS_PERMISSION ||
                        curStatus == AutoSelectStatus.DISABLED
                    ) {
                        answerSelectionCoordinator.onAutoSelectToggled(true)
                    }
                } else if (curStatus != AutoSelectStatus.DISABLED) {
                    answerSelectionCoordinator.onAutoSelectToggled(true)
                }
            }
        }
    }

    private fun handleAreaButtonPress(role: SelectionAreaRole) {
        val outcome = SelectionZoneManager.onAreaButtonPressed(role)
        when (outcome) {
            SelectButtonPressOutcome.OpenDrawMode -> {
                syncSelectionOverlayWindow()
                android.widget.Toast.makeText(
                    this,
                    "Draw ${role.displayLabel} (${role.shortCode}), then pick Permanent (Green) or Temporary (Red).",
                    android.widget.Toast.LENGTH_SHORT
                ).show()
            }
            is SelectButtonPressOutcome.FirstPressArmed -> {
                android.widget.Toast.makeText(
                    this,
                    "Press ${role.shortCode} again to clear ${outcome.mode.displayLabel} area.",
                    android.widget.Toast.LENGTH_SHORT
                ).show()
            }
            is SelectButtonPressOutcome.ClearedZone -> {
                syncSelectionOverlayWindow()
                android.widget.Toast.makeText(
                    this,
                    "${role.shortCode} ${outcome.previousMode.displayLabel} area cleared.",
                    android.widget.Toast.LENGTH_SHORT
                ).show()
            }
        }
    }

    private fun syncSelectionOverlayWindow() {
        val questionZone = SelectionController.getQuestionZone()
        val answerZone = SelectionController.getAnswerZone()
        val activeRole = SelectionController.activeDrawRole.value
        val drawMode = SelectionController.isDrawModeActive.value
        val editMode = SelectionController.isEditModeActive.value
        val diagEnabled = CoordinateDiagnosticsState.enabled.value
        val shouldShow = (questionZone != null || answerZone != null || drawMode || editMode || diagEnabled) &&
            currentSettings.overlayEnabled &&
            android.provider.Settings.canDrawOverlays(this)

        if (!shouldShow) {
            removeSelectionOverlayWindow()
            return
        }

        val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val interactive = drawMode || editMode
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }
        val baseFlags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
            WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED
        val flags = (if (interactive) baseFlags else (baseFlags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE)) and
            WindowManager.LayoutParams.FLAG_SECURE.inv()
        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            type,
            flags,
            PixelFormat.TRANSLUCENT
        ).apply {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }

        val existing = selectionOverlayView
        val newlyAdded: Boolean
        if (existing == null) {
            val created = SelectionOverlayView(
                context = this,
                onModeChosen = { role, rect, sw, sh, mode ->
                    val currentFp = app.scannerSessionRepository.snapshot.value.latestResult?.fingerprint
                    SelectionController.setSelectionFromScreenRect(rect, sw, sh, mode, currentFp, role = role)
                    frameProcessor.resetDeduplication()
                    syncSelectionOverlayWindow()
                },
                onEditSaved = { role, rect, sw, sh ->
                    SelectionController.updateSelectionRect(rect, sw, sh, role)
                    SelectionController.exitInteractiveModes()
                    frameProcessor.resetDeduplication()
                    syncSelectionOverlayWindow()
                },
                onCancelled = {
                    SelectionController.exitInteractiveModes()
                    syncSelectionOverlayWindow()
                }
            )
            created.updateState(questionZone, answerZone, activeRole, drawMode, editMode)
            created.updateDiagnostics(CoordinateDiagnosticsState.state.value)
            selectionOverlayView = created
            selectionOverlayAttached = runCatching { wm.addView(created, lp); true }.getOrDefault(false)
            newlyAdded = selectionOverlayAttached
        } else {
            existing.updateState(questionZone, answerZone, activeRole, drawMode, editMode)
            existing.updateDiagnostics(CoordinateDiagnosticsState.state.value)
            if (selectionOverlayAttached) {
                runCatching { wm.updateViewLayout(existing, lp) }
                newlyAdded = false
            } else {
                selectionOverlayAttached = runCatching { wm.addView(existing, lp); true }.getOrDefault(false)
                newlyAdded = selectionOverlayAttached
            }
        }

        // CRITICAL Z-ORDER FIX:
        // Whenever the selection/diagnostics window is added above the floating bar window,
        // re-raise the interactive FloatingOverlayController strictly on TOP so taps on the
        // bar buttons are never intercepted or obscured by a full-screen window above them.
        if (newlyAdded && !interactive) {
            overlayController?.bringToFrontInWindowManager()
        }
    }

    private fun removeSelectionOverlayWindow() {
        val view = selectionOverlayView ?: return
        if (selectionOverlayAttached) {
            val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
            runCatching { wm.removeView(view) }
        }
        selectionOverlayAttached = false
        selectionOverlayView = null
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START_CAPTURE -> {
                val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
                val resultData: Intent? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(EXTRA_RESULT_DATA)
                }
                if (resultCode == Activity.RESULT_OK && resultData != null) {
                    beginForegroundWithProjection(resultCode, resultData)
                } else {
                    app.scannerSessionRepository.publishFailure("Screen capture permission was not granted.")
                    stopSelf()
                }
            }
            ACTION_SCAN_NOW -> triggerSingleScan(forceScan = true, forceFresh = true)
            ACTION_PAUSE -> setPaused(true)
            ACTION_RESUME -> setPaused(false)
            ACTION_TOGGLE_PAUSE -> togglePause()
            ACTION_TOGGLE_OFFLINE_ONLINE -> toggleOnlineOfflineMode()
            ACTION_SHOW_OVERLAY -> {
                val shown = overlayController?.show() == true
                app.scannerSessionRepository.setOverlayVisible(shown)
            }
            ACTION_HIDE_OVERLAY -> {
                overlayController?.hide()
                app.scannerSessionRepository.setOverlayVisible(false)
            }
            ACTION_STOP -> stopAllAndFinish()
        }
        return START_NOT_STICKY
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        overlayController?.clampPositionToScreen()
        syncSelectionOverlayWindow()
        isConfigurationChanged()
        if (mediaProjection != null) {
            val metrics = computeDisplayMetrics()
            displayWidth = metrics.rawWidth
            displayHeight = metrics.rawHeight
            if (metrics.captureWidth != captureWidth || metrics.captureHeight != captureHeight) {
                captureDensityDpi = metrics.densityDpi
                resizeCaptureSurface(metrics.rawWidth, metrics.rawHeight)
            }
        }
    }

    private fun isConfigurationChanged() {
        answerSelectionCoordinator.onAnswerInvalidated("Screen configuration changed")
        activeSelectionJob?.cancel()
        activeSelectionJob = null
    }

    @Deprecated("Deprecated in Android API, retained for low-RAM devices")
    override fun onLowMemory() {
        super.onLowMemory()
        lastOcrOutput = null
        frameProcessor.release()
        app.scannerSessionRepository.trimTransientState()
    }

    internal fun toggleAutoSelectFromOverlay() {
        val a11yConnected = AccessibilityServiceState.isConnected.value
        val snapshotStatus = app.scannerSessionRepository.snapshot.value.autoSelectStatus
        if (currentSettings.autoSelectAnswerEnabled &&
            (!a11yConnected || snapshotStatus == AutoSelectStatus.NEEDS_PERMISSION)
        ) {
            openAccessibilitySettingsFromService()
            return
        }

        val nextAuto = !currentSettings.autoSelectAnswerEnabled
        currentSettings = currentSettings.copy(autoSelectAnswerEnabled = nextAuto)
        answerSelectionCoordinator.onAutoSelectToggled(nextAuto)
        if (!nextAuto) {
            activeSelectionJob?.cancel()
            activeSelectionJob = null
        }
        serviceScope.launch {
            app.settingsRepository.setAutoSelectAnswerEnabled(nextAuto)
        }
        if (nextAuto && !a11yConnected) {
            openAccessibilitySettingsFromService()
        }
    }

    private fun openAccessibilitySettingsFromService() {
        val a11yIntent = Intent(android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK
        }
        val started = runCatching { startActivity(a11yIntent); true }.getOrDefault(false)
        if (started) {
            val msg = if (AccessibilityServiceState.isEnabledInSettings(this)) {
                "QuizPilot Auto-Select is enabled in Settings but disconnected—toggle it OFF then ON, or Allow Restricted Settings in App Info."
            } else {
                "Turn on \"QuizPilot Auto-Select\". On Android 13+, first open App Info -> ⋮ -> Allow restricted settings if blocked."
            }
            android.widget.Toast.makeText(this, msg, android.widget.Toast.LENGTH_LONG).show()
        }
    }

    private fun toggleOnlineOfflineMode() {
        val nextOffline = !currentSettings.offlineOnlyMode
        currentSettings = currentSettings.copy(offlineOnlyMode = nextOffline)
        OverlayTouchDiagnostics.record(
            FloatingOverlayController.CTRL_MODE_TOGGLE,
            "SERVICE_ACTION",
            consumed = true,
            detail = "nextOffline=$nextOffline"
        )
        activeSolveJob?.cancel()
        activeSolveJob = null
        answerSelectionCoordinator.onAnswerInvalidated("Solver mode switched")
        activeSelectionJob?.cancel()
        activeSelectionJob = null
        frameProcessor.resetDeduplication()
        val connected = NetworkConnectivityMonitor.isConnected(this)
        app.scannerSessionRepository.setModeAndConnectivity(nextOffline, connected)
        serviceScope.launch {
            app.settingsRepository.setOfflineOnlyMode(nextOffline)
        }
    }

    private fun beginForegroundWithProjection(resultCode: Int, resultData: Intent) {
        isOverlayPreservedOnPreempt = false
        val notification = buildNotification()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }

        releaseCaptureResources()
        lastSavedSolutionKey = null
        answerSelectionCoordinator.resetFingerprintState(null)
        frameProcessor.resetDeduplication()

        val mgr = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val projection = mgr.getMediaProjection(resultCode, resultData)
        if (projection == null) {
            app.scannerSessionRepository.publishFailure("Unable to initialize MediaProjection.")
            stopAllAndFinish()
            return
        }

        mediaProjection = projection
        projection.registerCallback(projectionCallback, mainHandler)

        val metrics = computeDisplayMetrics()
        displayWidth = metrics.rawWidth
        displayHeight = metrics.rawHeight
        captureWidth = metrics.captureWidth
        captureHeight = metrics.captureHeight
        captureDensityDpi = metrics.densityDpi
        setupVirtualDisplay(projection, captureWidth, captureHeight, captureDensityDpi)

        isPaused = false
        app.scannerSessionRepository.setCaptureActive(active = true, paused = false)

        if (currentSettings.overlayEnabled) {
            val shown = overlayController?.show() == true
            app.scannerSessionRepository.setOverlayVisible(shown)
        }

        restartPeriodicLoop(initialDelayMs = 800L, forceFirst = true)
    }

    private fun setupVirtualDisplay(
        projection: MediaProjection,
        width: Int,
        height: Int,
        dpi: Int
    ) {
        imageReader?.close()
        val reader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2)
        imageReader = reader
        virtualDisplay = projection.createVirtualDisplay(
            "QuizPilotCapture",
            width,
            height,
            dpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            reader.surface,
            null,
            mainHandler
        )
    }

    private fun resizeCaptureSurface(rawWidth: Int, rawHeight: Int) {
        val projection = mediaProjection ?: return
        val (boundedW, boundedH) = boundResolution(rawWidth, rawHeight)
        if (boundedW == captureWidth && boundedH == captureHeight) return
        captureWidth = boundedW
        captureHeight = boundedH

        virtualDisplay?.release()
        virtualDisplay = null
        setupVirtualDisplay(projection, boundedW, boundedH, captureDensityDpi)
        frameProcessor.resetDeduplication()
    }

    private data class DisplaySizeMetrics(
        val rawWidth: Int,
        val rawHeight: Int,
        val captureWidth: Int,
        val captureHeight: Int,
        val densityDpi: Int
    )

    private fun computeDisplayMetrics(): DisplaySizeMetrics {
        val snap = DisplayBoundsProvider.getScreenMetrics(this)
        val (bw, bh) = boundResolution(snap.rawWidthPx, snap.rawHeightPx)
        CoordinateDiagnosticsState.updateScreenMetrics(
            snap.copy(captureWidthPx = bw, captureHeightPx = bh)
        )
        return DisplaySizeMetrics(snap.rawWidthPx, snap.rawHeightPx, bw, bh, snap.densityDpi)
    }

    private fun boundResolution(w: Int, h: Int): Pair<Int, Int> {
        val maxDim = maxOf(w, h)
        val cap = FrameOcrProcessor.MAX_CAPTURE_EDGE_PX
        if (maxDim <= cap) return w.coerceAtLeast(1) to h.coerceAtLeast(1)
        val scale = cap.toFloat() / maxDim.toFloat()
        return (w * scale).toInt().coerceAtLeast(1) to (h * scale).toInt().coerceAtLeast(1)
    }

    private fun restartPeriodicLoop(initialDelayMs: Long = 550L, forceFirst: Boolean = false) {
        scanLoopJob?.cancel()
        scanLoopJob = serviceScope.launch {
            delay(initialDelayMs)
            var nextForce = forceFirst
            while (isActive && !isPaused && mediaProjection != null) {
                val restartImmediatelyFromStart = performScanCycle(forceScan = nextForce, forceFresh = false)
                nextForce = restartImmediatelyFromStart
                val waitMs = if (restartImmediatelyFromStart) {
                    550L
                } else {
                    currentSettings.scanIntervalSeconds * 1000L
                }
                delay(waitMs)
            }
        }
    }

    private fun triggerSingleScan(forceScan: Boolean, forceFresh: Boolean) {
        if (mediaProjection == null) {
            OverlayTouchDiagnostics.record(
                FloatingOverlayController.CTRL_SCAN_NOW,
                "ACTION_SKIPPED",
                consumed = true,
                detail = "mediaProjection=null"
            )
            app.scannerSessionRepository.updateStatus(
                ScannerStatus.READY,
                "Tap Start Scanning to grant screen capture permission."
            )
            return
        }
        if (isScanInProgress) {
            pendingForceScan = true
            OverlayTouchDiagnostics.record(
                FloatingOverlayController.CTRL_SCAN_NOW,
                "ACTION_QUEUED",
                consumed = true,
                detail = "scan_in_progress"
            )
            return
        }
        serviceScope.launch {
            if (forceFresh) {
                frameProcessor.resetDeduplication()
            }
            val restartFromStart = performScanCycle(forceScan = forceScan, forceFresh = forceFresh)
            if (restartFromStart && !isPaused) {
                restartPeriodicLoop(initialDelayMs = 550L, forceFirst = true)
            }
        }
    }

    private suspend fun performScanCycle(forceScan: Boolean, forceFresh: Boolean): Boolean {
        val reader = imageReader ?: run {
            if (forceScan) {
                OverlayTouchDiagnostics.record(
                    FloatingOverlayController.CTRL_SCAN_NOW,
                    "ACTION_SKIPPED",
                    consumed = true,
                    detail = "imageReader=null"
                )
            }
            return false
        }
        if (isPaused && !forceScan) return false
        if (isScanInProgress) {
            if (forceScan) pendingForceScan = true
            return false
        }

        // Keep live connectivity status synced
        val connected = NetworkConnectivityMonitor.isConnected(this)
        app.scannerSessionRepository.setModeAndConnectivity(currentSettings.offlineOnlyMode, connected)

        // Do not scan QuizPilot's own UI while the user is looking at QuizPilot
        if (app.scannerSessionRepository.isAppInForeground && !forceScan) {
            app.scannerSessionRepository.updateStatus(
                ScannerStatus.SCANNING,
                "Switch to another app to scan math or quiz questions on screen."
            )
            return false
        }

        if (forceScan) {
            app.scannerSessionRepository.updateStatus(ScannerStatus.RECOGNISING)
        }

        var image = try {
            reader.acquireLatestImage()
        } catch (_: Exception) {
            null
        }
        if (image == null && forceScan) {
            repeat(2) {
                delay(65L)
                image = runCatching { reader.acquireLatestImage() }.getOrNull()
                if (image != null) return@repeat
            }
        }
        val questionZone = SelectionController.getQuestionZone()
        val answerZone = SelectionController.getAnswerZone()
        val selectionIdentityKey = SelectionZoneManager.combinedIdentityKey()
        val screenMetrics = DisplayBoundsProvider.getScreenMetrics(this, captureWidth, captureHeight)
        SelectionController.snapshot(screenMetrics)

        // Reuse the last captured OCR results on static quiz screens when the user taps Scan Now.
        val canReuseCachedFrame = image == null && forceScan && lastOcrOutput != null
        val cachedQuestionFallback = if (canReuseCachedFrame) lastOcrOutput else null
        val cachedAnswerFallback = if (canReuseCachedFrame) lastAnswerOcrOutput else null
        if (image == null && cachedQuestionFallback == null) {
            if (forceScan) {
                OverlayTouchDiagnostics.record(
                    FloatingOverlayController.CTRL_SCAN_NOW,
                    "ACTION_SKIPPED",
                    consumed = true,
                    detail = "no_image_available"
                )
                app.scannerSessionRepository.updateStatus(
                    if (isPaused) ScannerStatus.PAUSED else ScannerStatus.SCANNING,
                    "Waiting for fresh screen frame..."
                )
            }
            return false
        }

        isScanInProgress = true
        var preparedFrame: PreparedCapturedFrame? = null
        try {
            if (!forceScan) {
                app.scannerSessionRepository.updateStatus(ScannerStatus.RECOGNISING)
            }

            var overlayBitmapRects: List<Rect> = emptyList()
            val questionOcr = if (image != null) {
                val activeImage = image
                val overlaySnapshot = OverlayBoundsSnapshot(
                    rootBoundsScreen = overlayController?.getOverlayBoundsOnScreen(),
                    visibleRectsScreen = overlayController?.getOverlayVisibleRectsOnScreen().orEmpty(),
                    isVisible = overlayController?.rootContainer != null
                )
                overlayBitmapRects = analysisController.mapOverlayScreenRectsToBitmap(
                    overlayBounds = overlaySnapshot,
                    bitmapWidth = captureWidth,
                    bitmapHeight = captureHeight,
                    metrics = screenMetrics
                )

                val frame = try {
                    withContext(Dispatchers.Default) {
                        frameProcessor.prepareCapturedFrame(
                            image = activeImage,
                            forceScan = forceScan,
                            overlayRectsInBitmap = overlayBitmapRects,
                            selectionIdentityKey = selectionIdentityKey
                        )
                    }
                } finally {
                    // Close MediaProjection Image immediately so buffer slots stay free
                    runCatching { activeImage.close() }
                    image = null
                }

                if (frame.skippedDuplicate) {
                    app.scannerSessionRepository.updateStatus(
                        if (isPaused) ScannerStatus.PAUSED else ScannerStatus.SCANNING
                    )
                    return false
                }

                preparedFrame = frame
                // Stage 1: OCR strictly the Question Area (QA) FIRST before solving or scanning Answer Area.
                val qRes = withContext(Dispatchers.Default) {
                    frameProcessor.runQuestionAreaOcr(
                        frame = frame,
                        questionZone = questionZone,
                        overlayRectsInBitmap = overlayBitmapRects
                    )
                }
                lastOcrOutput = qRes
                qRes
            } else {
                cachedQuestionFallback!!.copy(skippedDuplicate = false)
            }

            app.scannerSessionRepository.updateOcrMetadata(
                confidence = questionOcr.averageConfidence,
                warning = questionOcr.mathValidationWarning,
                needsConfirmation = questionOcr.needsUserConfirmation
            )

            // If QA was explicitly bounded and NOTHING was read inside QA, stop without scanning AA.
            if (questionZone != null && questionOcr.lines.isEmpty()) {
                answerSelectionCoordinator.onAnswerInvalidated("No question detected inside QA selection area")
                activeSelectionJob?.cancel()
                activeSelectionJob = null
                app.scannerSessionRepository.publishAnswerNotHere()
                return false
            }

            // Stage 2: Calculate the answer from Question Area OCR BEFORE touching Answer Area.
            app.scannerSessionRepository.updateStatus(ScannerStatus.SOLVING)
            val settingsSnapshot = currentSettings
            val solveDispatcher = if (settingsSnapshot.offlineOnlyMode) Dispatchers.Default else Dispatchers.IO

            activeSolveJob?.cancel()
            val outcome = coroutineScope {
                val deferred = async(solveDispatcher) {
                    QuizSolverCoordinator.solveFromOcrLines(
                        lines = questionOcr.lines,
                        frameWidth = questionOcr.bitmapWidth,
                        frameHeight = questionOcr.bitmapHeight,
                        lineConfidences = questionOcr.lineConfidences,
                        selectedSubjectOverride = settingsSnapshot.selectedSubject,
                        offlineOnlyMode = settingsSnapshot.offlineOnlyMode,
                        angleUnitDegrees = settingsSnapshot.angleUnitDegrees,
                        context = this@ScreenCaptureService,
                        settings = settingsSnapshot,
                        historyRepository = app.historyRepository,
                        aiProviderManager = app.aiProviderManager,
                        forceFresh = forceFresh,
                        respectSelectionBounds = questionZone != null,
                        selectionZoneKey = selectionIdentityKey
                    )
                }
                activeSolveJob = deferred
                try {
                    deferred.await()
                } finally {
                    if (activeSolveJob === deferred) activeSolveJob = null
                }
            }

            // Discard if mode switched while waiting
            if (settingsSnapshot.offlineOnlyMode != currentSettings.offlineOnlyMode) {
                return false
            }

            when (outcome) {
                is QuizSolverCoordinator.OcrSolveOutcome.Solved -> {
                    val best = outcome.candidates.firstOrNull() ?: return false
                    // Auto-reset Temporary (red) QA/AA zones independently on a genuinely new question fingerprint.
                    // Permanent (green) zones never auto-reset.
                    val autoClearedTemp = SelectionZoneManager.onQuestionFingerprintDetected(best.solution.fingerprint)
                    if (autoClearedTemp) {
                        syncSelectionOverlayWindow()
                    }
                    val effectiveQZone = SelectionController.getQuestionZone()
                    val effectiveAZone = SelectionController.getAnswerZone()
                    answerSelectionCoordinator.onQuestionChanged(best.solution.fingerprint)

                    // Stage 3: ONLY AFTER calculating the answer, OCR the Answer Area (AA) and match!
                    val answerOcr = if (preparedFrame != null) {
                        withContext(Dispatchers.Default) {
                            frameProcessor.runAnswerAreaOcr(
                                frame = preparedFrame,
                                answerZone = effectiveAZone,
                                questionZone = effectiveQZone,
                                primaryQuestionBox = best.boundingBox,
                                overlayRectsInBitmap = overlayBitmapRects
                            )
                        }.also { lastAnswerOcrOutput = it }
                    } else {
                        cachedAnswerFallback
                    }

                    val combinedOcr = if (answerOcr != null) {
                        FrameOcrProcessor.mergeQuestionAndAnswersPasses(
                            pass1Question = questionOcr,
                            pass2Answers = answerOcr,
                            primaryQuestionBox = if (effectiveAZone != null) null else best.boundingBox
                        )
                    } else {
                        questionOcr
                    }

                    if (answerOcr != null) {
                        OverlayTouchDiagnostics.record(
                            "ocr_two_pass",
                            "STAGE2_ANSWER_AREA",
                            consumed = true,
                            detail = "aaZone=${effectiveAZone != null},aaLines=${answerOcr.lines.size},aaTokens=${answerOcr.answerTokens.size}"
                        )
                    }

                    val overlayRects = overlayController?.getOverlayVisibleRectsOnScreen().orEmpty()
                    val finderQuestionBox = if (effectiveAZone != null) null else best.boundingBox
                    val optionTokensForSelection = if (effectiveAZone != null && answerOcr != null) {
                        answerOcr.answerTokens
                    } else {
                        combinedOcr.answerTokens
                    }

                    if (effectiveAZone != null || effectiveQZone != null) {
                        val activeMatchZone = effectiveAZone ?: effectiveQZone!!
                        val distinctOptionCount = AnswerOptionFinder.countDistinctOptionCandidates(
                            tokens = optionTokensForSelection,
                            questionBox = finderQuestionBox
                        )
                        val aaNonEmptyLineCount = if (effectiveAZone != null) {
                            answerOcr?.lines?.size ?: 0
                        } else 0
                        val hasInspectableOptions = distinctOptionCount >= 1 || aaNonEmptyLineCount >= 1
                        val ocrOptionMatch = if (hasInspectableOptions) {
                            AnswerOptionFinder.findBestAnswerOption(
                                solution = best.solution,
                                questionBox = finderQuestionBox,
                                tokens = optionTokensForSelection,
                                bitmapWidth = combinedOcr.bitmapWidth,
                                bitmapHeight = combinedOcr.bitmapHeight,
                                screenWidth = screenMetrics.rawWidthPx,
                                screenHeight = screenMetrics.rawHeightPx,
                                overlayScreenRects = overlayRects
                            )
                        } else null

                        val a11yZoneMatch = if (ocrOptionMatch == null && AccessibilityServiceState.isConnected.value) {
                            val qScreenRect = finderQuestionBox?.let {
                                CoordinateConverter.bitmapRectToScreenRect(
                                    bitmapRect = it,
                                    bitmapWidth = combinedOcr.bitmapWidth,
                                    bitmapHeight = combinedOcr.bitmapHeight,
                                    metrics = screenMetrics
                                )
                            }
                            AccessibilityServiceState.findMatchingOption(
                                solution = best.solution,
                                questionScreenRect = qScreenRect,
                                overlayScreenRects = overlayRects,
                                preferredScreenPoint = null
                            )?.takeIf { inspection ->
                                activeMatchZone.overlaps(
                                    other = inspection.boundsInScreen,
                                    screenWidth = screenMetrics.rawWidthPx,
                                    screenHeight = screenMetrics.rawHeightPx
                                )
                            }
                        } else null

                        if ((distinctOptionCount >= 2 || aaNonEmptyLineCount >= 2) &&
                            ocrOptionMatch == null &&
                            a11yZoneMatch == null
                        ) {
                            answerSelectionCoordinator.onAnswerInvalidated(
                                "Calculated answer not present inside selected Answer Area"
                            )
                            activeSelectionJob?.cancel()
                            activeSelectionJob = null
                            app.scannerSessionRepository.publishAnswerNotHere(
                                evaluatedSummary = "${best.solution.interpretedExpression} = ${best.solution.answer}"
                            )
                            return false
                        }
                    }

                    val prevSnap = app.scannerSessionRepository.snapshot.value
                    val sameDismissedQuestion = !forceScan && !forceFresh &&
                        prevSnap.isPopupDismissed &&
                        prevSnap.latestResult?.fingerprint != null &&
                        prevSnap.latestResult.fingerprint == best.solution.fingerprint &&
                        prevSnap.latestResult.answer == best.solution.answer
                    if (sameDismissedQuestion) {
                        return false
                    }

                    val highlights = outcome.candidates.map { it.solution.interpretedExpression }
                    val a11yConnected = AccessibilityServiceState.isConnected.value
                    val hintIfNoA11y = if (currentSettings.autoSelectAnswerEnabled && !a11yConnected) {
                        "Enable \"QuizPilot Auto-Select\" in Accessibility settings to tap answers automatically."
                    } else {
                        null
                    }
                    app.scannerSessionRepository.publishSolution(best.solution, highlights, hintIfNoA11y)

                    val solutionKey = "${best.solution.fingerprint ?: best.solution.interpretedExpression}=${best.solution.answer}"
                    if (currentSettings.saveHistoryEnabled && !best.solution.fromCache && solutionKey != lastSavedSolutionKey) {
                        lastSavedSolutionKey = solutionKey
                        app.historyRepository.saveSolution(best.solution)
                    }

                    if (forceFresh) {
                        answerSelectionCoordinator.resetFingerprintState(best.solution.fingerprint)
                    }

                    val primaryStemConf = best.rawText.lines()
                        .map { it.trim() }
                        .filter { it.isNotEmpty() }
                        .mapNotNull { line ->
                            val c = questionOcr.lineConfidences[line]
                            val hasContent = line.any { it.isDigit() } || line.contains('÷') || line.contains('?')
                            if (c != null && hasContent) c else null
                        }
                        .maxOrNull()
                        ?: best.solution.confidence
                        ?: questionOcr.lineConfidences[best.rawText]
                    val hasValidatorIssue = questionOcr.hasAmbiguousOperator || !questionOcr.mathValidationWarning.isNullOrBlank()
                    val isCleanExplicitDivision = !hasValidatorIssue &&
                        best.solution.verificationStatus == com.example.knowledge.VerificationStatus.LOCAL_DETERMINISTIC &&
                        (best.rawText.contains('÷') || best.solution.originalRecognizedExpression?.contains('÷') == true) &&
                        !questionOcr.originalRecognizedLines.any { it.contains(':') }
                    val resolvedOcrConf = when {
                        !hasValidatorIssue && primaryStemConf != null && primaryStemConf > questionOcr.averageConfidence ->
                            primaryStemConf
                        isCleanExplicitDivision && (primaryStemConf ?: questionOcr.averageConfidence) >= 0.58f ->
                            maxOf(primaryStemConf ?: questionOcr.averageConfidence, questionOcr.averageConfidence, 0.78f)
                        else -> questionOcr.averageConfidence
                    }
                    val resolvedNeedsConfirm = hasValidatorIssue ||
                        (questionOcr.needsUserConfirmation && resolvedOcrConf < MathOcrValidator.CONFIRMATION_THRESHOLD)
                    val resolvedLowConf = hasValidatorIssue ||
                        (questionOcr.isLowConfidence && resolvedOcrConf < MathOcrValidator.LOW_CONFIDENCE_THRESHOLD)

                    if (!resolvedNeedsConfirm && resolvedOcrConf > questionOcr.averageConfidence) {
                        app.scannerSessionRepository.updateOcrMetadata(
                            confidence = resolvedOcrConf,
                            warning = questionOcr.mathValidationWarning,
                            needsConfirmation = false
                        )
                    }

                    val selectionInput = SelectionInputSnapshot(
                        solution = best.solution,
                        ocrLines = combinedOcr.lines,
                        answerTokens = optionTokensForSelection,
                        questionBoxInBitmap = finderQuestionBox,
                        bitmapWidth = combinedOcr.bitmapWidth,
                        bitmapHeight = combinedOcr.bitmapHeight,
                        ocrAverageConfidence = resolvedOcrConf,
                        isOcrLowConfidence = resolvedLowConf,
                        needsUserConfirmation = resolvedNeedsConfirm,
                        hasAmbiguousOperator = questionOcr.hasAmbiguousOperator,
                        isAnswerValid = best.solution.answer.isNotBlank()
                    )

                    activeSelectionJob?.cancel()
                    val selectionOutcome = coroutineScope {
                        val deferred = async(Dispatchers.Main.immediate) {
                            answerSelectionCoordinator.attemptAutoSelect(selectionInput)
                        }
                        activeSelectionJob = deferred
                        try {
                            deferred.await()
                        } finally {
                            if (activeSelectionJob === deferred) activeSelectionJob = null
                        }
                    }

                    if (selectionOutcome is AnswerSelectionOutcome.Verified) {
                        if (currentSettings.autoCalculateFromStart) {
                            lastSavedSolutionKey = null
                            frameProcessor.resetDeduplication()
                            app.scannerSessionRepository.resetForNextCalculation(selectionOutcome.selectedLabel)
                            return true
                        } else {
                            app.scannerSessionRepository.publishSelectedOnly(
                                selectedAnswer = selectionOutcome.selectedLabel,
                                dismissPopup = currentSettings.autoDismissPopupAfterSelection
                            )
                        }
                    }
                }
                is QuizSolverCoordinator.OcrSolveOutcome.Ambiguous -> {
                    answerSelectionCoordinator.onAnswerInvalidated("Multiple ambiguous questions on screen")
                    activeSelectionJob?.cancel()
                    activeSelectionJob = null
                    app.scannerSessionRepository.publishAmbiguousCandidates(outcome.candidates)
                }
                is QuizSolverCoordinator.OcrSolveOutcome.Failed -> {
                    answerSelectionCoordinator.onAnswerInvalidated(outcome.failure.reason)
                    activeSelectionJob?.cancel()
                    activeSelectionJob = null
                    app.scannerSessionRepository.publishTypedFailure(outcome.failure)
                }
                QuizSolverCoordinator.OcrSolveOutcome.NoQuestion -> {
                    answerSelectionCoordinator.onAnswerInvalidated("No question detected on screen")
                    activeSelectionJob?.cancel()
                    activeSelectionJob = null
                    if (questionZone != null) {
                        app.scannerSessionRepository.publishAnswerNotHere()
                    } else {
                        app.scannerSessionRepository.publishNoQuestionFound()
                    }
                }
            }
            return false
        } catch (_: CancellationException) {
            return false
        } catch (e: Exception) {
            app.scannerSessionRepository.publishFailure(
                app.secureKeyStore.redactSecrets(e.message ?: "Unable to process screen frame.")
            )
            return false
        } finally {
            preparedFrame?.recycle()
            isScanInProgress = false
            runCatching { image?.close() }
            if (pendingForceScan && mediaProjection != null) {
                pendingForceScan = false
                mainHandler.post {
                    if (mediaProjection != null) {
                        triggerSingleScan(forceScan = true, forceFresh = false)
                    }
                }
            }
        }
    }

    private fun togglePause() {
        setPaused(!isPaused)
    }

    private fun setPaused(paused: Boolean) {
        if (mediaProjection == null) {
            OverlayTouchDiagnostics.record(
                FloatingOverlayController.CTRL_PAUSE_RESUME,
                "ACTION_SKIPPED",
                consumed = true,
                detail = "mediaProjection=null"
            )
            return
        }
        isPaused = paused
        OverlayTouchDiagnostics.record(
            FloatingOverlayController.CTRL_PAUSE_RESUME,
            "SERVICE_ACTION",
            consumed = true,
            detail = "paused=$paused"
        )
        if (paused) {
            scanLoopJob?.cancel()
            scanLoopJob = null
            activeSolveJob?.cancel()
            activeSolveJob = null
            activeSelectionJob?.cancel()
            activeSelectionJob = null
            frameProcessor.release()
            app.scannerSessionRepository.setCaptureActive(active = true, paused = true)
        } else {
            frameProcessor.resetDeduplication()
            app.scannerSessionRepository.setCaptureActive(active = true, paused = false)
            restartPeriodicLoop(initialDelayMs = 500L, forceFirst = true)
        }
        updateNotification()
    }

    internal fun handleSystemCaptureStoppedKeepOverlay() {
        if (mediaProjection == null && isOverlayPreservedOnPreempt) return
        isOverlayPreservedOnPreempt = true
        pendingForceScan = false
        scanLoopJob?.cancel()
        scanLoopJob = null
        activeSolveJob?.cancel()
        activeSolveJob = null
        activeSelectionJob?.cancel()
        activeSelectionJob = null
        isScanInProgress = false
        isPaused = true

        releaseCaptureResources()
        frameProcessor.release()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            stopForeground(STOP_FOREGROUND_DETACH)
        } else {
            @Suppress("DEPRECATION")
            stopForeground(false)
        }

        if (currentSettings.overlayEnabled && android.provider.Settings.canDrawOverlays(this)) {
            val shown = overlayController?.show() == true
            app.scannerSessionRepository.setOverlayVisible(shown)
            syncSelectionOverlayWindow()
        }
        app.scannerSessionRepository.onCapturePreemptedKeepOverlay()
        OverlayTouchDiagnostics.record(
            "media_projection",
            "PREEMPTED_KEEP_OVERLAY",
            consumed = true,
            detail = "External screen recording active; overlay preserved"
        )
    }

    private fun stopAllAndFinish() {
        OverlayTouchDiagnostics.record(
            FloatingOverlayController.CTRL_CLOSE,
            "SERVICE_ACTION",
            consumed = true,
            detail = "stopAllAndFinish"
        )
        isOverlayPreservedOnPreempt = false
        pendingForceScan = false
        scanLoopJob?.cancel()
        scanLoopJob = null
        activeSolveJob?.cancel()
        activeSolveJob = null
        activeSelectionJob?.cancel()
        activeSelectionJob = null
        overlayController?.hide()
        removeSelectionOverlayWindow()
        app.scannerSessionRepository.setOverlayVisible(false)
        releaseCaptureResources()
        frameProcessor.release()
        app.scannerSessionRepository.setCaptureActive(active = false, paused = false)
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun releaseCaptureResources() {
        lastOcrOutput = null
        lastAnswerOcrOutput = null
        pendingForceScan = false
        runCatching { virtualDisplay?.release() }
        virtualDisplay = null
        runCatching { imageReader?.close() }
        imageReader = null
        mediaProjection?.let { proj ->
            runCatching { proj.unregisterCallback(projectionCallback) }
            runCatching { proj.stop() }
        }
        mediaProjection = null
    }

    private fun ensureNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val channel = NotificationChannel(
                CHANNEL_ID,
                getString(R.string.fgs_channel_name),
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = getString(R.string.fgs_channel_desc)
                setShowBadge(false)
            }
            nm.createNotificationChannel(channel)
        }
    }

    private fun updateNotification() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(NOTIFICATION_ID, buildNotification())
    }

    private fun buildNotification(): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, ScreenCaptureService::class.java).apply { action = ACTION_STOP },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val toggleIntent = PendingIntent.getService(
            this,
            2,
            Intent(this, ScreenCaptureService::class.java).apply { action = ACTION_TOGGLE_PAUSE },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val contentText = if (isPaused) {
            getString(R.string.fgs_notif_paused)
        } else {
            getString(R.string.fgs_notif_text, currentSettings.scanIntervalSeconds)
        }

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_menu_search)
            .setContentTitle(getString(R.string.fgs_notif_title))
            .setContentText(contentText)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setOngoing(true)
            .setSilent(true)
            .setContentIntent(openIntent)
            .addAction(
                if (isPaused) android.R.drawable.ic_media_play else android.R.drawable.ic_media_pause,
                getString(if (isPaused) R.string.scanner_resume else R.string.scanner_pause),
                toggleIntent
            )
            .addAction(
                android.R.drawable.ic_menu_close_clear_cancel,
                getString(R.string.scanner_stop),
                stopIntent
            )
            .build()
    }

    override fun onDestroy() {
        AccessibilityServiceState.setFocusChangedListener(null)
        scanLoopJob?.cancel()
        activeSolveJob?.cancel()
        activeSelectionJob?.cancel()
        settingsJob?.cancel()
        snapshotJob?.cancel()
        selectionJob?.cancel()
        diagnosticsJob?.cancel()
        accessibilityJob?.cancel()
        overlayController?.hide()
        removeSelectionOverlayWindow()
        releaseCaptureResources()
        frameProcessor.release()
        serviceScope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        private const val CHANNEL_ID = "mathpilot_scanner_channel"
        private const val NOTIFICATION_ID = 4091

        const val ACTION_START_CAPTURE = "com.example.scanner.ACTION_START_CAPTURE"
        const val ACTION_SCAN_NOW = "com.example.scanner.ACTION_SCAN_NOW"
        const val ACTION_PAUSE = "com.example.scanner.ACTION_PAUSE"
        const val ACTION_RESUME = "com.example.scanner.ACTION_RESUME"
        const val ACTION_TOGGLE_PAUSE = "com.example.scanner.ACTION_TOGGLE_PAUSE"
        const val ACTION_TOGGLE_OFFLINE_ONLINE = "com.example.scanner.ACTION_TOGGLE_OFFLINE_ONLINE"
        const val ACTION_SHOW_OVERLAY = "com.example.scanner.ACTION_SHOW_OVERLAY"
        const val ACTION_HIDE_OVERLAY = "com.example.scanner.ACTION_HIDE_OVERLAY"
        const val ACTION_STOP = "com.example.scanner.ACTION_STOP"

        const val EXTRA_RESULT_CODE = "extra_result_code"
        const val EXTRA_RESULT_DATA = "extra_result_data"

        fun startCaptureIntent(context: Context, resultCode: Int, data: Intent): Intent {
            return Intent(context, ScreenCaptureService::class.java).apply {
                action = ACTION_START_CAPTURE
                putExtra(EXTRA_RESULT_CODE, resultCode)
                putExtra(EXTRA_RESULT_DATA, data)
            }
        }

        fun controlIntent(context: Context, action: String): Intent {
            return Intent(context, ScreenCaptureService::class.java).apply {
                this.action = action
            }
        }
    }
}
