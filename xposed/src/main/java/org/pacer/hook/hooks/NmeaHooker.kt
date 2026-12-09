// NMEA-0183 spoofing. Some map SDKs parse the raw GPS sentence stream instead
// of Location objects, so a moving coordinate with no matching NMEA is a tell.
// When a simulation is active we intercept addNmeaListener, suppress the real
// sentence stream and feed synthetic GGA/RMC built from the current fix.
// Pacer's own implementation (sentence formats are public NMEA-0183).
package org.pacer.hook.hooks

import android.location.LocationManager
import android.os.Handler
import android.os.Looper
import org.pacer.hook.config.PacerRuntimeConfig
import org.pacer.hook.hooks.env.CurrentFix
import org.pacer.hook.utils.HookUtils
import org.pacer.hook.utils.PacerLog
import org.pacer.motion.NmeaFormatter
import org.pacer.motion.SatelliteCatalog
import java.util.concurrent.CopyOnWriteArrayList

object NmeaHooker {

    private class Sink(val listener: Any, val handler: Handler?)

    private val sinks = CopyOnWriteArrayList<Sink>()

    /**
     * Original NMEA listener -> the proxy actually registered with the platform.
     *
     * The registration is not swallowed: we register our proxy and let the platform call it.
     * While idle the proxy forwards the real sentence (a merely-installed module must not
     * starve an app that has not started a run); while a run is active it drops the real
     * sentence, because the timer feeds a fabricated one and a second, real sentence would
     * contradict it. The map lets removeNmeaListener unregister the proxy the app never named.
     */
    private val proxyByOriginal = java.util.concurrent.ConcurrentHashMap<Any, Any>()

    @Volatile private var timerStarted = false

    fun install(classLoader: ClassLoader) {
        val lm = HookUtils.findClassIfExists("android.location.LocationManager", classLoader) ?: return

        HookUtils.hookAllMethods(lm, "addNmeaListener") { chain ->
            var listener: Any? = null
            var handler: Handler? = null
            for (arg in chain.args) {
                if (arg is Handler) handler = arg
                else if (arg != null && hasOnNmea(arg.javaClass)) listener = arg
            }
            // P1-2: register our proxy instead of swallowing (or, when idle, letting the real
            // listener bind). A listener bound while idle used to keep the real sentence
            // stream after a run started, contradicting the fabricated fix.
            if (listener != null && nmeaInterfaceOf(listener.javaClass) != null) {
                sinks.removeAll { it.listener === listener }
                sinks.add(Sink(listener, handler))
                startTimerIfNeeded()
                val proxy = proxyFor(listener)
                val newArgs = chain.args.map { if (it === listener) proxy else it }.toTypedArray()
                return@hookAllMethods chain.proceed(newArgs)
            }
            chain.proceed(chain.args.toTypedArray())
        }

        HookUtils.hookAllMethods(lm, "removeNmeaListener") { chain ->
            // Remove the proxy the platform actually holds, not the app's original listener.
            val newArgs = chain.args.map { arg ->
                if (arg == null) {
                    null
                } else {
                    sinks.removeAll { it.listener === arg }
                    proxyByOriginal.remove(arg) ?: arg
                }
            }.toTypedArray()
            chain.proceed(newArgs)
        }
        PacerLog.i("nmea hooks installed")
    }

    private fun startTimerIfNeeded() {
        synchronized(this) {
            if (timerStarted) return
            timerStarted = true
        }
        val handler = Handler(Looper.getMainLooper())
        val tick = object : Runnable {
            override fun run() {
                try {
                    emit()
                } catch (_: Throwable) {
                } finally {
                    handler.postDelayed(this, 1000L)
                }
            }
        }
        handler.post(tick)
    }

    private fun emit() {
        val cfg = PacerRuntimeConfig.snapshot()
        if (!cfg.active) return
        val sample = RouteEngine.sampleAt()
        // The NMEA sentences follow the same derived position as everything else; falling
        // back to the configured start would leave a straight-line run reporting a point
        // that never moves.
        val fix = CurrentFix.of(cfg)
        val lat = sample?.point?.lat ?: fix.lat
        val lon = sample?.point?.lon ?: fix.lon
        if (lat == 0.0 && lon == 0.0) return
        // The interval plan moves the speed too, so the sentence follows whichever
        // source the coordinates already follow. Reading the flat configured speed here
        // while the track moved under a plan was a disagreement between two of the three
        // things that describe one moment.
        val speedKn = (sample?.speedMps ?: CurrentFix.linearSpeedAt(cfg)) * 1.94384
        // Bearing and altitude come from the fix that was actually reported: it carries
        // the bearing held while the subject stands still and the configured start
        // altitude added to the route's own drift. A sentence that disagrees with the
        // Location object is a contradiction between two descriptions of one moment.
        val reported = LocationInjector.lastReported()
        val bearing = reported?.bearingDeg?.toDouble() ?: (sample?.bearingDeg ?: cfg.bearingDeg).toDouble()
        // One sky for every interface. GGA's satellite count, GSA's fix type and the GSV
        // list all come from the same catalog the Location extras were counted from, so no
        // two of them can disagree. Fall back to the count-only status before the first fix.
        val sky = LastSky.currentSky()
        val sats = sky?.usedInFix ?: LastSky.current().usedInFix
        val altitude = reported?.altitudeMeters
            ?: (cfg.altitudeMeters + (sample?.altitudeMeters ?: 0.0))

        val sentences = ArrayList<String>(6)
        sentences.add(NmeaFormatter.gga(lat, lon, sats, altitude))
        sentences.add(NmeaFormatter.rmc(lat, lon, speedKn, bearing))
        if (sky != null && sky.inView > 0) {
            // A receiver reports one GSA for the fix (combined talker "GN" when several
            // constellations contribute) and one GSV stream per constellation.
            val usedSvIds = sky.sats.filter { it.usedInFix }.map { it.svid }.take(12)
            val fixType = if (sky.usedInFix >= SatelliteCatalog.MIN_USED_FOR_FIX) 3 else 1
            sentences.add(NmeaFormatter.gsa("GN", fixType, usedSvIds, pdop = 1.2, hdop = 0.8, vdop = 0.9))
            for ((constellation, nmeaSats) in sky.forNmea()) {
                sentences.addAll(NmeaFormatter.gsvSentences(constellation.talker, nmeaSats))
            }
            val speedKmh = speedKn * 1.852
            sentences.add(NmeaFormatter.vtg("GP", bearing, speedKn, speedKmh))
            sentences.add(NmeaFormatter.gll("GP", lat, lon))
        }

        for (sink in sinks.toList()) {
            val h = sink.handler ?: Handler(Looper.getMainLooper())
            h.post {
                try {
                    for (sentence in sentences) invokeNmea(sink.listener, sentence)
                } catch (_: Throwable) {
                }
            }
        }
    }

    private fun invokeNmea(listener: Any, sentence: String) {
        // OnNmeaMessageListener.onNmeaMessage(String, long), API 24+.
        try {
            HookUtils.callMethod(listener, "onNmeaMessage", sentence, System.currentTimeMillis())
        } catch (_: Throwable) {
            try {
                HookUtils.callMethod(listener, "onNmeaReceived", System.currentTimeMillis(), sentence)
            } catch (_: Throwable) {
            }
        }
    }

    /** True when the class (or a superclass) exposes an NMEA callback. */
    private fun hasOnNmea(clazz: Class<*>): Boolean {
        var c: Class<*>? = clazz
        while (c != null) {
            if (c.declaredMethods.any { it.name == "onNmeaMessage" || it.name == "onNmeaReceived" }) return true
            c = c.superclass
        }
        return false
    }

    /** The NMEA listener interface [clazz] implements, or null when it uses no interface. */
    private fun nmeaInterfaceOf(clazz: Class<*>): Class<*>? {
        var c: Class<*>? = clazz
        while (c != null) {
            for (i in c.interfaces) {
                if (declaresNmea(i)) return i
            }
            c = c.superclass
        }
        return null
    }

    private fun declaresNmea(i: Class<*>): Boolean =
        i.methods.any { it.name == "onNmeaMessage" || it.name == "onNmeaReceived" }

    /** Returns the proxy for [original], creating it once. */
    private fun proxyFor(original: Any): Any {
        val existing = proxyByOriginal[original]
        if (existing != null) return existing
        val proxy = nmeaProxy(original) ?: return original
        proxyByOriginal[original] = proxy
        return proxy
    }

    /**
     * A listener of the same NMEA interface as [original] that stands in for it at the
     * platform. While idle it forwards the real sentence; while a run is active it drops it
     * (the timer delivers the fabrication). Lifecycle/other methods are always forwarded.
     */
    private fun nmeaProxy(original: Any): Any? {
        val iface = nmeaInterfaceOf(original.javaClass) ?: return null
        val invocation = java.lang.reflect.InvocationHandler { _, method, args ->
            when (method.name) {
                "onNmeaMessage", "onNmeaReceived" -> {
                    if (!PacerRuntimeConfig.snapshot().active) {
                        try {
                            if (args == null) method.invoke(original) else method.invoke(original, *args)
                        } catch (_: Throwable) {
                        }
                    }
                    null
                }
                "equals" -> original === args?.getOrNull(0)
                "hashCode" -> System.identityHashCode(original)
                "toString" -> "PacerNmeaProxy($original)"
                else -> {
                    try {
                        if (args == null) method.invoke(original) else method.invoke(original, *args)
                    } catch (_: Throwable) {
                    }
                    null
                }
            }
        }
        return java.lang.reflect.Proxy.newProxyInstance(
            original.javaClass.classLoader,
            arrayOf<Class<*>>(iface),
            invocation,
        )
    }
}
