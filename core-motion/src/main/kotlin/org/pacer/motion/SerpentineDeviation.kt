package org.pacer.motion

import kotlin.math.PI
import kotlin.math.min
import kotlin.math.sin
import kotlin.random.Random

/**
 * Directional serpentine (S-shaped) lateral deviation, keyed to distance along the route.
 *
 * WHY IT EXISTS. [PositionJitter] is an Ornstein-Uhlenbeck walk around a point: it scatters
 * a fix by a metre or so in every direction, but it has no memory of which way the subject
 * is heading. On a hand-drawn route whose vertices are many and close, that random walk is
 * invisible - the points are dense enough that the path already reads as a straight line,
 * and a symmetric wobble around that line just thickens it into a band. What a person
 * actually leaves on a straight stretch is not a band but a lazy S: a smooth swing to one
 * side, back through the centre, to the other, repeating every few tens of metres. The
 * swing is applied along the route's normal, which is exactly the structure the OU walk
 * cannot produce.
 *
 * THE MODEL. Given the cumulative arc length s (metres) at a point on the route, the signed
 * lateral offset (metres to the right of travel) is
 *
 *     d(s) = A(s) * sin(2*pi*s/lambda + phi) + B * sin(2*pi*s/lambda2 + phi2)
 *
 * where:
 *   - lambda, the primary wavelength, is drawn once from seed near 30 m (27..33): one full S
 *     per wavelength;
 *   - A(s), a slowly undulating envelope centred on the ~0.8 m primary swing, is itself a
 *     sine of a much longer wavelength (90..160 m), oscillating slowly between about 0.6 and
 *     1.0 m so the width breathes over tens of metres instead of hammering at one fixed size
 *     (well inside the 0.2..1.0 m the design allows);
 *   - B/lambda2 are a small secondary harmonic (~0.15 m at ~9 m) that roughens the swing so
 *     it does not read as a single clean tone;
 *   - phi/phi2 and the envelope phase are drawn once from seed.
 *
 * Because d is a pure function of s, it is continuous and has no segment joints: two samples
 * at nearly the same distance get nearly the same offset. Because every parameter is drawn
 * from [seed], the same seed rebuilds the same curve on every device - the app's live marker
 * and the module have to agree.
 *
 * WHY DISTANCE, NOT VERTEX INDEX. s is arc length, not a point count. Five points and five
 * hundred points marking the same straight line have the same length, so [deviationAt]
 * returns the same swing sequence for both. A dense route is not "less bent" just because it
 * has more vertices; the amplitude is a property of the metres covered, not the taps.
 *
 * WHY THE AMPLITUDE IS CAPPED BY THE WAVELENGTH. Tilting the path sideways by d(s) makes it
 * longer: a sinusoid of amplitude A and wavenumber k = 2*pi/lambda grows a path by about
 * (A*k)^2 / 4, i.e. (pi*A/lambda)^2, in the small-slope limit. At 0.8 m over 30 m that is
 * (pi*0.8/30)^2 ~= 0.70%; the secondary adds ~0.27%, well under the ~2% budget here. The
 * [LENGTH_SLOPE_LIMIT] also bounds the peak amplitude for any narrower wavelength, so the
 * measured distance can never be inflated past a couple of percent even if the knobs are
 * retuned.
 *
 * Pure Kotlin/JVM mathematics: no Android, no state carried between calls, unit-testable.
 */
class SerpentineDeviation(
    seed: Long = Random.nextLong(),
    private val minWavelengthMeters: Double = DEFAULT_MIN_WAVELENGTH_METERS,
    private val maxWavelengthMeters: Double = DEFAULT_MAX_WAVELENGTH_METERS,
    private val envelopeCenterMeters: Double = DEFAULT_ENVELOPE_CENTER_METERS,
    private val envelopeHalfMeters: Double = DEFAULT_ENVELOPE_HALF_METERS,
    /** Amplitude of the small secondary harmonic (metres). */
    val secondaryAmplitudeMeters: Double = DEFAULT_SECONDARY_AMPLITUDE_METERS,
    /** Wavelength of the small secondary harmonic (metres). */
    val secondaryWavelengthMeters: Double = DEFAULT_SECONDARY_WAVELENGTH_METERS,
) {
    private val rng = Random(seed)

    /** Primary wavelength lambda (metres): one lateral S every this many metres. */
    val wavelengthMeters: Double

    /** Wavelength of the slow amplitude envelope (metres). */
    private val amplitudeWavelengthMeters: Double

    /** Phase phi of the primary lateral sine (radians). */
    private val primaryPhaseRad: Double

    /** Phase phi2 of the secondary harmonic (radians). */
    private val secondaryPhaseRad: Double

    /** Phase of the amplitude envelope (radians). */
    private val amplitudePhaseRad: Double

    /** The envelope's actual centre and half-swing after the amplitude cap is applied. */
    private val amplitudeCenterMeters: Double
    private val amplitudeHalfMeters: Double

    /**
     * Largest instantaneous primary amplitude this seed may reach (metres). Bounded above by
     * the requested envelope ceiling *and* by the wavelength-derived slope limit that keeps
     * the path-length growth inside [LENGTH_GAIN_LIMIT].
     */
    val peakAmplitudeMeters: Double

    init {
        require(minWavelengthMeters > 0.0) { "minWavelengthMeters must be positive" }
        require(maxWavelengthMeters >= minWavelengthMeters) { "wavelength range inverted" }
        require(secondaryWavelengthMeters > 0.0) { "secondaryWavelengthMeters must be positive" }
        require(secondaryAmplitudeMeters >= 0.0) { "secondaryAmplitudeMeters must be >= 0" }
        require(envelopeHalfMeters >= 0.0) { "envelopeHalfMeters must be >= 0" }

        wavelengthMeters = minWavelengthMeters +
            (maxWavelengthMeters - minWavelengthMeters) * rng.nextDouble()
        amplitudeWavelengthMeters = AMPLITUDE_WAVELENGTH_MIN +
            (AMPLITUDE_WAVELENGTH_MAX - AMPLITUDE_WAVELENGTH_MIN) * rng.nextDouble()
        primaryPhaseRad = rng.nextDouble(0.0, TWO_PI)
        secondaryPhaseRad = rng.nextDouble(0.0, TWO_PI)
        amplitudePhaseRad = rng.nextDouble(0.0, TWO_PI)

        // Cap the primary amplitude so the small-angle growth (pi*A/lambda)^2 cannot push the
        // measured length past LENGTH_GAIN_LIMIT, even if a caller narrows the wavelength.
        val slopeLimitedPeak = LENGTH_SLOPE_LIMIT * wavelengthMeters / TWO_PI
        val requestedPeak = envelopeCenterMeters + envelopeHalfMeters
        val cappedPeak = min(requestedPeak, min(slopeLimitedPeak, MAX_AMPLITUDE_METERS))
            .coerceAtLeast(0.0)
        peakAmplitudeMeters = cappedPeak
        // Preserve the requested undulation depth where the cap allows it, without letting
        // the envelope dip below 0 (a negative amplitude would just flip the phase).
        val actualHalf = min(envelopeHalfMeters, cappedPeak)
        amplitudeHalfMeters = actualHalf
        amplitudeCenterMeters = (cappedPeak - actualHalf).coerceAtLeast(0.0)
    }

    /**
     * Slowly undulating primary amplitude envelope at arc length [sMeters], in
     * `amplitudeCenter ± amplitudeHalf` (roughly 0.6..1.0 m for the defaults). Continuous.
     */
    fun amplitudeAt(sMeters: Double): Double =
        amplitudeCenterMeters + amplitudeHalfMeters *
            sin(TWO_PI * sMeters / amplitudeWavelengthMeters + amplitudePhaseRad)

    /**
     * Signed lateral offset (metres, positive to the right of the direction of travel) at
     * arc length [sMeters] from the route centreline. Continuous and deterministic in s.
     */
    fun deviationAt(sMeters: Double): Double {
        val primary = amplitudeAt(sMeters) * sin(TWO_PI * sMeters / wavelengthMeters + primaryPhaseRad)
        val secondary = secondaryAmplitudeMeters *
            sin(TWO_PI * sMeters / secondaryWavelengthMeters + secondaryPhaseRad)
        return primary + secondary
    }

    companion object {
        /** Shortest primary wavelength: near 30 m, a little tighter. */
        const val DEFAULT_MIN_WAVELENGTH_METERS = 27.0

        /** Longest primary wavelength: near 30 m, a little lazier. */
        const val DEFAULT_MAX_WAVELENGTH_METERS = 33.0

        /** Target primary swing amplitude (metres); peak-to-peak ~1.6 m. */
        const val DEFAULT_ENVELOPE_CENTER_METERS = 0.8

        /** How far the envelope swings about its centre (metres); keeps it in 0.6..1.0 m. */
        const val DEFAULT_ENVELOPE_HALF_METERS = 0.2

        /** Small second harmonic that roughens the primary swing (metres). */
        const val DEFAULT_SECONDARY_AMPLITUDE_METERS = 0.15

        /** Wavelength of the small second harmonic (metres). */
        const val DEFAULT_SECONDARY_WAVELENGTH_METERS = 9.0

        /** Envelope wavelength band (metres): the width breathes over tens of metres. */
        const val AMPLITUDE_WAVELENGTH_MIN = 90.0
        const val AMPLITUDE_WAVELENGTH_MAX = 160.0

        /** Hard ceiling on the primary amplitude, matching the stated 0.2..1.0 m band. */
        const val MAX_AMPLITUDE_METERS = 1.0

        /**
         * Ceiling on A * 2*pi/lambda. With (A*k)^2/4 as the length growth, 0.26 keeps the
         * worst case near 1.7%, leaving margin under the ~2% budget at every wavelength.
         */
        const val LENGTH_SLOPE_LIMIT = 0.26

        /** Fractional path-length growth the slope limit targets. */
        const val LENGTH_GAIN_LIMIT = 0.02

        private const val TWO_PI = 2.0 * PI

        /**
         * Smooths and arc-length-parameterizes a hand-marked polyline before it is used to
         * find the serpentine's lateral axis.
         *
         * A route tapped out by a person comes back with vertices every few centimetres and a
         * few centimetres of lateral noise between them. The raw per-segment bearing then
         * flips from vertex to vertex, and offsetting along that jittering normal turns the
         * intended smooth S into a sawtooth. Douglas-Peucker removes the sub-[epsilonMeters]
         * zig-zag, then the survivor is resampled to uniform [spacingMeters] spacing so the
         * geometry is indexed by distance. Endpoints are always preserved.
         *
         * Returns [points] unchanged when there is nothing to smooth, and never fewer than
         * two points for a valid input of two or more.
         */
        fun smoothCenterline(
            points: List<GeoPoint>,
            epsilonMeters: Double = 0.5,
            spacingMeters: Double = 1.0,
        ): List<GeoPoint> {
            require(spacingMeters > 0.0) { "spacingMeters must be positive" }
            if (points.size < 2) return points.toList()
            val simplified = PolylineSimplify.simplify(points, epsilonMeters)
            val resampled = RouteResampler.resample(simplified, spacingMeters)
            return if (resampled.size >= 2) resampled else points.toList()
        }
    }
}
