// Pacer native sensor injector — JNI bridge SCAFFOLD (not yet wired into Gradle).
//
// The JVM side of scaffold/native/pacer_sensor.cpp. The exported C symbols are
//   Java_org_pacer_hook_hooks_SystemAccelNative_installNative
//   Java_org_pacer_hook_hooks_SystemAccelNative_setEnabled
//   Java_org_pacer_hook_hooks_SystemAccelNative_registerRewrite
// so this object's package/class/function names must match exactly.
//
// Real values are produced by core-motion NativeSensorPlan; registerRewrite() would install a
// JNI upcall into it. Everything is guarded so a device without libpacer_sensor.so (or without
// shadowhook) simply stays on the Java-layer sensor hooks.
package org.pacer.hook.hooks

object SystemAccelNative {

    external fun installNative(): Boolean

    external fun setEnabled(on: Boolean)

    external fun registerRewrite(): Boolean

    @Volatile
    private var loaded = false

    /** Loads libpacer_sensor.so once; false (and stays off) if it is not present. */
    fun ensureLoaded(): Boolean {
        if (loaded) return true
        return try {
            System.loadLibrary("pacer_sensor")
            loaded = true
            true
        } catch (_: Throwable) {
            false
        }
    }

    /**
     * Installs the inline hook if the library loads. Callers must still gate on a
     * NativeSensorCompat MATCH before enabling (never patch an unknown firmware).
     */
    fun install(): Boolean = ensureLoaded() && try {
        installNative()
    } catch (_: Throwable) {
        false
    }
}
