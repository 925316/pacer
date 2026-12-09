// Google Play Services fused-location hooks. Apps that use
// FusedLocationProviderClient receive their fixes through
// com.google.android.gms.location.LocationResult, so we replace the location
// it hands out. Pacer's own implementation.
package org.pacer.hook.hooks

import android.location.Location
import android.os.SystemClock
import org.pacer.hook.config.PacerRuntimeConfig
import org.pacer.hook.utils.HookUtils
import org.pacer.hook.utils.PacerLog

object GmsFusedHooker {

    @Volatile private var loader: ClassLoader? = null

    fun install(classLoader: ClassLoader) {
        loader = classLoader

        // Path 1: streaming. requestLocationUpdates delivers fixes through LocationResult.
        val resultClass = HookUtils.findClassIfExists("com.google.android.gms.location.LocationResult", classLoader)
        if (resultClass != null) {
            HookUtils.hookAllMethods(resultClass, "getLastLocation") { chain ->
                fakeFused(null) ?: chain.proceed(chain.args.toTypedArray())
            }
            HookUtils.hookAllMethods(resultClass, "getLocations") { chain ->
                val fake = fakeFused(null)
                if (fake != null) listOf(fake) else chain.proceed(chain.args.toTypedArray())
            }
        }

        // Path 2: one-shot Task<Location> (§P1-9). getLastLocation()/getCurrentLocation() return
        // a Task that resolves to a bare Location, NOT a LocationResult, so the hooks above never
        // see it. Swap the returned Task for one that is already complete with our fake fix
        // (Tasks.forResult), so an app awaiting it gets the simulated coordinate.
        //
        // Caveat (device-verify): FusedLocationProviderClient is abstract and the concrete
        // implementation overrides these methods, so hooking the base class only intercepts
        // dispatch in GMS builds that implement them in the base. It is harmless where it does
        // not attach (hookAllMethods simply hooks nothing) and the streaming path still covers
        // those apps; confirmed-by-device selection of the concrete subclass is a follow-up.
        val clientClass = HookUtils.findClassIfExists(
            "com.google.android.gms.location.FusedLocationProviderClient",
            classLoader,
        )
        if (clientClass != null) {
            for (name in listOf("getLastLocation", "getCurrentLocation")) {
                HookUtils.hookAllMethods(clientClass, name) { chain ->
                    val fake = fakeFused("fused")
                    if (fake != null) {
                        tasksForResult(fake) ?: chain.proceed(chain.args.toTypedArray())
                    } else {
                        chain.proceed(chain.args.toTypedArray())
                    }
                }
            }
        }

        PacerLog.i("gms fused hooks installed")
    }

    /** Builds an already-complete `com.google.android.gms.tasks.Task` carrying [location]. */
    private fun tasksForResult(location: Location): Any? = try {
        val l = loader ?: return null
        val tasksClass = Class.forName("com.google.android.gms.tasks.Tasks", false, l)
        // forResult(TResult) is erased to forResult(Object).
        tasksClass.getMethod("forResult", Any::class.java).invoke(null, location)
    } catch (_: Throwable) {
        null
    }

    private fun fakeFused(provider: String?): Location? {
        val cfg = PacerRuntimeConfig.snapshot()
        if (!cfg.active || (cfg.latitude == 0.0 && cfg.longitude == 0.0)) return null
        return LocationInjector.buildLocation(
            provider ?: "fused",
            cfg,
            SystemClock.elapsedRealtimeNanos(),
        )
    }
}
