package org.pacer.motion

/**
 * Firmware-compatibility decision model for the native global sensor injector.
 *
 * The native layer rewrites `ASensorEvent` at the system `SensorService` dispatch point
 * (see the port plan). The hard part is not the rewrite, it is *finding the right offsets*
 * on a vendor `libsensorservice.so`, whose layout changes per firmware. The competitor's
 * rule - which this models - is never to guess offsets from the OS version name, but to
 * match a descriptor against the **actual structure** of the loaded library: which
 * functions exist, which fields the event struct has, the UID plumbing, and a hash of the
 * loaded code span. If nothing matches, the native injector must safely stay off rather
 * than corrupt the sensor pipeline.
 *
 * This class is pure Kotlin (no ELF parsing). A native inspector produces a
 * [FirmwareSignature]; this decides whether a shipped/downloaded [CompatTemplate] applies.
 * The actual byte offsets stay in the template and are only trusted after a structural
 * match.
 */
class NativeSensorCompat {

    /**
     * What a native inspector observed about the loaded `libsensorservice.so`.
     *
     * [functions] are the resolved symbol names relevant to event dispatch (for example
     * "[SensorService::SensorEventConnection::sendEvents]"). [structFields] are the field
     * names detected in the ASensorEvent/queue layout. [codeHash] is a hash of the loaded
     * code span the offsets were derived from, used to detect silent drift on a same-structure
     * but re-compiled vendor build. [androidSdk] is a hint only and must never be the primary
     * key.
     */
    data class FirmwareSignature(
        val functions: Set<String>,
        val structFields: Set<String> = emptySet(),
        val codeHash: String? = null,
        val androidSdk: Int = 0,
    )

    /**
     * A shipped or downloaded description of how to hook one known firmware.
     *
     * [requiredFunctions] / [requiredStructFields] are the structural facts that must all be
     * present for the template to apply. [hookOffsets] maps a function name to the byte
     * offset to patch, trusted only after the structural match succeeds. [optionalSdkRange]
     * is documentation for humans - it is deliberately NOT used to select a template.
     */
    data class CompatTemplate(
        val id: String,
        val requiredFunctions: Set<String>,
        val requiredStructFields: Set<String> = emptySet(),
        val hookOffsets: Map<String, Long> = emptyMap(),
        val codeHash: String? = null,
        val optionalSdkRange: IntRange? = null,
    )

    enum class Verdict {
        /** A template structurally matches and its offsets may be used. */
        MATCH,

        /** No shipped/downloaded template describes this firmware: keep the injector off. */
        NO_TEMPLATE,

        /** A template's functions matched but a required struct field is missing: off. */
        STRUCT_MISMATCH,

        /** Structure matched but the loaded-code hash drifted: off (do not trust offsets). */
        HASH_MISMATCH,

        /** The signature carried no functions at all: nothing to match on: off. */
        NO_SIGNATURE,
    }

    /** [template] is non-null exactly when [verdict] is [Verdict.MATCH]. */
    data class Result(val verdict: Verdict, val template: CompatTemplate? = null, val reason: String = "")

    /**
     * Chooses the most specific template that structurally matches [signature].
     *
     * Matching order:
     *  1. no functions in the signature -> [Verdict.NO_SIGNATURE];
     *  2. every candidate must contain all of its [CompatTemplate.requiredFunctions];
     *  3. among those, all [CompatTemplate.requiredStructFields] must be present, else the
     *     candidate is recorded as a [Verdict.STRUCT_MISMATCH] but matching continues;
     *  4. the remaining, most specific (largest required set) template wins;
     *  5. if a [CompatTemplate] carries no expected hash it is always trusted; if the
     *     signature carries a codeHash and the template is hash-pinned with a different one,
     *     that template is rejected as [Verdict.HASH_MISMATCH] (not used, but not fatal to
     *     other candidates).
     *
     * A template with an empty [CompatTemplate.requiredFunctions] never matches implicitly -
     * it would defeat the "structure, not version" contract - so candidates require at least
     * one function.
     */
    fun match(signature: FirmwareSignature, templates: List<CompatTemplate>): Result {
        if (signature.functions.isEmpty()) {
            return Result(Verdict.NO_SIGNATURE, reason = "signature has no functions")
        }
        val functionMatches = templates.filter { t ->
            t.requiredFunctions.isNotEmpty() && signature.functions.containsAll(t.requiredFunctions)
        }
        if (functionMatches.isEmpty()) {
            return Result(Verdict.NO_TEMPLATE, reason = "no template's functions present")
        }
        var structOnlyFailure: CompatTemplate? = null
        var hashOnlyFailure: CompatTemplate? = null
        val usable = ArrayList<CompatTemplate>()
        for (t in functionMatches) {
            if (!signature.structFields.containsAll(t.requiredStructFields)) {
                structOnlyFailure = t
                continue
            }
            val expectedHash = t.codeHash
            if (expectedHash != null && signature.codeHash != null && expectedHash != signature.codeHash) {
                hashOnlyFailure = t
                continue
            }
            usable.add(t)
        }
        if (usable.isEmpty()) {
            return when {
                hashOnlyFailure != null ->
                    Result(Verdict.HASH_MISMATCH, reason = "code hash drift on ${hashOnlyFailure.id}")
                structOnlyFailure != null ->
                    Result(Verdict.STRUCT_MISMATCH, reason = "missing struct field for ${structOnlyFailure.id}")
                else -> Result(Verdict.NO_TEMPLATE, reason = "no usable template")
            }
        }
        // Most specific = the one asserting the most structural facts.
        val best = usable.maxByOrNull { it.requiredFunctions.size + it.requiredStructFields.size }!!
        return Result(Verdict.MATCH, template = best, reason = "matched ${best.id}")
    }
}
