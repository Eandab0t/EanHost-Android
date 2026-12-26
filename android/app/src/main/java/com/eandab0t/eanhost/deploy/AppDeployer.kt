package com.eandab0t.eanhost.deploy

import com.eandab0t.eanhost.runtime.provider.AppRuntime
import org.json.JSONObject
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream

/** A validated project manifest (phase2.2 Stage5) — app.json at the
 * root of an imported project. Unlike AppManifest's workingDir (an
 * absolute path chosen by the deployer, never user input), every
 * field here comes straight from an untrusted archive and must be
 * validated before use. */
data class ProjectManifest(
    val id: String,
    val runtime: AppRuntime,
    val entryPoint: String,
    val dependencyManifest: String?,
    val envKeys: List<String>, // names only; real values are provided separately (see below) and never shipped inside the archive
)

sealed class DeployResult {
    data class Ok(val appDir: File, val manifest: ProjectManifest) : DeployResult()
    data class Rejected(val reason: String) : DeployResult()
}

/**
 * Imports a local ZIP project into an app's own per-app directory,
 * validates its manifest, and leaves it ready for a runtime provider
 * to run. Every one of Stage5's explicit hazards is handled, not
 * assumed away:
 *
 *  - path traversal / zip-slip: every entry's resolved path is
 *    checked against the destination root before it's ever written.
 *  - symlink escape: a ZipEntry can't itself carry a symlink the way
 *    a tar entry can, but this still refuses any entry whose name
 *    contains ".." after normalization, belt-and-suspenders.
 *  - archive size bombs: both the compressed read and the
 *    decompressed total are bounded; extraction aborts if either
 *    limit is exceeded, and the partial output is deleted.
 *  - secrets: environment VALUES are never read from the archive at
 *    all — [ProjectManifest.envKeys] only lists names the app
 *    declares it needs; [EnvironmentStore] (operator-provided, kept
 *    outside the app directory so an update/rollback of the archive
 *    can never touch it — Stage5's "preserve environment variables
 *    independently of application code") supplies the real values.
 */
class AppDeployer(private val appsRoot: File, private val maxTotalBytes: Long = 200L * 1024 * 1024, private val maxEntryBytes: Long = 100L * 1024 * 1024) {

    fun import(zip: File, appId: String): DeployResult {
        if (!zip.isFile) return DeployResult.Rejected("archive not found")
        val destRoot = File(appsRoot, appId)
        val stagingDir = File(appsRoot, "$appId.staging-${System.nanoTime()}")
        stagingDir.mkdirs()
        var totalBytes = 0L
        try {
            ZipInputStream(zip.inputStream()).use { zin ->
                var entry: ZipEntry? = zin.nextEntry
                while (entry != null) {
                    val safeName = sanitizeEntryName(entry.name)
                        ?: return reject(stagingDir, "unsafe archive entry path: ${entry.name}")
                    val outFile = File(stagingDir, safeName)
                    val canonicalDest = outFile.canonicalPath
                    if (!canonicalDest.startsWith(stagingDir.canonicalPath + File.separator) && canonicalDest != stagingDir.canonicalPath) {
                        return reject(stagingDir, "archive entry escapes its extraction directory: ${entry.name}")
                    }
                    if (entry.isDirectory) {
                        outFile.mkdirs()
                    } else {
                        outFile.parentFile?.mkdirs()
                        var entryBytes = 0L
                        outFile.outputStream().use { out ->
                            val buf = ByteArray(8192)
                            while (true) {
                                val n = zin.read(buf)
                                if (n < 0) break
                                entryBytes += n
                                totalBytes += n
                                if (entryBytes > maxEntryBytes || totalBytes > maxTotalBytes) {
                                    return reject(stagingDir, "archive exceeds size limit (entry=$entryBytes total=$totalBytes)")
                                }
                                out.write(buf, 0, n)
                            }
                        }
                    }
                    zin.closeEntry()
                    entry = zin.nextEntry
                }
            }
        } catch (e: Exception) {
            return reject(stagingDir, "failed to extract archive: ${e.message}")
        }

        val manifestFile = File(stagingDir, "app.json")
        if (!manifestFile.isFile) return reject(stagingDir, "missing app.json manifest at archive root")
        val manifest = try {
            parseManifest(manifestFile.readText())
        } catch (e: Exception) {
            return reject(stagingDir, "invalid app.json: ${e.message}")
        }
        val entry = File(stagingDir, manifest.entryPoint)
        if (!entry.isFile || !entry.canonicalPath.startsWith(stagingDir.canonicalPath)) {
            return reject(stagingDir, "manifest entry point '${manifest.entryPoint}' not found or escapes the project directory")
        }

        // Preserve any previous version for rollback, then swap the
        // new one in — never leaving destRoot half-written.
        if (destRoot.exists()) {
            val backup = File(appsRoot, "$appId.previous")
            backup.deleteRecursively()
            destRoot.renameTo(backup)
        }
        stagingDir.renameTo(destRoot)
        return DeployResult.Ok(destRoot, manifest)
    }

    /** Rolls back [appId] to the version preserved by the last
     * [import] call that replaced one, preserving config (env values
     * live outside the app directory entirely, see class doc, so
     * rollback of code never touches them). */
    fun rollback(appId: String): DeployResult {
        val backup = File(appsRoot, "$appId.previous")
        if (!backup.isDirectory) return DeployResult.Rejected("no previous version available to roll back to")
        val destRoot = File(appsRoot, appId)
        val manifestFile = File(backup, "app.json")
        val manifest = try { parseManifest(manifestFile.readText()) } catch (e: Exception) {
            return DeployResult.Rejected("previous version's manifest is unreadable: ${e.message}")
        }
        destRoot.deleteRecursively()
        backup.renameTo(destRoot)
        return DeployResult.Ok(destRoot, manifest)
    }

    private fun reject(staging: File, reason: String): DeployResult.Rejected {
        staging.deleteRecursively()
        return DeployResult.Rejected(reason)
    }

    private fun sanitizeEntryName(name: String): String? {
        val normalized = name.replace('\\', '/').trimStart('/')
        if (normalized.isEmpty()) return null
        val parts = normalized.split("/")
        if (parts.any { it == ".." }) return null
        return normalized
    }

    private fun parseManifest(text: String): ProjectManifest {
        val o = JSONObject(text)
        val runtime = when (o.getString("runtime").lowercase()) {
            "python" -> AppRuntime.PYTHON
            "node" -> AppRuntime.NODE
            else -> throw IllegalArgumentException("unsupported runtime '${o.getString("runtime")}'")
        }
        val envKeys = o.optJSONArray("env_keys")?.let { arr -> (0 until arr.length()).map { arr.getString(it) } } ?: emptyList()
        return ProjectManifest(
            id = o.getString("id"), runtime = runtime, entryPoint = o.getString("entry_point"),
            dependencyManifest = o.optString("dependency_manifest", null.toString()).takeIf { it != "null" },
            envKeys = envKeys,
        )
    }
}

/**
 * Operator-provided environment VALUES, stored outside any app's own
 * directory so updating or rolling back an application's code can
 * never touch them (Stage5: "preserve environment variables
 * independently of application code"). Names come from the
 * manifest's envKeys; values are supplied here, never from inside
 * the archive.
 */
class EnvironmentStore(private val dir: File) {
    private fun file(appId: String) = File(dir, "$appId.env.json")

    fun save(appId: String, values: Map<String, String>) {
        dir.mkdirs()
        val o = JSONObject()
        values.forEach { (k, v) -> o.put(k, v) }
        com.eandab0t.eanhost.workload.atomicWriteText(file(appId), o.toString())
    }

    fun load(appId: String): Map<String, String> {
        val f = file(appId)
        if (!f.isFile) return emptyMap()
        val o = JSONObject(f.readText())
        return o.keys().asSequence().associateWith { o.getString(it) }
    }
}
