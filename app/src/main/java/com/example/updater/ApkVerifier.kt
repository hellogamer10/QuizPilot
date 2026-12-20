package com.example.updater

import android.content.Context
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Build
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileInputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.util.zip.ZipFile

data class InspectedApkInfo(
    val packageName: String,
    val versionCode: Long,
    val versionName: String,
    val signingCertSha256Set: Set<String>,
    val signingHistorySha256Set: Set<String> = signingCertSha256Set,
    val signatureSchemes: String = ""
)

data class ApkVerificationDiagnostics(
    val installedCertSha256: String = "",
    val updateCertSha256: String = "",
    val apkExtracted: Boolean = false,
    val packageIdsMatch: Boolean? = null,
    val certificateMatches: Boolean? = null,
    val checksumStatus: String = "Not checked",
    val signatureSchemesDetected: String = "",
    val failureReason: String = ""
)

interface ApkArchiveInspector {
    fun inspectApk(apkFile: File): InspectedApkInfo?
    fun getInstalledSigningCertSha256Set(): Set<String>
    fun getInstalledSigningHistorySha256Set(): Set<String> = getInstalledSigningCertSha256Set()
}

sealed interface ApkVerificationResult {
    data class Valid(
        val sha256: String,
        val info: InspectedApkInfo,
        val diagnostics: ApkVerificationDiagnostics = ApkVerificationDiagnostics()
    ) : ApkVerificationResult

    data class Invalid(
        val errorCode: String,
        val reason: String,
        val diagnostics: ApkVerificationDiagnostics = ApkVerificationDiagnostics()
    ) : ApkVerificationResult
}

/**
 * Diagnostic reader for the APK Signing Block (v2 / v3 / v3.1) and v1 JAR signature entries.
 *
 * SECURITY: Certificates extracted here are strictly diagnostic. Trust decisions in [ApkVerifier]
 * always come from Android's official PackageManager signing verification APIs.
 */
object ApkSigningBlockDiagnostics {
    private val APK_SIG_BLOCK_MAGIC = "APK Sig Block 42".toByteArray(Charsets.US_ASCII)
    private const val APK_SIG_SCHEME_V2_ID = 0x7109871a
    private const val APK_SIG_SCHEME_V3_ID = 0xf05368c0.toInt()
    private const val APK_SIG_SCHEME_V31_ID = 0x1b93ad61
    private const val ZIP_EOCD_SIG = 0x06054b50
    private const val MAX_EOCD_SEARCH = 65536 + 22
    private const val MAX_BLOCK_SIZE_BYTES = 16L * 1024L * 1024L

    data class DiagnosticSigningReport(
        val schemesDetected: Set<String>,
        val v2OrV3CertSha256Set: Set<String>
    ) {
        val schemesLabel: String
            get() = if (schemesDetected.isEmpty()) "none" else schemesDetected.joinToString(", ")
    }

    fun inspect(apkFile: File): DiagnosticSigningReport {
        if (!apkFile.exists() || !apkFile.isFile || apkFile.length() < 64L) {
            return DiagnosticSigningReport(emptySet(), emptySet())
        }
        val schemes = linkedSetOf<String>()
        val certHashes = linkedSetOf<String>()

        runCatching {
            ZipFile(apkFile).use { zip ->
                val entries = zip.entries()
                while (entries.hasMoreElements()) {
                    val name = entries.nextElement().name.uppercase()
                    if (name.startsWith("META-INF/") &&
                        (name.endsWith(".RSA") || name.endsWith(".DSA") || name.endsWith(".EC"))
                    ) {
                        schemes.add("v1")
                        break
                    }
                }
            }
        }

        runCatching {
            RandomAccessFile(apkFile, "r").use { raf ->
                val fileSize = raf.length()
                val cdOffset = findCentralDirectoryOffset(raf, fileSize) ?: return@use
                if (cdOffset < 32L) return@use

                val footer = ByteArray(24)
                raf.seek(cdOffset - 24L)
                raf.readFully(footer)
                val footerBuf = ByteBuffer.wrap(footer).order(ByteOrder.LITTLE_ENDIAN)
                val sizeInFooter = footerBuf.long
                val magic = ByteArray(16)
                footerBuf.get(magic)
                if (!magic.contentEquals(APK_SIG_BLOCK_MAGIC)) return@use
                if (sizeInFooter < 24L || sizeInFooter > MAX_BLOCK_SIZE_BYTES) return@use

                val blockStart = cdOffset - sizeInFooter - 8L
                if (blockStart < 0L) return@use

                val blockBytes = ByteArray((sizeInFooter + 8L).toInt())
                raf.seek(blockStart)
                raf.readFully(blockBytes)
                val buf = ByteBuffer.wrap(blockBytes).order(ByteOrder.LITTLE_ENDIAN)
                val sizeInHeader = buf.long
                if (sizeInHeader != sizeInFooter) return@use

                val pairsEnd = blockBytes.size - 24
                while (buf.position() + 12 <= pairsEnd) {
                    val pairLen = buf.long
                    if (pairLen < 4L || pairLen > (pairsEnd - buf.position()).toLong()) break
                    val id = buf.int
                    val valueLen = (pairLen - 4L).toInt()
                    val valueBytes = ByteArray(valueLen)
                    buf.get(valueBytes)
                    when (id) {
                        APK_SIG_SCHEME_V2_ID -> {
                            schemes.add("v2")
                            certHashes.addAll(extractFirstLevelCertSha256(valueBytes))
                        }
                        APK_SIG_SCHEME_V3_ID -> {
                            schemes.add("v3")
                            certHashes.addAll(extractFirstLevelCertSha256(valueBytes))
                        }
                        APK_SIG_SCHEME_V31_ID -> {
                            schemes.add("v3.1")
                            certHashes.addAll(extractFirstLevelCertSha256(valueBytes))
                        }
                    }
                }
            }
        }

        return DiagnosticSigningReport(schemes, certHashes)
    }

    private fun findCentralDirectoryOffset(raf: RandomAccessFile, fileSize: Long): Long? {
        val searchSize = minOf(fileSize, MAX_EOCD_SEARCH.toLong()).toInt()
        val tail = ByteArray(searchSize)
        raf.seek(fileSize - searchSize)
        raf.readFully(tail)
        val buf = ByteBuffer.wrap(tail).order(ByteOrder.LITTLE_ENDIAN)
        for (i in searchSize - 22 downTo 0) {
            if (buf.getInt(i) == ZIP_EOCD_SIG) {
                val commentLen = buf.getShort(i + 20).toInt() and 0xFFFF
                if (i + 22 + commentLen == searchSize) {
                    return buf.getInt(i + 16).toLong() and 0xFFFFFFFFL
                }
            }
        }
        return null
    }

    private fun extractFirstLevelCertSha256(schemeValue: ByteArray): Set<String> {
        val result = linkedSetOf<String>()
        val cf = runCatching { CertificateFactory.getInstance("X.509") }.getOrNull() ?: return result
        val md = MessageDigest.getInstance("SHA-256")
        runCatching {
            val top = ByteBuffer.wrap(schemeValue).order(ByteOrder.LITTLE_ENDIAN)
            val signers = readLengthPrefixedSlice(top) ?: return@runCatching
            while (signers.remaining() >= 4) {
                val signer = readLengthPrefixedSlice(signers) ?: break
                val signedData = readLengthPrefixedSlice(signer) ?: break
                readLengthPrefixedSlice(signedData) ?: continue
                val certs = readLengthPrefixedSlice(signedData) ?: continue
                if (certs.remaining() >= 4) {
                    val certBytes = readLengthPrefixedBytes(certs) ?: continue
                    val cert = runCatching {
                        cf.generateCertificate(ByteArrayInputStream(certBytes)) as X509Certificate
                    }.getOrNull() ?: continue
                    md.reset()
                    result.add(md.digest(cert.encoded).joinToString("") { "%02x".format(it) })
                }
            }
        }
        return result
    }

    private fun readLengthPrefixedSlice(buf: ByteBuffer): ByteBuffer? {
        if (buf.remaining() < 4) return null
        val len = buf.int
        if (len < 0 || len > buf.remaining()) return null
        val slice = buf.slice().order(ByteOrder.LITTLE_ENDIAN)
        slice.limit(len)
        buf.position(buf.position() + len)
        return slice
    }

    private fun readLengthPrefixedBytes(buf: ByteBuffer): ByteArray? {
        if (buf.remaining() < 4) return null
        val len = buf.int
        if (len < 0 || len > buf.remaining()) return null
        val out = ByteArray(len)
        buf.get(out)
        return out
    }
}

/**
 * Verifies downloaded GitHub release ZIP archives and extracted APKs before Android
 * PackageInstaller is invoked:
 * 1. Validates ZIP archive checksum if published on the release (constant-time comparison).
 * 2. Confirms extracted APK exists and is a valid APK archive containing `AndroidManifest.xml`.
 * 3. Validates APK SHA-256 checksum if published on the release.
 * 4. Confirms APK package name matches the installed application ID.
 * 5. Confirms APK `versionCode` strictly exceeds the installed `versionCode`.
 * 6. Inspects the installed app's signing certificate via official Android PackageManager APIs
 *    and requires the update APK's signing identity (or Android-verified rotation history)
 *    to match. Never accepts arbitrary certificates or trusts unverified description strings alone.
 */
object ApkVerifier {

    fun computeSha256Hex(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        FileInputStream(file).use { input ->
            val buf = ByteArray(16 * 1024)
            while (true) {
                val read = input.read(buf)
                if (read <= 0) break
                digest.update(buf, 0, read)
            }
        }
        return digest.digest().toHexString()
    }

    fun constantTimeHexEquals(expectedHex: String, actualHex: String): Boolean {
        val a = normalizeHex(expectedHex).toByteArray(Charsets.UTF_8)
        val b = normalizeHex(actualHex).toByteArray(Charsets.UTF_8)
        return a.isNotEmpty() && b.isNotEmpty() && MessageDigest.isEqual(a, b)
    }

    fun normalizeHex(raw: String): String =
        raw.trim().lowercase().replace(":", "").replace("-", "").replace(" ", "")

    fun normalizeSet(values: Set<String>): Set<String> =
        values.map(::normalizeHex).filter { it.isNotBlank() }.toSet()

    fun matchesAnyConstantTime(candidateHex: String, allowedSet: Set<String>): Boolean {
        val normalized = normalizeHex(candidateHex)
        if (normalized.isBlank()) return false
        var matched = false
        for (allowed in allowedSet) {
            if (constantTimeHexEquals(allowed, normalized)) {
                matched = true
            }
        }
        return matched
    }

    fun formatCertsForDisplay(certs: Set<String>): String =
        certs.map(::normalizeHex).filter { it.isNotBlank() }.sorted().joinToString(", ")

    fun shortFingerprint(raw: String): String {
        val norm = normalizeHex(raw)
        return if (norm.length > 16) "${norm.take(8)}...${norm.takeLast(8)}" else norm.ifBlank { "unavailable" }
    }

    fun isValidZipApk(file: File): Boolean {
        if (!file.exists() || !file.isFile || file.length() < 64L) return false
        return runCatching {
            ZipFile(file).use { zip ->
                zip.getEntry("AndroidManifest.xml") != null
            }
        }.getOrDefault(false)
    }

    /**
     * Verifies the downloaded ZIP file. If [expectedZipSha256] is published (non-blank), enforces
     * an exact constant-time SHA-256 match. If blank, validates only that the ZIP file exists and
     * is a readable non-empty ZIP archive.
     */
    fun verifyZipChecksum(zipFile: File, expectedZipSha256: String): ApkVerificationResult.Invalid? {
        if (!zipFile.exists() || zipFile.length() == 0L) {
            return ApkVerificationResult.Invalid(
                "MISSING_ZIP",
                "Downloaded ZIP archive is missing or empty."
            )
        }
        val zipReadable = runCatching { ZipFile(zipFile).use { it.size() >= 0 } }.getOrDefault(false)
        if (!zipReadable) {
            return ApkVerificationResult.Invalid(
                "CORRUPTED_ZIP",
                "Downloaded file is not a valid ZIP archive."
            )
        }
        val trimmed = normalizeHex(expectedZipSha256)
        if (trimmed.isBlank()) {
            return null
        }
        if (!SourceChangeFilter.isValidSha256Hex(trimmed)) {
            return ApkVerificationResult.Invalid(
                "INVALID_ZIP_SHA",
                "Published ZIP SHA-256 checksum on release is malformed."
            )
        }
        val actualZipSha256 = runCatching { computeSha256Hex(zipFile) }.getOrNull()
            ?: return ApkVerificationResult.Invalid(
                "HASH_ERROR",
                "Could not compute SHA-256 of downloaded ZIP archive."
            )
        if (!constantTimeHexEquals(trimmed, actualZipSha256)) {
            return ApkVerificationResult.Invalid(
                "ZIP_CHECKSUM_MISMATCH",
                "Downloaded ZIP SHA-256 checksum did not match the published release checksum."
            )
        }
        return null
    }

    fun verifyDownloadedApk(
        apkFile: File,
        release: NumberedUpdateRelease,
        installedVersionCode: Long,
        expectedPackageName: String,
        inspector: ApkArchiveInspector,
        requireZipHeader: Boolean = true,
        apkExtracted: Boolean = true
    ): ApkVerificationResult {
        val installedActiveCerts = normalizeSet(inspector.getInstalledSigningCertSha256Set())
        val installedHistoryCerts = normalizeSet(inspector.getInstalledSigningHistorySha256Set())
        val installedLineage = installedActiveCerts + installedHistoryCerts
        val installedCertDisplay = formatCertsForDisplay(installedActiveCerts.ifEmpty { installedHistoryCerts })

        fun baseDiagnostics(
            updateCert: String = "",
            pkgMatch: Boolean? = null,
            certMatch: Boolean? = null,
            checksumStatus: String = "Pending",
            schemes: String = "",
            failure: String = ""
        ) = ApkVerificationDiagnostics(
            installedCertSha256 = installedCertDisplay,
            updateCertSha256 = updateCert,
            apkExtracted = apkExtracted,
            packageIdsMatch = pkgMatch,
            certificateMatches = certMatch,
            checksumStatus = checksumStatus,
            signatureSchemesDetected = schemes,
            failureReason = failure
        )

        if (!apkFile.exists() || apkFile.length() == 0L) {
            val reason = "Extracted APK file is missing or empty."
            return ApkVerificationResult.Invalid("MISSING_FILE", reason, baseDiagnostics(failure = reason))
        }

        if (requireZipHeader && !isValidZipApk(apkFile)) {
            val reason = "Extracted file is not a valid Android APK archive."
            return ApkVerificationResult.Invalid("CORRUPTED_APK", reason, baseDiagnostics(failure = reason))
        }

        val actualSha256 = runCatching { computeSha256Hex(apkFile) }.getOrNull()
            ?: run {
                val reason = "Could not compute SHA-256 of extracted APK."
                return ApkVerificationResult.Invalid("HASH_ERROR", reason, baseDiagnostics(failure = reason))
            }

        val publishedApkSha = normalizeHex(release.publishedApkSha256)
        val checksumLabel: String
        if (publishedApkSha.isNotBlank()) {
            if (!SourceChangeFilter.isValidSha256Hex(publishedApkSha)) {
                val reason = "Published APK SHA-256 checksum on release is malformed."
                return ApkVerificationResult.Invalid(
                    "INVALID_PUBLISHED_APK_SHA",
                    reason,
                    baseDiagnostics(checksumStatus = "Failed (malformed hash)", failure = reason)
                )
            }
            if (!constantTimeHexEquals(publishedApkSha, actualSha256)) {
                val reason = "Extracted APK SHA-256 checksum did not match the published release checksum."
                return ApkVerificationResult.Invalid(
                    "CHECKSUM_MISMATCH",
                    reason,
                    baseDiagnostics(checksumStatus = "Failed (checksum mismatch)", failure = reason)
                )
            }
            checksumLabel = "Verified (SHA-256 match)"
        } else {
            checksumLabel = "Not published (verified via signing cert)"
        }

        val blockDiag = ApkSigningBlockDiagnostics.inspect(apkFile)
        val apkInfo = inspector.inspectApk(apkFile)
            ?: run {
                val reason = "Android could not parse package metadata from the APK."
                return ApkVerificationResult.Invalid(
                    "UNREADABLE_APK",
                    reason,
                    baseDiagnostics(
                        updateCert = formatCertsForDisplay(blockDiag.v2OrV3CertSha256Set),
                        checksumStatus = checksumLabel,
                        schemes = blockDiag.schemesLabel,
                        failure = reason
                    )
                )
            }

        val detectedSchemes = apkInfo.signatureSchemes.ifBlank { blockDiag.schemesLabel }
        val pkgMatches = apkInfo.packageName == expectedPackageName
        val apkActiveCerts = normalizeSet(apkInfo.signingCertSha256Set)
        val apkHistoryCerts = normalizeSet(apkInfo.signingHistorySha256Set)
        val apkCertDisplay = formatCertsForDisplay(apkActiveCerts).ifBlank {
            formatCertsForDisplay(blockDiag.v2OrV3CertSha256Set)
        }

        if (!pkgMatches) {
            val reason = "APK package (${apkInfo.packageName}) does not match installed app ($expectedPackageName)."
            return ApkVerificationResult.Invalid(
                "PACKAGE_MISMATCH",
                reason,
                baseDiagnostics(
                    updateCert = apkCertDisplay,
                    pkgMatch = false,
                    checksumStatus = checksumLabel,
                    schemes = detectedSchemes,
                    failure = reason
                )
            )
        }

        if (apkInfo.versionCode <= installedVersionCode) {
            val reason = "Update APK versionCode (${apkInfo.versionCode}) is not newer than installed ($installedVersionCode)."
            return ApkVerificationResult.Invalid(
                "VERSION_NOT_NEWER",
                reason,
                baseDiagnostics(
                    updateCert = apkCertDisplay,
                    pkgMatch = true,
                    checksumStatus = checksumLabel,
                    schemes = detectedSchemes,
                    failure = reason
                )
            )
        }

        if (release.expectedVersionCode > 0 && apkInfo.versionCode != release.expectedVersionCode.toLong()) {
            val reason = "Update APK versionCode (${apkInfo.versionCode}) does not match expected release versionCode (${release.expectedVersionCode})."
            return ApkVerificationResult.Invalid(
                "VERSION_MISMATCH",
                reason,
                baseDiagnostics(
                    updateCert = apkCertDisplay,
                    pkgMatch = true,
                    checksumStatus = checksumLabel,
                    schemes = detectedSchemes,
                    failure = reason
                )
            )
        }

        if (installedLineage.isEmpty()) {
            val reason = "Could not inspect signing certificate of the installed QuizPilot application."
            return ApkVerificationResult.Invalid(
                "INSTALLED_SIGNATURE_UNREADABLE",
                reason,
                baseDiagnostics(
                    updateCert = apkCertDisplay,
                    pkgMatch = true,
                    certMatch = null,
                    checksumStatus = checksumLabel,
                    schemes = detectedSchemes,
                    failure = reason
                )
            )
        }

        if (apkActiveCerts.isEmpty()) {
            val blockHint = if (blockDiag.v2OrV3CertSha256Set.isNotEmpty()) {
                " Detected APK signing scheme(s): ${blockDiag.schemesLabel}; diagnostic cert: ${shortFingerprint(blockDiag.v2OrV3CertSha256Set.first())}."
            } else if (blockDiag.schemesDetected.isNotEmpty()) {
                " Detected scheme(s): ${blockDiag.schemesLabel}."
            } else {
                " No v1/v2/v3 APK signature block was detected."
            }
            val reason = "Could not read update APK signing certificate via Android PackageManager.$blockHint"
            return ApkVerificationResult.Invalid(
                "UPDATE_SIGNATURE_UNREADABLE",
                reason,
                baseDiagnostics(
                    updateCert = apkCertDisplay,
                    pkgMatch = true,
                    certMatch = null,
                    checksumStatus = checksumLabel,
                    schemes = detectedSchemes,
                    failure = reason
                )
            )
        }

        // Strict compatibility check anchored to the installed application's actual signing identity:
        // 1. Direct match: update APK's active signer matches installed current or historical signer.
        // 2. Rotation match: update APK's Android-verified signingCertificateHistory contains an installed signer.
        val directMatch = apkActiveCerts.any { matchesAnyConstantTime(it, installedLineage) }
        val rotationMatch = apkHistoryCerts.any { matchesAnyConstantTime(it, installedLineage) }
        if (!directMatch && !rotationMatch) {
            val updateShort = shortFingerprint(apkActiveCerts.first())
            val installedShort = shortFingerprint(installedActiveCerts.ifEmpty { installedHistoryCerts }.first())
            val reason = "Incompatible signing certificate: update APK ($updateShort) does not match installed QuizPilot certificate ($installedShort). Android will not allow updating without uninstalling and losing local data."
            return ApkVerificationResult.Invalid(
                "SIGNATURE_MISMATCH",
                reason,
                baseDiagnostics(
                    updateCert = formatCertsForDisplay(apkActiveCerts),
                    pkgMatch = true,
                    certMatch = false,
                    checksumStatus = checksumLabel,
                    schemes = detectedSchemes,
                    failure = reason
                )
            )
        }

        return ApkVerificationResult.Valid(
            sha256 = actualSha256,
            info = apkInfo,
            diagnostics = baseDiagnostics(
                updateCert = formatCertsForDisplay(apkActiveCerts),
                pkgMatch = true,
                certMatch = true,
                checksumStatus = checksumLabel,
                schemes = detectedSchemes,
                failure = ""
            )
        )
    }

    private fun ByteArray.toHexString(): String =
        joinToString("") { "%02x".format(it) }
}

class AndroidApkArchiveInspector(private val context: Context) : ApkArchiveInspector {

    @Suppress("DEPRECATION")
    override fun inspectApk(apkFile: File): InspectedApkInfo? {
        val pm = context.packageManager
        val pkgInfo = getArchivePackageInfo(pm, apkFile.absolutePath, primaryFlags())
            ?: if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                getArchivePackageInfo(pm, apkFile.absolutePath, PackageManager.GET_SIGNATURES)
            } else {
                null
            }
            ?: return null

        val versionCode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            pkgInfo.longVersionCode
        } else {
            pkgInfo.versionCode.toLong()
        }

        var (activeCerts, historyCerts) = extractCertSets(pkgInfo)
        if (activeCerts.isEmpty() && Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val legacyPkgInfo = getArchivePackageInfo(pm, apkFile.absolutePath, PackageManager.GET_SIGNATURES)
            if (legacyPkgInfo != null) {
                val legacy = extractLegacySignatures(legacyPkgInfo)
                activeCerts = legacy
                if (historyCerts.isEmpty()) historyCerts = legacy
            }
        }

        val blockDiag = ApkSigningBlockDiagnostics.inspect(apkFile)
        val resolvedPackageName = pkgInfo.packageName.takeIf { it.isNotBlank() } ?: return null
        return InspectedApkInfo(
            packageName = resolvedPackageName,
            versionCode = versionCode,
            versionName = pkgInfo.versionName ?: "",
            signingCertSha256Set = activeCerts,
            signingHistorySha256Set = if (historyCerts.isNotEmpty()) historyCerts else activeCerts,
            signatureSchemes = blockDiag.schemesLabel
        )
    }

    @Suppress("DEPRECATION")
    override fun getInstalledSigningCertSha256Set(): Set<String> =
        readInstalledCertSets().first

    @Suppress("DEPRECATION")
    override fun getInstalledSigningHistorySha256Set(): Set<String> =
        readInstalledCertSets().let { (active, history) -> if (history.isNotEmpty()) history else active }

    @Suppress("DEPRECATION")
    private fun readInstalledCertSets(): Pair<Set<String>, Set<String>> {
        val pm = context.packageManager
        val primary = getInstalledPackageInfo(pm, context.packageName, primaryFlags())
        var result = primary?.let(::extractCertSets) ?: (emptySet<String>() to emptySet())
        if (result.first.isEmpty() && Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val legacy = getInstalledPackageInfo(pm, context.packageName, PackageManager.GET_SIGNATURES)
            if (legacy != null) {
                val legacyCerts = extractLegacySignatures(legacy)
                result = legacyCerts to (if (result.second.isNotEmpty()) result.second else legacyCerts)
            }
        }
        return result
    }

    @Suppress("DEPRECATION")
    private fun primaryFlags(): Int = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
        PackageManager.GET_SIGNING_CERTIFICATES
    } else {
        PackageManager.GET_SIGNATURES
    }

    @Suppress("DEPRECATION")
    private fun getArchivePackageInfo(pm: PackageManager, path: String, flags: Int): PackageInfo? {
        return runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getPackageArchiveInfo(path, PackageManager.PackageInfoFlags.of(flags.toLong()))
            } else {
                pm.getPackageArchiveInfo(path, flags)
            }
        }.getOrNull()
    }

    @Suppress("DEPRECATION")
    private fun getInstalledPackageInfo(pm: PackageManager, packageName: String, flags: Int): PackageInfo? {
        return runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getPackageInfo(packageName, PackageManager.PackageInfoFlags.of(flags.toLong()))
            } else {
                pm.getPackageInfo(packageName, flags)
            }
        }.getOrNull()
    }

    @Suppress("DEPRECATION")
    private fun extractCertSets(pkgInfo: PackageInfo): Pair<Set<String>, Set<String>> {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val signingInfo = pkgInfo.signingInfo
            if (signingInfo != null) {
                val contents = signingInfo.apkContentsSigners?.mapNotNull { sig ->
                    runCatching { sig?.toByteArray() }.getOrNull()
                }.orEmpty()
                val history = signingInfo.signingCertificateHistory?.mapNotNull { sig ->
                    runCatching { sig?.toByteArray() }.getOrNull()
                }.orEmpty()

                val activeHashes = hashSignatures(contents.ifEmpty { history })
                val historyHashes = hashSignatures(history.ifEmpty { contents })
                if (activeHashes.isNotEmpty() || historyHashes.isNotEmpty()) {
                    return activeHashes to historyHashes
                }
            }
        }
        val legacy = extractLegacySignatures(pkgInfo)
        return legacy to legacy
    }

    @Suppress("DEPRECATION")
    private fun extractLegacySignatures(pkgInfo: PackageInfo): Set<String> {
        val raw = pkgInfo.signatures?.mapNotNull { sig ->
            runCatching { sig?.toByteArray() }.getOrNull()
        }.orEmpty()
        return hashSignatures(raw)
    }

    private fun hashSignatures(sigBytesList: List<ByteArray>): Set<String> {
        if (sigBytesList.isEmpty()) return emptySet()
        val md = MessageDigest.getInstance("SHA-256")
        return sigBytesList.mapNotNull { bytes ->
            if (bytes.isEmpty()) return@mapNotNull null
            md.reset()
            md.digest(bytes).joinToString("") { "%02x".format(it) }
        }.toSet()
    }
}
