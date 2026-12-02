package com.questcast.app.handoff

import com.questcast.app.protocol.FileTransferEntry
import org.json.JSONArray
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Locale

/**
 * Pure JVM-testable LAN file & APK transfer store with streaming SHA-256 verification,
 * strict filename sanitization, and persistent JSON metadata index.
 */
class FileTransferStore(
    private val rootDir: File,
    private val maxFileBytes: Long = DEFAULT_MAX_FILE_BYTES,
    private val maxTotalBytes: Long = DEFAULT_MAX_TOTAL_BYTES
) {
    private val lock = Any()
    private val filesDir = File(rootDir, "files")
    private val indexFile = File(rootDir, "index.json")
    private val random = SecureRandom()

    private data class StoredRecord(
        val entry: FileTransferEntry,
        val diskFileName: String
    )

    private val records = LinkedHashMap<String, StoredRecord>()

    init {
        synchronized(lock) {
            filesDir.mkdirs()
            loadIndexLocked()
        }
    }

    fun getTotalStoredBytes(): Long = synchronized(lock) {
        getTotalStoredBytesLocked()
    }

    private fun getTotalStoredBytesLocked(): Long {
        var total = 0L
        for (rec in records.values) {
            total += rec.entry.sizeBytes.coerceAtLeast(0L)
        }
        return total
    }

    fun saveUpload(
        rawFileName: String,
        sourceDevice: String,
        inputStream: InputStream,
        contentLength: Long = -1L,
        maxBytes: Long = maxFileBytes,
        nowMs: Long = System.currentTimeMillis()
    ): FileTransferEntry {
        val effectiveLimit = maxBytes.coerceAtLeast(1L)
        val effectiveQuota = maxTotalBytes.coerceAtLeast(1L)
        if (contentLength > effectiveLimit) {
            throw IllegalArgumentException("File exceeds maximum allowed size ($effectiveLimit bytes)")
        }

        val availableQuota: Long = synchronized(lock) {
            filesDir.mkdirs()
            val used = getTotalStoredBytesLocked()
            val avail = effectiveQuota - used
            if (avail <= 0L || (contentLength >= 0L && contentLength > avail)) {
                throw IllegalArgumentException(
                    "Total file storage quota exceeded (used=$used, incoming=$contentLength, maxTotal=$effectiveQuota bytes)"
                )
            }
            avail
        }
        val streamByteCap = minOf(effectiveLimit, availableQuota)

        val sanitizedName = sanitizeFileName(rawFileName)
        val fileId = generateFileId()
        val diskFileName = "${fileId}_${sanitizedName}"

        val destFile = File(filesDir, diskFileName)
        val canonicalFilesDir = filesDir.canonicalFile
        val canonicalDest = destFile.canonicalFile
        if (canonicalDest.parentFile != canonicalFilesDir) {
            throw SecurityException("Invalid target path outside transfer directory")
        }

        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(IO_BUFFER_SIZE)
        var totalWritten = 0L

        try {
            FileOutputStream(destFile).use { fos ->
                if (contentLength >= 0L) {
                    var remaining = contentLength
                    while (remaining > 0L) {
                        val toRead = minOf(buffer.size.toLong(), remaining).toInt()
                        val n = inputStream.read(buffer, 0, toRead)
                        if (n == -1) break
                        if (totalWritten + n > streamByteCap) {
                            throw IllegalArgumentException("Upload exceeded allowed size/quota ($streamByteCap bytes)")
                        }
                        fos.write(buffer, 0, n)
                        digest.update(buffer, 0, n)
                        totalWritten += n
                        remaining -= n
                    }
                    if (totalWritten != contentLength) {
                        throw IllegalStateException("Incomplete upload: expected $contentLength bytes, received $totalWritten")
                    }
                } else {
                    while (true) {
                        val n = inputStream.read(buffer)
                        if (n == -1) break
                        if (totalWritten + n > streamByteCap) {
                            throw IllegalArgumentException("Upload exceeded allowed size/quota ($streamByteCap bytes)")
                        }
                        fos.write(buffer, 0, n)
                        digest.update(buffer, 0, n)
                        totalWritten += n
                    }
                }
                fos.flush()
            }
        } catch (e: Exception) {
            destFile.delete()
            throw e
        }

        val sha256Hex = digest.digest().joinToString("") { "%02x".format(it) }
        val entry = FileTransferEntry(
            fileId = fileId,
            fileName = sanitizedName,
            sizeBytes = totalWritten,
            sha256 = sha256Hex,
            isApk = sanitizedName.lowercase(Locale.US).endsWith(".apk"),
            sourceDevice = sourceDevice.trim().take(80),
            receivedAtMs = nowMs
        )

        synchronized(lock) {
            val usedNow = getTotalStoredBytesLocked()
            if (usedNow + totalWritten > effectiveQuota) {
                destFile.delete()
                throw IllegalArgumentException(
                    "Total file storage quota exceeded (used=$usedNow, incoming=$totalWritten, maxTotal=$effectiveQuota bytes)"
                )
            }
            records[fileId] = StoredRecord(entry = entry, diskFileName = diskFileName)
            saveIndexLocked()
        }

        return entry
    }

    fun listFiles(): List<FileTransferEntry> = synchronized(lock) {
        val result = ArrayList<FileTransferEntry>(records.size)
        val missingIds = ArrayList<String>()
        for ((id, rec) in records) {
            val f = File(filesDir, rec.diskFileName)
            if (f.exists() && f.isFile) {
                result.add(rec.entry)
            } else {
                missingIds.add(id)
            }
        }
        if (missingIds.isNotEmpty()) {
            missingIds.forEach { records.remove(it) }
            saveIndexLocked()
        }
        result.sortByDescending { it.receivedAtMs }
        result
    }

    fun findEntry(fileId: String): FileTransferEntry? = synchronized(lock) {
        records[fileId]?.entry
    }

    fun findFile(fileId: String): File? = synchronized(lock) {
        val rec = records[fileId] ?: return@synchronized null
        val file = File(filesDir, rec.diskFileName)
        if (!file.exists() || !file.isFile) return@synchronized null
        val canonicalFilesDir = filesDir.canonicalFile
        if (file.canonicalFile.parentFile != canonicalFilesDir) return@synchronized null
        file
    }

    fun deleteFile(fileId: String): Boolean = synchronized(lock) {
        val rec = records.remove(fileId) ?: return@synchronized false
        val file = File(filesDir, rec.diskFileName)
        if (file.exists()) {
            file.delete()
        }
        saveIndexLocked()
        true
    }

    private fun generateFileId(): String {
        val bytes = ByteArray(16) // 128-bit cryptographic random ID
        random.nextBytes(bytes)
        val hex = bytes.joinToString("") { "%02x".format(it) }
        return "f_$hex"
    }

    private fun loadIndexLocked() {
        records.clear()
        if (!indexFile.exists() || !indexFile.isFile) return
        try {
            val raw = indexFile.readText(StandardCharsets.UTF_8)
            if (raw.isBlank()) return
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val entry = FileTransferEntry.fromJson(obj)
                if (entry.fileId.isBlank() || entry.fileName.isBlank()) continue
                val diskName = obj.optString("diskFileName", "${entry.fileId}_${entry.fileName}")
                val safeDiskName = sanitizeFileName(diskName)
                val backing = File(filesDir, safeDiskName)
                if (backing.exists() && backing.isFile) {
                    records[entry.fileId] = StoredRecord(entry = entry, diskFileName = safeDiskName)
                }
            }
        } catch (_: Exception) {
            records.clear()
        }
    }

    private fun saveIndexLocked() {
        try {
            rootDir.mkdirs()
            val arr = JSONArray()
            for (rec in records.values) {
                val json = rec.entry.toJson()
                json.put("diskFileName", rec.diskFileName)
                arr.put(json)
            }
            val tmp = File(rootDir, "index.json.tmp")
            tmp.writeText(arr.toString(), StandardCharsets.UTF_8)
            if (!tmp.renameTo(indexFile)) {
                indexFile.writeText(arr.toString(), StandardCharsets.UTF_8)
                tmp.delete()
            }
        } catch (_: Exception) {
        }
    }

    companion object {
        const val DEFAULT_MAX_FILE_BYTES: Long = 4L * 1024L * 1024L * 1024L // 4 GiB
        const val DEFAULT_MAX_TOTAL_BYTES: Long = 4L * 1024L * 1024L * 1024L // 4 GiB global quota
        private const val IO_BUFFER_SIZE = 64 * 1024
        private const val MAX_FILENAME_LENGTH = 160
        private const val FALLBACK_FILE_NAME = "received_file.bin"

        private val ILLEGAL_CHARS_REGEX = Regex("[^a-zA-Z0-9._\\-\\u4e00-\\u9fff()\\[\\] ]+")

        fun sanitizeFileName(raw: String?): String {
            if (raw.isNullOrBlank()) return FALLBACK_FILE_NAME
            // Strip path separators and take only the trailing segment
            val segments = raw.replace('\\', '/').split('/').filter { it.isNotBlank() }
            var candidate = segments.lastOrNull()?.trim().orEmpty()
            // Remove any directory traversal patterns and control/illegal chars
            candidate = candidate.replace("..", "")
            candidate = candidate.replace(ILLEGAL_CHARS_REGEX, "_")
            candidate = candidate.trim('.', ' ', '_')

            if (candidate.isBlank() || candidate == "." || candidate == "..") {
                return FALLBACK_FILE_NAME
            }

            if (candidate.length > MAX_FILENAME_LENGTH) {
                val dotIdx = candidate.lastIndexOf('.')
                candidate = if (dotIdx in 1 until candidate.length - 1) {
                    val ext = candidate.substring(dotIdx).take(16)
                    val base = candidate.substring(0, MAX_FILENAME_LENGTH - ext.length)
                    base + ext
                } else {
                    candidate.take(MAX_FILENAME_LENGTH)
                }
            }
            return candidate.ifBlank { FALLBACK_FILE_NAME }
        }
    }
}
