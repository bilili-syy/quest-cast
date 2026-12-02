package com.questcast.app.diag

import java.io.File
import java.nio.charset.StandardCharsets
import java.text.SimpleDateFormat
import java.util.ArrayDeque
import java.util.Date
import java.util.Locale
import java.util.TimeZone

class AppDiagnosticsLog(
    private val maxEntries: Int = DEFAULT_MAX_ENTRIES
) {
    private val lock = Any()
    private val buffer = ArrayDeque<String>(maxEntries.coerceAtLeast(1))

    fun log(tag: String, msg: String, timestampMs: Long = System.currentTimeMillis()) {
        val safeTag = tag.trim().ifBlank { "APP" }
        val redacted = redactSecrets(msg)
        val line = "${formatTimestamp(timestampMs)} [$safeTag] $redacted"
        synchronized(lock) {
            while (buffer.size >= maxEntries.coerceAtLeast(1)) {
                buffer.removeFirst()
            }
            buffer.addLast(line)
        }
    }

    fun entryCount(): Int = synchronized(lock) { buffer.size }

    fun getEntries(): List<String> = synchronized(lock) { buffer.toList() }

    fun clear() = synchronized(lock) { buffer.clear() }

    fun exportSnapshot(
        appVersion: String,
        versionCode: Int,
        deviceProfile: String,
        buildCommit: String = ""
    ): String {
        val snapshotLines = synchronized(lock) { buffer.toList() }
        val commitSuffix = if (buildCommit.isNotBlank()) " ($buildCommit)" else ""
        return buildString {
            appendLine("=== StarLink Cast / QuestLinkCast Android Diagnostics ===")
            appendLine("Generated: ${formatTimestamp(System.currentTimeMillis())}")
            appendLine("App Version: $appVersion ($versionCode)$commitSuffix")
            appendLine("Device Profile: ${redactSecrets(deviceProfile)}")
            appendLine("Log Entries: ${snapshotLines.size} / $maxEntries")
            appendLine("---------------------------------------------------------")
            for (line in snapshotLines) {
                appendLine(line)
            }
        }
    }

    fun exportToFile(
        destDir: File,
        appVersion: String,
        versionCode: Int,
        deviceProfile: String,
        buildCommit: String = ""
    ): File {
        if (!destDir.exists()) {
            destDir.mkdirs()
        }
        val file = File(destDir, EXPORT_FILE_NAME)
        val content = exportSnapshot(appVersion, versionCode, deviceProfile, buildCommit)
        file.writeText(content, StandardCharsets.UTF_8)
        return file
    }

    companion object {
        const val DEFAULT_MAX_ENTRIES = 500
        const val EXPORT_FILE_NAME = "questcast-android-logs.txt"

        private val TOKEN_PATTERN = Regex("qc_tok_[A-Za-z0-9_\\-]+", RegexOption.IGNORE_CASE)
        private val SECRET_PATTERN = Regex("qc_sec_[A-Za-z0-9_\\-]+", RegexOption.IGNORE_CASE)
        private val HEADER_TOKEN_PATTERN = Regex("(X-Cast-Token\\s*[:=]\\s*)[^\\s,;\"']+", RegexOption.IGNORE_CASE)
        private val JSON_SECRET_PATTERN = Regex("(\"(?:token|sessionToken|deviceSecret|pin)\"\\s*:\\s*\")[^\"]+\"", RegexOption.IGNORE_CASE)
        private val QUERY_SECRET_PATTERN = Regex("((?:token|pin)=)[^&\\s]+", RegexOption.IGNORE_CASE)
        private val SIX_DIGIT_PIN_PATTERN = Regex("(?<!\\d)\\d{6}(?!\\d)")

        fun redactSecrets(input: String): String {
            var out = input
            out = TOKEN_PATTERN.replace(out, "qc_tok_***REDACTED***")
            out = SECRET_PATTERN.replace(out, "qc_sec_***REDACTED***")
            out = HEADER_TOKEN_PATTERN.replace(out, "$1***REDACTED***")
            out = JSON_SECRET_PATTERN.replace(out, "$1***REDACTED***\"")
            out = QUERY_SECRET_PATTERN.replace(out, "$1***REDACTED***")
            out = SIX_DIGIT_PIN_PATTERN.replace(out, "******")
            return out
        }

        private fun formatTimestamp(ms: Long): String {
            val sdf = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US)
            sdf.timeZone = TimeZone.getTimeZone("UTC")
            return sdf.format(Date(ms))
        }
    }
}
