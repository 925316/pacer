package org.pacer.motion

import kotlin.math.PI
import kotlin.math.sin

/**
 * A constellation of GNSS satellites as a detector sees them: the same physical sky that the
 * `GnssStatus` patch, the NMEA sentence stream and the `Location` extras all describe. This
 * is the model behind "the fix carries a satellite count that all four interfaces agree on".
 *
 * Why it exists: on a device with no usable GNSS (indoors, an emulator, or a receiver whose raw
 * output the module suppresses) the real `GnssStatus` callback never fires, so an app that reads
 * the sky sees nothing - while the injected `Location` claims a fix with 9 satellites. That
 * contradiction needs no hook to detect. This builds a plausible, self-consistent sky from a
 * seed so every layer can publish the same one.
 *
 * Pure Kotlin, no Android: the Android side only has to reflect these values into a real
 * `GnssStatus`/NMEA sentence, which keeps the interesting rules testable on the JVM.
 */
enum class Constellation(
    /** `GnssStatus` constellation type integer. */
    val type: Int,
    /** NMEA talker id: `$GPGSA`/`$GPGSV`, `$BDGSV`, ... */
    val talker: String,
    /** Legacy PRN offset: PRN = slot (1-based) + svidOffset. */
    val svidOffset: Int,
    /** L1/E1 carrier frequency in Hz, per constellation. */
    val carrierFrequencyHz: Double,
) {
    GPS(1, "GP", 0, 1.57542e9),
    GLONASS(3, "GL", 64, 1.602e9),
    BEIDOU(5, "BD", 200, 1.561098e9),
    GALILEO(6, "GA", 300, 1.57542e9),
}

/** One satellite in the reported sky. */
data class CatalogSat(
    /** Legacy PRN the Android APIs report. */
    val svid: Int,
    val constellation: Constellation,
    val elevationDeg: Float,
    val azimuthDeg: Float,
    val cnrDbHz: Float,
    /** A real receiver tracks more than it uses; see [SatelliteCatalog.USED_IN_FIX_MIN_ELEVATION_DEG]. */
    val usedInFix: Boolean,
) {
    val carrierFrequencyHz: Double get() = constellation.carrierFrequencyHz
}

/** One moment's sky. Counts are derived, never stored separately, so they cannot disagree. */
data class SkyCatalog(val sats: List<CatalogSat>) {

    val inView: Int get() = sats.size

    val usedInFix: Int get() = sats.count { it.usedInFix }

    /** The two counts in the shape every other layer clamps through. */
    fun toStatus(): SatelliteStatus = SatelliteStatus.of(inView, usedInFix)

    fun byConstellation(): Map<Constellation, List<CatalogSat>> = sats.groupBy { it.constellation }

    /** The same sky projected into the flat shape NMEA's GSV sentences need. */
    fun forNmea(): Map<Constellation, List<NmeaFormatter.NmeaSat>> =
        sats.groupBy { it.constellation }.mapValues { (_, list) ->
            list.map {
                NmeaFormatter.NmeaSat(
                    svid = it.svid,
                    elevationDeg = it.elevationDeg.toInt(),
                    azimuthDeg = it.azimuthDeg.toInt(),
                    cnrDb = it.cnrDbHz.toInt(),
                )
            }
        }
}

object SatelliteCatalog {

    /** Hard ceiling any constellation set reports. */
    const val MAX = 32

    /** A 3D fix needs four satellites. */
    const val MIN_USED_FOR_FIX = 4

    /** Elevation above which a tracked satellite is assumed used in the solution. */
    const val USED_IN_FIX_MIN_ELEVATION_DEG = 18.0

    /**
     * Constellation mix at full sky. BeiDou and GPS dominate in China, with a minority of
     * GLONASS and Galileo - roughly what a multi-constellation phone reports there.
     */
    private val ORDER = listOf(Constellation.BEIDOU, Constellation.GPS, Constellation.GLONASS, Constellation.GALILEO)
    private val WEIGHTS = mapOf(
        Constellation.BEIDOU to 0.375,
        Constellation.GPS to 0.375,
        Constellation.GLONASS to 0.125,
        Constellation.GALILEO to 0.125,
    )

    /**
     * Builds a deterministic sky.
     *
     * @param seed the run's seed; the same seed and [targetCount] give the same sky.
     * @param targetCount satellites to report, clamped to `0..MAX`.
     * @param tSec run clock in seconds; azimuth and elevation drift slowly with it, so the sky
     *   is not frozen frame to frame, but the drift is periodic and deterministic.
     * @param usedInFixTarget when non-null, exactly this many highest-elevation satellites are
     *   reported as used in the fix (clamped to the sky size). This lets a caller publish one
     *   sky whose used count matches the number the Location extras and GGA already claim,
     *   instead of whichever threshold the elevation happens to cross.
     */
    fun build(
        seed: Long,
        targetCount: Int,
        tSec: Double = 0.0,
        usedInFixTarget: Int? = null,
    ): SkyCatalog {
        val count = targetCount.coerceIn(0, MAX)
        if (count == 0) return SkyCatalog(emptyList())

        val sats = ArrayList<CatalogSat>(count)
        for ((constellation, n) in allocate(count)) {
            for (slot in 1..n) {
                val base = mix64(
                    seed xor
                        (constellation.type.toLong() * 0x9E3779B97F4A7C15uL.toLong()) xor
                        (slot.toLong() * 0x100000001B3uL.toLong()),
                )
                val rElev = unit(base)
                val rAz = unit(mix64(base xor 0x5DEECE66DL))
                val rCnr = unit(mix64(base xor 0x2545F4914F6CDD1DL))

                // Elevation spreads across the visible hemisphere; drift is a slow sine so a
                // satellite rises and sets over minutes rather than flickering per second.
                val phase = (base and 0xFFFF).toDouble() / 65535.0 * 2.0 * PI
                var elevation = 16.0 + rElev * 72.0 + 2.0 * sin(2.0 * PI * (tSec / 600.0) + phase)
                elevation = elevation.coerceIn(16.0, 88.0)

                // Azimuth rotates with the clock at a per-satellite rate; wrap into [0, 360).
                var azimuth = rAz * 360.0 + tSec * (1.0 + (slot % 3))
                azimuth = ((azimuth % 360.0) + 360.0) % 360.0

                // Higher satellites are stronger; add a small fixed per-satellite jitter.
                val cnr = (elevation / 90.0 * 8.0 + 34.0 + (rCnr * 2.6 - 1.3)).coerceIn(30.0, 43.5)

                sats.add(
                    CatalogSat(
                        svid = constellation.svidOffset + slot,
                        constellation = constellation,
                        elevationDeg = elevation.toFloat(),
                        azimuthDeg = azimuth.toFloat(),
                        cnrDbHz = cnr.toFloat(),
                        usedInFix = elevation > USED_IN_FIX_MIN_ELEVATION_DEG,
                    ),
                )
            }
        }
        val finalSats = if (usedInFixTarget == null) sats else forceUsed(sats, usedInFixTarget)
        return SkyCatalog(finalSats)
    }

    /** Marks exactly [target] highest-elevation satellites as used (clamped to the sky size). */
    private fun forceUsed(sats: List<CatalogSat>, target: Int): List<CatalogSat> {
        val n = target.coerceIn(0, sats.size)
        val used = sats.indices.sortedByDescending { sats[it].elevationDeg }.take(n).toHashSet()
        return sats.mapIndexed { i, s -> s.copy(usedInFix = i in used) }
    }

    /** Splits [count] satellites across the constellations by [WEIGHTS], remainder one at a time. */
    private fun allocate(count: Int): List<Pair<Constellation, Int>> {
        val counts = LinkedHashMap<Constellation, Int>()
        var assigned = 0
        for (c in ORDER) {
            val n = kotlin.math.floor(count * (WEIGHTS[c] ?: 0.0)).toInt()
            counts[c] = n
            assigned += n
        }
        var remainder = count - assigned
        for (c in ORDER) {
            if (remainder <= 0) break
            counts[c] = (counts[c] ?: 0) + 1
            remainder--
        }
        return ORDER.map { it to (counts[it] ?: 0) }.filter { it.second > 0 }
    }

    /** 53-bit uniform in [0, 1) from the high bits of a mix. */
    private fun unit(x: Long): Double = (x ushr 11).toDouble() / (1L shl 53).toDouble()

    /** SplitMix64 finalizer: a stable, well-distributed 64-bit hash of one input. */
    private fun mix64(x0: Long): Long {
        var z = x0
        z = (z xor (z ushr 30)) * 0xBF58476D1CE4E5B9uL.toLong()
        z = (z xor (z ushr 27)) * 0x94D049BB133111EBuL.toLong()
        return z xor (z ushr 31)
    }
}
