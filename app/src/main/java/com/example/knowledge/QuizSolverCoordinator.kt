package com.example.knowledge

import android.content.Context
import android.graphics.Rect
import com.example.data.AppSettings
import com.example.data.HistoryRepository
import com.example.math.MathCandidate
import com.example.math.MathCandidateExtractor
import com.example.math.MathEngine
import com.example.math.MathSolveResult
import com.example.math.ProblemSource
import com.example.math.QuestionType
import com.example.math.SubjectCategory
import com.example.scanner.MainQuestionDetector
import com.example.scanner.MainQuestionSelection
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking

/**
 * Unified, single-flight, cache-backed QuizPilot verification coordinator (Parts 1–9):
 *
 * 1. Normalizes OCR/spelling noise & classifies Subject + Question Type.
 * 2. Computes canonical [QuestionFingerprint] and checks persistent [HistoryRepository] cache:
 *    - Identical solved questions reuse cached verified answer (0 network calls) unless [forceFresh].
 *    - Identical failed questions do NOT auto-retry unless [forceFresh] or input changed.
 * 3. Uses [SolveDeduplicator] so concurrent callers share at most ONE in-flight solve.
 * 4. Enforces strict Offline vs Online mode separation:
 *    - **Offline mode**: deterministic local [ScienceAndCsSolver] + [MathEngine] ONLY (0 network calls).
 *      Non-mathematical/academic text returns [QuizErrorType.OFFLINE_SUBJECT_REQUIRES_ONLINE]
 *      ("This subject requires Online mode.").
 *    - **Online mode**: verifies connectivity first ([QuizErrorType.NO_INTERNET] if disconnected).
 *      - **Online Math**: 1 local deterministic solve + at most 1 online verification request
 *        (Wolfram|Alpha or healthy free AI provider); mathematically compares and prefers local exact Math
 *        on disagreement ([VerificationStatus.DISAGREEMENT_UNCERTAIN]).
 *      - **Online Non-Math**: at most 1 primary request (either top configured healthy free AI provider
 *        OR [PublicKnowledgeRouter] multi-source lookup).
 */
object QuizSolverCoordinator {

    fun solveManual(
        rawInput: String,
        source: ProblemSource = ProblemSource.MANUAL,
        confidence: Float? = null,
        selectedSubjectOverride: SubjectCategory = SubjectCategory.AUTO,
        offlineOnlyMode: Boolean = false,
        angleUnitDegrees: Boolean = true,
        context: Context? = null,
        settings: AppSettings? = null,
        historyRepository: HistoryRepository? = null,
        aiProviderManager: AiProviderManager? = null,
        forceFresh: Boolean = false
    ): MathSolveResult = runBlocking {
        solveQuestion(
            rawInput = rawInput,
            source = source,
            confidence = confidence,
            selectedSubjectOverride = selectedSubjectOverride,
            offlineOnlyMode = offlineOnlyMode,
            angleUnitDegrees = angleUnitDegrees,
            context = context,
            settings = settings,
            historyRepository = historyRepository,
            aiProviderManager = aiProviderManager,
            forceFresh = forceFresh
        )
    }

    suspend fun solveQuestion(
        rawInput: String,
        source: ProblemSource = ProblemSource.MANUAL,
        confidence: Float? = null,
        selectedSubjectOverride: SubjectCategory = SubjectCategory.AUTO,
        offlineOnlyMode: Boolean = false,
        angleUnitDegrees: Boolean = true,
        context: Context? = null,
        settings: AppSettings? = null,
        historyRepository: HistoryRepository? = null,
        aiProviderManager: AiProviderManager? = null,
        forceFresh: Boolean = false,
        selectionZoneKey: String? = null
    ): MathSolveResult {
        val cleanedRaw = OcrTextCleaner.cleanPreservingMeaning(rawInput)
        if (cleanedRaw.isBlank()) {
            return MathSolveResult.Failure(
                rawInput = rawInput,
                interpretedExpression = null,
                reason = "Enter a mathematical expression or quiz question to solve.",
                errorType = QuizErrorType.NO_QUESTION_DETECTED
            )
        }

        val effectiveSettings = settings?.copy(offlineOnlyMode = offlineOnlyMode) ?: AppSettings(
            offlineOnlyMode = offlineOnlyMode,
            angleUnitDegrees = angleUnitDegrees,
            selectedSubject = selectedSubjectOverride
        )

        val classified = SubjectClassifier.classify(cleanedRaw, selectedSubjectOverride)
        val fingerprint = QuestionFingerprint.compute(classified, selectedSubjectOverride, selectionZoneKey)
        val modeKey = if (offlineOnlyMode) "OFFLINE" else "ONLINE"

        // Pre-solve structural math validation when expression is mathematical (catches trailing operators,
        // repeated operators, or unmatched brackets before offline/online solving).
        if (classified.isMathematicalOrNumerical &&
            (classified.subject == SubjectCategory.MATHEMATICS || selectedSubjectOverride == SubjectCategory.MATHEMATICS)
        ) {
            val exprValidation = com.example.scanner.MathOcrValidator.validateBeforeSolving(classified.cleanedQuestion)
            if (!exprValidation.isValid) {
                return MathSolveResult.Failure(
                    rawInput = rawInput,
                    interpretedExpression = classified.cleanedQuestion,
                    reason = exprValidation.errorMessage ?: "Invalid mathematical expression.",
                    subject = classified.subject,
                    questionType = classified.questionType,
                    needsManualReview = true,
                    errorType = QuizErrorType.MATH_SYNTAX_UNSUPPORTED,
                    fingerprint = fingerprint,
                    originalRecognizedExpression = rawInput.trim()
                )
            }
        }

        // Unlabeled diagram / chart check
        if (classified.requiresVisualDiagram &&
            !cleanedRaw.contains('=') &&
            cleanedRaw.count { it.isDigit() } < 2
        ) {
            return MathSolveResult.Failure(
                rawInput = rawInput,
                interpretedExpression = classified.cleanedQuestion,
                reason = "This question depends on an unreadable or unlabeled diagram, chart, or map.",
                subject = classified.subject,
                questionType = QuestionType.VISUAL_DIAGRAM,
                needsManualReview = true,
                errorType = QuizErrorType.VISUAL_DIAGRAM_UNREADABLE,
                fingerprint = fingerprint
            )
        }

        // Check persistent Question Cache (Part 8 state machine)
        if (!forceFresh && historyRepository != null) {
            val cached = historyRepository.getCachedStateSync(fingerprint)
            if (cached != null && !cached.isExpired) {
                when (cached.state) {
                    QuestionLifecycleState.SOLVED -> {
                        // In Offline mode, do NOT return a cached online-only factual non-math answer!
                        val cachedWasOfflineCapable = cached.verificationStatus == VerificationStatus.LOCAL_DETERMINISTIC ||
                            cached.verificationStatus == VerificationStatus.LOCAL_AND_ONLINE_VERIFIED
                        if (!offlineOnlyMode || cachedWasOfflineCapable || classified.isMathematicalOrNumerical) {
                            cached.solution?.let { sol ->
                                ApiUsageTracker.recordCachedReuse()
                                return sol.copy(
                                    rawInput = rawInput,
                                    source = source,
                                    fromCache = true,
                                    fingerprint = fingerprint
                                )
                            }
                        }
                    }
                    QuestionLifecycleState.FAILED -> {
                        val sameMode = cached.offlineOnlyMode == offlineOnlyMode
                        if (sameMode) {
                            ApiUsageTracker.recordDedupPrevented()
                            return MathSolveResult.Failure(
                                rawInput = rawInput,
                                interpretedExpression = classified.cleanedQuestion,
                                reason = cached.errorMessage ?: "Previous attempt failed. Tap Retry to re-evaluate.",
                                subject = classified.subject,
                                questionType = classified.questionType,
                                needsManualReview = true,
                                errorType = cached.errorType ?: QuizErrorType.NO_RELIABLE_ANSWER,
                                fingerprint = fingerprint
                            )
                        }
                    }
                    else -> Unit
                }
            }
        } else if (forceFresh && historyRepository != null) {
            historyRepository.invalidateFingerprintSync(fingerprint)
        }

        return SolveDeduplicator.runSingleFlight(fingerprint, modeKey) {
            try {
                executePipeline(
                    rawInput = rawInput,
                    cleanedRaw = cleanedRaw,
                    classified = classified,
                    fingerprint = fingerprint,
                    source = source,
                    confidence = confidence,
                    selectedSubjectOverride = selectedSubjectOverride,
                    offlineOnlyMode = offlineOnlyMode,
                    angleUnitDegrees = angleUnitDegrees,
                    context = context,
                    settings = effectiveSettings,
                    historyRepository = historyRepository,
                    aiProviderManager = aiProviderManager
                )
            } catch (ce: CancellationException) {
                throw ce
            }
        }
    }

    private fun executePipeline(
        rawInput: String,
        cleanedRaw: String,
        classified: ClassifiedQuestion,
        fingerprint: String,
        source: ProblemSource,
        confidence: Float?,
        selectedSubjectOverride: SubjectCategory,
        offlineOnlyMode: Boolean,
        angleUnitDegrees: Boolean,
        context: Context?,
        settings: AppSettings,
        historyRepository: HistoryRepository?,
        aiProviderManager: AiProviderManager?
    ): MathSolveResult {
        val cacheExpiryMs = (settings.cacheExpiryHours.coerceAtLeast(1)) * 3600_000L

        // Helper to persist outcome and return
        fun finalizeResult(res: MathSolveResult): MathSolveResult {
            when (res) {
                is MathSolveResult.Success -> {
                    historyRepository?.saveCachedSolvedSync(fingerprint, res, offlineOnlyMode, cacheExpiryMs)
                }
                is MathSolveResult.Failure -> {
                    // Don't cache transient NO_INTERNET failures permanently across reconnects
                    if (res.errorType != QuizErrorType.NO_INTERNET &&
                        res.errorType != QuizErrorType.OFFLINE_SUBJECT_REQUIRES_ONLINE
                    ) {
                        historyRepository?.saveCachedFailedSync(
                            fingerprint = fingerprint,
                            questionText = classified.cleanedQuestion,
                            errorType = res.errorType ?: QuizErrorType.NO_RELIABLE_ANSWER,
                            errorMessage = res.reason,
                            offlineOnlyMode = offlineOnlyMode,
                            expiryDurationMs = cacheExpiryMs
                        )
                    }
                }
            }
            return res
        }

        // ---------------------------------------------------------------------
        // OFFLINE MODE: Local Math & Numerical Science/CS calculations ONLY.
        // Zero network requests, zero online lookups.
        // ---------------------------------------------------------------------
        if (offlineOnlyMode) {
            val localSci = ScienceAndCsSolver.trySolve(cleanedRaw, classified, source, confidence)
            if (localSci != null) {
                val matchedChoice = matchMcqOptionByTextOrValue(localSci.answer, classified.options)
                val out = localSci.copy(
                    rawInput = rawInput,
                    answer = matchedChoice?.let { "${it.label}) ${it.text}" } ?: localSci.answer,
                    fingerprint = fingerprint,
                    verificationStatus = VerificationStatus.LOCAL_DETERMINISTIC,
                    isOnlineResult = false,
                    providerUsed = "Local Physics/Science Engine"
                )
                return finalizeResult(out)
            }

            val mathAttempt = MathEngine.solve(
                rawInput = classified.cleanedQuestion,
                source = source,
                confidence = confidence,
                angleUnitDegrees = angleUnitDegrees
            )
            if (mathAttempt is MathSolveResult.Success) {
                val matchedChoice = matchMcqOptionByTextOrValue(mathAttempt.answer, classified.options)
                val resolvedSubject = if (selectedSubjectOverride != SubjectCategory.AUTO) {
                    selectedSubjectOverride
                } else if (classified.subject != SubjectCategory.GENERAL_KNOWLEDGE) {
                    classified.subject
                } else {
                    SubjectCategory.MATHEMATICS
                }
                val out = mathAttempt.copy(
                    rawInput = rawInput,
                    answer = matchedChoice?.let { "${it.label}) ${it.text}" } ?: mathAttempt.answer,
                    subject = resolvedSubject,
                    questionType = classified.questionType,
                    fingerprint = fingerprint,
                    verificationStatus = VerificationStatus.LOCAL_DETERMINISTIC,
                    isOnlineResult = false,
                    providerUsed = "Local Math Engine",
                    originalRecognizedExpression = mathAttempt.originalRecognizedExpression ?: rawInput.trim()
                )
                return finalizeResult(out)
            }

            // Strictly block factual / conceptual / grammar / non-math questions in Offline mode
            val errType = if (classified.subject == SubjectCategory.MATHEMATICS || classified.isMathematicalOrNumerical) {
                QuizErrorType.MATH_SYNTAX_UNSUPPORTED
            } else {
                QuizErrorType.OFFLINE_SUBJECT_REQUIRES_ONLINE
            }
            val msg = if (errType == QuizErrorType.OFFLINE_SUBJECT_REQUIRES_ONLINE) {
                "This subject requires Online mode."
            } else {
                "Could not parse or solve this mathematical problem locally. Edit the expression or switch to Online mode."
            }
            return finalizeResult(
                MathSolveResult.Failure(
                    rawInput = rawInput,
                    interpretedExpression = classified.cleanedQuestion,
                    reason = msg,
                    subject = classified.subject,
                    questionType = classified.questionType,
                    needsManualReview = true,
                    errorType = errType,
                    fingerprint = fingerprint
                )
            )
        }

        // ---------------------------------------------------------------------
        // ONLINE MODE: Connectivity check first
        // ---------------------------------------------------------------------
        if (!NetworkConnectivityMonitor.isConnected(context)) {
            return MathSolveResult.Failure(
                rawInput = rawInput,
                interpretedExpression = classified.cleanedQuestion,
                reason = "No internet connection. Connect to the internet or switch to Offline mode for local Math.",
                subject = classified.subject,
                questionType = classified.questionType,
                needsManualReview = true,
                errorType = QuizErrorType.NO_INTERNET,
                fingerprint = fingerprint
            )
        }

        // 1. Check local deterministic quantitative Math / Physics / Chemistry / CS first
        val localSci = ScienceAndCsSolver.trySolve(cleanedRaw, classified, source, confidence)
        val localMath = if (localSci == null) {
            MathEngine.solve(
                rawInput = classified.cleanedQuestion,
                source = source,
                confidence = confidence,
                angleUnitDegrees = angleUnitDegrees
            ) as? MathSolveResult.Success
        } else null

        val localResult = localSci ?: localMath
        if (localResult != null) {
            val matchedChoice = matchMcqOptionByTextOrValue(localResult.answer, classified.options)
            val resolvedSubject = when {
                selectedSubjectOverride != SubjectCategory.AUTO -> selectedSubjectOverride
                localSci != null -> localSci.subject
                classified.subject != SubjectCategory.GENERAL_KNOWLEDGE -> classified.subject
                else -> SubjectCategory.MATHEMATICS
            }
            val baseLocal = localResult.copy(
                rawInput = rawInput,
                answer = matchedChoice?.let { "${it.label}) ${it.text}" } ?: localResult.answer,
                subject = resolvedSubject,
                questionType = classified.questionType,
                fingerprint = fingerprint,
                verificationStatus = VerificationStatus.LOCAL_DETERMINISTIC,
                providerUsed = "Local Deterministic Engine",
                originalRecognizedExpression = localResult.originalRecognizedExpression ?: rawInput.trim()
            )

            // Online Math Verification: at most 1 online verification request if Wolfram|Alpha or AI configured
            if (aiProviderManager != null && aiProviderManager.hasHealthyAiOrWolfram(settings, forMathVerification = true)) {
                val onlineVerify = aiProviderManager.verifyMathOrScience(classified.cleanedQuestion, classified, settings)
                if (onlineVerify is MathSolveResult.Success) {
                    val equivalent = MathematicalAnswerComparator.areEquivalent(baseLocal.answer, onlineVerify.answer)
                    val verifiedOut = if (equivalent) {
                        baseLocal.copy(
                            steps = baseLocal.steps + "Online cross-check confirmed via ${onlineVerify.providerUsed}",
                            sources = (baseLocal.sources + onlineVerify.sources).distinct(),
                            isOnlineResult = true,
                            verificationStatus = VerificationStatus.LOCAL_AND_ONLINE_VERIFIED,
                            providerUsed = "Local + ${onlineVerify.providerUsed}"
                        )
                    } else {
                        baseLocal.copy(
                            steps = baseLocal.steps + "Online check (${onlineVerify.providerUsed}) returned \"${onlineVerify.answer}\" — keeping exact local calculation.",
                            sources = (baseLocal.sources + onlineVerify.sources).distinct(),
                            isOnlineResult = true,
                            isUncertain = true,
                            verificationStatus = VerificationStatus.DISAGREEMENT_UNCERTAIN,
                            verificationNote = "Online check (${onlineVerify.answer}) disagreed with local math (${baseLocal.answer}); showing deterministic local result.",
                            providerUsed = "Local (Online Disagreement Flagged)"
                        )
                    }
                    return finalizeResult(verifiedOut)
                }
            }

            return finalizeResult(baseLocal)
        }

        // 2. Non-mathematical / Conceptual / Academic Online Question:
        // Execute AT MOST ONE primary online request per unique question fingerprint.
        if (aiProviderManager != null && hasAnyEnabledKeyedAiProvider(settings, aiProviderManager)) {
            val aiResult = aiProviderManager.queryPrimaryConfiguredAi(
                rawInput = rawInput,
                classified = classified,
                settings = settings,
                source = source,
                confidence = confidence
            )
            if (aiResult != null) {
                return when (aiResult) {
                    is MathSolveResult.Success -> {
                        val matched = matchMcqOptionByTextOrValue(aiResult.answer, classified.options)
                        finalizeResult(
                            aiResult.copy(
                                answer = matched?.let { "${it.label}) ${it.text}" } ?: aiResult.answer,
                                fingerprint = fingerprint
                            )
                        )
                    }
                    is MathSolveResult.Failure -> finalizeResult(aiResult.copy(fingerprint = fingerprint))
                }
            }
        }

        // 3. Multi-source public Open Knowledge Router (Wikipedia, Wikidata, DBpedia, OpenLibrary, WorldBank, NASA, EuropePMC, OpenAlex)
        ApiUsageTracker.recordRequest("Open Knowledge")
        val publicResult = PublicKnowledgeRouter.lookupAndVerify(rawInput, classified, source, confidence)
        if (publicResult is MathSolveResult.Failure) {
            ApiUsageTracker.recordErrorOrRetry()
        }
        val taggedResult = when (publicResult) {
            is MathSolveResult.Success -> publicResult.copy(fingerprint = fingerprint)
            is MathSolveResult.Failure -> publicResult.copy(fingerprint = fingerprint)
        }
        return finalizeResult(taggedResult)
    }

    private fun hasAnyEnabledKeyedAiProvider(settings: AppSettings, manager: AiProviderManager): Boolean {
        return manager.getNextEligibleAiProvider(settings) != null
    }

    /**
     * Full-screen OCR pipeline using [MainQuestionDetector] + [MathCandidateExtractor]
     * with ambiguous multiple-question handling and strict Offline vs Online separation.
     */
    suspend fun solveFromOcrLines(
        lines: List<Pair<String, Rect?>>,
        frameWidth: Int,
        frameHeight: Int,
        lineConfidences: Map<String, Float>?,
        selectedSubjectOverride: SubjectCategory = SubjectCategory.AUTO,
        offlineOnlyMode: Boolean = false,
        angleUnitDegrees: Boolean = true,
        context: Context? = null,
        settings: AppSettings? = null,
        historyRepository: HistoryRepository? = null,
        aiProviderManager: AiProviderManager? = null,
        forceFresh: Boolean = false,
        respectSelectionBounds: Boolean = false,
        selectionZoneKey: String? = null
    ): OcrSolveOutcome {
        val detection = MainQuestionDetector.detectMainQuestion(
            lines = lines,
            frameWidth = frameWidth,
            frameHeight = frameHeight,
            lineConfidences = lineConfidences,
            respectSelectionBounds = respectSelectionBounds
        )
        when (detection) {
            is MainQuestionSelection.Ambiguous -> {
                return OcrSolveOutcome.Ambiguous(detection.candidates)
            }
            is MainQuestionSelection.Single -> {
                val primary = detection.primary
                val solved = solveQuestion(
                    rawInput = primary.rawText,
                    source = ProblemSource.SCREEN_SCAN,
                    confidence = primary.confidence,
                    selectedSubjectOverride = selectedSubjectOverride,
                    offlineOnlyMode = offlineOnlyMode,
                    angleUnitDegrees = angleUnitDegrees,
                    context = context,
                    settings = settings,
                    historyRepository = historyRepository,
                    aiProviderManager = aiProviderManager,
                    forceFresh = forceFresh,
                    selectionZoneKey = selectionZoneKey
                )
                if (solved is MathSolveResult.Success) {
                    return OcrSolveOutcome.Solved(
                        candidates = listOf(MathCandidate(primary.rawText, solved, primary.score, primary.boundingBox)),
                        primary = solved
                    )
                }
                // If main cluster was non-solvable but a crisp standalone math line exists (e.g. equation row), check MathCandidateExtractor in MATH/AUTO
                if (selectedSubjectOverride == SubjectCategory.AUTO || selectedSubjectOverride == SubjectCategory.MATHEMATICS) {
                    val mathCandidates = MathCandidateExtractor.extractCandidates(
                        lines = lines,
                        source = ProblemSource.SCREEN_SCAN,
                        frameWidth = frameWidth,
                        frameHeight = frameHeight,
                        lineConfidences = lineConfidences,
                        angleUnitDegrees = angleUnitDegrees
                    )
                    val firstMath = mathCandidates.firstOrNull()
                    if (firstMath != null) {
                        val reSolved = solveQuestion(
                            rawInput = firstMath.rawText,
                            source = ProblemSource.SCREEN_SCAN,
                            confidence = firstMath.solution.confidence,
                            selectedSubjectOverride = selectedSubjectOverride,
                            offlineOnlyMode = offlineOnlyMode,
                            angleUnitDegrees = angleUnitDegrees,
                            context = context,
                            settings = settings,
                            historyRepository = historyRepository,
                            aiProviderManager = aiProviderManager,
                            forceFresh = forceFresh,
                            selectionZoneKey = selectionZoneKey
                        )
                        if (reSolved is MathSolveResult.Success) {
                            return OcrSolveOutcome.Solved(
                                candidates = listOf(firstMath.copy(solution = reSolved)),
                                primary = reSolved
                            )
                        }
                    }
                }
                return OcrSolveOutcome.Failed(solved as MathSolveResult.Failure)
            }
            MainQuestionSelection.None -> {
                val mathCandidates = if (selectedSubjectOverride == SubjectCategory.AUTO || selectedSubjectOverride == SubjectCategory.MATHEMATICS) {
                    MathCandidateExtractor.extractCandidates(
                        lines = lines,
                        source = ProblemSource.SCREEN_SCAN,
                        frameWidth = frameWidth,
                        frameHeight = frameHeight,
                        lineConfidences = lineConfidences,
                        angleUnitDegrees = angleUnitDegrees
                    )
                } else emptyList()

                if (mathCandidates.isNotEmpty()) {
                    val topMath = mathCandidates.first()
                    val res = solveQuestion(
                        rawInput = topMath.rawText,
                        source = ProblemSource.SCREEN_SCAN,
                        confidence = topMath.solution.confidence,
                        selectedSubjectOverride = selectedSubjectOverride,
                        offlineOnlyMode = offlineOnlyMode,
                        angleUnitDegrees = angleUnitDegrees,
                        context = context,
                        settings = settings,
                        historyRepository = historyRepository,
                        aiProviderManager = aiProviderManager,
                        forceFresh = forceFresh,
                        selectionZoneKey = selectionZoneKey
                    )
                    if (res is MathSolveResult.Success) {
                        return OcrSolveOutcome.Solved(listOf(topMath.copy(solution = res)), res)
                    }
                }
                return OcrSolveOutcome.NoQuestion
            }
        }
    }

    sealed class OcrSolveOutcome {
        data class Solved(
            val candidates: List<MathCandidate>,
            val primary: MathSolveResult.Success
        ) : OcrSolveOutcome()

        data class Ambiguous(val candidates: List<QuestionCandidate>) : OcrSolveOutcome()
        data class Failed(val failure: MathSolveResult.Failure) : OcrSolveOutcome()
        data object NoQuestion : OcrSolveOutcome()
    }

    private fun matchMcqOptionByTextOrValue(answer: String, options: List<QuizOption>): QuizOption? {
        if (options.isEmpty()) return null
        val ansTrimmed = answer.trim()
        val ansLower = ansTrimmed.lowercase()
        val rhs = ansLower.substringAfter('=').trim()
        val direct = options.firstOrNull { opt ->
            val o = opt.text.trim().lowercase()
            o == ansLower || o == rhs || ansLower.startsWith("$o ") || ansLower.contains(") $o")
        }
        if (direct != null) return direct
        return options.firstOrNull { opt ->
            val oText = opt.text.trim()
            oText.isNotEmpty() && MathematicalAnswerComparator.areEquivalent(ansTrimmed, oText)
        }
    }
}
