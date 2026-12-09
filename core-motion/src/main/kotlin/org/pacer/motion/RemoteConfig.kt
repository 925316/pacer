package org.pacer.motion

/**
 * Built-in model of the competitor's remote/cloud configuration, minus the cloud.
 *
 * The competitor ships a cloud config that flips simulation switches, sensor rates and the
 * GNSS first-frame grace window, and can be changed server-side per account/version. Pacer
 * has no backend, so this is the **offline equivalent**: a schema that a bundled default
 * file, an imported file, or a future optional sync can all produce, with the same
 * validation everywhere. Missing keys fall back to [defaults]; every number is clamped so a
 * malformed or hostile document can never drive the engine out of range.
 *
 * Pure Kotlin (uses [Json]); no Android dependency. The xposed/app layers map this onto
 * their runtime config when (and if) a config file is present.
 */
data class RemoteConfig(
    val schemaVersion: Int = 1,
    val enabled: Boolean = true,
    /** The tri-state intent: request spoofing of each environment channel. */
    val mockWifi: Boolean = true,
    val mockCell: Boolean = true,
    val mockBluetooth: Boolean = true,
    /** How long a location listener waits for satellite init before a degraded first fix. */
    val gnssFirstFrameDelayMillis: Long = StartupReadiness.DEFAULT_GRACE_MS,
    /** Target sensor sample rate the native/Java injector aims for, Hz. */
    val sensorRateHz: Int = 50,
    /** Uniform sensor noise amplitude (0 = clean synthetic signal). */
    val sensorNoise: Double = 0.0,
    val accuracyFloorMeters: Double = 1.5,
    val accuracyCeilingMeters: Double = 3.5,
    /** Optional local daily quota for a membership-free build; null = unlimited. */
    val freeDailyQuota: Int? = null,
) {

    /** Returns a copy with every field clamped to a safe range and cross-field invariants held. */
    fun sanitized(): RemoteConfig {
        val rate = sensorRateHz.coerceIn(MIN_SENSOR_HZ, MAX_SENSOR_HZ)
        val noise = sensorNoise.coerceIn(0.0, MAX_SENSOR_NOISE)
        val delay = gnssFirstFrameDelayMillis.coerceIn(0L, MAX_FRAME_DELAY_MS)
        val floor = accuracyFloorMeters.coerceIn(MIN_ACCURACY_M, MAX_ACCURACY_M)
        var ceiling = accuracyCeilingMeters.coerceIn(MIN_ACCURACY_M, MAX_ACCURACY_M)
        if (ceiling < floor) ceiling = floor
        val quota = freeDailyQuota?.coerceAtLeast(0)
        return copy(
            sensorRateHz = rate,
            sensorNoise = noise,
            gnssFirstFrameDelayMillis = delay,
            accuracyFloorMeters = floor,
            accuracyCeilingMeters = ceiling,
            freeDailyQuota = quota,
        )
    }

    /**
     * The concrete engine controls a run uses after the base app settings and this config are
     * merged. Kept as its own type so the merge is a pure, testable function rather than a
     * scatter of `if` in the hook layer.
     */
    data class Controls(
        val sensorRateHz: Int = 50,
        val sensorNoise: Double = 0.0,
        val gnssFirstFrameDelayMillis: Long = StartupReadiness.DEFAULT_GRACE_MS,
        val mockWifi: Boolean = true,
        val mockCell: Boolean = true,
        val mockBluetooth: Boolean = true,
        val accuracyMeters: Float = 5f,
    )

    /**
     * Overlays this config onto the app's [base] controls and returns the effective set.
     *
     * Rules (what the cloud config is allowed to change, minus the cloud):
     * - disabled config leaves [base] untouched (a bundled default that is off is a no-op);
     * - sensor rate / noise / first-frame grace come from the (sanitized) config;
     * - an environment channel can only be turned OFF by the config (logical AND with base),
     *   never silently switched on - the user's app setting is the ceiling;
     * - the reported accuracy is clamped into the config's floor/ceiling band.
     */
    fun applyTo(base: Controls): Controls {
        if (!enabled) return base
        val s = sanitized()
        val acc = base.accuracyMeters.toDouble()
            .coerceIn(s.accuracyFloorMeters, s.accuracyCeilingMeters).toFloat()
        return base.copy(
            sensorRateHz = s.sensorRateHz,
            sensorNoise = s.sensorNoise,
            gnssFirstFrameDelayMillis = s.gnssFirstFrameDelayMillis,
            mockWifi = base.mockWifi && s.mockWifi,
            mockCell = base.mockCell && s.mockCell,
            mockBluetooth = base.mockBluetooth && s.mockBluetooth,
            accuracyMeters = acc,
        )
    }

    companion object {
        const val MIN_SENSOR_HZ: Int = 1
        const val MAX_SENSOR_HZ: Int = 200
        const val MAX_SENSOR_NOISE: Double = 5.0
        const val MAX_FRAME_DELAY_MS: Long = 10_000L
        const val MIN_ACCURACY_M: Double = 0.5
        const val MAX_ACCURACY_M: Double = 50.0

        fun defaults(): RemoteConfig = RemoteConfig()

        /**
         * Parses [text] into a sanitized [RemoteConfig], or null when [text] is not a JSON
         * object. Missing keys keep their default; an unknown type for a known key keeps the
         * default for that key rather than failing the whole document.
         */
        fun fromJson(text: String): RemoteConfig? {
            val root = Json.parseOrNull(text) as? JsonValue.Obj ?: return null
            val e = root.entries
            return RemoteConfig(
                schemaVersion = e.long("schemaVersion")?.toInt() ?: 1,
                enabled = e.bool("enabled") ?: true,
                mockWifi = e.bool("mockWifi") ?: true,
                mockCell = e.bool("mockCell") ?: true,
                mockBluetooth = e.bool("mockBluetooth") ?: true,
                gnssFirstFrameDelayMillis = e.long("gnssFirstFrameDelayMillis")
                    ?: StartupReadiness.DEFAULT_GRACE_MS,
                sensorRateHz = e.long("sensorRateHz")?.toInt() ?: 50,
                sensorNoise = e.double("sensorNoise") ?: 0.0,
                accuracyFloorMeters = e.double("accuracyFloorMeters") ?: 1.5,
                accuracyCeilingMeters = e.double("accuracyCeilingMeters") ?: 3.5,
                freeDailyQuota = e.long("freeDailyQuota")?.toInt(),
            ).sanitized()
        }

        /** [fromJson] but falls back to [fallback] (default [defaults]) instead of null. */
        fun fromJsonOr(text: String, fallback: RemoteConfig = defaults()): RemoteConfig =
            fromJson(text) ?: fallback

        private fun Map<String, JsonValue>.bool(key: String): Boolean? =
            (this[key] as? JsonValue.Bool)?.value

        private fun Map<String, JsonValue>.long(key: String): Long? =
            (this[key] as? JsonValue.Num)?.value?.toLong()

        private fun Map<String, JsonValue>.double(key: String): Double? =
            (this[key] as? JsonValue.Num)?.value
    }
}
