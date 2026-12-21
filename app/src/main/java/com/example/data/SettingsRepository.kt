package com.example.data

import android.content.Context
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.example.knowledge.AiProviderId
import com.example.math.SubjectCategory
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

// Keep DataStore file name stable so upgrading from MathPilot preserves user settings.
private val Context.quizPilotDataStore by preferencesDataStore(name = "mathpilot_settings")

class SettingsRepository(private val context: Context) {

    private object Keys {
        val THEME_MODE = stringPreferencesKey("theme_mode")
        val SCAN_INTERVAL = intPreferencesKey("scan_interval_sec")
        val OVERLAY_ENABLED = booleanPreferencesKey("overlay_enabled")
        val HAPTIC_ENABLED = booleanPreferencesKey("haptic_enabled")
        val SAVE_HISTORY = booleanPreferencesKey("save_history")
        val AUTO_SELECT_ANSWER = booleanPreferencesKey("auto_select_answer")
        val AUTO_CALC_FROM_START = booleanPreferencesKey("auto_calc_from_start")
        val AUTO_DISMISS_POPUP_AFTER_SELECT = booleanPreferencesKey("auto_dismiss_popup_after_select")
        val OFFLINE_ONLY_MODE = booleanPreferencesKey("offline_only_mode")
        val ANGLE_UNIT_DEGREES = booleanPreferencesKey("angle_unit_degrees")
        val SELECTED_SUBJECT = stringPreferencesKey("selected_subject")

        val CACHE_EXPIRY_HOURS = intPreferencesKey("cache_expiry_hours")
        val WOLFRAM_ENABLED = booleanPreferencesKey("wolfram_enabled")
        val GEMINI_ENABLED = booleanPreferencesKey("gemini_enabled")
        val GEMINI_MODEL = stringPreferencesKey("gemini_model")
        val GROQ_ENABLED = booleanPreferencesKey("groq_enabled")
        val GROQ_MODEL = stringPreferencesKey("groq_model")
        val OPENROUTER_ENABLED = booleanPreferencesKey("openrouter_enabled")
        val OPENROUTER_MODEL = stringPreferencesKey("openrouter_model")
        val PROVIDER_PRIORITY_ORDER = stringPreferencesKey("provider_priority_order")
        val AUTO_FALLBACK_ENABLED = booleanPreferencesKey("auto_fallback_enabled")
        val FREE_ONLY_MODE = booleanPreferencesKey("free_only_mode")
        val PREFERRED_PROVIDER = stringPreferencesKey("preferred_provider")
        val COORDINATE_DIAGNOSTICS = booleanPreferencesKey("coordinate_diagnostics_enabled")
    }

    val settingsFlow: Flow<AppSettings> = context.quizPilotDataStore.data.map { prefs ->
        val themeStr = prefs[Keys.THEME_MODE] ?: ThemeMode.DARK.name
        val theme = runCatching { ThemeMode.valueOf(themeStr) }.getOrDefault(ThemeMode.DARK)
        val subjStr = prefs[Keys.SELECTED_SUBJECT] ?: SubjectCategory.AUTO.name
        val subject = runCatching { SubjectCategory.valueOf(subjStr) }.getOrDefault(SubjectCategory.AUTO)
        AppSettings(
            themeMode = theme,
            scanIntervalSeconds = (prefs[Keys.SCAN_INTERVAL] ?: 5).coerceIn(2, 30),
            overlayEnabled = prefs[Keys.OVERLAY_ENABLED] ?: true,
            hapticFeedbackEnabled = prefs[Keys.HAPTIC_ENABLED] ?: true,
            saveHistoryEnabled = prefs[Keys.SAVE_HISTORY] ?: true,
            autoSelectAnswerEnabled = prefs[Keys.AUTO_SELECT_ANSWER] ?: true,
            autoCalculateFromStart = prefs[Keys.AUTO_CALC_FROM_START] ?: true,
            autoDismissPopupAfterSelection = prefs[Keys.AUTO_DISMISS_POPUP_AFTER_SELECT] ?: true,
            offlineOnlyMode = prefs[Keys.OFFLINE_ONLY_MODE] ?: false,
            angleUnitDegrees = prefs[Keys.ANGLE_UNIT_DEGREES] ?: true,
            selectedSubject = subject,
            cacheExpiryHours = (prefs[Keys.CACHE_EXPIRY_HOURS] ?: 24).coerceIn(1, 168),
            wolframEnabled = prefs[Keys.WOLFRAM_ENABLED] ?: false,
            geminiEnabled = prefs[Keys.GEMINI_ENABLED] ?: false,
            geminiModel = prefs[Keys.GEMINI_MODEL] ?: "gemini-2.5-flash",
            groqEnabled = prefs[Keys.GROQ_ENABLED] ?: false,
            groqModel = prefs[Keys.GROQ_MODEL] ?: "llama-3.3-70b-versatile",
            openRouterEnabled = prefs[Keys.OPENROUTER_ENABLED] ?: false,
            openRouterModel = prefs[Keys.OPENROUTER_MODEL] ?: "meta-llama/llama-3.3-70b-instruct:free",
            providerPriorityOrder = prefs[Keys.PROVIDER_PRIORITY_ORDER] ?: "WOLFRAM_ALPHA,GEMINI,GROQ,OPENROUTER",
            autoFallbackEnabled = prefs[Keys.AUTO_FALLBACK_ENABLED] ?: true,
            freeOnlyMode = prefs[Keys.FREE_ONLY_MODE] ?: true,
            preferredProvider = prefs[Keys.PREFERRED_PROVIDER] ?: "AUTO",
            coordinateDiagnosticsEnabled = prefs[Keys.COORDINATE_DIAGNOSTICS] ?: false
        )
    }

    suspend fun setThemeMode(mode: ThemeMode) {
        context.quizPilotDataStore.edit { it[Keys.THEME_MODE] = mode.name }
    }

    suspend fun setScanIntervalSeconds(seconds: Int) {
        context.quizPilotDataStore.edit { it[Keys.SCAN_INTERVAL] = seconds.coerceIn(2, 30) }
    }

    suspend fun setOverlayEnabled(enabled: Boolean) {
        context.quizPilotDataStore.edit { it[Keys.OVERLAY_ENABLED] = enabled }
    }

    suspend fun setHapticFeedbackEnabled(enabled: Boolean) {
        context.quizPilotDataStore.edit { it[Keys.HAPTIC_ENABLED] = enabled }
    }

    suspend fun setSaveHistoryEnabled(enabled: Boolean) {
        context.quizPilotDataStore.edit { it[Keys.SAVE_HISTORY] = enabled }
    }

    suspend fun setAutoSelectAnswerEnabled(enabled: Boolean) {
        context.quizPilotDataStore.edit { it[Keys.AUTO_SELECT_ANSWER] = enabled }
    }

    suspend fun setAutoCalculateFromStart(enabled: Boolean) {
        context.quizPilotDataStore.edit { it[Keys.AUTO_CALC_FROM_START] = enabled }
    }

    suspend fun setAutoDismissPopupAfterSelection(enabled: Boolean) {
        context.quizPilotDataStore.edit { it[Keys.AUTO_DISMISS_POPUP_AFTER_SELECT] = enabled }
    }

    suspend fun setOfflineOnlyMode(enabled: Boolean) {
        context.quizPilotDataStore.edit { it[Keys.OFFLINE_ONLY_MODE] = enabled }
    }

    suspend fun setAngleUnitDegrees(degrees: Boolean) {
        context.quizPilotDataStore.edit { it[Keys.ANGLE_UNIT_DEGREES] = degrees }
    }

    suspend fun setSelectedSubject(subject: SubjectCategory) {
        context.quizPilotDataStore.edit { it[Keys.SELECTED_SUBJECT] = subject.name }
    }

    suspend fun setCacheExpiryHours(hours: Int) {
        context.quizPilotDataStore.edit { it[Keys.CACHE_EXPIRY_HOURS] = hours.coerceIn(1, 168) }
    }

    suspend fun setProviderEnabled(provider: AiProviderId, enabled: Boolean) {
        context.quizPilotDataStore.edit { prefs ->
            when (provider) {
                AiProviderId.WOLFRAM_ALPHA -> prefs[Keys.WOLFRAM_ENABLED] = enabled
                AiProviderId.GEMINI -> prefs[Keys.GEMINI_ENABLED] = enabled
                AiProviderId.GROQ -> prefs[Keys.GROQ_ENABLED] = enabled
                AiProviderId.OPENROUTER -> prefs[Keys.OPENROUTER_ENABLED] = enabled
            }
        }
    }

    suspend fun setProviderModel(provider: AiProviderId, modelId: String) {
        val clean = modelId.trim()
        if (clean.isEmpty()) return
        context.quizPilotDataStore.edit { prefs ->
            when (provider) {
                AiProviderId.GEMINI -> prefs[Keys.GEMINI_MODEL] = clean
                AiProviderId.GROQ -> prefs[Keys.GROQ_MODEL] = clean
                AiProviderId.OPENROUTER -> prefs[Keys.OPENROUTER_MODEL] = clean
                AiProviderId.WOLFRAM_ALPHA -> Unit
            }
        }
    }

    suspend fun setProviderPriorityOrder(csv: String) {
        context.quizPilotDataStore.edit { it[Keys.PROVIDER_PRIORITY_ORDER] = csv }
    }

    suspend fun setAutoFallbackEnabled(enabled: Boolean) {
        context.quizPilotDataStore.edit { it[Keys.AUTO_FALLBACK_ENABLED] = enabled }
    }

    suspend fun setFreeOnlyMode(enabled: Boolean) {
        context.quizPilotDataStore.edit { it[Keys.FREE_ONLY_MODE] = enabled }
    }

    suspend fun setPreferredProvider(provider: String) {
        context.quizPilotDataStore.edit { it[Keys.PREFERRED_PROVIDER] = provider.ifBlank { "AUTO" } }
    }

    suspend fun setCoordinateDiagnosticsEnabled(enabled: Boolean) {
        context.quizPilotDataStore.edit { it[Keys.COORDINATE_DIAGNOSTICS] = enabled }
    }
}
