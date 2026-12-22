package com.example.ui

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.MathPilotApp
import com.example.data.AppSettings
import com.example.data.HistoryEntry
import com.example.data.ThemeMode
import com.example.knowledge.AiProviderId
import com.example.knowledge.ApiHealthCheckProgress
import com.example.knowledge.ApiUsageSnapshot
import com.example.knowledge.ApiUsageTracker
import com.example.knowledge.NetworkConnectivityMonitor
import com.example.knowledge.ProviderUiState
import com.example.knowledge.QuestionCandidate
import com.example.knowledge.QuizSolverCoordinator
import com.example.math.MathSolveResult
import com.example.math.ProblemSource
import com.example.math.SubjectCategory
import com.example.scanner.ScannerStatus
import com.example.scanner.ScannerUiSnapshot
import com.example.updater.PostUpdateHealthChecks
import com.example.updater.UpdateConfig
import com.example.updater.UpdateUiState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MathPilotViewModel(application: Application) : AndroidViewModel(application) {

    private val app = application as MathPilotApp
    private val settingsRepo = app.settingsRepository
    private val historyRepo = app.historyRepository
    private val scannerRepo = app.scannerSessionRepository
    private val keyStore = app.secureKeyStore
    private val aiManager = app.aiProviderManager
    private val updateManager = app.appUpdateManager

    val settings: StateFlow<AppSettings> = settingsRepo.settingsFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), AppSettings())

    val scannerSnapshot: StateFlow<ScannerUiSnapshot> = scannerRepo.snapshot

    val providerStates: StateFlow<List<ProviderUiState>> = aiManager.providerStates
    val healthProgress: StateFlow<ApiHealthCheckProgress> = aiManager.healthProgress
    val checkingKeyIds: StateFlow<Set<String>> = aiManager.checkingKeyIds
    val updateUiState: StateFlow<UpdateUiState> = updateManager.uiState
    val apiUsageSnapshot: StateFlow<ApiUsageSnapshot> = ApiUsageTracker.snapshot

    val cachedQuestionCount: StateFlow<Int> = historyRepo.observeCacheCount()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), 0)

    init {
        ApiUsageTracker.attach(application)
    }

    fun resetApiUsageStats() {
        ApiUsageTracker.reset()
    }

    private val _isInternetConnected = MutableStateFlow(NetworkConnectivityMonitor.isConnected(app))
    val isInternetConnected: StateFlow<Boolean> = _isInternetConnected.asStateFlow()

    private val _searchQuery = MutableStateFlow("")
    val searchQuery: StateFlow<String> = _searchQuery.asStateFlow()

    val historyEntries: StateFlow<List<HistoryEntry>> = historyRepo
        .observeHistory(_searchQuery)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    private val _manualInput = MutableStateFlow("")
    val manualInput: StateFlow<String> = _manualInput.asStateFlow()

    private val _manualFailure = MutableStateFlow<MathSolveResult.Failure?>(null)
    val manualFailure: StateFlow<MathSolveResult.Failure?> = _manualFailure.asStateFlow()

    private val _manualError = MutableStateFlow<String?>(null)
    val manualError: StateFlow<String?> = _manualError.asStateFlow()

    private val _isSolving = MutableStateFlow(false)
    val isSolving: StateFlow<Boolean> = _isSolving.asStateFlow()

    private val _testingProvider = MutableStateFlow<AiProviderId?>(null)
    val testingProvider: StateFlow<AiProviderId?> = _testingProvider.asStateFlow()

    private val _activeSolution = MutableStateFlow<MathSolveResult.Success?>(null)
    val activeSolution: StateFlow<MathSolveResult.Success?> = _activeSolution.asStateFlow()

    private var activeSolveJob: Job? = null
    private var activeHealthCheckJob: Job? = null
    private var lastAutoCheckAtMillis: Long = 0L

    init {
        viewModelScope.launch {
            settings.collect { cur ->
                aiManager.refreshStates(cur)
                refreshConnectivity()
                scannerRepo.setModeAndConnectivity(cur.offlineOnlyMode, _isInternetConnected.value)
                syncAutoSelectStatusWithAccessibility(com.example.scanner.AccessibilityServiceState.isConnected.value)
            }
        }
        viewModelScope.launch {
            com.example.scanner.AccessibilityServiceState.isConnected.collect { connected ->
                syncAutoSelectStatusWithAccessibility(connected)
            }
        }
        viewModelScope.launch {
            scannerRepo.snapshot.collect { snap ->
                if (snap.latestResult != null) {
                    _activeSolution.value = snap.latestResult
                }
            }
        }
        viewModelScope.launch {
            _isSolving.collect { solving ->
                updateManager.onActiveSolvingStateChanged(solving)
            }
        }
        viewModelScope.launch(Dispatchers.IO) {
            val dbOk = historyRepo.isDatabaseAccessible()
            val apiOk = runCatching { keyStore.listKeys(); true }.getOrDefault(false)
            val uiOk = runCatching { scannerRepo.snapshot.value; true }.getOrDefault(false)
            updateManager.runPostUpdateVerification(
                PostUpdateHealthChecks(
                    databaseAccessible = dbOk,
                    apiSettingsAccessible = apiOk,
                    coreUiAndOverlayInitialized = uiOk
                )
            )
            delay(UpdateConfig.STARTUP_CHECK_DELAY_MS)
            updateManager.checkForUpdates(
                manual = false,
                offlineOnlyMode = settings.value.offlineOnlyMode,
                isActivelySolving = _isSolving.value
            )
        }
    }

    fun refreshConnectivity() {
        val connected = NetworkConnectivityMonitor.isConnected(app)
        _isInternetConnected.value = connected
        scannerRepo.setModeAndConnectivity(settings.value.offlineOnlyMode, connected)
    }

    fun updateManualInput(value: String) {
        _manualInput.value = value
        if (_manualError.value != null) _manualError.value = null
        if (_manualFailure.value != null) _manualFailure.value = null
    }

    fun appendToken(token: String) {
        _manualInput.value += token
        if (_manualError.value != null) _manualError.value = null
        if (_manualFailure.value != null) _manualFailure.value = null
    }

    fun solveManualExpression(inputOverride: String? = null, forceFresh: Boolean = false) {
        val raw = (inputOverride ?: _manualInput.value).trim()
        if (raw.isEmpty()) {
            _manualError.value = "Enter a math expression or quiz question to solve."
            return
        }
        activeSolveJob?.cancel()
        activeSolveJob = viewModelScope.launch {
            _isSolving.value = true
            _manualError.value = null
            _manualFailure.value = null
            refreshConnectivity()
            val curSettings = settings.value
            val startedOffline = curSettings.offlineOnlyMode
            try {
                val dispatcher = if (startedOffline) Dispatchers.Default else Dispatchers.IO
                val result = withContext(dispatcher) {
                    QuizSolverCoordinator.solveQuestion(
                        rawInput = raw,
                        source = ProblemSource.MANUAL,
                        confidence = null,
                        selectedSubjectOverride = curSettings.selectedSubject,
                        offlineOnlyMode = startedOffline,
                        angleUnitDegrees = curSettings.angleUnitDegrees,
                        context = app,
                        settings = curSettings,
                        historyRepository = historyRepo,
                        aiProviderManager = aiManager,
                        forceFresh = forceFresh
                    )
                }
                // Discard stale network response if user switched to Offline while in-flight
                if (settings.value.offlineOnlyMode != startedOffline) return@launch

                when (result) {
                    is MathSolveResult.Success -> {
                        _manualError.value = null
                        _manualFailure.value = null
                        _activeSolution.value = result
                        scannerRepo.setManualOrCorrectedResult(result)
                        if (curSettings.saveHistoryEnabled && !result.fromCache) {
                            historyRepo.saveSolution(result)
                        }
                    }
                    is MathSolveResult.Failure -> {
                        _manualError.value = result.reason
                        _manualFailure.value = result
                    }
                }
            } catch (_: CancellationException) {
                // Intentionally cancelled by mode switch or newer solve request
            } finally {
                _isSolving.value = false
            }
        }
    }

    fun forceFreshReEvaluate() {
        val targetInput = _manualInput.value.takeIf { it.isNotBlank() }
            ?: _activeSolution.value?.rawInput
            ?: _manualFailure.value?.rawInput
            ?: return
        solveManualExpression(inputOverride = targetInput, forceFresh = true)
    }

    fun selectAmbiguousCandidate(candidate: QuestionCandidate) {
        _manualInput.value = candidate.rawText
        solveManualExpression(inputOverride = candidate.rawText, forceFresh = false)
    }

    fun correctOcrAndSolve(correctedExpression: String) {
        val trimmed = correctedExpression.trim()
        if (trimmed.isEmpty()) {
            _manualError.value = "Corrected question or expression cannot be empty."
            return
        }
        _manualInput.value = trimmed
        solveManualExpression(inputOverride = trimmed, forceFresh = true)
    }

    fun selectHistoryEntry(entry: HistoryEntry) {
        val solution = MathSolveResult.Success(
            rawInput = entry.question,
            interpretedExpression = entry.interpretedExpression,
            answer = entry.answer,
            exactFraction = entry.exactFraction,
            steps = entry.steps,
            confidence = entry.confidence,
            source = entry.source,
            isEquation = entry.interpretedExpression.contains('='),
            subject = entry.subject,
            questionType = entry.questionType,
            explanation = entry.explanation,
            sources = entry.sources,
            isUncertain = entry.isUncertain
        )
        _activeSolution.value = solution
        _manualInput.value = entry.question
        _manualError.value = null
        _manualFailure.value = null
    }

    fun updateSearchQuery(query: String) {
        _searchQuery.value = query
    }

    fun deleteHistoryEntry(id: Long) {
        viewModelScope.launch { historyRepo.deleteEntry(id) }
    }

    fun clearAllHistory() {
        viewModelScope.launch { historyRepo.clearAll() }
    }

    fun clearQuestionCache() {
        viewModelScope.launch { historyRepo.clearQuestionCache() }
    }

    fun setCacheExpiryHours(hours: Int) {
        viewModelScope.launch { settingsRepo.setCacheExpiryHours(hours) }
    }

    fun setThemeMode(mode: ThemeMode) {
        viewModelScope.launch { settingsRepo.setThemeMode(mode) }
    }

    fun setScanIntervalSeconds(seconds: Int) {
        viewModelScope.launch { settingsRepo.setScanIntervalSeconds(seconds) }
    }

    fun setOverlayEnabled(enabled: Boolean) {
        viewModelScope.launch { settingsRepo.setOverlayEnabled(enabled) }
    }

    fun setCoordinateDiagnosticsEnabled(enabled: Boolean) {
        com.example.scanner.CoordinateDiagnosticsState.setEnabled(enabled)
        viewModelScope.launch { settingsRepo.setCoordinateDiagnosticsEnabled(enabled) }
    }

    fun setHapticFeedbackEnabled(enabled: Boolean) {
        viewModelScope.launch { settingsRepo.setHapticFeedbackEnabled(enabled) }
    }

    fun setSaveHistoryEnabled(enabled: Boolean) {
        viewModelScope.launch { settingsRepo.setSaveHistoryEnabled(enabled) }
    }

    fun setAutoSelectAnswerEnabled(enabled: Boolean) {
        val currentDiag = scannerRepo.snapshot.value.autoSelectDiagnostic
        scannerRepo.updateAutoSelectDiagnostic(
            currentDiag.copy(
                status = when {
                    !enabled -> com.example.scanner.AutoSelectStatus.DISABLED
                    com.example.scanner.AccessibilityServiceState.isConnected.value -> com.example.scanner.AutoSelectStatus.READY
                    else -> com.example.scanner.AutoSelectStatus.NEEDS_PERMISSION
                },
                failureReason = if (!enabled) "Auto Select disabled by user" else null,
                timestampMillis = System.currentTimeMillis()
            )
        )
        viewModelScope.launch { settingsRepo.setAutoSelectAnswerEnabled(enabled) }
    }

    private fun syncAutoSelectStatusWithAccessibility(connected: Boolean) {
        val enabled = settings.value.autoSelectAnswerEnabled
        val currentDiag = scannerRepo.snapshot.value.autoSelectDiagnostic
        val currentStatus = currentDiag.status
        val targetStatus = when {
            !enabled -> com.example.scanner.AutoSelectStatus.DISABLED
            !connected -> com.example.scanner.AutoSelectStatus.NEEDS_PERMISSION
            currentStatus == com.example.scanner.AutoSelectStatus.DISABLED ||
                currentStatus == com.example.scanner.AutoSelectStatus.NEEDS_PERMISSION ->
                com.example.scanner.AutoSelectStatus.READY
            else -> currentStatus
        }
        if (targetStatus != currentStatus) {
            scannerRepo.updateAutoSelectDiagnostic(
                currentDiag.copy(
                    status = targetStatus,
                    failureReason = when {
                        !enabled -> "Auto Select disabled by user"
                        !connected -> currentDiag.failureReason
                        else -> null
                    },
                    timestampMillis = System.currentTimeMillis()
                )
            )
        }
    }

    fun setAutoCalculateFromStart(enabled: Boolean) {
        viewModelScope.launch { settingsRepo.setAutoCalculateFromStart(enabled) }
    }

    fun setAutoDismissPopupAfterSelection(enabled: Boolean) {
        viewModelScope.launch { settingsRepo.setAutoDismissPopupAfterSelection(enabled) }
    }

    fun setOfflineOnlyMode(enabled: Boolean) {
        if (enabled) {
            activeSolveJob?.cancel()
            activeSolveJob = null
            _isSolving.value = false
        }
        refreshConnectivity()
        scannerRepo.setModeAndConnectivity(enabled, _isInternetConnected.value)
        viewModelScope.launch { settingsRepo.setOfflineOnlyMode(enabled) }
    }

    fun setAngleUnitDegrees(degrees: Boolean) {
        viewModelScope.launch { settingsRepo.setAngleUnitDegrees(degrees) }
    }

    fun setSelectedSubject(subject: SubjectCategory) {
        viewModelScope.launch { settingsRepo.setSelectedSubject(subject) }
    }

    // Provider Configuration, Multi-Key Management & Keystore Security
    fun saveProviderKey(provider: AiProviderId, key: String) {
        keyStore.saveKey(provider, key)
        aiManager.clearHealth(provider)
        aiManager.refreshStates(settings.value)
    }

    fun removeProviderKey(provider: AiProviderId) {
        keyStore.removeKey(provider)
        aiManager.clearHealth(provider)
        aiManager.refreshStates(settings.value)
    }

    fun addApiKey(provider: AiProviderId, label: String, rawKey: String, setPreferred: Boolean = false) {
        val added = keyStore.addKey(provider, label, rawKey, setPreferred = setPreferred)
        aiManager.refreshStates(settings.value)
        if (added != null && !settings.value.offlineOnlyMode) {
            checkSingleApiKey(added.id)
        }
    }

    fun updateApiKey(keyId: String, label: String? = null, rawKey: String? = null, selectedModel: String? = null) {
        val updated = keyStore.updateKey(keyId, label = label, rawKey = rawKey, selectedModel = selectedModel)
        if (!rawKey.isNullOrBlank()) {
            aiManager.clearKeyHealth(keyId)
        }
        aiManager.refreshStates(settings.value)
        if (updated != null && !rawKey.isNullOrBlank() && !settings.value.offlineOnlyMode) {
            checkSingleApiKey(updated.id)
        }
    }

    fun removeApiKeyById(keyId: String) {
        keyStore.removeKeyById(keyId)
        aiManager.clearKeyHealth(keyId)
        aiManager.refreshStates(settings.value)
    }

    fun setPreferredApiKey(provider: AiProviderId, keyId: String) {
        keyStore.setPreferredKey(provider, keyId)
        aiManager.refreshStates(settings.value)
    }

    fun setProviderEnabled(provider: AiProviderId, enabled: Boolean) {
        viewModelScope.launch {
            settingsRepo.setProviderEnabled(provider, enabled)
            aiManager.refreshStates(settings.value.copy(
                wolframEnabled = if (provider == AiProviderId.WOLFRAM_ALPHA) enabled else settings.value.wolframEnabled,
                geminiEnabled = if (provider == AiProviderId.GEMINI) enabled else settings.value.geminiEnabled,
                groqEnabled = if (provider == AiProviderId.GROQ) enabled else settings.value.groqEnabled,
                openRouterEnabled = if (provider == AiProviderId.OPENROUTER) enabled else settings.value.openRouterEnabled
            ))
        }
    }

    fun setProviderModel(provider: AiProviderId, modelId: String) {
        val preferredMeta = keyStore.getPreferredKeyMeta(provider)
        if (preferredMeta != null) {
            keyStore.updateKey(preferredMeta.id, selectedModel = modelId)
        }
        viewModelScope.launch {
            settingsRepo.setProviderModel(provider, modelId)
            aiManager.refreshStates(settings.value)
        }
    }

    fun setKeyModel(keyId: String, modelId: String) {
        keyStore.updateKey(keyId, selectedModel = modelId)
        aiManager.refreshStates(settings.value)
    }

    fun setAutoFallbackEnabled(enabled: Boolean) {
        viewModelScope.launch { settingsRepo.setAutoFallbackEnabled(enabled) }
    }

    fun setFreeOnlyMode(enabled: Boolean) {
        viewModelScope.launch { settingsRepo.setFreeOnlyMode(enabled) }
    }

    fun setPreferredProvider(provider: String) {
        viewModelScope.launch { settingsRepo.setPreferredProvider(provider) }
    }

    fun moveProviderPriority(provider: AiProviderId, moveUp: Boolean) {
        val current = settings.value.providerPriorityOrder.split(',')
            .mapNotNull { t -> AiProviderId.entries.firstOrNull { it.name == t.trim() } }
            .distinct()
            .let { (it + AiProviderId.entries).distinct() }
            .toMutableList()
        val idx = current.indexOf(provider)
        if (idx < 0) return
        val targetIdx = if (moveUp) idx - 1 else idx + 1
        if (targetIdx !in current.indices) return
        current[idx] = current[targetIdx]
        current[targetIdx] = provider
        viewModelScope.launch {
            settingsRepo.setProviderPriorityOrder(current.joinToString(",") { it.name })
        }
    }

    fun onApiSettingsOpened() {
        val now = System.currentTimeMillis()
        if (settings.value.offlineOnlyMode) return
        if (activeHealthCheckJob?.isActive == true) return
        if (now - lastAutoCheckAtMillis < 30_000L) return
        if (keyStore.listKeys().isEmpty()) return
        lastAutoCheckAtMillis = now
        checkAllApiKeys(forceModelRefresh = false)
    }

    fun checkAllApiKeys(forceModelRefresh: Boolean = false) {
        activeHealthCheckJob?.cancel()
        activeHealthCheckJob = viewModelScope.launch {
            try {
                aiManager.checkAllKeys(settings.value, forceModelRefresh = forceModelRefresh)
            } catch (_: CancellationException) {
                // Cancelled cleanly when user triggers a newer check or switches away
            }
        }
    }

    fun checkSingleApiKey(keyId: String) {
        viewModelScope.launch {
            aiManager.checkSingleKey(keyId, settings.value, forceModelRefresh = false)
        }
    }

    fun refreshKeyModels(keyId: String) {
        viewModelScope.launch {
            aiManager.refreshModelsForKey(keyId, settings.value)
        }
    }

    fun testKeyModel(keyId: String, modelId: String? = null) {
        viewModelScope.launch {
            aiManager.testModelForKey(keyId, modelId, settings.value)
        }
    }

    fun testProviderConnection(provider: AiProviderId) {
        viewModelScope.launch {
            _testingProvider.value = provider
            try {
                withContext(Dispatchers.IO) {
                    aiManager.testConnection(provider, settings.value)
                }
            } finally {
                _testingProvider.value = null
            }
        }
    }

    fun refreshOpenRouterFreeModels() {
        viewModelScope.launch(Dispatchers.IO) {
            aiManager.refreshOpenRouterFreeCatalog(forceRefresh = true)
            aiManager.refreshStates(settings.value)
        }
    }

    // In-App Update & Source Change Detection
    fun checkForUpdatesManual() {
        viewModelScope.launch {
            updateManager.checkForUpdates(
                manual = true,
                offlineOnlyMode = settings.value.offlineOnlyMode,
                isActivelySolving = _isSolving.value
            )
        }
    }

    fun setAutoUpdateCheckEnabled(enabled: Boolean) {
        updateManager.setAutoCheckEnabled(enabled)
    }

    fun downloadAvailableUpdate() {
        val release = updateManager.uiState.value.availableRelease ?: return
        viewModelScope.launch {
            updateManager.downloadAndVerifyUpdate(release)
        }
    }

    fun cancelUpdateDownload() {
        updateManager.cancelDownload()
    }

    fun dismissUpdateDialogForLater() {
        updateManager.dismissUpdateDialogForLater()
    }

    fun installVerifiedUpdate(apkPath: String): Boolean {
        return updateManager.launchSystemInstaller(apkPath)
    }

    fun onAppResumed() {
        updateManager.onHostResumed()
        syncAutoSelectStatusWithAccessibility(com.example.scanner.AccessibilityServiceState.isConnected.value)
    }

    fun getInstallPermissionIntent() = updateManager.createInstallPermissionIntent()

    fun setAppInForeground(inForeground: Boolean) {
        scannerRepo.isAppInForeground = inForeground
    }

    fun onPermissionRequestStarted() {
        scannerRepo.updateStatus(ScannerStatus.REQUESTING_PERMISSION)
    }

    fun onPermissionDenied() {
        scannerRepo.publishFailure("Screen capture permission was cancelled.")
    }
}
