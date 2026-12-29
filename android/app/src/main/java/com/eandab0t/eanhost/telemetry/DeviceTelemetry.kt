package com.eandab0t.eanhost.telemetry

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.StatFs
import com.eandab0t.eanhost.net.HeartbeatTelemetry

/**
 * Real, Android-measured values for the Home tab and outbound
 * heartbeats — correction #8 (phase2.1 review Part1): no placeholder
 * zeros anywhere in here. Each getter returns null, not 0, for a
 * metric this platform/device genuinely cannot report, and callers
 * must render that as "unavailable", never as a value.
 *
 * What's measurable without a Termux/root shell-out, and why the rest
 * isn't:
 *  - Memory: real, via ActivityManager.MemoryInfo (whole-device) and
 *    Runtime (this process's own heap).
 *  - Storage: real, via StatFs on the app's own files dir.
 *  - Battery: real, via the sticky ACTION_BATTERY_CHANGED broadcast
 *    (no permission needed) — percentage and temperature.
 *  - Per-process/whole-device CPU%: Android has had no public,
 *    permission-free API for this since API 26 (ActivityManager's
 *    getProcessMemoryInfo-style CPU counters were removed); reading
 *    /proc/stat works on some OEM builds but isn't guaranteed and
 *    would be exactly the kind of "mostly works, silently lies on one
 *    device" measurement Part1 warns against, so this reports null
 *    rather than a number that can't be trusted everywhere this app
 *    runs, down to the 600MB-RAM tablet.
 */
class DeviceTelemetry(private val ctx: Context) {
    fun memUsedMb(): Long {
        val mi = ActivityManager.MemoryInfo()
        (ctx.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager).getMemoryInfo(mi)
        return (mi.totalMem - mi.availMem) / (1024 * 1024)
    }

    fun memTotalMb(): Long {
        val mi = ActivityManager.MemoryInfo()
        (ctx.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager).getMemoryInfo(mi)
        return mi.totalMem / (1024 * 1024)
    }

    fun appHeapUsedMb(): Long {
        val rt = Runtime.getRuntime()
        return (rt.totalMemory() - rt.freeMemory()) / (1024 * 1024)
    }

    fun storageFreeMb(): Long {
        val stat = StatFs(ctx.filesDir.absolutePath)
        return (stat.availableBytes) / (1024 * 1024)
    }

    fun storageTotalMb(): Long {
        val stat = StatFs(ctx.filesDir.absolutePath)
        return (stat.totalBytes) / (1024 * 1024)
    }

    private fun batteryIntent(): Intent? =
        ctx.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))

    /** 0-100, or null if the sticky battery intent isn't available
     * (can happen transiently right at boot). */
    fun batteryPct(): Int? {
        val i = batteryIntent() ?: return null
        val level = i.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val scale = i.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
        if (level < 0 || scale <= 0) return null
        return (level * 100 / scale)
    }

    /** Degrees Celsius, or null — some OEM builds don't populate this
     * extra at all, which is exactly the "not every device" case Part1
     * calls out by name. */
    fun batteryTempC(): Double? {
        val i = batteryIntent() ?: return null
        val tenths = i.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE)
        return if (tenths == Int.MIN_VALUE) null else tenths / 10.0
    }

    /** No public, permission-free per-device CPU utilization API
     * exists on modern Android (see class doc) — honestly null rather
     * than a number this app cannot stand behind on every device it
     * targets, including the 600MB-RAM low-end tablet. */
    fun cpuPct(): Double? = null

    fun toHeartbeat(): HeartbeatTelemetry {
        val activityManager = ctx.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val memory = ActivityManager.MemoryInfo().also(activityManager::getMemoryInfo)
        return HeartbeatTelemetry(
            cpuPct = cpuPct(),
            memUsedMb = (memory.totalMem - memory.availMem) / (1024 * 1024),
            memTotalMb = memory.totalMem / (1024 * 1024),
            diskFreeMb = storageFreeMb(),
        )
    }
}
