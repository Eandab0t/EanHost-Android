package com.eandab0t.eanhost

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.eandab0t.eanhost.identity.ConnectionSettings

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
        val saved = ConnectionSettings.load(context) ?: return
        if (!saved.bootRecoveryEnabled) return
        val svc = Intent(context, HostingForegroundService::class.java)
        svc.putExtra("controller_host", saved.controllerHost)
        svc.putExtra("controller_port", saved.controllerPort)
        svc.putExtra("pinned_fingerprint", saved.pinnedFingerprint)
        context.startForegroundService(svc)
    }
}
