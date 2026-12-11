package com.arcmove.app.util

import android.content.Context
import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import android.util.Log
import java.nio.charset.StandardCharsets
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Local encrypted secret storage using Android Keystore (`AES/GCM/NoPadding`) + SharedPreferences.
 * Avoids deprecated `security-crypto` wrappers while keeping the user's Gemini API Key encrypted
 * at rest. NEVER prints API keys or plaintext values to Logcat.
 */
class SecurePrefsManager(context: Context) {

    private val prefs: SharedPreferences = context.applicationContext.getSharedPreferences(
        SECURE_PREFS_NAME,
        Context.MODE_PRIVATE
    )

    fun saveGeminiApiKey(apiKey: String): Boolean {
        val trimmed = apiKey.trim()
        if (trimmed.isEmpty()) {
            clearGeminiApiKey()
            return true
        }
        return try {
            val secretKey = getOrCreateSecretKey()
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.ENCRYPT_MODE, secretKey)
            val iv = cipher.iv
            val encrypted = cipher.doFinal(trimmed.toByteArray(StandardCharsets.UTF_8))

            prefs.edit()
                .putString(KEY_API_KEY_IV, Base64.encodeToString(iv, Base64.NO_WRAP))
                .putString(KEY_API_KEY_CIPHER, Base64.encodeToString(encrypted, Base64.NO_WRAP))
                .apply()
            true
        } catch (e: Exception) {
            Log.e(TAG, "Failed to encrypt Gemini API key: ${e.javaClass.simpleName}")
            false
        }
    }

    fun getGeminiApiKey(): String? {
        val ivB64 = prefs.getString(KEY_API_KEY_IV, null) ?: return null
        val cipherB64 = prefs.getString(KEY_API_KEY_CIPHER, null) ?: return null

        return try {
            val iv = Base64.decode(ivB64, Base64.NO_WRAP)
            val encrypted = Base64.decode(cipherB64, Base64.NO_WRAP)
            val secretKey = getOrCreateSecretKey()
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, secretKey, GCMParameterSpec(GCM_TAG_LENGTH_BITS, iv))
            val plainBytes = cipher.doFinal(encrypted)
            String(plainBytes, StandardCharsets.UTF_8).takeIf { it.isNotBlank() }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to decrypt stored Gemini API key: ${e.javaClass.simpleName}")
            null
        }
    }

    fun hasGeminiApiKey(): Boolean {
        return !prefs.getString(KEY_API_KEY_CIPHER, null).isNullOrBlank() &&
            !prefs.getString(KEY_API_KEY_IV, null).isNullOrBlank()
    }

    fun clearGeminiApiKey() {
        prefs.edit()
            .remove(KEY_API_KEY_IV)
            .remove(KEY_API_KEY_CIPHER)
            .apply()
    }

    private fun getOrCreateSecretKey(): SecretKey {
        val keyStore = KeyStore.getInstance(KEYSTORE_PROVIDER).apply { load(null) }
        val existing = keyStore.getKey(KEY_ALIAS, null) as? SecretKey
        if (existing != null) return existing

        val keyGenerator = KeyGenerator.getInstance(
            KeyProperties.KEY_ALGORITHM_AES,
            KEYSTORE_PROVIDER
        )
        val spec = KeyGenParameterSpec.Builder(
            KEY_ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build()
        keyGenerator.init(spec)
        return keyGenerator.generateKey()
    }

    companion object {
        private const val TAG = "SecurePrefsManager"
        private const val KEYSTORE_PROVIDER = "AndroidKeyStore"
        private const val KEY_ALIAS = "arcmove_gemini_aes_key"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val GCM_TAG_LENGTH_BITS = 128

        private const val SECURE_PREFS_NAME = "arcmove_secure_prefs"
        private const val KEY_API_KEY_IV = "gemini_key_iv"
        private const val KEY_API_KEY_CIPHER = "gemini_key_cipher"
    }
}
