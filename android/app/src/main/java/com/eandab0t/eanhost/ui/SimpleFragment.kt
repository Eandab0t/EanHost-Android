package com.eandab0t.eanhost.ui

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.fragment.app.Fragment
import com.eandab0t.eanhost.HostingForegroundService
import com.eandab0t.eanhost.R
import com.eandab0t.eanhost.runtime.RuntimeManager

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
        val rt = Runtime.getRuntime()
        val usedMb = (rt.totalMemory() - rt.freeMemory()) / (1024 * 1024)
        val state = HostingForegroundService.connState
        val workloads = HostingForegroundService.supervisor?.list()?.size ?: 0
        return """
            Node identity:        (not yet enrolled — see Hub tab)
            Controller connection: ${state.name}
            CPU usage:             (not yet wired — see docs/v2 compat matrix)
            App heap used:         ${usedMb} MB  (this process only, not whole-device memory)
            Running workloads:     $workloads
            Warnings:              none
        """.trimIndent()
    }
}

class ServersFragment : SimpleFragment("Servers") {
    override fun body(): String {
        val workloads = HostingForegroundService.supervisor?.list() ?: emptyList()
        if (workloads.isEmpty()) {
            return "No workloads registered yet.\n\nThis milestone ships the safe whitelisted kinds only:\necho, delay, counter — see WorkloadSupervisor.kt."
        }
        return workloads.joinToString("\n\n") { w ->
            "id=${w.spec.id}  kind=${w.spec.kind}  state=${w.state}  restarts=${w.restartCount.get()}/${w.spec.maxRestarts}"
        }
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

class HubFragment : SimpleFragment("Hub") {
    override fun body(): String {
        val rt = RuntimeManager(requireContext())
        val termux = if (rt.isTermuxInstalled()) "installed (allow-list not yet confirmed)" else "not installed"
        return """
            Controller address:    not configured
            Enrollment status:     not started
            Pinned fingerprint:    none

            Termux:                $termux
            (see docs/v2/termux-licensing-review.md for why this app
             only talks to Termux over its supported IPC surface)
        """.trimIndent()
    }
}
