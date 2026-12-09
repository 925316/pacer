// GNSS satellite-status spoofing. Instead of allocating a whole synthetic
// GnssStatus (hidden constructors differ per OEM), we sanitise the incoming
// status object in place: the receiver's own satellite ids, constellations,
// elevations and azimuths are kept, and only the signal quality is lifted. See
// spoof() for the invariant that must hold.
package org.pacer.hook.hooks

import org.pacer.hook.config.PacerRuntimeConfig
import org.pacer.hook.utils.HookUtils
import org.pacer.hook.utils.PacerLog
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import org.pacer.motion.SkyCatalog
import org.pacer.motion.SatelliteCatalog
import org.pacer.hook.hooks.env.EnvGeo
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

object GnssStatusHooker {

    private val hookedCallbacks = ConcurrentHashMap<Class<*>, Boolean>()

    /** One registered GnssStatus.Callback plus where the caller asked it to run. */
    private class StatusSink(
        val callback: Any,
        val handler: Handler?,
        val executor: java.util.concurrent.Executor?,
    )

    private val statusSinks = CopyOnWriteArrayList<StatusSink>()

    /** True while any app in this process is listening for satellite status. */
    fun hasStatusSinks(): Boolean = statusSinks.isNotEmpty()

    @Volatile private var statusTimerStarted = false

    /**
     * Fields that getSvid(i) / getCn0DbHz(i) / usedInFix(i) /
     * getConstellationType(i) index into. The reported satellite count must stay
     * within the shortest of them. Both id spellings are listed because the array
     * was renamed from mSvids to mSvIds across framework versions.
     */
    private val INDEXED_ARRAY_FIELDS = arrayOf(
        "mSvids",
        "mSvIds",
        "mConstellationTypes",
        "mCn0DbHz",
        "mSvElevations",
        "mSvAzimuths",
        "mSvUsedInFix",
    )

    fun install(classLoader: ClassLoader) {
        val lm = HookUtils.findClassIfExists("android.location.LocationManager", classLoader) ?: return

        // Legacy GPS status listener registration: just capture and pass through.
        HookUtils.hookAllMethods(lm, "addGpsStatusListener") { chain ->
            val listener = chain.args.firstOrNull()
            if (listener != null) hookCallbackClass(listener.javaClass)
            chain.proceed(chain.args.toTypedArray())
        }

        // Modern GnssStatus.Callback registration: capture the callback class
        // so we can patch onSatelliteStatusChanged below.
        HookUtils.hookAllMethods(lm, "registerGnssStatusCallback") { chain ->
            var callback: Any? = null
            var handler: Handler? = null
            var executor: java.util.concurrent.Executor? = null
            for (arg in chain.args) {
                if (arg is Handler) handler = arg
                if (arg is Looper) handler = Handler(arg)
                if (arg is java.util.concurrent.Executor) executor = arg
                if (arg != null && hasTypeByName(arg.javaClass, "android.location.GnssStatus\$Callback")) {
                    callback = arg
                }
            }
            // P1-4: remember the instance so a synchronous, already-known sky can be pushed
            // to it. On a device with no usable GNSS the real onSatelliteStatusChanged never
            // fires, so an app that only listens here would show an empty sky while the
            // injected Location claims a fix with satellites.
            if (callback != null) {
                hookCallbackClass(callback.javaClass)
                statusSinks.removeAll { it.callback === callback }
                statusSinks.add(StatusSink(callback, handler, executor))
                startStatusTimerIfNeeded()
            }
            chain.proceed(chain.args.toTypedArray())
        }

        HookUtils.hookAllMethods(lm, "unregisterGnssStatusCallback") { chain ->
            for (arg in chain.args) {
                if (arg != null) statusSinks.removeAll { it.callback === arg }
            }
            chain.proceed(chain.args.toTypedArray())
        }
        PacerLog.i("gnss status hooks installed")
    }

    private fun hookCallbackClass(clazz: Class<*>) {
        if (hookedCallbacks.putIfAbsent(clazz, true) == null) {
            for (m in arrayOf("onSatelliteStatusChanged", "onGpsStatusChanged")) {
                HookUtils.hookAllMethods(clazz, m) { chain ->
                    if (PacerRuntimeConfig.snapshot().active) {
                        chain.args.firstOrNull()?.let { spoof(it) }
                    }
                    chain.proceed(chain.args.toTypedArray())
                }
            }
        }
    }

    private fun startStatusTimerIfNeeded() {
        synchronized(this) {
            if (statusTimerStarted) return
            statusTimerStarted = true
        }
        val handler = Handler(Looper.getMainLooper())
        val tick = object : Runnable {
            override fun run() {
                try {
                    pushStatus()
                } catch (_: Throwable) {
                } finally {
                    handler.postDelayed(this, 1000L)
                }
            }
        }
        handler.post(tick)
    }

    /** Pushes the current published sky to every registered callback while a run is active. */
    private fun pushStatus() {
        val cfg = PacerRuntimeConfig.snapshot()
        if (!cfg.active) return
        // Prefer the sky the location injector published. If the app listens only for status
        // and has not read a Location yet, build one from the current counts so it is not left
        // with an empty sky; the same session seed keeps it stable across ticks.
        val sky = LastSky.currentSky() ?: run {
            val status = LastSky.current()
            SatelliteCatalog.build(
                seed = EnvGeo.sessionSeed(cfg.startTimestamp),
                targetCount = status.inView,
                usedInFixTarget = status.usedInFix,
            )
        }
        if (sky.inView <= 0) return
        val status = buildStatus(sky) ?: return
        for (sink in statusSinks.toList()) {
            try {
                val deliver = Runnable {
                    try {
                        if (statusSinks.contains(sink)) invokeStatus(sink.callback, status)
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
        // A sky has been delivered this tick: release any first fix held for satellite init.
        StartupGate.markSatelliteReady()
    }

    /**
     * Builds a real android.location.GnssStatus from [sky] via the public GnssStatus.Builder,
     * so the synthetic status is a first-class object the app can iterate. Reflected rather
     * than referenced directly so a pre-API-24 device never has to load the class.
     */
    private fun buildStatus(sky: SkyCatalog): Any? {
        return try {
            val builderClass = Class.forName("android.location.GnssStatus\$Builder")
            val builder = builderClass.getDeclaredConstructor().newInstance()
            val add6 = try {
                builderClass.getMethod(
                    "addSatellite",
                    Integer.TYPE, Integer.TYPE,
                    java.lang.Float.TYPE, java.lang.Float.TYPE, java.lang.Float.TYPE, java.lang.Float.TYPE,
                )
            } catch (_: Throwable) {
                null
            }
            val add5 = if (add6 == null) {
                builderClass.getMethod(
                    "addSatellite",
                    Integer.TYPE, Integer.TYPE,
                    java.lang.Float.TYPE, java.lang.Float.TYPE, java.lang.Float.TYPE,
                )
            } else {
                null
            }
            for (s in sky.sats) {
                if (add6 != null) {
                    add6.invoke(
                        builder,
                        s.constellation.type,
                        s.svid,
                        s.cnrDbHz,
                        s.elevationDeg,
                        s.azimuthDeg,
                        s.carrierFrequencyHz.toFloat(),
                    )
                } else if (add5 != null) {
                    add5.invoke(builder, s.constellation.type, s.svid, s.cnrDbHz, s.elevationDeg, s.azimuthDeg)
                }
            }
            builderClass.getMethod("build").invoke(builder)
        } catch (_: Throwable) {
            null
        }
    }

    private fun invokeStatus(callback: Any, status: Any) {
        try {
            val m = callback.javaClass.getMethod("onSatelliteStatusChanged", status.javaClass)
            m.isAccessible = true
            m.invoke(callback, status)
        } catch (_: Throwable) {
        }
    }

    /**
     * Sanitises a GnssStatus in place and returns true when it was modified.
     *
     * INVARIANT, must never be broken:
     * `getSatelliteCount() <= every backing array's length`.
     * getSatelliteCount() returns the count FIELD while getSvid(i) /
     * getCn0DbHz(i) / usedInFix(i) index the ARRAYS, so reporting more
     * satellites than the arrays hold makes the host app throw
     * ArrayIndexOutOfBoundsException the moment it iterates them. Reporting
     * fewer is harmless.
     *
     * An in-place patch that reports a count the backing arrays do not have is the
     * classic inconsistent-container fault (it surfaces as
     * Collections$UnmodifiableList.set from within the patch), so the count is
     * clamped to the receiver's real capacity instead of being invented. That also
     * means a weak fix cannot be talked up into a strong one here; raising the
     * satellite count requires a synthetic GnssStatus, which the OEM-specific hidden
     * constructors make fragile.
     *
     * Only the signal quality and the counts are rewritten. Satellite ids,
     * constellation types, elevations and azimuths are left exactly as received:
     * they already agree with each other, and replacing them can only introduce
     * contradictions.
     *
     * The counts come from [LastSky], which the location injector publishes, so the
     * status and the Location extras describe the same sky. Inventing a second
     * number here would let an app read two answers to one question.
     */
    fun spoof(status: Any): Boolean {
        var patched = false

        // Report the published counts, clamped to what this status can actually carry:
        // its array lengths and the count the receiver itself reports. Reporting more
        // than the real sky holds would mean advertising satellites whose entries are
        // zeroes, and iterating past the arrays would crash the host app.
        val capacity = capacity(status)
        if (capacity > 0) {
            val reported = realCount(status)
            val limit = if (reported > 0) minOf(reported, capacity) else capacity
            LastSky.noteCapacity(limit)
            val sky = LastSky.current()
            val count = minOf(sky.inView, limit)
            if (setIntQuietly(status, "mSvCount", count)) patched = true
            if (setIntQuietly(status, "mSvidCount", count)) patched = true

            // A fix good enough to be reported must use enough satellites for a 3D
            // solution, and it must use exactly the number the extras claim. The used
            // set is rotated rather than always the first N: a real receiver drops
            // individual satellites, it does not sort its sky into a prefix.
            val used = minOf(sky.usedInFix, count)
            val rotation = if (count <= 0) 0 else (SystemClock.elapsedRealtime() / 60000L % count).toInt()
            patchBoolArray(status, "mSvUsedInFix") { index, _ ->
                if (used <= 0) false else Math.floorMod(index - rotation, count) < used
            }
        }

        // Lift weak C/N0 into a healthy band, never degrade a good value. The lift
        // depends on the index, so a satellite reports the same signal quality on
        // every callback instead of flickering between random values.
        patchFloatArray(status, "mCn0DbHz") { index, existing ->
            maxOf(existing, 30f + (index % 4) * 3f) // 30..39 dB-Hz
        }

        return patched
    }

    /** The count the receiver itself puts in the status, or 0 when unreadable. */
    private fun realCount(status: Any): Int {
        for (name in arrayOf("mSvCount", "mSvidCount")) {
            val value = try {
                val f = status.javaClass.getDeclaredField(name)
                f.isAccessible = true
                f.getInt(status)
            } catch (_: Throwable) {
                -1
            }
            if (value > 0) return value
        }
        return 0
    }

    /** Smallest length among the arrays that are indexed by satellite. */
    private fun capacity(status: Any): Int {
        var smallest = Int.MAX_VALUE
        for (name in INDEXED_ARRAY_FIELDS) {
            val length = arrayLength(status, name) ?: continue
            if (length < smallest) smallest = length
        }
        return if (smallest == Int.MAX_VALUE) 0 else smallest
    }

    private fun arrayLength(obj: Any, name: String): Int? =
        try {
            val f = obj.javaClass.getDeclaredField(name)
            f.isAccessible = true
            val value = f.get(obj) ?: return null
            if (!value.javaClass.isArray) null else java.lang.reflect.Array.getLength(value)
        } catch (_: Throwable) {
            null
        }

    private fun setIntQuietly(obj: Any, name: String, value: Int): Boolean =
        try {
            val f = obj.javaClass.getDeclaredField(name)
            f.isAccessible = true
            f.setInt(obj, value)
            true
        } catch (_: Throwable) {
            false
        }

    private fun patchFloatArray(obj: Any, name: String, transform: (Int, Float) -> Float) {
        try {
            val f = obj.javaClass.getDeclaredField(name)
            f.isAccessible = true
            val arr = f.get(obj) as? FloatArray ?: return
            for (i in arr.indices) arr[i] = transform(i, arr[i])
        } catch (_: Throwable) {
        }
    }

    private fun patchBoolArray(obj: Any, name: String, transform: (Int, Int) -> Boolean) {
        try {
            val f = obj.javaClass.getDeclaredField(name)
            f.isAccessible = true
            val arr = f.get(obj) as? BooleanArray ?: return
            for (i in arr.indices) arr[i] = transform(i, arr.size)
        } catch (_: Throwable) {
        }
    }

    private fun hasTypeByName(clazz: Class<*>, name: String): Boolean {
        var c: Class<*>? = clazz
        while (c != null) {
            if (c.name == name || c.interfaces.any { hasTypeByName(it, name) }) return true
            c = c.superclass
        }
        return false
    }
}
