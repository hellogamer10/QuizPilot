package com.example.data

import com.example.math.SubjectCategory

enum class ThemeMode {
    DARK,
    LIGHT,
    SYSTEM
}

data class AppSettings(
    val themeMode: ThemeMode = ThemeMode.DARK,
    val scanIntervalSeconds: Int = 5,
    val overlayEnabled: Boolean = true,
    val hapticFeedbackEnabled: Boolean = true,
    val saveHistoryEnabled: Boolean = true,
    val autoSelectAnswerEnabled: Boolean = true,
    val autoCalculateFromStart: Boolean = true,
    val autoDismissPopupAfterSelection: Boolean = true,
    val offlineOnlyMode: Boolean = false,
    val angleUnitDegrees: Boolean = true,
    val selectedSubject: SubjectCategory = SubjectCategory.AUTO,
    val cacheExpiryHours: Int = 24,
    val wolframEnabled: Boolean = false,
    val geminiEnabled: Boolean = false,
    val geminiModel: String = "gemini-2.5-flash",
    val groqEnabled: Boolean = false,
    val groqModel: String = "llama-3.3-70b-versatile",
    val openRouterEnabled: Boolean = false,
    val openRouterModel: String = "meta-llama/llama-3.3-70b-instruct:free",
    val providerPriorityOrder: String = "WOLFRAM_ALPHA,GEMINI,GROQ,OPENROUTER",
    val autoFallbackEnabled: Boolean = true,
    val freeOnlyMode: Boolean = true,
    val preferredProvider: String = "AUTO",
    val coordinateDiagnosticsEnabled: Boolean = false
)
