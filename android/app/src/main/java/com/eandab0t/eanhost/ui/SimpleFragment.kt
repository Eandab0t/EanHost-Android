package com.eandab0t.eanhost.ui

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.fragment.app.Fragment
import com.eandab0t.eanhost.HostingForegroundService
import com.eandab0t.eanhost.R
import com.eandab0t.eanhost.telemetry.DeviceTelemetry

/** Shared base for the five primary tabs: a title and a monospace body
 * of labeled fields. Real measurements are shown as-is; anything that
 * is not yet wired to a real source is explicitly labeled "(simulated)"
 * rather than presented as if it were live — per Part 5's instruction
 * to never let simulation data pass as real. */
abstract class SimpleFragment(private val titleText: String) : Fragment() {
    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        val v = inflater.inflate(R.layout.fragment_simple, container, false)
        v.findViewById<TextView>(R.id.title).text = titleText
        v.findViewById<TextView>(R.id.body).text = body()
        return v
    }

    abstract fun body(): String
}

class HomeFragment : SimpleFragment("Home") {
    override fun body(): String {
        val telemetry = DeviceTelemetry(requireContext())
        val state = HostingForegroundService.connState
        val nodeId = HostingForegroundService.nodeId
        val workloads = HostingForegroundService.supervisor?.list() ?: emptyList()
        val running = workloads.count { it.state.name == "RUNNING" }
        val battery = telemetry.batteryPct()
        val batteryTemp = telemetry.batteryTempC()
        val cpu = telemetry.cpuPct() // correction #8: always null on this platform — see DeviceTelemetry's doc
        return """
            Node identity:          ${nodeId.ifEmpty { "(not yet enrolled — see Hub tab)" }}
            Controller connection:  ${state.name}
            Device:                 ${android.os.Build.MODEL} (Android ${android.os.Build.VERSION.RELEASE}, ${System.getProperty("os.arch")})
            CPU usage:              ${cpu?.let { "%.1f%%".format(it) } ?: "unavailable on this platform"}
            Memory:                 ${telemetry.memUsedMb()} / ${telemetry.memTotalMb()} MB
            Storage free:           ${telemetry.storageFreeMb()} / ${telemetry.storageTotalMb()} MB
            Battery:                ${battery?.let { "$it%" } ?: "unavailable"}${batteryTemp?.let { "  (${"%.1f".format(it)} C)" } ?: ""}
            App heap used:          ${telemetry.appHeapUsedMb()} MB (this process only)
            Running workloads:      $running / ${workloads.size} registered
            Last connection error:  ${HostingForegroundService.lastError ?: "none"}
        """.trimIndent()
    }
}

class TerminalFragment : SimpleFragment("Terminal") {
    override fun body(): String =
        """
        Local diagnostic console (safe commands only).

        This milestone does not yet wire input; a PTY-backed terminal
        is evaluated for a later increment per the brief. No remote
        shell access is exposed through EAN-Hub in any milestone.
        """.trimIndent()
}

class FilesFragment : SimpleFragment("Files") {
    override fun body(): String =
        """
        Application-scoped storage only (this app's own sandboxed
        directory) — no broad filesystem access requested.

        Project directories, imports, and storage reporting are a
        later increment; see docs/v2/compatibility-matrix.md.
        """.trimIndent()
}
