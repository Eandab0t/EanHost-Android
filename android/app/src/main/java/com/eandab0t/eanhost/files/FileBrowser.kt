package com.eandab0t.eanhost.files

import com.eandab0t.eanhost.runtime.provider.isPathWithin
import java.io.File

/**
 * Phase2.5's "Files" tab: an application-scoped file browser rooted
 * at [root] (the app's own storage — never a broader filesystem
 * view, per the master spec's "application-scoped file manager").
 * Kept Android-free (no Context, no View) for the same reason as
 * [com.eandab0t.eanhost.terminal.CommandExecutor]: fully unit-
 * testable without an Android runtime.
 */
class FileBrowser(val root: File) {
    data class Entry(val name: String, val isDirectory: Boolean, val sizeBytes: Long)

    /** Lists [dir]'s direct children, sorted directories-first then
     * by name. Rejects (returns null) any [dir] that isn't [root]
     * itself or genuinely nested under it — the same containment
     * check [com.eandab0t.eanhost.runtime.provider.isPathWithin]
     * already uses elsewhere, applied here so a caller can never be
     * tricked (e.g. by a crafted ".." segment) into listing outside
     * this app's own sandboxed storage. */
    fun list(dir: File): List<Entry>? {
        if (!isPathWithin(root, dir) || !dir.isDirectory) return null
        val files = dir.listFiles() ?: return emptyList()
        return files.map { Entry(it.name, it.isDirectory, if (it.isFile) it.length() else 0L) }
            .sortedWith(compareBy({ !it.isDirectory }, { it.name.lowercase() }))
    }

    /** True if [dir] can be navigated "up" from without leaving [root]. */
    fun canGoUp(dir: File): Boolean = dir.canonicalPath != root.canonicalPath && isPathWithin(root, dir.parentFile ?: root)

    fun totalSizeBytes(dir: File = root): Long {
        if (!isPathWithin(root, dir)) return 0
        var total = 0L
        dir.walkTopDown().forEach { if (it.isFile) total += it.length() }
        return total
    }

    companion object {
        fun humanSize(bytes: Long): String {
            if (bytes < 1024) return "$bytes B"
            val kb = bytes / 1024.0
            if (kb < 1024) return "%.1f KB".format(kb)
            val mb = kb / 1024.0
            if (mb < 1024) return "%.1f MB".format(mb)
            return "%.1f GB".format(mb / 1024.0)
        }
    }
}
