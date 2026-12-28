package com.eandab0t.eanhost.net

import java.io.File
import java.util.concurrent.TimeUnit

/** Shared "do we have a Go toolchain + the EAN-Hub repo" check and
 * binary builder, used by both InteropTest and SixNodeSimTest so the
 * two real-controller tests don't duplicate this logic. */
object GoProcessHarness {
    fun repoDir(): File? {
        val dir = System.getenv("EAN_HUB_REPO")?.takeIf { it.isNotBlank() }?.let(::File) ?: return null
        return if (dir.isDirectory) dir else null
    }

    fun build(repoDir: File, cmd: String): File? {
        val bin = File.createTempFile(cmd, "")
        bin.delete()
        val build = ProcessBuilder("go", "build", "-o", bin.absolutePath, "./cmd/$cmd")
            .directory(repoDir).inheritIO().start()
        if (!build.waitFor(120, TimeUnit.SECONDS) || build.exitValue() != 0) return null
        return bin.takeIf { it.canExecute() }
    }

    /** Required by this suite's required-prerequisites rule
     * (correction #10, phase2.1 review Part2): fails the test outright
     * instead of skipping when eanhub.interop.required=true. */
    fun assumeOrRequire(bin: Any?, what: String) {
        val required = System.getProperty("eanhub.interop.required") == "true"
        if (required) {
            org.junit.Assert.assertTrue(
                "eanhub.interop.required=true but $what is unavailable — this CI job's prerequisites are broken", bin != null)
        } else {
            org.junit.Assume.assumeTrue("$what not available in this environment; skipping", bin != null)
        }
    }
}
