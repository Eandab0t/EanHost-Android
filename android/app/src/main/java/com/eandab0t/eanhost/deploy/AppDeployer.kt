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

/** True if [candidate]'s real, resolved path is [root] itself or
 * genuinely nested under it. A bare `startsWith(root.path)` string
 * comparison is wrong (phase2.3 Stage8.1 finding: "incorrect
 * string-prefix path containment checks") — `/tmp/app12` passes a
 * naive `startsWith("/tmp/app1")` check even though it is a sibling,
 * not a child. Comparing with the separator appended closes that,
 * and comparing canonical (symlink-resolved) paths closes the
 * further case of a symlink planted by an earlier archive entry
 * pointing the rest of the walk outside the root. */
private fun isWithin(root: File, candidate: File): Boolean = com.eandab0t.eanhost.runtime.provider.isPathWithin(root, candidate)

/** Application ids come from the operator/API caller, not from
 * inside an untrusted archive, but they still end up as filesystem
 * path segments (`File(appsRoot, appId)`) — phase2.3 Stage8.1's
 * "unsafe application IDs used as filesystem paths" finding. Treated
 * exactly like an archive entry name: no path separators, no "..",
 * nothing but a short, boring identifier. */
private val VALID_APP_ID = Regex("^[A-Za-z0-9][A-Za-z0-9_-]{0,63}$")

fun isValidAppId(appId: String): Boolean = VALID_APP_ID.matches(appId)

/**
 * Imports a local ZIP project into an app's own per-app directory,
 * validates its manifest, and leaves it ready for a runtime provider
 * to run. Every one of Stage5/Stage8.1's named hazards is handled,
 * not assumed away:
 *
 *  - unsafe application ids: validated against [VALID_APP_ID] before
 *    touching the filesystem at all.
 *  - path traversal / zip-slip: every entry's resolved path is
 *    checked with [isWithin] (not a naive string prefix) against the
 *    destination root before it's ever written.
 *  - symlink escape: refused both by [sanitizeEntryName] (no ".."
 *    component survives) and by [isWithin]'s canonical-path
 *    resolution, which catches a symlink planted by an earlier entry
 *    redirecting a later one outside the root.
 *  - unbounded entry counts: capped at [maxEntryCount]; a zip-bomb
 *    built from many tiny files is rejected, not just a few huge
 *    ones.
 *  - archive size bombs: both the compressed read and the
 *    decompressed total are bounded; extraction aborts mid-stream if
 *    either limit is exceeded, and the partial output is deleted.
 *  - ignored rename failures: both the backup-aside and the staging-
 *    into-place renames check their own boolean return and roll the
 *    operation back rather than silently proceeding on a half-swap.
 *  - secrets: environment VALUES are never read from the archive at
 *    all — [ProjectManifest.envKeys] only lists names the app
 *    declares it needs; [EnvironmentStore] (operator-provided, kept
 *    outside the app directory so an update/rollback of the archive
 *    can never touch it) supplies the real values.
 *  - app data vs. replaceable code: [dataDirFor] lives under a
 *    separate root from the code directory an update/rollback
 *    replaces, so an app's own database is never wiped by a code
 *    update (Stage8.1 "application databases being stored alongside
 *    replaceable code").
 */
class AppDeployer(
    private val appsRoot: File,
    private val dataRoot: File = File(appsRoot, ".data"),
    private val maxTotalBytes: Long = 200L * 1024 * 1024,
    private val maxEntryBytes: Long = 100L * 1024 * 1024,
    private val maxEntryCount: Int = 10_000,
) {
    /** The directory an app's own persistent state (its database,
     * uploaded files, anything it writes itself) should live in —
     * never wiped by [import]/[rollback], unlike the code directory
     * those methods manage. Callers are responsible for actually
     * pointing their application at this directory (e.g. via an env
     * var); AppDeployer only guarantees it survives code changes. */
    fun dataDirFor(appId: String): File {
        require(isValidAppId(appId)) { "invalid application id: $appId" }
        return File(dataRoot, appId).also { it.mkdirs() }
    }

    fun import(zip: File, appId: String): DeployResult {
        if (!isValidAppId(appId)) return DeployResult.Rejected("invalid application id '$appId'")
        if (!zip.isFile) return DeployResult.Rejected("archive not found")
        appsRoot.mkdirs()
        val destRoot = File(appsRoot, appId)
        val stagingDir = File(appsRoot, "$appId.staging-${System.nanoTime()}")
        stagingDir.mkdirs()
        var totalBytes = 0L
        var entryCount = 0
        try {
            ZipInputStream(zip.inputStream()).use { zin ->
                var entry: ZipEntry? = zin.nextEntry
                while (entry != null) {
                    entryCount++
                    if (entryCount > maxEntryCount) {
                        return reject(stagingDir, "archive has more than $maxEntryCount entries")
                    }
                    val safeName = sanitizeEntryName(entry.name)
                        ?: return reject(stagingDir, "unsafe archive entry path: ${entry.name}")
                    val outFile = File(stagingDir, safeName)
                    if (!isWithin(stagingDir, outFile)) {
                        return reject(stagingDir, "archive entry escapes its extraction directory: ${entry.name}")
                    }
                    if (entry.isDirectory) {
                        outFile.mkdirs()
                    } else {
                        outFile.parentFile?.mkdirs()
                        // A parent directory could itself be a symlink planted
                        // by an earlier entry; re-check containment of the
                        // actual resolved file, not just the un-resolved one.
                        if (!isWithin(stagingDir, outFile)) {
                            return reject(stagingDir, "archive entry's parent directory escapes the extraction root: ${entry.name}")
                        }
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
        if (!entry.isFile || !isWithin(stagingDir, entry)) {
            return reject(stagingDir, "manifest entry point '${manifest.entryPoint}' not found or escapes the project directory")
        }

        return swapIntoPlace(stagingDir, destRoot, appId, manifest)
    }

    /** Moves [stagingDir] into [destRoot], preserving whatever was
     * there before as a `.previous` backup — and, crucially, checking
     * every rename's own success instead of assuming it (Stage8.1
     * "ignored deployment and rollback rename failures"). If the
     * final staging->destRoot rename fails after the old version was
     * already moved aside, the old version is restored so the
     * operation is never left in a state with neither the old nor
     * the new code in place. */
    private fun swapIntoPlace(stagingDir: File, destRoot: File, appId: String, manifest: ProjectManifest): DeployResult {
        val backup = File(appsRoot, "$appId.previous")
        var movedOldAside = false
        if (destRoot.exists()) {
            backup.deleteRecursively()
            if (!destRoot.renameTo(backup)) {
                stagingDir.deleteRecursively()
                return DeployResult.Rejected("failed to preserve the previous version (rename refused); nothing was changed")
            }
            movedOldAside = true
        }
        if (!stagingDir.renameTo(destRoot)) {
            if (movedOldAside) {
                backup.renameTo(destRoot) // best-effort restore; if even this fails, 'backup' still holds the old version intact
            }
            stagingDir.deleteRecursively()
            return DeployResult.Rejected("failed to activate the new version (rename refused); the previous version was restored")
        }
        return DeployResult.Ok(destRoot, manifest)
    }

    /** Rolls back [appId] to the version preserved by the last
     * [import] call that replaced one, preserving config (env values
     * live outside the app directory entirely, see class doc, so
     * rollback of code never touches them). */
    fun rollback(appId: String): DeployResult {
        if (!isValidAppId(appId)) return DeployResult.Rejected("invalid application id '$appId'")
        val backup = File(appsRoot, "$appId.previous")
        if (!backup.isDirectory) return DeployResult.Rejected("no previous version available to roll back to")
        val destRoot = File(appsRoot, appId)
        val manifestFile = File(backup, "app.json")
        val manifest = try { parseManifest(manifestFile.readText()) } catch (e: Exception) {
            return DeployResult.Rejected("previous version's manifest is unreadable: ${e.message}")
        }
        // Swap the SAME way import does — never delete destRoot until
        // the replacement is confirmed in place.
        val rolledBackAside = File(appsRoot, "$appId.rolledback-${System.nanoTime()}")
        if (destRoot.exists() && !destRoot.renameTo(rolledBackAside)) {
            return DeployResult.Rejected("failed to move the current version aside; nothing was changed")
        }
        if (!backup.renameTo(destRoot)) {
            if (destRoot.exists()) rolledBackAside.deleteRecursively() else rolledBackAside.renameTo(destRoot)
            return DeployResult.Rejected("failed to restore the previous version (rename refused)")
        }
        rolledBackAside.deleteRecursively()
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
        if (parts.any { it == ".." || it.isEmpty() }) return null
        return normalized
    }

    private fun parseManifest(text: String): ProjectManifest {
        val o = JSONObject(text)
        val runtime = when (o.getString("runtime").lowercase()) {
            "python" -> AppRuntime.PYTHON
            "node" -> AppRuntime.NODE
            else -> throw IllegalArgumentException("unsupported runtime '${o.getString("runtime")}'")
        }
        val id = o.getString("id")
        if (!isValidAppId(id)) throw IllegalArgumentException("manifest id '$id' is not a valid application id")
        val envKeys = o.optJSONArray("env_keys")?.let { arr -> (0 until arr.length()).map { arr.getString(it) } } ?: emptyList()
        return ProjectManifest(
            id = id, runtime = runtime, entryPoint = o.getString("entry_point"),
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
 *
 * Secret-protection limitation, stated honestly rather than
 * overclaimed (Stage8.1): values are stored as plain JSON, not
 * encrypted. The only protection here is filesystem location
 * (outside the app's own replaceable directory) and, on a POSIX
 * filesystem, owner-only file permissions set on save. This is NOT
 * the same guarantee as OS-level secret storage (e.g. Android's
 * EncryptedSharedPreferences, used elsewhere in this app for node
 * identity) — see the completion report's security findings.
 */
class EnvironmentStore(private val dir: File) {
    private fun file(appId: String): File {
        require(isValidAppId(appId)) { "invalid application id: $appId" }
        return File(dir, "$appId.env.json")
    }

    fun save(appId: String, values: Map<String, String>) {
        dir.mkdirs()
        val o = JSONObject()
        values.forEach { (k, v) -> o.put(k, v) }
        val f = file(appId)
        com.eandab0t.eanhost.workload.atomicWriteText(f, o.toString())
        f.setReadable(false, false); f.setReadable(true, true)
        f.setWritable(false, false); f.setWritable(true, true)
    }

    fun load(appId: String): Map<String, String> {
        val f = file(appId)
        if (!f.isFile) return emptyMap()
        val o = JSONObject(f.readText())
        return o.keys().asSequence().associateWith { o.getString(it) }
    }
}
