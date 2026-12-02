package com.openai.alarmcompanion.reconcile

import android.content.Context

data class StoredPushToken(
    val token: String,
    val updatedAtEpochMs: Long,
    private val registeredKeyId: String?
) {
    fun isRegisteredFor(keyId: String?) = keyId != null && registeredKeyId == keyId
}

/**
 * FCM token state is delivery plumbing only. It is never treated as alarm desired state or an acknowledgement.
 * Registration is acknowledged for a particular device key and token.
 */
class DeviceProtectedPushTokenStore(context: Context) {
    private val deviceContext = context.applicationContext.createDeviceProtectedStorageContext()
    private val prefs = deviceContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun save(token: String, nowEpochMs: Long = System.currentTimeMillis()) = synchronized(lock) {
        if (token.isBlank()) return@synchronized
        prefs.edit()
            .putString(KEY_TOKEN, token)
            .putLong(KEY_UPDATED_AT, nowEpochMs)
            .remove(KEY_REGISTERED_KEY)
            .remove(KEY_LEGACY_PENDING)
            .apply()
    }

    fun load(): StoredPushToken? = synchronized(lock) {
        val token = prefs.getString(KEY_TOKEN, null)?.takeIf { it.isNotBlank() } ?: return@synchronized null
        StoredPushToken(
            token = token,
            updatedAtEpochMs = prefs.getLong(KEY_UPDATED_AT, 0L),
            registeredKeyId = prefs.getString(KEY_REGISTERED_KEY, null)
        )
    }

    fun markRegistered(token: String, keyId: String) = synchronized(lock) {
        if (prefs.getString(KEY_TOKEN, null) != token) return@synchronized
        prefs.edit().putString(KEY_REGISTERED_KEY, keyId).remove(KEY_LEGACY_PENDING).apply()
    }

    companion object {
        private const val PREFS_NAME = "alarm_push_state"
        private const val KEY_TOKEN = "fcm_token"
        private const val KEY_UPDATED_AT = "fcm_token_updated_at_epoch_ms"
        private const val KEY_REGISTERED_KEY = "fcm_token_registered_key"
        private const val KEY_LEGACY_PENDING = "fcm_token_registration_pending"
        private val lock = Any()
    }
}
