package org.pacer.hook.hooks

import org.pacer.hook.utils.PacerLog

/**
 * Bridge to the native global-sensor injector (libpacer_sensor.so).
 *
 * The native library inline-hooks `SensorService::SensorEventConnection::sendEvents` so every
 * app sees the simulated accelerometer/gyroscope, not just apps Pacer has a Java hook in. It is
 * a pure pass-through until [setEnabled] is called, and it refuses to install at all unless
 * shadowhook loads and the sendEvents symbol resolves.
 *
 * Loading is best-effort and fully guarded: on a device where the library is absent (e.g. an
 * ABI we did not build) or the process cannot load it, every call degrades to a no-op and the
 * Java-layer sensor hooks remain the only source - no crash, no behaviour change.
 */
object SystemAccelNative {

    @Volatile private var loaded = false
    @Volatile private var installed = false

    private external fun probeNative(): String
    private external fun installNative(): Boolean
    private external fun enableNative(on: Boolean)

    private fun ensureLoaded(): Boolean {
        if (loaded) return true
        return try {
            System.loadLibrary("pacer_sensor")
            loaded = true
            true
        } catch (t: Throwable) {
            PacerLog.w("native-sensor-load", t)
            false
        }
    }

    /** Human-readable signature of what the library can see; safe to call anywhere. */
    fun probe(): String =
        if (!ensureLoaded()) {
            "unavailable (lib not loadable in this process)"
        } else {
            try {
                probeNative()
            } catch (t: Throwable) {
                "probe-error: ${t.message}"
            }
        }

    /** Installs the inline hook; returns true only if it actually attached. */
    fun install(): Boolean {
        if (installed) return true
        if (!ensureLoaded()) return false
        installed = try {
            installNative()
        } catch (t: Throwable) {
            PacerLog.w("native-sensor-install", t)
            false
        }
        return installed
    }

    /** Turns the rewrite on/off without unhooking; disabled is a pure pass-through. */
    fun setEnabled(on: Boolean) {
        if (!installed) return
        try {
            enableNative(on)
        } catch (t: Throwable) {
            PacerLog.w("native-sensor-enable", t)
        }
    }

    /** Called once from the system-server layer: report what this ROM exposes, do not hook. */
    fun probeOnBoot() {
        PacerLog.i("native-sensor probe: ${probe()}")
    }
}
