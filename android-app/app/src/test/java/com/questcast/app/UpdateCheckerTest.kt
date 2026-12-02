package com.questcast.app.update

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.nio.charset.StandardCharsets
import java.nio.file.Files

class UpdateCheckerTest {

    @Test
    fun parseAndroidManifestHandlesNestedAndFlatFormats() {
        val nestedJson = """
            {
              "android": {
                "versionName": "1.2.0",
                "versionCode": 120,
                "releaseNotes": "Performance improvements and security hardening",
                "downloadUrl": "https://releases.example.com/starlink-cast-1.2.0.apk",
                "sha256": "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA",
                "mandatory": true
              }
            }
        """.trimIndent()
        val parsed = UpdateChecker.parseAndroidManifest(nestedJson)
        assertNotNull(parsed)
        assertEquals("1.2.0", parsed!!.versionName)
        assertEquals(120, parsed.versionCode)
        assertEquals("Performance improvements and security hardening", parsed.releaseNotes)
        assertEquals("https://releases.example.com/starlink-cast-1.2.0.apk", parsed.downloadUrl)
        assertEquals("a".repeat(64), parsed.sha256)
        assertTrue(parsed.mandatory)

        val flatJson = """
            {
              "version": "1.1.5",
              "versionCode": 115,
              "notes": "Hotfix",
              "url": "http://192.168.1.5:8080/app.apk",
              "sha256": "${"b".repeat(64)}"
            }
        """.trimIndent()
        val flat = UpdateChecker.parseAndroidManifest(flatJson)
        assertNotNull(flat)
        assertEquals("1.1.5", flat!!.versionName)
        assertEquals(115, flat.versionCode)
        assertEquals("Hotfix", flat.releaseNotes)
        assertFalse(flat.mandatory)

        assertNull(UpdateChecker.parseAndroidManifest("not-json"))
        assertNull(UpdateChecker.parseAndroidManifest("""{"android":{"versionName":""}}"""))
    }

    @Test
    fun versionComparisonHandlesVersionCodeAndSemver() {
        // versionCode takes precedence when distinct and positive
        assertTrue(UpdateChecker.isNewerVersion(100, "1.0.0", 101, "1.0.0"))
        assertFalse(UpdateChecker.isNewerVersion(105, "1.0.5", 104, "1.0.6"))

        // Semver fallback when versionCode matches or remoteCode == 0
        assertTrue(UpdateChecker.isNewerVersion(100, "1.0.0", 100, "1.0.1"))
        assertTrue(UpdateChecker.isNewerVersion(100, "1.2.9", 0, "v1.10.0"))
        assertFalse(UpdateChecker.isNewerVersion(100, "2.0.0", 0, "1.9.9"))
        assertFalse(UpdateChecker.isNewerVersion(100, "1.2.3", 100, "1.2.3"))
    }

    @Test
    fun downloadUrlValidationEnforcesStrictHttpsAndLoopbackException() {
        // Strict default (allowInsecureHttp = false): HTTPS and loopback HTTP allowed, remote HTTP rejected!
        assertTrue(UpdateChecker.validateDownloadUrl("https://cdn.example.com/app-release.apk"))
        assertTrue(UpdateChecker.validateDownloadUrl("http://127.0.0.1:8080/update.json"))
        assertTrue(UpdateChecker.validateDownloadUrl("http://localhost:18765/app.apk"))
        assertTrue(UpdateChecker.validateDownloadUrl("http://[::1]:8080/app.apk"))

        assertFalse(UpdateChecker.validateDownloadUrl("http://evil.com/a.apk"))
        assertFalse(UpdateChecker.validateDownloadUrl("http://evil.com/a.apk", allowInsecureHttp = false))
        assertFalse(UpdateChecker.validateDownloadUrl("http://192.168.1.10:8080/update.json", allowInsecureHttp = false))

        // Debug mode (allowInsecureHttp = true) allows LAN HTTP testing
        assertTrue(UpdateChecker.validateDownloadUrl("http://192.168.1.10:8080/update.json", allowInsecureHttp = true))

        // Dangerous schemes ALWAYS rejected even with allowInsecureHttp = true
        assertFalse(UpdateChecker.validateDownloadUrl("file:///sdcard/evil.apk", allowInsecureHttp = true))
        assertFalse(UpdateChecker.validateDownloadUrl("javascript:alert(1)", allowInsecureHttp = true))
        assertFalse(UpdateChecker.validateDownloadUrl("ftp://example.com/app.apk", allowInsecureHttp = true))
        assertFalse(UpdateChecker.validateDownloadUrl(""))
        assertFalse(UpdateChecker.validateDownloadUrl("https://"))

        // checkForUpdate rejects non-HTTPS manifest URL by default without making network call
        val rejected = UpdateChecker.checkForUpdate(
            manifestUrl = "http://evil.com/update.json",
            currentVersionName = "1.0.0",
            currentVersionCode = 100,
            allowInsecureHttp = false
        )
        assertFalse(rejected.hasUpdate)
        assertNotNull(rejected.errorMessage)
    }

    @Test
    fun sha256VerificationPassesValidPayloadAndDeletesTamperedFile() {
        val payload = "StarLink-Cast-APK-Binary-Payload-Test-12345".toByteArray(StandardCharsets.UTF_8)
        val expectedHash = UpdateChecker.computeSha256(ByteArrayInputStream(payload))
        assertEquals(64, expectedHash.length)
        assertTrue(UpdateChecker.verifySha256(expectedHash, expectedHash.uppercase()))

        val tempDir = Files.createTempDirectory("qc_update_test").toFile()
        try {
            val okFile = java.io.File(tempDir, "valid.apk")
            val okResult = UpdateChecker.verifyAndSaveApkStream(
                inputStream = ByteArrayInputStream(payload),
                expectedSha256 = expectedHash,
                destFile = okFile,
                totalBytes = payload.size.toLong()
            )
            assertTrue(okResult.isSuccess)
            assertTrue(okFile.exists())
            assertEquals(payload.size.toLong(), okFile.length())

            // Tampered hash MUST fail and delete the downloaded file
            val tamperedHash = "0".repeat(64)
            assertFalse(UpdateChecker.verifySha256(expectedHash, tamperedHash))
            val badFile = java.io.File(tempDir, "tampered.apk")
            val badResult = UpdateChecker.verifyAndSaveApkStream(
                inputStream = ByteArrayInputStream(payload),
                expectedSha256 = tamperedHash,
                destFile = badFile,
                totalBytes = payload.size.toLong()
            )
            assertTrue(badResult.isFailure)
            assertFalse("Tampered APK file must be deleted on checksum mismatch", badFile.exists())
        } finally {
            tempDir.deleteRecursively()
        }
    }
}
