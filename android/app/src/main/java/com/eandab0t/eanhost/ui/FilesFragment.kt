package com.eandab0t.eanhost.ui

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.fragment.app.Fragment
import com.eandab0t.eanhost.R
import com.eandab0t.eanhost.files.FileBrowser
import java.io.File

/**
 * Phase2.5's "Files" tab: a real, application-scoped file browser
 * rooted at this app's own storage (`requireContext().filesDir`) —
 * never a broader filesystem view, per the master spec's
 * "application-scoped file manager" instruction. Every row shown is
 * a real entry [FileBrowser] read from disk just now, never a
 * placeholder.
 */
class FilesFragment : Fragment() {
    private lateinit var browser: FileBrowser
    private lateinit var pathView: TextView
    private lateinit var listContainer: LinearLayout
    private var currentDir: File? = null

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        val ctx = requireContext()
        browser = FileBrowser(ctx.filesDir)
        currentDir = ctx.filesDir

        val root = ScrollView(ctx).apply {
            setBackgroundColor(ContextCompat.getColor(ctx, R.color.graphite_bg))
            setPadding(32, 32, 32, 32)
        }
        val col = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        root.addView(col)

        col.addView(TextView(ctx).apply {
            text = "Files"
            setTextColor(ContextCompat.getColor(ctx, R.color.text_primary))
            textSize = 20f
            setPadding(0, 0, 0, 8)
        })
        col.addView(TextView(ctx).apply {
            text = "Total used: ${FileBrowser.humanSize(browser.totalSizeBytes())} (this app's own storage only)"
            setTextColor(ContextCompat.getColor(ctx, R.color.text_muted))
            textSize = 12f
            setPadding(0, 0, 0, 16)
        })

        pathView = TextView(ctx).apply {
            setTextColor(ContextCompat.getColor(ctx, R.color.text_muted))
            typeface = android.graphics.Typeface.MONOSPACE
            textSize = 12f
        }
        col.addView(pathView)

        val upBtn = Button(ctx).apply { text = "↑ Up" }
        col.addView(upBtn)
        upBtn.setOnClickListener {
            val dir = currentDir ?: return@setOnClickListener
            if (browser.canGoUp(dir)) { currentDir = dir.parentFile; refresh() }
        }

        listContainer = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL; setPadding(0, 16, 0, 0) }
        col.addView(listContainer)

        return root
    }

    override fun onResume() {
        super.onResume()
        refresh()
    }

    private fun refresh() {
        if (!isAdded) return
        val ctx = requireContext()
        val dir = currentDir ?: return
        pathView.text = dir.absolutePath.removePrefix(browser.root.parentFile?.absolutePath ?: "")
        listContainer.removeAllViews()
        val entries = browser.list(dir)
        if (entries == null) {
            listContainer.addView(TextView(ctx).apply {
                text = "(cannot list this directory)"
                setTextColor(ContextCompat.getColor(ctx, R.color.status_red))
            })
            return
        }
        if (entries.isEmpty()) {
            listContainer.addView(TextView(ctx).apply {
                text = "(empty)"
                setTextColor(ContextCompat.getColor(ctx, R.color.text_muted))
            })
        }
        for (entry in entries) {
            val row = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(0, 8, 0, 8)
                isClickable = entry.isDirectory
            }
            row.addView(TextView(ctx).apply {
                text = (if (entry.isDirectory) "📁 " else "📄 ") + entry.name
                setTextColor(ContextCompat.getColor(ctx, R.color.text_primary))
                typeface = android.graphics.Typeface.MONOSPACE
                textSize = 13f
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            })
            if (!entry.isDirectory) {
                row.addView(TextView(ctx).apply {
                    text = FileBrowser.humanSize(entry.sizeBytes)
                    setTextColor(ContextCompat.getColor(ctx, R.color.text_muted))
                    typeface = android.graphics.Typeface.MONOSPACE
                    textSize = 12f
                })
            }
            if (entry.isDirectory) {
                row.setOnClickListener {
                    currentDir = File(dir, entry.name)
                    refresh()
                }
            }
            listContainer.addView(row)
        }
    }
}
