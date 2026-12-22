package com.example.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Lock
import androidx.compose.ui.res.painterResource
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.data.AppSettings
import com.example.data.ThemeMode
import com.example.knowledge.AiProviderId
import com.example.knowledge.ApiHealthCheckProgress
import com.example.knowledge.ApiUsageSnapshot
import com.example.knowledge.ProviderUiState
import com.example.ui.components.ApiHealthDashboardCard
import com.example.ui.components.ApiSetupGuideCard
import com.example.ui.components.ApiUsageDashboardCard
import com.example.ui.components.AppUpdatesSectionCard
import com.example.ui.components.QuestionCacheCard
import com.example.updater.UpdateUiState

@Composable
fun SettingsScreen(
    settings: AppSettings,
    scannerSnapshot: com.example.scanner.ScannerUiSnapshot = com.example.scanner.ScannerUiSnapshot(),
    hasOverlayPermission: Boolean,
    hasAccessibilityPermission: Boolean,
    isCaptureActive: Boolean,
    isOverlayVisible: Boolean,
    providerStates: List<ProviderUiState> = emptyList(),
    testingProvider: AiProviderId? = null,
    healthProgress: ApiHealthCheckProgress = ApiHealthCheckProgress(),
    checkingKeyIds: Set<String> = emptySet(),
    cachedQuestionCount: Int = 0,
    apiUsageSnapshot: ApiUsageSnapshot = ApiUsageSnapshot(),
    onResetApiUsageStats: () -> Unit = {},
    onThemeModeChange: (ThemeMode) -> Unit,
    onScanIntervalChange: (Int) -> Unit,
    onOverlayEnabledChange: (Boolean) -> Unit,
    onCoordinateDiagnosticsChange: (Boolean) -> Unit = {},
    onRequestOverlayPermission: () -> Unit,
    onToggleOverlayVisibilityNow: () -> Unit,
    onAutoSelectChange: (Boolean) -> Unit,
    onAutoCalculateFromStartChange: (Boolean) -> Unit,
    onAutoDismissPopupChange: (Boolean) -> Unit = {},
    onOfflineOnlyChange: (Boolean) -> Unit = {},
    onAngleUnitDegreesChange: (Boolean) -> Unit = {},
    onCacheExpiryChange: (Int) -> Unit = {},
    onClearCacheClick: () -> Unit = {},
    onToggleProvider: (AiProviderId, Boolean) -> Unit = { _, _ -> },
    onSaveProviderKey: (AiProviderId, String) -> Unit = { _, _ -> },
    onRemoveProviderKey: (AiProviderId) -> Unit = {},
    onSelectProviderModel: (AiProviderId, String) -> Unit = { _, _ -> },
    onMoveProviderPriority: (AiProviderId, Boolean) -> Unit = { _, _ -> },
    onTestProviderConnection: (AiProviderId) -> Unit = {},
    onRefreshOpenRouterCatalog: () -> Unit = {},
    onApiSettingsOpened: () -> Unit = {},
    onCheckAllKeys: () -> Unit = {},
    onAddApiKey: (AiProviderId, String, String, Boolean) -> Unit = { _, _, _, _ -> },
    onUpdateApiKey: (String, String?, String?) -> Unit = { _, _, _ -> },
    onRemoveApiKeyById: (String) -> Unit = {},
    onSetPreferredApiKey: (AiProviderId, String) -> Unit = { _, _ -> },
    onSelectKeyModel: (String, String) -> Unit = { _, _ -> },
    onCheckSingleKey: (String) -> Unit = {},
    onRefreshKeyModels: (String) -> Unit = {},
    onTestKeyModel: (String, String?) -> Unit = { _, _ -> },
    onAutoFallbackChange: (Boolean) -> Unit = {},
    onFreeOnlyChange: (Boolean) -> Unit = {},
    onPreferredProviderChange: (String) -> Unit = {},
    updateUiState: UpdateUiState = UpdateUiState(),
    onCheckForUpdates: () -> Unit = {},
    onAutoUpdateCheckChange: (Boolean) -> Unit = {},
    onDownloadUpdate: () -> Unit = {},
    onCancelUpdateDownload: () -> Unit = {},
    onInstallVerifiedApk: (String) -> Unit = {},
    onRequestInstallPermission: () -> Unit = {},
    onRequestAccessibilityPermission: () -> Unit,
    onOpenAppInfoForRestrictedSettings: () -> Unit = {},
    onHapticsChange: (Boolean) -> Unit,
    onSaveHistoryChange: (Boolean) -> Unit,
    onClearHistoryClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    LazyColumn(
        modifier = modifier
            .fillMaxSize()
            .testTag("settings_list"),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 16.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        item(key = "settings_header") {
            Text(
                text = stringResource(R.string.nav_settings),
                style = MaterialTheme.typography.headlineMedium,
                color = MaterialTheme.colorScheme.onBackground,
                modifier = Modifier
                    .fillMaxWidth()
                    .widthIn(max = 640.dp)
            )
        }

        item(key = "settings_theme") {
            SettingsCard(
                title = stringResource(R.string.settings_theme),
                modifier = Modifier.widthIn(max = 640.dp)
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    ThemeMode.entries.forEach { mode ->
                        val label = when (mode) {
                            ThemeMode.DARK -> "Dark (Default)"
                            ThemeMode.LIGHT -> "Light"
                            ThemeMode.SYSTEM -> "System"
                        }
                        FilterChip(
                            selected = settings.themeMode == mode,
                            onClick = { onThemeModeChange(mode) },
                            label = { Text(label) },
                            modifier = Modifier
                                .defaultMinSize(minHeight = 48.dp)
                                .testTag("settings_theme_${mode.name.lowercase()}")
                        )
                    }
                }
            }
        }

        item(key = "settings_interval") {
            SettingsCard(
                title = stringResource(R.string.settings_interval),
                modifier = Modifier.widthIn(max = 640.dp)
            ) {
                Text(
                    text = "Longer intervals save CPU and battery on 2 GB RAM devices.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    listOf(2, 5, 10, 15, 30).forEach { sec ->
                        val label = if (sec == 5) "5s (Default)" else "${sec}s"
                        FilterChip(
                            selected = settings.scanIntervalSeconds == sec,
                            onClick = { onScanIntervalChange(sec) },
                            label = { Text(label) },
                            modifier = Modifier
                                .defaultMinSize(minHeight = 48.dp)
                                .testTag("settings_interval_${sec}s")
                        )
                    }
                }
            }
        }

        item(key = "settings_overlay") {
            SettingsCard(
                title = stringResource(R.string.settings_overlay),
                modifier = Modifier.widthIn(max = 640.dp)
            ) {
                SettingsSwitchRow(
                    title = "Enable Floating Overlay",
                    subtitle = "Show compact draggable bar with Online/Offline toggle and answer pill.",
                    checked = settings.overlayEnabled,
                    onCheckedChange = onOverlayEnabledChange,
                    testTag = "settings_overlay_switch"
                )
                SettingsSwitchRow(
                    title = "Coordinate Diagnostics Mode",
                    subtitle = "Show live overlay vs selection bounds, screen density, touch point, hitbox, and click callback status.",
                    checked = settings.coordinateDiagnosticsEnabled,
                    onCheckedChange = onCoordinateDiagnosticsChange,
                    testTag = "settings_coord_diagnostics_switch"
                )

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    OutlinedButton(
                        onClick = onRequestOverlayPermission,
                        modifier = Modifier
                            .weight(1f)
                            .defaultMinSize(minHeight = 48.dp)
                            .testTag("settings_overlay_perm_button")
                    ) {
                        Icon(
                            painter = painterResource(id = R.drawable.ic_layers),
                            contentDescription = null,
                            modifier = Modifier.size(16.dp)
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(if (hasOverlayPermission) "Overlay Permitted" else "Grant Overlay")
                    }

                    if (isCaptureActive && hasOverlayPermission) {
                        OutlinedButton(
                            onClick = onToggleOverlayVisibilityNow,
                            modifier = Modifier
                                .weight(1f)
                                .defaultMinSize(minHeight = 48.dp)
                                .testTag("settings_overlay_toggle_now")
                        ) {
                            Text(if (isOverlayVisible) "Hide Bar" else "Show Bar")
                        }
                    }
                }
            }
        }

        item(key = "settings_auto_select") {
            SettingsCard(
                title = stringResource(R.string.settings_auto_select_title),
                modifier = Modifier.widthIn(max = 640.dp)
            ) {
                SettingsSwitchRow(
                    title = stringResource(R.string.settings_auto_select_toggle),
                    subtitle = stringResource(R.string.settings_auto_select_sub),
                    checked = settings.autoSelectAnswerEnabled,
                    onCheckedChange = onAutoSelectChange,
                    testTag = "settings_auto_select_switch"
                )
                SettingsSwitchRow(
                    title = stringResource(R.string.settings_calc_from_start_toggle),
                    subtitle = stringResource(R.string.settings_calc_from_start_sub),
                    checked = settings.autoCalculateFromStart,
                    onCheckedChange = onAutoCalculateFromStartChange,
                    testTag = "settings_calc_from_start_switch"
                )
                SettingsSwitchRow(
                    title = stringResource(R.string.settings_auto_dismiss_popup_toggle),
                    subtitle = stringResource(R.string.settings_auto_dismiss_popup_sub),
                    checked = settings.autoDismissPopupAfterSelection,
                    onCheckedChange = onAutoDismissPopupChange,
                    testTag = "settings_auto_dismiss_popup_switch"
                )
                OutlinedButton(
                    onClick = onRequestAccessibilityPermission,
                    modifier = Modifier
                        .fillMaxWidth()
                        .defaultMinSize(minHeight = 48.dp)
                        .testTag("settings_accessibility_perm_button")
                ) {
                    Icon(
                        painter = painterResource(id = R.drawable.ic_sparkle),
                        contentDescription = null,
                        modifier = Modifier.size(16.dp)
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                        if (hasAccessibilityPermission) {
                            stringResource(R.string.scanner_accessibility_ready)
                        } else {
                            stringResource(R.string.scanner_accessibility_grant)
                        }
                    )
                }
                val diag = scannerSnapshot.autoSelectDiagnostic
                val effectiveStatus = when {
                    !settings.autoSelectAnswerEnabled -> com.example.scanner.AutoSelectStatus.DISABLED
                    !hasAccessibilityPermission -> com.example.scanner.AutoSelectStatus.NEEDS_PERMISSION
                    else -> scannerSnapshot.autoSelectStatus
                }
                androidx.compose.material3.Surface(
                    shape = MaterialTheme.shapes.small,
                    color = MaterialTheme.colorScheme.surfaceVariant,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("settings_auto_select_diagnostics")
                ) {
                    Column(
                        modifier = Modifier.padding(10.dp),
                        verticalArrangement = Arrangement.spacedBy(3.dp)
                    ) {
                        Text(
                            text = "Auto-Select Status: ${effectiveStatus.label}",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        if (diag.questionFingerprint.isNotBlank()) {
                            Text(
                                text = "Last fingerprint: ${diag.questionFingerprint.take(16)} • Attempt: ${diag.attemptResult} • Verify: ${diag.verificationResult}",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        diag.failureReason?.let { reason ->
                            Text(
                                text = "Reason: $reason",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.error
                            )
                        }
                    }
                }
                if (settings.autoSelectAnswerEnabled &&
                    (!hasAccessibilityPermission || effectiveStatus == com.example.scanner.AutoSelectStatus.NEEDS_PERMISSION)
                ) {
                    Text(
                        text = "If Android turns off or blocks \"QuizPilot Auto-Select\" (sideloaded APK protection): open App Info -> tap ⋮ (top right) -> Allow restricted settings, and set Battery to Unrestricted.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    OutlinedButton(
                        onClick = onOpenAppInfoForRestrictedSettings,
                        modifier = Modifier
                            .fillMaxWidth()
                            .defaultMinSize(minHeight = 48.dp)
                            .testTag("settings_open_app_info_button")
                    ) {
                        Text("Fix Restricted Settings (App Info)")
                    }
                }
            }
        }

        item(key = "settings_solver_mode") {
            SettingsCard(
                title = stringResource(R.string.settings_knowledge_title),
                modifier = Modifier.widthIn(max = 640.dp)
            ) {
                SettingsSwitchRow(
                    title = stringResource(R.string.settings_offline_toggle),
                    subtitle = stringResource(R.string.settings_offline_sub),
                    checked = settings.offlineOnlyMode,
                    onCheckedChange = onOfflineOnlyChange,
                    testTag = "settings_offline_only_switch"
                )
                SettingsSwitchRow(
                    title = stringResource(R.string.settings_trig_degrees_toggle),
                    subtitle = stringResource(R.string.settings_trig_degrees_sub),
                    checked = settings.angleUnitDegrees,
                    onCheckedChange = onAngleUnitDegreesChange,
                    testTag = "settings_trig_degrees_switch"
                )
            }
        }

        item(key = "settings_cache") {
            QuestionCacheCard(
                cachedCount = cachedQuestionCount,
                cacheExpiryHours = settings.cacheExpiryHours,
                onExpiryChange = onCacheExpiryChange,
                onClearCache = onClearCacheClick,
                modifier = Modifier.widthIn(max = 640.dp)
            )
        }

        item(key = "settings_api_usage") {
            ApiUsageDashboardCard(
                usage = apiUsageSnapshot,
                onResetStats = onResetApiUsageStats,
                modifier = Modifier.widthIn(max = 640.dp)
            )
        }

        item(key = "settings_ai_providers") {
            ApiHealthDashboardCard(
                settings = settings,
                providerStates = providerStates,
                healthProgress = healthProgress,
                checkingKeyIds = checkingKeyIds,
                onApiSettingsOpened = onApiSettingsOpened,
                onCheckAllKeys = onCheckAllKeys,
                onToggleProvider = onToggleProvider,
                onMovePriority = onMoveProviderPriority,
                onAddKey = onAddApiKey,
                onUpdateKey = onUpdateApiKey,
                onRemoveKeyById = onRemoveApiKeyById,
                onSetPreferredKey = onSetPreferredApiKey,
                onSelectKeyModel = onSelectKeyModel,
                onCheckSingleKey = onCheckSingleKey,
                onRefreshKeyModels = onRefreshKeyModels,
                onTestKeyModel = onTestKeyModel,
                onAutoFallbackChange = onAutoFallbackChange,
                onFreeOnlyChange = onFreeOnlyChange,
                onPreferredProviderChange = onPreferredProviderChange,
                modifier = Modifier.widthIn(max = 640.dp)
            )
        }

        item(key = "settings_api_guide") {
            ApiSetupGuideCard(modifier = Modifier.widthIn(max = 640.dp))
        }

        item(key = "settings_prefs") {
            SettingsCard(
                title = "Preferences & History",
                modifier = Modifier.widthIn(max = 640.dp)
            ) {
                SettingsSwitchRow(
                    title = stringResource(R.string.settings_haptics),
                    subtitle = "Subtle tactile confirmation on copy and overlay controls.",
                    checked = settings.hapticFeedbackEnabled,
                    onCheckedChange = onHapticsChange,
                    testTag = "settings_haptics_switch"
                )
                SettingsSwitchRow(
                    title = "Save Calculation History",
                    subtitle = "Store solved expressions locally in lightweight SQLite.",
                    checked = settings.saveHistoryEnabled,
                    onCheckedChange = onSaveHistoryChange,
                    testTag = "settings_history_switch"
                )
                OutlinedButton(
                    onClick = onClearHistoryClick,
                    colors = ButtonDefaults.outlinedButtonColors(
                        contentColor = MaterialTheme.colorScheme.error
                    ),
                    modifier = Modifier
                        .fillMaxWidth()
                        .defaultMinSize(minHeight = 48.dp)
                        .testTag("settings_clear_history_button")
                ) {
                    Text(stringResource(R.string.history_clear_all))
                }
            }
        }

        item(key = "settings_privacy") {
            SettingsCard(
                title = stringResource(R.string.settings_privacy_title),
                modifier = Modifier.widthIn(max = 640.dp)
            ) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalAlignment = Alignment.Top
                ) {
                    Icon(
                        imageVector = Icons.Default.Lock,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.tertiary,
                        modifier = Modifier.size(20.dp)
                    )
                    Text(
                        text = stringResource(R.string.settings_privacy_body),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }

        item(key = "settings_updates") {
            AppUpdatesSectionCard(
                updateState = updateUiState,
                offlineOnlyMode = settings.offlineOnlyMode,
                onCheckForUpdates = onCheckForUpdates,
                onAutoCheckChange = onAutoUpdateCheckChange,
                onDownloadUpdate = onDownloadUpdate,
                onCancelDownload = onCancelUpdateDownload,
                onInstallVerifiedApk = onInstallVerifiedApk,
                onRequestInstallPermission = onRequestInstallPermission,
                modifier = Modifier.widthIn(max = 640.dp)
            )
        }

        item(key = "settings_about") {
            SettingsCard(
                title = stringResource(R.string.settings_about_title),
                modifier = Modifier.widthIn(max = 640.dp)
            ) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalAlignment = Alignment.Top
                ) {
                    Icon(
                        imageVector = Icons.Default.Info,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(20.dp)
                    )
                    Text(
                        text = stringResource(R.string.settings_about_body),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }
    }
}

@Composable
private fun SettingsCard(
    title: String,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit
) {
    Card(
        modifier = modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.large,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline)
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurface
            )
            content()
        }
    }
}

@Composable
private fun SettingsSwitchRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    testTag: String
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurface
            )
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        Spacer(modifier = Modifier.width(12.dp))
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            modifier = Modifier.testTag(testTag)
        )
    }
}
