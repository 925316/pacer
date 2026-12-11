package org.pacer.motion

import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt
import kotlin.random.Random

/**
 * One sampled point of a speed curve.
 *
 * @param tSec elapsed seconds since run start
 * @param speedMps instantaneous speed, always >= 0
 * @param phase motion phase active at this sample
 * @param distanceMeters cumulative distance up to this sample
 */
data class SpeedSample(
    val tSec: Double,
    val speedMps: Double,
    val phase: MotionPhase,
    val distanceMeters: Double,
)

/**
 * Generates a humanized speed curve for a fixed-distance run.
 *
 * Original Pacer design (not ported from any repo):
 * - ACQUIRE ramp: smooth S-curve 0 -> base over [MotionConfig.acquireDurationSec]
 * - CRUISE: Ornstein-Uhlenbeck noise around a slowly fatiguing base, where the base
 *   comes from [MotionConfig.plan] when an interval session is configured and from
 *   [MotionConfig.baseSpeedMps] otherwise. A prescribed pace curve supplies the base
 *   too, but fatigue and pauses are suspended for it; see [prescribedPace].
 * - PAUSE: exponential inter-arrival, uniform duration, DECEL ramp in/out
 * - distance is integrated with the trapezoidal rule so steps stay consistent
 *
 * Owns its own [Random] instance so two runs with different seeds diverge.
 */
class SpeedProfile(
    private val config: MotionConfig,
    seed: Long = Random.nextLong(),
) {
    private val rng = Random(seed)

    /** The run's seed, kept so the free-run realism streams can be salted from it. */
    private val seedValue: Long = seed

    /** Current value of the mean-reverting cruise-noise process. */
    private var noise = 0.0

    /**
     * A second, much slower mean-reverting process riding on top of [noise].
     *
     * [noise]'s wobble lives on a ~10 s scale (its correlation time is 1/rate), which is
     * the short-scale texture of a person's pace. Real speed also drifts on the scale of a
     * minute or two - a runner surges a little leaving a junction, eases on a rise, settles
     * again. On its own the fast term plus a monotone fatigue line was the "too smooth, all
     * second-order energy in one band" shape the audit flagged. This slow term (tens of
     * seconds of correlation time) is the smooth envelope that gives adjacent kilometres a
     * different average instead of the same one, and because it is mean-reverting it is not
     * a drift that would run the total time away. Only free runs get it; a prescribed pace
     * curve or a timed interval plan keeps exactly the speed it states.
     */
    private var slowNoise = 0.0

    /**
     * Own random stream for the free-run realism terms.
     *
     * Kept separate from [rng] so turning the free-run envelope on does not consume draws
     * from the cruise-noise stream: a paced run's or timed plan's noise sequence stays what
     * it was, and a free run stays a pure function of its seed either way.
     */
    private val realismRng = Random(seed xor REALISM_SEED_SALT)

    /** Episodes (short surge / short slowdown) for this run, built once per [generate]. */
    private var activeEpisodes: List<Episode> = emptyList()

    /**
     * A free run: neither a per-kilometre pace curve nor a timed interval plan is set, so
     * the speed is otherwise the flat [MotionConfig.baseSpeedMps] plus noise and fatigue.
     * The natural non-stationary layer (slow envelope, kilometre-to-kilometre variation,
     * short surge / walk-through episodes, non-linear fatigue) is applied ONLY here, so a
     * structured plan's own fast/slow blocks are never smeared by it.
     */
    private val freeRun: Boolean = config.pacePlan == null && config.plan == null

    /**
     * Whether this run is a session the user prescribed per kilometre.
     *
     * Such a curve already states the speed at every metre, fatigue included: the runner typed
     * the slower later kilometres himself, so applying [MotionConfig.fatiguePerKm] again
     * charges the same slowdown twice. Unrequested stops are excluded for the same reason, and
     * no control in the UI can switch them off. The acquire ramp and cruise noise stay: those
     * are facts about a runner, not about the syllabus.
     */
    private val prescribedPace: Boolean = config.pacePlan != null

    /**
     * @param speedCapAtDistance optional multiplier in (0, 1] for the cruise speed at a
     *   given travelled distance, used to brake into a turn. It is applied INSIDE the
     *   integration on purpose: scaling the speed afterwards would report a speed the
     *   track's own displacement does not show, which is the kind of internal
     *   disagreement an audit is supposed to find.
     */
    fun generate(
        distanceMeters: Double,
        dtSec: Double = 1.0,
        speedCapAtDistance: ((Double) -> Double)? = null,
    ): List<SpeedSample> {
        require(distanceMeters > 0) { "distanceMeters must be positive" }
        require(dtSec in 0.2..5.0) { "dtSec out of range" }

        val out = ArrayList<SpeedSample>(1024)
        var t = 0.0
        var dist = 0.0
        var phase = MotionPhase.ACQUIRE
        var phaseT = 0.0
        var pauseLeft = 0.0
        var decelFrom = 0.0
        var cruiseBase = config.baseSpeedMps
        var prevSpeed = 0.0
        // Defence in depth for the integration loop: SpeedPlan now rejects a plan
        // whose pass covers no ground, but a cap callback that holds the subject at
        // 0 m/s would still never advance. Give up after longer than the longest
        // legitimate stop rather than hang a target process.
        val stallLimitSec = config.maxPauseSec + config.acquireDurationSec +
            config.decelDurationSec + 30.0
        var stalledSec = 0.0
        var nextPauseAt = drawNextPauseAt()
        // Short surge / walk-through episodes for this run, drawn from the run seed. Empty
        // for paced or planned runs, so those keep their stated speed untouched.
        activeEpisodes = buildEpisodes(distanceMeters)

        out += SpeedSample(0.0, 0.0, MotionPhase.ACQUIRE, 0.0)

        while (dist < distanceMeters) {
            t += dtSec
            phaseT += dtSec
            val remaining = distanceMeters - dist
            // Leave room to stop: never plan to overshoot the finish.
            val stopSpeed = remaining / dtSec
            // Braking into a corner applies whenever the subject is accelerating, not only
            // while cruising: resuming after a pause into a turn is the same situation as
            // reaching it at speed, and leaving the ramp uncapped put full-speed samples on
            // the approach to every turn that followed a stop.
            val speedCap = speedCapAtDistance?.invoke(dist)?.coerceIn(0.0, 1.0) ?: 1.0
            // The free-run natural-speed layer: slow envelope x kilometre variation x
            // episode shape. 1.0 (and no random draws) for paced or timed-plan runs.
            val freeMod = freeRunModifier(dtSec, dist)

            val speed = when (phase) {
                MotionPhase.ACQUIRE -> {
                    val k = min(1.0, phaseT / config.acquireDurationSec)
                    val ramp = k * k * (3 - 2 * k) // smoothstep
                    val target = (targetSpeed(t, dist) * ramp * speedCap * freeMod).coerceAtLeast(0.0)
                    if (k >= 1.0) transition(MotionPhase.CRUISE).also { phase = it; phaseT = 0.0 }
                    min(target, stopSpeed)
                }
                MotionPhase.CRUISE -> {
                    cruiseBase = fatigued(targetSpeed(t, dist), dist)
                    val noisy = (cruiseBase * (1 + stepNoise(dtSec)) * speedCap * freeMod)
                        .coerceAtLeast(0.0)
                    if (t >= nextPauseAt) {
                        pauseLeft = config.minPauseSec +
                            rng.nextDouble() * (config.maxPauseSec - config.minPauseSec)
                        decelFrom = prevSpeed
                        transition(MotionPhase.DECEL).also { phase = it; phaseT = 0.0 }
                        min(prevSpeed, stopSpeed)
                    } else {
                        min(noisy, stopSpeed)
                    }
                }
                MotionPhase.DECEL -> {
                    val k = min(1.0, phaseT / config.decelDurationSec)
                    val target = decelFrom * (1 - k * k * (3 - 2 * k))
                    if (k >= 1.0) transition(MotionPhase.PAUSE).also { phase = it; phaseT = 0.0 }
                    min(max(target, 0.0), stopSpeed)
                }
                MotionPhase.PAUSE -> {
                    pauseLeft -= dtSec
                    if (pauseLeft <= 0) {
                        nextPauseAt = t + drawNextPauseAt()
                        transition(MotionPhase.ACQUIRE).also { phase = it; phaseT = 0.0 }
                        min(cruiseBase * 0.1, stopSpeed)
                    } else {
                        0.0
                    }
                }
                MotionPhase.IDLE -> 0.0
            }

            val moved = (prevSpeed + speed) * 0.5 * dtSec
            dist += moved
            if (dist > distanceMeters) dist = distanceMeters
            if (moved > 1e-9) stalledSec = 0.0 else stalledSec += dtSec
            prevSpeed = speed
            out += SpeedSample(t, speed, phase, dist)
            if (stalledSec > stallLimitSec) break
        }
        return out
    }

    private fun transition(to: MotionPhase): MotionPhase = to

    /**
     * The speed the session is aiming for, from whichever source is configured.
     *
     * A timed plan is read off the clock and a pace curve off the distance travelled, which
     * is why both arguments are here. [MotionConfig] forbids setting both, so this never has
     * to decide between two answers.
     */
    private fun targetSpeed(tSec: Double, distanceMeters: Double): Double = when {
        config.pacePlan != null -> config.pacePlan.speedAtDistance(distanceMeters)
        config.plan != null -> config.plan.speedAt(tSec)
        else -> config.baseSpeedMps
    }

    private fun fatigued(speedMps: Double, distanceMeters: Double): Double {
        if (prescribedPace) return speedMps
        // From FATIGUE_ONSET_KM, not from metre zero: the speed the user typed must be the
        // speed he actually runs at the start, and the fade has to come later.
        val fadedKm = (distanceMeters / 1000.0 - FATIGUE_ONSET_KM).coerceAtLeast(0.0)
        val factor = if (freeRun) {
            // Back-loaded fatigue for a free run: the slope at the onset is `fatiguePerKm`,
            // and it steepens smoothly towards `fatiguePerKm * (1 + FATIGUE_CURVE)` deeper
            // into the run. A single constant slope made every kilometre's split an
            // arithmetic step of the last; a person fades gently and then harder, so the
            // late kilometres lose more than the early ones at the same distance.
            val knee = fadedKm / (fadedKm + FATIGUE_KNEE_KM)
            1.0 - config.fatiguePerKm * fadedKm * (1.0 + FATIGUE_CURVE * knee)
        } else {
            // A timed interval plan keeps the plain, uniform slope it has always had: its
            // fast/slow blocks are the point of the session and must not be reshaped here.
            1.0 - config.fatiguePerKm * fadedKm
        }
        return (speedMps * factor).coerceAtLeast(speedMps * 0.5)
    }

    /**
     * The free-run natural-speed multiplier: slow envelope x kilometre variation x episode.
     *
     * Returns exactly 1.0, consuming no randomness, for a paced or timed-plan run, so those
     * sessions keep the speed they state. ON a free run it returns a value near 1.0 that
     * varies smoothly with time and distance (see [slowEnvelope], [kmSplitFactor],
     * [episodeFactor]).
     */
    private fun freeRunModifier(dtSec: Double, distanceMeters: Double): Double {
        if (!freeRun) return 1.0
        return slowEnvelope(dtSec) * kmSplitFactor(distanceMeters) * episodeFactor(distanceMeters)
    }

    /**
     * The slow half of the smooth speed envelope: a mean-reverting process with tens of
     * seconds of correlation time. Kept separate from [stepNoise] (the ~10 s texture) so the
     * speed series has structure on more than one scale instead of a single wobble band on
     * top of a monotone line. Zero-mean, so it moves the shape without moving the average.
     */
    private fun slowEnvelope(dtSec: Double): Double {
        val sigma = SLOW_WOBBLE_FRACTION * sqrt(2.0 * SLOW_REVERSION_PER_SEC)
        slowNoise += -SLOW_REVERSION_PER_SEC * slowNoise * dtSec +
            sigma * sqrt(dtSec) * realismRng.nextGaussian()
        slowNoise = slowNoise.coerceIn(-3.0 * SLOW_WOBBLE_FRACTION, 3.0 * SLOW_WOBBLE_FRACTION)
        return 1.0 + slowNoise
    }

    /**
     * Kilometre-to-kilometre speed variation.
     *
     * Each kilometre holds its own small, seed-drawn offset (in [-KM_SPLIT_AMPLITUDE,
     * +KM_SPLIT_AMPLITUDE]) and only eases from one kilometre's offset to the next across a
     * short blend just before each mark. The result is what a person's split list actually
     * looks like: adjacent kilometres differ by a little, in an order set by the seed (not a
     * perfectly arithmetic fade), and two builds of the same seed rebuild the same splits.
     * Because the change is confined to a ~100 m blend its slope - and hence the reported
     * acceleration - is negligible.
     */
    private fun kmSplitFactor(distanceMeters: Double): Double {
        val km = distanceMeters / 1000.0
        val index = floor(km).toLong()
        val frac = km - index
        val blend = KM_SPLIT_BLEND_FRACTION
        val v = if (frac >= 1.0 - blend) {
            val t = smoothstep((frac - (1.0 - blend)) / blend)
            val here = kmOffset(index)
            val next = kmOffset(index + 1)
            here + (next - here) * t
        } else {
            kmOffset(index)
        }
        return 1.0 + v
    }

    /** The seed-drawn speed offset held across kilometre [index]. */
    private fun kmOffset(index: Long): Double =
        KM_SPLIT_AMPLITUDE * ValueNoise1D.signed01(seedValue xor KM_SPLIT_SEED_SALT, index)

    /**
     * Short surge / walk-through episode multiplier at [distanceMeters].
     *
     * Episodes are sparse (at most one every 3-8 minutes, see [buildEpisodes]) and shaped
     * with a smoothstep edge at each end, so a slowdown to 40-60% for a crossing or a short
     * surge reads as a person changing effort rather than a step. Episode-free stretches
     * return 1.0.
     */
    private fun episodeFactor(distanceMeters: Double): Double {
        if (activeEpisodes.isEmpty()) return 1.0
        var factor = 1.0
        for (e in activeEpisodes) {
            val end = e.startMeters + e.lengthMeters
            if (distanceMeters < e.startMeters || distanceMeters > end) continue
            val local = ((distanceMeters - e.startMeters) / e.lengthMeters).coerceIn(0.0, 1.0)
            val ramp = when {
                local < EPISODE_EDGE_FRACTION -> smoothstep(local / EPISODE_EDGE_FRACTION)
                local > 1.0 - EPISODE_EDGE_FRACTION -> smoothstep((1.0 - local) / EPISODE_EDGE_FRACTION)
                else -> 1.0
            }
            factor *= 1.0 + (e.multiplier - 1.0) * ramp
        }
        return factor
    }

    /**
     * Draws this run's short episodes from its seed: sparse seconds-long surges and
     * slow-downs placed along the distance, at most one every [EPISODE_MIN_GAP_SEC]..
     * [EPISODE_MAX_GAP_SEC]. Empty for a short route or any paced / planned run, so a
     * structured plan never gets a random surge that its blocks did not ask for.
     */
    private fun buildEpisodes(distanceMeters: Double): List<Episode> {
        if (!freeRun || distanceMeters < EPISODE_MIN_ROUTE_METERS) return emptyList()
        val rng = Random(seedValue xor EPISODE_SEED_SALT)
        val base = config.baseSpeedMps
        val out = ArrayList<Episode>(8)
        var pos = EPISODE_FIRST_MIN_METERS +
            rng.nextDouble() * (EPISODE_FIRST_MAX_METERS - EPISODE_FIRST_MIN_METERS)
        while (pos < distanceMeters - EPISODE_TAIL_MARGIN_METERS) {
            val gapSec = EPISODE_MIN_GAP_SEC + rng.nextDouble() * (EPISODE_MAX_GAP_SEC - EPISODE_MIN_GAP_SEC)
            if (rng.nextDouble() < EPISODE_PROBABILITY) {
                val durSec = EPISODE_MIN_DUR_SEC +
                    rng.nextDouble() * (EPISODE_MAX_DUR_SEC - EPISODE_MIN_DUR_SEC)
                val lengthMeters = (durSec * base).coerceAtLeast(EPISODE_MIN_LENGTH_METERS)
                val isSurge = rng.nextDouble() < EPISODE_SURGE_SHARE
                val mult = if (isSurge) {
                    EPISODE_SURGE_MIN + rng.nextDouble() * (EPISODE_SURGE_MAX - EPISODE_SURGE_MIN)
                } else {
                    EPISODE_SLOWDOWN_MIN + rng.nextDouble() * (EPISODE_SLOWDOWN_MAX - EPISODE_SLOWDOWN_MIN)
                }
                out.add(Episode(pos, lengthMeters, mult))
                pos += lengthMeters + gapSec * base
            } else {
                pos += gapSec * base
            }
        }
        return out
    }

    private fun smoothstep(t: Double): Double {
        val k = t.coerceIn(0.0, 1.0)
        return k * k * (3.0 - 2.0 * k)
    }

    /** One short surge ([multiplier] > 1) or slow-down (< 1) along the distance. */
    private data class Episode(val startMeters: Double, val lengthMeters: Double, val multiplier: Double)

    private fun stepNoise(dtSec: Double): Double {
        // OU step: dx = -theta * x * dt + sigma * sqrt(dt) * N(0,1).
        // Sigma scaled so the stationary std ~= cruiseNoiseFraction.
        val sigma = config.cruiseNoiseFraction * kotlin.math.sqrt(2 * config.noiseMeanReversion)
        noise += -config.noiseMeanReversion * noise * dtSec +
            sigma * kotlin.math.sqrt(dtSec) * rng.nextGaussian()
        return noise.coerceIn(-0.5, 0.5)
    }

    private fun drawNextPauseAt(): Double {
        // Checked before the draw, so a prescribed run consumes no random numbers for pauses
        // and its noise sequence is identical to one with pauses switched off.
        if (prescribedPace) return Double.POSITIVE_INFINITY
        if (config.pausesPerMinute <= 0) return Double.POSITIVE_INFINITY
        val ratePerSec = config.pausesPerMinute / 60.0
        return -kotlin.math.ln(1 - rng.nextDouble()) / ratePerSec
    }

    private fun Random.nextGaussian(): Double {
        var u: Double
        var v: Double
        do {
            u = nextDouble()
            v = nextDouble()
        } while (u <= Double.MIN_VALUE)
        return kotlin.math.sqrt(-2.0 * kotlin.math.ln(u)) *
            kotlin.math.cos(2.0 * kotlin.math.PI * v)
    }

    companion object {
        /** Distance at which fatigue starts eating into the prescribed speed. */
        const val FATIGUE_ONSET_KM = 1.0

        // --- free-run non-linear fatigue -------------------------------------
        /** Extra slope fatigue gains at depth: from `fatiguePerKm` up to `*(1+this)`. */
        private const val FATIGUE_CURVE = 0.6
        /** kilometre scale over which that extra slope ramps in (the "knee"). */
        private const val FATIGUE_KNEE_KM = 2.0

        // --- free-run smooth envelope / km-split variation --------------------
        /** Mean-reversion rate of the slow envelope (1/s): correlation time ~40 s. */
        private const val SLOW_REVERSION_PER_SEC = 0.025
        /** Stationary std of the slow envelope (~3% of cruise speed). */
        private const val SLOW_WOBBLE_FRACTION = 0.03
        /** Fraction of a kilometre over which one km's offset eases into the next (~100 m). */
        private const val KM_SPLIT_BLEND_FRACTION = 0.10
        /** Amplitude of the per-kilometre variation (~3% of cruise speed). */
        private const val KM_SPLIT_AMPLITUDE = 0.03

        // --- free-run short surge / slowdown episodes -------------------------
        /** Fraction of an episode's length spent ramping in and out at each end. */
        private const val EPISODE_EDGE_FRACTION = 0.22
        private const val EPISODE_FIRST_MIN_METERS = 300.0
        private const val EPISODE_FIRST_MAX_METERS = 900.0
        /** Routes shorter than this get no episodes: a stop would dominate them. */
        private const val EPISODE_MIN_ROUTE_METERS = 800.0
        private const val EPISODE_TAIL_MARGIN_METERS = 80.0
        /** At most one episode per 3-8 minutes (the gap between episode starts). */
        private const val EPISODE_MIN_GAP_SEC = 210.0
        private const val EPISODE_MAX_GAP_SEC = 480.0
        /** Probability an eligible slot actually becomes an episode. */
        private const val EPISODE_PROBABILITY = 0.55
        /** Share of episodes that are a surge rather than a slowdown. */
        private const val EPISODE_SURGE_SHARE = 0.4
        private const val EPISODE_MIN_DUR_SEC = 8.0
        private const val EPISODE_MAX_DUR_SEC = 20.0
        /** Floor on an episode's length so a very slow base speed still spans a ramp. */
        private const val EPISODE_MIN_LENGTH_METERS = 10.0
        /** Slowdown to 40-60% for a crossing, or a short surge to 108-116%. */
        private const val EPISODE_SLOWDOWN_MIN = 0.4
        private const val EPISODE_SLOWDOWN_MAX = 0.6
        private const val EPISODE_SURGE_MIN = 1.08
        private const val EPISODE_SURGE_MAX = 1.16

        /** Salts so the free-run streams are distinct from the cruise-noise and each other. */
        private const val REALISM_SEED_SALT = 0x5245414C49534D5FL
        private const val KM_SPLIT_SEED_SALT = 0x4B4D53504C49545FL
        private const val EPISODE_SEED_SALT = 0x455049534F44455FL
    }
}
