package com.openai.alarmcompanion.reconcile

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.security.KeyStore
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Device credentials are encrypted with a non-exportable Android Keystore AES key. Preferences hold
 * only ciphertext, IV, key id, and the non-secret bridge URL. Legacy plaintext entries are ignored.
 */
class DeviceProtectedBridgeConfigProvider internal constructor(
    context: Context,
    private val deviceKey: () -> SecretKey
) : DeviceBridgeConfigProvider {
    constructor(context: Context) : this(context, ::getOrCreateKey)

    private val deviceContext = context.applicationContext.createDeviceProtectedStorageContext()
    private val prefs = deviceContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    override fun load(): DeviceBridgeConfig? {
        val baseUrl = prefs.getString(KEY_BASE_URL, null)?.trim().orEmpty()
        val keyId = prefs.getString(KEY_ID, null)?.trim().orEmpty()
        val ciphertext = prefs.getString(KEY_SECRET_CIPHERTEXT, null).orEmpty()
        val iv = prefs.getString(KEY_SECRET_IV, null).orEmpty()
        if (!PairingEndpoint.matches(baseUrl) || keyId.isEmpty() || ciphertext.isEmpty() || iv.isEmpty()) return null
        val secret = runCatching { decrypt(ciphertext, iv) }.getOrNull() ?: return null
        return try {
            DeviceBridgeConfig(baseUrl, keyId, secret)
        } catch (_: IllegalArgumentException) {
            secret.fill(0)
            null
        }
    }

    fun save(baseUrl: String, keyId: String, secret: ByteArray) {
        require(PairingEndpoint.matches(baseUrl)) { "Pairing must use the configured instance" }
        require(secret.size >= 32) { "device secret is too short" }
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, deviceKey())
        val encrypted = cipher.doFinal(secret)
        val saved = prefs.edit()
            .putString(KEY_BASE_URL, baseUrl.trim())
            .putString(KEY_ID, keyId.trim())
            .putString(KEY_SECRET_CIPHERTEXT, Base64.getEncoder().encodeToString(encrypted))
            .putString(KEY_SECRET_IV, Base64.getEncoder().encodeToString(cipher.iv))
            .remove(KEY_LEGACY_SECRET_BASE64)
            .commit()
        check(saved) { "Device credential storage failed" }
    }

    fun clear() {
        prefs.edit().clear().commit()
    }

    private fun decrypt(ciphertext: String, iv: String): ByteArray {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, deviceKey(), GCMParameterSpec(128, Base64.getDecoder().decode(iv)))
        return cipher.doFinal(Base64.getDecoder().decode(ciphertext))
    }

    companion object {
        const val PREFS_NAME = "alarm_bridge_device_config"
        const val KEY_BASE_URL = "base_url"
        const val KEY_ID = "device_key_id"
        private const val KEY_SECRET_CIPHERTEXT = "device_secret_ciphertext"
        private const val KEY_SECRET_IV = "device_secret_iv"
        private const val KEY_LEGACY_SECRET_BASE64 = "device_secret_base64"
        private const val KEY_ALIAS = "alarm_companion_device_secret_v1"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"

        private fun getOrCreateKey(): SecretKey {
            val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            (store.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }
            val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
            generator.init(
                KeyGenParameterSpec.Builder(KEY_ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setRandomizedEncryptionRequired(true)
                    .build()
            )
            return generator.generateKey()
        }
    }
}

