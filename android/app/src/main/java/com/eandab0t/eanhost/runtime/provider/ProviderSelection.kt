package com.eandab0t.eanhost.runtime.provider

/**
 * Phase2.4's remaining piece: [TermuxSupervisedProvider] existed as a
 * standalone, independently-tested provider, but nothing in
 * [com.eandab0t.eanhost.appmanager.AppManager]'s own provider map
 * ever selected it — it was reachable only from a test harness that
 * constructed it directly. This is the actual selection policy,
 * deliberately kept Android-free (no Android imports anywhere in
 * this file) so it is unit-testable without Robolectric or a device.
 *
 * Policy: prefer the Termux-backed provider for PYTHON/NODE when its
 * runner actually answers a real ping — real liveness proof, never
 * "Termux package is installed" alone — because a Termux-hosted
 * process survives this app's own process dying (phase2.4's whole
 * point); otherwise fall back to whichever [LocalSubprocessProvider]
 * instances this device actually has real interpreters for. Neither
 * path is faked: a runtime absent from both sources is simply absent
 * from the returned map, exactly as [RuntimeProvider.discover] (used
 * downstream by [com.eandab0t.eanhost.appmanager.AppManager.availableRuntimes])
 * already requires.
 */
fun selectProviders(
    termux: TermuxSupervisedProvider?,
    localPython: RuntimeProvider?,
    localNode: RuntimeProvider?,
): Map<AppRuntime, RuntimeProvider> {
    val result = mutableMapOf<AppRuntime, RuntimeProvider>()
    val termuxReady = termux != null && termux.discover()
    if (termuxReady) {
        result[AppRuntime.PYTHON] = termux!!
        result[AppRuntime.NODE] = termux
    } else {
        localPython?.let { result[AppRuntime.PYTHON] = it }
        localNode?.let { result[AppRuntime.NODE] = it }
    }
    return result
}
