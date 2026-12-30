package com.eandab0t.eanhost.ui

import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.fragment.app.Fragment
import com.eandab0t.eanhost.HostingForegroundService
import com.eandab0t.eanhost.R
import com.eandab0t.eanhost.appmanager.AppManager
import com.eandab0t.eanhost.runtime.provider.ProcessState
import com.eandab0t.eanhost.workload.WorkloadInstance
import com.eandab0t.eanhost.workload.WorkloadSpec
import java.io.File

/**
 * Real workload management — Part3's Servers tab. Only the safe,
 * predefined test workload kinds are offered (echo/delay/counter),
 * matching WorkloadSupervisor's whitelist; this milestone does not
 * expose arbitrary command execution anywhere.
 */
class ServersFragment : Fragment() {
    private lateinit var listContainer: LinearLayout
    private lateinit var appListContainer: LinearLayout
    private val handler = Handler(Looper.getMainLooper())
    private val refreshCallback = Runnable { refresh() }
    private var expandedLogId: String? = null
    private var expandedAppLogId: String? = null
    private var pendingImportAppId: String? = null

    private val importLauncher: ActivityResultLauncher<Array<String>> =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
            val id = pendingImportAppId
            pendingImportAppId = null
            if (uri == null || id == null) return@registerForActivityResult
            importAppFromUri(uri, id)
        }

    private fun importAppFromUri(uri: Uri, appId: String) {
        val ctx = requireContext()
        val appManager = HostingForegroundService.appManager
        if (appManager == null) {
            android.widget.Toast.makeText(ctx, "application manager is not available", android.widget.Toast.LENGTH_SHORT).show()
            return
        }
        // Copy the picked document into app-private storage first — a
        // content:// Uri isn't a java.io.File AppManager can inspect
        // directly, and this app must never assume broad filesystem
        // access to whatever the picker resolved to.
        val staged = File(ctx.cacheDir, "import-$appId-${System.currentTimeMillis()}.zip")
        try {
            ctx.contentResolver.openInputStream(uri)?.use { input ->
                staged.outputStream().use { output -> input.copyTo(output) }
            }
            val result = appManager.importApp(staged, appId)
            when (result) {
                is AppManager.Result.Ok -> android.widget.Toast.makeText(ctx, "imported '$appId'", android.widget.Toast.LENGTH_SHORT).show()
                is AppManager.Result.Rejected -> android.widget.Toast.makeText(ctx, "rejected: ${result.reason}", android.widget.Toast.LENGTH_LONG).show()
            }
        } catch (e: Exception) {
            android.widget.Toast.makeText(ctx, "import failed: ${e.message}", android.widget.Toast.LENGTH_LONG).show()
        } finally {
            staged.delete()
        }
        refresh()
    }

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        val ctx = requireContext()
        val root = ScrollView(ctx).apply {
            setBackgroundColor(ContextCompat.getColor(ctx, R.color.graphite_bg))
            setPadding(32, 32, 32, 32)
        }
        val col = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        root.addView(col)

        col.addView(TextView(ctx).apply {
            text = "Servers"
            setTextColor(ContextCompat.getColor(ctx, R.color.text_primary))
            textSize = 20f
            setPadding(0, 0, 0, 16)
        })

        val registerRow = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
        val kindSpinner = Spinner(ctx).apply {
            adapter = ArrayAdapter(ctx, android.R.layout.simple_spinner_dropdown_item, listOf("echo", "delay", "counter"))
        }
        val idInput = EditText(ctx).apply { hint = "workload id" }
        val argInput = EditText(ctx).apply { hint = "arg (echo text / delay seconds)" }
        registerRow.addView(kindSpinner)
        col.addView(registerRow)
        col.addView(idInput)
        col.addView(argInput)
        val registerBtn = Button(ctx).apply { text = "Register test workload" }
        col.addView(registerBtn)
        registerBtn.setOnClickListener {
            val id = idInput.text.toString().trim()
            val kind = kindSpinner.selectedItem as String
            val arg = argInput.text.toString().trim()
            if (id.isNotEmpty()) {
                val supervisor = HostingForegroundService.supervisor ?: return@setOnClickListener
                // register() is idempotent by id (correction #4): a
                // duplicate tap with the same id reuses the existing
                // instance rather than spawning a second one.
                supervisor.register(WorkloadSpec(id = id, kind = kind, arg = arg))
                supervisor.start(id)
                idInput.setText("")
                refresh()
            }
        }

        listContainer = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL; setPadding(0, 24, 0, 0) }
        col.addView(listContainer)

        col.addView(TextView(ctx).apply {
            text = "Applications"
            setTextColor(ContextCompat.getColor(ctx, R.color.text_primary))
            textSize = 20f
            setPadding(0, 32, 0, 16)
        })
        col.addView(TextView(ctx).apply {
            text = "Imported Python/Node applications, managed by AppManager (phase2.3)."
            setTextColor(ContextCompat.getColor(ctx, R.color.text_muted))
            textSize = 12f
            setPadding(0, 0, 0, 12)
        })

        val appIdInput = EditText(ctx).apply { hint = "application id for the imported zip" }
        col.addView(appIdInput)
        val importBtn = Button(ctx).apply { text = "Import application (.zip)" }
        col.addView(importBtn)
        importBtn.setOnClickListener {
            val id = appIdInput.text.toString().trim()
            if (id.isEmpty()) {
                android.widget.Toast.makeText(ctx, "enter an application id first", android.widget.Toast.LENGTH_SHORT).show()
            } else {
                pendingImportAppId = id
                importLauncher.launch(arrayOf("application/zip", "application/octet-stream"))
            }
        }

        appListContainer = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL; setPadding(0, 16, 0, 0) }
        col.addView(appListContainer)

        return root
    }

    override fun onResume() {
        super.onResume()
        refresh()
    }

    override fun onPause() {
        super.onPause()
        handler.removeCallbacks(refreshCallback)
    }

    private fun refresh() {
        handler.removeCallbacks(refreshCallback)
        if (!isResumed || view == null) return
        val ctx = requireContext()
        listContainer.removeAllViews()
        val workloads = HostingForegroundService.supervisor?.list() ?: emptyList()
        if (workloads.isEmpty()) {
            listContainer.addView(TextView(ctx).apply {
                text = "No workloads registered yet."
                setTextColor(ContextCompat.getColor(ctx, R.color.text_muted))
            })
        }
        for (w in workloads) {
            listContainer.addView(buildWorkloadRow(ctx, w))
        }

        appListContainer.removeAllViews()
        val apps = HostingForegroundService.appManager?.listApps() ?: emptyList()
        if (apps.isEmpty()) {
            appListContainer.addView(TextView(ctx).apply {
                text = "No applications imported yet."
                setTextColor(ContextCompat.getColor(ctx, R.color.text_muted))
            })
        }
        for (a in apps) {
            appListContainer.addView(buildAppRow(ctx, a))
        }

        handler.postDelayed(refreshCallback, 2000)
    }

    private fun appStateColor(ctx: android.content.Context, state: ProcessState): Int = when (state) {
        ProcessState.RUNNING -> ContextCompat.getColor(ctx, R.color.status_green)
        ProcessState.CRASHED, ProcessState.RESTART_LIMIT_REACHED, ProcessState.TIMED_OUT ->
            ContextCompat.getColor(ctx, R.color.status_red)
        ProcessState.STARTING -> ContextCompat.getColor(ctx, R.color.status_amber)
        else -> ContextCompat.getColor(ctx, R.color.text_muted)
    }

    private fun buildAppRow(ctx: android.content.Context, status: AppManager.AppStatus): View {
        val am = HostingForegroundService.appManager
        val record = status.record
        val card = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(16, 16, 16, 16)
            setBackgroundColor(ContextCompat.getColor(ctx, R.color.graphite_surface))
            val lp = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
            lp.setMargins(0, 0, 0, 12)
            layoutParams = lp
        }
        card.addView(TextView(ctx).apply {
            text = "${record.id}  (${record.runtime}, v${record.version})"
            setTextColor(ContextCompat.getColor(ctx, R.color.text_primary))
            typeface = android.graphics.Typeface.MONOSPACE
            textSize = 14f
        })
        card.addView(TextView(ctx).apply {
            text = "state=${status.observedState}  pid=${status.pid ?: "-"}  lastExit=${status.lastExitCode ?: "-"}  crashes=${record.crashHistory.size}"
            setTextColor(appStateColor(ctx, status.observedState))
            typeface = android.graphics.Typeface.MONOSPACE
            textSize = 12f
        })

        val btnRow = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
        card.addView(btnRow)
        btnRow.addView(Button(ctx).apply { text = "Start" }.also {
            it.setOnClickListener { am?.start(record.id); refresh() }
        })
        btnRow.addView(Button(ctx).apply { text = "Stop" }.also {
            it.setOnClickListener { am?.stop(record.id); refresh() }
        })
        btnRow.addView(Button(ctx).apply { text = "Restart" }.also {
            it.setOnClickListener { am?.restart(record.id); refresh() }
        })
        btnRow.addView(Button(ctx).apply { text = "Logs" }.also {
            it.setOnClickListener {
                expandedAppLogId = if (expandedAppLogId == record.id) null else record.id
                refresh()
            }
        })
        btnRow.addView(Button(ctx).apply { text = "Rollback" }.also {
            it.setOnClickListener {
                val result = am?.rollback(record.id)
                if (result is AppManager.Result.Rejected) {
                    android.widget.Toast.makeText(ctx, result.reason, android.widget.Toast.LENGTH_LONG).show()
                }
                refresh()
            }
        })
        btnRow.addView(Button(ctx).apply { text = "Remove" }.also {
            it.setOnClickListener { am?.remove(record.id, confirmed = true); refresh() }
        })

        if (expandedAppLogId == record.id) {
            val logText = am?.let { (it.logLines(record.id, "stdout", 25) + it.logLines(record.id, "stderr", 25)) }
                ?.joinToString("\n")?.ifEmpty { "(no log output yet)" } ?: "(unavailable)"
            card.addView(TextView(ctx).apply {
                text = logText
                setTextColor(ContextCompat.getColor(ctx, R.color.text_muted))
                typeface = android.graphics.Typeface.MONOSPACE
                textSize = 11f
                setPadding(0, 12, 0, 0)
            })
        }
        return card
    }

    private fun stateColor(ctx: android.content.Context, w: WorkloadInstance): Int = when (w.state.name) {
        "RUNNING" -> ContextCompat.getColor(ctx, R.color.status_green)
        "CRASHED", "RESTART_LIMIT_REACHED", "TIMED_OUT" -> ContextCompat.getColor(ctx, R.color.status_red)
        "STARTING" -> ContextCompat.getColor(ctx, R.color.status_amber)
        else -> ContextCompat.getColor(ctx, R.color.text_muted)
    }

    private fun buildWorkloadRow(ctx: android.content.Context, w: WorkloadInstance): View {
        val card = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(16, 16, 16, 16)
            setBackgroundColor(ContextCompat.getColor(ctx, R.color.graphite_surface))
            val lp = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
            lp.setMargins(0, 0, 0, 12)
            layoutParams = lp
        }
        card.addView(TextView(ctx).apply {
            text = "${w.spec.id}  (${w.spec.kind})"
            setTextColor(ContextCompat.getColor(ctx, R.color.text_primary))
            typeface = android.graphics.Typeface.MONOSPACE
            textSize = 14f
        })
        card.addView(TextView(ctx).apply {
            text = "state=${w.state}  restarts=${w.restartCount.get()}/${w.spec.maxRestarts}"
            setTextColor(stateColor(ctx, w))
            typeface = android.graphics.Typeface.MONOSPACE
            textSize = 12f
        })

        val btnRow = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
        card.addView(btnRow)
        val supervisor = HostingForegroundService.supervisor
        btnRow.addView(Button(ctx).apply { text = "Start" }.also {
            it.setOnClickListener { supervisor?.start(w.spec.id); refresh() }
        })
        btnRow.addView(Button(ctx).apply { text = "Stop" }.also {
            it.setOnClickListener { supervisor?.stop(w.spec.id); refresh() }
        })
        btnRow.addView(Button(ctx).apply { text = "Restart" }.also {
            it.setOnClickListener { supervisor?.restart(w.spec.id); refresh() }
        })
        btnRow.addView(Button(ctx).apply { text = "Logs" }.also {
            it.setOnClickListener {
                expandedLogId = if (expandedLogId == w.spec.id) null else w.spec.id
                refresh()
            }
        })
        btnRow.addView(Button(ctx).apply { text = "Remove" }.also {
            it.setOnClickListener { supervisor?.remove(w.spec.id); refresh() }
        })

        if (expandedLogId == w.spec.id) {
            val logText = w.snapshotLog().takeLast(50).joinToString("\n").ifEmpty { "(no log output yet)" }
            card.addView(TextView(ctx).apply {
                text = logText
                setTextColor(ContextCompat.getColor(ctx, R.color.text_muted))
                typeface = android.graphics.Typeface.MONOSPACE
                textSize = 11f
                setPadding(0, 12, 0, 0)
            })
            card.addView(Button(ctx).apply { text = "Clear displayed log" }.also {
                it.setOnClickListener { w.clearDisplayedLog(); refresh() }
            })
        }
        return card
    }
}
