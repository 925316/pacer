package org.pacer.motion

import kotlin.math.sqrt
import kotlin.random.Random

/**
 * Stateful cadence model for the fix stream.
 *
 * WHY. [StrideLinker.cadenceForSpeed] is a stateless helper: it can only add per-sample
 * white noise, and it used to clamp every low speed up to [StrideLinker.MIN_CADENCE_SPM],
 * so 0.05..1.05 m/s read as a flat 100 SPM plateau and the noise jumped +/-5 SPM every
 * second. Real cadence is a highly autocorrelated quantity: it drifts over seconds as the
 * runner settles and over minutes as they tire, and adjacent samples differ by only a
 * step or so.
 *
 * THE MODEL. The reported cadence is the physical value `speed / stride(speed) * 60`
 * plus an Ornstein-Uhlenbeck wobble. The OU term has a slow correlation time, so the
 * series is smooth rather than white, and it is bounded to a few SPM so it never invents
 * a turnover the speed cannot support. Because the wobble lives on top of the physical
 * base, a slow shuffle reports ~50-60 SPM (below the old floor) instead of 100, and the
 * value rises continuously with speed.
 *
 * ONE SOURCE FOR STEPS AND CADENCE. The same `next()` produces the cadence field and the
 * per-second cadence that [RouteSimulator] integrates into `cumulativeSteps`, so `steps`
 * and `cadence` inside one fix describe the same motion - the old model reported a clamped
 * cadence while accumulating steps from an unclamped stride, so `steps / cadence` did not
 * match.
 *
 * Pure Kotlin/JVM, seeded so the same run rebuilds the same cadence sequence.
 */
class CadenceModel(
    seed: Long,
    private val reversionPerSec: Double = 0.08,
    private val wobbleSpm: Double = 2.5,
) {
    private val rng = Random(seed)

    /** Current value of the mean-reverting cadence wobble, in SPM. */
    private var noise = 0.0

    /**
     * Instantaneous cadence for [speedMps] advanced by [dtSec] seconds. Zero speed yields
     * zero and relaxes the wobble, so a stop reads as a stop rather than a frozen step.
     */
    fun next(speedMps: Double, dtSec: Double): Double {
        if (speedMps <= 0.05) {
            noise = 0.0
            return 0.0
        }
        val base = StrideLinker.rawCadenceForSpeed(speedMps)
        // OU step: dx = -theta*x*dt + sigma*sqrt(dt)*N(0,1); sigma scaled by sqrt(2*theta)
        // so the stationary standard deviation is [wobbleSpm] regardless of the rate.
        val sigma = wobbleSpm * sqrt(2.0 * reversionPerSec)
        noise += -reversionPerSec * noise * dtSec + sigma * sqrt(dtSec) * rng.nextGaussian()
        noise = noise.coerceIn(-3.0 * wobbleSpm, 3.0 * wobbleSpm)
        var cadence = base + noise
        // Once the physical base is already inside the human band, keep the reported value
        // inside it: ConsistencyChecker flags a moving sample outside [MIN, MAX], and the
        // wobble must not push a legitimate 105 SPM reading under 100. Below the floor the
        // continuous low-speed value is kept as-is - that is the whole point of this model.
        if (base >= StrideLinker.MIN_CADENCE_SPM) {
            cadence = cadence.coerceAtLeast(StrideLinker.MIN_CADENCE_SPM)
        }
        return cadence.coerceIn(0.0, StrideLinker.MAX_CADENCE_SPM)
    }

    private fun Random.nextGaussian(): Double {
        var u: Double
        var v: Double
        do {
            u = nextDouble()
            v = nextDouble()
        } while (u <= Double.MIN_VALUE)
        return sqrt(-2.0 * kotlin.math.ln(u)) * kotlin.math.cos(2.0 * kotlin.math.PI * v)
    }
}
