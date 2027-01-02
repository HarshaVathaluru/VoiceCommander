package com.voicecommander.android

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Encrypts API keys using Android Keystore (AES/GCM/NoPadding).
 * Never exposes full API keys in UI, logs, or plaintext SharedPreferences.
 * Automatically migrates any legacy plaintext key once and deletes it.
 */
object SecureKeyStore {

    private const val KEYSTORE_PROVIDER = "AndroidKeyStore"
    private const val KEY_ALIAS = "voice_commander_api_master_key"
    private const val TRANSFORMATION = "AES/GCM/NoPadding"
    private const val PREF_ENC_API_KEY = "enc_llm_api_key"
    private const val PREF_LEGACY_PLAINTEXT_KEY = "gemini_api_key"
    private const val GCM_IV_LEN = 12
    private const val GCM_TAG_BITS = 128

    private fun getOrCreateKey(): SecretKey {
        val ks = KeyStore.getInstance(KEYSTORE_PROVIDER).apply { load(null) }
        val existing = ks.getKey(KEY_ALIAS, null) as? SecretKey
        if (existing != null) return existing

        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE_PROVIDER)
        val spec = KeyGenParameterSpec.Builder(
            KEY_ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build()
        generator.init(spec)
        return generator.generateKey()
    }

    fun saveApiKey(context: Context, rawKey: String) {
        val prefs = context.getSharedPreferences(MainActivity.PREFS_NAME, Context.MODE_PRIVATE)
        val trimmed = rawKey.trim()
        if (trimmed.isEmpty()) {
            prefs.edit()
                .remove(PREF_ENC_API_KEY)
                .remove(PREF_LEGACY_PLAINTEXT_KEY)
                .apply()
            return
        }

        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
        val iv = cipher.iv
        val ciphertext = cipher.doFinal(trimmed.toByteArray(Charsets.UTF_8))
        val combined = ByteArray(iv.size + ciphertext.size)
        System.arraycopy(iv, 0, combined, 0, iv.size)
        System.arraycopy(ciphertext, 0, combined, iv.size, ciphertext.size)
        val encoded = Base64.encodeToString(combined, Base64.NO_WRAP)

        prefs.edit()
            .putString(PREF_ENC_API_KEY, encoded)
            .remove(PREF_LEGACY_PLAINTEXT_KEY)
            .apply()
    }

    fun loadApiKey(context: Context): String {
        val prefs = context.getSharedPreferences(MainActivity.PREFS_NAME, Context.MODE_PRIVATE)
        val encoded = prefs.getString(PREF_ENC_API_KEY, null)
        if (!encoded.isNullOrBlank()) {
            return try {
                val combined = Base64.decode(encoded, Base64.NO_WRAP)
                if (combined.size <= GCM_IV_LEN) return ""
                val iv = combined.copyOfRange(0, GCM_IV_LEN)
                val ciphertext = combined.copyOfRange(GCM_IV_LEN, combined.size)
                val cipher = Cipher.getInstance(TRANSFORMATION)
                cipher.init(Cipher.DECRYPT_MODE, getOrCreateKey(), GCMParameterSpec(GCM_TAG_BITS, iv))
                String(cipher.doFinal(ciphertext), Charsets.UTF_8).trim()
            } catch (_: Exception) {
                ""
            }
        }

        // One-time migration from legacy plaintext preference
        val legacy = prefs.getString(PREF_LEGACY_PLAINTEXT_KEY, "").orEmpty().trim()
        if (legacy.isNotEmpty()) {
            saveApiKey(context, legacy)
            return legacy
        }
        return ""
    }

    fun hasApiKey(context: Context): Boolean = loadApiKey(context).isNotBlank()

    /**
     * Returns only a safe masked preview (e.g., "••••••••abcd") — never the full key.
     */
    fun getMaskedPreview(context: Context): String {
        val key = loadApiKey(context)
        if (key.isEmpty()) return "NOT SET"
        return if (key.length > 4) {
            "••••${key.takeLast(4)}"
        } else {
            "••••"
        }
    }

    fun clearApiKey(context: Context) {
        val prefs = context.getSharedPreferences(MainActivity.PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit()
            .remove(PREF_ENC_API_KEY)
            .remove(PREF_LEGACY_PLAINTEXT_KEY)
            .apply()
    }
}
