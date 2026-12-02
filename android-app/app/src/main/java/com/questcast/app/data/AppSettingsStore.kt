package com.questcast.app.data

import com.questcast.app.protocol.CastProtocol
import java.util.Locale

data class AppSettings(
    val qualityPreset: String = AppSettingsStore.QUALITY_720P_30,
    val codecMode: String = CastProtocol.StreamCodecName.H264,
    val deviceName: String = "",
    val autoReconnect: Boolean = true,
    val backgroundReceiver: Boolean = false,
    val controlEnabled: Boolean = false,
    val language: String = AppSettingsStore.LANG_SYSTEM,
    val updateManifestUrl: String = "",
    val onboardingCompleted: Boolean = false,
    val accessibilityGuideShown: Boolean = false
)

class AppSettingsStore(
    private val store: KeyValueStore,
    private val defaultUpdateManifestUrl: String = ""
) {
    private val lock = Any()

    fun load(): AppSettings = synchronized(lock) {
        val rawQuality = store.getString(KEY_QUALITY_PRESET, QUALITY_720P_30)
        val rawCodec = store.getString(KEY_CODEC_MODE, CastProtocol.StreamCodecName.H264)
        val rawLang = store.getString(KEY_LANGUAGE, LANG_SYSTEM)
        val manifestUrl = if (store.contains(KEY_UPDATE_MANIFEST_URL)) {
            store.getString(KEY_UPDATE_MANIFEST_URL, defaultUpdateManifestUrl).trim()
        } else {
            defaultUpdateManifestUrl.trim()
        }

        AppSettings(
            qualityPreset = normalizeQualityPreset(rawQuality),
            codecMode = normalizeCodecMode(rawCodec),
            deviceName = store.getString(KEY_DEVICE_NAME, "").trim(),
            autoReconnect = store.getBoolean(KEY_AUTO_RECONNECT, true),
            backgroundReceiver = store.getBoolean(KEY_BACKGROUND_RECEIVER, false),
            controlEnabled = store.getBoolean(KEY_CONTROL_ENABLED, false),
            language = normalizeLanguage(rawLang),
            updateManifestUrl = manifestUrl,
            onboardingCompleted = store.getBoolean(KEY_ONBOARDING_COMPLETED, false),
            accessibilityGuideShown = store.getBoolean(KEY_ACCESSIBILITY_GUIDE_SHOWN, false)
        )
    }

    fun save(settings: AppSettings) = synchronized(lock) {
        store.putString(KEY_QUALITY_PRESET, normalizeQualityPreset(settings.qualityPreset))
        store.putString(KEY_CODEC_MODE, normalizeCodecMode(settings.codecMode))
        store.putString(KEY_DEVICE_NAME, settings.deviceName.trim())
        store.putBoolean(KEY_AUTO_RECONNECT, settings.autoReconnect)
        store.putBoolean(KEY_BACKGROUND_RECEIVER, settings.backgroundReceiver)
        store.putBoolean(KEY_CONTROL_ENABLED, settings.controlEnabled)
        store.putString(KEY_LANGUAGE, normalizeLanguage(settings.language))
        store.putString(KEY_UPDATE_MANIFEST_URL, settings.updateManifestUrl.trim())
        store.putBoolean(KEY_ONBOARDING_COMPLETED, settings.onboardingCompleted)
        store.putBoolean(KEY_ACCESSIBILITY_GUIDE_SHOWN, settings.accessibilityGuideShown)
    }

    fun update(transform: (AppSettings) -> AppSettings): AppSettings = synchronized(lock) {
        val updated = transform(load())
        save(updated)
        load()
    }

    fun hasBackgroundReceiverKey(): Boolean = synchronized(lock) {
        store.contains(KEY_BACKGROUND_RECEIVER)
    }

    companion object {
        const val QUALITY_720P_30 = "720P_30"
        const val QUALITY_1080P_30 = "1080P_30"
        const val QUALITY_1080P_60 = "1080P_60"

        const val LANG_SYSTEM = "system"
        const val LANG_ZH = "zh"
        const val LANG_EN = "en"

        private const val KEY_QUALITY_PRESET = "settings_quality_preset"
        private const val KEY_CODEC_MODE = "settings_codec_mode"
        private const val KEY_DEVICE_NAME = "settings_device_name"
        private const val KEY_AUTO_RECONNECT = "settings_auto_reconnect"
        private const val KEY_BACKGROUND_RECEIVER = "settings_background_receiver"
        private const val KEY_CONTROL_ENABLED = "settings_control_enabled"
        private const val KEY_LANGUAGE = "settings_language"
        private const val KEY_UPDATE_MANIFEST_URL = "settings_update_manifest_url"
        private const val KEY_ONBOARDING_COMPLETED = "settings_onboarding_completed"
        private const val KEY_ACCESSIBILITY_GUIDE_SHOWN = "settings_accessibility_guide_shown"

        fun normalizeQualityPreset(raw: String): String = when (raw.trim().uppercase(Locale.US)) {
            QUALITY_1080P_30 -> QUALITY_1080P_30
            QUALITY_1080P_60 -> QUALITY_1080P_60
            else -> QUALITY_720P_30
        }

        fun normalizeCodecMode(raw: String): String = when (raw.trim().uppercase(Locale.US)) {
            CastProtocol.StreamCodecName.JPEG -> CastProtocol.StreamCodecName.JPEG
            else -> CastProtocol.StreamCodecName.H264
        }

        fun normalizeLanguage(raw: String): String = when (raw.trim().lowercase(Locale.US)) {
            LANG_ZH, "zh-cn", "zh-hans" -> LANG_ZH
            LANG_EN, "en-us" -> LANG_EN
            else -> LANG_SYSTEM
        }
    }
}
