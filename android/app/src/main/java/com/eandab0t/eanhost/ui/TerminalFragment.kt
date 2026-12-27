package com.eandab0t.eanhost.ui

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.fragment.app.Fragment
import com.eandab0t.eanhost.R
import com.eandab0t.eanhost.terminal.CommandExecutor
import kotlin.concurrent.thread

/**
 * Phase2.5's "Terminal" tab: a real local administration console,
 * limited to [CommandExecutor]'s fixed whitelist of safe diagnostic
 * commands — never a free-text shell input. Picking a command and
 * tapping Run actually executes it on this device and shows its
 * real output; there is no remote execution path here or anywhere
 * else in this app, per the master spec's absolute constraint
 * against unrestricted remote shell access.
 */
class TerminalFragment : Fragment() {
    private lateinit var outputView: TextView
    private lateinit var runButton: Button
    private lateinit var spinner: Spinner

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        val ctx = requireContext()
        val root = ScrollView(ctx).apply {
            setBackgroundColor(ContextCompat.getColor(ctx, R.color.graphite_bg))
            setPadding(32, 32, 32, 32)
        }
        val col = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        root.addView(col)

        col.addView(TextView(ctx).apply {
            text = "Terminal"
            setTextColor(ContextCompat.getColor(ctx, R.color.text_primary))
            textSize = 20f
            setPadding(0, 0, 0, 8)
        })
        col.addView(TextView(ctx).apply {
            text = "Safe diagnostic commands only — no free-text shell input, " +
                "no remote execution through EAN-Hub."
            setTextColor(ContextCompat.getColor(ctx, R.color.text_muted))
            textSize = 12f
            setPadding(0, 0, 0, 16)
        })

        spinner = Spinner(ctx).apply {
            adapter = ArrayAdapter(ctx, android.R.layout.simple_spinner_dropdown_item, CommandExecutor.WHITELIST.map { it.first })
        }
        col.addView(spinner)

        runButton = Button(ctx).apply { text = "Run" }
        col.addView(runButton)

        outputView = TextView(ctx).apply {
            text = "(output appears here)"
            setTextColor(ContextCompat.getColor(ctx, R.color.text_primary))
            typeface = android.graphics.Typeface.MONOSPACE
            textSize = 12f
            setPadding(0, 16, 0, 0)
        }
        col.addView(outputView)

        runButton.setOnClickListener {
            val index = spinner.selectedItemPosition
            runButton.isEnabled = false
            outputView.text = "running..."
            thread {
                val result = CommandExecutor.run(index)
                activity?.runOnUiThread {
                    if (!isAdded) return@runOnUiThread
                    outputView.text = buildString {
                        append("exit code: ${result.exitCode}")
                        if (result.timedOut) append("  (TIMED OUT)")
                        append("\n\n")
                        append(result.output.ifBlank { "(no output)" })
                    }
                    outputView.setTextColor(ContextCompat.getColor(ctx,
                        if (result.exitCode == 0 && !result.timedOut) R.color.text_primary else R.color.status_red))
                    runButton.isEnabled = true
                }
            }
        }

        return root
    }
}
