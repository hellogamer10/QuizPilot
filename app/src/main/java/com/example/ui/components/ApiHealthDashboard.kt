package com.example.ui.components

import android.text.format.DateFormat
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Star
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.example.data.AppSettings
import com.example.knowledge.AiProviderId
import com.example.knowledge.ApiHealthCheckProgress
import com.example.knowledge.ApiKeyHealthStatus
import com.example.knowledge.ApiKeyUiState
import com.example.knowledge.FreeTierStatus
import com.example.knowledge.ProviderUiState
import com.example.ui.theme.MonoFontFamily
import java.util.Date

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ApiHealthDashboardCard(
    settings: AppSettings,
    providerStates: List<ProviderUiState>,
    healthProgress: ApiHealthCheckProgress,
    checkingKeyIds: Set<String>,
    onApiSettingsOpened: () -> Unit,
    onCheckAllKeys: () -> Unit,
    onToggleProvider: (AiProviderId, Boolean) -> Unit,
    onMovePriority: (AiProviderId, Boolean) -> Unit,
    onAddKey: (AiProviderId, String, String, Boolean) -> Unit,
    onUpdateKey: (String, String?, String?) -> Unit,
    onRemoveKeyById: (String) -> Unit,
    onSetPreferredKey: (AiProviderId, String) -> Unit,
    onSelectKeyModel: (String, String) -> Unit,
    onCheckSingleKey: (String) -> Unit,
    onRefreshKeyModels: (String) -> Unit,
    onTestKeyModel: (String, String?) -> Unit,
    onAutoFallbackChange: (Boolean) -> Unit,
    onFreeOnlyChange: (Boolean) -> Unit,
    onPreferredProviderChange: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    LaunchedEffect(Unit) {
        onApiSettingsOpened()
    }

    Card(
        modifier = modifier
            .fillMaxWidth()
            .testTag("api_health_dashboard_card"),
        shape = MaterialTheme.shapes.large,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline)
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            // Header
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.weight(1f)
                ) {
                    Icon(
                        imageVector = Icons.Default.Lock,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.tertiary,
                        modifier = Modifier.size(18.dp)
                    )
                    Text(
                        text = "API Health Dashboard",
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                }
                val totalKeys = providerStates.sumOf { it.keys.size }
                Surface(
                    shape = RoundedCornerShape(8.dp),
                    color = MaterialTheme.colorScheme.primaryContainer
                ) {
                    Text(
                        text = "$totalKeys key${if (totalKeys == 1) "" else "s"}",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onPrimaryContainer,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                    )
                }
            }

            Text(
                text = "Keys are encrypted on-device in Android Keystore and verified independently. Paid OpenRouter models are always blocked.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            // Check All Button + Overall Progress
            Button(
                onClick = onCheckAllKeys,
                enabled = !settings.offlineOnlyMode && !healthProgress.isRunning && providerStates.any { it.keys.isNotEmpty() },
                modifier = Modifier
                    .fillMaxWidth()
                    .defaultMinSize(minHeight = 48.dp)
                    .testTag("api_check_all_button")
            ) {
                if (healthProgress.isRunning) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(16.dp),
                        strokeWidth = 2.dp,
                        color = MaterialTheme.colorScheme.onPrimary
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text("Checking ${healthProgress.completed}/${healthProgress.total}...")
                } else {
                    Icon(
                        imageVector = Icons.Default.Refresh,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text("Check All API Keys")
                }
            }

            if (healthProgress.total > 0 && (healthProgress.isRunning || healthProgress.currentLabel.isNotBlank())) {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    if (healthProgress.isRunning) {
                        val frac = (healthProgress.completed.toFloat() / healthProgress.total.coerceAtLeast(1)).coerceIn(0f, 1f)
                        LinearProgressIndicator(
                            progress = { frac },
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("api_check_all_progress")
                        )
                    }
                    Text(
                        text = "${healthProgress.completed}/${healthProgress.total} • ${healthProgress.currentLabel}",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            if (settings.offlineOnlyMode) {
                Surface(
                    shape = MaterialTheme.shapes.small,
                    color = MaterialTheme.colorScheme.secondaryContainer
                ) {
                    Text(
                        text = "Offline Mode active: zero network requests are made. Switch to Online Mode to test keys.",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSecondaryContainer,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(10.dp)
                    )
                }
            }

            // Routing & Free-Only Controls
            HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.4f))
            DashboardToggleRow(
                title = "Automatic Provider Fallback",
                subtitle = "Try backup keys and next enabled provider on rate limit, quota, or server errors.",
                checked = settings.autoFallbackEnabled,
                onCheckedChange = onAutoFallbackChange,
                testTag = "api_auto_fallback_switch"
            )
            DashboardToggleRow(
                title = "Free-Only Protection",
                subtitle = "Block paid and unverified-pricing OpenRouter models automatically.",
                checked = settings.freeOnlyMode,
                onCheckedChange = onFreeOnlyChange,
                testTag = "api_free_only_switch"
            )

            Text(
                text = "Preferred Provider",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurface
            )
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                val options = listOf("AUTO" to "Auto Priority") + AiProviderId.entries.map { it.name to it.displayName }
                options.forEach { (id, label) ->
                    FilterChip(
                        selected = settings.preferredProvider == id,
                        onClick = { onPreferredProviderChange(id) },
                        label = { Text(label, maxLines = 1) },
                        modifier = Modifier
                            .defaultMinSize(minHeight = 48.dp)
                            .testTag("api_preferred_${id.lowercase()}")
                    )
                }
            }

            // Provider Cards with Multiple Keys
            providerStates.forEachIndexed { index, state ->
                ProviderMultiKeyCard(
                    index = index,
                    totalProviders = providerStates.size,
                    state = state,
                    offlineOnlyMode = settings.offlineOnlyMode,
                    checkingKeyIds = checkingKeyIds,
                    onToggleProvider = { onToggleProvider(state.id, it) },
                    onMovePriority = { up -> onMovePriority(state.id, up) },
                    onAddKey = { label, secret, preferred -> onAddKey(state.id, label, secret, preferred) },
                    onUpdateKey = onUpdateKey,
                    onRemoveKeyById = onRemoveKeyById,
                    onSetPreferredKey = { keyId -> onSetPreferredKey(state.id, keyId) },
                    onSelectKeyModel = onSelectKeyModel,
                    onCheckSingleKey = onCheckSingleKey,
                    onRefreshKeyModels = onRefreshKeyModels,
                    onTestKeyModel = onTestKeyModel
                )
            }
        }
    }
}

@Composable
private fun ProviderMultiKeyCard(
    index: Int,
    totalProviders: Int,
    state: ProviderUiState,
    offlineOnlyMode: Boolean,
    checkingKeyIds: Set<String>,
    onToggleProvider: (Boolean) -> Unit,
    onMovePriority: (Boolean) -> Unit,
    onAddKey: (String, String, Boolean) -> Unit,
    onUpdateKey: (String, String?, String?) -> Unit,
    onRemoveKeyById: (String) -> Unit,
    onSetPreferredKey: (String) -> Unit,
    onSelectKeyModel: (String, String) -> Unit,
    onCheckSingleKey: (String) -> Unit,
    onRefreshKeyModels: (String) -> Unit,
    onTestKeyModel: (String, String?) -> Unit
) {
    var addingKey by remember(state.id) { mutableStateOf(false) }
    var newLabel by remember(state.id) { mutableStateOf("") }
    var newSecret by remember(state.id) { mutableStateOf("") }

    Surface(
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "#${index + 1} ${state.id.displayName}",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Text(
                        text = "${state.keys.size} key${if (state.keys.size == 1) "" else "s"} • ${state.health.label}",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.testTag("provider_health_${state.id.name.lowercase()}")
                    )
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    IconButton(
                        onClick = { onMovePriority(true) },
                        enabled = index > 0
                    ) {
                        Icon(Icons.Default.KeyboardArrowUp, contentDescription = "Move ${state.id.displayName} up")
                    }
                    IconButton(
                        onClick = { onMovePriority(false) },
                        enabled = index < totalProviders - 1
                    ) {
                        Icon(Icons.Default.KeyboardArrowDown, contentDescription = "Move ${state.id.displayName} down")
                    }
                    Switch(
                        checked = state.enabled,
                        onCheckedChange = onToggleProvider,
                        modifier = Modifier.testTag("provider_switch_${state.id.name.lowercase()}")
                    )
                }
            }

            // Individual Keys
            state.keys.forEach { keyState ->
                ApiKeyHealthItemCard(
                    keyState = keyState,
                    offlineOnlyMode = offlineOnlyMode,
                    isChecking = keyState.isChecking || keyState.id in checkingKeyIds,
                    onSetPreferred = { onSetPreferredKey(keyState.id) },
                    onUpdateKey = { label, secret -> onUpdateKey(keyState.id, label, secret) },
                    onRemoveKey = { onRemoveKeyById(keyState.id) },
                    onSelectModel = { modelId -> onSelectKeyModel(keyState.id, modelId) },
                    onCheckThisKey = { onCheckSingleKey(keyState.id) },
                    onRefreshModels = { onRefreshKeyModels(keyState.id) },
                    onTestModel = { onTestKeyModel(keyState.id, keyState.selectedModel) }
                )
            }

            // Add Key Form
            AnimatedVisibility(visible = addingKey || state.keys.isEmpty()) {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = newLabel,
                        onValueChange = { newLabel = it },
                        label = { Text("Key Label (optional, e.g. Key ${state.keys.size + 1})") },
                        singleLine = true,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("provider_key_label_${state.id.name.lowercase()}")
                    )
                    OutlinedTextField(
                        value = newSecret,
                        onValueChange = { newSecret = it },
                        label = { Text("${state.id.displayName} API Key") },
                        visualTransformation = PasswordVisualTransformation(),
                        singleLine = true,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("provider_key_input_${state.id.name.lowercase()}")
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(
                            onClick = {
                                if (newSecret.isNotBlank()) {
                                    onAddKey(newLabel, newSecret, state.keys.isEmpty())
                                    newLabel = ""
                                    newSecret = ""
                                    addingKey = false
                                }
                            },
                            modifier = Modifier
                                .weight(1f)
                                .defaultMinSize(minHeight = 48.dp)
                                .testTag("provider_save_${state.id.name.lowercase()}")
                        ) {
                            Text("Save to Keystore")
                        }
                        if (addingKey && state.keys.isNotEmpty()) {
                            TextButton(
                                onClick = { addingKey = false; newLabel = ""; newSecret = "" },
                                modifier = Modifier.defaultMinSize(minHeight = 48.dp)
                            ) {
                                Text("Cancel")
                            }
                        }
                    }
                }
            }

            if (state.keys.isNotEmpty() && !addingKey) {
                OutlinedButton(
                    onClick = { addingKey = true },
                    modifier = Modifier
                        .fillMaxWidth()
                        .defaultMinSize(minHeight = 48.dp)
                        .testTag("provider_add_key_${state.id.name.lowercase()}")
                ) {
                    Icon(Icons.Default.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("Add Another ${state.id.displayName} Key")
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ApiKeyHealthItemCard(
    keyState: ApiKeyUiState,
    offlineOnlyMode: Boolean,
    isChecking: Boolean,
    onSetPreferred: () -> Unit,
    onUpdateKey: (String?, String?) -> Unit,
    onRemoveKey: () -> Unit,
    onSelectModel: (String) -> Unit,
    onCheckThisKey: () -> Unit,
    onRefreshModels: () -> Unit,
    onTestModel: () -> Unit
) {
    var editing by remember(keyState.id) { mutableStateOf(false) }
    var editLabel by remember(keyState.id, keyState.label) { mutableStateOf(keyState.label) }
    var editSecret by remember(keyState.id) { mutableStateOf("") }
    var showAllModels by remember(keyState.id) { mutableStateOf(false) }

    val statusColor = when (keyState.healthStatus) {
        ApiKeyHealthStatus.WORKING -> MaterialTheme.colorScheme.tertiary
        ApiKeyHealthStatus.INVALID_KEY,
        ApiKeyHealthStatus.QUOTA_EXHAUSTED,
        ApiKeyHealthStatus.ACCESS_RESTRICTED -> MaterialTheme.colorScheme.error
        ApiKeyHealthStatus.RATE_LIMITED,
        ApiKeyHealthStatus.MODEL_UNAVAILABLE,
        ApiKeyHealthStatus.FREE_TIER_UNVERIFIED -> MaterialTheme.colorScheme.primary
        ApiKeyHealthStatus.NETWORK_ERROR,
        ApiKeyHealthStatus.NOT_TESTED -> MaterialTheme.colorScheme.onSurfaceVariant
    }

    Surface(
        shape = MaterialTheme.shapes.small,
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(
            width = if (keyState.isPreferred) 1.5.dp else 1.dp,
            color = if (keyState.isPreferred) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline.copy(alpha = 0.6f)
        )
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(10.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            // Key Title + Status + Preferred/Edit/Delete
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = keyState.label + if (keyState.isPreferred) " (Preferred)" else "",
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Text(
                        text = keyState.maskedKey,
                        fontFamily = MonoFontFamily,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    IconButton(
                        onClick = onSetPreferred,
                        enabled = !keyState.isPreferred,
                        modifier = Modifier.testTag("key_prefer_${keyState.id}")
                    ) {
                        Icon(
                            imageVector = Icons.Default.Star,
                            contentDescription = "Set ${keyState.label} as preferred",
                            tint = if (keyState.isPreferred) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.45f)
                        )
                    }
                    IconButton(
                        onClick = { editing = !editing },
                        modifier = Modifier.testTag("key_edit_${keyState.id}")
                    ) {
                        Icon(Icons.Default.Edit, contentDescription = "Edit ${keyState.label}")
                    }
                    IconButton(
                        onClick = onRemoveKey,
                        modifier = Modifier.testTag("key_delete_${keyState.id}")
                    ) {
                        Icon(
                            Icons.Default.Delete,
                            contentDescription = "Delete ${keyState.label}",
                            tint = MaterialTheme.colorScheme.error
                        )
                    }
                }
            }

            // Status Chip
            Row(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Surface(
                    shape = RoundedCornerShape(999.dp),
                    color = statusColor.copy(alpha = 0.14f),
                    border = BorderStroke(1.dp, statusColor.copy(alpha = 0.5f))
                ) {
                    Text(
                        text = keyState.healthStatus.label,
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = statusColor,
                        modifier = Modifier
                            .padding(horizontal = 8.dp, vertical = 3.dp)
                            .testTag("key_status_${keyState.id}")
                    )
                }
                Surface(
                    shape = RoundedCornerShape(999.dp),
                    color = MaterialTheme.colorScheme.surfaceVariant
                ) {
                    Text(
                        text = keyState.freeTierStatus.label,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
                    )
                }
                if (isChecking) {
                    CircularProgressIndicator(modifier = Modifier.size(14.dp), strokeWidth = 2.dp)
                }
            }

            // Detailed Independent Health Fields
            MetricLine("Validation", keyState.validationStatus)
            MetricLine("Connection", keyState.connectionStatus)
            MetricLine("Generation test", keyState.generationTestResult)
            keyState.quotaSummary?.let { MetricLine("Quota / limit", it) }
            keyState.lastSuccessfulCheckAtMillis?.let { ts ->
                val formatted = remember(ts) { DateFormat.format("MMM d, HH:mm:ss", Date(ts)).toString() }
                MetricLine("Last success", formatted)
            }
            keyState.lastError?.let { err ->
                Text(
                    text = "Last error: $err",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.error
                )
            }

            // Edit inline panel
            AnimatedVisibility(visible = editing) {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    OutlinedTextField(
                        value = editLabel,
                        onValueChange = { editLabel = it },
                        label = { Text("Label") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        value = editSecret,
                        onValueChange = { editSecret = it },
                        label = { Text("New API Key (leave blank to keep current)") },
                        visualTransformation = PasswordVisualTransformation(),
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(
                            onClick = {
                                onUpdateKey(editLabel, editSecret.takeIf { it.isNotBlank() })
                                editSecret = ""
                                editing = false
                            },
                            modifier = Modifier
                                .weight(1f)
                                .defaultMinSize(minHeight = 48.dp)
                        ) {
                            Text("Save Changes")
                        }
                        TextButton(
                            onClick = { editing = false; editSecret = "" },
                            modifier = Modifier.defaultMinSize(minHeight = 48.dp)
                        ) {
                            Text("Cancel")
                        }
                    }
                }
            }

            // Discovered Models Selector
            val genModels = remember(keyState.availableModels) {
                keyState.availableModels.filter { it.supportsGeneration }
            }
            if (genModels.isNotEmpty()) {
                val visibleModels = if (showAllModels) genModels else genModels.take(6)
                Text(
                    text = "Models (${genModels.size}${if (keyState.modelsFetchedLive) " live" else " defaults"}):",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    visibleModels.forEach { m ->
                        val badge = when (m.freeTierStatus) {
                            FreeTierStatus.VERIFIED_FREE -> " • Free"
                            FreeTierStatus.PAID -> " • Paid"
                            FreeTierStatus.UNVERIFIED -> ""
                        }
                        FilterChip(
                            selected = keyState.selectedModel == m.id,
                            onClick = { onSelectModel(m.id) },
                            label = { Text(m.id.substringAfterLast('/') + badge, maxLines = 1) },
                            modifier = Modifier.defaultMinSize(minHeight = 48.dp)
                        )
                    }
                }
                if (genModels.size > 6) {
                    TextButton(
                        onClick = { showAllModels = !showAllModels },
                        modifier = Modifier.defaultMinSize(minHeight = 48.dp)
                    ) {
                        Text(if (showAllModels) "Show fewer models" else "Show all ${genModels.size} models")
                    }
                }
            }

            // Per-key Action Buttons
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                OutlinedButton(
                    onClick = onCheckThisKey,
                    enabled = !offlineOnlyMode && !isChecking,
                    modifier = Modifier
                        .weight(1f)
                        .defaultMinSize(minHeight = 48.dp)
                        .testTag("key_check_${keyState.id}")
                ) {
                    Text("Check", maxLines = 1)
                }
                OutlinedButton(
                    onClick = onRefreshModels,
                    enabled = !offlineOnlyMode && !isChecking,
                    modifier = Modifier
                        .weight(1f)
                        .defaultMinSize(minHeight = 48.dp)
                        .testTag("key_refresh_${keyState.id}")
                ) {
                    Text("Models", maxLines = 1)
                }
                OutlinedButton(
                    onClick = onTestModel,
                    enabled = !offlineOnlyMode && !isChecking,
                    colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.primary),
                    modifier = Modifier
                        .weight(1f)
                        .defaultMinSize(minHeight = 48.dp)
                        .testTag("key_test_${keyState.id}")
                ) {
                    Text("Test", maxLines = 1)
                }
            }
        }
    }
}

@Composable
private fun MetricLine(label: String, value: String) {
    Row(modifier = Modifier.fillMaxWidth()) {
        Text(
            text = "$label: ",
            style = MaterialTheme.typography.labelSmall,
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Text(
            text = value,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurface
        )
    }
}

@Composable
private fun DashboardToggleRow(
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
            Text(title, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurface)
            Text(subtitle, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Spacer(modifier = Modifier.width(10.dp))
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            modifier = Modifier.testTag(testTag)
        )
    }
}
