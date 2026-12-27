package com.eandab0t.eanhost

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import com.eandab0t.eanhost.appmanager.AppManager
import com.eandab0t.eanhost.appmanager.AppOpPendingStore
import com.eandab0t.eanhost.appmanager.ApprovedArtifactStore
import com.eandab0t.eanhost.appmanager.CompletedAppOpLedger
import com.eandab0t.eanhost.identity.ConnectionSettings
import com.eandab0t.eanhost.identity.NodeIdentity
import com.eandab0t.eanhost.net.ClientConfig
import com.eandab0t.eanhost.net.ConnState
import com.eandab0t.eanhost.net.EanHubClient
import com.eandab0t.eanhost.runtime.provider.AppRuntime
import com.eandab0t.eanhost.runtime.provider.LocalSubprocessProvider
import com.eandab0t.eanhost.runtime.provider.TermuxRunnerClient
import com.eandab0t.eanhost.runtime.provider.TermuxSupervisedProvider
import com.eandab0t.eanhost.runtime.provider.selectProviders
import com.eandab0t.eanhost.telemetry.DeviceTelemetry
import com.eandab0t.eanhost.workload.CompletedJobLedger
import com.eandab0t.eanhost.workload.PendingResultStore
import com.eandab0t.eanhost.workload.WorkloadStore
import com.eandab0t.eanhost.workload.WorkloadSupervisor
import java.io.File

/**
 * Keeps the EAN-Hub connection and registered workloads alive while
 * the app is backgrounded, using Android's supported foreground-
 * service API (not a bypass of background-execution limits — see
 * docs/v2/background-execution.md for what Android still restricts
 * even with this in place).
 *
 * Workloads are supervised by [WorkloadSupervisor] independently of
 * [EanHubClient]'s connection state: per Part 4, the controller going
 * offline must not stop an already-running workload.
 */
class HostingForegroundService : Service() {
    companion object {
        const val CHANNEL_ID = "eanhost_hosting"
        const val NOTIFICATION_ID = 1
        // The fixed port the installed-into-Termux workload_runner.py
        // is expected to listen on (see that script's own argv[1]
        // handling) — fixed, not ephemeral, because production has no
        // way to read back an ephemeral port a RUN_COMMAND-launched
        // process printed to its own stdout.
        const val TERMUX_RUNNER_PORT = 8733
        @Volatile var supervisor: WorkloadSupervisor? = null
            private set
        @Volatile var appManager: AppManager? = null
            private set
        @Volatile var connState: ConnState = ConnState.DISCONNECTED
            private set
        @Volatile var lastError: String? = null
            private set
        @Volatile var nodeId: String = ""
            private set

        /** The live config, so a repeated Intent with the same values
         * is a no-op rather than a needless reconnect — correction #8. */
        @Volatile private var activeConfigKey: String? = null
    }

    private var client: EanHubClient? = null
    private var clientThread: Thread? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        if (supervisor == null) {
            // correction #10/#11: don't drop registered workloads if the
            // service is merely restarted by the OS while still alive;
            // restore anything a previous process had persisted.
            val store = WorkloadStore(filesDir)
            supervisor = WorkloadSupervisor(store).also { it.restoreFrom() }
        }
        if (appManager == null) {
            // §8.3/§8.4 integration: AppManager now actually backs the
            // real foreground service, not only test construction.
            // Providers are discovered fresh (never assumed present) —
            // an unavailable runtime (no python3/node on this device)
            // is simply not offered, never faked as working.
            // Phase2.4's remaining piece: TermuxSupervisedProvider is now
            // actually registered here, not only reachable from tests.
            // selectProviders() pings the real runner before trusting it
            // at all — an operator who never installed/started the
            // companion runner (see
            // assets/termux/workload_runner.py's own docstring for that
            // one-time step) simply falls back to LocalSubprocessProvider,
            // never a fabricated "Termux is hosting this" claim.
            val termuxProvider = TermuxSupervisedProvider(TermuxRunnerClient(port = TERMUX_RUNNER_PORT))
            val providers = selectProviders(
                termux = termuxProvider,
                localPython = LocalSubprocessProvider.python(),
                localNode = LocalSubprocessProvider.node(),
            )
            appManager = AppManager(
                appsRoot = File(filesDir, "apps"),
                dataRoot = File(filesDir, "apps_data"),
                envDir = File(filesDir, "apps_env"),
                stateDir = File(filesDir, "apps_state"),
                providers = providers,
            )
            // Independent-review contract: a crash/kill that left an
            // operation mid-flight must come back as "uncertain," never
            // silently re-started — see AppManager.recoverAfterRestart.
            appManager?.recoverAfterRestart()
        }
        createChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForeground(NOTIFICATION_ID, buildNotification("starting"))

        if (intent?.getBooleanExtra("disconnect", false) == true) {
            client?.stop()
            clientThread?.join(3000)
            client = null
            activeConfigKey = null
            connState = ConnState.DISCONNECTED
            updateNotification("disconnected")
            stopSelf()
            return START_NOT_STICKY
        }

        // Correction #11 (phase2.1): auto-restore the saved connection
        // config on service restart instead of requiring the intent to
        // carry it every time — a process death (OS memory pressure,
        // not a user "disconnect") must not strand the agent
        // unreachable until the user reopens the app and re-enters
        // settings by hand.
        val saved = ConnectionSettings.load(applicationContext)
        val host = intent?.getStringExtra("controller_host") ?: saved?.controllerHost
        val port = intent?.getIntExtra("controller_port", -1)?.takeIf { it > 0 } ?: saved?.controllerPort ?: 7443
        val pin = intent?.getStringExtra("pinned_fingerprint") ?: saved?.pinnedFingerprint ?: ""
        val allowTOFU = intent?.getBooleanExtra("allow_tofu", false) ?: false

        if (intent?.hasExtra("controller_host") == true) {
            ConnectionSettings(host ?: "", port, pin, saved?.bootRecoveryEnabled ?: false).save(applicationContext)
        }

        if (host == null) return START_STICKY

        val configKey = "$host:$port:$pin:$allowTOFU"
        // Correction #8 (phase2.1 review Part2): a config change must
        // actually tear down the old connection before starting the
        // new one. The previous version's `client == null` guard meant
        // a second startService() call — e.g. the Hub tab's "Save &
        // Connect" after editing the host — did nothing at all: the
        // stale client kept running the old config forever, and a
        // naive fix (always replace `client`) would instead leak the
        // old client's socket and heartbeat thread. stop() joins both
        // before we replace the reference.
        if (configKey == activeConfigKey && client != null) return START_STICKY
        client?.stop()
        clientThread?.join(3000)

        val identity = NodeIdentity.loadOrGenerate(applicationContext, Build.MODEL ?: "android-node")
        nodeId = identity.nodeId
        val cfg = ClientConfig(host, port, pin, allowTOFU = allowTOFU)
        val telemetry = DeviceTelemetry(applicationContext)
        val pendingResults = PendingResultStore(filesDir)
        val completedJobs = CompletedJobLedger(filesDir)
        val appOpPending = AppOpPendingStore(File(filesDir, "apps_state"))
        val completedAppOps = CompletedAppOpLedger(File(filesDir, "apps_state"))
        val approvedArtifacts = ApprovedArtifactStore(File(filesDir, "approved_artifacts"))
        activeConfigKey = configKey
        client = EanHubClient(
            cfg, identity, supervisor!!, pendingResults, completedJobs,
            appManager = appManager, appOpPending = appOpPending, completedAppOps = completedAppOps,
            approvedArtifacts = approvedArtifacts, telemetry = telemetry::toHeartbeat,
        ) { state, detail ->
            connState = state
            lastError = detail
            nodeId = identity.nodeId
            updateNotification(state.name.lowercase() + (detail?.let { ": $it" } ?: ""))
        }
        clientThread = Thread { client?.run() }.also { it.isDaemon = true; it.start() }

        // START_STICKY: Android restarts this service after it's killed
        // for resources, which is the documented, supported way to
        // survive memory pressure — not a guarantee against every OEM's
        // own battery-optimization kill, which is why Settings must also
        // surface "exempt from battery optimization" as a user action,
        // not something this app can force. See docs/v2/background-execution.md.
        return START_STICKY
    }

    override fun onDestroy() {
        client?.stop()
        clientThread?.join(3000)
        client = null
        activeConfigKey = null
        super.onDestroy()
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val chan = NotificationChannel(CHANNEL_ID, "EanHost hosting", NotificationManager.IMPORTANCE_LOW)
            getSystemService(NotificationManager::class.java).createNotificationChannel(chan)
        }
    }

    private fun buildNotification(status: String): Notification =
        NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("EanHost")
            .setContentText("Status: $status")
            .setSmallIcon(android.R.drawable.ic_menu_manage)
            .setOngoing(true)
            .build()

    private fun updateNotification(status: String) {
        val nm = getSystemService(NotificationManager::class.java)
        nm.notify(NOTIFICATION_ID, buildNotification(status))
    }
}
