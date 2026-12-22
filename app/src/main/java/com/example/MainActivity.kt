package com.example

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.HapticFeedbackConstants
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.outlined.Home
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.ui.res.painterResource
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import com.example.data.ThemeMode
import com.example.scanner.AccessibilityServiceState
import com.example.scanner.FloatingOverlayController
import com.example.scanner.ScreenCaptureService
import com.example.ui.MathPilotViewModel
import com.example.ui.components.UpdateAvailableDialog
import com.example.ui.screens.HistoryScreen
import com.example.ui.screens.HomeScreen
import com.example.ui.screens.ScannerScreen
import com.example.ui.screens.SettingsScreen
import com.example.ui.theme.MathPilotTheme

object Routes {
    const val HOME = "home"
    const val SCANNER = "scanner"
    const val HISTORY = "history"
    const val SETTINGS = "settings"
}

private sealed interface NavIconSource {
    data class Vector(val selected: ImageVector, val unselected: ImageVector) : NavIconSource
    data class Drawable(val resId: Int) : NavIconSource
}

private data class NavDestination(
    val route: String,
    val labelRes: Int,
    val icon: NavIconSource,
    val testTag: String
)

private val Destinations = listOf(
    NavDestination(Routes.HOME, R.string.nav_home, NavIconSource.Vector(Icons.Filled.Home, Icons.Outlined.Home), "nav_home"),
    NavDestination(Routes.SCANNER, R.string.nav_scanner, NavIconSource.Drawable(R.drawable.ic_scanner), "nav_scanner"),
    NavDestination(Routes.HISTORY, R.string.nav_history, NavIconSource.Drawable(R.drawable.ic_history), "nav_history"),
    NavDestination(Routes.SETTINGS, R.string.nav_settings, NavIconSource.Vector(Icons.Filled.Settings, Icons.Outlined.Settings), "nav_settings")
)

class MainActivity : ComponentActivity() {

    private var pendingOpenResult by mutableStateOf(false)
    private var pendingEditQuery by mutableStateOf<String?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Explicitly allow screen recording tools (built-in / 3P MediaProjection) to capture QuizPilot UI cleanly
        window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
        enableEdgeToEdge()
        pendingOpenResult = intent?.getBooleanExtra(FloatingOverlayController.EXTRA_OPEN_RESULT, false) == true
        pendingEditQuery = intent?.getStringExtra(FloatingOverlayController.EXTRA_EDIT_QUERY)

        setContent {
            val viewModel: MathPilotViewModel = viewModel()
            val settings by viewModel.settings.collectAsStateWithLifecycle()

            LaunchedEffect(pendingEditQuery) {
                val q = pendingEditQuery
                if (!q.isNullOrBlank()) {
                    viewModel.updateManualInput(q)
                    pendingEditQuery = null
                }
            }

            MathPilotTheme(themeMode = settings.themeMode) {
                MathPilotRoot(
                    viewModel = viewModel,
                    openScannerFromIntent = pendingOpenResult,
                    onIntentConsumed = { pendingOpenResult = false }
                )
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (intent.getBooleanExtra(FloatingOverlayController.EXTRA_OPEN_RESULT, false)) {
            pendingOpenResult = true
        }
        intent.getStringExtra(FloatingOverlayController.EXTRA_EDIT_QUERY)?.takeIf { it.isNotBlank() }?.let {
            pendingEditQuery = it
        }
    }
}

@SuppressLint("UnusedBoxWithConstraintsScope")
@Composable
fun MathPilotRoot(
    viewModel: MathPilotViewModel,
    openScannerFromIntent: Boolean = false,
    onIntentConsumed: () -> Unit = {}
) {
    val context = LocalContext.current
    val view = LocalView.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val navController = rememberNavController()

    val settings by viewModel.settings.collectAsStateWithLifecycle()
    val scannerSnapshot by viewModel.scannerSnapshot.collectAsStateWithLifecycle()
    val historyEntries by viewModel.historyEntries.collectAsStateWithLifecycle()
    val searchQuery by viewModel.searchQuery.collectAsStateWithLifecycle()
    val manualInput by viewModel.manualInput.collectAsStateWithLifecycle()
    val manualError by viewModel.manualError.collectAsStateWithLifecycle()
    val manualFailure by viewModel.manualFailure.collectAsStateWithLifecycle()
    val isSolving by viewModel.isSolving.collectAsStateWithLifecycle()
    val activeSolution by viewModel.activeSolution.collectAsStateWithLifecycle()
    val providerStates by viewModel.providerStates.collectAsStateWithLifecycle()
    val testingProvider by viewModel.testingProvider.collectAsStateWithLifecycle()
    val healthProgress by viewModel.healthProgress.collectAsStateWithLifecycle()
    val checkingKeyIds by viewModel.checkingKeyIds.collectAsStateWithLifecycle()
    val updateUiState by viewModel.updateUiState.collectAsStateWithLifecycle()
    val cachedQuestionCount by viewModel.cachedQuestionCount.collectAsStateWithLifecycle()
    val apiUsageSnapshot by viewModel.apiUsageSnapshot.collectAsStateWithLifecycle()
    val isInternetConnected by viewModel.isInternetConnected.collectAsStateWithLifecycle()

    val accessibilityConnected by AccessibilityServiceState.isConnected.collectAsStateWithLifecycle()
    var hasOverlayPermission by remember { mutableStateOf(Settings.canDrawOverlays(context)) }
    var hasNotificationPermission by remember { mutableStateOf(checkNotificationPermission(context)) }
    var hasAccessibilityPermission by remember {
        mutableStateOf(
            accessibilityConnected || AccessibilityServiceState.isEnabledInSettings(context)
        )
    }

    LaunchedEffect(accessibilityConnected) {
        hasAccessibilityPermission = accessibilityConnected ||
            AccessibilityServiceState.isEnabledInSettings(context)
    }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_START -> viewModel.setAppInForeground(true)
                Lifecycle.Event.ON_STOP -> viewModel.setAppInForeground(false)
                Lifecycle.Event.ON_RESUME -> {
                    viewModel.refreshConnectivity()
                    viewModel.onAppResumed()
                    hasOverlayPermission = Settings.canDrawOverlays(context)
                    hasNotificationPermission = checkNotificationPermission(context)
                    hasAccessibilityPermission = AccessibilityServiceState.isConnected.value ||
                        AccessibilityServiceState.isEnabledInSettings(context)
                }
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            viewModel.setAppInForeground(false)
            lifecycleOwner.lifecycle.removeObserver(observer)
        }
    }

    val mediaProjectionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK && result.data != null) {
            val serviceIntent = ScreenCaptureService.startCaptureIntent(
                context = context,
                resultCode = result.resultCode,
                data = result.data!!
            )
            ContextCompat.startForegroundService(context, serviceIntent)
        } else {
            viewModel.onPermissionDenied()
        }
    }

    val notificationLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { granted ->
        hasNotificationPermission = granted || Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU
    }

    fun launchScreenCaptureFlow() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && !hasNotificationPermission) {
            notificationLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
        viewModel.onPermissionRequestStarted()
        val mgr = context.getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        mediaProjectionLauncher.launch(mgr.createScreenCaptureIntent())
    }

    fun openOverlayPermissionSettings() {
        val intent = Intent(
            Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
            Uri.parse("package:${context.packageName}")
        )
        runCatching { context.startActivity(intent) }
    }

    fun openAppInfoSettings() {
        Toast.makeText(
            context,
            "Tap ⋮ (top right) -> Allow restricted settings, and set Battery to Unrestricted.",
            Toast.LENGTH_LONG
        ).show()
        val intent = Intent(
            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
            Uri.parse("package:${context.packageName}")
        )
        runCatching { context.startActivity(intent) }
    }

    fun openAccessibilitySettings() {
        val toastText = if (AccessibilityServiceState.isEnabledInSettings(context) &&
            !AccessibilityServiceState.isConnected.value
        ) {
            "QuizPilot Auto-Select is enabled in Settings but disconnected. Toggle it OFF then ON, or Allow restricted settings in App Info."
        } else {
            "Turn on \"QuizPilot Auto-Select\". If blocked on Android 13+, open App Info -> ⋮ -> Allow restricted settings."
        }
        Toast.makeText(context, toastText, Toast.LENGTH_LONG).show()
        val intent = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
        runCatching { context.startActivity(intent) }
    }

    fun navigateTopLevel(route: String) {
        navController.navigate(route) {
            popUpTo(navController.graph.findStartDestination().id) {
                saveState = true
            }
            launchSingleTop = true
            restoreState = true
        }
    }

    fun copyToClipboard(text: String) {
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("QuizPilot Answer", text))
        if (settings.hapticFeedbackEnabled) {
            view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
        }
        Toast.makeText(context, context.getString(R.string.result_copied), Toast.LENGTH_SHORT).show()
    }

    LaunchedEffect(openScannerFromIntent) {
        if (openScannerFromIntent) {
            navigateTopLevel(Routes.SCANNER)
            onIntentConsumed()
        }
    }

    val navBackStackEntry by navController.currentBackStackEntryAsState()
    val currentRoute = navBackStackEntry?.destination?.route ?: Routes.HOME

    BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
        val useRail = maxWidth >= 600.dp

        Scaffold(
            modifier = Modifier.fillMaxSize(),
            containerColor = MaterialTheme.colorScheme.background,
            contentWindowInsets = WindowInsets.safeDrawing,
            topBar = {
                TopModeToggleBar(
                    offlineOnlyMode = settings.offlineOnlyMode,
                    isInternetConnected = isInternetConnected,
                    onToggleOnlineMode = { isOnline ->
                        viewModel.setOfflineOnlyMode(!isOnline)
                    }
                )
            },
            bottomBar = {
                if (!useRail) {
                    NavigationBar(
                        containerColor = MaterialTheme.colorScheme.surface,
                        windowInsets = WindowInsets.navigationBars
                    ) {
                        Destinations.forEach { dest ->
                            val selected = currentRoute == dest.route
                            NavigationBarItem(
                                selected = selected,
                                onClick = { navigateTopLevel(dest.route) },
                                icon = {
                                    when (val iconSrc = dest.icon) {
                                        is NavIconSource.Vector -> Icon(
                                            imageVector = if (selected) iconSrc.selected else iconSrc.unselected,
                                            contentDescription = stringResource(dest.labelRes)
                                        )
                                        is NavIconSource.Drawable -> Icon(
                                            painter = painterResource(id = iconSrc.resId),
                                            contentDescription = stringResource(dest.labelRes)
                                        )
                                    }
                                },
                                label = { Text(stringResource(dest.labelRes)) },
                                modifier = Modifier.testTag(dest.testTag)
                            )
                        }
                    }
                }
            }
        ) { innerPadding ->
            Row(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding)
            ) {
                if (useRail) {
                    NavigationRail(
                        containerColor = MaterialTheme.colorScheme.surface
                    ) {
                        Destinations.forEach { dest ->
                            val selected = currentRoute == dest.route
                            NavigationRailItem(
                                selected = selected,
                                onClick = { navigateTopLevel(dest.route) },
                                icon = {
                                    when (val iconSrc = dest.icon) {
                                        is NavIconSource.Vector -> Icon(
                                            imageVector = if (selected) iconSrc.selected else iconSrc.unselected,
                                            contentDescription = stringResource(dest.labelRes)
                                        )
                                        is NavIconSource.Drawable -> Icon(
                                            painter = painterResource(id = iconSrc.resId),
                                            contentDescription = stringResource(dest.labelRes)
                                        )
                                    }
                                },
                                label = { Text(stringResource(dest.labelRes)) },
                                modifier = Modifier.testTag(dest.testTag)
                            )
                        }
                    }
                }

                NavHost(
                    navController = navController,
                    startDestination = Routes.HOME,
                    modifier = Modifier.weight(1f)
                ) {
                    composable(Routes.HOME) {
                        HomeScreen(
                            scannerSnapshot = scannerSnapshot,
                            settings = settings,
                            recentHistory = historyEntries,
                            activeSolution = activeSolution,
                            onScanScreenClick = {
                                navigateTopLevel(Routes.SCANNER)
                                if (!scannerSnapshot.isCaptureActive) {
                                    launchScreenCaptureFlow()
                                }
                            },
                            onEnterProblemClick = { navigateTopLevel(Routes.SCANNER) },
                            onViewAllHistoryClick = { navigateTopLevel(Routes.HISTORY) },
                            onHistoryItemClick = { entry ->
                                viewModel.selectHistoryEntry(entry)
                                navigateTopLevel(Routes.SCANNER)
                            },
                            onCycleScanInterval = {
                                val next = when (settings.scanIntervalSeconds) {
                                    2 -> 5
                                    5 -> 10
                                    10 -> 15
                                    15 -> 30
                                    else -> 2
                                }
                                viewModel.setScanIntervalSeconds(next)
                            },
                            onToggleOverlay = {
                                viewModel.setOverlayEnabled(!settings.overlayEnabled)
                            },
                            onToggleTheme = {
                                val nextTheme = if (settings.themeMode == ThemeMode.DARK) {
                                    ThemeMode.LIGHT
                                } else {
                                    ThemeMode.DARK
                                }
                                viewModel.setThemeMode(nextTheme)
                            },
                            onOpenSettings = { navigateTopLevel(Routes.SETTINGS) }
                        )
                    }

                    composable(Routes.SCANNER) {
                        ScannerScreen(
                            scannerSnapshot = scannerSnapshot,
                            manualInput = manualInput,
                            manualError = manualError,
                            manualFailure = manualFailure,
                            activeSolution = activeSolution,
                            hasOverlayPermission = hasOverlayPermission,
                            hasNotificationPermission = hasNotificationPermission,
                            hasAccessibilityPermission = hasAccessibilityPermission,
                            autoSelectEnabled = settings.autoSelectAnswerEnabled,
                            scanIntervalSeconds = settings.scanIntervalSeconds,
                            selectedSubject = settings.selectedSubject,
                            offlineOnlyMode = settings.offlineOnlyMode,
                            isSolving = isSolving,
                            onSelectSubject = viewModel::setSelectedSubject,
                            onStartScanning = { launchScreenCaptureFlow() },
                            onPauseResume = {
                                context.startService(
                                    ScreenCaptureService.controlIntent(
                                        context,
                                        ScreenCaptureService.ACTION_TOGGLE_PAUSE
                                    )
                                )
                            },
                            onStopScanning = {
                                context.startService(
                                    ScreenCaptureService.controlIntent(
                                        context,
                                        ScreenCaptureService.ACTION_STOP
                                    )
                                )
                            },
                            onScanNow = {
                                context.startService(
                                    ScreenCaptureService.controlIntent(
                                        context,
                                        ScreenCaptureService.ACTION_SCAN_NOW
                                    )
                                )
                            },
                            onRequestOverlayPermission = { openOverlayPermissionSettings() },
                            onRequestNotificationPermission = {
                                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                                    notificationLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                                }
                            },
                            onRequestAccessibilityPermission = { openAccessibilitySettings() },
                            onOpenAppInfoForRestrictedSettings = { openAppInfoSettings() },
                            onManualInputChange = viewModel::updateManualInput,
                            onAppendToken = viewModel::appendToken,
                            onSolveManual = {
                                if (settings.hapticFeedbackEnabled) {
                                    view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                                }
                                viewModel.solveManualExpression()
                            },
                            onForceFreshRetry = viewModel::forceFreshReEvaluate,
                            onSelectAmbiguousCandidate = viewModel::selectAmbiguousCandidate,
                            onSwitchToOnlineMode = { viewModel.setOfflineOnlyMode(false) },
                            onOpenSettings = { navigateTopLevel(Routes.SETTINGS) },
                            onAutoSelectChange = viewModel::setAutoSelectAnswerEnabled,
                            onCopyAnswer = ::copyToClipboard,
                            onCorrectOcrExpression = viewModel::correctOcrAndSolve
                        )
                    }

                    composable(Routes.HISTORY) {
                        HistoryScreen(
                            entries = historyEntries,
                            searchQuery = searchQuery,
                            onSearchQueryChange = viewModel::updateSearchQuery,
                            onSelectEntry = { entry ->
                                viewModel.selectHistoryEntry(entry)
                                navigateTopLevel(Routes.SCANNER)
                            },
                            onCopyAnswer = ::copyToClipboard,
                            onDeleteEntry = viewModel::deleteHistoryEntry,
                            onClearAll = viewModel::clearAllHistory
                        )
                    }

                    composable(Routes.SETTINGS) {
                        SettingsScreen(
                            settings = settings,
                            scannerSnapshot = scannerSnapshot,
                            hasOverlayPermission = hasOverlayPermission,
                            hasAccessibilityPermission = hasAccessibilityPermission,
                            isCaptureActive = scannerSnapshot.isCaptureActive,
                            isOverlayVisible = scannerSnapshot.isOverlayVisible,
                            providerStates = providerStates,
                            testingProvider = testingProvider,
                            healthProgress = healthProgress,
                            checkingKeyIds = checkingKeyIds,
                            cachedQuestionCount = cachedQuestionCount,
                            apiUsageSnapshot = apiUsageSnapshot,
                            onResetApiUsageStats = {
                                viewModel.resetApiUsageStats()
                                Toast.makeText(context, "API usage stats reset", Toast.LENGTH_SHORT).show()
                            },
                            onThemeModeChange = viewModel::setThemeMode,
                            onScanIntervalChange = viewModel::setScanIntervalSeconds,
                            onOverlayEnabledChange = viewModel::setOverlayEnabled,
                            onCoordinateDiagnosticsChange = viewModel::setCoordinateDiagnosticsEnabled,
                            onRequestOverlayPermission = { openOverlayPermissionSettings() },
                            onToggleOverlayVisibilityNow = {
                                val action = if (scannerSnapshot.isOverlayVisible) {
                                    ScreenCaptureService.ACTION_HIDE_OVERLAY
                                } else {
                                    ScreenCaptureService.ACTION_SHOW_OVERLAY
                                }
                                context.startService(ScreenCaptureService.controlIntent(context, action))
                            },
                            onAutoSelectChange = viewModel::setAutoSelectAnswerEnabled,
                            onAutoCalculateFromStartChange = viewModel::setAutoCalculateFromStart,
                            onAutoDismissPopupChange = viewModel::setAutoDismissPopupAfterSelection,
                            onOfflineOnlyChange = viewModel::setOfflineOnlyMode,
                            onAngleUnitDegreesChange = viewModel::setAngleUnitDegrees,
                            onCacheExpiryChange = viewModel::setCacheExpiryHours,
                            onClearCacheClick = {
                                viewModel.clearQuestionCache()
                                Toast.makeText(context, "Question cache cleared", Toast.LENGTH_SHORT).show()
                            },
                            onToggleProvider = viewModel::setProviderEnabled,
                            onSaveProviderKey = { provider, key ->
                                viewModel.saveProviderKey(provider, key)
                                Toast.makeText(context, "${provider.displayName} key encrypted in Keystore", Toast.LENGTH_SHORT).show()
                            },
                            onRemoveProviderKey = viewModel::removeProviderKey,
                            onSelectProviderModel = viewModel::setProviderModel,
                            onMoveProviderPriority = viewModel::moveProviderPriority,
                            onTestProviderConnection = viewModel::testProviderConnection,
                            onRefreshOpenRouterCatalog = viewModel::refreshOpenRouterFreeModels,
                            onApiSettingsOpened = viewModel::onApiSettingsOpened,
                            onCheckAllKeys = { viewModel.checkAllApiKeys(forceModelRefresh = false) },
                            onAddApiKey = { provider, label, key, preferred ->
                                viewModel.addApiKey(provider, label, key, preferred)
                                Toast.makeText(context, "${provider.displayName} key encrypted in Keystore", Toast.LENGTH_SHORT).show()
                            },
                            onUpdateApiKey = { keyId, label, rawKey ->
                                viewModel.updateApiKey(keyId, label = label, rawKey = rawKey)
                            },
                            onRemoveApiKeyById = viewModel::removeApiKeyById,
                            onSetPreferredApiKey = viewModel::setPreferredApiKey,
                            onSelectKeyModel = viewModel::setKeyModel,
                            onCheckSingleKey = viewModel::checkSingleApiKey,
                            onRefreshKeyModels = viewModel::refreshKeyModels,
                            onTestKeyModel = viewModel::testKeyModel,
                            onAutoFallbackChange = viewModel::setAutoFallbackEnabled,
                            onFreeOnlyChange = viewModel::setFreeOnlyMode,
                            onPreferredProviderChange = viewModel::setPreferredProvider,
                            updateUiState = updateUiState,
                            onCheckForUpdates = viewModel::checkForUpdatesManual,
                            onAutoUpdateCheckChange = viewModel::setAutoUpdateCheckEnabled,
                            onDownloadUpdate = viewModel::downloadAvailableUpdate,
                            onCancelUpdateDownload = viewModel::cancelUpdateDownload,
                            onInstallVerifiedApk = { path -> viewModel.installVerifiedUpdate(path) },
                            onRequestInstallPermission = {
                                viewModel.getInstallPermissionIntent()?.let { intent ->
                                    runCatching { context.startActivity(intent) }
                                }
                            },
                            onRequestAccessibilityPermission = { openAccessibilitySettings() },
                            onOpenAppInfoForRestrictedSettings = { openAppInfoSettings() },
                            onHapticsChange = viewModel::setHapticFeedbackEnabled,
                            onSaveHistoryChange = viewModel::setSaveHistoryEnabled,
                            onClearHistoryClick = {
                                viewModel.clearAllHistory()
                                Toast.makeText(context, "History cleared", Toast.LENGTH_SHORT).show()
                            }
                        )
                    }
                }
            }

            val pendingRelease = updateUiState.availableRelease
            if (updateUiState.showUpdateDialog && pendingRelease != null) {
                UpdateAvailableDialog(
                    installedDisplayName = updateUiState.installedDisplayName,
                    installedVersionCode = updateUiState.installedVersionCode,
                    release = pendingRelease,
                    onDownloadUpdate = viewModel::downloadAvailableUpdate,
                    onLater = viewModel::dismissUpdateDialogForLater
                )
            }
        }
    }
}

@Composable
private fun TopModeToggleBar(
    offlineOnlyMode: Boolean,
    isInternetConnected: Boolean,
    onToggleOnlineMode: (Boolean) -> Unit
) {
    val isOnline = !offlineOnlyMode
    val statusText = when {
        offlineOnlyMode -> stringResource(R.string.top_mode_offline)
        isInternetConnected -> stringResource(R.string.top_mode_online_connected)
        else -> stringResource(R.string.top_mode_online_no_net)
    }
    val badgeBg = when {
        offlineOnlyMode -> MaterialTheme.colorScheme.secondaryContainer
        isInternetConnected -> MaterialTheme.colorScheme.tertiaryContainer
        else -> MaterialTheme.colorScheme.errorContainer
    }
    val badgeTextColor = when {
        offlineOnlyMode -> MaterialTheme.colorScheme.onSecondaryContainer
        isInternetConnected -> MaterialTheme.colorScheme.onTertiaryContainer
        else -> MaterialTheme.colorScheme.onErrorContainer
    }

    Surface(
        color = MaterialTheme.colorScheme.surface,
        modifier = Modifier.fillMaxWidth()
    ) {
        androidx.compose.foundation.layout.Column {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .statusBarsPadding()
                    .padding(horizontal = 16.dp, vertical = 8.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Surface(
                    shape = RoundedCornerShape(999.dp),
                    color = badgeBg,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.5f)),
                    modifier = Modifier.testTag("top_mode_status_chip")
                ) {
                    Text(
                        text = statusText,
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = badgeTextColor,
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp)
                    )
                }

                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = if (isOnline) "Online" else "Offline",
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Switch(
                        checked = isOnline,
                        onCheckedChange = onToggleOnlineMode,
                        modifier = Modifier.testTag("top_mode_toggle_switch")
                    )
                }
            }
            HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.5f))
        }
    }
}

private fun checkNotificationPermission(context: Context): Boolean {
    return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.POST_NOTIFICATIONS
        ) == PackageManager.PERMISSION_GRANTED
    } else {
        true
    }
}
