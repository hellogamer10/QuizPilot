package com.example.updater

import com.example.BuildConfig

/**
 * Represents a published, non-draft public GitHub Release for QuizPilot following
 * the sequential numbered release convention (`quizpilot-0`, `quizpilot-1`, ...).
 */
data class NumberedUpdateRelease(
    val releaseNumber: Int,
    val tagName: String,
    val releaseName: String,
    val zipAssetName: String,
    val zipDownloadUrl: String,
    val zipSizeBytes: Long = -1L,
    val publishedZipSha256: String = "",
    val publishedApkSha256: String = "",
    val expectedVersionCode: Int = 0,
    val publishedAt: String = "",
    val releaseNotes: String = ""
) {
    val displayTitle: String
        get() = releaseName.ifBlank { UpdateConfig.displayNameForRelease(releaseNumber) }
}

/**
 * Exact updater lifecycle states surfaced cleanly in the UI and state machine.
 */
enum class UpdateBuildStatus(val label: String) {
    CHECKING("Checking..."),
    UP_TO_DATE("You are using the latest version"),
    UPDATE_AVAILABLE("Update available"),
    DOWNLOADING("Downloading..."),
    EXTRACTING("Extracting..."),
    VERIFYING("Verifying..."),
    INSTALL_READY("Update ready to install"),
    INSTALLING("Installing..."),
    VERIFYING_INSTALLATION("Verifying installation..."),
    CLEANING_UP("Cleaning up..."),
    UPDATE_COMPLETE("Update complete"),
    UPDATE_FAILED("Update failed")
}

enum class PostUpdateVerificationStatus(val label: String) {
    NONE("No recent update verification"),
    PASSED("Verification passed"),
    FAILED("Verification failed")
}

sealed interface UpdateDownloadState {
    data object Idle : UpdateDownloadState
    data class Downloading(
        val downloadedBytes: Long,
        val totalBytes: Long,
        val progress: Float
    ) : UpdateDownloadState

    data class Extracting(val archiveName: String) : UpdateDownloadState
    data object Verifying : UpdateDownloadState
    data class ReadyToInstall(val apkPath: String, val displayTitle: String) : UpdateDownloadState
    data class Installing(val apkPath: String, val displayTitle: String) : UpdateDownloadState
    data class PermissionRequired(val apkPath: String, val reason: String) : UpdateDownloadState
    data object Cancelled : UpdateDownloadState
    data class Failed(val reason: String, val isInterrupted: Boolean = false) : UpdateDownloadState
}

data class UpdateUiState(
    val installedReleaseNumber: Int = BuildConfig.RELEASE_NUMBER,
    val installedDisplayName: String = UpdateConfig.displayNameForRelease(BuildConfig.RELEASE_NUMBER),
    val installedVersionName: String = BuildConfig.VERSION_NAME,
    val installedVersionCode: Int = BuildConfig.VERSION_CODE,
    val availableReleaseNumber: Int? = null,
    val availableDisplayName: String = "",
    val availableRelease: NumberedUpdateRelease? = null,
    val autoCheckEnabled: Boolean = true,
    val isChecking: Boolean = false,
    val isOperationInFlight: Boolean = false,
    val hasCheckedAtLeastOnce: Boolean = false,
    val buildStatus: UpdateBuildStatus = UpdateBuildStatus.UP_TO_DATE,
    val statusDetail: String = "Tap Check for Updates to look for ${UpdateConfig.displayNameForRelease(BuildConfig.RELEASE_NUMBER + 1)}.",
    val extractionStatus: String = "Idle",
    val verificationStatus: String = "Pending",
    val installationStatus: String = "Idle",
    val lastCheckAtMillis: Long = 0L,
    val showUpdateDialog: Boolean = false,
    val downloadState: UpdateDownloadState = UpdateDownloadState.Idle,
    val postUpdateStatus: PostUpdateVerificationStatus = PostUpdateVerificationStatus.NONE,
    val postUpdateMessage: String = "",
    val lastCleanupSummary: String = "",
    val hasInstallPermission: Boolean = false,
    val availableVersionCode: Int? = null,
    val checksumVerificationStatus: String = "Not verified",
    val signingVerificationStatus: String = "Verified against installed app on download",
    val installedCertSha256: String = "",
    val updateCertSha256: String = "",
    val apkExtracted: Boolean? = null,
    val packageIdsMatch: Boolean? = null,
    val certificateMatches: Boolean? = null,
    val signatureSchemesDetected: String = "",
    val verificationFailureReason: String = ""
)

object UpdateConfig {
    const val REPO_OWNER = "hellogamer10"
    const val REPO_NAME = "QuizPilot"
    const val TAG_PREFIX = "quizpilot-"
    const val DISPLAY_PREFIX = "QuizPilot "
    const val BASE_VERSION_CODE = 10
    const val STARTUP_CHECK_DELAY_MS = 4_500L
    const val AUTO_CHECK_COOLDOWN_MS = 15 * 60_000L
    const val MANUAL_DEBOUNCE_MS = 2_000L
    const val DIAGNOSTIC_RETENTION_MS = 7 * 24 * 60 * 60_000L

    private val TAG_NUMBER_REGEX = Regex("^quizpilot-(\\d+)$", RegexOption.IGNORE_CASE)
    private val TITLE_NUMBER_REGEX = Regex("^QuizPilot\\s+(\\d+)$", RegexOption.IGNORE_CASE)

    val TRUSTED_HOSTS: Set<String> = setOf(
        "github.com",
        "api.github.com",
        "raw.githubusercontent.com",
        "objects.githubusercontent.com",
        "release-assets.githubusercontent.com"
    )

    fun tagForRelease(releaseNumber: Int): String = "$TAG_PREFIX$releaseNumber"

    fun displayNameForRelease(releaseNumber: Int): String = "$DISPLAY_PREFIX$releaseNumber"

    fun releaseApiUrlFor(releaseNumber: Int): String =
        "https://api.github.com/repos/$REPO_OWNER/$REPO_NAME/releases/tags/${tagForRelease(releaseNumber)}"

    fun parseReleaseNumber(tagName: String, releaseName: String = ""): Int? {
        val tagMatch = TAG_NUMBER_REGEX.matchEntire(tagName.trim())
        if (tagMatch != null) {
            return tagMatch.groupValues[1].toIntOrNull()?.takeIf { it >= 0 }
        }
        val titleMatch = TITLE_NUMBER_REGEX.matchEntire(releaseName.trim())
        return titleMatch?.groupValues?.get(1)?.toIntOrNull()?.takeIf { it >= 0 }
    }
}
