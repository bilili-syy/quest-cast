package com.questcast.app.data

import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.nio.charset.StandardCharsets
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Android Keystore AES-256-GCM encrypted wrapper over [SharedPreferences] implementing [KeyValueStore].
 * Falls back transparently to the underlying SharedPreferences if Keystore is unavailable in a test
 * or restricted environment.
 */
class EncryptedKeyValueStore(
    private val prefs: SharedPreferences,
    private val keyAlias: String = DEFAULT_KEY_ALIAS
) : KeyValueStore {

    private val lock = Any()

    override fun getString(key: String, defaultValue: String): String = synchronized(lock) {
        val raw = prefs.getString(key, null) ?: return defaultValue
        if (!raw.startsWith(ENC_PREFIX)) {
            return raw
        }
        decryptString(raw.removePrefix(ENC_PREFIX)) ?: defaultValue
    }

    override fun putString(key: String, value: String) = synchronized(lock) {
        val encrypted = encryptString(value)
        if (encrypted != null) {
            prefs.edit().putString(key, ENC_PREFIX + encrypted).apply()
        } else {
            prefs.edit().putString(key, value).apply()
        }
    }

    override fun getBoolean(key: String, defaultValue: Boolean): Boolean = synchronized(lock) {
        val str = getString(key, "")
        when (str) {
            "true" -> true
            "false" -> false
            else -> prefs.getBoolean(key, defaultValue)
        }
    }

    override fun putBoolean(key: String, value: Boolean) = synchronized(lock) {
        putString(key, if (value) "true" else "false")
    }

    override fun contains(key: String): Boolean = synchronized(lock) {
        prefs.contains(key)
    }

    override fun remove(key: String) = synchronized(lock) {
        prefs.edit().remove(key).apply()
    }

    private fun getOrCreateSecretKey(): SecretKey? {
        return try {
            val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
            val existing = ks.getKey(keyAlias, null) as? SecretKey
            if (existing != null) return existing
            val keyGen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
            val spec = KeyGenParameterSpec.Builder(
                keyAlias,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
            keyGen.init(spec)
            keyGen.generateKey()
        } catch (_: Exception) {
            null
        }
    }

    private fun encryptString(plain: String): String? {
        val key = getOrCreateSecretKey() ?: return null
        return try {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.ENCRYPT_MODE, key)
            val iv = cipher.iv
            val cipherBytes = cipher.doFinal(plain.toByteArray(StandardCharsets.UTF_8))
            val combined = ByteArray(1 + iv.size + cipherBytes.size)
            combined[0] = iv.size.toByte()
            System.arraycopy(iv, 0, combined, 1, iv.size)
            System.arraycopy(cipherBytes, 0, combined, 1 + iv.size, cipherBytes.size)
            Base64.encodeToString(combined, Base64.NO_WRAP)
        } catch (_: Exception) {
            null
        }
    }

    private fun decryptString(encoded: String): String? {
        val key = getOrCreateSecretKey() ?: return null
        return try {
            val combined = Base64.decode(encoded, Base64.NO_WRAP)
            if (combined.size < 2) return null
            val ivLen = combined[0].toInt() and 0xFF
            if (ivLen <= 0 || combined.size <= 1 + ivLen) return null
            val iv = combined.copyOfRange(1, 1 + ivLen)
            val cipherBytes = combined.copyOfRange(1 + ivLen, combined.size)
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, iv))
            String(cipher.doFinal(cipherBytes), StandardCharsets.UTF_8)
        } catch (_: Exception) {
            null
        }
    }

    companion object {
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val GCM_TAG_BITS = 128
        private const val ENC_PREFIX = "enc_v1:"
        const val DEFAULT_KEY_ALIAS = "questcast_peer_credentials_v1"
    }
}
