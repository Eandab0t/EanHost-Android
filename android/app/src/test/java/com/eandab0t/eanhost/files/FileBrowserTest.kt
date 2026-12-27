package com.eandab0t.eanhost.files

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class FileBrowserTest {
    @Test
    fun listsRealFilesAndDirectoriesSortedDirectoriesFirst() {
        val root = File.createTempFile("filebrowser-root", "").also { it.delete(); it.mkdirs() }
        try {
            File(root, "b.txt").writeText("hello")
            File(root, "a-dir").mkdirs()
            val browser = FileBrowser(root)
            val entries = browser.list(root)!!
            assertEquals(listOf("a-dir", "b.txt"), entries.map { it.name })
            assertTrue(entries[0].isDirectory)
            assertFalse(entries[1].isDirectory)
            assertEquals(5L, entries[1].sizeBytes)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun rejectsListingOutsideItsOwnRoot() {
        val root = File.createTempFile("filebrowser-root2", "").also { it.delete(); it.mkdirs() }
        val sibling = File.createTempFile("filebrowser-sibling", "").also { it.delete(); it.mkdirs() }
        try {
            val browser = FileBrowser(root)
            assertNull("a directory outside root must be rejected, not listed", browser.list(sibling))
        } finally {
            root.deleteRecursively(); sibling.deleteRecursively()
        }
    }

    @Test
    fun totalSizeSumsRealFileBytesRecursively() {
        val root = File.createTempFile("filebrowser-root3", "").also { it.delete(); it.mkdirs() }
        try {
            File(root, "a.txt").writeText("12345")
            val sub = File(root, "sub").also { it.mkdirs() }
            File(sub, "b.txt").writeText("1234567890")
            val browser = FileBrowser(root)
            assertEquals(15L, browser.totalSizeBytes())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun humanSizeFormatsReasonably() {
        assertEquals("500 B", FileBrowser.humanSize(500))
        assertEquals("1.0 KB", FileBrowser.humanSize(1024))
        assertEquals("1.0 MB", FileBrowser.humanSize(1024 * 1024))
    }
}
