package com.example.updater

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import com.example.BuildConfig
import com.example.knowledge.HttpClientGateway
import com.example.knowledge.NetworkConnectivityMonitor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

sealed interface ReleaseLookupOutcome {
    data class Available(val release: NumberedUpdateRelease) : ReleaseLookupOutcome
    data class NotPublished(val reason: String) : ReleaseLookupOutcome
    data class InvalidRelease(val reason: String) : ReleaseLookupOutcome
}

/**
 * Coordinates QuizPilot's sequential numbered release updater using public GitHub Releases
 * (`quizpilot-0`, `quizpilot-1`, `quizpilot-2`, ...).
 *
 * Design guarantees:
 * - Public GitHub Releases API only — zero PATs, zero API keys, zero GitHub secrets.
 * - Never claims an update from source commits alone; requires a published non-draft release
 *   containing a valid `.zip` with exactly ONE `.apk`.
 * - Prevents duplicate simultaneous update checks or downloads via [operationInFlight].
 * - Verifies ZIP/APK structure, Zip Slip safety, package ID, strictly higher `versionCode`,
 *   official Android PackageManager signing certificate compatibility (with rotation lineage),
 *   and optional published SHA-256 checksums.
 * - Uses Android's official APK installer + FileProvider (never silent install, never raw ZIP).
 * - Preserves diagnostics on failure; cleans updater temporary files ONLY after next-launch
 *   confirmation that the new version is running and user data/settings/DB are intact.
 */
class AppUpdateManager(
    private val context: Context,
    private val store: UpdateStateStore = UpdateStateStore(context),
    private val inspector: ApkArchiveInspector = AndroidApkArchiveInspector(context),
    private val installedVersionCode: Int = BuildConfig.VERSION_CODE,
    private val installedVersionName: String = BuildConfig.VERSION_NAME,
    private val installedReleaseNumber: Int = BuildConfig.RELEASE_NUMBER
) {

    private val _uiState = MutableStateFlow(
        UpdateUiState(
            installedReleaseNumber = installedReleaseNumber,
            installedDisplayName = UpdateConfig.displayNameForRelease(installedReleaseNumber),
            installedVersionName = installedVersionName,
            installedVersionCode = installedVersionCode,
            autoCheckEnabled = store.autoCheckEnabled,
            lastCheckAtMillis = store.lastCheckAtMillis,
            postUpdateStatus = store.postUpdateStatus,
            postUpdateMessage = store.postUpdateMessage,
            lastCleanupSummary = store.lastCleanupSummary,
            hasInstallPermission = canRequestPackageInstalls(),
            installedCertSha256 = ApkVerifier.formatCertsForDisplay(
                runCatching { inspector.getInstalledSigningCertSha256Set() }.getOrDefault(emptySet())
            )
        )
    )
    val uiState: StateFlow<UpdateUiState> = _uiState.asStateFlow()

    private val operationInFlight = AtomicBoolean(false)
    private val downloadCancelled = AtomicBoolean(false)
    private var lastManualAttemptMs: Long = 0L
    private var deferredDialogRelease: NumberedUpdateRelease? = null

    fun setAutoCheckEnabled(enabled: Boolean) {
        store.autoCheckEnabled = enabled
        _uiState.value = _uiState.value.copy(autoCheckEnabled = enabled)
    }

    fun refreshInstallPermissionState() {
        val granted = canRequestPackageInstalls()
        val cur = _uiState.value
        val nextDl = if (granted && cur.downloadState is UpdateDownloadState.PermissionRequired) {
            UpdateDownloadState.ReadyToInstall(
                apkPath = cur.downloadState.apkPath,
                displayTitle = cur.availableDisplayName.ifBlank {
                    UpdateConfig.displayNameForRelease(installedReleaseNumber + 1)
                }
            )
        } else {
            cur.downloadState
        }
        _uiState.value = cur.copy(
            hasInstallPermission = granted,
            downloadState = nextDl,
            installationStatus = if (granted && cur.downloadState is UpdateDownloadState.PermissionRequired) {
                "Install permission granted — tap Install Update."
            } else {
                cur.installationStatus
            }
        )
    }

    /**
     * Called when host Activity resumes (e.g. after returning from Permission Settings or the
     * Android Package Installer). Detects cancelled installations cleanly while preserving
     * diagnostic context and already-verified APK files for retry.
     */
    fun onHostResumed() {
        refreshInstallPermissionState()
        if (store.pendingInstallLaunched && _uiState.value.buildStatus == UpdateBuildStatus.INSTALLING) {
            store.pendingInstallLaunched = false
            val reason = "Installation was cancelled or did not complete."
            _uiState.value = _uiState.value.copy(
                buildStatus = UpdateBuildStatus.UPDATE_FAILED,
                statusDetail = "$reason Your verified APK is kept so you can retry installation.",
                installationStatus = reason,
                downloadState = UpdateDownloadState.Failed(reason, isInterrupted = false)
            )
        }
    }

    fun dismissUpdateDialogForLater() {
        val rel = _uiState.value.availableRelease ?: deferredDialogRelease
        if (rel != null) {
            store.dismissedReleaseNumber = rel.releaseNumber
        }
        deferredDialogRelease = null
        _uiState.value = _uiState.value.copy(showUpdateDialog = false)
    }

    fun onActiveSolvingStateChanged(isSolving: Boolean) {
        if (!isSolving && deferredDialogRelease != null) {
            val rel = deferredDialogRelease
            deferredDialogRelease = null
            _uiState.value = _uiState.value.copy(
                availableRelease = rel,
                availableReleaseNumber = rel?.releaseNumber,
                availableDisplayName = rel?.displayTitle.orEmpty(),
                showUpdateDialog = true
            )
        }
    }

    fun runPostUpdateVerification(healthChecks: PostUpdateHealthChecks) {
        val hadPending = store.pendingTargetReleaseNumber >= 0 || store.pendingTargetVersionCode > 0 ||
            (store.lastVerifiedVersionCode > 0 && installedVersionCode != store.lastVerifiedVersionCode) ||
            (store.lastVerifiedReleaseNumber >= 0 && installedReleaseNumber != store.lastVerifiedReleaseNumber)

        if (hadPending) {
            _uiState.value = _uiState.value.copy(
                buildStatus = UpdateBuildStatus.VERIFYING_INSTALLATION,
                statusDetail = "Verifying newly installed ${UpdateConfig.displayNameForRelease(installedReleaseNumber)}...",
                installationStatus = "Verifying installed version..."
            )
        }

        val outcome = PostUpdateVerifier.verifyAndCleanupIfHealthy(
            filesDir = context.filesDir,
            store = store,
            installedReleaseNumber = installedReleaseNumber,
            installedVersionCode = installedVersionCode,
            healthChecks = healthChecks
        )

        if (hadPending) {
            when (outcome.status) {
                PostUpdateVerificationStatus.PASSED -> {
                    _uiState.value = _uiState.value.copy(
                        buildStatus = UpdateBuildStatus.CLEANING_UP,
                        statusDetail = "Cleaning up temporary updater files..."
                    )
                    _uiState.value = _uiState.value.copy(
                        buildStatus = UpdateBuildStatus.UPDATE_COMPLETE,
                        statusDetail = "${UpdateConfig.displayNameForRelease(installedReleaseNumber)} update complete.",
                        installationStatus = "Update installed and verified",
                        postUpdateStatus = outcome.status,
                        postUpdateMessage = outcome.message,
                        lastCleanupSummary = outcome.cleanupSummary
                    )
                }
                PostUpdateVerificationStatus.FAILED -> {
                    _uiState.value = _uiState.value.copy(
                        buildStatus = UpdateBuildStatus.UPDATE_FAILED,
                        statusDetail = outcome.message,
                        installationStatus = "Post-update verification failed",
                        verificationFailureReason = outcome.message,
                        postUpdateStatus = outcome.status,
                        postUpdateMessage = outcome.message,
                        lastCleanupSummary = outcome.cleanupSummary
                    )
                }
                PostUpdateVerificationStatus.NONE -> {
                    _uiState.value = _uiState.value.copy(
                        postUpdateStatus = outcome.status,
                        postUpdateMessage = outcome.message,
                        lastCleanupSummary = outcome.cleanupSummary
                    )
                }
            }
        } else {
            _uiState.value = _uiState.value.copy(
                postUpdateStatus = outcome.status,
                postUpdateMessage = outcome.message,
                lastCleanupSummary = outcome.cleanupSummary
            )
        }
    }

    /**
     * Checks GitHub's public Releases API for the sequential next numbered release
     * (`quizpilot-{installedReleaseNumber + 1}`).
     */
    suspend fun checkForUpdates(
        manual: Boolean,
        offlineOnlyMode: Boolean,
        isActivelySolving: Boolean = false,
        nowMillis: Long = System.currentTimeMillis()
    ): UpdateUiState = withContext(Dispatchers.IO) {
        val nextReleaseNum = installedReleaseNumber + 1
        val nextDisplayName = UpdateConfig.displayNameForRelease(nextReleaseNum)

        if (offlineOnlyMode) {
            val next = _uiState.value.copy(
                isChecking = false,
                hasCheckedAtLeastOnce = true,
                buildStatus = UpdateBuildStatus.UPDATE_FAILED,
                statusDetail = "Offline mode active. Switch to Online mode to check for updates."
            )
            _uiState.value = next
            return@withContext next
        }

        if (!manual) {
            if (!store.autoCheckEnabled) return@withContext _uiState.value
            val elapsed = nowMillis - store.lastCheckAtMillis
            if (store.lastCheckAtMillis > 0L && elapsed < UpdateConfig.AUTO_CHECK_COOLDOWN_MS) {
                return@withContext _uiState.value
            }
        } else {
            if (nowMillis - lastManualAttemptMs < UpdateConfig.MANUAL_DEBOUNCE_MS && _uiState.value.isOperationInFlight) {
                return@withContext _uiState.value
            }
            lastManualAttemptMs = nowMillis
        }

        if (!operationInFlight.compareAndSet(false, true)) {
            return@withContext _uiState.value
        }

        try {
            if (!NetworkConnectivityMonitor.isConnected(context)) {
                val next = _uiState.value.copy(
                    isChecking = false,
                    isOperationInFlight = false,
                    hasCheckedAtLeastOnce = true,
                    buildStatus = UpdateBuildStatus.UPDATE_FAILED,
                    statusDetail = "No internet connection. Cannot check GitHub Releases right now."
                )
                _uiState.value = next
                return@withContext next
            }

            _uiState.value = _uiState.value.copy(
                isChecking = true,
                isOperationInFlight = true,
                hasCheckedAtLeastOnce = true,
                buildStatus = UpdateBuildStatus.CHECKING,
                statusDetail = "Checking GitHub for $nextDisplayName..."
            )

            val apiUrl = UpdateConfig.releaseApiUrlFor(nextReleaseNum)
            if (!SourceChangeFilter.isTrustedHttpsUrl(apiUrl)) {
                val failState = _uiState.value.copy(
                    isChecking = false,
                    isOperationInFlight = false,
                    buildStatus = UpdateBuildStatus.UPDATE_FAILED,
                    statusDetail = "Untrusted release API host."
                )
                _uiState.value = failState
                return@withContext failState
            }

            val resp = HttpClientGateway.get(
                url = apiUrl,
                headers = mapOf("Accept" to "application/vnd.github+json"),
                connectTimeoutMs = 5000,
                readTimeoutMs = 7000
            )

            store.lastCheckAtMillis = nowMillis

            when {
                resp.statusCode == 404 -> {
                    val upToDate = _uiState.value.copy(
                        isChecking = false,
                        isOperationInFlight = false,
                        lastCheckAtMillis = nowMillis,
                        availableReleaseNumber = null,
                        availableDisplayName = "",
                        availableRelease = null,
                        availableVersionCode = null,
                        showUpdateDialog = false,
                        buildStatus = UpdateBuildStatus.UP_TO_DATE,
                        statusDetail = "You are using the latest version.",
                        checksumVerificationStatus = "Not checked",
                        verificationFailureReason = ""
                    )
                    _uiState.value = upToDate
                    return@withContext upToDate
                }
                resp.statusCode == 403 || resp.statusCode == 429 -> {
                    val rateLimited = _uiState.value.copy(
                        isChecking = false,
                        isOperationInFlight = false,
                        lastCheckAtMillis = nowMillis,
                        buildStatus = UpdateBuildStatus.UPDATE_FAILED,
                        statusDetail = "GitHub rate limit reached (HTTP ${resp.statusCode}). Please wait a few minutes and try again."
                    )
                    _uiState.value = rateLimited
                    return@withContext rateLimited
                }
                resp.statusCode == 0 -> {
                    val netErr = _uiState.value.copy(
                        isChecking = false,
                        isOperationInFlight = false,
                        buildStatus = UpdateBuildStatus.UPDATE_FAILED,
                        statusDetail = resp.errorMessage?.takeIf { it.isNotBlank() }
                            ?: "Could not reach GitHub Releases. Check your internet connection."
                    )
                    _uiState.value = netErr
                    return@withContext netErr
                }
                resp.statusCode !in 200..299 -> {
                    val httpErr = _uiState.value.copy(
                        isChecking = false,
                        isOperationInFlight = false,
                        lastCheckAtMillis = nowMillis,
                        buildStatus = UpdateBuildStatus.UPDATE_FAILED,
                        statusDetail = "GitHub Releases returned HTTP ${resp.statusCode}."
                    )
                    _uiState.value = httpErr
                    return@withContext httpErr
                }
            }

            when (val parsed = parsePublicReleaseJson(resp.body, nextReleaseNum)) {
                is ReleaseLookupOutcome.NotPublished -> {
                    val upToDate = _uiState.value.copy(
                        isChecking = false,
                        isOperationInFlight = false,
                        lastCheckAtMillis = nowMillis,
                        availableReleaseNumber = null,
                        availableDisplayName = "",
                        availableRelease = null,
                        availableVersionCode = null,
                        showUpdateDialog = false,
                        buildStatus = UpdateBuildStatus.UP_TO_DATE,
                        statusDetail = "You are using the latest version."
                    )
                    _uiState.value = upToDate
                    upToDate
                }
                is ReleaseLookupOutcome.InvalidRelease -> {
                    val failed = _uiState.value.copy(
                        isChecking = false,
                        isOperationInFlight = false,
                        lastCheckAtMillis = nowMillis,
                        availableRelease = null,
                        showUpdateDialog = false,
                        buildStatus = UpdateBuildStatus.UPDATE_FAILED,
                        statusDetail = parsed.reason,
                        verificationFailureReason = parsed.reason
                    )
                    _uiState.value = failed
                    failed
                }
                is ReleaseLookupOutcome.Available -> {
                    val rel = parsed.release
                    if (rel.releaseNumber <= installedReleaseNumber) {
                        val upToDate = _uiState.value.copy(
                            isChecking = false,
                            isOperationInFlight = false,
                            lastCheckAtMillis = nowMillis,
                            availableRelease = null,
                            showUpdateDialog = false,
                            buildStatus = UpdateBuildStatus.UP_TO_DATE,
                            statusDetail = "You are using the latest version."
                        )
                        _uiState.value = upToDate
                        return@withContext upToDate
                    }
                    if (rel.expectedVersionCode > 0 && rel.expectedVersionCode <= installedVersionCode) {
                        val olderErr = _uiState.value.copy(
                            isChecking = false,
                            isOperationInFlight = false,
                            lastCheckAtMillis = nowMillis,
                            availableRelease = null,
                            showUpdateDialog = false,
                            buildStatus = UpdateBuildStatus.UPDATE_FAILED,
                            statusDetail = "${rel.displayTitle} declares versionCode ${rel.expectedVersionCode}, which is not newer than installed $installedVersionCode."
                        )
                        _uiState.value = olderErr
                        return@withContext olderErr
                    }

                    store.saveCachedRelease(rel)
                    val dismissedForRelease = !manual && store.dismissedReleaseNumber == rel.releaseNumber
                    val shouldShowDialog = !dismissedForRelease
                    val showNow = shouldShowDialog && !isActivelySolving
                    if (shouldShowDialog && isActivelySolving) {
                        deferredDialogRelease = rel
                    }

                    val hasChecksum = rel.publishedZipSha256.isNotBlank() || rel.publishedApkSha256.isNotBlank()
                    val availState = _uiState.value.copy(
                        isChecking = false,
                        isOperationInFlight = false,
                        lastCheckAtMillis = nowMillis,
                        availableReleaseNumber = rel.releaseNumber,
                        availableDisplayName = rel.displayTitle,
                        availableRelease = rel,
                        availableVersionCode = rel.expectedVersionCode.takeIf { it > 0 },
                        showUpdateDialog = showNow,
                        hasInstallPermission = canRequestPackageInstalls(),
                        buildStatus = UpdateBuildStatus.UPDATE_AVAILABLE,
                        statusDetail = "${rel.displayTitle} is available. Would you like to update?",
                        extractionStatus = "Pending ZIP download",
                        verificationStatus = "Pending download",
                        installationStatus = "Waiting for user approval",
                        checksumVerificationStatus = if (hasChecksum) {
                            "Checksum published (will verify on download)"
                        } else {
                            "No checksum published (signing cert verification enforced)"
                        },
                        signingVerificationStatus = "Will verify against installed app certificate",
                        verificationFailureReason = ""
                    )
                    _uiState.value = availState
                    availState
                }
            }
        } finally {
            operationInFlight.set(false)
            if (_uiState.value.isOperationInFlight || _uiState.value.isChecking) {
                _uiState.value = _uiState.value.copy(isChecking = false, isOperationInFlight = false)
            }
        }
    }

    fun cancelDownload() {
        downloadCancelled.set(true)
        val hasRel = _uiState.value.availableRelease != null
        _uiState.value = _uiState.value.copy(
            isOperationInFlight = false,
            buildStatus = if (hasRel) UpdateBuildStatus.UPDATE_AVAILABLE else UpdateBuildStatus.UPDATE_FAILED,
            statusDetail = "Download cancelled.",
            downloadState = UpdateDownloadState.Cancelled
        )
    }

    /**
     * Full end-to-end update pipeline:
     * 1. Prevent duplicate simultaneous downloads via [operationInFlight].
     * 2. Download single-APK ZIP archive with progress into `filesDir/updates/`.
     * 3. Verify ZIP archive validity + optional published ZIP SHA-256.
     * 4. Extract safely (Zip Slip guard + exact 1 APK count enforcement).
     * 5. Verify APK structure, package ID, newer `versionCode`, installed signing certificate
     *    compatibility (with rotation lineage), and optional published APK SHA-256.
     * 6. Surface `INSTALL_READY` ("Update ready to install") or `UPDATE_FAILED` with exact reason.
     */
    suspend fun downloadAndVerifyUpdate(release: NumberedUpdateRelease): UpdateDownloadState = withContext(Dispatchers.IO) {
        if (!SourceChangeFilter.isTrustedHttpsUrl(release.zipDownloadUrl)) {
            val fail = UpdateDownloadState.Failed("Blocked: release download URL is not a trusted HTTPS GitHub URL.")
            _uiState.value = _uiState.value.copy(
                buildStatus = UpdateBuildStatus.UPDATE_FAILED,
                statusDetail = fail.reason,
                downloadState = fail,
                verificationFailureReason = fail.reason
            )
            return@withContext fail
        }

        if (!operationInFlight.compareAndSet(false, true)) {
            return@withContext _uiState.value.downloadState
        }

        try {
            downloadCancelled.set(false)
            store.pendingInstallLaunched = false
            _uiState.value = _uiState.value.copy(
                showUpdateDialog = false,
                isOperationInFlight = true,
                buildStatus = UpdateBuildStatus.DOWNLOADING,
                statusDetail = "Downloading ${release.displayTitle} (${release.zipAssetName})...",
                extractionStatus = "Waiting for download",
                verificationStatus = "Waiting for extraction",
                installationStatus = "Pending verification",
                verificationFailureReason = "",
                downloadState = UpdateDownloadState.Downloading(0L, release.zipSizeBytes, 0f)
            )

            val dlOutcome = UpdateDownloader.downloadArtifact(
                url = release.zipDownloadUrl,
                filesDir = context.filesDir,
                isZipArchive = true,
                cancelled = downloadCancelled,
                onProgress = { done, total ->
                    val resolvedTotal = if (total > 0L) total else release.zipSizeBytes
                    val frac = if (resolvedTotal > 0L) (done.toFloat() / resolvedTotal.toFloat()).coerceIn(0f, 1f) else 0f
                    _uiState.value = _uiState.value.copy(
                        downloadState = UpdateDownloadState.Downloading(done, resolvedTotal, frac)
                    )
                }
            )

            val downloadedZip: File = when (dlOutcome) {
                is DownloadOutcome.Cancelled -> {
                    val state = UpdateDownloadState.Cancelled
                    _uiState.value = _uiState.value.copy(
                        isOperationInFlight = false,
                        buildStatus = UpdateBuildStatus.UPDATE_AVAILABLE,
                        statusDetail = "${release.displayTitle} is available. Would you like to update?",
                        downloadState = state
                    )
                    return@withContext state
                }
                is DownloadOutcome.Failure -> {
                    val state = UpdateDownloadState.Failed(dlOutcome.reason, isInterrupted = dlOutcome.isInterrupted)
                    _uiState.value = _uiState.value.copy(
                        isOperationInFlight = false,
                        buildStatus = UpdateBuildStatus.UPDATE_FAILED,
                        statusDetail = dlOutcome.reason,
                        downloadState = state,
                        verificationFailureReason = dlOutcome.reason
                    )
                    return@withContext state
                }
                is DownloadOutcome.Success -> dlOutcome.file
            }

            // Step 1: Validate ZIP integrity & optional published ZIP SHA-256
            _uiState.value = _uiState.value.copy(
                buildStatus = UpdateBuildStatus.VERIFYING,
                statusDetail = "Validating ZIP archive...",
                verificationStatus = "Checking ZIP archive...",
                downloadState = UpdateDownloadState.Verifying,
                apkExtracted = false
            )
            val zipFailure = ApkVerifier.verifyZipChecksum(downloadedZip, release.publishedZipSha256)
            if (zipFailure != null) {
                writeVerificationDiagnostic(downloadedZip.name, zipFailure.errorCode, zipFailure.reason)
                val fail = UpdateDownloadState.Failed(zipFailure.reason, isInterrupted = false)
                _uiState.value = _uiState.value.copy(
                    isOperationInFlight = false,
                    buildStatus = UpdateBuildStatus.UPDATE_FAILED,
                    statusDetail = zipFailure.reason,
                    extractionStatus = "Blocked (${zipFailure.errorCode})",
                    verificationStatus = "FAILED (${zipFailure.errorCode})",
                    checksumVerificationStatus = "FAILED (${zipFailure.errorCode})",
                    apkExtracted = false,
                    downloadState = fail,
                    verificationFailureReason = zipFailure.reason
                )
                return@withContext fail
            }

            // Step 2: Extract ZIP safely (Zip Slip guard, enforce exactly 1 APK)
            _uiState.value = _uiState.value.copy(
                buildStatus = UpdateBuildStatus.EXTRACTING,
                statusDetail = "Extracting APK from ${downloadedZip.name}...",
                extractionStatus = "Extracting...",
                downloadState = UpdateDownloadState.Extracting(downloadedZip.name)
            )
            val extractDir = UpdateDownloader.extractedDir(context.filesDir)
            val extractedApk: File = when (
                val extractResult = SafeZipExtractor.extractSingleApk(
                    zipFile = downloadedZip,
                    targetDir = extractDir,
                    expectedApkFilename = ""
                )
            ) {
                is SafeExtractResult.Failure -> {
                    SafeZipExtractor.clearDirectory(extractDir)
                    writeVerificationDiagnostic(downloadedZip.name, extractResult.errorCode, extractResult.reason)
                    val fail = UpdateDownloadState.Failed(extractResult.reason, isInterrupted = false)
                    _uiState.value = _uiState.value.copy(
                        isOperationInFlight = false,
                        buildStatus = UpdateBuildStatus.UPDATE_FAILED,
                        statusDetail = extractResult.reason,
                        extractionStatus = "FAILED (${extractResult.errorCode})",
                        verificationStatus = "Aborted",
                        apkExtracted = false,
                        downloadState = fail,
                        verificationFailureReason = extractResult.reason
                    )
                    return@withContext fail
                }
                is SafeExtractResult.Success -> extractResult.apkFile
            }

            // Step 3: Verify package ID, higher versionCode, signing cert against installed app, optional APK checksum
            _uiState.value = _uiState.value.copy(
                buildStatus = UpdateBuildStatus.VERIFYING,
                statusDetail = "Verifying APK package, version, and signing certificate...",
                extractionStatus = "Extracted ${extractedApk.name}",
                verificationStatus = "Verifying package & signature...",
                apkExtracted = true,
                downloadState = UpdateDownloadState.Verifying
            )

            val verification = ApkVerifier.verifyDownloadedApk(
                apkFile = extractedApk,
                release = release,
                installedVersionCode = installedVersionCode.toLong(),
                expectedPackageName = context.packageName,
                inspector = inspector,
                apkExtracted = true
            )

            when (verification) {
                is ApkVerificationResult.Invalid -> {
                    // Never leave an untrusted/invalid APK ready to install; preserve diagnostic log
                    runCatching { extractedApk.delete() }
                    SafeZipExtractor.clearDirectory(extractDir)
                    writeVerificationDiagnostic(extractedApk.name, verification.errorCode, verification.reason)

                    val diag = verification.diagnostics
                    val isSigFailure = verification.errorCode.contains("SIGNATURE") || verification.errorCode.contains("CERT")
                    val fail = UpdateDownloadState.Failed(verification.reason, isInterrupted = false)
                    _uiState.value = _uiState.value.copy(
                        isOperationInFlight = false,
                        buildStatus = UpdateBuildStatus.UPDATE_FAILED,
                        statusDetail = verification.reason,
                        verificationStatus = "FAILED (${verification.errorCode})",
                        checksumVerificationStatus = diag.checksumStatus,
                        signingVerificationStatus = if (isSigFailure) {
                            "FAILED (${verification.errorCode})"
                        } else {
                            _uiState.value.signingVerificationStatus
                        },
                        installedCertSha256 = diag.installedCertSha256.ifBlank { _uiState.value.installedCertSha256 },
                        updateCertSha256 = diag.updateCertSha256,
                        apkExtracted = diag.apkExtracted,
                        packageIdsMatch = diag.packageIdsMatch,
                        certificateMatches = diag.certificateMatches,
                        signatureSchemesDetected = diag.signatureSchemesDetected,
                        verificationFailureReason = diag.failureReason.ifBlank { verification.reason },
                        downloadState = fail
                    )
                    fail
                }
                is ApkVerificationResult.Valid -> {
                    store.pendingTargetReleaseNumber = release.releaseNumber
                    store.pendingTargetVersionCode = verification.info.versionCode.toInt()
                    store.pendingInstallLaunched = false

                    val diag = verification.diagnostics
                    val hasPerm = canRequestPackageInstalls()
                    val state = if (hasPerm) {
                        UpdateDownloadState.ReadyToInstall(extractedApk.absolutePath, release.displayTitle)
                    } else {
                        UpdateDownloadState.PermissionRequired(
                            apkPath = extractedApk.absolutePath,
                            reason = "Allow 'Install unknown apps' for QuizPilot so Android can install ${release.displayTitle}."
                        )
                    }
                    _uiState.value = _uiState.value.copy(
                        isOperationInFlight = false,
                        buildStatus = UpdateBuildStatus.INSTALL_READY,
                        statusDetail = "Update ready to install",
                        verificationStatus = "Passed",
                        installationStatus = if (hasPerm) "Ready to launch Android installer" else "Install permission required",
                        checksumVerificationStatus = diag.checksumStatus,
                        signingVerificationStatus = "Verified (matches installed app)",
                        availableVersionCode = verification.info.versionCode.toInt(),
                        hasInstallPermission = hasPerm,
                        installedCertSha256 = diag.installedCertSha256.ifBlank { _uiState.value.installedCertSha256 },
                        updateCertSha256 = diag.updateCertSha256,
                        apkExtracted = diag.apkExtracted,
                        packageIdsMatch = diag.packageIdsMatch,
                        certificateMatches = diag.certificateMatches,
                        signatureSchemesDetected = diag.signatureSchemesDetected,
                        verificationFailureReason = "",
                        downloadState = state
                    )
                    state
                }
            }
        } catch (ce: CancellationException) {
            throw ce
        } finally {
            operationInFlight.set(false)
            if (_uiState.value.isOperationInFlight) {
                _uiState.value = _uiState.value.copy(isOperationInFlight = false)
            }
        }
    }

    fun canRequestPackageInstalls(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            runCatching { context.packageManager.canRequestPackageInstalls() }.getOrDefault(false)
        } else {
            true
        }
    }

    fun createInstallPermissionIntent(): Intent? {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Intent(
                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:${context.packageName}")
            ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        } else {
            null
        }
    }

    /**
     * Hands a verified extracted `.apk` file to Android's official Package Installer via
     * `FileProvider`. Strictly refuses `.zip` or non-APK paths and never attempts silent install.
     */
    fun launchSystemInstaller(apkPath: String): Boolean {
        val apkFile = File(apkPath)
        if (!apkFile.name.lowercase().endsWith(".apk")) {
            val reason = "Refused to pass non-APK archive (${apkFile.name}) to Android Package Installer."
            _uiState.value = _uiState.value.copy(
                buildStatus = UpdateBuildStatus.UPDATE_FAILED,
                statusDetail = reason,
                installationStatus = "Blocked (non-APK file)",
                downloadState = UpdateDownloadState.Failed(reason)
            )
            return false
        }
        if (!apkFile.exists()) {
            val reason = "Verified APK file is no longer available. Download ${UpdateConfig.displayNameForRelease(installedReleaseNumber + 1)} again."
            _uiState.value = _uiState.value.copy(
                buildStatus = UpdateBuildStatus.UPDATE_FAILED,
                statusDetail = reason,
                installationStatus = "APK missing",
                downloadState = UpdateDownloadState.Failed(reason)
            )
            return false
        }
        if (!canRequestPackageInstalls()) {
            val reason = "Allow 'Install unknown apps' for QuizPilot so Android can show the official installer."
            _uiState.value = _uiState.value.copy(
                buildStatus = UpdateBuildStatus.INSTALL_READY,
                statusDetail = "Install permission required",
                installationStatus = "Permission required",
                downloadState = UpdateDownloadState.PermissionRequired(apkPath = apkPath, reason = reason),
                hasInstallPermission = false
            )
            return false
        }
        val title = (_uiState.value.downloadState as? UpdateDownloadState.ReadyToInstall)?.displayTitle
            ?: _uiState.value.availableDisplayName.ifBlank {
                UpdateConfig.displayNameForRelease(installedReleaseNumber + 1)
            }
        store.pendingInstallLaunched = true
        _uiState.value = _uiState.value.copy(
            buildStatus = UpdateBuildStatus.INSTALLING,
            statusDetail = "Installing $title via Android Package Installer...",
            installationStatus = "Installer opened — waiting for confirmation",
            downloadState = UpdateDownloadState.Installing(apkPath, title)
        )
        return runCatching {
            val uri = FileProvider.getUriForFile(
                context,
                "${context.packageName}.update_fileprovider",
                apkFile
            )
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            true
        }.getOrElse { ex ->
            store.pendingInstallLaunched = false
            val reason = "Could not open Android Package Installer: ${ex.message ?: "error"}"
            _uiState.value = _uiState.value.copy(
                buildStatus = UpdateBuildStatus.UPDATE_FAILED,
                statusDetail = reason,
                installationStatus = "Installer failed to start",
                downloadState = UpdateDownloadState.Failed(reason)
            )
            false
        }
    }

    private fun writeVerificationDiagnostic(targetName: String, code: String, reason: String) {
        runCatching {
            val dir = UpdateDownloader.diagnosticsDir(context.filesDir)
            val file = File(dir, "verification_failure_${System.currentTimeMillis()}.txt")
            file.writeText(
                buildString {
                    appendLine("QuizPilot Update Verification Failure")
                    appendLine("InstalledRelease: ${UpdateConfig.displayNameForRelease(installedReleaseNumber)}")
                    appendLine("InstalledVersionCode: $installedVersionCode")
                    appendLine("TargetFile: $targetName")
                    appendLine("ErrorCode: $code")
                    appendLine("Reason: $reason")
                },
                Charsets.UTF_8
            )
        }
    }

    companion object {
        private val BODY_ZIP_SHA_REGEX = Regex("ZIP[_\\s-]*SHA-?256\\s*[:=]\\s*([0-9a-fA-F]{64})", RegexOption.IGNORE_CASE)
        private val BODY_APK_SHA_REGEX = Regex("APK[_\\s-]*SHA-?256\\s*[:=]\\s*([0-9a-fA-F]{64})", RegexOption.IGNORE_CASE)
        private val BODY_VERSION_CODE_REGEX = Regex("VERSION[_\\s-]*CODE\\s*[:=]\\s*(\\d+)", RegexOption.IGNORE_CASE)

        fun parsePublicReleaseJson(rawJson: String, expectedReleaseNumber: Int): ReleaseLookupOutcome {
            val obj = runCatching { JSONObject(rawJson) }.getOrNull()
                ?: return ReleaseLookupOutcome.InvalidRelease("Received malformed release JSON from GitHub.")

            val isDraft = obj.optBoolean("draft", false)
            if (isDraft) {
                return ReleaseLookupOutcome.NotPublished("Release ${UpdateConfig.tagForRelease(expectedReleaseNumber)} is a draft.")
            }

            val tagName = obj.optString("tag_name").trim()
            val releaseName = obj.optString("name").trim()
            val parsedNumber = UpdateConfig.parseReleaseNumber(tagName, releaseName)
                ?: return ReleaseLookupOutcome.InvalidRelease(
                    "Release tag \"$tagName\" does not match expected sequential format quizpilot-<number>."
                )

            if (parsedNumber != expectedReleaseNumber) {
                return ReleaseLookupOutcome.InvalidRelease(
                    "Expected ${UpdateConfig.tagForRelease(expectedReleaseNumber)}, but GitHub returned \"$tagName\"."
                )
            }

            val assets: JSONArray = obj.optJSONArray("assets")
                ?: return ReleaseLookupOutcome.InvalidRelease("Release $tagName has no assets list.")

            data class ZipAssetCandidate(
                val name: String,
                val downloadUrl: String,
                val size: Long,
                val digestSha256: String
            )

            val zipCandidates = mutableListOf<ZipAssetCandidate>()
            for (i in 0 until assets.length()) {
                val asset = assets.optJSONObject(i) ?: continue
                val assetName = asset.optString("name").trim()
                val dlUrl = asset.optString("browser_download_url").trim()
                if (!assetName.lowercase().endsWith(".zip")) continue
                if (!SourceChangeFilter.isTrustedHttpsUrl(dlUrl)) continue

                val rawDigest = asset.optString("digest").trim()
                val digestHex = if (rawDigest.startsWith("sha256:", ignoreCase = true)) {
                    rawDigest.substringAfter(':').trim().takeIf { SourceChangeFilter.isValidSha256Hex(it) }.orEmpty()
                } else {
                    ""
                }
                zipCandidates.add(
                    ZipAssetCandidate(
                        name = assetName,
                        downloadUrl = dlUrl,
                        size = asset.optLong("size", -1L),
                        digestSha256 = digestHex
                    )
                )
            }

            if (zipCandidates.isEmpty()) {
                return ReleaseLookupOutcome.InvalidRelease(
                    "Release ${UpdateConfig.displayNameForRelease(parsedNumber)} does not provide a valid ZIP asset."
                )
            }
            val chosenZip = if (zipCandidates.size == 1) {
                zipCandidates.first()
            } else {
                zipCandidates.firstOrNull {
                    it.name.equals("QuizPilot-$parsedNumber.zip", ignoreCase = true)
                } ?: return ReleaseLookupOutcome.InvalidRelease(
                    "Release ${UpdateConfig.displayNameForRelease(parsedNumber)} contains multiple ZIP assets; expected one update ZIP."
                )
            }

            val body = obj.optString("body").orEmpty()
            val bodyZipSha = BODY_ZIP_SHA_REGEX.find(body)?.groupValues?.get(1)?.lowercase().orEmpty()
            val bodyApkSha = BODY_APK_SHA_REGEX.find(body)?.groupValues?.get(1)?.lowercase().orEmpty()
            val bodyVersionCode = BODY_VERSION_CODE_REGEX.find(body)?.groupValues?.get(1)?.toIntOrNull() ?: 0

            val resolvedZipSha = chosenZip.digestSha256.ifBlank { bodyZipSha }

            return ReleaseLookupOutcome.Available(
                NumberedUpdateRelease(
                    releaseNumber = parsedNumber,
                    tagName = tagName.ifBlank { UpdateConfig.tagForRelease(parsedNumber) },
                    releaseName = releaseName.ifBlank { UpdateConfig.displayNameForRelease(parsedNumber) },
                    zipAssetName = chosenZip.name,
                    zipDownloadUrl = chosenZip.downloadUrl,
                    zipSizeBytes = chosenZip.size,
                    publishedZipSha256 = resolvedZipSha,
                    publishedApkSha256 = bodyApkSha,
                    expectedVersionCode = bodyVersionCode,
                    publishedAt = obj.optString("published_at").trim(),
                    releaseNotes = body.trim()
                )
            )
        }
    }
}
