package com.questcast.app.update

import com.questcast.app.BuildConfig
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.Locale

data class UpdateArtifact(
    val versionName: String,
    val versionCode: Int,
    val releaseNotes: String,
    val downloadUrl: String,
    val sha256: String,
    val mandatory: Boolean = false
)

data class UpdateCheckResult(
    val hasUpdate: Boolean,
    val currentVersionName: String,
    val currentVersionCode: Int,
    val latest: UpdateArtifact? = null,
    val errorMessage: String? = null
)

object UpdateChecker {
    private const val CONNECT_TIMEOUT_MS = 6_000
    private const val READ_TIMEOUT_MS = 10_000
    private const val DOWNLOAD_READ_TIMEOUT_MS = 30_000
    private const val MAX_MANIFEST_BYTES = 256 * 1024
    private val SHA256_HEX_REGEX = Regex("^[a-f0-9]{64}$")

    fun parseAndroidManifest(jsonString: String): UpdateArtifact? {
        if (jsonString.isBlank()) return null
        return try {
            val root = JSONObject(jsonString)
            val node = root.optJSONObject("android") ?: root
            val versionName = node.optString("versionName", node.optString("version", "")).trim()
            val versionCode = node.optInt("versionCode", 0)
            val releaseNotes = node.optString("releaseNotes", node.optString("notes", "")).trim()
            val downloadUrl = node.optString("downloadUrl", node.optString("url", "")).trim()
            val sha256 = node.optString("sha256", "").trim().lowercase(Locale.US)
            val mandatory = node.optBoolean("mandatory", false)
            if (versionName.isEmpty() || downloadUrl.isEmpty()) {
                null
            } else {
                UpdateArtifact(
                    versionName = versionName,
                    versionCode = versionCode,
                    releaseNotes = releaseNotes,
                    downloadUrl = downloadUrl,
                    sha256 = sha256,
                    mandatory = mandatory
                )
            }
        } catch (_: Exception) {
            null
        }
    }

    fun isNewerVersion(
        currentCode: Int,
        currentName: String,
        remoteCode: Int,
        remoteName: String
    ): Boolean {
        if (remoteCode > 0 && currentCode > 0 && remoteCode != currentCode) {
            return remoteCode > currentCode
        }
        return compareSemver(remoteName, currentName) > 0
    }

    fun compareSemver(a: String, b: String): Int {
        val partsA = parseSemverParts(a)
        val partsB = parseSemverParts(b)
        val len = maxOf(partsA.size, partsB.size)
        for (i in 0 until len) {
            val va = partsA.getOrElse(i) { 0 }
            val vb = partsB.getOrElse(i) { 0 }
            if (va != vb) return va.compareTo(vb)
        }
        return 0
    }

    private fun parseSemverParts(raw: String): List<Int> {
        val cleaned = raw.trim().removePrefix("v").removePrefix("V")
            .substringBefore('-')
            .substringBefore('+')
        if (cleaned.isEmpty()) return listOf(0)
        return cleaned.split('.').map { seg ->
            val digits = seg.takeWhile { it.isDigit() }
            digits.toIntOrNull() ?: 0
        }
    }

    fun validateDownloadUrl(url: String, allowInsecureHttp: Boolean = false): Boolean {
        val trimmed = url.trim()
        if (trimmed.isEmpty()) return false
        return try {
            val uri = URI(trimmed)
            val scheme = uri.scheme?.lowercase(Locale.US) ?: return false
            val host = uri.host?.trim()?.removePrefix("[")?.removeSuffix("]")?.lowercase(Locale.US).orEmpty()
            if (host.isEmpty()) return false
            when (scheme) {
                "https" -> true
                "http" -> allowInsecureHttp || isLoopbackHost(host)
                else -> false
            }
        } catch (_: Exception) {
            false
        }
    }

    private fun isLoopbackHost(normalizedHost: String): Boolean {
        return normalizedHost == "127.0.0.1" ||
            normalizedHost == "localhost" ||
            normalizedHost == "::1" ||
            normalizedHost == "0:0:0:0:0:0:0:1"
    }

    fun computeSha256(inputStream: InputStream): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(16 * 1024)
        while (true) {
            val read = inputStream.read(buffer)
            if (read == -1) break
            digest.update(buffer, 0, read)
        }
        return bytesToHexLower(digest.digest())
    }

    fun verifySha256(actualHex: String, expectedHex: String): Boolean {
        val actual = actualHex.trim().lowercase(Locale.US)
        val expected = expectedHex.trim().lowercase(Locale.US)
        if (!SHA256_HEX_REGEX.matches(actual) || !SHA256_HEX_REGEX.matches(expected)) {
            return false
        }
        return MessageDigest.isEqual(
            actual.toByteArray(StandardCharsets.US_ASCII),
            expected.toByteArray(StandardCharsets.US_ASCII)
        )
    }

    fun checkForUpdate(
        manifestUrl: String,
        currentVersionName: String = BuildConfig.VERSION_NAME,
        currentVersionCode: Int = BuildConfig.VERSION_CODE,
        allowInsecureHttp: Boolean = false
    ): UpdateCheckResult {
        val trimmedUrl = manifestUrl.trim()
        if (trimmedUrl.isEmpty()) {
            return UpdateCheckResult(
                hasUpdate = false,
                currentVersionName = currentVersionName,
                currentVersionCode = currentVersionCode,
                errorMessage = "Update manifest URL is not configured"
            )
        }
        if (!validateDownloadUrl(trimmedUrl, allowInsecureHttp = allowInsecureHttp)) {
            return UpdateCheckResult(
                hasUpdate = false,
                currentVersionName = currentVersionName,
                currentVersionCode = currentVersionCode,
                errorMessage = "Invalid or non-HTTPS update manifest URL"
            )
        }

        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(trimmedUrl).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                instanceFollowRedirects = true
                setRequestProperty("Accept", "application/json")
            }
            val code = conn.responseCode
            if (code !in 200..299) {
                return UpdateCheckResult(
                    hasUpdate = false,
                    currentVersionName = currentVersionName,
                    currentVersionCode = currentVersionCode,
                    errorMessage = "HTTP $code"
                )
            }
            val body = conn.inputStream.use { stream ->
                val bytes = stream.readBytes()
                if (bytes.size > MAX_MANIFEST_BYTES) {
                    throw IOException("Manifest exceeds maximum size")
                }
                String(bytes, StandardCharsets.UTF_8)
            }
            val artifact = parseAndroidManifest(body)
                ?: return UpdateCheckResult(
                    hasUpdate = false,
                    currentVersionName = currentVersionName,
                    currentVersionCode = currentVersionCode,
                    errorMessage = "Invalid update manifest format"
                )
            if (!validateDownloadUrl(artifact.downloadUrl, allowInsecureHttp = allowInsecureHttp)) {
                return UpdateCheckResult(
                    hasUpdate = false,
                    currentVersionName = currentVersionName,
                    currentVersionCode = currentVersionCode,
                    errorMessage = "Rejected unsafe or non-HTTPS download URL"
                )
            }
            val hasNewer = isNewerVersion(
                currentCode = currentVersionCode,
                currentName = currentVersionName,
                remoteCode = artifact.versionCode,
                remoteName = artifact.versionName
            )
            UpdateCheckResult(
                hasUpdate = hasNewer,
                currentVersionName = currentVersionName,
                currentVersionCode = currentVersionCode,
                latest = artifact
            )
        } catch (e: Exception) {
            UpdateCheckResult(
                hasUpdate = false,
                currentVersionName = currentVersionName,
                currentVersionCode = currentVersionCode,
                errorMessage = e.message ?: "Network error"
            )
        } finally {
            conn?.disconnect()
        }
    }

    fun downloadAndVerifyApk(
        artifact: UpdateArtifact,
        destDir: File,
        allowInsecureHttp: Boolean = false,
        onProgress: (downloadedBytes: Long, totalBytes: Long) -> Unit = { _, _ -> }
    ): Result<File> {
        if (!validateDownloadUrl(artifact.downloadUrl, allowInsecureHttp = allowInsecureHttp)) {
            return Result.failure(IllegalArgumentException("Unsafe or non-HTTPS download URL: ${artifact.downloadUrl}"))
        }
        val normalizedExpected = artifact.sha256.trim().lowercase(Locale.US)
        if (!SHA256_HEX_REGEX.matches(normalizedExpected)) {
            return Result.failure(IllegalArgumentException("Missing or invalid SHA-256 checksum"))
        }

        if (!destDir.exists() && !destDir.mkdirs()) {
            return Result.failure(IOException("Unable to create update directory"))
        }
        val safeVersion = artifact.versionName.replace(Regex("[^A-Za-z0-9._-]"), "_")
        val destFile = File(destDir, "questcast-update-${artifact.versionCode}-$safeVersion.apk")

        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(artifact.downloadUrl).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = DOWNLOAD_READ_TIMEOUT_MS
                instanceFollowRedirects = true
            }
            val code = conn.responseCode
            if (code !in 200..299) {
                return Result.failure(IOException("Download failed: HTTP $code"))
            }
            val totalBytes = conn.contentLengthLong
            conn.inputStream.use { input ->
                verifyAndSaveApkStream(
                    inputStream = input,
                    expectedSha256 = normalizedExpected,
                    destFile = destFile,
                    totalBytes = totalBytes,
                    onProgress = onProgress
                )
            }
        } catch (e: Exception) {
            if (destFile.exists()) destFile.delete()
            Result.failure(e)
        } finally {
            conn?.disconnect()
        }
    }

    fun verifyAndSaveApkStream(
        inputStream: InputStream,
        expectedSha256: String,
        destFile: File,
        totalBytes: Long = -1L,
        onProgress: (downloadedBytes: Long, totalBytes: Long) -> Unit = { _, _ -> }
    ): Result<File> {
        val normalizedExpected = expectedSha256.trim().lowercase(Locale.US)
        if (!SHA256_HEX_REGEX.matches(normalizedExpected)) {
            return Result.failure(IllegalArgumentException("Missing or invalid SHA-256 checksum"))
        }
        destFile.parentFile?.let { parent ->
            if (!parent.exists()) parent.mkdirs()
        }
        return try {
            val digest = MessageDigest.getInstance("SHA-256")
            var downloaded = 0L
            FileOutputStream(destFile).use { out ->
                val buf = ByteArray(16 * 1024)
                var lastReportMs = 0L
                while (true) {
                    val n = inputStream.read(buf)
                    if (n == -1) break
                    out.write(buf, 0, n)
                    digest.update(buf, 0, n)
                    downloaded += n
                    val now = System.currentTimeMillis()
                    if (now - lastReportMs >= 80L || (totalBytes > 0L && downloaded >= totalBytes)) {
                        lastReportMs = now
                        onProgress(downloaded, totalBytes)
                    }
                }
                out.flush()
            }
            onProgress(downloaded, totalBytes)

            val actualHex = bytesToHexLower(digest.digest())
            if (!verifySha256(actualHex, normalizedExpected)) {
                if (destFile.exists()) destFile.delete()
                return Result.failure(SecurityException("SHA-256 verification failed"))
            }
            Result.success(destFile)
        } catch (e: Exception) {
            if (destFile.exists()) destFile.delete()
            Result.failure(e)
        }
    }

    private fun bytesToHexLower(bytes: ByteArray): String {
        val sb = StringBuilder(bytes.size * 2)
        for (b in bytes) {
            sb.append(String.format(Locale.US, "%02x", b))
        }
        return sb.toString()
    }
}
