// Pacer standalone Root runtime — SCAFFOLD (not yet launched).
//
// Item ②: the competitor keeps a root `app_process` daemon alive independently of the UI so
// a run survives the UI process being reclaimed, the app re-attaches and continues the same
// route, and the run is not charged twice. This object is the pure-Kotlin session authority
// (`RootSession`, unit-tested in core-motion) plus the app_process entry point and launch
// command. The IPC (local socket / file) and the actual daemon loop are stubbed; wire them
// when the runtime module is added and device-tested.
//
// Launch command (root):
//   nohup /system/bin/app_process /system/bin --nice-name=pacer.runtime \
//       <runtime.apk|classes> org.pacer.hook.runtime.RootRuntime
package org.pacer.hook.runtime

import org.pacer.motion.RootSession

object RootRuntime {

    private val session = RootSession()

    /** app_process entry point. Real impl: read commands from IPC and advance the session. */
    @JvmStatic
    fun main(args: Array<String>) {
        // Placeholder: a real daemon would block here servicing command messages and
        // keeping the process alive while a run is active.
    }

    fun start(runId: Long, routeId: Long): Boolean = session.start(runId, routeId, System.currentTimeMillis())
    fun pause(): Boolean = session.pause(System.currentTimeMillis())
    fun resume(): Boolean = session.resume(System.currentTimeMillis())
    fun stop(): Boolean = session.stop(System.currentTimeMillis())
    fun progress(distanceMeters: Double) = session.updateProgress(distanceMeters)
    fun attach(client: String): Boolean = session.attachClient(client)
    fun detach(client: String): Boolean = session.detachClient(client)
    fun elapsedMs(): Long = session.elapsedMs(System.currentTimeMillis())
    fun needsClientReconnect(): Boolean = session.needsClientReconnect()
    fun snapshot(): RootSession.Snapshot = session.snapshot()

    /** The exact root command an installer/launcher would run. */
    fun launchCommand(runtimePath: String): String =
        "nohup /system/bin/app_process /system/bin --nice-name=pacer.runtime " +
            runtimePath + " org.pacer.hook.runtime.RootRuntime"
}
