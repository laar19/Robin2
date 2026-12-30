package com.robin.app.data

import android.content.Context
import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import android.util.Log
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * SecureStorage:
 * Encrypts and decrypts sensitive values (API keys) using AES-256-GCM.
 * The encryption key is securely generated and retained in Android Keystore (cannot be exported).
 * Ciphertext and IV are encoded in Base64 and stored in "robin_secure" SharedPreferences.
 */
class SecureStorage internal constructor(
    context: Context,
    private val customKeyProvider: (() -> SecretKey)? = null
) {

    constructor(context: Context) : this(context, null)

    companion object {
        private const val TAG = "SecureStorage"
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val KEY_ALIAS = "robin_master_key"
        private const val PREFS_NAME = "robin_secure"
        private const val CIPHER_TRANSFORMATION = "AES/GCM/NoPadding"
        private const val GCM_TAG_LENGTH = 128
        private const val DELIMITER = "]"
    }

    private val sharedPreferences: SharedPreferences =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    init {
        if (customKeyProvider == null) {
            ensureKeyExists()
        }
    }

    private fun ensureKeyExists() {
        try {
            val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
            if (!keyStore.containsAlias(KEY_ALIAS)) {
                val keyGenerator = KeyGenerator.getInstance(
                    KeyProperties.KEY_ALGORITHM_AES,
                    ANDROID_KEYSTORE
                )
                val keyGenParameterSpec = KeyGenParameterSpec.Builder(
                    KEY_ALIAS,
                    KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
                )
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(256)
                    .setRandomizedEncryptionRequired(true)
                    .build()

                keyGenerator.init(keyGenParameterSpec)
                keyGenerator.generateKey()
                Log.d(TAG, "Generated new secure AES-256 key in Android Keystore")
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to initialize Keystore master key", e)
        }
    }

    private fun getSecretKey(): SecretKey {
        customKeyProvider?.let { return it() }
        val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        return (keyStore.getEntry(KEY_ALIAS, null) as KeyStore.SecretKeyEntry).secretKey
    }

    /**
     * Encrypts and stores the given string value under the given key.
     */
    fun putEncrypted(key: String, value: String) {
        if (value.isBlank()) {
            sharedPreferences.edit().remove(key).apply()
            return
        }

        try {
            val cipher = Cipher.getInstance(CIPHER_TRANSFORMATION)
            cipher.init(Cipher.ENCRYPT_MODE, getSecretKey())
            val iv = cipher.iv
            val cipherBytes = cipher.doFinal(value.toByteArray(Charsets.UTF_8))

            val ivBase64 = Base64.encodeToString(iv, Base64.NO_WRAP)
            val cipherBase64 = Base64.encodeToString(cipherBytes, Base64.NO_WRAP)

            // Format: <IV_BASE64>]<CIPHER_BASE64>
            val combined = "$ivBase64$DELIMITER$cipherBase64"
            sharedPreferences.edit().putString(key, combined).apply()
        } catch (e: Exception) {
            Log.e(TAG, "Error encrypting value in SecureStorage", e)
        }
    }

    /**
     * Decrypts and retrieves the string value stored under the given key.
     */
    fun getDecrypted(key: String, defaultValue: String = ""): String {
        val stored = sharedPreferences.getString(key, null) ?: return defaultValue

        return try {
            val parts = stored.split(DELIMITER)
            if (parts.size != 2) return defaultValue

            val iv = Base64.decode(parts[0], Base64.NO_WRAP)
            val cipherBytes = Base64.decode(parts[1], Base64.NO_WRAP)

            val cipher = Cipher.getInstance(CIPHER_TRANSFORMATION)
            val spec = GCMParameterSpec(GCM_TAG_LENGTH, iv)
            cipher.init(Cipher.DECRYPT_MODE, getSecretKey(), spec)

            val decryptedBytes = cipher.doFinal(cipherBytes)
            String(decryptedBytes, Charsets.UTF_8)
        } catch (e: Exception) {
            Log.e(TAG, "Error decrypting value in SecureStorage", e)
            defaultValue
        }
    }

    /**
     * Removes the key and its encrypted value.
     */
    fun remove(key: String) {
        sharedPreferences.edit().remove(key).apply()
    }
}
