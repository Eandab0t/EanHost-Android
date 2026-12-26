package com.eandab0t.eanhost.identity

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey

/**
 * Saved controller connection settings (correction #3, phase2.1
 * review): host, port, the fingerprint the operator has confirmed,
 * and whether boot recovery should reconnect automatically. Same
 * EncryptedSharedPreferences store as [NodeIdentity] uses, for the
 * same reason — a confirmed controller fingerprint is a trust
 * decision, not ordinary app config.
 */
data class ConnectionSettings(
    val controllerHost: String,
    val controllerPort: Int,
    val pinnedFingerprint: String,
    val bootRecoveryEnabled: Boolean,
) {
    fun save(ctx: Context) {
        openPrefs(ctx).edit()
            .putString(KEY_HOST, controllerHost)
            .putInt(KEY_PORT, controllerPort)
            .putString(KEY_FP, pinnedFingerprint)
            .putBoolean(KEY_BOOT, bootRecoveryEnabled)
            .apply()
    }

    companion object {
        private const val PREFS = "eanhost_settings"
        private const val KEY_HOST = "controller_host"
        private const val KEY_PORT = "controller_port"
        private const val KEY_FP = "pinned_fingerprint"
        private const val KEY_BOOT = "boot_recovery_enabled"

        fun openPrefs(ctx: Context): SharedPreferences {
            val masterKey = MasterKey.Builder(ctx).setKeyScheme(MasterKey.KeyScheme.AES256_GCM).build()
            return EncryptedSharedPreferences.create(
                ctx, PREFS, masterKey,
                EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM,
            )
        }

        fun load(ctx: Context): ConnectionSettings? {
            val p = openPrefs(ctx)
            val host = p.getString(KEY_HOST, null) ?: return null
            return ConnectionSettings(
                controllerHost = host,
                controllerPort = p.getInt(KEY_PORT, 7443),
                pinnedFingerprint = p.getString(KEY_FP, "") ?: "",
                bootRecoveryEnabled = p.getBoolean(KEY_BOOT, false),
            )
        }
    }
}
