package com.example.updater

import android.content.Context
import org.json.JSONObject

/**
 * Isolated updater state persistence (`quizpilot_updater_state`).
 * Completely separate from API keys, DataStore settings, and the calculation history database.
 */
class UpdateStateStore(context: Context) {

    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    var autoCheckEnabled: Boolean
        get() = prefs.getBoolean(KEY_AUTO_CHECK, true)
        set(value) = prefs.edit().putBoolean(KEY_AUTO_CHECK, value).apply()

    var lastCheckAtMillis: Long
        get() = prefs.getLong(KEY_LAST_CHECK_MS, 0L)
        set(value) = prefs.edit().putLong(KEY_LAST_CHECK_MS, value).apply()

    var dismissedReleaseNumber: Int
        get() = prefs.getInt(KEY_DISMISSED_RELEASE_NUMBER, -1)
        set(value) = prefs.edit().putInt(KEY_DISMISSED_RELEASE_NUMBER, value).apply()

    var pendingTargetReleaseNumber: Int
        get() = prefs.getInt(KEY_PENDING_RELEASE_NUMBER, -1)
        set(value) = prefs.edit().putInt(KEY_PENDING_RELEASE_NUMBER, value).apply()

    var pendingTargetVersionCode: Int
        get() = prefs.getInt(KEY_PENDING_VERSION_CODE, -1)
        set(value) = prefs.edit().putInt(KEY_PENDING_VERSION_CODE, value).apply()

    var pendingInstallLaunched: Boolean
        get() = prefs.getBoolean(KEY_PENDING_INSTALL_LAUNCHED, false)
        set(value) = prefs.edit().putBoolean(KEY_PENDING_INSTALL_LAUNCHED, value).apply()

    var lastVerifiedReleaseNumber: Int
        get() = prefs.getInt(KEY_LAST_VERIFIED_RELEASE_NUMBER, -1)
        set(value) = prefs.edit().putInt(KEY_LAST_VERIFIED_RELEASE_NUMBER, value).apply()

    var lastVerifiedVersionCode: Int
        get() = prefs.getInt(KEY_LAST_VERIFIED_VERSION_CODE, -1)
        set(value) = prefs.edit().putInt(KEY_LAST_VERIFIED_VERSION_CODE, value).apply()

    var postUpdateStatus: PostUpdateVerificationStatus
        get() {
            val raw = prefs.getString(KEY_POST_UPDATE_STATUS, PostUpdateVerificationStatus.NONE.name)
            return runCatching { PostUpdateVerificationStatus.valueOf(raw ?: "") }
                .getOrDefault(PostUpdateVerificationStatus.NONE)
        }
        set(value) = prefs.edit().putString(KEY_POST_UPDATE_STATUS, value.name).apply()

    var postUpdateMessage: String
        get() = prefs.getString(KEY_POST_UPDATE_MESSAGE, "") ?: ""
        set(value) = prefs.edit().putString(KEY_POST_UPDATE_MESSAGE, value).apply()

    var lastCleanupSummary: String
        get() = prefs.getString(KEY_LAST_CLEANUP_SUMMARY, "") ?: ""
        set(value) = prefs.edit().putString(KEY_LAST_CLEANUP_SUMMARY, value).apply()

    fun saveCachedRelease(release: NumberedUpdateRelease) {
        val obj = JSONObject().apply {
            put("releaseNumber", release.releaseNumber)
            put("tagName", release.tagName)
            put("releaseName", release.releaseName)
            put("zipAssetName", release.zipAssetName)
            put("zipDownloadUrl", release.zipDownloadUrl)
            put("zipSizeBytes", release.zipSizeBytes)
            put("publishedZipSha256", release.publishedZipSha256)
            put("publishedApkSha256", release.publishedApkSha256)
            put("expectedVersionCode", release.expectedVersionCode)
            put("publishedAt", release.publishedAt)
            put("releaseNotes", release.releaseNotes)
        }
        prefs.edit().putString(KEY_CACHED_RELEASE, obj.toString()).apply()
    }

    fun loadCachedRelease(): NumberedUpdateRelease? {
        val raw = prefs.getString(KEY_CACHED_RELEASE, null) ?: return null
        return runCatching {
            val obj = JSONObject(raw)
            NumberedUpdateRelease(
                releaseNumber = obj.optInt("releaseNumber", -1).takeIf { it >= 0 } ?: return null,
                tagName = obj.optString("tagName"),
                releaseName = obj.optString("releaseName"),
                zipAssetName = obj.optString("zipAssetName"),
                zipDownloadUrl = obj.optString("zipDownloadUrl"),
                zipSizeBytes = obj.optLong("zipSizeBytes", -1L),
                publishedZipSha256 = obj.optString("publishedZipSha256"),
                publishedApkSha256 = obj.optString("publishedApkSha256"),
                expectedVersionCode = obj.optInt("expectedVersionCode", 0),
                publishedAt = obj.optString("publishedAt"),
                releaseNotes = obj.optString("releaseNotes")
            )
        }.getOrNull()
    }

    fun clearPendingInstallTarget() {
        prefs.edit()
            .remove(KEY_PENDING_RELEASE_NUMBER)
            .remove(KEY_PENDING_VERSION_CODE)
            .remove(KEY_PENDING_INSTALL_LAUNCHED)
            .apply()
    }

    companion object {
        const val PREFS_NAME = "quizpilot_updater_state"
        private const val KEY_AUTO_CHECK = "auto_check_enabled"
        private const val KEY_LAST_CHECK_MS = "last_check_ms"
        private const val KEY_DISMISSED_RELEASE_NUMBER = "dismissed_release_number"
        private const val KEY_PENDING_RELEASE_NUMBER = "pending_target_release_number"
        private const val KEY_PENDING_VERSION_CODE = "pending_target_version_code"
        private const val KEY_PENDING_INSTALL_LAUNCHED = "pending_install_launched"
        private const val KEY_LAST_VERIFIED_RELEASE_NUMBER = "last_verified_release_number"
        private const val KEY_LAST_VERIFIED_VERSION_CODE = "last_verified_version_code"
        private const val KEY_POST_UPDATE_STATUS = "post_update_status"
        private const val KEY_POST_UPDATE_MESSAGE = "post_update_message"
        private const val KEY_LAST_CLEANUP_SUMMARY = "last_cleanup_summary"
        private const val KEY_CACHED_RELEASE = "cached_numbered_release_json"
    }
}
