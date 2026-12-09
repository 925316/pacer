// Route replay: answers requestLocationUpdates / registerLocationListener /
// getCurrentLocation with fabricated positions.
//
// WHY ACTIVE PUSH: the platform only reports a location when a provider produces one. On
// a device with no usable GNSS fix - indoors, or on an emulator - none is ever produced,
// so rewriting a report means waiting forever. The registration is captured instead and
// a fix is pushed on a timer.
//
// WHY A PROXY (P0-1): the registration is NOT swallowed. We register our own proxy listener
// and let the platform call it: while idle it forwards the real fix (a module that is merely
// installed must not break an app that has not started a run), and while a run is active it
// drops the real fix (pushTick is delivering the fabrication). Swallowing the registration
// outright used to leave an idle, in-scope app with no location at all.
package org.pacer.hook.hooks

import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import org.pacer.hook.config.PacerRuntimeConfig
import org.pacer.hook.utils.HookUtils
import org.pacer.hook.utils.PacerLog
import java.util.concurrent.CopyOnWriteArrayList

object RouteReplayHooker {

    /**
     * One registration.
     *
     * [sink] is whatever object the caller handed over. It is not typed as
     * LocationListener because the Consumer overloads take the same slot, and calling
     * onLocationChanged on a Consumer silently does nothing.
     */
    private class Sink(
        val sink: Any,
        val handler: Handler?,
        /** Where the caller asked its callback to run; null if it did not say. */
        val executor: java.util.concurrent.Executor?,
        val provider: String,
        /** Requested minimum interval between deliveries, ms; 0 means every tick. */
        val minTimeMs: Long = 0L,
    ) {
        @Volatile var lastDeliverMs: Long = 0L
    }

    private data class PiSink(
        val intent: android.app.PendingIntent,
        val provider: String,
        val minTimeMs: Long = 0L,
    ) {
        @Volatile var lastDeliverMs: Long = 0L
    }

    private val sinks = CopyOnWriteArrayList<Sink>()
    private val piSinks = CopyOnWriteArrayList<PiSink>()

    /**
     * Original listener -> the proxy actually registered with the platform.
     *
     * We register OUR proxy (not the app's listener) so the platform has one callback we
     * control: it forwards the real fix while idle and drops it while a run is active. The
     * map lets [removeUpdates]/[unregisterLocationListener] unregister the proxy the app
     * never named.
     */
    private val proxyByOriginal = java.util.concurrent.ConcurrentHashMap<Any, Any>()

    @Volatile private var timerStarted = false
    private val timerLock = Any()

    /** The SDK listener types that must not be treated as a platform location source. */
    private val sdkListenerTypes = listOf(
        "com.amap.api.location.AMapLocationListener",
        "com.baidu.location.BDLocationListener",
        "com.baidu.location.BDAbstractLocationListener",
        "com.tencent.map.geolocation.TencentLocationListener",
    )

    fun install(classLoader: ClassLoader) {
        val lm = HookUtils.findClassIfExists("android.location.LocationManager", classLoader) ?: return

        HookUtils.hookAllMethods(lm, "requestLocationUpdates") { chain ->
            val provider = chain.args.firstOrNull { it is String } as? String
                ?: LocationManager.GPS_PROVIDER
            var captured: Any? = null
            var handler: Handler? = null
            var pendingIntent: android.app.PendingIntent? = null
            var executor: java.util.concurrent.Executor? = null
            var minTimeMs = 0L
            for (arg in chain.args) {
                if (arg is Handler) handler = arg
                if (arg is Looper) handler = Handler(arg)
                if (arg is java.util.concurrent.Executor) executor = arg
                if (arg is android.app.PendingIntent) pendingIntent = arg
                if (arg is Long && arg > 0L) minTimeMs = arg
                if (arg != null && arg.javaClass.name == "android.location.LocationRequest") {
                    val iv = readLongGetter(arg, "getIntervalMillis")
                    if (iv > 0L) minTimeMs = iv
                }
                if (arg != null && isLocationSink(arg)) captured = arg
            }
            // P0-1 fix: register OUR proxy with the platform instead of swallowing the
            // registration. Swallowing it left the app with NO location at all while the
            // module was in scope but the run had not started (the proxy forwards real fixes
            // then, and drops them once active, when pushTick delivers the fabrication).
            val listener = captured as? LocationListener
            if (listener != null) {
                sinks.removeAll { it.sink === listener }
                sinks.add(Sink(listener, handler, executor, provider, minTimeMs))
                startTimerIfNeeded()
                val proxy = proxyFor(listener)
                val newArgs = chain.args.map { if (it === listener) proxy else it }.toTypedArray()
                return@hookAllMethods chain.proceed(newArgs)
            }
            if (pendingIntent != null) {
                // PendingIntent cannot be proxied, so it is answered only while active; when
                // idle the real registration is allowed through (an accepted limitation).
                if (PacerRuntimeConfig.snapshot().active) {
                    piSinks.removeAll { it.intent === pendingIntent }
                    piSinks.add(PiSink(pendingIntent, provider, minTimeMs))
                    startTimerIfNeeded()
                    return@hookAllMethods null
                }
                return@hookAllMethods chain.proceed(chain.args.toTypedArray())
            }
            chain.proceed(chain.args.toTypedArray())
        }

        HookUtils.hookAllMethods(lm, "removeUpdates") { chain ->
            // Remove the proxy the platform actually holds, not the app's original listener.
            val newArgs = chain.args.map { arg ->
                if (arg == null) {
                    null
                } else {
                    sinks.removeAll { it.sink === arg }
                    StartupGate.cancel(System.identityHashCode(arg).toLong())
                    if (arg is android.app.PendingIntent) piSinks.removeAll { it.intent === arg }
                    proxyByOriginal.remove(arg) ?: arg
                }
            }.toTypedArray()
            chain.proceed(newArgs)
        }

        // The registration API an app on Android 11+ is most likely to use, and a different
        // method from requestLocationUpdates. The listener, executor and provider are read
        // from the same argument list so delivery matches what the caller asked for.
        HookUtils.hookAllMethods(lm, "registerLocationListener") { chain ->
            val provider = chain.args.firstOrNull { it is String } as? String
                ?: LocationManager.GPS_PROVIDER
            val listener = chain.args.firstOrNull { it != null && isLocationSink(it) } as? LocationListener
            if (listener == null) {
                chain.proceed(chain.args.toTypedArray())
            } else {
                val executor = chain.args.firstOrNull { it is java.util.concurrent.Executor }
                    as? java.util.concurrent.Executor
                sinks.removeAll { it.sink === listener }
                sinks.add(Sink(listener, null, executor, provider))
                startTimerIfNeeded()
                val proxy = proxyFor(listener)
                val newArgs = chain.args.map { if (it === listener) proxy else it }.toTypedArray()
                chain.proceed(newArgs)
            }
        }

        HookUtils.hookAllMethods(lm, "unregisterLocationListener") { chain ->
            val newArgs = chain.args.map { arg ->
                if (arg == null) {
                    null
                } else {
                    sinks.removeAll { it.sink === arg }
                    StartupGate.cancel(System.identityHashCode(arg).toLong())
                    proxyByOriginal.remove(arg) ?: arg
                }
            }.toTypedArray()
            chain.proceed(newArgs)
        }

        // The PendingIntent form, used by an app that wants fixes while its own process
        // is asleep. Answered only while active (or when the real registration is allowed
        // through when idle); a PendingIntent cannot be proxied.
        HookUtils.hookAllMethods(lm, "registerLocationPendingIntent") { chain ->
            val provider = chain.args.firstOrNull { it is String } as? String
                ?: LocationManager.GPS_PROVIDER
            val intent = chain.args.firstOrNull { it is android.app.PendingIntent }
                as? android.app.PendingIntent
            if (intent == null || !PacerRuntimeConfig.snapshot().active) {
                chain.proceed(chain.args.toTypedArray())
            } else {
                piSinks.removeAll { it.intent === intent }
                piSinks.add(PiSink(intent, provider))
                startTimerIfNeeded()
                null
            }
        }

        HookUtils.hookAllMethods(lm, "unregisterLocationPendingIntent") { chain ->
            for (arg in chain.args) {
                if (arg is android.app.PendingIntent) piSinks.removeAll { it.intent === arg }
            }
            chain.proceed(chain.args.toTypedArray())
        }

        // Answered directly so the first frame agrees with the stream that follows,
        // instead of showing the real place and jumping a second later.
        HookUtils.hookAllMethods(lm, "getLastKnownLocation") { chain ->
            val cfg = PacerRuntimeConfig.snapshot()
            val provider = chain.args.firstOrNull { it is String } as? String
            if (cfg.active && provider != null) {
                LocationInjector.buildLocation(
                    provider,
                    cfg,
                    SystemClock.elapsedRealtimeNanos(),
                )
            } else {
                chain.proceed(chain.args.toTypedArray())
            }
        }

        // One-shot: answer directly rather than waiting for a fix that may never come.
        HookUtils.hookAllMethods(lm, "getCurrentLocation") { chain ->
            val cfg = PacerRuntimeConfig.snapshot()
            val consumer = chain.args.firstOrNull { it != null && isConsumer(it) }
            if (cfg.active && consumer != null) {
                val provider = chain.args.firstOrNull { it is String } as? String
                    ?: LocationManager.GPS_PROVIDER
                val loc = LocationInjector.buildLocation(
                    provider,
                    cfg,
                    SystemClock.elapsedRealtimeNanos(),
                )
                val executor = chain.args.firstOrNull { it is java.util.concurrent.Executor }
                    as? java.util.concurrent.Executor
                val deliver = Runnable { invokeAccept(consumer, loc) }
                // The caller's own executor, when it named one.
                if (executor != null) executor.execute(deliver) else deliver.run()
                return@hookAllMethods null
            }
            chain.proceed(chain.args.toTypedArray())
        }

        PacerLog.i("route replay hooks installed")
    }

    /**
     * True when [arg] is a plain platform location sink, not an SDK's own listener.
     *
     * Matched by type name because a cross-loader `is` check fails silently.
     */
    private fun isLocationSink(arg: Any): Boolean {
        val name = arg.javaClass.name
        for (excluded in sdkListenerTypes) {
            if (HookUtils.hasTypeByName(arg.javaClass, excluded)) return false
        }
        if (name == "java.util.function.Consumer" || name == "androidx.core.util.Consumer") {
            return true
        }
        return HookUtils.hasTypeByName(arg.javaClass, "android.location.LocationListener") ||
            HookUtils.hasTypeByName(arg.javaClass, "java.util.function.Consumer") ||
            HookUtils.hasTypeByName(arg.javaClass, "androidx.core.util.Consumer")
    }

    private fun isConsumer(arg: Any): Boolean =
        HookUtils.hasTypeByName(arg.javaClass, "java.util.function.Consumer") ||
            HookUtils.hasTypeByName(arg.javaClass, "androidx.core.util.Consumer")

    /** LocationListener.onLocationChanged or Consumer.accept, whichever this is. */
    private fun invokeAccept(target: Any, loc: Location) {
        if (HookUtils.hasTypeByName(target.javaClass, "android.location.LocationListener")) {
            (target as? LocationListener)?.onLocationChanged(loc)
            return
        }
        try {
            HookUtils.callMethod(target, "accept", loc)
        } catch (_: Throwable) {
        }
    }

    /** Returns the proxy for [listener], creating it once. */
    private fun proxyFor(listener: LocationListener): LocationListener {
        val existing = proxyByOriginal[listener]
        if (existing is LocationListener) return existing
        val proxy = locationListenerProxy(listener)
        proxyByOriginal[listener] = proxy
        return proxy
    }

    /**
     * A LocationListener that stands in for [original] at the platform.
     *
     * While idle it forwards the real fix to [original] (the module in scope must not
     * disturb an app that has not started a run); while a run is active it drops the real
     * fix, because [pushTick] is delivering the fabrication and a second, real callback
     * would contradict it. Lifecycle callbacks are always forwarded so provider enable /
     * disable still reaches the app.
     */
    private fun locationListenerProxy(original: LocationListener): LocationListener {
        val invocation = java.lang.reflect.InvocationHandler { _, method, args ->
            when (method.name) {
                "onLocationChanged" -> {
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
                "toString" -> "PacerLocationProxy($original)"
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
            arrayOf<Class<*>>(LocationListener::class.java),
            invocation,
        ) as LocationListener
    }

    /** Reads a long-returning no-arg getter (e.g. LocationRequest.getIntervalMillis), or 0. */
    private fun readLongGetter(target: Any, name: String): Long =
        try {
            (target.javaClass.getMethod(name).invoke(target) as? Long) ?: 0L
        } catch (_: Throwable) {
            0L
        }

    private fun startTimerIfNeeded() {
        synchronized(timerLock) {
            if (timerStarted) return
            timerStarted = true
        }
        val handler = Handler(Looper.getMainLooper())
        val tick = object : Runnable {
            override fun run() {
                try {
                    pushTick()
                } catch (_: Throwable) {
                } finally {
                    handler.postDelayed(this, 1000L)
                }
            }
        }
        handler.post(tick)
    }

    private fun pushTick() {
        val cfg = PacerRuntimeConfig.snapshot()
        if (!cfg.active) return
        // No position bookkeeping: the position is derived from the clock by CurrentFix,
        // the same value every other layer reads. Storing it here fought the config
        // channel's re-read and pulled straight-line runs back to their start.
        //
        // P1-8: build one fix per distinct requested provider and deliver each sink its own
        // provider. Labelling every delivery "gps" is a detection tell for a network/passive
        // listener, whose fixes must carry the provider it registered for.
        val byProvider = HashMap<String, Location?>()
        fun fixFor(provider: String): Location? = byProvider.getOrPut(provider) { fakeIfActive(provider) }

        val nowMs = SystemClock.elapsedRealtime()
        for (sink in sinks.toList()) {
            // First-fix gate: while the app is also listening for satellite status, hold the
            // very first delivery until a sky is ready (or the grace window passes), so the
            // app never sees a fix that contradicts an empty sky. Later fixes flow freely.
            if (sink.lastDeliverMs == 0L &&
                !StartupGate.allowFirstDelivery(System.identityHashCode(sink.sink).toLong())
            ) {
                continue
            }
            // P1-7: honour the interval the caller passed. The tick is 1 s, so a request for
            // e.g. 5 s is delivered on every fifth tick; a 0 / absent interval means "every
            // tick", which is the previous behaviour and no change for the common case.
            if (sink.minTimeMs > 0L && nowMs - sink.lastDeliverMs < sink.minTimeMs) continue
            val base = fixFor(sink.provider) ?: continue
            sink.lastDeliverMs = nowMs
            try {
                val deliver = Runnable {
                    try {
                        // The registration may have been removed since the snapshot.
                        if (sinks.contains(sink)) invokeAccept(sink.sink, Location(base))
                    } catch (_: Throwable) {
                    }
                }
                when {
                    sink.executor != null -> sink.executor.execute(deliver)
                    else -> (sink.handler ?: Handler(Looper.getMainLooper())).post(deliver)
                }
            } catch (_: Throwable) {
            }
        }
        for (pi in piSinks.toList()) {
            if (pi.minTimeMs > 0L && nowMs - pi.lastDeliverMs < pi.minTimeMs) continue
            val base = fixFor(pi.provider) ?: continue
            pi.lastDeliverMs = nowMs
            try {
                val ctx = appContext() ?: continue
                val intent = android.content.Intent()
                intent.putExtra(LocationManager.KEY_LOCATION_CHANGED, Location(base))
                intent.putExtra(LocationManager.KEY_PROVIDER_ENABLED, true)
                pi.intent.send(ctx, 0, intent)
            } catch (_: Throwable) {
            }
        }
    }

    /** Best-effort application context without a constructor-provided Context. */
    private fun appContext(): android.content.Context? =
        try {
            Class.forName("android.app.ActivityThread")
                .getMethod("currentApplication")
                .invoke(null) as? android.content.Context
        } catch (_: Throwable) {
            null
        }

    private fun fakeIfActive(provider: String): Location? {
        val cfg = PacerRuntimeConfig.snapshot()
        if (!cfg.active || (cfg.latitude == 0.0 && cfg.longitude == 0.0)) return null
        return LocationInjector.buildLocation(provider, cfg, SystemClock.elapsedRealtimeNanos())
    }
}
