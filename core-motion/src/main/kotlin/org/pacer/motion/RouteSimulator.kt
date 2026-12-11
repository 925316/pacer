package org.pacer.motion

import kotlin.math.cos
import kotlin.math.roundToLong
import kotlin.math.sin
import kotlin.random.Random

/**
 * Combines [RoutePath] geometry with [SpeedProfile] speed and [SignalRealism]
 * signal traits to produce an interleaved stream of simulated fixes along a
 * real-world route.
 *
 * One sample carries position, motion and signal context together so callers
 * (mock provider, sensor synthesis, UI preview) all consume the same data.
 */
data class FixSample(
    val tSec: Double,
    val point: GeoPoint,
    val speedMps: Double,
    val bearingDeg: Float,
    val distanceMeters: Double,
    val phase: MotionPhase,
    val accuracyMeters: Float,
    val altitudeMeters: Double,
    val satellites: Int,
    val signalDropout: Boolean,
    val cumulativeSteps: Long,
    val cadenceSpm: Double,
)

class RouteSimulator(
    private val route: RoutePath,
    private val config: MotionConfig,
    private val toggles: RealismToggles = RealismToggles(),
    private val steadyAccuracyMeters: Float = 5f,
) {
    /**
     * One run of the route, built entirely from [seed].
     *
     * The signal model is created here rather than injected so that it is seeded from the
     * same value as the speed curve. A random seed of its own would make two builds from
     * the same inputs differ in the reported accuracy, altitude, satellite count and
     * bearing - values the app's live marker and the module both derive. Passing the run's
     * seed through is what makes "same run, same samples" true for the whole fix rather
     * than only for its position.
     */
    fun simulate(
        dtSec: Double = 1.0,
        seed: Long = Random.nextLong(),
        targetProfile: TargetProfile? = null,
    ): List<FixSample> {
        // Both branches below advance a clock by dtSec. The moving branch reaches this via
        // SpeedProfile.generate's own require, but the stationary branch does not, and a
        // non-positive step there is `while (t <= 60) { ...; t += dtSec }` - an infinite loop.
        // Validate once at the shared entry so neither branch can hang a target process.
        require(dtSec in 0.2..5.0) { "dtSec out of range" }
        // A route whose points all coincide has no distance to cover, and the speed curve
        // refuses to generate one. That state is reachable - two taps on the same spot - and
        // it must produce a standing subject, not an exception on every sensor callback.
        if (route.totalLengthMeters <= 0.0) return maybeGuard(stationary(dtSec, seed), targetProfile)
        val run = Humanizer.simulate(
            config,
            route.totalLengthMeters,
            dtSec,
            seed,
            speedCapAtDistance = ::turnBraking,
        )
        val realism = SignalRealism(
            toggles = toggles,
            steadyAccuracyMeters = steadyAccuracyMeters,
            seed = seed xor SKY_SEED_SALT,
        )
        // A separate stream for the same reason the sky and the cadence have one: a run
        // rebuilt from its seed must produce the same track, and the app's live marker
        // rebuilds this very run to show where the module says the subject is.
        val positionJitter = if (toggles.positionNoise) {
            PositionJitter(seed = seed xor POSITION_SEED_SALT)
        } else {
            null
        }
        // A hand-marked route can carry hundreds of near-collinear vertices, and the raw
        // per-segment bearing flips from one to the next. Smooth (Douglas-Peucker) and resample
        // to a uniform arc-length centreline once, then read the travel direction off that, so
        // the lateral axis is a smooth function of distance rather than of the vertex count. The
        // base point still comes from the exact route below; only the normal used to tilt it does.
        // Built before the human model because its straight runs and turns are read off it.
        val centerline = if (toggles.positionNoise) smoothedCenterline() else null
        val centerlineScale = if (centerline != null && route.totalLengthMeters > 0.0) {
            centerline.totalLengthMeters / route.totalLengthMeters
        } else {
            1.0
        }
        // The human lateral model is the directional part of the same "off the line" band:
        // PositionJitter above stays the fine symmetric OU noise, while this swings the reported
        // point to one side and back - a lazy, *irregular* S (incommensurate multi-tone + slow
        // drift) rather than the old single fixed 30 m tone, plus sparse bumps on long straights
        // and a slight inside cut at turns. It rides the same switch, so turning position noise
        // off still gives the exact geometric line. It is built from the smoothed centreline so
        // its straight runs and turns share the travel normal's arc-length frame.
        val human = if (toggles.positionNoise) {
            HumanDeviation(
                seed = seed xor SERPENTINE_SEED_SALT,
                shape = centerline?.let { RouteShape.from(it) },
                centerlineScale = centerlineScale,
            )
        } else {
            null
        }
        // Cadence needs its own stream for the same reason the sky does: a jitter drawn
        // from the process-wide Random made two builds of one run differ in a field this
        // sample carries, so "the same run" was not the same fix.
        val cadenceModel = CadenceModel(seed xor STRIDE_SEED_SALT)
        // The geometric bearing is piecewise constant (a vertex is a step jump); smooth it
        // so the reported course sweeps through a corner over a few frames and carries a
        // degree of noise on a straight, the way a real receiver's course does.
        val bearingSmoother = BearingSmoother(seed xor BEARING_SEED_SALT)
        val out = ArrayList<FixSample>(run.samples.size)
        // The reported cadence and the step count come from this ONE accumulator: the
        // increment `cadence/60 * dt` is exactly what the cadence field claims, so
        // `steps` and `cadence` in a single fix can never disagree.
        var stepsAcc = 0.0
        for (i in run.samples.indices) {
            val s = run.samples[i]
            val (p, brg) = route.pointAt(s.distanceMeters)
            val fx = realism.next(s.tSec, s.speedMps, dtSec, brg)
            val cadence = cadenceModel.next(s.speedMps, dtSec)
            if (i > 0) stepsAcc += cadence / 60.0 * dtSec
            val cumSteps = stepsAcc.roundToLong()
            val smoothBearing = bearingSmoother.next(fx.bearingDeg, s.speedMps, dtSec, s.tSec)
            // The walk widens only while this fix's claim is still above its settled value,
            // so a cold receiver does not draw its position on the line it just said it
            // could be 30 m away from. See PositionJitter.radiusForAccuracy.
            val jitterRadius = PositionJitter.radiusForAccuracy(fx.accuracyMeters, steadyAccuracyMeters)
            out += FixSample(
                tSec = s.tSec,
                // The noise rides on the reported point only. Distance, speed and steps stay
                // those of the geometry, so the run's own numbers still describe the route it
                // claims to have covered; the bearing is the smoothed course (BearingSmoother).
                point = if (positionJitter != null) {
                    val wander = positionJitter.next(dtSec, jitterRadius)
                    val lateral = human?.deviationAt(s.distanceMeters) ?: 0.0
                    // The travel direction comes from the smoothed centreline so a dense,
                    // slightly noisy polyline does not tilt the S along a jittering normal.
                    val travelBearing = centerline
                        ?.pointAt((s.distanceMeters * centerlineScale).coerceIn(0.0, centerline.totalLengthMeters))
                        ?.second ?: brg
                    val rad = Math.toRadians(travelBearing.toDouble())
                    // Right-of-travel normal is (cos, -sin) in east/north.
                    GeoMath.offsetMeters(
                        p,
                        lateral * cos(rad) + wander.eastMeters,
                        -lateral * sin(rad) + wander.northMeters,
                    )
                } else {
                    p
                },
                speedMps = s.speedMps,
                bearingDeg = smoothBearing,
                distanceMeters = s.distanceMeters,
                phase = s.phase,
                accuracyMeters = fx.accuracyMeters,
                altitudeMeters = fx.altitudeMeters,
                satellites = fx.satellites,
                signalDropout = fx.dropout,
                cumulativeSteps = cumSteps,
                cadenceSpm = cadence,
            )
        }
        return maybeGuard(insertDwells(out, dtSec, seed), targetProfile)
    }

    /**
     * Inserts standing samples at every waypoint that carries a dwell time (§5-8).
     *
     * The subject pauses for `waitSec` at the waypoint and the clock keeps ticking, so the
     * moving samples after it are pushed later by the accumulated wait. Without this a route
     * that "waits at the gate" still flows straight through it - the coordinates would never
     * hold still, which is the whole point of a dwell.
     *
     * A standing fix is NOT a frozen one. A real phone at rest still wanders a metre or so
     * (multipath, ionosphere, a hand adjusting its grip), so each dwell sample carries an OU
     * position walk under [DWELL_JITTER_RADIUS], and the accuracy / altitude / satellite
     * fields keep evolving on a slow value-noise curve rather than being copied bit-for-bit
     * from the arriving sample - a coordinate sequence that repeats to the last bit is the
     * one thing no receiver produces. The dwell length itself gets a small per-seed jitter
     * (+/-10%) so the stop is not exactly the value the route carried.
     */
    private fun insertDwells(samples: List<FixSample>, dtSec: Double, seed: Long): List<FixSample> {
        if (route.totalWaitSeconds <= 0.0) return samples
        val waypoints = route.dwellPoints()
        if (waypoints.isEmpty()) return samples

        // One OU walk per build, reused across dwells: the offset is relative to each
        // waypoint's own base point, so carrying the state across stops is fine and keeps
        // the wander continuous rather than restarting from zero at every gate.
        val dwellJitter = if (toggles.positionNoise) {
            PositionJitter(
                radiusMeters = DWELL_JITTER_RADIUS,
                seed = seed xor DWELL_POS_SEED_SALT,
            )
        } else {
            null
        }
        val envSeed = seed xor DWELL_ENV_SEED_SALT
        val durationSeed = seed xor DWELL_DURATION_SEED_SALT

        val out = ArrayList<FixSample>(samples.size + 8)
        var outTime = samples.firstOrNull()?.tSec ?: 0.0
        var prevDistance = -1.0
        var wp = 0
        var dwellIndex = 0L
        for (s in samples) {
            // A waypoint reached at or before this sample, not already dwelled.
            while (wp < waypoints.size && waypoints[wp].first <= s.distanceMeters + 1e-6) {
                val (d, w) = waypoints[wp]
                if (d > prevDistance + 1e-6 && w > 1e-9) {
                    val factor = 1.0 + DWELL_DURATION_JITTER * (2.0 * ValueNoise1D.hash01(durationSeed, dwellIndex) - 1.0)
                    val dwellSec = (w * factor).coerceAtLeast(dtSec * 0.5)
                    val basePoint = route.pointAt(d).first
                    var emitted = 0.0
                    while (emitted + 1e-9 < dwellSec) {
                        val wander = dwellJitter?.next(dtSec, DWELL_JITTER_RADIUS)
                        val point = if (wander != null) {
                            GeoMath.offsetMeters(basePoint, wander.eastMeters, wander.northMeters)
                        } else {
                            basePoint
                        }
                        val accNoise = ValueNoise1D.fbm(envSeed, outTime, DWELL_ENV_CELL_SEC, DWELL_ENV_OCTAVES)
                        val altNoise = ValueNoise1D.fbm(envSeed + 1, outTime, DWELL_ENV_CELL_SEC, DWELL_ENV_OCTAVES)
                        val satNoise = ValueNoise1D.fbm(envSeed + 2, outTime, DWELL_SAT_CELL_SEC, DWELL_ENV_OCTAVES)
                        out += FixSample(
                            tSec = outTime,
                            point = point,
                            speedMps = 0.0,
                            bearingDeg = out.lastOrNull()?.bearingDeg ?: s.bearingDeg,
                            distanceMeters = d,
                            phase = MotionPhase.IDLE,
                            accuracyMeters = (s.accuracyMeters * (1.0 + DWELL_ACC_SWING * accNoise))
                                .toFloat().coerceAtLeast(0.5f),
                            altitudeMeters = s.altitudeMeters + DWELL_ALT_SWING * altNoise,
                            satellites = (s.satellites + Math.round(DWELL_SAT_SWING * satNoise).toInt())
                                .coerceAtLeast(1),
                            signalDropout = false,
                            cumulativeSteps = s.cumulativeSteps,
                            cadenceSpm = 0.0,
                        )
                        outTime += dtSec
                        emitted += dtSec
                    }
                    dwellIndex++
                }
                wp++
            }
            out += s.copy(tSec = outTime)
            outTime += dtSec
            prevDistance = s.distanceMeters
        }
        return out
    }

    /** Applies an optional per-target guard to the produced stream. */
    private fun maybeGuard(samples: List<FixSample>, profile: TargetProfile?): List<FixSample> =
        if (profile != null) TargetConstraints.apply(samples, profile) else samples

    /**
     * Arc-length-parameterized, smoothed copy of the route used only to pick the serpentine's
     * lateral axis. See [SerpentineDeviation.smoothCenterline]. Falls back to the original
     * geometry when smoothing would collapse a valid route to a single point.
     */
    private fun smoothedCenterline(): RoutePath {
        val smoothed = SerpentineDeviation.smoothCenterline(
            route.points,
            epsilonMeters = SMOOTH_EPSILON_METERS,
            spacingMeters = CENTERLINE_SPACING_METERS,
        )
        return if (smoothed.size >= 2) RoutePath(smoothed) else route
    }

    /**
     * A run that stays at the route's only point.
     *
     * Built directly rather than through the speed curve because that curve is defined on a
     * positive distance. The signal model still runs on the clock, so accuracy converges and
     * the satellite count still varies: a subject standing still is reporting a real fix,
     * not a broken one, and only its position is trivial.
     *
     * The list covers the warmup window and then ends; [MotionSamples.at] answers every
     * later moment with the last sample, which is exactly right for a stationary run.
     */
    private fun stationary(dtSec: Double, seed: Long): List<FixSample> {
        val point = route.pointAt(0.0).first
        val realism = SignalRealism(
            toggles = toggles,
            steadyAccuracyMeters = steadyAccuracyMeters,
            seed = seed xor SKY_SEED_SALT,
        )
        // A standing subject still reports a wandering fix. This is the only place a
        // zero-length route gets its position from, so without the walk every sample would
        // repeat the same double to the last bit - a receiver that never existed.
        val jitter = if (toggles.positionNoise) {
            PositionJitter(seed = seed xor POSITION_SEED_SALT)
        } else {
            null
        }
        val out = ArrayList<FixSample>(STATIONARY_SAMPLES)
        var t = 0.0
        while (t <= STATIONARY_SECONDS) {
            val fx = realism.next(t, 0.0, dtSec, 0f)
            // Same rule as the moving case: the walk is as wide as the fix claims it is.
            // A standing subject advertising 30 m of accuracy must not repeat the same
            // double to the last bit while saying it could be 30 m away.
            val wander = jitter?.next(
                dtSec,
                PositionJitter.radiusForAccuracy(fx.accuracyMeters, steadyAccuracyMeters),
            )
            out += FixSample(
                tSec = t,
                point = if (wander != null) {
                    GeoMath.offsetMeters(point, wander.eastMeters, wander.northMeters)
                } else {
                    point
                },
                speedMps = 0.0,
                bearingDeg = fx.bearingDeg,
                distanceMeters = 0.0,
                phase = MotionPhase.IDLE,
                accuracyMeters = fx.accuracyMeters,
                altitudeMeters = fx.altitudeMeters,
                satellites = fx.satellites,
                signalDropout = fx.dropout,
                cumulativeSteps = 0L,
                cadenceSpm = 0.0,
            )
            t += dtSec
        }
        return out
    }

    /**
     * Braking into the next turn: the heading change between the point here and the point
     * a short distance ahead gives the factor the speed curve is scaled by.
     *
     * A step rather than a ramp, deliberately: the cruise noise is wider than the step, so
     * a smoother approach would not be visible in the samples, and the look-ahead already
     * means braking begins before the corner rather than at it. This is what makes a route
     * run look like someone who has to slow for corners instead of a constant-speed line.
     */
    private fun turnBraking(distanceMeters: Double): Double {
        val ahead = (distanceMeters + TURN_LOOKAHEAD_METERS).coerceAtMost(route.totalLengthMeters)
        val change = TurnModel.headingChangeDegrees(
            route.pointAt(distanceMeters).second.toDouble(),
            route.pointAt(ahead).second.toDouble(),
        )
        return TurnModel.brakingFactor(change)
    }

    private companion object {
        /** How far ahead a corner starts slowing the subject down. */
        const val TURN_LOOKAHEAD_METERS = 20.0

        /**
         * Keeps the sky model's random stream from being the speed model's. A salt rather
         * than a second seed because both must stay a pure function of the run.
         */
        const val SKY_SEED_SALT = 0x534B595F53454544L

        /**
         * Same idea for the cadence jitter: drawing it from the process-wide Random would
         * make two builds of one run report a different cadence for the same second, and
         * the app's marker could not describe the fix the module was sending.
         */
        const val STRIDE_SEED_SALT = 0x5354524944455F4AL

        /**
         * Same idea for the position noise. Without a salt the walk would consume from the
         * same stream as something else and two builds of one run would diverge.
         */
        const val POSITION_SEED_SALT = 0x504F534954494F4EL

        /**
         * And for the serpentine, for the same reason: two builds of one run must produce the
         * same S. Distinct from [POSITION_SEED_SALT] so the swing and the OU walk are not one
         * stream with one seed doing two jobs.
         */
        const val SERPENTINE_SEED_SALT = 0x53455250454E5449L

        /** Salts for the bearing smoother and the dwell model, each its own stream. */
        const val BEARING_SEED_SALT = 0x42454152494E4753L
        const val DWELL_POS_SEED_SALT = 0x4457454C4C5F504FL
        const val DWELL_ENV_SEED_SALT = 0x4457454C4C5F4545L
        const val DWELL_DURATION_SEED_SALT = 0x4457454C4C5F4455L

        /** Cap of the dwell's standing-position OU walk (metres); a resting fix wanders ~1 m. */
        const val DWELL_JITTER_RADIUS = 0.8

        /** Per-seed fractional jitter on a dwell's length (so it is not exactly `waitSec`). */
        const val DWELL_DURATION_JITTER = 0.10

        /** Value-noise cell (seconds) / octaves for the evolving dwell signal fields. */
        const val DWELL_ENV_CELL_SEC = 5.0
        const val DWELL_SAT_CELL_SEC = 4.0
        const val DWELL_ENV_OCTAVES = 2

        /** Relative accuracy swing, altitude swing (m) and satellite swing (count) during a dwell. */
        const val DWELL_ACC_SWING = 0.12
        const val DWELL_ALT_SWING = 0.15
        const val DWELL_SAT_SWING = 2.0

        /** Douglas-Peucker tolerance (metres) for the serpentine's smoothed centreline. */
        const val SMOOTH_EPSILON_METERS = 0.5

        /** Uniform arc-length spacing (metres) for the serpentine's smoothed centreline. */
        const val CENTERLINE_SPACING_METERS = 1.0

        /** How long a stationary run's sample list covers; later moments reuse its last. */
        const val STATIONARY_SECONDS = 60.0

        const val STATIONARY_SAMPLES = 64
    }
}
