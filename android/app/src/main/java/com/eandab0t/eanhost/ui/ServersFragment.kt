package com.eandab0t.eanhost.ui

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
import androidx.core.content.ContextCompat
import androidx.fragment.app.Fragment
import com.eandab0t.eanhost.HostingForegroundService
import com.eandab0t.eanhost.R
import com.eandab0t.eanhost.workload.WorkloadInstance
import com.eandab0t.eanhost.workload.WorkloadSpec

/**
 * Real workload management — Part3's Servers tab. Only the safe,
 * predefined test workload kinds are offered (echo/delay/counter),
 * matching WorkloadSupervisor's whitelist; this milestone does not
 * expose arbitrary command execution anywhere.
 */
class ServersFragment : Fragment() {
    private lateinit var listContainer: LinearLayout
    private val handler = Handler(Looper.getMainLooper())
    private var expandedLogId: String? = null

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

        return root
    }

    override fun onResume() {
        super.onResume()
        refresh()
    }

    override fun onPause() {
        super.onPause()
        handler.removeCallbacksAndMessages(null)
    }

    private fun refresh() {
        if (!isAdded) return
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
        handler.postDelayed({ refresh() }, 2000)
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
