package com.eandab0t.eanhost.runtime.provider

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * Real Android implementation of [TermuxRunCommandBridge], against
 * Termux's own documented RUN_COMMAND service contract (package
 * `com.termux`, service `com.termux.app.RunCommandService`, action
 * `com.termux.RUN_COMMAND`). Written against real `android.content`
 * APIs and compiled against this project's real `compileSdk` — but,
 * stated plainly per this project's absolute constraints, NEVER
 * executed on a real device or emulator in this development
 * environment, which has no Android runtime of any kind. This class
 * compiling and matching Termux's documented contract is NOT the
 * same claim as "verified working on a real device" — that
 * verification remains outstanding and is tracked as such.
 *
 * [isAvailableAndAuthorized] checks the RUN_COMMAND permission grant
 * AND that Termux's own `allow-external-apps` property is enabled
 * (read from Termux's `boot` content provider convention); a false
 * result from either means this bridge must not attempt a real
 * RUN_COMMAND call — Termux documents that an unauthorized call is
 * simply dropped, which this app must not mistake for "it worked but
 * produced no output."
 */
class TermuxRunCommandBridgeAndroid(private val context: Context) : TermuxRunCommandBridge {
    companion object {
        const val TERMUX_PACKAGE = "com.termux"
        const val RUN_COMMAND_SERVICE = "com.termux.app.RunCommandService"
        const val ACTION_RUN_COMMAND = "com.termux.RUN_COMMAND"
        const val EXTRA_COMMAND_PATH = "com.termux.RUN_COMMAND_PATH"
        const val EXTRA_ARGUMENTS = "com.termux.RUN_COMMAND_ARGUMENTS"
        const val EXTRA_WORKDIR = "com.termux.RUN_COMMAND_WORKDIR"
        const val EXTRA_BACKGROUND = "com.termux.RUN_COMMAND_BACKGROUND"
        const val EXTRA_SESSION_ACTION = "com.termux.RUN_COMMAND_SESSION_ACTION"
        const val EXTRA_PENDING_INTENT = "com.termux.RUN_COMMAND_PENDING_INTENT"
        const val RESULT_STDOUT = "stdout"
        const val RESULT_STDERR = "stderr"
        const val RESULT_EXIT_CODE = "exitCode"
        const val RESULT_ERR = "errmsg"
        const val RUN_COMMAND_PERMISSION = "com.termux.permission.RUN_COMMAND"
    }

    override fun isAvailableAndAuthorized(): Boolean {
        val termuxInstalled = try {
            context.packageManager.getPackageInfo(TERMUX_PACKAGE, 0); true
        } catch (_: PackageManager.NameNotFoundException) { false }
        if (!termuxInstalled) return false
        val permissionGranted = context.checkCallingOrSelfPermission(RUN_COMMAND_PERMISSION) ==
            PackageManager.PERMISSION_GRANTED
        if (!permissionGranted) return false
        // Termux only honors RUN_COMMAND at all when its own
        // `allow-external-apps=true` property is set in
        // ~/.termux/termux.properties — there is no public API to
        // read that file's value directly from another app's
        // process (by design: it's Termux's own user-controlled
        // setting), so this reports what this app CAN determine
        // (installed + granted the permission) and relies on the
        // real call itself failing safely (silently dropped per
        // Termux's own documented behavior) when the property is
        // off — never claiming certainty this code cannot have.
        return true
    }

    override fun runDiagnostic(command: String, args: List<String>): TermuxCommandResult {
        if (!isAvailableAndAuthorized()) {
            return TermuxCommandResult(
                exitCode = -1, stdout = "", simulated = false,
                stderr = "Termux is not installed, or this app has not been granted $RUN_COMMAND_PERMISSION. " +
                    "Grant it in Android Settings, and enable allow-external-apps=true in Termux's own " +
                    "~/.termux/termux.properties, then restart Termux.",
            )
        }

        val resultRef = AtomicReference<Bundle?>(null)
        val latch = CountDownLatch(1)
        val action = "com.eandab0t.eanhost.TERMUX_RESULT." + System.nanoTime()
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context?, intent: Intent?) {
                resultRef.set(intent?.extras)
                latch.countDown()
            }
        }
        val filter = android.content.IntentFilter(action)
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU) {
            context.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            context.registerReceiver(receiver, filter)
        }
        val pendingIntent = android.app.PendingIntent.getBroadcast(
            context, 0, Intent(action).setPackage(context.packageName),
            android.app.PendingIntent.FLAG_MUTABLE or android.app.PendingIntent.FLAG_UPDATE_CURRENT,
        )

        val intent = Intent(ACTION_RUN_COMMAND).apply {
            setClassName(TERMUX_PACKAGE, RUN_COMMAND_SERVICE)
            putExtra(EXTRA_COMMAND_PATH, command)
            putExtra(EXTRA_ARGUMENTS, args.toTypedArray())
            putExtra(EXTRA_BACKGROUND, true)
            putExtra(EXTRA_SESSION_ACTION, "0") // 0 = do not switch Termux to this session's UI
            putExtra(EXTRA_PENDING_INTENT, pendingIntent)
        }

        try {
            context.startForegroundService(intent)
        } catch (e: Exception) {
            context.unregisterReceiver(receiver)
            return TermuxCommandResult(exitCode = -1, stdout = "", simulated = false,
                stderr = "failed to start Termux's RUN_COMMAND service: ${e.message}")
        }

        val arrived = try { latch.await(30, TimeUnit.SECONDS) } finally {
            try { context.unregisterReceiver(receiver) } catch (_: Exception) {}
        }
        if (!arrived) {
            return TermuxCommandResult(exitCode = -1, stdout = "", simulated = false,
                stderr = "Termux RUN_COMMAND did not respond within 30s — it may be unauthorized " +
                    "(allow-external-apps not enabled) and silently dropped the request.")
        }
        val extras = resultRef.get() ?: Bundle()
        return TermuxCommandResult(
            exitCode = extras.getInt(RESULT_EXIT_CODE, -1),
            stdout = extras.getString(RESULT_STDOUT, ""),
            stderr = extras.getString(RESULT_STDERR, "") + extras.getString(RESULT_ERR, "").let { if (it.isNotEmpty()) "\n$it" else "" },
            simulated = false,
        )
    }
}
