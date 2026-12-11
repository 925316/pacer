package org.pacer.motion

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tanh
import kotlin.random.Random

/**
 * The human lateral offset: a replacement for the single-tone [SerpentineDeviation] that keeps a
 * directional swing but stops it reading as a metronome on long straight stretches.
 *
 * WHY. `SerpentineDeviation` gives `A(s)*sin(2*pi*s/lambda)` with lambda ~30 m. That is exactly
 * periodic: its autocorrelation rebounds to ~1 every 30 m, its spectrum is one spike, and its
 * zero-crossing gaps are almost constant. The design (`human-jitter-model.md`, scheme C) replaces
 * the single tone with a sum of five tones whose frequencies stand in no simple ratio, adds a slow
 * 1/f drift and slow amplitude modulation, and injects two geometric, event-like corrections -
 * sparse low bumps on long straights, and a slight inside cut at turns. The fine OU walk stays in
 * [PositionJitter]; this class is the macro "shape" only.
 *
 * THE MODEL. With `s` = arc length along the smoothed centreline (metres) and `d` the signed
 * offset to the right of travel (metres):
 *
 *     d_raw(s) = D_slow(s)                                        # slow 1/f drift, ~+/-0.30 m
 *              + sum_i A_i * m_i(s) * sin(2*pi*s/lambda_i + phi_i) # 5 incommensurate tones
 *              + sum_bump a * sin^2(pi*(s-s0)/w)                   # sparse straight-run bumps
 *              + sum_corner sigma*g(theta)*W((s-s_c)/tau) + overshoot
 *     d(s)     = DMAX * tanh(d_raw(s) / DMAX)                      # soft clamp, |d| < 0.95 m
 *
 * Every term is C1 in `s`: the tones are sine, `D_slow`/`m_i` use smoothstep value noise, the bump
 * is `sin^2` (value and slope vanish at its ends), and the corner window `W` is a raised cosine.
 * The final tanh is smooth and, being slope <= 1, can only shrink path-length growth, never add it.
 *
 * WHY DISTANCE, NOT VERTEX. Everything is evaluated at arc length; the geometry (`RouteShape`) is
 * built from a resampled centreline, so 100 points and 300 points marking one line produce the
 * identical wiggle. `deviationAt` is a pure function of `s` (all randomness is drawn once in the
 * constructor or read straight out of a hash), so the same seed rebuilds the same curve on any
 * device - the app's live marker and the module must agree.
 *
 * Pure Kotlin/JVM: no Android, no state carried between calls, unit-testable.
 */
class HumanDeviation(
    seed: Long,
    private val shape: RouteShape? = null,
    private val centerlineScale: Double = 1.0,
) {
    private val tones: List<LateralTone>
    private val toneEnvSeeds: LongArray
    private val tonePhaseSeeds: LongArray
    private val driftSeed: Long = seed xor DRIFT_SALT
    private val bumpSeed: Long = seed xor BUMP_SALT
    private val overshootSeed: Long = seed xor OVERSHOOT_SALT

    private data class Bump(val s0: Double, val w: Double, val ampSigned: Double)

    private val bumps: List<Bump>
    private val corners: List<RouteCorner>

    /** Upper bound on the raw multi-tone amplitude (sum of tone amplitudes); diagnostics only. */
    val peakAmplitudeMeters: Double

    init {
        // --- incommensurate multi-tone skeleton (drawn once, fixed order) ------------------
        val rng = Random(seed xor TONE_SEED_SALT)
        val drawnTones = ArrayList<LateralTone>(NOMINAL_WAVELENGTHS.size)
        val envSeeds = LongArray(NOMINAL_WAVELENGTHS.size)
        val phaseSeeds = LongArray(NOMINAL_WAVELENGTHS.size)
        for (i in NOMINAL_WAVELENGTHS.indices) {
            val baseLambda = NOMINAL_WAVELENGTHS[i]
            // +/-8% per seed: makes every pairwise frequency ratio irrational (no short period),
            // while keeping the family recognisably "a lazy S near the nominal wavelengths".
            val lambda = baseLambda * (1.0 + WAVELENGTH_JITTER * (2.0 * rng.nextDouble() - 1.0))
            val baseAmp = NOMINAL_AMPLITUDES[i]
            val amp = baseAmp * (1.0 - AMPLITUDE_JITTER + 2.0 * AMPLITUDE_JITTER * rng.nextDouble())
            val phase = rng.nextDouble(0.0, TWO_PI)
            drawnTones += LateralTone(lambda, amp, phase)
            envSeeds[i] = (seed xor ENV_SEED_SALT) + i.toLong() * ENV_SEED_STEP
            phaseSeeds[i] = (seed xor PHASE_SEED_SALT) + i.toLong() * ENV_SEED_STEP
        }
        tones = drawnTones
        toneEnvSeeds = envSeeds
        tonePhaseSeeds = phaseSeeds
        peakAmplitudeMeters = tones.sumOf { it.amplitudeMeters }

        // --- sparse bumps on long straight runs -------------------------------------------
        val builtBumps = ArrayList<Bump>()
        if (shape != null && shape.totalLengthMeters > 0.0) {
            val runs = shape.straightRuns(STRAIGHT_RUN_MIN_METERS, STRAIGHT_MAX_CURVATURE_DEG_PER_M)
            var slotId = 0L
            for (run in runs) {
                val usable = run.lengthMeters - 2.0 * BUMP_MARGIN_METERS
                if (usable <= 2.0 * BUMP_MIN_LENGTH_METERS) continue
                val slots = ((usable / BUMP_SPACING_METERS).toInt()).coerceAtLeast(1)
                for (k in 0 until slots) {
                    val slotStart = run.startMeters + BUMP_MARGIN_METERS + k * BUMP_SPACING_METERS
                    val slotEnd = (slotStart + BUMP_SPACING_METERS)
                        .coerceAtMost(run.endMeters - BUMP_MARGIN_METERS)
                    val place = ValueNoise1D.hash01(bumpSeed, slotId * 4 + 0) < BUMP_PROBABILITY
                    if (place && slotEnd - slotStart > BUMP_MIN_LENGTH_METERS) {
                        val aMag = BUMP_MIN_AMPLITUDE +
                            (BUMP_MAX_AMPLITUDE - BUMP_MIN_AMPLITUDE) *
                            ValueNoise1D.hash01(bumpSeed, slotId * 4 + 1)
                        val w = (BUMP_MIN_LENGTH_METERS +
                            (BUMP_MAX_LENGTH_METERS - BUMP_MIN_LENGTH_METERS) *
                            ValueNoise1D.hash01(bumpSeed, slotId * 4 + 2))
                            .coerceAtMost(slotEnd - slotStart)
                        val sign = if (ValueNoise1D.hash01(bumpSeed, slotId * 4 + 3) < 0.5) -1.0 else 1.0
                        val s0Max = slotEnd - w
                        val s0 = slotStart + (s0Max - slotStart) * ValueNoise1D.hash01(bumpSeed, slotId * 4 + 4)
                        builtBumps += Bump(s0, w, sign * aMag)
                    }
                    slotId++
                }
            }
        }
        bumps = builtBumps

        // --- turn corners (inside cut + occasional overshoot) -----------------------------
        corners = shape?.corners(CORNER_MIN_TURN_DEG) ?: emptyList()
    }

    /** Maps a route arc length to the centreline arc length the whole model is defined on. */
    private fun mapDistance(sMeters: Double): Double {
        val center = sMeters * centerlineScale
        val max = shape?.totalLengthMeters ?: Double.MAX_VALUE
        return center.coerceIn(0.0, max)
    }

    /** Slow amplitude scale of tone [i] at [s], clamped to the configured band (~0.6..1.2). */
    private fun modulationAt(i: Int, s: Double): Double {
        val n = ValueNoise1D.fbm(toneEnvSeeds[i], s, ENV_CELL_METERS, ENV_OCTAVES)
        return (1.0 + ENV_BETA * n).coerceIn(ENV_MIN, ENV_MAX)
    }

    /** Slow overall lateral drift at [s] (metres). */
    private fun driftAt(s: Double): Double =
        DRIFT_AMPLITUDE * ValueNoise1D.fbm(driftSeed, s, DRIFT_CELL_METERS, DRIFT_OCTAVES)

    /** Sparse, smooth `sin^2` bumps on straight runs. */
    private fun bumpContribution(s: Double): Double {
        if (bumps.isEmpty()) return 0.0
        var sum = 0.0
        for (b in bumps) {
            if (s >= b.s0 && s <= b.s0 + b.w) {
                val t = (s - b.s0) / b.w
                val sn = sin(PI * t)
                sum += b.ampSigned * sn * sn
            }
        }
        return sum
    }

    /** Inside cut at turns, plus an occasional outward overshoot just past the apex. */
    private fun cornerContribution(s: Double): Double {
        if (corners.isEmpty()) return 0.0
        var sum = 0.0
        for (idx in corners.indices) {
            val c = corners[idx]
            val u = (s - c.sMeters) / CORNER_TAU_METERS
            if (abs(u) <= 1.0) {
                val w = 0.5 * (1.0 + cos(PI * u))
                val g = CORNER_CUT_MAX *
                    ((c.turnDeg - CORNER_MIN_TURN_DEG) / (90.0 - CORNER_MIN_TURN_DEG))
                        .coerceIn(0.0, 1.0)
                sum += c.sign * g * w
            }
            if (ValueNoise1D.hash01(overshootSeed, idx.toLong()) < OVERSHOOT_PROBABILITY) {
                val center = c.sMeters + CORNER_TAU_METERS * 1.5
                val u2 = (s - center) / CORNER_TAU_METERS
                if (abs(u2) <= 1.0) {
                    val w2 = 0.5 * (1.0 + cos(PI * u2))
                    val amp = OVERSHOOT_MIN + (OVERSHOOT_MAX - OVERSHOOT_MIN) *
                        ValueNoise1D.hash01(overshootSeed, idx.toLong() * 31 + 7)
                    sum += (-c.sign) * amp * w2
                }
            }
        }
        return sum
    }

    private fun rawAt(s: Double): Double {
        var d = driftAt(s)
        for (i in tones.indices) {
            val t = tones[i]
            val m = modulationAt(i, s)
            // Slow phase wander (FM): each tone's instantaneous wavelength drifts, which decoheres
            // the sum so no lag shows a coherent autocorrelation rebound at a fixed period, while
            // still reading as a lazy directional swing locally.
            val phaseWander = PHASE_MOD_DEPTH * ValueNoise1D.fbm(tonePhaseSeeds[i], s, PHASE_CELL_METERS, PHASE_OCTAVES)
            d += t.amplitudeMeters * m * sin(TWO_PI * s / t.wavelengthMeters + t.phaseRad + phaseWander)
        }
        d += bumpContribution(s)
        d += cornerContribution(s)
        return d
    }

    /** Signed lateral offset (metres, positive to the right of travel). Continuous, pure in s. */
    fun deviationAt(sMeters: Double): Double {
        val s = mapDistance(sMeters)
        return MAX_DEVIATION_METERS * tanh(rawAt(s) / MAX_DEVIATION_METERS)
    }

    /**
     * Local RMS amplitude of the multi-tone core (~0.43 m at the defaults). Exposed for
     * diagnostics/tests; it breathes with the slow modulation but is not needed by callers.
     */
    fun amplitudeAt(sMeters: Double): Double {
        val s = mapDistance(sMeters)
        var sumSq = 0.0
        for (i in tones.indices) {
            val a = tones[i].amplitudeMeters * modulationAt(i, s)
            sumSq += a * a
        }
        return sqrt(0.5 * sumSq)
    }

    companion object {
        private const val TWO_PI = 2.0 * PI

        // --- multi-tone skeleton ---------------------------------------------------------
        private val NOMINAL_WAVELENGTHS = doubleArrayOf(11.0, 17.0, 29.0, 47.0, 73.0)
        private val NOMINAL_AMPLITUDES = doubleArrayOf(0.10, 0.16, 0.30, 0.34, 0.36)
        private const val WAVELENGTH_JITTER = 0.08
        private const val AMPLITUDE_JITTER = 0.10

        // --- slow drift / modulation -----------------------------------------------------
        private const val DRIFT_AMPLITUDE = 0.30
        private const val DRIFT_CELL_METERS = 200.0
        private const val DRIFT_OCTAVES = 3
        private const val ENV_BETA = 0.35
        private const val ENV_CELL_METERS = 250.0
        private const val ENV_OCTAVES = 2
        private const val ENV_MIN = 0.6
        private const val ENV_MAX = 1.2
        // Slow phase wander per tone (radians): decoheres the tone sum so its spectrum is smeared
        // into a broad band instead of a set of discrete lines, without changing the tone count.
        private const val PHASE_MOD_DEPTH = 4.2
        private const val PHASE_CELL_METERS = 120.0
        private const val PHASE_OCTAVES = 2

        // --- straight-run bumps ----------------------------------------------------------
        private const val STRAIGHT_RUN_MIN_METERS = 70.0
        private const val STRAIGHT_MAX_CURVATURE_DEG_PER_M = 0.2
        private const val BUMP_PROBABILITY = 0.6
        private const val BUMP_SPACING_METERS = 150.0
        private const val BUMP_MARGIN_METERS = 25.0
        private const val BUMP_MIN_LENGTH_METERS = 20.0
        private const val BUMP_MAX_LENGTH_METERS = 60.0
        private const val BUMP_MIN_AMPLITUDE = 0.2
        private const val BUMP_MAX_AMPLITUDE = 0.6

        // --- corner cut ------------------------------------------------------------------
        private const val CORNER_MIN_TURN_DEG = 15.0
        private const val CORNER_CUT_MAX = 0.6
        private const val CORNER_TAU_METERS = 12.0
        private const val OVERSHOOT_PROBABILITY = 0.2
        private const val OVERSHOOT_MIN = 0.1
        private const val OVERSHOOT_MAX = 0.3

        // --- envelope --------------------------------------------------------------------
        private const val MAX_DEVIATION_METERS = 0.95

        // --- seed salts (each stream a pure function of the run seed) --------------------
        private const val TONE_SEED_SALT = 0x544F4E455F534545L
        private const val ENV_SEED_SALT = 0x454E565F53454544L
        private const val PHASE_SEED_SALT = 0x50484153455F5345L
        private const val ENV_SEED_STEP = 0x9E3779B97F4A7C15uL.toLong()
        private const val DRIFT_SALT = 0x44524946545F5345L
        private const val BUMP_SALT = 0x42554D505F534545L
        private const val OVERSHOOT_SALT = 0x4F5645525F534545L
    }
}
