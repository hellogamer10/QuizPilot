package com.example

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.knowledge.HttpClientGateway
import com.example.knowledge.HttpResponseData
import com.example.knowledge.HttpTransport
import com.example.knowledge.NetworkConnectivityMonitor
import com.example.updater.AndroidApkArchiveInspector
import com.example.updater.ApkArchiveInspector
import com.example.updater.ApkSigningBlockDiagnostics
import com.example.updater.ApkStreamTransport
import com.example.updater.ApkVerificationResult
import com.example.updater.ApkVerifier
import com.example.updater.AppUpdateManager
import com.example.updater.DownloadStreamResponse
import com.example.updater.InspectedApkInfo
import com.example.updater.NumberedUpdateRelease
import com.example.updater.SafeExtractResult
import com.example.updater.SafeZipExtractor
import com.example.updater.UpdateBuildStatus
import com.example.updater.UpdateDownloadState
import com.example.updater.UpdateDownloader
import com.example.updater.UpdateStateStore
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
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

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ApkSigningVerificationTest {

    private lateinit var context: Context
    private lateinit var store: UpdateStateStore

    private val localInstalledCert = "e4813809beff1007f622508066b2ec1e675ea4b7faabac770c8a4aa6e146a83e"
    private val mismatchedCert = "8887a0e1113d5f7c0a0a0a79255b680157820cc44711d5c07db36bd2f522b63a"
    private val rotatedNewCert = "1234567890abcdef1234567890abcdef1234567890abcdef1234567890abcdef"
    private val trustedZipUrl = "https://github.com/hellogamer10/QuizPilot/releases/download/quizpilot-1/QuizPilot-1.zip"

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        context.getSharedPreferences(UpdateStateStore.PREFS_NAME, Context.MODE_PRIVATE).edit().clear().commit()
        File(context.filesDir, UpdateDownloader.UPDATES_DIR_NAME).deleteRecursively()
        store = UpdateStateStore(context)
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

    private fun createMinimalApkBytes(): ByteArray {
        val baos = ByteArrayOutputStream()
        ZipOutputStream(baos).use { zip ->
            zip.putNextEntry(ZipEntry("AndroidManifest.xml"))
            zip.write(ByteArray(256) { 0x41 })
            zip.closeEntry()
            zip.putNextEntry(ZipEntry("classes.dex"))
            zip.write(ByteArray(128) { 0x10 })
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

    private fun releaseFor(
        apkBytes: ByteArray? = null,
        zipBytes: ByteArray? = null,
        releaseNumber: Int = 1,
        expectedVersionCode: Int = 11
    ) = NumberedUpdateRelease(
        releaseNumber = releaseNumber,
        tagName = "quizpilot-$releaseNumber",
        releaseName = "QuizPilot $releaseNumber",
        zipAssetName = "QuizPilot-$releaseNumber.zip",
        zipDownloadUrl = trustedZipUrl,
        publishedZipSha256 = zipBytes?.let(::sha256).orEmpty(),
        publishedApkSha256 = apkBytes?.let(::sha256).orEmpty(),
        expectedVersionCode = expectedVersionCode
    )

    private fun fakeInspector(
        pkg: String = context.packageName,
        versionCode: Long = 11L,
        versionName: String = "1.0",
        apkCerts: Set<String> = setOf(localInstalledCert),
        apkHistory: Set<String> = apkCerts,
        installedCerts: Set<String> = setOf(localInstalledCert),
        installedHistory: Set<String> = installedCerts,
        schemes: String = "v2"
    ) = object : ApkArchiveInspector {
        override fun inspectApk(apkFile: File): InspectedApkInfo =
            InspectedApkInfo(pkg, versionCode, versionName, apkCerts, apkHistory, schemes)

        override fun getInstalledSigningCertSha256Set(): Set<String> = installedCerts
        override fun getInstalledSigningHistorySha256Set(): Set<String> = installedHistory
    }

    @Test
    fun `diagnostic APK signing block inspector safely handles built APK when present and v1 entry`() {
        val realApk = listOf(
            File("build/outputs/apk/debug/app-debug.apk"),
            File("app/build/outputs/apk/debug/app-debug.apk")
        ).firstOrNull { it.exists() }
        if (realApk != null) {
            val report = ApkSigningBlockDiagnostics.inspect(realApk)
            assertTrue("Expected v2 signature scheme on built APK", "v2" in report.schemesDetected)
            val info = AndroidApkArchiveInspector(context).inspectApk(realApk)
            if (info != null) {
                assertEquals("com.aistudio.mathpilot.x9k4mq", info.packageName)
            }
        }

        // Also test v1 detection deterministically without requiring prebuilt APK
        val v1Apk = File(UpdateDownloader.updatesDir(context.filesDir), "v1.apk").apply {
            writeBytes(
                createZipBytes(
                    mapOf(
                        "AndroidManifest.xml" to ByteArray(64) { 0x01 },
                        "META-INF/CERT.RSA" to ByteArray(32) { 0x02 }
                    )
                )
            )
        }
        val diag = ApkSigningBlockDiagnostics.inspect(v1Apk)
        assertTrue("v1" in diag.schemesDetected)
    }

    @Test
    fun `matching certificate with colon uppercase and whitespace formatting passes even without published checksum`() {
        val apkBytes = createMinimalApkBytes()
        val apkFile = File(UpdateDownloader.updatesDir(context.filesDir), "match.apk").apply { writeBytes(apkBytes) }
        val colonUpperCert = localInstalledCert.chunked(2).joinToString(":") { it.uppercase() }
        val release = releaseFor(apkBytes = null, zipBytes = null) // no checksum published

        val res = ApkVerifier.verifyDownloadedApk(
            apkFile = apkFile,
            release = release,
            installedVersionCode = 10L,
            expectedPackageName = context.packageName,
            inspector = fakeInspector(apkCerts = setOf("  $colonUpperCert  "), installedCerts = setOf(localInstalledCert))
        )
        assertTrue("Expected Valid result, got $res", res is ApkVerificationResult.Valid)
        val diag = (res as ApkVerificationResult.Valid).diagnostics
        assertEquals(localInstalledCert, diag.installedCertSha256)
        assertEquals(localInstalledCert, diag.updateCertSha256)
        assertEquals(true, diag.packageIdsMatch)
        assertEquals(true, diag.certificateMatches)
        assertEquals("", diag.failureReason)
    }

    @Test
    fun `mismatched certificate is strictly rejected and never trusts untrusted release description text`() {
        val apkBytes = createMinimalApkBytes()
        val apkFile = File(UpdateDownloader.updatesDir(context.filesDir), "remote_mismatch.apk").apply { writeBytes(apkBytes) }
        // Attacker notes might claim their cert is trusted — verifier ignores notes and uses installed cert
        val release = releaseFor(apkBytes = apkBytes).copy(
            releaseNotes = "Trusted Signing Cert: $mismatchedCert"
        )

        val res = ApkVerifier.verifyDownloadedApk(
            apkFile = apkFile,
            release = release,
            installedVersionCode = 10L,
            expectedPackageName = context.packageName,
            inspector = fakeInspector(
                apkCerts = setOf(mismatchedCert),
                installedCerts = setOf(localInstalledCert)
            )
        )
        assertTrue("Expected Invalid result, got $res", res is ApkVerificationResult.Invalid)
        val invalid = res as ApkVerificationResult.Invalid
        assertEquals("SIGNATURE_MISMATCH", invalid.errorCode)
        assertEquals(localInstalledCert, invalid.diagnostics.installedCertSha256)
        assertEquals(mismatchedCert, invalid.diagnostics.updateCertSha256)
        assertEquals(true, invalid.diagnostics.packageIdsMatch)
        assertEquals(false, invalid.diagnostics.certificateMatches)
        assertTrue(invalid.diagnostics.failureReason.contains("e4813809"))
        assertTrue(invalid.diagnostics.failureReason.contains("8887a0e1"))
    }

    @Test
    fun `legitimate signing certificate rotation via Android signing history succeeds`() {
        val apkBytes = createMinimalApkBytes()
        val apkFile = File(UpdateDownloader.updatesDir(context.filesDir), "rotated.apk").apply { writeBytes(apkBytes) }
        val release = releaseFor(apkBytes = apkBytes)

        val res = ApkVerifier.verifyDownloadedApk(
            apkFile = apkFile,
            release = release,
            installedVersionCode = 10L,
            expectedPackageName = context.packageName,
            inspector = fakeInspector(
                apkCerts = setOf(rotatedNewCert),
                apkHistory = setOf(localInstalledCert, rotatedNewCert),
                installedCerts = setOf(localInstalledCert),
                schemes = "v3"
            )
        )
        assertTrue("Expected Valid rotation result, got $res", res is ApkVerificationResult.Valid)
        val diag = (res as ApkVerificationResult.Valid).diagnostics
        assertEquals(true, diag.certificateMatches)
        assertEquals("v3", diag.signatureSchemesDetected)
    }

    @Test
    fun `unreadable update signature vs unreadable installed signature produce distinct error codes`() {
        val apkBytes = createMinimalApkBytes()
        val apkFile = File(UpdateDownloader.updatesDir(context.filesDir), "nosig.apk").apply { writeBytes(apkBytes) }
        val release = releaseFor(apkBytes = apkBytes)

        val updateMissing = ApkVerifier.verifyDownloadedApk(
            apkFile = apkFile,
            release = release,
            installedVersionCode = 10L,
            expectedPackageName = context.packageName,
            inspector = fakeInspector(apkCerts = emptySet(), installedCerts = setOf(localInstalledCert))
        )
        assertTrue(updateMissing is ApkVerificationResult.Invalid)
        assertEquals("UPDATE_SIGNATURE_UNREADABLE", (updateMissing as ApkVerificationResult.Invalid).errorCode)
        assertNull(updateMissing.diagnostics.certificateMatches)

        val installedMissing = ApkVerifier.verifyDownloadedApk(
            apkFile = apkFile,
            release = release,
            installedVersionCode = 10L,
            expectedPackageName = context.packageName,
            inspector = fakeInspector(apkCerts = setOf(localInstalledCert), installedCerts = emptySet())
        )
        assertTrue(installedMissing is ApkVerificationResult.Invalid)
        assertEquals("INSTALLED_SIGNATURE_UNREADABLE", (installedMissing as ApkVerificationResult.Invalid).errorCode)
    }

    @Test
    fun `download pipeline reports full signing diagnostics on certificate mismatch`() = runBlocking {
        val apkBytes = createMinimalApkBytes()
        val zipBytes = createZipBytes(mapOf("QuizPilot-1.apk" to apkBytes))
        val releaseJson = """
            {
              "tag_name": "quizpilot-1",
              "name": "QuizPilot 1",
              "draft": false,
              "body": "VersionCode: 11\nZIP SHA-256: ${sha256(zipBytes)}\nAPK SHA-256: ${sha256(apkBytes)}",
              "assets": [
                {
                  "name": "QuizPilot-1.zip",
                  "size": ${zipBytes.size},
                  "browser_download_url": "$trustedZipUrl"
                }
              ]
            }
        """.trimIndent()
        HttpClientGateway.testOverrideTransport = object : HttpTransport {
            override fun get(url: String, headers: Map<String, String>, connectTimeoutMs: Int, readTimeoutMs: Int): HttpResponseData =
                HttpResponseData(200, releaseJson)

            override fun postJson(url: String, jsonBody: String, headers: Map<String, String>, connectTimeoutMs: Int, readTimeoutMs: Int): HttpResponseData =
                HttpResponseData(404, "{}")
        }
        UpdateDownloader.testOverrideTransport = object : ApkStreamTransport {
            override fun openStream(url: String, connectTimeoutMs: Int, readTimeoutMs: Int): DownloadStreamResponse =
                DownloadStreamResponse(200, zipBytes.size.toLong(), ByteArrayInputStream(zipBytes))
        }

        val mgr = AppUpdateManager(
            context = context,
            store = store,
            inspector = fakeInspector(
                apkCerts = setOf(mismatchedCert),
                installedCerts = setOf(localInstalledCert)
            ),
            installedVersionCode = 10,
            installedVersionName = "0.0",
            installedReleaseNumber = 0
        )

        val checkState = mgr.checkForUpdates(manual = true, offlineOnlyMode = false)
        assertEquals(UpdateBuildStatus.UPDATE_AVAILABLE, checkState.buildStatus)

        val dlResult = mgr.downloadAndVerifyUpdate(checkState.availableRelease!!)
        assertTrue(dlResult is UpdateDownloadState.Failed)
        val after = mgr.uiState.value
        assertEquals(UpdateBuildStatus.UPDATE_FAILED, after.buildStatus)
        assertEquals(true, after.apkExtracted)
        assertEquals(true, after.packageIdsMatch)
        assertEquals(false, after.certificateMatches)
        assertEquals(localInstalledCert, after.installedCertSha256)
        assertEquals(mismatchedCert, after.updateCertSha256)
        assertTrue(after.signingVerificationStatus.contains("FAILED (SIGNATURE_MISMATCH)"))
    }

    @Test
    fun `SafeZipExtractor verifies single APK enforcement`() {
        val dir = UpdateDownloader.updatesDir(context.filesDir)
        val validApk = createMinimalApkBytes()
        val oneApkZip = File(dir, "one.zip").apply {
            writeBytes(createZipBytes(mapOf("QuizPilot-1.apk" to validApk)))
        }
        val res = SafeZipExtractor.extractSingleApk(oneApkZip, UpdateDownloader.extractedDir(context.filesDir))
        assertTrue(res is SafeExtractResult.Success)
    }
}
