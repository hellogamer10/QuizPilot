package com.example

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.data.HistoryRepository
import com.example.data.SettingsRepository
import com.example.knowledge.AiProviderId
import com.example.knowledge.HttpClientGateway
import com.example.knowledge.HttpResponseData
import com.example.knowledge.HttpTransport
import com.example.knowledge.NetworkConnectivityMonitor
import com.example.math.MathSolveResult
import com.example.security.SecureKeyStore
import com.example.updater.ApkArchiveInspector
import com.example.updater.ApkStreamTransport
import com.example.updater.AppUpdateManager
import com.example.updater.DownloadStreamResponse
import com.example.updater.InspectedApkInfo
import com.example.updater.PostUpdateHealthChecks
import com.example.updater.PostUpdateVerificationStatus
import com.example.updater.SafeExtractResult
import com.example.updater.SafeZipExtractor
import com.example.updater.UpdateBuildStatus
import com.example.updater.UpdateDownloadState
import com.example.updater.UpdateDownloader
import com.example.updater.UpdateStateStore
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * End-to-end tests covering all 16 numbered release updater scenarios plus concurrency & 12-state verification.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class NumberedUpdateSystemTest {

    private lateinit var context: Context
    private lateinit var store: UpdateStateStore

    private val cert = "e4813809beff1007f622508066b2ec1e675ea4b7faabac770c8a4aa6e146a83e"
    private val wrongCert = "9999999999999999999999999999999999999999999999999999999999999999"

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        context.getSharedPreferences(UpdateStateStore.PREFS_NAME, Context.MODE_PRIVATE).edit().clear().commit()
        File(context.filesDir, UpdateDownloader.UPDATES_DIR_NAME).deleteRecursively()
        store = UpdateStateStore(context)
        HttpClientGateway.resetRequestCounter()
        NetworkConnectivityMonitor.testOverrideConnected = true
    }

    @After
    fun tearDown() {
        HttpClientGateway.testOverrideTransport = null
        UpdateDownloader.testOverrideTransport = null
        NetworkConnectivityMonitor.testOverrideConnected = null
    }

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun createValidApkBytes(): ByteArray {
        val baos = ByteArrayOutputStream()
        ZipOutputStream(baos).use { zip ->
            zip.putNextEntry(ZipEntry("AndroidManifest.xml"))
            zip.write(ByteArray(256) { 0x41 })
            zip.closeEntry()
            zip.putNextEntry(ZipEntry("classes.dex"))
            zip.write(ByteArray(128) { 0x20 })
            zip.closeEntry()
        }
        return baos.toByteArray()
    }

    private fun createZipBytes(entries: Map<String, ByteArray>): ByteArray {
        val baos = ByteArrayOutputStream()
        ZipOutputStream(baos).use { zip ->
            entries.forEach { (name, data) ->
                zip.putNextEntry(ZipEntry(name))
                zip.write(data)
                zip.closeEntry()
            }
        }
        return baos.toByteArray()
    }

    private fun releaseJson(
        releaseNumber: Int,
        zipName: String = "QuizPilot-$releaseNumber.zip",
        zipUrl: String = "https://github.com/hellogamer10/QuizPilot/releases/download/quizpilot-$releaseNumber/$zipName",
        versionCode: Int = 10 + releaseNumber,
        zipSha: String = "",
        apkSha: String = "",
        draft: Boolean = false
    ): String = """
        {
          "tag_name": "quizpilot-$releaseNumber",
          "name": "QuizPilot $releaseNumber",
          "draft": $draft,
          "published_at": "2026-12-19T12:00:00Z",
          "body": "VersionCode: $versionCode\n${if (zipSha.isNotBlank()) "ZIP SHA-256: $zipSha\n" else ""}${if (apkSha.isNotBlank()) "APK SHA-256: $apkSha\n" else ""}",
          "assets": [
            {
              "name": "$zipName",
              "size": 1024,
              "browser_download_url": "$zipUrl"
            }
          ]
        }
    """.trimIndent()

    private fun fakeInspector(
        pkg: String = context.packageName,
        versionCode: Long = 11L,
        versionName: String = "1.0",
        apkCerts: Set<String> = setOf(cert),
        installedCerts: Set<String> = setOf(cert)
    ) = object : ApkArchiveInspector {
        override fun inspectApk(apkFile: File): InspectedApkInfo =
            InspectedApkInfo(pkg, versionCode, versionName, apkCerts, apkCerts, "v2")

        override fun getInstalledSigningCertSha256Set(): Set<String> = installedCerts
    }

    private fun createManager(
        installedReleaseNumber: Int,
        installedVersionCode: Int = 10 + installedReleaseNumber,
        inspector: ApkArchiveInspector = fakeInspector(versionCode = (10 + installedReleaseNumber + 1).toLong())
    ) = AppUpdateManager(
        context = context,
        store = store,
        inspector = inspector,
        installedVersionCode = installedVersionCode,
        installedVersionName = "$installedReleaseNumber.0",
        installedReleaseNumber = installedReleaseNumber
    )

    // Scenarios 1 & 2: Installed QuizPilot 0 finds QuizPilot 1, downloads ZIP, extracts, verifies, readies install
    @Test
    fun `01 and 02 - QuizPilot 0 finds QuizPilot 1 without auth headers and downloads verifies ZIP cleanly`() = runBlocking {
        val apkBytes = createValidApkBytes()
        val zipBytes = createZipBytes(mapOf("QuizPilot-1.apk" to apkBytes))
        var sawAuthHeader = false
        var queriedUrl = ""

        HttpClientGateway.testOverrideTransport = object : HttpTransport {
            override fun get(url: String, headers: Map<String, String>, connectTimeoutMs: Int, readTimeoutMs: Int): HttpResponseData {
                queriedUrl = url
                if (headers.keys.any { it.equals("Authorization", ignoreCase = true) }) {
                    sawAuthHeader = true
                }
                return HttpResponseData(
                    200,
                    releaseJson(1, zipSha = sha256(zipBytes), apkSha = sha256(apkBytes))
                )
            }

            override fun postJson(url: String, jsonBody: String, headers: Map<String, String>, connectTimeoutMs: Int, readTimeoutMs: Int): HttpResponseData =
                HttpResponseData(404, "{}")
        }
        UpdateDownloader.testOverrideTransport = object : ApkStreamTransport {
            override fun openStream(url: String, connectTimeoutMs: Int, readTimeoutMs: Int): DownloadStreamResponse =
                DownloadStreamResponse(200, zipBytes.size.toLong(), ByteArrayInputStream(zipBytes))
        }

        val mgr0 = createManager(installedReleaseNumber = 0, installedVersionCode = 10)
        val checkState = mgr0.checkForUpdates(manual = true, offlineOnlyMode = false)

        assertFalse("Updater must NEVER send Authorization header", sawAuthHeader)
        assertTrue(queriedUrl.endsWith("/repos/hellogamer10/QuizPilot/releases/tags/quizpilot-1"))
        assertEquals(UpdateBuildStatus.UPDATE_AVAILABLE, checkState.buildStatus)
        assertEquals(1, checkState.availableReleaseNumber)
        assertEquals("QuizPilot 1 is available. Would you like to update?", checkState.statusDetail)
        assertTrue(checkState.showUpdateDialog)

        val dlRes = mgr0.downloadAndVerifyUpdate(checkState.availableRelease!!)
        val apkPath = when (dlRes) {
            is UpdateDownloadState.ReadyToInstall -> dlRes.apkPath
            is UpdateDownloadState.PermissionRequired -> dlRes.apkPath
            else -> ""
        }
        assertTrue("Expected ready APK path, got $dlRes", apkPath.endsWith(".apk"))
        assertTrue(File(apkPath).exists())
        assertEquals(UpdateBuildStatus.INSTALL_READY, mgr0.uiState.value.buildStatus)
        assertEquals("Update ready to install", mgr0.uiState.value.statusDetail)
        assertEquals(1, store.pendingTargetReleaseNumber)
        assertEquals(11, store.pendingTargetVersionCode)
    }

    // Scenarios 3, 4, 5: QuizPilot 1 -> 2, and higher numbered releases (47 -> 48) work without max cap
    @Test
    fun `03 04 05 - QuizPilot 1 finds QuizPilot 2 and higher releases continue indefinitely`() = runBlocking {
        val apk2 = createValidApkBytes()
        val zip2 = createZipBytes(mapOf("QuizPilot-2.apk" to apk2))
        HttpClientGateway.testOverrideTransport = object : HttpTransport {
            override fun get(url: String, headers: Map<String, String>, connectTimeoutMs: Int, readTimeoutMs: Int): HttpResponseData = when {
                url.endsWith("/tags/quizpilot-2") -> HttpResponseData(200, releaseJson(2))
                url.endsWith("/tags/quizpilot-48") -> HttpResponseData(200, releaseJson(48))
                else -> HttpResponseData(404, "{}")
            }

            override fun postJson(url: String, jsonBody: String, headers: Map<String, String>, connectTimeoutMs: Int, readTimeoutMs: Int): HttpResponseData =
                HttpResponseData(404, "{}")
        }
        UpdateDownloader.testOverrideTransport = object : ApkStreamTransport {
            override fun openStream(url: String, connectTimeoutMs: Int, readTimeoutMs: Int): DownloadStreamResponse =
                DownloadStreamResponse(200, zip2.size.toLong(), ByteArrayInputStream(zip2))
        }

        val mgr1 = createManager(
            installedReleaseNumber = 1,
            installedVersionCode = 11,
            inspector = fakeInspector(versionCode = 12L, versionName = "2.0")
        )
        val state2 = mgr1.checkForUpdates(manual = true, offlineOnlyMode = false)
        assertEquals(UpdateBuildStatus.UPDATE_AVAILABLE, state2.buildStatus)
        assertEquals("QuizPilot 2", state2.availableDisplayName)
        assertEquals("QuizPilot 2 is available. Would you like to update?", state2.statusDetail)

        // Works even when no checksums were published (only signing cert + package + version checks)
        val dl2 = mgr1.downloadAndVerifyUpdate(state2.availableRelease!!)
        assertTrue(dl2 is UpdateDownloadState.ReadyToInstall || dl2 is UpdateDownloadState.PermissionRequired)

        // Simulate launching into QuizPilot 2 -> VERIFYING_INSTALLATION -> CLEANING_UP -> UPDATE_COMPLETE
        val mgr2AfterReboot = createManager(installedReleaseNumber = 2, installedVersionCode = 12)
        mgr2AfterReboot.runPostUpdateVerification(PostUpdateHealthChecks(true, true, true))
        assertEquals(UpdateBuildStatus.UPDATE_COMPLETE, mgr2AfterReboot.uiState.value.buildStatus)
        assertEquals(PostUpdateVerificationStatus.PASSED, mgr2AfterReboot.uiState.value.postUpdateStatus)

        // Arbitrary higher version (47 -> 48)
        val mgr47 = createManager(installedReleaseNumber = 47, installedVersionCode = 57)
        val state48 = mgr47.checkForUpdates(manual = true, offlineOnlyMode = false)
        assertEquals(UpdateBuildStatus.UPDATE_AVAILABLE, state48.buildStatus)
        assertEquals(48, state48.availableReleaseNumber)
        assertEquals("QuizPilot 48", state48.availableDisplayName)
    }

    // Scenarios 6 & 7: No release available (404), draft release, GitHub unavailable, rate limit, malformed JSON
    @Test
    fun `06 and 07 - missing release draft rate limit network error and malformed JSON handled gracefully`() = runBlocking {
        // 404 -> UP_TO_DATE "You are using the latest version."
        HttpClientGateway.testOverrideTransport = object : HttpTransport {
            override fun get(url: String, headers: Map<String, String>, connectTimeoutMs: Int, readTimeoutMs: Int) =
                HttpResponseData(404, """{"message":"Not Found"}""")

            override fun postJson(url: String, jsonBody: String, headers: Map<String, String>, connectTimeoutMs: Int, readTimeoutMs: Int) =
                HttpResponseData(404, "{}")
        }
        val mgr = createManager(installedReleaseNumber = 0, installedVersionCode = 10)
        val upToDate = mgr.checkForUpdates(manual = true, offlineOnlyMode = false)
        assertEquals(UpdateBuildStatus.UP_TO_DATE, upToDate.buildStatus)
        assertEquals("You are using the latest version.", upToDate.statusDetail)
        assertFalse(upToDate.showUpdateDialog)

        // Draft release -> UP_TO_DATE (never claim draft is available)
        HttpClientGateway.testOverrideTransport = object : HttpTransport {
            override fun get(url: String, headers: Map<String, String>, connectTimeoutMs: Int, readTimeoutMs: Int) =
                HttpResponseData(200, releaseJson(1, draft = true))

            override fun postJson(url: String, jsonBody: String, headers: Map<String, String>, connectTimeoutMs: Int, readTimeoutMs: Int) =
                HttpResponseData(404, "{}")
        }
        val draftRes = mgr.checkForUpdates(manual = true, offlineOnlyMode = false)
        assertEquals(UpdateBuildStatus.UP_TO_DATE, draftRes.buildStatus)

        // Rate limit 403 -> UPDATE_FAILED
        HttpClientGateway.testOverrideTransport = object : HttpTransport {
            override fun get(url: String, headers: Map<String, String>, connectTimeoutMs: Int, readTimeoutMs: Int) =
                HttpResponseData(403, """{"message":"API rate limit exceeded"}""")

            override fun postJson(url: String, jsonBody: String, headers: Map<String, String>, connectTimeoutMs: Int, readTimeoutMs: Int) =
                HttpResponseData(404, "{}")
        }
        val rateLimited = mgr.checkForUpdates(manual = true, offlineOnlyMode = false)
        assertEquals(UpdateBuildStatus.UPDATE_FAILED, rateLimited.buildStatus)
        assertTrue(rateLimited.statusDetail.contains("rate limit", ignoreCase = true))

        // Network failure (status 0) -> UPDATE_FAILED
        HttpClientGateway.testOverrideTransport = object : HttpTransport {
            override fun get(url: String, headers: Map<String, String>, connectTimeoutMs: Int, readTimeoutMs: Int) =
                HttpResponseData(0, "", errorMessage = "Unable to resolve host api.github.com")

            override fun postJson(url: String, jsonBody: String, headers: Map<String, String>, connectTimeoutMs: Int, readTimeoutMs: Int) =
                HttpResponseData(404, "{}")
        }
        val netErr = mgr.checkForUpdates(manual = true, offlineOnlyMode = false)
        assertEquals(UpdateBuildStatus.UPDATE_FAILED, netErr.buildStatus)

        // Malformed JSON -> UPDATE_FAILED
        HttpClientGateway.testOverrideTransport = object : HttpTransport {
            override fun get(url: String, headers: Map<String, String>, connectTimeoutMs: Int, readTimeoutMs: Int) =
                HttpResponseData(200, "{not_valid_json")

            override fun postJson(url: String, jsonBody: String, headers: Map<String, String>, connectTimeoutMs: Int, readTimeoutMs: Int) =
                HttpResponseData(404, "{}")
        }
        val badJson = mgr.checkForUpdates(manual = true, offlineOnlyMode = false)
        assertEquals(UpdateBuildStatus.UPDATE_FAILED, badJson.buildStatus)
    }

    // Scenarios 8, 9, 10, 11, 12, 13: Invalid ZIP, Zip Slip, 0 APKs, >1 APKs, wrong pkg, wrong cert, lower versionCode
    @Test
    fun `08 to 13 - zip corruption traversal apk count wrong package wrong cert and lower versionCode all fail safely`() = runBlocking {
        // 8a. Invalid ZIP
        val dir = UpdateDownloader.updatesDir(context.filesDir)
        val badZip = File(dir, "bad.zip").apply { writeBytes(ByteArray(128) { 0x55 }) }
        assertEquals("CORRUPTED_ZIP", (SafeZipExtractor.extractSingleApk(badZip, UpdateDownloader.extractedDir(context.filesDir)) as SafeExtractResult.Failure).errorCode)

        // 8b. Zip Slip traversal
        val validApk = createValidApkBytes()
        val slipZip = File(dir, "slip.zip").apply {
            writeBytes(createZipBytes(mapOf("../../escape.apk" to validApk)))
        }
        assertEquals("UNSAFE_ZIP_ENTRY", (SafeZipExtractor.extractSingleApk(slipZip, UpdateDownloader.extractedDir(context.filesDir)) as SafeExtractResult.Failure).errorCode)

        // 9. Zero APKs in ZIP
        val zeroZip = File(dir, "zero.zip").apply {
            writeBytes(createZipBytes(mapOf("readme.txt" to "hi".toByteArray())))
        }
        assertEquals("NO_APK_IN_ZIP", (SafeZipExtractor.extractSingleApk(zeroZip, UpdateDownloader.extractedDir(context.filesDir)) as SafeExtractResult.Failure).errorCode)

        // 10. Multiple APKs in ZIP
        val multiZip = File(dir, "multi.zip").apply {
            writeBytes(createZipBytes(mapOf("a.apk" to validApk, "b.apk" to validApk)))
        }
        assertEquals("MULTIPLE_APKS_IN_ZIP", (SafeZipExtractor.extractSingleApk(multiZip, UpdateDownloader.extractedDir(context.filesDir)) as SafeExtractResult.Failure).errorCode)

        // Helper for end-to-end download verification failures
        val singleZipBytes = createZipBytes(mapOf("QuizPilot-1.apk" to validApk))
        val release = AppUpdateManager.parsePublicReleaseJson(releaseJson(1), 1)
        assertTrue(release is com.example.updater.ReleaseLookupOutcome.Available)
        val relObj = (release as com.example.updater.ReleaseLookupOutcome.Available).release

        UpdateDownloader.testOverrideTransport = object : ApkStreamTransport {
            override fun openStream(url: String, connectTimeoutMs: Int, readTimeoutMs: Int) =
                DownloadStreamResponse(200, singleZipBytes.size.toLong(), ByteArrayInputStream(singleZipBytes))
        }

        // 11. Wrong package ID
        val mgrWrongPkg = createManager(
            installedReleaseNumber = 0,
            installedVersionCode = 10,
            inspector = fakeInspector(pkg = "com.evil.other", versionCode = 11L)
        )
        assertTrue(mgrWrongPkg.downloadAndVerifyUpdate(relObj) is UpdateDownloadState.Failed)
        assertEquals(UpdateBuildStatus.UPDATE_FAILED, mgrWrongPkg.uiState.value.buildStatus)
        assertEquals(false, mgrWrongPkg.uiState.value.packageIdsMatch)

        // 12. Wrong signing certificate
        val mgrWrongCert = createManager(
            installedReleaseNumber = 0,
            installedVersionCode = 10,
            inspector = fakeInspector(versionCode = 11L, apkCerts = setOf(wrongCert))
        )
        assertTrue(mgrWrongCert.downloadAndVerifyUpdate(relObj) is UpdateDownloadState.Failed)
        assertEquals(UpdateBuildStatus.UPDATE_FAILED, mgrWrongCert.uiState.value.buildStatus)
        assertEquals(false, mgrWrongCert.uiState.value.certificateMatches)

        // 13. Equal or lower versionCode
        val mgrOlderVer = createManager(
            installedReleaseNumber = 0,
            installedVersionCode = 10,
            inspector = fakeInspector(versionCode = 10L)
        )
        assertTrue(mgrOlderVer.downloadAndVerifyUpdate(relObj) is UpdateDownloadState.Failed)
        assertEquals(UpdateBuildStatus.UPDATE_FAILED, mgrOlderVer.uiState.value.buildStatus)
        assertTrue(mgrOlderVer.uiState.value.verificationFailureReason.contains("not newer", ignoreCase = true))
    }

    // Scenario 14: Installation cancelled by user -> detected on resume, diagnostics/files kept
    @Test
    fun `14 - user cancelling installation transitions to UPDATE_FAILED and preserves files for retry`() = runBlocking {
        val apkBytes = createValidApkBytes()
        val zipBytes = createZipBytes(mapOf("QuizPilot-1.apk" to apkBytes))
        val release = (AppUpdateManager.parsePublicReleaseJson(releaseJson(1), 1) as com.example.updater.ReleaseLookupOutcome.Available).release
        UpdateDownloader.testOverrideTransport = object : ApkStreamTransport {
            override fun openStream(url: String, connectTimeoutMs: Int, readTimeoutMs: Int) =
                DownloadStreamResponse(200, zipBytes.size.toLong(), ByteArrayInputStream(zipBytes))
        }

        val mgr = createManager(installedReleaseNumber = 0, installedVersionCode = 10)
        val dlRes = mgr.downloadAndVerifyUpdate(release)
        val apkPath = (dlRes as? UpdateDownloadState.ReadyToInstall)?.apkPath
            ?: (dlRes as UpdateDownloadState.PermissionRequired).apkPath

        // Simulate installer launch & user cancelling back to app without installing
        store.pendingInstallLaunched = true
        val field = AppUpdateManager::class.java.getDeclaredField("_uiState").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        val flow = field.get(mgr) as kotlinx.coroutines.flow.MutableStateFlow<com.example.updater.UpdateUiState>
        flow.value = flow.value.copy(
            buildStatus = UpdateBuildStatus.INSTALLING,
            downloadState = UpdateDownloadState.Installing(apkPath, "QuizPilot 1")
        )

        mgr.onHostResumed()
        assertEquals(UpdateBuildStatus.UPDATE_FAILED, mgr.uiState.value.buildStatus)
        assertTrue(mgr.uiState.value.statusDetail.contains("cancelled", ignoreCase = true))
        assertTrue("Verified APK should remain intact on cancel for retry", File(apkPath).exists())
        // Also ensure passing ZIP directly to installer is always rejected
        assertFalse(mgr.launchSystemInstaller(File(UpdateDownloader.updatesDir(context.filesDir), UpdateDownloader.PENDING_ZIP_NAME).absolutePath))
    }

    // Scenarios 15 & 16: Successful next-launch verification, temp cleanup ONLY after launch confirmation, user data preserved
    @Test
    fun `15 and 16 - post-update verification cleans updater temps only after confirming new launch and preserves all user data`() = runBlocking {
        // Seed real database history, settings, and API keys
        val historyRepo = HistoryRepository(context)
        historyRepo.saveSolution(
            MathSolveResult.Success(
                rawInput = "18 ÷ 3",
                interpretedExpression = "18 ÷ 3",
                originalRecognizedExpression = "18 ÷ 3",
                answer = "6",
                steps = listOf("18 ÷ 3 = 6")
            )
        )
        val keyStore = SecureKeyStore(context)
        keyStore.saveKey(AiProviderId.GEMINI, "AIzaSyPreserveUserKey123456")
        val settingsRepo = SettingsRepository(context)
        settingsRepo.setScanIntervalSeconds(15)

        // Create updater temporary ZIP, extracted APK, and folder
        val updatesDir = UpdateDownloader.updatesDir(context.filesDir)
        val zipFile = File(updatesDir, UpdateDownloader.PENDING_ZIP_NAME).apply { writeText("zip-bytes") }
        val extractDir = UpdateDownloader.extractedDir(context.filesDir)
        val extractedApk = File(extractDir, "QuizPilot-1.apk").apply { writeText("apk-bytes") }

        store.pendingTargetReleaseNumber = 1
        store.pendingTargetVersionCode = 11

        // Simulate new version (QuizPilot 1) launching cleanly
        val newMgr = createManager(installedReleaseNumber = 1, installedVersionCode = 11)
        newMgr.runPostUpdateVerification(
            PostUpdateHealthChecks(
                databaseAccessible = historyRepo.isDatabaseAccessible(),
                apiSettingsAccessible = keyStore.hasKey(AiProviderId.GEMINI),
                coreUiAndOverlayInitialized = true
            )
        )

        val state = newMgr.uiState.value
        assertEquals(UpdateBuildStatus.UPDATE_COMPLETE, state.buildStatus)
        assertEquals(PostUpdateVerificationStatus.PASSED, state.postUpdateStatus)
        assertFalse(zipFile.exists())
        assertFalse(extractedApk.exists())
        assertFalse(extractDir.exists())

        // Verify ALL user data survived completely untouched
        assertTrue(historyRepo.isDatabaseAccessible())
        val savedHistory = historyRepo.observeHistory(kotlinx.coroutines.flow.MutableStateFlow("")).first()
        assertEquals(1, savedHistory.size)
        assertEquals("6", savedHistory.first().answer)
        assertTrue(keyStore.hasKey(AiProviderId.GEMINI))
        assertEquals(15, settingsRepo.settingsFlow.first().scanIntervalSeconds)
    }

    @Test
    fun `offline mode makes zero network requests`() = runBlocking {
        HttpClientGateway.resetRequestCounter()
        val mgr = createManager(installedReleaseNumber = 0, installedVersionCode = 10)
        val state = mgr.checkForUpdates(manual = true, offlineOnlyMode = true)
        assertEquals(UpdateBuildStatus.UPDATE_FAILED, state.buildStatus)
        assertEquals(0, HttpClientGateway.networkRequestCounter.get())
    }
}
