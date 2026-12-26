package com.eandab0t.eanhost

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * Boot recovery is opt-in, not automatic: this receiver only checks the
 * user's stored preference (set in Settings) before doing anything.
 * Many OEM Android builds also restrict auto-start after boot
 * regardless of this manifest entry — documented as a real,
 * user-configurable-but-not-fully-controllable limitation in
 * docs/v2/background-execution.md, per Part 4's instruction not to
 * assume Android allows uninterrupted background execution everywhere.
 */
class BootRecoveryReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED) return
        val prefs = context.getSharedPreferences("eanhost_settings", Context.MODE_PRIVATE)
        if (!prefs.getBoolean("boot_recovery_enabled", false)) return
        val host = prefs.getString("controller_host", null) ?: return
        val svc = Intent(context, HostingForegroundService::class.java)
        svc.putExtra("controller_host", host)
        svc.putExtra("controller_port", prefs.getInt("controller_port", 7443))
        svc.putExtra("pinned_fingerprint", prefs.getString("pinned_fingerprint", ""))
        context.startForegroundService(svc)
    }
}
