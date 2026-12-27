package com.eandab0t.eanhost.deploy

import com.eandab0t.eanhost.runtime.provider.AppManifest
import com.eandab0t.eanhost.runtime.provider.AppRuntime
import com.eandab0t.eanhost.runtime.provider.LocalSubprocessProvider
import com.eandab0t.eanhost.runtime.provider.ManagedApp
import com.eandab0t.eanhost.runtime.provider.ProcessState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** Phase2.2 Stage5 regression tests: zip-slip/path-traversal
 * rejection, size-limit rejection, a real valid import that actually
 * runs, rollback, and environment values staying independent of a
 * code update. */
class AppDeployerTest {

    private fun buildZip(entries: Map<String, ByteArray>): File {
        val f = File.createTempFile("deploy-test", ".zip")
        ZipOutputStream(f.outputStream()).use { zout ->
            for ((name, bytes) in entries) {
                zout.putNextEntry(ZipEntry(name))
                zout.write(bytes)
                zout.closeEntry()
            }
        }
        return f
    }

    private fun validManifest(id: String, entry: String = "main.py") = """{"id":"$id","runtime":"python","entry_point":"$entry"}"""

    @Test
    fun zipSlipEntryIsRejectedBeforeAnythingIsWrittenOutsideTheAppDirectory() {
        val root = File.createTempFile("deploy-root", "").also { it.delete(); it.mkdirs() }
        try {
            val canary = File(root.parentFile, "escaped-canary-${System.nanoTime()}.txt")
            val zip = buildZip(mapOf(
                "app.json" to validManifest("evil").toByteArray(),
                "../../../../${canary.name}" to "pwned".toByteArray(),
            ))
            val result = AppDeployer(root).import(zip, "evil")
            assertTrue("a zip-slip entry must be rejected", result is DeployResult.Rejected)
            assertTrue("the escaping entry must never actually be written to disk", !canary.exists())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun oversizedArchiveIsRejected() {
        val root = File.createTempFile("deploy-root", "").also { it.delete(); it.mkdirs() }
        try {
            val bigPayload = ByteArray(2000) { 'a'.code.toByte() }
            val zip = buildZip(mapOf(
                "app.json" to validManifest("too-big").toByteArray(),
                "main.py" to bigPayload,
            ))
            val result = AppDeployer(root, maxTotalBytes = 1000, maxEntryBytes = 1000).import(zip, "too-big")
            assertTrue("an archive over the configured size limit must be rejected", result is DeployResult.Rejected)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun missingManifestIsRejected() {
        val root = File.createTempFile("deploy-root", "").also { it.delete(); it.mkdirs() }
        try {
            val zip = buildZip(mapOf("main.py" to "print(1)".toByteArray()))
            val result = AppDeployer(root).import(zip, "no-manifest")
            assertTrue(result is DeployResult.Rejected)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun validImportProducesARealRunnableApplication() {
        val python = LocalSubprocessProvider.python()
        assumeTrue("python3 not on PATH; skipping", python != null)
        val root = File.createTempFile("deploy-root", "").also { it.delete(); it.mkdirs() }
        try {
            val zip = buildZip(mapOf(
                "app.json" to validManifest("real-app").toByteArray(),
                "main.py" to "print('deployed app actually ran')".toByteArray(),
            ))
            val result = AppDeployer(root).import(zip, "real-app")
            assertTrue(result is DeployResult.Ok)
            val ok = result as DeployResult.Ok
            assertEquals(AppRuntime.PYTHON, ok.manifest.runtime)

            val manifest = AppManifest(id = "real-app", runtime = AppRuntime.PYTHON, workingDir = ok.appDir, entryPoint = ok.manifest.entryPoint)
            val app = ManagedApp(manifest)
            python!!.start(app)
            val deadline = System.currentTimeMillis() + 5000
            while (app.state != ProcessState.STOPPED && System.currentTimeMillis() < deadline) Thread.sleep(50)
            assertTrue(app.stdout.snapshot().any { it.contains("deployed app actually ran") })
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun updatingAnAppPreservesItsEnvironmentValuesIndependentlyOfCode() {
        val root = File.createTempFile("deploy-root", "").also { it.delete(); it.mkdirs() }
        val envDir = File.createTempFile("deploy-env", "").also { it.delete(); it.mkdirs() }
        try {
            val deployer = AppDeployer(root)
            val envStore = EnvironmentStore(envDir)
            val zipV1 = buildZip(mapOf("app.json" to validManifest("configured-app").toByteArray(), "main.py" to "pass".toByteArray()))
            deployer.import(zipV1, "configured-app")
            envStore.save("configured-app", mapOf("API_KEY" to "secret-value-never-in-the-zip"))

            val zipV2 = buildZip(mapOf("app.json" to validManifest("configured-app").toByteArray(), "main.py" to "pass # v2".toByteArray()))
            val result = deployer.import(zipV2, "configured-app")
            assertTrue(result is DeployResult.Ok)

            assertEquals("env values must survive a code update untouched",
                "secret-value-never-in-the-zip", envStore.load("configured-app")["API_KEY"])
        } finally {
            root.deleteRecursively()
            envDir.deleteRecursively()
        }
    }

    @Test
    fun unsafeApplicationIdIsRejectedBeforeTouchingTheFilesystem_stage8_1() {
        val root = File.createTempFile("deploy-root", "").also { it.delete(); it.mkdirs() }
        try {
            val zip = buildZip(mapOf("app.json" to validManifest("x").toByteArray(), "main.py" to "pass".toByteArray()))
            val result = AppDeployer(root).import(zip, "../../etc/evil")
            assertTrue("a path-traversal application id must be rejected", result is DeployResult.Rejected)
            assertTrue("rejecting an unsafe id must not create anything under the parent of appsRoot",
                root.parentFile.listFiles { f -> f.name.contains("etc") }?.isEmpty() != false)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun archiveWithTooManyEntriesIsRejected_stage8_1() {
        val root = File.createTempFile("deploy-root", "").also { it.delete(); it.mkdirs() }
        try {
            val entries = (1..50).associate { "f$it.txt" to "x".toByteArray() } +
                mapOf("app.json" to validManifest("zipbomb").toByteArray(), "main.py" to "pass".toByteArray())
            val zip = buildZip(entries)
            val result = AppDeployer(root, maxEntryCount = 10).import(zip, "zipbomb")
            assertTrue("an archive over the configured entry-count limit must be rejected", result is DeployResult.Rejected)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun dataDirectorySurvivesAcrossCodeUpdatesUnlikeTheAppDirectory_stage8_1() {
        val root = File.createTempFile("deploy-root", "").also { it.delete(); it.mkdirs() }
        try {
            val deployer = AppDeployer(root)
            deployer.import(buildZip(mapOf("app.json" to validManifest("db-app").toByteArray(), "main.py" to "pass".toByteArray())), "db-app")
            val dataDir = deployer.dataDirFor("db-app")
            File(dataDir, "state.db").writeText("important data")

            deployer.import(buildZip(mapOf("app.json" to validManifest("db-app").toByteArray(), "main.py" to "pass # v2".toByteArray())), "db-app")

            assertTrue("a code update must never touch the app's separate data directory",
                File(deployer.dataDirFor("db-app"), "state.db").readText() == "important data")
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun rollbackRestoresThePreviousVersion() {
        val root = File.createTempFile("deploy-root", "").also { it.delete(); it.mkdirs() }
        try {
            val deployer = AppDeployer(root)
            deployer.import(buildZip(mapOf("app.json" to validManifest("rb-app").toByteArray(), "main.py" to "print('v1')".toByteArray())), "rb-app")
            deployer.import(buildZip(mapOf("app.json" to validManifest("rb-app").toByteArray(), "main.py" to "print('v2')".toByteArray())), "rb-app")

            val current = File(root, "rb-app/main.py").readText()
            assertTrue("v2" in current)

            val rolledBack = deployer.rollback("rb-app")
            assertTrue(rolledBack is DeployResult.Ok)
            val restored = File(root, "rb-app/main.py").readText()
            assertTrue("rollback must restore the previous version's code", "v1" in restored)
        } finally {
            root.deleteRecursively()
        }
    }
}
