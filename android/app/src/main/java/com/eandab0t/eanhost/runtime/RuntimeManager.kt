package com.eandab0t.eanhost.runtime

import android.content.Context
import android.content.pm.PackageManager

/**
 * Detects available runtimes without shipping or patching any of
 * them. Phase "v2 native-hosting" milestone 1 scope per the brief:
 * "initially support detecting existing runtimes and optional Termux
 * integration. Do not implement a complete package distribution
 * ecosystem during this milestone." See docs/v2/termux-licensing-review.md
 * for why Termux is integrated this way (detection + IPC) and not by
 * bundling its code.
 */
enum class RuntimeKind { PYTHON, NODE, BASH, GIT, SQLITE, JAVA, FFMPEG }

data class RuntimeStatus(val kind: RuntimeKind, val available: Boolean, val via: String)

const val TERMUX_PACKAGE = "com.termux"

class RuntimeManager(private val context: Context) {
    fun isTermuxInstalled(): Boolean = try {
        context.packageManager.getPackageInfo(TERMUX_PACKAGE, 0)
        true
    } catch (_: PackageManager.NameNotFoundException) {
        false
    }

    /**
     * Best-effort detection only. This app cannot invoke Termux
     * commands until the user has explicitly allow-listed this app's
     * package in Termux's own `allow-external-apps` property — that is
     * a decision only the user can make inside Termux, so this method
     * never claims a runtime is usable just because Termux exists.
     */
    fun detect(): List<RuntimeStatus> {
        val termux = isTermuxInstalled()
        return RuntimeKind.values().map { kind ->
            if (termux) {
                RuntimeStatus(kind, available = false, via = "termux (not yet confirmed allow-listed — see Hub tab)")
            } else {
                RuntimeStatus(kind, available = false, via = "unavailable: Termux not installed")
            }
        }
    }
}
