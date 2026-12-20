package com.example.updater

import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

data class PostUpdateHealthChecks(
    val databaseAccessible: Boolean,
    val apiSettingsAccessible: Boolean,
    val coreUiAndOverlayInitialized: Boolean
) {
    val allPassed: Boolean
        get() = databaseAccessible && apiSettingsAccessible && coreUiAndOverlayInitialized
}

data class PostUpdateOutcome(
    val status: PostUpdateVerificationStatus,
    val message: String,
    val cleanupSummary: String,
    val ranCleanup: Boolean
)

/**
 * Verifies post-update app integrity on next launch and conditionally cleans up ONLY
 * updater-owned temporary files (downloaded ZIP archives, extracted APKs, `.part`/`.tmp` files,
 * temp extraction folders, and expired diagnostic reports) inside `filesDir/updates/` ONLY after
 * confirming the new QuizPilot release launched and health checks passed.
 *
 * If verification fails, diagnostic reports and updater temporary files are preserved and cleanup
 * is skipped. Never touches API keys, user settings, history databases, or user files.
 */
object PostUpdateVerifier {

    fun verifyAndCleanupIfHealthy(
        filesDir: File,
        store: UpdateStateStore,
        installedReleaseNumber: Int,
        installedVersionCode: Int,
        healthChecks: PostUpdateHealthChecks,
        nowMillis: Long = System.currentTimeMillis()
    ): PostUpdateOutcome {
        val pendingRelease = store.pendingTargetReleaseNumber
        val pendingVersionCode = store.pendingTargetVersionCode
        val previousVerifiedVersion = store.lastVerifiedVersionCode
        val previousVerifiedRelease = store.lastVerifiedReleaseNumber

        val isPendingInstall = pendingRelease >= 0 || pendingVersionCode > 0
        val isVersionChanged = (previousVerifiedVersion > 0 && installedVersionCode != previousVerifiedVersion) ||
            (previousVerifiedRelease >= 0 && installedReleaseNumber != previousVerifiedRelease)

        // Initial launch before any update was tracked
        if (!isPendingInstall && previousVerifiedVersion <= 0 && previousVerifiedRelease < 0) {
            store.lastVerifiedReleaseNumber = installedReleaseNumber
            store.lastVerifiedVersionCode = installedVersionCode
            return PostUpdateOutcome(
                status = PostUpdateVerificationStatus.NONE,
                message = "Running ${UpdateConfig.displayNameForRelease(installedReleaseNumber)} (vCode $installedVersionCode).",
                cleanupSummary = "",
                ranCleanup = false
            )
        }

        // Normal relaunch without an update
        if (!isPendingInstall && !isVersionChanged) {
            return PostUpdateOutcome(
                status = store.postUpdateStatus,
                message = store.postUpdateMessage,
                cleanupSummary = store.lastCleanupSummary,
                ranCleanup = false
            )
        }

        val failures = mutableListOf<String>()
        if (pendingRelease >= 0 && installedReleaseNumber < pendingRelease) {
            failures.add(
                "Installed release (${UpdateConfig.displayNameForRelease(installedReleaseNumber)}) is older than expected (${UpdateConfig.displayNameForRelease(pendingRelease)})."
            )
        }
        if (pendingVersionCode > 0 && installedVersionCode < pendingVersionCode) {
            failures.add(
                "Installed versionCode ($installedVersionCode) is older than expected ($pendingVersionCode)."
            )
        }
        if (!healthChecks.databaseAccessible) {
            failures.add("Database accessibility check failed.")
        }
        if (!healthChecks.apiSettingsAccessible) {
            failures.add("API settings / Keystore accessibility check failed.")
        }
        if (!healthChecks.coreUiAndOverlayInitialized) {
            failures.add("Core UI initialization check failed.")
        }

        if (failures.isNotEmpty()) {
            val detail = failures.joinToString(" ")
            writeFailureDiagnostic(filesDir, installedReleaseNumber, installedVersionCode, detail, nowMillis)
            store.postUpdateStatus = PostUpdateVerificationStatus.FAILED
            store.postUpdateMessage = detail
            store.lastCleanupSummary = "Cleanup skipped — diagnostic files and temporary update files preserved."
            store.clearPendingInstallTarget()
            return PostUpdateOutcome(
                status = PostUpdateVerificationStatus.FAILED,
                message = detail,
                cleanupSummary = store.lastCleanupSummary,
                ranCleanup = false
            )
        }

        // Confirmed new version launched cleanly -> clean up updater-owned temp files ONLY
        val cleanupResult = cleanUpdaterTempFiles(filesDir, nowMillis)
        val okMsg = "Verified ${UpdateConfig.displayNameForRelease(installedReleaseNumber)} (vCode $installedVersionCode): database, API settings, and UI intact."
        store.lastVerifiedReleaseNumber = installedReleaseNumber
        store.lastVerifiedVersionCode = installedVersionCode
        store.postUpdateStatus = PostUpdateVerificationStatus.PASSED
        store.postUpdateMessage = okMsg
        store.lastCleanupSummary = cleanupResult
        store.clearPendingInstallTarget()

        return PostUpdateOutcome(
            status = PostUpdateVerificationStatus.PASSED,
            message = okMsg,
            cleanupSummary = cleanupResult,
            ranCleanup = true
        )
    }

    /**
     * Deletes strictly updater-owned temp files under `filesDir/updates/` (including ZIPs,
     * `.apk`, `.part`, `.tmp`, the `extracted/` subdirectory, and expired diagnostics).
     * NEVER touches databases, SharedPreferences, DataStore, API keys, or user files.
     */
    fun cleanUpdaterTempFiles(filesDir: File, nowMillis: Long = System.currentTimeMillis()): String {
        val dir = File(filesDir, UpdateDownloader.UPDATES_DIR_NAME)
        if (!dir.exists()) return "No temporary updater files found."
        var deletedCount = 0

        dir.listFiles()?.forEach { child ->
            if (child.isFile) {
                val name = child.name.lowercase()
                if (name.endsWith(".zip") ||
                    name.endsWith(".apk") ||
                    name.endsWith(".part") ||
                    name.endsWith(".tmp")
                ) {
                    if (child.delete()) deletedCount++
                }
            } else if (child.isDirectory && child.name == UpdateDownloader.EXTRACTED_DIR_NAME) {
                child.walkBottomUp().forEach { entry ->
                    if (entry != child && entry.isFile) {
                        if (entry.delete()) deletedCount++
                    }
                }
                if (runCatching { child.deleteRecursively() }.getOrDefault(false)) {
                    deletedCount++
                }
            }
        }

        val diagDir = File(dir, UpdateDownloader.DIAGNOSTICS_DIR_NAME)
        if (diagDir.exists()) {
            diagDir.listFiles()?.forEach { f ->
                if (f.isFile && (nowMillis - f.lastModified()) > UpdateConfig.DIAGNOSTIC_RETENTION_MS) {
                    if (f.delete()) deletedCount++
                }
            }
        }

        return if (deletedCount > 0) {
            "Removed $deletedCount temporary updater item${if (deletedCount == 1) "" else "s"}."
        } else {
            "Temporary updater directory already clean."
        }
    }

    private fun writeFailureDiagnostic(
        filesDir: File,
        releaseNumber: Int,
        versionCode: Int,
        detail: String,
        nowMillis: Long
    ) {
        runCatching {
            val diagDir = UpdateDownloader.diagnosticsDir(filesDir)
            val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).apply {
                timeZone = TimeZone.getTimeZone("UTC")
            }.format(Date(nowMillis))
            val report = File(diagDir, "post_update_failure_$stamp.txt")
            report.writeText(
                buildString {
                    appendLine("QuizPilot Post-Update Verification Failure")
                    appendLine("TimestampMillis: $nowMillis")
                    appendLine("InstalledRelease: ${UpdateConfig.displayNameForRelease(releaseNumber)}")
                    appendLine("InstalledVersionCode: $versionCode")
                    appendLine("Details: $detail")
                },
                Charsets.UTF_8
            )
        }
    }
}
