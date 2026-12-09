package org.pacer.motion

/**
 * The mutable step list a plan is edited through.
 *
 * [SpeedPlan] is the immutable, validated form the engine reads; `parse`/`format` expose it
 * as `3.0@180;1.4@60#5`. That is the right storage form and the wrong input form, so this
 * holds the same information as separate fields and converts at the boundary.
 *
 * It accepts an incomplete plan on purpose - a half-typed step, no steps at all. [toPlan]
 * answers null until the draft would pass [SpeedPlan]'s own rules.
 */
class PlanDraft(
    steps: List<SpeedPlan.Step> = listOf(DEFAULT_STEP),
    repeats: Int = 1,
) {

    val steps: MutableList<SpeedPlan.Step> = ArrayList(steps)

    /** Passes through the steps; 0 means repeat forever. */
    var repeats: Int = repeats.coerceAtLeast(0)
        set(value) {
            field = value.coerceIn(0, MAX_REPEATS)
        }

    fun add(index: Int = steps.size) {
        val template = steps.lastOrNull() ?: DEFAULT_STEP
        steps.add(index.coerceIn(0, steps.size), template)
    }

    fun remove(index: Int) {
        if (index in steps.indices) steps.removeAt(index)
    }

    /** Moves a step one place earlier or later; false at the ends. */
    fun move(index: Int, delta: Int): Boolean {
        val target = index + delta
        if (index !in steps.indices || target !in steps.indices) return false
        val step = steps.removeAt(index)
        steps.add(target, step)
        return true
    }

    fun setSpeed(index: Int, speedMps: Double) {
        if (index !in steps.indices) return
        steps[index] = steps[index].copy(speedMps = speedMps.coerceIn(0.0, MAX_SPEED_MPS))
    }

    fun setDuration(index: Int, seconds: Double) {
        if (index !in steps.indices) return
        steps[index] = steps[index].copy(durationSec = seconds.coerceIn(MIN_DURATION_SEC, MAX_DURATION_SEC))
    }

    /** The validated plan, or null while the draft would not run. */
    fun toPlan(): SpeedPlan? = try {
        SpeedPlan(steps.toList(), repeats)
    } catch (_: IllegalArgumentException) {
        null
    }

    /**
     * The storage form, or empty when the draft would not run.
     *
     * Empty rather than the last valid text: `PlanEditor` sends this straight to the config
     * channel, so an invalid draft has to reach it as "no plan" instead of as the previous
     * (now stale) plan while the screen says the plan will not start.
     */
    fun toWireFormat(): String = toPlan()?.format() ?: ""

    /**
     * Loads [wire] into this draft.
     *
     * A blank or unreadable string leaves the draft untouched and returns false, so
     * opening the editor on a run with no plan does not silently create one.
     */
    fun load(wire: String): Boolean {
        val parsed = SpeedPlan.parse(wire) ?: return false
        steps.clear()
        steps.addAll(parsed.steps)
        repeats = parsed.repeats
        return true
    }

    /** One pass through the steps, in seconds. */
    val passSeconds: Double get() = steps.sumOf { it.durationSec }

    /** One pass through the steps, in metres. */
    val passMeters: Double get() = steps.sumOf { it.speedMps * it.durationSec }

    /** Planned seconds, or null when the plan repeats forever. */
    val totalSeconds: Double? get() = if (repeats > 0) passSeconds * repeats else null

    /** Planned metres, or null when the plan repeats forever. */
    val totalMeters: Double? get() = if (repeats > 0) passMeters * repeats else null

    companion object {
        val DEFAULT_STEP = SpeedPlan.Step(speedMps = 3.0, durationSec = 180.0)

        const val MAX_REPEATS = 999
        const val MIN_DURATION_SEC = 1.0
        const val MAX_DURATION_SEC = 36_000.0
        const val MAX_SPEED_MPS = 30.0

        /**
         * Short warm-up, settle, a long steady middle, then a gentle fade: roughly three
         * kilometres at a 6:10/km average - a campus jog rather than a race.
         *
         * The numbers are the *intended* shape on their own (2.0 then 2.5 up to a 3.0 plateau,
         * easing back to 2.3 m/s). Note that the engine still applies [MotionConfig.fatiguePerKm]
         * on top of a timed plan, so the fade here is deliberately shallow: stacking a steep
         * hand-written fade onto the fatigue charge would slow the second half twice.
         */
        private val HUMAN_RUN = listOf(
            SpeedPlan.Step(2.0, 60.0),
            SpeedPlan.Step(2.5, 90.0),
            SpeedPlan.Step(3.0, 300.0),
            SpeedPlan.Step(2.9, 300.0),
            SpeedPlan.Step(2.6, 240.0),
            SpeedPlan.Step(2.3, 150.0),
        )

        /**
         * `3.0@180;1.4@60` repeated five times: the plan the documented syntax uses as its
         * example, offered as a button so it can be tried without typing it.
         */
        private val OFFICIAL_EXAMPLE = listOf(
            SpeedPlan.Step(3.0, 180.0),
            SpeedPlan.Step(1.4, 60.0),
        )

        /**
         * Presets offered as buttons, so a plan can be built without typing at all.
         *
         * These describe shapes, not steady speeds: a flat pace is already chosen by the
         * speed radios above, so repeating it here would be two controls for one decision.
         *
         * [HUMAN_RUN] is the reason this list exists. It is what a person actually does over
         * a few kilometres - warm up, settle, then lose pace and keep going anyway - and a
         * flat speed with jitter added on top does not produce that. It is a hand-written
         * approximation of the fatigue curve, which the planner cannot yet model itself.
         */
        val PRESETS: List<Preset> = listOf(
            Preset("human", "Human run", HUMAN_RUN, repeats = 1),
            Preset("official", "Official", OFFICIAL_EXAMPLE, repeats = 5),
            Preset(
                "reps",
                "400m reps",
                listOf(SpeedPlan.Step(4.5, 90.0), SpeedPlan.Step(1.6, 120.0)),
                repeats = 8,
            ),
            Preset(
                "fartlek",
                "Fartlek",
                listOf(
                    SpeedPlan.Step(3.0, 240.0),
                    SpeedPlan.Step(5.0, 45.0),
                    SpeedPlan.Step(2.0, 120.0),
                ),
                repeats = 6,
            ),
            Preset(
                "negative",
                "Negative",
                listOf(
                    SpeedPlan.Step(3.0, 600.0),
                    SpeedPlan.Step(3.4, 600.0),
                    SpeedPlan.Step(3.8, 600.0),
                ),
                repeats = 1,
            ),
        )
    }

    /**
     * A named starting point for the editor.
     *
     * [id] is a stable key rather than the label: the button text is translated, so a
     * preset cannot be recognised by the words it happens to show. [name] is the fallback
     * when a translation is missing, which is what a preset added later would use.
     */
    data class Preset(
        val id: String,
        val name: String,
        val steps: List<SpeedPlan.Step>,
        val repeats: Int,
    ) {
        fun intoDraft(): PlanDraft = PlanDraft(steps, repeats)
    }
}
