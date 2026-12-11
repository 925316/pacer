package org.pacer.motion

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * The "human feel" of the speed curve, read the way a person or a server reads it off the
 * fix stream: kilometre splits that differ a little and in no fixed order, a speed that
 * drifts *smoothly* (not one independent draw per second), the occasional short surge or
 * walk-through, and totals that stay in a plausible band.
 *
 * These are the properties the audit flagged as the mechanical tells of a free run (item
 * 10 "second-order too smooth, no surge / walk break", item 9 "linear fatigue", item 8
 * "splits equal / monotone"). Every assertion uses fixed seeds so it is reproducible, and
 * the structured-plan semantics are pinned separately so a plan's blocks are never bled.
 */
class SpeedProfileRealismTest {

    private fun straightRun(
        distanceMeters: Double,
        seed: Long,
        config: MotionConfig = MotionConfig.run(),
    ): List<FixSample> {
        val route = RoutePath(
            listOf(GeoPoint(0.0, 0.0), GeoPoint(0.0, distanceMeters / GeoMath.METERS_PER_DEGREE_LAT)),
        )
        return RouteSimulator(route, config).simulate(dtSec = 1.0, seed = seed)
    }

    /** Mean speed within each whole kilometre, read off the fix stream's own distance. */
    private fun kmSplitSpeeds(fixes: List<FixSample>): List<Double> {
        val kms = (fixes.last().distanceMeters / 1000.0).toInt()
        val out = ArrayList<Double>(kms)
        for (k in 0 until kms) {
            val seg = fixes.filter {
                it.distanceMeters >= k * 1000.0 &&
                    it.distanceMeters < (k + 1) * 1000.0 &&
                    it.speedMps > 0.3
            }
            if (seg.isNotEmpty()) out.add(seg.map { it.speedMps }.average())
        }
        return out
    }

    private fun cv(values: List<Double>): Double {
        if (values.size < 2) return 0.0
        val m = values.average()
        if (m <= 0.0) return 0.0
        return sqrt(values.sumOf { (it - m) * (it - m) } / values.size) / m
    }

    private fun isStrictlyMonotone(values: List<Double>): Boolean {
        if (values.size < 2) return true
        val nonIncreasing = (1 until values.size).all { values[it] <= values[it - 1] + 1e-9 }
        val nonDecreasing = (1 until values.size).all { values[it] >= values[it - 1] - 1e-9 }
        return nonIncreasing || nonDecreasing
    }

    private fun acfAtLag1(values: List<Double>): Double {
        if (values.size < 2) return 0.0
        val m = values.average()
        var num = 0.0
        var den = 0.0
        for (i in values.indices) {
            val d = values[i] - m
            den += d * d
            if (i > 0) num += (values[i - 1] - m) * d
        }
        return if (den <= 0.0) 0.0 else num / den
    }

    /** Contiguous stretches (>= 4 s) of CRUISE between 10% and [fraction] of [base]. */
    private fun lowSpeedEpisodeCount(samples: List<SpeedSample>, base: Double, fraction: Double): Int {
        var count = 0
        var run = 0
        fun flush() {
            if (run >= 4) count++
            run = 0
        }
        for (s in samples) {
            val slow = s.phase == MotionPhase.CRUISE && s.speedMps > 0.1 && s.speedMps < fraction * base
            if (slow) run++ else flush()
        }
        flush()
        return count
    }

    // --- 4. kilometre splits are small, unequal, and not a mechanical arithmetic fade ---

    @Test
    fun `kilometre splits vary a little, are unequal, and are not rigidly monotone`() {
        // 3.5 km leaves three whole kilometres per run; twelve fixed seeds sample the shape.
        val seeds = (1L..12L).toList()
        val cvs = ArrayList<Double>(seeds.size)
        val patterns = ArrayList<List<Double>>(seeds.size)
        var nonMonotone = 0
        for (seed in seeds) {
            val splits = kmSplitSpeeds(straightRun(3500.0, seed))
            assertTrue("seed $seed gave fewer than two full kilometres: $splits", splits.size >= 2)
            // Not every kilometre identical.
            assertTrue(
                "seed $seed splits were all equal: $splits",
                splits.maxOrNull()!! - splits.minOrNull()!! > 0.01,
            )
            cvs.add(cv(splits))
            patterns.add(splits)
            if (!isStrictlyMonotone(splits)) nonMonotone++
        }
        // Typical kilometre-to-kilometre variation is a small few percent - a mouthful of
        // pace either way, not a plateau and not a perfectly straight fatigue fade.
        val medianCv = cvs.sorted()[cvs.size / 2]
        assertTrue("median km-split CV=$medianCv out of the 1-5% band", medianCv in 0.01..0.05)
        assertTrue(
            "too few seeds showed >=1% km variation: $cvs",
            cvs.count { it >= 0.01 } >= cvs.size / 2,
        )
        // A constant/slope base is monotone every time; the seeded per-kilometre offsets have
        // to break that in at least some runs, or the splits are still machine-made.
        assertTrue("every run was strictly monotone: $patterns", nonMonotone >= 1)
        // And the shape depends on the seed, not one fixed template.
        assertTrue("split patterns did not vary by seed", patterns.distinct().size > 1)
    }

    // --- 1. smooth drift, not per-sample white noise ---------------------------

    @Test
    fun `cruise speed drifts smoothly rather than as white noise`() {
        val fixes = straightRun(3000.0, seed = 7L, config = MotionConfig.run().copy(pausesPerMinute = 0.0))
        val series = fixes
            .filter { it.phase == MotionPhase.CRUISE && it.speedMps > 1.0 }
            .map { it.speedMps }
        assertTrue("not enough cruise samples to judge smoothness: ${series.size}", series.size > 100)

        // Adjacent seconds are strongly related: white noise would sit at ~0.
        val acf1 = acfAtLag1(series)
        assertTrue("speed lag-1 autocorrelation was $acf1 (looks white)", acf1 > 0.5)

        // And the curve really is smooth: the average second difference is tiny, so a sample
        // never jumps independently of its neighbours.
        var meanSecondDifference = 0.0
        for (i in 1 until series.size - 1) {
            meanSecondDifference += abs(series[i + 1] - 2 * series[i] + series[i - 1])
        }
        meanSecondDifference /= (series.size - 2)
        assertTrue(
            "second-difference energy too high for a smooth drift: $meanSecondDifference",
            meanSecondDifference < 0.3,
        )
    }

    // --- 2. a long run has at least one short low-speed episode ----------------

    @Test
    fun `a long free run has at least one short low-speed episode`() {
        // 5 km at 3 m/s (~28 min) is long enough for the sparse episode process to fire; the
        // slow-down dips to 40-60% of cruise, so a run well under 62% is a real episode and
        // not a noise wobble. Fixed seed keeps it deterministic.
        val samples = SpeedProfile(MotionConfig(baseSpeedMps = 3.0, pausesPerMinute = 0.0), seed = 1L)
            .generate(5000.0, dtSec = 1.0)
        val episodes = lowSpeedEpisodeCount(samples, base = 3.0, fraction = 0.62)
        assertTrue("seed 1 produced no low-speed episode in 5 km", episodes >= 1)
        // The episode is a dip, not a stop: the run itself is still a run.
        assertTrue("a 5 km free run should not crawl", samples.count { it.speedMps > 2.0 } > 0)
    }

    // --- 3. totals stay in a believable band ----------------------------------

    @Test
    fun `average speed and total time stay in the sane band`() {
        val base = 3.0
        val totals = (1L..10L).map { seed ->
            SpeedProfile(MotionConfig(baseSpeedMps = base, pausesPerMinute = 0.0), seed)
                .generate(3000.0, dtSec = 1.0).last().tSec
        }
        val meanTotal = totals.average()
        // 3 km at 3 m/s is 1000 s; fatigue and the odd short slow-down add a little, never a
        // lot. Episodes must not run the total time away.
        assertTrue("mean total $meanTotal out of band", meanTotal in 1000.0..1150.0)
        val meanSpeed = 3000.0 / meanTotal
        assertTrue("mean speed $meanSpeed out of band", meanSpeed in 2.6..3.0)
    }

    // --- seed reproducibility and physical bounds -----------------------------

    @Test
    fun `the free-run realism layer is a pure function of the seed`() {
        val a = straightRun(4000.0, 21L)
        val b = straightRun(4000.0, 21L)
        assertEquals("same seed produced a different track", a, b)
        assertTrue(
            "different seeds produced the same speed curve",
            straightRun(4000.0, 22L).map { it.speedMps } != a.map { it.speedMps },
        )
    }

    @Test
    fun `realism keeps speed under 8 and acceleration under 4`() {
        for (seed in 1L..8L) {
            val fixes = straightRun(5000.0, seed)
            val maxSpeed = fixes.maxOf { it.speedMps }
            assertTrue("seed $seed maxSpeed=$maxSpeed", maxSpeed < 8.0)
            var maxAccel = 0.0
            for (i in 1 until fixes.size) {
                val dt = fixes[i].tSec - fixes[i - 1].tSec
                if (dt > 1e-9) {
                    maxAccel = maxOf(maxAccel, abs(fixes[i].speedMps - fixes[i - 1].speedMps) / dt)
                }
            }
            assertTrue("seed $seed maxAccel=$maxAccel", maxAccel < 4.0)
        }
    }

    // --- structured plans must not be smeared by the realism layer ------------

    @Test
    fun `a structured interval plan keeps its fast and slow blocks`() {
        // The realism layer is switched off for a timed plan: the 4.5 m/s reps must not be
        // bled into a random surge, nor the 1.6 m/s recoveries lifted. Noise and fatigue are
        // disabled so the block speeds are exactly the plan and a leak would be obvious.
        val plan = SpeedPlan(
            listOf(SpeedPlan.Step(4.5, 60.0), SpeedPlan.Step(1.6, 60.0)),
            repeats = 0,
        )
        val config = MotionConfig(
            baseSpeedMps = 3.0,
            cruiseNoiseFraction = 0.0,
            fatiguePerKm = 0.0,
            pausesPerMinute = 0.0,
            plan = plan,
        )
        val samples = SpeedProfile(config, seed = 5L).generate(1200.0, dtSec = 1.0)
        val fast = samples.filter { it.tSec in 20.0..55.0 }.map { it.speedMps }
        val slow = samples.filter { it.tSec in 80.0..115.0 }.map { it.speedMps }
        assertTrue("fast block not held at 4.5: $fast", fast.isNotEmpty() && fast.all { it > 4.3 })
        assertTrue("slow block not held at 1.6: $slow", slow.isNotEmpty() && slow.all { it < 1.7 })
    }
}
