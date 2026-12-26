package com.eandab0t.eanhost.ui

import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.fragment.app.Fragment
import com.eandab0t.eanhost.HostingForegroundService
import com.eandab0t.eanhost.R
import com.eandab0t.eanhost.identity.ConnectionSettings
import com.eandab0t.eanhost.net.ConnState
import com.eandab0t.eanhost.net.EanHubClient

/**
 * Real connection controls — Part3's Hub tab. Built programmatically
 * (no new layout XML) to keep this milestone's diff small; every
 * value shown is either the operator's own input or a live field read
 * from [HostingForegroundService] / [ConnectionSettings], never a
 * placeholder string.
 */
class HubFragment : Fragment() {
    private lateinit var statusView: TextView
    private lateinit var fingerprintView: TextView
    private lateinit var hostInput: EditText
    private lateinit var portInput: EditText
    private lateinit var fingerprintInput: EditText
    private lateinit var bootCheckbox: CheckBox
    private lateinit var allowTofuCheckbox: CheckBox
    private val handler = Handler(Looper.getMainLooper())
    private var probedFingerprint: String? = null

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        val ctx = requireContext()
        val root = ScrollView(ctx).apply {
            setBackgroundColor(ContextCompat.getColor(ctx, R.color.graphite_bg))
            setPadding(32, 32, 32, 32)
        }
        val col = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        root.addView(col)

        fun label(text: String) = TextView(ctx).apply {
            this.text = text
            setTextColor(ContextCompat.getColor(ctx, R.color.text_muted))
            textSize = 13f
            setPadding(0, 24, 0, 4)
        }

        col.addView(TextView(ctx).apply {
            text = "Hub"
            setTextColor(ContextCompat.getColor(ctx, R.color.text_primary))
            textSize = 20f
            setPadding(0, 0, 0, 16)
        })

        val saved = ConnectionSettings.load(ctx)

        col.addView(label("Controller host"))
        hostInput = EditText(ctx).apply { setText(saved?.controllerHost ?: "") }
        col.addView(hostInput)

        col.addView(label("Controller port"))
        portInput = EditText(ctx).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            setText((saved?.controllerPort ?: 7443).toString())
        }
        col.addView(portInput)

        col.addView(label("Trusted certificate fingerprint (sha256 hex) — leave blank, probe, then confirm"))
        fingerprintInput = EditText(ctx).apply { setText(saved?.pinnedFingerprint ?: "") }
        col.addView(fingerprintInput)

        fingerprintView = TextView(ctx).apply {
            setTextColor(ContextCompat.getColor(ctx, R.color.text_muted))
            textSize = 12f
            setPadding(0, 8, 0, 0)
            typeface = android.graphics.Typeface.MONOSPACE
        }
        col.addView(fingerprintView)

        val probeBtn = Button(ctx).apply { text = "Probe controller fingerprint" }
        col.addView(probeBtn)
        probeBtn.setOnClickListener { probeFingerprint() }

        bootCheckbox = CheckBox(ctx).apply {
            text = "Reconnect automatically on device boot"
            setTextColor(ContextCompat.getColor(ctx, R.color.text_muted))
            isChecked = saved?.bootRecoveryEnabled ?: false
        }
        col.addView(bootCheckbox)

        allowTofuCheckbox = CheckBox(ctx).apply {
            text = "Trust the controller's certificate on first connect (skip fingerprint confirmation — unsafe)"
            setTextColor(ContextCompat.getColor(ctx, R.color.status_amber))
            isChecked = false // never remembered across launches (correction #2): this is a one-time, explicit choice each time the fingerprint field is left blank
        }
        col.addView(allowTofuCheckbox)

        val row = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL; setPadding(0, 16, 0, 0) }
        col.addView(row)
        val connectBtn = Button(ctx).apply { text = "Save & connect" }
        val disconnectBtn = Button(ctx).apply { text = "Disconnect" }
        row.addView(connectBtn)
        row.addView(disconnectBtn)
        connectBtn.setOnClickListener { saveAndConnect() }
        disconnectBtn.setOnClickListener { disconnect() }

        col.addView(label("Status"))
        statusView = TextView(ctx).apply {
            setTextColor(Color.WHITE)
            typeface = android.graphics.Typeface.MONOSPACE
            textSize = 13f
        }
        col.addView(statusView)

        return root
    }

    override fun onResume() {
        super.onResume()
        refreshStatus()
    }

    private fun refreshStatus() {
        if (!isAdded) return
        val state = HostingForegroundService.connState
        val nodeId = HostingForegroundService.nodeId
        val err = HostingForegroundService.lastError
        statusView.text = buildString {
            append("Connection:       ${state.name}\n")
            append("Assigned node id: ${nodeId.ifEmpty { "(not yet enrolled)" }}\n")
            if (state == ConnState.ENROLLING_PENDING) {
                append("Enrollment:       awaiting operator approval on the controller\n")
            }
            if (err != null) append("Last error/note: $err\n")
        }
        handler.postDelayed({ refreshStatus() }, 2000)
    }

    override fun onPause() {
        super.onPause()
        handler.removeCallbacksAndMessages(null)
    }

    private fun probeFingerprint() {
        val host = hostInput.text.toString().trim()
        val port = portInput.text.toString().toIntOrNull() ?: return
        fingerprintView.text = "probing..."
        Thread {
            val fp = try { EanHubClient.probeFingerprint(host, port) } catch (e: Exception) { "error: ${e.message}" }
            handler.post {
                probedFingerprint = fp
                fingerprintView.text = "Controller offers: $fp\n\nConfirm this matches endehubd's own startup log\nbefore trusting it, then tap it below to fill the field."
                fingerprintView.setOnClickListener {
                    if (fp.length == 64) fingerprintInput.setText(fp)
                }
            }
        }.start()
    }

    private fun saveAndConnect() {
        val ctx = requireContext()
        val host = hostInput.text.toString().trim()
        val port = portInput.text.toString().toIntOrNull() ?: 7443
        val fp = fingerprintInput.text.toString().trim()
        if (host.isEmpty()) return
        if (fp.isEmpty() && !allowTofuCheckbox.isChecked) {
            statusView.text = "A trusted fingerprint is required. Probe it, confirm it matches\nendehubd's own log line, then paste it above — or explicitly\ncheck \"trust on first connect\" if you accept the risk."
            return
        }
        ConnectionSettings(host, port, fp, bootCheckbox.isChecked).save(ctx)
        val intent = Intent(ctx, HostingForegroundService::class.java).apply {
            putExtra("controller_host", host)
            putExtra("controller_port", port)
            putExtra("pinned_fingerprint", fp)
            putExtra("allow_tofu", fp.isEmpty() && allowTofuCheckbox.isChecked)
        }
        ctx.startForegroundService(intent)
    }

    private fun disconnect() {
        val ctx = requireContext()
        ctx.startForegroundService(Intent(ctx, HostingForegroundService::class.java).apply {
            putExtra("disconnect", true)
        })
    }
}
