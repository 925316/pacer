// Refuses raw GNSS callback registrations that would leak real pseudoranges,
// navigation messages or antenna state to a client.
//
// BOTH registration families are covered, because the names differ across releases.
// AOSP shipped registerGnssMeasurementsCallback / registerGnssNavigationMessageCallback
// / registerGnssAntennaInfoCallback / registerGnssBatchingCallback, deprecated
// them in favour of addGnssMeasurementsListener / addGnssNavigationMessageListener
// / addGnssAntennaInfoListener / addGnssBatchingCallback, and some firmware has
// dropped the old names outright - ColorOS 16 / API 36 has
// registerGnssMeasurementsCallback and registerGnssNavigationMessageCallback
// removed from the platform, which would silently disable suppression for a module
// that only hooked the old pair. Matching by NAME and skipping whatever a ROM
// does not have is the portable answer; matching by parameter shape is not,
// because the two families do not share an argument layout (the add* ones lead
// with a request object, the register* ones do not).
//
// GNSS status registrations are deliberately NOT refused: GnssStatusHooker answers
// those with a sanitised status, and refusing them would leave the app with no
// satellite view at all.
package org.pacer.hook.hooks.system

import io.github.libxposed.api.XposedInterface
import org.pacer.hook.config.PacerRuntimeConfig
import org.pacer.hook.utils.HookUtils
import org.pacer.hook.utils.PacerLog

object RawGnssSuppressionHooker {

    private val targetClasses = listOf(
        "com.android.server.location.gnss.GnssManagerService",
        "com.android.server.location.LocationManagerService",
        "android.location.LocationManager",
    )

    private val refusedMethods = arrayOf(
        // Current naming.
        "addGnssMeasurementsListener",
        "addGnssNavigationMessageListener",
        "addGnssAntennaInfoListener",
        "addGnssBatchingCallback",
        "startGnssBatch",
        // Deprecated naming: the only spelling on older releases, and still the
        // one a few ROMs kept while others removed it.
        "registerGnssMeasurementsCallback",
        "registerGnssNavigationMessageCallback",
        "registerGnssAntennaInfoCallback",
        "registerGnssBatchingCallback",
    )

    fun install(classLoader: ClassLoader) {
        var hooked = 0
        for (name in targetClasses) {
            val clazz = HookUtils.findClassIfExists(name, classLoader) ?: continue
            for (method in refusedMethods) {
                hooked += HookUtils.hookAllMethods(clazz, method) { chain -> refuse(chain) }
            }
        }
        PacerLog.i("raw gnss suppression hooks installed (targets=$hooked)")
    }

    /**
     * Skips the registration without invoking the original, returning a value that means
     * "not registered" for the method's own return type.
     *
     * The previous version only answered boolean and void registrations; any int-returning
     * registration (`registerGnssMeasurementsCallback` on some releases returns a status
     * code) was passed through to the real implementation, which then started delivering raw
     * pseudoranges / navigation messages - exactly what this hooker exists to prevent. Every
     * primitive return shape now gets its failure code, and a reference-returning registration
     * gets null (no handle) instead of proceeding, so no code path leaks raw GNSS.
     */
    private fun refuse(chain: XposedInterface.Chain): Any? {
        if (!PacerRuntimeConfig.snapshot().active) return chain.proceed(chain.args.toTypedArray())
        val returnType = (chain.executable as? java.lang.reflect.Method)?.returnType
        return when {
            returnType == null || returnType === java.lang.Void.TYPE -> null
            returnType === java.lang.Boolean.TYPE -> false
            returnType === java.lang.Integer.TYPE -> 0
            returnType === java.lang.Long.TYPE -> 0L
            returnType === java.lang.Short.TYPE -> 0.toShort()
            returnType === java.lang.Byte.TYPE -> 0.toByte()
            returnType === java.lang.Float.TYPE -> 0f
            returnType === java.lang.Double.TYPE -> 0.0
            returnType === java.lang.Character.TYPE -> '\u0000'
            else -> null // reference-returning registration: no handle, and never proceed
        }
    }
}
