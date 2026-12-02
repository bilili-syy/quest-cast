package com.questcast.app.data

import com.questcast.app.protocol.CastProtocol
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AppSettingsStoreTest {

    @Test
    fun defaultsAndFullPersistenceRoundTrip() {
        val kv = InMemoryKeyValueStore()
        val store = AppSettingsStore(kv, defaultUpdateManifestUrl = "https://updates.example.com/manifest.json")

        val defaults = store.load()
        assertEquals(AppSettingsStore.QUALITY_720P_30, defaults.qualityPreset)
        assertEquals(CastProtocol.StreamCodecName.H264, defaults.codecMode)
        assertEquals("", defaults.deviceName)
        assertTrue(defaults.autoReconnect)
        assertFalse(defaults.backgroundReceiver)
        assertFalse(defaults.controlEnabled)
        assertEquals(AppSettingsStore.LANG_SYSTEM, defaults.language)
        assertEquals("https://updates.example.com/manifest.json", defaults.updateManifestUrl)
        assertFalse(defaults.onboardingCompleted)
        assertFalse(defaults.accessibilityGuideShown)

        val custom = AppSettings(
            qualityPreset = AppSettingsStore.QUALITY_1080P_60,
            codecMode = CastProtocol.StreamCodecName.JPEG,
            deviceName = "Living Room TV",
            autoReconnect = false,
            backgroundReceiver = true,
            controlEnabled = true,
            language = AppSettingsStore.LANG_EN,
            updateManifestUrl = "https://custom.example.com/android.json",
            onboardingCompleted = true,
            accessibilityGuideShown = true
        )
        store.save(custom)

        // Reload through a new AppSettingsStore instance backed by the same KeyValueStore
        val reloaded = AppSettingsStore(kv).load()
        assertEquals(AppSettingsStore.QUALITY_1080P_60, reloaded.qualityPreset)
        assertEquals(CastProtocol.StreamCodecName.JPEG, reloaded.codecMode)
        assertEquals("Living Room TV", reloaded.deviceName)
        assertFalse(reloaded.autoReconnect)
        assertTrue(reloaded.backgroundReceiver)
        assertTrue(reloaded.controlEnabled)
        assertEquals(AppSettingsStore.LANG_EN, reloaded.language)
        assertEquals("https://custom.example.com/android.json", reloaded.updateManifestUrl)
        assertTrue(reloaded.onboardingCompleted)
        assertTrue(reloaded.accessibilityGuideShown)

        // Partial update preserves other fields
        val updated = store.update { it.copy(qualityPreset = AppSettingsStore.QUALITY_1080P_30, language = AppSettingsStore.LANG_ZH) }
        assertEquals(AppSettingsStore.QUALITY_1080P_30, updated.qualityPreset)
        assertEquals(AppSettingsStore.LANG_ZH, updated.language)
        assertEquals("Living Room TV", updated.deviceName)
        assertTrue(updated.backgroundReceiver)
    }
}
