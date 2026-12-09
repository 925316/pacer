// Pacer self-hosted message channel — SCAFFOLD (not yet launched).
//
// Item ②: the competitor's RootMessageMain carries app<->backend messages (registration
// status, membership renewal notices, review results) without Google services. Pacer has no
// backend, so this is only the process entry + launch command placeholder; a real build
// would service a local queue and surface notices to the app.
package org.pacer.hook.runtime

object RootMessage {

    /** app_process entry point. Real impl: service the local message queue and deliver. */
    @JvmStatic
    fun main(args: Array<String>) {
        // Placeholder.
    }

    /** The exact root command an installer/launcher would run. */
    fun launchCommand(runtimePath: String): String =
        "nohup /system/bin/app_process /system/bin --nice-name=pacer.messages " +
            runtimePath + " org.pacer.hook.runtime.RootMessage"
}
