package com.example.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Clear
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.ui.res.painterResource
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SuggestionChip
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.knowledge.QuestionCandidate
import com.example.knowledge.QuizErrorType
import com.example.math.MathSolveResult
import com.example.math.SubjectCategory
import com.example.scanner.ScannerUiSnapshot
import com.example.ui.components.MathResultCard
import com.example.ui.components.QuickMathKeypadRow
import com.example.ui.components.ScannerStatusBadge
import com.example.ui.theme.MonoFontFamily

@Composable
fun ScannerScreen(
    scannerSnapshot: ScannerUiSnapshot,
    manualInput: String,
    manualError: String?,
    manualFailure: MathSolveResult.Failure? = null,
    activeSolution: MathSolveResult.Success?,
    hasOverlayPermission: Boolean,
    hasNotificationPermission: Boolean,
    hasAccessibilityPermission: Boolean,
    autoSelectEnabled: Boolean,
    scanIntervalSeconds: Int,
    selectedSubject: SubjectCategory = SubjectCategory.AUTO,
    offlineOnlyMode: Boolean = false,
    isSolving: Boolean = false,
    onSelectSubject: (SubjectCategory) -> Unit = {},
    onStartScanning: () -> Unit,
    onPauseResume: () -> Unit,
    onStopScanning: () -> Unit,
    onScanNow: () -> Unit,
    onRequestOverlayPermission: () -> Unit,
    onRequestNotificationPermission: () -> Unit,
    onRequestAccessibilityPermission: () -> Unit,
    onOpenAppInfoForRestrictedSettings: () -> Unit = {},
    onManualInputChange: (String) -> Unit,
    onAppendToken: (String) -> Unit,
    onSolveManual: () -> Unit,
    onForceFreshRetry: () -> Unit = {},
    onSelectAmbiguousCandidate: (QuestionCandidate) -> Unit = {},
    onSwitchToOnlineMode: () -> Unit = {},
    onOpenSettings: () -> Unit = {},
    onAutoSelectChange: (Boolean) -> Unit = {},
    onCopyAnswer: (String) -> Unit,
    onCorrectOcrExpression: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    LazyColumn(
        modifier = modifier
            .fillMaxSize()
            .testTag("scanner_list"),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 16.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        item(key = "scanner_controls") {
            Card(
                modifier = Modifier
                    .fillMaxWidth()
                    .widthIn(max = 640.dp),
                shape = MaterialTheme.shapes.large,
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline)
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "Screen Scanner",
                                style = MaterialTheme.typography.headlineSmall,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            val autoSelectSummary = when {
                                autoSelectEnabled && hasAccessibilityPermission ->
                                    "Auto-Select ON (${scannerSnapshot.autoSelectStatus.label})"
                                autoSelectEnabled -> "Auto-Select needs A11y"
                                else -> "Auto-Select OFF"
                            }
                            Text(
                                text = "Interval: ${scanIntervalSeconds}s • $autoSelectSummary",
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        ScannerStatusBadge(
                            status = scannerSnapshot.status,
                            modifier = Modifier.testTag("scanner_status_badge")
                        )
                    }

                    scannerSnapshot.statusDetail?.let { detail ->
                        Surface(
                            shape = MaterialTheme.shapes.small,
                            color = MaterialTheme.colorScheme.surfaceVariant,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text(
                                text = detail,
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(10.dp)
                            )
                        }
                    }

                    if (!scannerSnapshot.lastOcrWarning.isNullOrBlank() || scannerSnapshot.needsQuestionConfirmation) {
                        val warnText = scannerSnapshot.lastOcrWarning
                            ?: "Low OCR confidence or ambiguous operator — please verify or recapture."
                        val suggestedExpr = scannerSnapshot.latestResult?.rawInput
                            ?: scannerSnapshot.lastFailure?.rawInput
                            ?: scannerSnapshot.detectedHighlights.firstOrNull()
                        Surface(
                            shape = MaterialTheme.shapes.small,
                            color = MaterialTheme.colorScheme.tertiaryContainer.copy(alpha = 0.55f),
                            border = BorderStroke(1.dp, MaterialTheme.colorScheme.tertiary.copy(alpha = 0.5f)),
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("scanner_ocr_warning_banner")
                        ) {
                            Column(
                                modifier = Modifier.padding(10.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                Text(
                                    text = warnText,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onTertiaryContainer
                                )
                                if (!suggestedExpr.isNullOrBlank()) {
                                    TextButton(
                                        onClick = { onCorrectOcrExpression(suggestedExpr) },
                                        modifier = Modifier
                                            .defaultMinSize(minHeight = 48.dp)
                                            .testTag("scanner_ocr_warning_edit_button")
                                    ) {
                                        Text("Confirm / Edit Expression")
                                    }
                                }
                            }
                        }
                    }

                    // Ambiguous Multiple-Candidate Question Disambiguation
                    if (scannerSnapshot.ambiguousCandidates.size >= 2) {
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text(
                                text = "Multiple Questions Detected — Choose one to solve:",
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.primary
                            )
                            scannerSnapshot.ambiguousCandidates.forEachIndexed { idx, candidate ->
                                Surface(
                                    shape = MaterialTheme.shapes.small,
                                    color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.5f),
                                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.4f)),
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clickable { onSelectAmbiguousCandidate(candidate) }
                                        .testTag("ambiguous_candidate_$idx")
                                ) {
                                    Text(
                                        text = "${idx + 1}. ${candidate.normalizedStem}",
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = MaterialTheme.colorScheme.onSurface,
                                        modifier = Modifier.padding(10.dp)
                                    )
                                }
                            }
                        }
                    }

                    if (scannerSnapshot.detectedHighlights.isNotEmpty() && scannerSnapshot.ambiguousCandidates.isEmpty()) {
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text(
                                text = "Detected question on screen",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.primary
                            )
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .horizontalScroll(rememberScrollState()),
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                scannerSnapshot.detectedHighlights.forEach { expr ->
                                    SuggestionChip(
                                        onClick = { onCorrectOcrExpression(expr) },
                                        label = {
                                            Text(
                                                text = expr,
                                                fontFamily = MonoFontFamily
                                            )
                                        }
                                    )
                                }
                            }
                        }
                    }

                    if (!scannerSnapshot.isCaptureActive) {
                        Button(
                            onClick = onStartScanning,
                            modifier = Modifier
                                .fillMaxWidth()
                                .defaultMinSize(minHeight = 52.dp)
                                .testTag("scanner_start_button"),
                            shape = MaterialTheme.shapes.medium
                        ) {
                            Icon(
                                imageVector = Icons.Default.PlayArrow,
                                contentDescription = null,
                                modifier = Modifier.size(20.dp)
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(stringResource(R.string.scanner_start))
                        }
                    } else {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Button(
                                onClick = onScanNow,
                                modifier = Modifier
                                    .weight(1f)
                                    .defaultMinSize(minHeight = 48.dp)
                                    .testTag("scanner_scan_now_button")
                            ) {
                                Icon(
                                    imageVector = Icons.Default.Refresh,
                                    contentDescription = null,
                                    modifier = Modifier.size(18.dp)
                                )
                                Spacer(modifier = Modifier.width(6.dp))
                                Text(stringResource(R.string.scanner_scan_now))
                            }

                            OutlinedButton(
                                onClick = onPauseResume,
                                modifier = Modifier
                                    .weight(1f)
                                    .defaultMinSize(minHeight = 48.dp)
                                    .testTag("scanner_pause_button")
                            ) {
                                if (scannerSnapshot.isPaused) {
                                    Icon(
                                        imageVector = Icons.Default.PlayArrow,
                                        contentDescription = null,
                                        modifier = Modifier.size(18.dp)
                                    )
                                } else {
                                    Icon(
                                        painter = painterResource(id = R.drawable.ic_pause),
                                        contentDescription = null,
                                        modifier = Modifier.size(18.dp)
                                    )
                                }
                                Spacer(modifier = Modifier.width(6.dp))
                                Text(
                                    stringResource(
                                        if (scannerSnapshot.isPaused) R.string.scanner_resume
                                        else R.string.scanner_pause
                                    )
                                )
                            }

                            OutlinedButton(
                                onClick = onStopScanning,
                                modifier = Modifier
                                    .defaultMinSize(minHeight = 48.dp)
                                    .testTag("scanner_stop_button"),
                                colors = ButtonDefaults.outlinedButtonColors(
                                    contentColor = MaterialTheme.colorScheme.error
                                )
                            ) {
                                Icon(
                                    painter = painterResource(id = R.drawable.ic_stop),
                                    contentDescription = stringResource(R.string.scanner_stop),
                                    modifier = Modifier.size(18.dp)
                                )
                                Spacer(modifier = Modifier.width(4.dp))
                                Text(stringResource(R.string.scanner_stop))
                            }
                        }
                    }
                }
            }
        }

        item(key = "manual_entry") {
            Card(
                modifier = Modifier
                    .fillMaxWidth()
                    .widthIn(max = 640.dp),
                shape = MaterialTheme.shapes.large,
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline)
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "Question & Math Solver",
                            style = MaterialTheme.typography.titleMedium,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        Text(
                            text = if (offlineOnlyMode) "Offline • Math Only" else "Online Mode",
                            style = MaterialTheme.typography.labelSmall,
                            color = if (offlineOnlyMode) MaterialTheme.colorScheme.secondary else MaterialTheme.colorScheme.tertiary
                        )
                    }

                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        SubjectCategory.entries.forEach { subj ->
                            FilterChip(
                                selected = selectedSubject == subj,
                                onClick = { onSelectSubject(subj) },
                                label = { Text(subj.displayName) },
                                modifier = Modifier
                                    .defaultMinSize(minHeight = 40.dp)
                                    .testTag("subject_chip_${subj.name.lowercase()}")
                            )
                        }
                    }

                    OutlinedTextField(
                        value = manualInput,
                        onValueChange = onManualInputChange,
                        placeholder = { Text(stringResource(R.string.scanner_manual_hint)) },
                        maxLines = 4,
                        isError = manualError != null,
                        trailingIcon = {
                            if (manualInput.isNotEmpty()) {
                                IconButton(
                                    onClick = { onManualInputChange("") },
                                    modifier = Modifier.testTag("scanner_clear_input_button")
                                ) {
                                    Icon(
                                        imageVector = Icons.Default.Clear,
                                        contentDescription = "Clear expression"
                                    )
                                }
                            }
                        },
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                        keyboardActions = KeyboardActions(onDone = { onSolveManual() }),
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("scanner_manual_input")
                    )

                    QuickMathKeypadRow(onInsert = onAppendToken)

                    manualError?.let { err ->
                        Surface(
                            shape = MaterialTheme.shapes.small,
                            color = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.55f),
                            border = BorderStroke(1.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.4f)),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Column(
                                modifier = Modifier.padding(10.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                val errTitle = manualFailure?.errorType?.title ?: "Unable to Solve"
                                Text(
                                    text = errTitle,
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.onErrorContainer
                                )
                                Text(
                                    text = err,
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onErrorContainer,
                                    modifier = Modifier.testTag("scanner_manual_error")
                                )
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    if (manualFailure?.errorType == QuizErrorType.OFFLINE_SUBJECT_REQUIRES_ONLINE) {
                                        OutlinedButton(
                                            onClick = onSwitchToOnlineMode,
                                            modifier = Modifier.defaultMinSize(minHeight = 40.dp)
                                        ) {
                                            Text("Switch to Online")
                                        }
                                    }
                                    if (manualFailure?.errorType in setOf(
                                            QuizErrorType.MISSING_API_KEY,
                                            QuizErrorType.INVALID_API_KEY,
                                            QuizErrorType.PAID_MODEL_BLOCKED,
                                            QuizErrorType.FREE_QUOTA_EXHAUSTED
                                        )
                                    ) {
                                        OutlinedButton(
                                            onClick = onOpenSettings,
                                            modifier = Modifier.defaultMinSize(minHeight = 40.dp)
                                        ) {
                                            Text("AI Key Settings")
                                        }
                                    }
                                    TextButton(
                                        onClick = onForceFreshRetry,
                                        modifier = Modifier
                                            .defaultMinSize(minHeight = 40.dp)
                                            .testTag("scanner_retry_fresh_button")
                                    ) {
                                        Text(stringResource(R.string.scanner_retry_fresh))
                                    }
                                }
                            }
                        }
                    }

                    Button(
                        onClick = onSolveManual,
                        enabled = !isSolving,
                        modifier = Modifier
                            .fillMaxWidth()
                            .defaultMinSize(minHeight = 48.dp)
                            .testTag("scanner_solve_button"),
                        shape = MaterialTheme.shapes.medium
                    ) {
                        if (isSolving) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(18.dp),
                                strokeWidth = 2.dp,
                                color = MaterialTheme.colorScheme.onPrimary
                            )
                        } else {
                            Icon(
                                painter = painterResource(id = R.drawable.ic_calculate),
                                contentDescription = null,
                                modifier = Modifier.size(18.dp)
                            )
                        }
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(if (isSolving) "Solving..." else stringResource(R.string.scanner_solve_button))
                    }
                }
            }
        }

        if (activeSolution != null) {
            item(key = "active_result") {
                MathResultCard(
                    result = activeSolution,
                    isScanningActive = scannerSnapshot.isCaptureActive,
                    onCopyAnswer = onCopyAnswer,
                    onCorrectExpression = onCorrectOcrExpression,
                    onRescan = {
                        if (scannerSnapshot.isCaptureActive) onScanNow() else onForceFreshRetry()
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .widthIn(max = 640.dp)
                )
            }
        }

        item(key = "auto_select_control") {
            AutoSelectDiagnosticsCard(
                autoSelectEnabled = autoSelectEnabled,
                hasAccessibilityPermission = hasAccessibilityPermission,
                snapshot = scannerSnapshot,
                onAutoSelectChange = onAutoSelectChange,
                onRequestAccessibilityPermission = onRequestAccessibilityPermission,
                onOpenAppInfoForRestrictedSettings = onOpenAppInfoForRestrictedSettings,
                modifier = Modifier
                    .fillMaxWidth()
                    .widthIn(max = 640.dp)
            )
        }

        item(key = "permissions_info") {
            Card(
                modifier = Modifier
                    .fillMaxWidth()
                    .widthIn(max = 640.dp),
                shape = MaterialTheme.shapes.large,
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline)
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Icon(
                            painter = painterResource(id = R.drawable.ic_shield),
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(20.dp)
                        )
                        Text(
                            text = stringResource(R.string.scanner_permission_title),
                            style = MaterialTheme.typography.titleMedium,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                    }

                    Text(
                        text = stringResource(R.string.scanner_permission_desc),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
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
                                .testTag("scanner_overlay_permission_button")
                        ) {
                            Icon(
                                painter = painterResource(id = R.drawable.ic_layers),
                                contentDescription = null,
                                modifier = Modifier.size(16.dp)
                            )
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(
                                if (hasOverlayPermission) "Overlay Ready"
                                else stringResource(R.string.scanner_overlay_grant)
                            )
                        }

                        if (!hasNotificationPermission) {
                            OutlinedButton(
                                onClick = onRequestNotificationPermission,
                                modifier = Modifier
                                    .weight(1f)
                                    .defaultMinSize(minHeight = 48.dp)
                                    .testTag("scanner_notif_permission_button")
                            ) {
                                Icon(
                                    imageVector = Icons.Default.Notifications,
                                    contentDescription = null,
                                    modifier = Modifier.size(16.dp)
                                )
                                Spacer(modifier = Modifier.width(6.dp))
                                Text(stringResource(R.string.scanner_notif_grant))
                            }
                        }
                    }

                    OutlinedButton(
                        onClick = onRequestAccessibilityPermission,
                        modifier = Modifier
                            .fillMaxWidth()
                            .defaultMinSize(minHeight = 48.dp)
                            .testTag("scanner_accessibility_permission_button")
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
                }
            }
        }
    }
}

@Composable
private fun AutoSelectDiagnosticsCard(
    autoSelectEnabled: Boolean,
    hasAccessibilityPermission: Boolean,
    snapshot: ScannerUiSnapshot,
    onAutoSelectChange: (Boolean) -> Unit,
    onRequestAccessibilityPermission: () -> Unit,
    onOpenAppInfoForRestrictedSettings: () -> Unit = {},
    modifier: Modifier = Modifier
) {
    val diag = snapshot.autoSelectDiagnostic
    val effectiveStatus = when {
        !autoSelectEnabled -> com.example.scanner.AutoSelectStatus.DISABLED
        !hasAccessibilityPermission -> com.example.scanner.AutoSelectStatus.NEEDS_PERMISSION
        else -> snapshot.autoSelectStatus
    }
    val statusBg = when (effectiveStatus) {
        com.example.scanner.AutoSelectStatus.VERIFIED -> MaterialTheme.colorScheme.tertiaryContainer
        com.example.scanner.AutoSelectStatus.FAILED -> MaterialTheme.colorScheme.errorContainer
        com.example.scanner.AutoSelectStatus.CANCELLED,
        com.example.scanner.AutoSelectStatus.AWAITING_VERIFICATION,
        com.example.scanner.AutoSelectStatus.NEEDS_PERMISSION -> MaterialTheme.colorScheme.secondaryContainer
        else -> MaterialTheme.colorScheme.surfaceVariant
    }
    val statusFg = when (effectiveStatus) {
        com.example.scanner.AutoSelectStatus.VERIFIED -> MaterialTheme.colorScheme.onTertiaryContainer
        com.example.scanner.AutoSelectStatus.FAILED -> MaterialTheme.colorScheme.onErrorContainer
        com.example.scanner.AutoSelectStatus.CANCELLED,
        com.example.scanner.AutoSelectStatus.AWAITING_VERIFICATION,
        com.example.scanner.AutoSelectStatus.NEEDS_PERMISSION -> MaterialTheme.colorScheme.onSecondaryContainer
        else -> MaterialTheme.colorScheme.onSurfaceVariant
    }

    Card(
        modifier = modifier.testTag("auto_select_control_card"),
        shape = MaterialTheme.shapes.large,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline)
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Auto Select & Click Verification",
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Text(
                        text = "Taps verified options only and confirms selection before advancing.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Spacer(modifier = Modifier.width(8.dp))
                androidx.compose.material3.Switch(
                    checked = autoSelectEnabled,
                    onCheckedChange = onAutoSelectChange,
                    modifier = Modifier.testTag("scanner_auto_select_switch")
                )
            }

            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Surface(
                    shape = MaterialTheme.shapes.small,
                    color = statusBg,
                    modifier = Modifier.testTag("scanner_auto_select_status")
                ) {
                    Text(
                        text = "Status: ${effectiveStatus.label}",
                        style = MaterialTheme.typography.labelMedium,
                        color = statusFg,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp)
                    )
                }
                if (autoSelectEnabled &&
                    (!hasAccessibilityPermission || effectiveStatus == com.example.scanner.AutoSelectStatus.NEEDS_PERMISSION)
                ) {
                    TextButton(
                        onClick = onRequestAccessibilityPermission,
                        modifier = Modifier.defaultMinSize(minHeight = 48.dp)
                    ) {
                        Text("Enable A11y")
                    }
                }
            }

            if (autoSelectEnabled &&
                (!hasAccessibilityPermission || effectiveStatus == com.example.scanner.AutoSelectStatus.NEEDS_PERMISSION)
            ) {
                Text(
                    text = "If Android blocks \"QuizPilot Auto-Select\" or keeps turning it off: open App Info -> tap ⋮ (top right) -> Allow restricted settings, and set Battery to Unrestricted.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                OutlinedButton(
                    onClick = onOpenAppInfoForRestrictedSettings,
                    modifier = Modifier
                        .fillMaxWidth()
                        .defaultMinSize(minHeight = 48.dp)
                        .testTag("scanner_open_app_info_button")
                ) {
                    Text("Fix Restricted Settings (App Info)")
                }
            }

            if (diag.questionFingerprint.isNotBlank() ||
                diag.answerText.isNotBlank() ||
                diag.failureReason != null
            ) {
                Surface(
                    shape = MaterialTheme.shapes.small,
                    color = MaterialTheme.colorScheme.surfaceVariant,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("scanner_auto_select_diagnostics")
                ) {
                    Column(
                        modifier = Modifier.padding(10.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        Text(
                            text = "Selection Diagnostics",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.primary
                        )
                        if (diag.questionFingerprint.isNotBlank()) {
                            Text(
                                text = "Fingerprint: ${diag.questionFingerprint.take(18)}",
                                style = MaterialTheme.typography.bodySmall,
                                fontFamily = MonoFontFamily,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        if (diag.answerText.isNotBlank()) {
                            Text(
                                text = "Answer: ${diag.answerText}",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                        }
                        if (diag.targetScreenCoords.isNotBlank()) {
                            Text(
                                text = "Screen: ${diag.targetScreenCoords}",
                                style = MaterialTheme.typography.bodySmall,
                                fontFamily = MonoFontFamily,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        if (diag.targetWindowCoords.isNotBlank()) {
                            Text(
                                text = "Window: ${diag.targetWindowCoords}",
                                style = MaterialTheme.typography.bodySmall,
                                fontFamily = MonoFontFamily,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        if (diag.targetDpCoords.isNotBlank()) {
                            Text(
                                text = "DP: ${diag.targetDpCoords}",
                                style = MaterialTheme.typography.bodySmall,
                                fontFamily = MonoFontFamily,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Text(
                            text = "Attempt: ${diag.attemptResult} (${diag.attemptCount}) • Verify: ${diag.verificationResult}",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        diag.failureReason?.let { reason ->
                            Text(
                                text = "Reason: $reason",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.error
                            )
                        }
                    }
                }
            }
        }
    }
}
