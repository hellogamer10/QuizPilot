package com.example.knowledge

import com.example.data.AppSettings
import com.example.math.MathSolveResult
import com.example.math.ProblemSource
import com.example.math.SourceReference
import com.example.security.SecureKeyStore
import com.example.security.StoredApiKeyMeta
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * Coordinates optional, user-supplied AI & Wolfram|Alpha providers and multiple keys per provider:
 * - Zero embedded/developer keys. Uses encrypted [SecureKeyStore] only.
 * - Independent validation, model discovery, generation testing, quota tracking, and cooldown per key.
 * - Automatic safe fallback across healthy keys and configured providers (can be disabled for manual mode).
 * - Strict zero-cost protection: OpenRouter models checked against live `/api/v1/models` pricing;
 *   paid models are always blocked, and unverified models are blocked in Free-Only mode.
 * - Offline mode strictly performs zero network requests.
 */
class AiProviderManager(private val keyStore: SecureKeyStore) {

    private data class RuntimeKeyHealth(
        val healthStatus: ApiKeyHealthStatus = ApiKeyHealthStatus.NOT_TESTED,
        val validationStatus: String = "Not tested",
        val isKeyValid: Boolean? = null,
        val connectionStatus: String = "Not tested",
        val errorCode: ApiErrorCode? = null,
        val generationTestResult: String = "Not tested",
        val generationTestPassed: Boolean? = null,
        val freeTierStatus: FreeTierStatus = FreeTierStatus.UNVERIFIED,
        val quotaSummary: String? = null,
        val lastCheckedAtMillis: Long? = null,
        val lastSuccessfulCheckAtMillis: Long? = null,
        val lastError: String? = null,
        val cooldownUntilMillis: Long? = null,
        val discoveredModels: List<DiscoveredModel> = emptyList(),
        val modelsFetchedAtMillis: Long = 0L,
        val modelsFetchedLive: Boolean = false
    )

    private val keyHealthMap = ConcurrentHashMap<String, RuntimeKeyHealth>()
    private val inFlightKeyChecks = ConcurrentHashMap.newKeySet<String>()

    @Volatile
    private var openRouterCatalog: List<DiscoveredModel> =
        FreeProviderCatalog.defaultDiscoveredModelsFor(AiProviderId.OPENROUTER)

    @Volatile
    private var openRouterCatalogFetchedAt: Long = 0L

    @Volatile
    private var openRouterCatalogVerifiedLive: Boolean = false

    private val _providerStates = MutableStateFlow<List<ProviderUiState>>(emptyList())
    val providerStates: StateFlow<List<ProviderUiState>> = _providerStates.asStateFlow()

    private val _healthProgress = MutableStateFlow(ApiHealthCheckProgress())
    val healthProgress: StateFlow<ApiHealthCheckProgress> = _healthProgress.asStateFlow()

    private val _checkingKeyIds = MutableStateFlow<Set<String>>(emptySet())
    val checkingKeyIds: StateFlow<Set<String>> = _checkingKeyIds.asStateFlow()

    fun refreshStates(settings: AppSettings) {
        val now = System.currentTimeMillis()
        val orderedIds = parsePriorityOrder(settings.providerPriorityOrder)
        val activeChecks = _checkingKeyIds.value

        _providerStates.value = orderedIds.map { providerId ->
            val enabled = isEnabled(providerId, settings)
            val providerSelectedModel = selectedModelFor(providerId, settings)
            val metas = keyStore.listKeys(providerId)

            val keyStates = metas.map { meta ->
                val rt = keyHealthMap[meta.id] ?: RuntimeKeyHealth()
                val cooldownActive = rt.cooldownUntilMillis != null && rt.cooldownUntilMillis > now
                val resolvedModel = meta.selectedModel.ifBlank { providerSelectedModel }
                val models = when {
                    rt.discoveredModels.isNotEmpty() -> rt.discoveredModels
                    providerId == AiProviderId.OPENROUTER -> openRouterCatalog
                    else -> FreeProviderCatalog.defaultDiscoveredModelsFor(providerId)
                }
                val displayHealth = when {
                    rt.healthStatus == ApiKeyHealthStatus.RATE_LIMITED && !cooldownActive && rt.isKeyValid == true -> {
                        if (rt.freeTierStatus == FreeTierStatus.UNVERIFIED) ApiKeyHealthStatus.FREE_TIER_UNVERIFIED
                        else ApiKeyHealthStatus.WORKING
                    }
                    else -> rt.healthStatus
                }
                ApiKeyUiState(
                    id = meta.id,
                    provider = providerId,
                    label = meta.label,
                    maskedKey = meta.maskedPreview,
                    isPreferred = meta.isPreferred,
                    enabled = enabled,
                    validationStatus = rt.validationStatus,
                    isKeyValid = rt.isKeyValid,
                    connectionStatus = rt.connectionStatus,
                    healthStatus = displayHealth,
                    errorCode = rt.errorCode,
                    availableModels = models,
                    selectedModel = resolvedModel,
                    generationTestResult = rt.generationTestResult,
                    generationTestPassed = rt.generationTestPassed,
                    freeTierStatus = rt.freeTierStatus,
                    quotaSummary = rt.quotaSummary,
                    lastCheckedAtMillis = rt.lastCheckedAtMillis,
                    lastSuccessfulCheckAtMillis = rt.lastSuccessfulCheckAtMillis,
                    lastError = rt.lastError,
                    isChecking = meta.id in activeChecks,
                    cooldownUntilMillis = if (cooldownActive) rt.cooldownUntilMillis else null,
                    modelsFetchedLive = rt.modelsFetchedLive || (providerId == AiProviderId.OPENROUTER && openRouterCatalogVerifiedLive)
                )
            }

            val preferredKeyState = keyStates.firstOrNull { it.isPreferred } ?: keyStates.firstOrNull()
            val providerModels = when {
                preferredKeyState != null && preferredKeyState.availableModels.isNotEmpty() -> preferredKeyState.availableModels
                providerId == AiProviderId.OPENROUTER -> openRouterCatalog
                else -> FreeProviderCatalog.defaultDiscoveredModelsFor(providerId)
            }
            val freeOptionModels = if (providerId == AiProviderId.OPENROUTER && openRouterCatalogVerifiedLive) {
                providerModels.filter { it.freeTierStatus == FreeTierStatus.VERIFIED_FREE }.map { it.toFreeModelOption() }
            } else {
                providerModels.filter { it.supportsGeneration }.map { it.toFreeModelOption() }
            }

            val summaryHealth = summarizeProviderHealth(keyStates)
            ProviderUiState(
                id = providerId,
                enabled = enabled,
                hasKey = keyStates.isNotEmpty(),
                maskedKey = preferredKeyState?.maskedKey ?: "",
                selectedModel = preferredKeyState?.selectedModel ?: providerSelectedModel,
                health = summaryHealth,
                statusMessage = preferredKeyState?.lastError ?: preferredKeyState?.generationTestResult?.takeIf { it != "Not tested" },
                quotaSummary = preferredKeyState?.quotaSummary,
                cooldownUntilMillis = preferredKeyState?.cooldownUntilMillis,
                lastCheckedAtMillis = keyStates.mapNotNull { it.lastCheckedAtMillis }.maxOrNull(),
                availableModels = freeOptionModels,
                keys = keyStates,
                discoveredModels = providerModels,
                isChecking = keyStates.any { it.isChecking }
            )
        }
    }

    fun hasHealthyAiOrWolfram(settings: AppSettings, forMathVerification: Boolean): Boolean {
        if (settings.offlineOnlyMode) return false
        if (forMathVerification && settings.wolframEnabled) {
            if (eligibleKeysForProvider(AiProviderId.WOLFRAM_ALPHA).isNotEmpty()) return true
        }
        return buildCandidateKeyList(settings, includeWolfram = false).isNotEmpty()
    }

    fun getNextEligibleAiProvider(settings: AppSettings): AiProviderId? {
        if (settings.offlineOnlyMode) return null
        return buildCandidateKeyList(settings, includeWolfram = false).firstOrNull()?.provider
    }

    fun clearHealth(provider: AiProviderId) {
        keyStore.listKeys(provider).forEach { keyHealthMap.remove(it.id) }
    }

    fun clearKeyHealth(keyId: String) {
        keyHealthMap.remove(keyId)
    }

    fun clearAllModelCaches() {
        openRouterCatalogVerifiedLive = false
        openRouterCatalogFetchedAt = 0L
        keyHealthMap.entries.forEach { (id, rt) ->
            keyHealthMap[id] = rt.copy(modelsFetchedAtMillis = 0L, modelsFetchedLive = false)
        }
    }

    /**
     * Checks every saved API key across all providers concurrently (bounded by Semaphore(3))
     * so 2 GB RAM devices stay responsive while each key is evaluated independently.
     */
    suspend fun checkAllKeys(
        settings: AppSettings,
        forceModelRefresh: Boolean = false
    ): List<ApiKeyUiState> = withContext(Dispatchers.IO) {
        if (settings.offlineOnlyMode) {
            _healthProgress.value = ApiHealthCheckProgress(isRunning = false, currentLabel = "Offline mode — checks skipped")
            refreshStates(settings)
            return@withContext emptyList()
        }
        val allKeys = keyStore.listKeys()
        if (allKeys.isEmpty()) {
            _healthProgress.value = ApiHealthCheckProgress(0, 0, false, "")
            refreshStates(settings)
            return@withContext emptyList()
        }
        val completed = AtomicInteger(0)
        val total = allKeys.size
        _healthProgress.value = ApiHealthCheckProgress(0, total, true, "Checking $total API key(s)...")
        val semaphore = Semaphore(MAX_CONCURRENT_CHECKS)

        val results = coroutineScope {
            allKeys.map { meta ->
                async {
                    semaphore.withPermit {
                        _healthProgress.value = _healthProgress.value.copy(currentLabel = meta.label)
                        val res = runSingleKeyCheck(meta, settings, forceModelRefresh = forceModelRefresh, runGenerationTest = true)
                        val done = completed.incrementAndGet()
                        _healthProgress.value = ApiHealthCheckProgress(
                            completed = done,
                            total = total,
                            isRunning = done < total,
                            currentLabel = if (done < total) "Checked ${meta.label}" else "All checks complete"
                        )
                        res
                    }
                }
            }.awaitAll()
        }
        _healthProgress.value = ApiHealthCheckProgress(total, total, false, "All checks complete")
        refreshStates(settings)
        results.filterNotNull()
    }

    suspend fun checkSingleKey(
        keyId: String,
        settings: AppSettings,
        forceModelRefresh: Boolean = false
    ): ApiKeyUiState? = withContext(Dispatchers.IO) {
        if (settings.offlineOnlyMode) return@withContext null
        val meta = keyStore.getKeyMeta(keyId) ?: return@withContext null
        val res = runSingleKeyCheck(meta, settings, forceModelRefresh = forceModelRefresh, runGenerationTest = true)
        refreshStates(settings)
        res
    }

    suspend fun refreshModelsForKey(
        keyId: String,
        settings: AppSettings
    ): ApiKeyUiState? = withContext(Dispatchers.IO) {
        if (settings.offlineOnlyMode) return@withContext null
        val meta = keyStore.getKeyMeta(keyId) ?: return@withContext null
        if (!markCheckStarted(keyId, settings)) return@withContext getKeyUiState(keyId, settings)
        try {
            val apiKey = keyStore.getKeyById(keyId)
            if (apiKey.isNullOrBlank()) {
                setKeyHealth(
                    keyId,
                    RuntimeKeyHealth(
                        healthStatus = ApiKeyHealthStatus.INVALID_KEY,
                        validationStatus = "Missing secret",
                        isKeyValid = false,
                        connectionStatus = "Disconnected",
                        errorCode = ApiErrorCode.INVALID_API_KEY,
                        lastCheckedAtMillis = System.currentTimeMillis(),
                        lastError = "Stored key could not be decrypted. Please re-enter it."
                    )
                )
            } else {
                val now = System.currentTimeMillis()
                val prev = keyHealthMap[keyId] ?: RuntimeKeyHealth()
                val discovery = ProviderApiClients.discoverModels(meta.provider, apiKey, keyStore)
                if (discovery.succeeded) {
                    if (meta.provider == AiProviderId.OPENROUTER) {
                        openRouterCatalog = discovery.models
                        openRouterCatalogFetchedAt = now
                        openRouterCatalogVerifiedLive = true
                    }
                    setKeyHealth(
                        keyId,
                        prev.copy(
                            isKeyValid = if (meta.provider != AiProviderId.OPENROUTER) true else prev.isKeyValid,
                            validationStatus = if (meta.provider != AiProviderId.OPENROUTER) "Valid" else prev.validationStatus,
                            connectionStatus = "Connected",
                            quotaSummary = discovery.quotaSummary ?: prev.quotaSummary,
                            discoveredModels = discovery.models,
                            modelsFetchedAtMillis = now,
                            modelsFetchedLive = true,
                            lastCheckedAtMillis = now,
                            lastSuccessfulCheckAtMillis = now,
                            lastError = null
                        )
                    )
                } else {
                    val err = discovery.error!!
                    setKeyHealth(
                        keyId,
                        prev.copy(
                            healthStatus = err.healthStatus,
                            isKeyValid = if (err.errorCode == ApiErrorCode.INVALID_API_KEY) false else prev.isKeyValid,
                            validationStatus = if (err.errorCode == ApiErrorCode.INVALID_API_KEY) "Invalid key" else prev.validationStatus,
                            connectionStatus = if (err.errorCode == ApiErrorCode.NETWORK_ERROR) "Network error" else "Error",
                            errorCode = err.errorCode,
                            quotaSummary = err.quotaSummary ?: prev.quotaSummary,
                            lastCheckedAtMillis = now,
                            lastError = err.message
                        )
                    )
                }
            }
        } catch (ce: CancellationException) {
            throw ce
        } finally {
            markCheckFinished(keyId, settings)
        }
        getKeyUiState(keyId, settings)
    }

    suspend fun testModelForKey(
        keyId: String,
        modelIdOverride: String?,
        settings: AppSettings
    ): ApiKeyUiState? = withContext(Dispatchers.IO) {
        if (settings.offlineOnlyMode) return@withContext null
        val meta = keyStore.getKeyMeta(keyId) ?: return@withContext null
        if (!modelIdOverride.isNullOrBlank()) {
            keyStore.updateKey(keyId, selectedModel = modelIdOverride.trim())
        }
        val updatedMeta = keyStore.getKeyMeta(keyId) ?: meta
        val res = runSingleKeyCheck(updatedMeta, settings, forceModelRefresh = false, runGenerationTest = true)
        refreshStates(settings)
        res
    }

    fun testConnection(provider: AiProviderId, settings: AppSettings): ProviderUiState {
        val meta = keyStore.getPreferredKeyMeta(provider)
        if (meta == null) {
            refreshStates(settings)
            return _providerStates.value.first { it.id == provider }
        }
        runSingleKeyCheckSync(meta, settings, forceModelRefresh = provider == AiProviderId.OPENROUTER, runGenerationTest = true)
        refreshStates(settings)
        return _providerStates.value.first { it.id == provider }
    }

    fun refreshOpenRouterFreeCatalog(forceRefresh: Boolean = false): List<FreeModelOption> {
        val now = System.currentTimeMillis()
        if (!forceRefresh && openRouterCatalogVerifiedLive && (now - openRouterCatalogFetchedAt) < MODEL_CACHE_TTL_MS) {
            return openRouterCatalog.filter { it.freeTierStatus == FreeTierStatus.VERIFIED_FREE }.map { it.toFreeModelOption() }
        }
        return try {
            val discovery = ProviderApiClients.discoverModels(AiProviderId.OPENROUTER, "", keyStore)
            if (discovery.succeeded && discovery.models.isNotEmpty()) {
                openRouterCatalog = discovery.models
                openRouterCatalogFetchedAt = now
                openRouterCatalogVerifiedLive = true
            }
            openRouterCatalog.filter { it.freeTierStatus == FreeTierStatus.VERIFIED_FREE }.map { it.toFreeModelOption() }
        } catch (_: Exception) {
            openRouterCatalog.filter { it.freeTierStatus == FreeTierStatus.VERIFIED_FREE }.map { it.toFreeModelOption() }
        }
    }

    internal fun verifyModelIsZeroCost(provider: AiProviderId, modelId: String, freeOnlyMode: Boolean = true): Boolean {
        val trimmed = modelId.trim()
        if (trimmed.isEmpty()) return false
        return when (provider) {
            AiProviderId.WOLFRAM_ALPHA -> true
            AiProviderId.GEMINI, AiProviderId.GROQ -> {
                // Gemini & Groq endpoints do not expose per-account billing status.
                // Never falsely block live-discovered models; free-tier verification status is surfaced honestly as UNVERIFIED.
                true
            }
            AiProviderId.OPENROUTER -> {
                val now = System.currentTimeMillis()
                if (!openRouterCatalogVerifiedLive || (now - openRouterCatalogFetchedAt) >= MODEL_CACHE_TTL_MS) {
                    refreshOpenRouterFreeCatalog(forceRefresh = !openRouterCatalogVerifiedLive)
                }
                if (openRouterCatalogVerifiedLive) {
                    val found = openRouterCatalog.firstOrNull { it.id == trimmed } ?: return false
                    when (found.freeTierStatus) {
                        FreeTierStatus.VERIFIED_FREE -> true
                        FreeTierStatus.PAID -> false
                        FreeTierStatus.UNVERIFIED -> !freeOnlyMode
                    }
                } else {
                    // Fail closed if catalog cannot be verified live
                    trimmed.endsWith(":free", ignoreCase = true) &&
                        FreeProviderCatalog.openRouterDefaultFreeModels.any { it.id == trimmed }
                }
            }
        }
    }

    /**
     * Online Math Verification with safe fallback across configured Wolfram|Alpha and AI keys.
     */
    internal fun verifyMathOrScience(
        question: String,
        classified: ClassifiedQuestion,
        settings: AppSettings
    ): MathSolveResult? {
        if (settings.offlineOnlyMode) return null
        val candidates = buildCandidateKeyList(settings, includeWolfram = true)
        if (candidates.isEmpty()) return null
        return executeWithFallback(
            candidates = candidates,
            question = question,
            classified = classified,
            settings = settings,
            source = ProblemSource.MANUAL,
            confidence = null,
            mathVerificationOnly = true,
            rawOverride = question
        )
    }

    /**
     * Queries configured & healthy AI provider(s) for non-math questions.
     * Tries preferred provider & key first, then other valid keys of the same provider,
     * then other configured providers if [AppSettings.autoFallbackEnabled] is true.
     */
    internal fun queryPrimaryConfiguredAi(
        rawInput: String,
        classified: ClassifiedQuestion,
        settings: AppSettings,
        source: ProblemSource,
        confidence: Float?
    ): MathSolveResult? {
        if (settings.offlineOnlyMode) return null
        val candidates = buildCandidateKeyList(settings, includeWolfram = false)
        if (candidates.isEmpty()) return null
        return executeWithFallback(
            candidates = candidates,
            question = classified.cleanedQuestion,
            classified = classified,
            settings = settings,
            source = source,
            confidence = confidence,
            mathVerificationOnly = false,
            rawOverride = rawInput
        )
    }

    private fun executeWithFallback(
        candidates: List<StoredApiKeyMeta>,
        question: String,
        classified: ClassifiedQuestion,
        settings: AppSettings,
        source: ProblemSource,
        confidence: Float?,
        mathVerificationOnly: Boolean,
        rawOverride: String
    ): MathSolveResult? {
        var lastFailure: MathSolveResult.Failure? = null
        val maxAttempts = candidates.size.coerceAtMost(MAX_FALLBACK_ATTEMPTS)

        for (i in 0 until maxAttempts) {
            val meta = candidates[i]
            val result = querySingleKey(
                meta = meta,
                question = question,
                classified = classified,
                settings = settings,
                source = source,
                confidence = confidence,
                mathVerificationOnly = mathVerificationOnly,
                rawOverride = rawOverride
            )
            if (result is MathSolveResult.Success) {
                return result
            }
            val fail = result as MathSolveResult.Failure
            lastFailure = fail
            // Never endlessly retry; advance only when another eligible candidate exists and error is recoverable
            val errCode = keyHealthMap[meta.id]?.errorCode
            val canFallback = errCode in RECOVERABLE_FALLBACK_CODES ||
                fail.errorType == QuizErrorType.MODEL_UNAVAILABLE ||
                fail.errorType == QuizErrorType.PAID_MODEL_BLOCKED ||
                fail.errorType == QuizErrorType.FREE_QUOTA_EXHAUSTED ||
                fail.errorType == QuizErrorType.RATE_LIMIT_EXCEEDED ||
                fail.errorType == QuizErrorType.PROVIDER_UNAVAILABLE ||
                fail.errorType == QuizErrorType.NO_INTERNET ||
                fail.errorType == QuizErrorType.INVALID_API_KEY
            if (!canFallback) break
        }
        return lastFailure
    }

    private fun querySingleKey(
        meta: StoredApiKeyMeta,
        question: String,
        classified: ClassifiedQuestion,
        settings: AppSettings,
        source: ProblemSource,
        confidence: Float?,
        mathVerificationOnly: Boolean,
        rawOverride: String
    ): MathSolveResult {
        val apiKey = keyStore.getKeyById(meta.id)
            ?: return providerFailure(rawOverride, classified, QuizErrorType.MISSING_API_KEY, "${meta.label} secret is missing.")

        val model = meta.selectedModel.ifBlank { selectedModelFor(meta.provider, settings) }

        if (meta.provider != AiProviderId.WOLFRAM_ALPHA && !verifyModelIsZeroCost(meta.provider, model, settings.freeOnlyMode)) {
            val msg = "Blocked paid or unverified model \"$model\" on ${meta.provider.displayName} (${meta.label}) for free-tier safety."
            updateKeyRuntime(meta.id) { prev ->
                prev.copy(
                    healthStatus = ApiKeyHealthStatus.ACCESS_RESTRICTED,
                    errorCode = ApiErrorCode.BILLING_OR_ACCESS_RESTRICTION,
                    lastCheckedAtMillis = System.currentTimeMillis(),
                    lastError = keyStore.redactSecrets(msg)
                )
            }
            return providerFailure(rawOverride, classified, QuizErrorType.PAID_MODEL_BLOCKED, msg)
        }

        // Check cached model list for unsupported generation capability (Gemini/Groq)
        val cachedModels = keyHealthMap[meta.id]?.discoveredModels.orEmpty()
        val matchedDiscovered = cachedModels.firstOrNull { it.id == model }
        if (meta.provider != AiProviderId.WOLFRAM_ALPHA && matchedDiscovered != null && !matchedDiscovered.supportsGeneration) {
            val msg = "Model \"$model\" on ${meta.label} does not support text generation."
            updateKeyRuntime(meta.id) { prev ->
                prev.copy(
                    healthStatus = ApiKeyHealthStatus.MODEL_UNAVAILABLE,
                    errorCode = ApiErrorCode.UNSUPPORTED_METHOD,
                    generationTestResult = msg,
                    generationTestPassed = false,
                    lastCheckedAtMillis = System.currentTimeMillis(),
                    lastError = keyStore.redactSecrets(msg)
                )
            }
            return providerFailure(rawOverride, classified, QuizErrorType.MODEL_UNAVAILABLE, msg)
        }

        val prompt = if (meta.provider == AiProviderId.WOLFRAM_ALPHA) {
            question
        } else {
            buildStrictEducationalPrompt(question, classified, mathVerificationOnly)
        }

        ApiUsageTracker.recordRequest(meta.provider.displayName)
        val resp = ProviderApiClients.executeGeneration(
            provider = meta.provider,
            apiKey = apiKey,
            model = model,
            prompt = prompt
        )
        val now = System.currentTimeMillis()
        if (resp.statusCode in 200..299) {
            val parsedText = ProviderApiClients.extractAnswerText(meta.provider, resp.body)
            val quotaInfo = ProviderApiClients.extractQuotaSummary(resp.headers)
            if (parsedText.isNullOrBlank()) {
                ApiUsageTracker.recordErrorOrRetry()
                return providerFailure(rawOverride, classified, QuizErrorType.NO_RELIABLE_ANSWER, "${meta.provider.displayName} (${meta.label}) returned an empty response.")
            }
            val prevTier = keyHealthMap[meta.id]?.freeTierStatus ?: FreeTierStatus.UNVERIFIED
            val resolvedTier = if (meta.provider == AiProviderId.OPENROUTER && openRouterCatalogVerifiedLive) {
                openRouterCatalog.firstOrNull { it.id == model }?.freeTierStatus ?: prevTier
            } else {
                prevTier
            }
            updateKeyRuntime(meta.id) { prev ->
                prev.copy(
                    isKeyValid = true,
                    validationStatus = "Valid",
                    connectionStatus = "Connected",
                    healthStatus = ApiKeyHealthStatus.WORKING,
                    errorCode = ApiErrorCode.SUCCESS,
                    freeTierStatus = resolvedTier,
                    generationTestResult = "OK ($model)",
                    generationTestPassed = true,
                    quotaSummary = quotaInfo ?: prev.quotaSummary,
                    lastCheckedAtMillis = now,
                    lastSuccessfulCheckAtMillis = now,
                    lastError = null,
                    cooldownUntilMillis = null
                )
            }
            val displayProvider = if (meta.provider == AiProviderId.WOLFRAM_ALPHA) {
                "${meta.provider.displayName} [${meta.label}]"
            } else {
                "${meta.provider.displayName} [${meta.label}] ($model)"
            }
            return if (meta.provider == AiProviderId.WOLFRAM_ALPHA) {
                MathSolveResult.Success(
                    rawInput = rawOverride,
                    interpretedExpression = question,
                    answer = parsedText,
                    steps = listOf("Verified via Wolfram|Alpha Short Answers API (${meta.label})"),
                    subject = classified.subject,
                    questionType = classified.questionType,
                    explanation = "Wolfram|Alpha computation: $parsedText",
                    sources = listOf(SourceReference("Wolfram|Alpha Computation", "https://www.wolframalpha.com/", "Wolfram|Alpha")),
                    isOnlineResult = true,
                    verificationStatus = VerificationStatus.ONLINE_AI_ASSISTED,
                    providerUsed = displayProvider
                )
            } else {
                parseStructuredAiReply(
                    rawInput = rawOverride,
                    classified = classified,
                    rawReply = parsedText,
                    providerName = displayProvider,
                    source = source,
                    confidence = confidence
                )
            }
        }

        if (meta.provider == AiProviderId.WOLFRAM_ALPHA && resp.statusCode == 501) {
            ApiUsageTracker.recordErrorOrRetry()
            return providerFailure(rawOverride, classified, QuizErrorType.NO_RELIABLE_ANSWER, "Wolfram|Alpha could not interpret this query.")
        }

        ApiUsageTracker.recordErrorOrRetry()
        val err = ProviderApiClients.classifyHttpError(meta.provider, resp, keyStore)
        val cooldownUntil = when (err.errorCode) {
            ApiErrorCode.RATE_LIMITED -> now + (err.retryAfterSeconds?.coerceIn(30L, 3600L) ?: 60L) * 1000L
            ApiErrorCode.QUOTA_EXCEEDED -> now + (err.retryAfterSeconds?.coerceIn(60L, 3600L) ?: 600L) * 1000L
            else -> null
        }
        updateKeyRuntime(meta.id) { prev ->
            // Preserve valid key status when error is model-specific, rate-limited, quota, or transient server error
            val keyValidAfter = when (err.errorCode) {
                ApiErrorCode.INVALID_API_KEY -> false
                ApiErrorCode.MODEL_NOT_FOUND,
                ApiErrorCode.UNSUPPORTED_METHOD,
                ApiErrorCode.RATE_LIMITED,
                ApiErrorCode.QUOTA_EXCEEDED -> prev.isKeyValid
                else -> prev.isKeyValid
            }
            val valLabel = when {
                err.errorCode == ApiErrorCode.INVALID_API_KEY -> "Invalid key"
                keyValidAfter == true -> "Valid"
                else -> prev.validationStatus
            }
            prev.copy(
                healthStatus = err.healthStatus,
                isKeyValid = keyValidAfter,
                validationStatus = valLabel,
                connectionStatus = if (err.errorCode == ApiErrorCode.NETWORK_ERROR) "Network error" else "Connected",
                errorCode = err.errorCode,
                generationTestResult = "Failed: ${err.healthStatus.label}",
                generationTestPassed = false,
                quotaSummary = err.quotaSummary ?: prev.quotaSummary,
                lastCheckedAtMillis = now,
                lastError = err.message,
                cooldownUntilMillis = cooldownUntil ?: prev.cooldownUntilMillis
            )
        }
        return providerFailure(rawOverride, classified, err.quizErrorType, err.message)
    }

    private fun runSingleKeyCheck(
        meta: StoredApiKeyMeta,
        settings: AppSettings,
        forceModelRefresh: Boolean,
        runGenerationTest: Boolean
    ): ApiKeyUiState? {
        if (!markCheckStarted(meta.id, settings)) return getKeyUiState(meta.id, settings)
        return try {
            runSingleKeyCheckSync(meta, settings, forceModelRefresh, runGenerationTest)
        } finally {
            markCheckFinished(meta.id, settings)
        }
    }

    private fun runSingleKeyCheckSync(
        meta: StoredApiKeyMeta,
        settings: AppSettings,
        forceModelRefresh: Boolean,
        runGenerationTest: Boolean
    ): ApiKeyUiState? {
        val now = System.currentTimeMillis()
        val apiKey = keyStore.getKeyById(meta.id)
        if (apiKey.isNullOrBlank()) {
            setKeyHealth(
                meta.id,
                RuntimeKeyHealth(
                    healthStatus = ApiKeyHealthStatus.INVALID_KEY,
                    validationStatus = "Missing secret",
                    isKeyValid = false,
                    connectionStatus = "Disconnected",
                    errorCode = ApiErrorCode.INVALID_API_KEY,
                    generationTestResult = "Skipped",
                    generationTestPassed = false,
                    lastCheckedAtMillis = now,
                    lastError = "Saved secret is unavailable. Re-enter this key."
                )
            )
            return getKeyUiState(meta.id, settings)
        }

        val prev = keyHealthMap[meta.id] ?: RuntimeKeyHealth()
        val model = meta.selectedModel.ifBlank { selectedModelFor(meta.provider, settings) }

        // Step 1: Validate key & discover models independently using official endpoint
        val needsDiscovery = forceModelRefresh ||
            !prev.modelsFetchedLive ||
            (now - prev.modelsFetchedAtMillis) >= MODEL_CACHE_TTL_MS

        var discovered = prev.discoveredModels
        var fetchedLive = prev.modelsFetchedLive
        var fetchedAt = prev.modelsFetchedAtMillis
        var keyValid = false
        var validationText = "Not tested"
        var freeTier = prev.freeTierStatus
        var quota = prev.quotaSummary
        var lastSuccess = prev.lastSuccessfulCheckAtMillis

        when (meta.provider) {
            AiProviderId.GEMINI, AiProviderId.GROQ -> {
                val discovery = if (needsDiscovery) {
                    ProviderApiClients.discoverModels(meta.provider, apiKey, keyStore)
                } else {
                    ModelDiscoveryOutcome(succeeded = true, models = discovered, quotaSummary = quota)
                }
                if (!discovery.succeeded) {
                    val err = discovery.error!!
                    setKeyHealth(
                        meta.id,
                        prev.copy(
                            healthStatus = err.healthStatus,
                            isKeyValid = if (err.errorCode == ApiErrorCode.INVALID_API_KEY) false else prev.isKeyValid,
                            validationStatus = if (err.errorCode == ApiErrorCode.INVALID_API_KEY) "Invalid key" else err.healthStatus.label,
                            connectionStatus = if (err.errorCode == ApiErrorCode.NETWORK_ERROR) "Network error" else "Error",
                            errorCode = err.errorCode,
                            generationTestResult = "Skipped (${err.healthStatus.label})",
                            generationTestPassed = false,
                            quotaSummary = err.quotaSummary ?: quota,
                            lastCheckedAtMillis = now,
                            lastError = err.message,
                            cooldownUntilMillis = when (err.errorCode) {
                                ApiErrorCode.RATE_LIMITED -> now + (err.retryAfterSeconds?.coerceIn(30L, 3600L) ?: 60L) * 1000L
                                ApiErrorCode.QUOTA_EXCEEDED -> now + (err.retryAfterSeconds?.coerceIn(60L, 3600L) ?: 600L) * 1000L
                                else -> prev.cooldownUntilMillis
                            }
                        )
                    )
                    return getKeyUiState(meta.id, settings)
                }
                keyValid = true
                discovered = discovery.models
                fetchedLive = true
                fetchedAt = now
                freeTier = FreeTierStatus.UNVERIFIED
                quota = discovery.quotaSummary ?: quota
                val genCount = discovered.count { it.supportsGeneration }
                validationText = "Valid ($genCount gen models)"
                lastSuccess = now
            }
            AiProviderId.OPENROUTER -> {
                val valOutcome = ProviderApiClients.validateKey(AiProviderId.OPENROUTER, apiKey, keyStore)
                if (!valOutcome.isValid) {
                    val err = valOutcome.error!!
                    setKeyHealth(
                        meta.id,
                        prev.copy(
                            healthStatus = err.healthStatus,
                            isKeyValid = if (err.errorCode == ApiErrorCode.INVALID_API_KEY) false else prev.isKeyValid,
                            validationStatus = if (err.errorCode == ApiErrorCode.INVALID_API_KEY) "Invalid key" else err.healthStatus.label,
                            connectionStatus = if (err.errorCode == ApiErrorCode.NETWORK_ERROR) "Network error" else "Error",
                            errorCode = err.errorCode,
                            generationTestResult = "Skipped (${err.healthStatus.label})",
                            generationTestPassed = false,
                            quotaSummary = err.quotaSummary ?: quota,
                            lastCheckedAtMillis = now,
                            lastError = err.message
                        )
                    )
                    return getKeyUiState(meta.id, settings)
                }
                keyValid = true
                freeTier = valOutcome.freeTierStatus
                quota = valOutcome.quotaSummary ?: quota
                validationText = "Valid"
                lastSuccess = now

                val catFresh = openRouterCatalogVerifiedLive && (now - openRouterCatalogFetchedAt) < MODEL_CACHE_TTL_MS && !forceModelRefresh
                if (!catFresh) {
                    val disc = ProviderApiClients.discoverModels(AiProviderId.OPENROUTER, apiKey, keyStore)
                    if (disc.succeeded && disc.models.isNotEmpty()) {
                        openRouterCatalog = disc.models
                        openRouterCatalogFetchedAt = now
                        openRouterCatalogVerifiedLive = true
                        discovered = disc.models
                        fetchedLive = true
                        fetchedAt = now
                    }
                } else {
                    discovered = openRouterCatalog
                    fetchedLive = true
                    fetchedAt = openRouterCatalogFetchedAt
                }
            }
            AiProviderId.WOLFRAM_ALPHA -> {
                val valOutcome = ProviderApiClients.validateKey(AiProviderId.WOLFRAM_ALPHA, apiKey, keyStore)
                if (!valOutcome.isValid) {
                    val err = valOutcome.error!!
                    setKeyHealth(
                        meta.id,
                        prev.copy(
                            healthStatus = err.healthStatus,
                            isKeyValid = if (err.errorCode == ApiErrorCode.INVALID_API_KEY) false else prev.isKeyValid,
                            validationStatus = if (err.errorCode == ApiErrorCode.INVALID_API_KEY) "Invalid key" else err.healthStatus.label,
                            connectionStatus = if (err.errorCode == ApiErrorCode.NETWORK_ERROR) "Network error" else "Error",
                            errorCode = err.errorCode,
                            generationTestResult = "Failed: ${err.healthStatus.label}",
                            generationTestPassed = false,
                            quotaSummary = err.quotaSummary ?: quota,
                            lastCheckedAtMillis = now,
                            lastError = err.message
                        )
                    )
                    return getKeyUiState(meta.id, settings)
                }
                setKeyHealth(
                    meta.id,
                    prev.copy(
                        healthStatus = ApiKeyHealthStatus.WORKING,
                        isKeyValid = true,
                        validationStatus = "Valid",
                        connectionStatus = "Connected",
                        errorCode = ApiErrorCode.SUCCESS,
                        generationTestResult = "Passed (2+2)",
                        generationTestPassed = true,
                        freeTierStatus = valOutcome.freeTierStatus,
                        quotaSummary = valOutcome.quotaSummary ?: quota,
                        lastCheckedAtMillis = now,
                        lastSuccessfulCheckAtMillis = now,
                        lastError = null,
                        cooldownUntilMillis = null,
                        discoveredModels = FreeProviderCatalog.defaultDiscoveredModelsFor(AiProviderId.WOLFRAM_ALPHA),
                        modelsFetchedAtMillis = now,
                        modelsFetchedLive = true
                    )
                )
                return getKeyUiState(meta.id, settings)
            }
        }

        // Step 2: Independently verify selected model availability & free-tier rules
        val matchedModel = discovered.firstOrNull { it.id == model }
        if (discovered.isNotEmpty() && matchedModel == null) {
            setKeyHealth(
                meta.id,
                prev.copy(
                    healthStatus = ApiKeyHealthStatus.MODEL_UNAVAILABLE,
                    isKeyValid = keyValid,
                    validationStatus = validationText,
                    connectionStatus = "Connected",
                    errorCode = ApiErrorCode.MODEL_NOT_FOUND,
                    generationTestResult = "Model \"$model\" not available on this key",
                    generationTestPassed = false,
                    freeTierStatus = freeTier,
                    quotaSummary = quota,
                    lastCheckedAtMillis = now,
                    lastSuccessfulCheckAtMillis = lastSuccess,
                    lastError = "Key is valid, but model \"$model\" was not found in the provider's model list.",
                    discoveredModels = discovered,
                    modelsFetchedAtMillis = fetchedAt,
                    modelsFetchedLive = fetchedLive
                )
            )
            return getKeyUiState(meta.id, settings)
        }
        if (matchedModel != null && !matchedModel.supportsGeneration) {
            setKeyHealth(
                meta.id,
                prev.copy(
                    healthStatus = ApiKeyHealthStatus.MODEL_UNAVAILABLE,
                    isKeyValid = keyValid,
                    validationStatus = validationText,
                    connectionStatus = "Connected",
                    errorCode = ApiErrorCode.UNSUPPORTED_METHOD,
                    generationTestResult = "Unsupported for text generation",
                    generationTestPassed = false,
                    freeTierStatus = freeTier,
                    quotaSummary = quota,
                    lastCheckedAtMillis = now,
                    lastSuccessfulCheckAtMillis = lastSuccess,
                    lastError = "Key is valid, but \"$model\" does not support text generation.",
                    discoveredModels = discovered,
                    modelsFetchedAtMillis = fetchedAt,
                    modelsFetchedLive = fetchedLive
                )
            )
            return getKeyUiState(meta.id, settings)
        }

        if (meta.provider == AiProviderId.OPENROUTER && matchedModel != null) {
            if (matchedModel.freeTierStatus == FreeTierStatus.PAID ||
                (settings.freeOnlyMode && matchedModel.freeTierStatus == FreeTierStatus.UNVERIFIED)
            ) {
                val msg = if (matchedModel.freeTierStatus == FreeTierStatus.PAID) {
                    "Key is valid, but \"$model\" is a paid model and is blocked."
                } else {
                    "Key is valid, but pricing for \"$model\" is unverified (blocked in Free-Only mode)."
                }
                setKeyHealth(
                    meta.id,
                    prev.copy(
                        healthStatus = ApiKeyHealthStatus.FREE_TIER_UNVERIFIED,
                        isKeyValid = keyValid,
                        validationStatus = validationText,
                        connectionStatus = "Connected",
                        errorCode = ApiErrorCode.BILLING_OR_ACCESS_RESTRICTION,
                        generationTestResult = "Blocked (Free-Only protection)",
                        generationTestPassed = false,
                        freeTierStatus = matchedModel.freeTierStatus,
                        quotaSummary = quota,
                        lastCheckedAtMillis = now,
                        lastSuccessfulCheckAtMillis = lastSuccess,
                        lastError = msg,
                        discoveredModels = discovered,
                        modelsFetchedAtMillis = fetchedAt,
                        modelsFetchedLive = fetchedLive
                    )
                )
                return getKeyUiState(meta.id, settings)
            }
            freeTier = matchedModel.freeTierStatus
        }

        if (!runGenerationTest) {
            setKeyHealth(
                meta.id,
                prev.copy(
                    healthStatus = if (freeTier == FreeTierStatus.VERIFIED_FREE) ApiKeyHealthStatus.WORKING else ApiKeyHealthStatus.FREE_TIER_UNVERIFIED,
                    isKeyValid = keyValid,
                    validationStatus = validationText,
                    connectionStatus = "Connected",
                    errorCode = ApiErrorCode.SUCCESS,
                    freeTierStatus = freeTier,
                    quotaSummary = quota,
                    lastCheckedAtMillis = now,
                    lastSuccessfulCheckAtMillis = now,
                    lastError = null,
                    discoveredModels = discovered,
                    modelsFetchedAtMillis = fetchedAt,
                    modelsFetchedLive = fetchedLive
                )
            )
            return getKeyUiState(meta.id, settings)
        }

        // Step 3: Minimal generation probe
        val genResp = ProviderApiClients.executeGeneration(
            provider = meta.provider,
            apiKey = apiKey,
            model = model,
            prompt = "Reply with only 4: What is 2+2?",
            maxTokens = 32
        )
        val genQuota = ProviderApiClients.extractQuotaSummary(genResp.headers) ?: quota
        if (genResp.statusCode in 200..299) {
            val answer = ProviderApiClients.extractAnswerText(meta.provider, genResp.body)
            val status = ApiKeyHealthStatus.WORKING
            setKeyHealth(
                meta.id,
                prev.copy(
                    healthStatus = status,
                    isKeyValid = true,
                    validationStatus = validationText,
                    connectionStatus = "Connected",
                    errorCode = ApiErrorCode.SUCCESS,
                    generationTestResult = if (!answer.isNullOrBlank()) "Passed ($model)" else "Connected (empty reply)",
                    generationTestPassed = !answer.isNullOrBlank(),
                    freeTierStatus = freeTier,
                    quotaSummary = genQuota,
                    lastCheckedAtMillis = now,
                    lastSuccessfulCheckAtMillis = now,
                    lastError = null,
                    cooldownUntilMillis = null,
                    discoveredModels = discovered,
                    modelsFetchedAtMillis = fetchedAt,
                    modelsFetchedLive = fetchedLive
                )
            )
        } else {
            val err = ProviderApiClients.classifyHttpError(meta.provider, genResp, keyStore)
            val cooldown = when (err.errorCode) {
                ApiErrorCode.RATE_LIMITED -> now + (err.retryAfterSeconds?.coerceIn(30L, 3600L) ?: 60L) * 1000L
                ApiErrorCode.QUOTA_EXCEEDED -> now + (err.retryAfterSeconds?.coerceIn(60L, 3600L) ?: 600L) * 1000L
                else -> prev.cooldownUntilMillis
            }
            // Key validation succeeded in Step 1, so preserve `isKeyValid = true` unless provider explicitly rejected the key!
            setKeyHealth(
                meta.id,
                prev.copy(
                    healthStatus = err.healthStatus,
                    isKeyValid = if (err.errorCode == ApiErrorCode.INVALID_API_KEY) false else true,
                    validationStatus = if (err.errorCode == ApiErrorCode.INVALID_API_KEY) "Invalid key" else validationText,
                    connectionStatus = if (err.errorCode == ApiErrorCode.NETWORK_ERROR) "Network error" else "Connected",
                    errorCode = err.errorCode,
                    generationTestResult = "Failed: ${err.healthStatus.label}",
                    generationTestPassed = false,
                    freeTierStatus = freeTier,
                    quotaSummary = err.quotaSummary ?: genQuota,
                    lastCheckedAtMillis = now,
                    lastSuccessfulCheckAtMillis = lastSuccess,
                    lastError = err.message,
                    cooldownUntilMillis = cooldown,
                    discoveredModels = discovered,
                    modelsFetchedAtMillis = fetchedAt,
                    modelsFetchedLive = fetchedLive
                )
            )
        }
        return getKeyUiState(meta.id, settings)
    }

    internal fun buildCandidateKeyList(settings: AppSettings, includeWolfram: Boolean): List<StoredApiKeyMeta> {
        if (settings.offlineOnlyMode) return emptyList()
        val ordered = parsePriorityOrder(settings.providerPriorityOrder)
            .filter { includeWolfram || it != AiProviderId.WOLFRAM_ALPHA }
            .filter { isEnabled(it, settings) }

        val preferredEnum = AiProviderId.entries.firstOrNull { it.name == settings.preferredProvider }
        val providerOrder = when {
            preferredEnum != null && preferredEnum in ordered -> {
                if (settings.autoFallbackEnabled) {
                    listOf(preferredEnum) + ordered.filterNot { it == preferredEnum }
                } else {
                    listOf(preferredEnum)
                }
            }
            preferredEnum != null && !settings.autoFallbackEnabled -> emptyList()
            else -> ordered
        }

        val candidates = mutableListOf<StoredApiKeyMeta>()
        for (provider in providerOrder) {
            val eligible = eligibleKeysForProvider(provider)
            candidates.addAll(eligible)
            if (!settings.autoFallbackEnabled) break
        }
        return candidates
    }

    private fun eligibleKeysForProvider(provider: AiProviderId): List<StoredApiKeyMeta> {
        val now = System.currentTimeMillis()
        val keys = keyStore.listKeys(provider)
        val sorted = keys.sortedByDescending { it.isPreferred }
        return sorted.filter { meta ->
            val rt = keyHealthMap[meta.id] ?: return@filter true
            if (rt.healthStatus == ApiKeyHealthStatus.INVALID_KEY) return@filter false
            if (rt.healthStatus == ApiKeyHealthStatus.QUOTA_EXHAUSTED && (rt.cooldownUntilMillis == null || rt.cooldownUntilMillis > now)) return@filter false
            if (rt.healthStatus == ApiKeyHealthStatus.ACCESS_RESTRICTED && rt.errorCode == ApiErrorCode.BILLING_OR_ACCESS_RESTRICTION) return@filter false
            if (rt.cooldownUntilMillis != null && rt.cooldownUntilMillis > now) return@filter false
            true
        }
    }

    private fun summarizeProviderHealth(keys: List<ApiKeyUiState>): ProviderHealthStatus {
        if (keys.isEmpty()) return ProviderHealthStatus.UNCONFIGURED
        if (keys.any { it.healthStatus == ApiKeyHealthStatus.WORKING }) return ProviderHealthStatus.HEALTHY
        if (keys.any { it.healthStatus == ApiKeyHealthStatus.NOT_TESTED }) return ProviderHealthStatus.READY
        if (keys.any { it.healthStatus == ApiKeyHealthStatus.FREE_TIER_UNVERIFIED }) return ProviderHealthStatus.READY
        if (keys.all { it.healthStatus == ApiKeyHealthStatus.INVALID_KEY }) return ProviderHealthStatus.INVALID_KEY
        if (keys.all { it.healthStatus == ApiKeyHealthStatus.QUOTA_EXHAUSTED }) return ProviderHealthStatus.QUOTA_EXHAUSTED
        if (keys.any { it.healthStatus == ApiKeyHealthStatus.RATE_LIMITED }) return ProviderHealthStatus.RATE_LIMITED
        if (keys.any { it.healthStatus == ApiKeyHealthStatus.MODEL_UNAVAILABLE }) return ProviderHealthStatus.MODEL_UNAVAILABLE
        if (keys.any { it.healthStatus == ApiKeyHealthStatus.ACCESS_RESTRICTED }) return ProviderHealthStatus.PAID_MODEL_BLOCKED
        return ProviderHealthStatus.UNAVAILABLE
    }

    private fun markCheckStarted(keyId: String, settings: AppSettings): Boolean {
        val snapshot = synchronized(inFlightKeyChecks) {
            if (!inFlightKeyChecks.add(keyId)) return false
            HashSet(inFlightKeyChecks)
        }
        _checkingKeyIds.value = snapshot
        refreshStates(settings)
        return true
    }

    private fun markCheckFinished(keyId: String, settings: AppSettings) {
        val snapshot = synchronized(inFlightKeyChecks) {
            inFlightKeyChecks.remove(keyId)
            HashSet(inFlightKeyChecks)
        }
        _checkingKeyIds.value = snapshot
        refreshStates(settings)
    }

    private fun setKeyHealth(keyId: String, state: RuntimeKeyHealth) {
        keyHealthMap[keyId] = state
    }

    private fun updateKeyRuntime(keyId: String, transform: (RuntimeKeyHealth) -> RuntimeKeyHealth) {
        keyHealthMap.compute(keyId) { _, prev -> transform(prev ?: RuntimeKeyHealth()) }
    }

    private fun getKeyUiState(keyId: String, settings: AppSettings): ApiKeyUiState? {
        refreshStates(settings)
        return _providerStates.value.flatMap { it.keys }.firstOrNull { it.id == keyId }
    }

    private fun buildStrictEducationalPrompt(
        question: String,
        classified: ClassifiedQuestion,
        mathVerificationOnly: Boolean
    ): String {
        return if (mathVerificationOnly) {
            """
            Compute the exact direct final answer for this ${classified.subject.displayName} problem.
            Reply strictly on line 1 with ANSWER: <final value and units>
            Line 2 with EXPLANATION: <one concise sentence>
            Question: $question
            """.trimIndent()
        } else {
            val opts = if (classified.options.isNotEmpty()) {
                "\nOptions:\n" + classified.options.joinToString("\n") { "${it.label}) ${it.text}" }
            } else ""
            """
            You are an accurate academic quiz solver. Never guess; if uncertain say UNCERTAIN.
            Subject hint: ${classified.subject.displayName} (${classified.questionType.displayName})
            Reply strictly in this format:
            ANSWER: <direct concise final answer; include matching option letter if MCQ>
            EXPLANATION: <1-2 clear educational sentences>$opts
            Question: $question
            """.trimIndent()
        }
    }

    private fun parseStructuredAiReply(
        rawInput: String,
        classified: ClassifiedQuestion,
        rawReply: String,
        providerName: String,
        source: ProblemSource,
        confidence: Float?
    ): MathSolveResult.Success {
        val ansLine = Regex("""(?im)^ANSWER:\s*(.+)$""").find(rawReply)?.groupValues?.get(1)?.trim()
        val expLine = Regex("""(?im)^EXPLANATION:\s*(.+)$""").find(rawReply)?.groupValues?.get(1)?.trim()
        val directAnswer = ansLine ?: rawReply.lines().firstOrNull { it.isNotBlank() }?.trim() ?: rawReply
        val uncertain = directAnswer.contains("UNCERTAIN", ignoreCase = true)

        return MathSolveResult.Success(
            rawInput = rawInput,
            interpretedExpression = classified.cleanedQuestion,
            answer = directAnswer,
            steps = listOf(
                "Subject: ${classified.subject.displayName} • Provider: $providerName",
                expLine ?: "Answered via $providerName"
            ),
            confidence = confidence,
            source = source,
            subject = classified.subject,
            questionType = classified.questionType,
            explanation = expLine ?: rawReply.take(360),
            isUncertain = uncertain,
            verificationNote = "AI-assisted response from $providerName.",
            isOnlineResult = true,
            verificationStatus = VerificationStatus.ONLINE_AI_ASSISTED,
            providerUsed = providerName
        )
    }

    private fun providerFailure(
        rawInput: String,
        classified: ClassifiedQuestion,
        errorType: QuizErrorType,
        reason: String
    ): MathSolveResult.Failure {
        return MathSolveResult.Failure(
            rawInput = rawInput,
            interpretedExpression = classified.cleanedQuestion,
            reason = keyStore.redactSecrets(reason),
            subject = classified.subject,
            questionType = classified.questionType,
            needsManualReview = true,
            errorType = errorType
        )
    }

    private fun isEnabled(id: AiProviderId, settings: AppSettings): Boolean = when (id) {
        AiProviderId.WOLFRAM_ALPHA -> settings.wolframEnabled
        AiProviderId.GEMINI -> settings.geminiEnabled
        AiProviderId.GROQ -> settings.groqEnabled
        AiProviderId.OPENROUTER -> settings.openRouterEnabled
    }

    private fun selectedModelFor(id: AiProviderId, settings: AppSettings): String = when (id) {
        AiProviderId.WOLFRAM_ALPHA -> "short-answers-v1"
        AiProviderId.GEMINI -> settings.geminiModel
        AiProviderId.GROQ -> settings.groqModel
        AiProviderId.OPENROUTER -> settings.openRouterModel
    }

    private fun parsePriorityOrder(orderCsv: String): List<AiProviderId> {
        val parsed = orderCsv.split(',')
            .mapNotNull { token -> AiProviderId.entries.firstOrNull { it.name == token.trim() } }
            .distinct()
        return (parsed + AiProviderId.entries).distinct()
    }

    companion object {
        private const val MAX_CONCURRENT_CHECKS = 3
        private const val MAX_FALLBACK_ATTEMPTS = 8
        private const val MODEL_CACHE_TTL_MS = 10 * 60_000L

        private val RECOVERABLE_FALLBACK_CODES = setOf(
            ApiErrorCode.RATE_LIMITED,
            ApiErrorCode.QUOTA_EXCEEDED,
            ApiErrorCode.MODEL_NOT_FOUND,
            ApiErrorCode.UNSUPPORTED_METHOD,
            ApiErrorCode.SERVER_ERROR,
            ApiErrorCode.NETWORK_ERROR,
            ApiErrorCode.BILLING_OR_ACCESS_RESTRICTION,
            ApiErrorCode.INVALID_API_KEY
        )
    }
}
