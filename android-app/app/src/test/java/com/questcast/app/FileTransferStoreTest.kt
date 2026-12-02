package com.questcast.app.handoff

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.nio.charset.StandardCharsets
import java.security.MessageDigest

class FileTransferStoreTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun sanitizeFileNameBlocksTraversalAndIllegalChars() {
        assertEquals("passwd", FileTransferStore.sanitizeFileName("../../etc/passwd"))
        assertEquals("evil.apk", FileTransferStore.sanitizeFileName("..\\..\\evil.apk"))
        assertEquals("BeatSaber_Mod.apk", FileTransferStore.sanitizeFileName("C:\\Users\\demo\\BeatSaber_Mod.apk"))
        assertEquals("received_file.bin", FileTransferStore.sanitizeFileName(".."))
        assertEquals("received_file.bin", FileTransferStore.sanitizeFileName("   "))
        assertEquals("测试安装包.apk", FileTransferStore.sanitizeFileName("测试安装包.apk"))
        val cleaned = FileTransferStore.sanitizeFileName("bad<>:\"|?*name.bin")
        assertFalse(cleaned.contains("/"))
        assertFalse(cleaned.contains("\\"))
        assertFalse(cleaned.contains(".."))
    }

    @Test
    fun streamingUploadVerifiesSha256ApkDetectionPersistenceAndDelete() {
        val root = tempFolder.newFolder("handoff_store")
        val store = FileTransferStore(root)

        val apkBytes = "PK\u0003\u0004fake-apk-binary-payload-for-test".toByteArray(StandardCharsets.UTF_8)
        val expectedSha = MessageDigest.getInstance("SHA-256")
            .digest(apkBytes)
            .joinToString("") { "%02x".format(it) }

        val entry = store.saveUpload(
            rawFileName = "../../downloads/QuestApp_v2.APK",
            sourceDevice = "我的电脑",
            inputStream = ByteArrayInputStream(apkBytes),
            contentLength = apkBytes.size.toLong(),
            nowMs = 1_732_700_000_000L
        )

        assertEquals("QuestApp_v2.APK", entry.fileName)
        assertEquals(apkBytes.size.toLong(), entry.sizeBytes)
        assertEquals(expectedSha, entry.sha256)
        assertTrue(entry.isApk)
        assertEquals("我的电脑", entry.sourceDevice)

        val storedFile = store.findFile(entry.fileId)
        assertNotNull(storedFile)
        assertTrue(storedFile!!.exists())
        assertTrue(storedFile.canonicalPath.startsWith(root.canonicalPath))

        // Non-APK file
        val txtBytes = "hello quest".toByteArray(StandardCharsets.UTF_8)
        val txtEntry = store.saveUpload(
            rawFileName = "notes.txt",
            sourceDevice = "手机",
            inputStream = ByteArrayInputStream(txtBytes),
            contentLength = txtBytes.size.toLong(),
            nowMs = 1_732_700_005_000L
        )
        assertFalse(txtEntry.isApk)

        // Reload store from disk to verify index.json persistence and newest-first ordering
        val reloaded = FileTransferStore(root)
        val listed = reloaded.listFiles()
        assertEquals(2, listed.size)
        assertEquals(txtEntry.fileId, listed[0].fileId)
        assertEquals(entry.fileId, listed[1].fileId)

        // Delete removes file and index entry
        assertTrue(reloaded.deleteFile(entry.fileId))
        assertNull(reloaded.findFile(entry.fileId))
        assertFalse(storedFile.exists())
        assertEquals(1, reloaded.listFiles().size)
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsUploadExceedingMaxBytes() {
        val root = tempFolder.newFolder("handoff_limit")
        val store = FileTransferStore(root, maxFileBytes = 16L)
        val tooBig = ByteArray(32) { 0x42 }
        store.saveUpload(
            rawFileName = "big.apk",
            sourceDevice = "PC",
            inputStream = ByteArrayInputStream(tooBig),
            contentLength = tooBig.size.toLong()
        )
    }

    @Test
    fun enforcesGlobalTotalStorageQuotaAndGenerates128BitUniqueFileIds() {
        val root = tempFolder.newFolder("handoff_quota")
        val store = FileTransferStore(root, maxFileBytes = 100L, maxTotalBytes = 120L)

        val chunk60 = ByteArray(60) { 0x11 }
        val e1 = store.saveUpload(
            rawFileName = "part1.bin",
            sourceDevice = "PC",
            inputStream = ByteArrayInputStream(chunk60),
            contentLength = 60L,
            nowMs = 1_000L
        )
        val e2 = store.saveUpload(
            rawFileName = "part2.bin",
            sourceDevice = "PC",
            inputStream = ByteArrayInputStream(chunk60),
            contentLength = 60L,
            nowMs = 1_000L
        )

        // 128-bit cryptographic hex IDs ("f_" + 32 hex chars) must be unique even at identical timestamps
        val idRegex = Regex("^f_[0-9a-f]{32}$")
        assertTrue("Expected 128-bit hex fileId, got ${e1.fileId}", idRegex.matches(e1.fileId))
        assertTrue("Expected 128-bit hex fileId, got ${e2.fileId}", idRegex.matches(e2.fileId))
        assertFalse("Consecutive fileIds must be unique", e1.fileId == e2.fileId)
        assertEquals(120L, store.getTotalStoredBytes())

        // Third file pushes total over 120-byte global quota -> rejected cleanly
        var rejected = false
        try {
            store.saveUpload(
                rawFileName = "overflow.bin",
                sourceDevice = "PC",
                inputStream = ByteArrayInputStream(byteArrayOf(1, 2, 3)),
                contentLength = 3L
            )
        } catch (_: IllegalArgumentException) {
            rejected = true
        }
        assertTrue("Upload exceeding global storage quota must be rejected", rejected)
        assertEquals(2, store.listFiles().size)

        // Deleting one file frees quota so next upload succeeds
        assertTrue(store.deleteFile(e1.fileId))
        assertEquals(60L, store.getTotalStoredBytes())
        val e3 = store.saveUpload(
            rawFileName = "part3.bin",
            sourceDevice = "PC",
            inputStream = ByteArrayInputStream(ByteArray(50) { 0x22 }),
            contentLength = 50L
        )
        assertNotNull(store.findFile(e3.fileId))
        assertEquals(110L, store.getTotalStoredBytes())
    }
}
