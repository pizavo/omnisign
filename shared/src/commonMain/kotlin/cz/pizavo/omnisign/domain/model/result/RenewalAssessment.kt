package cz.pizavo.omnisign.domain.model.result

import kotlin.time.Instant

/**
 * The outcome of assessing one document for archival renewal: what has to happen, why, and by when.
 *
 * The reason travels with the verdict because the caller cannot infer it. "Needs renewal" means
 * different work depending on what the document is missing — embedding revocation data, refreshing
 * it, sealing it, or re-timestamping — and a batch run has to log and report which of those it did.
 *
 * @property need What, if anything, the document calls for.
 * @property reason Why, when [need] is [RenewalNeed.NEEDED] or [RenewalNeed.UNRECOVERABLE]. `null`
 *   for the outcomes that call for nothing.
 * @property dueAt The deadline that drove the verdict: the instant by which the step has to happen
 *   while it still can. `null` when no deadline applies or none could be determined, and when the
 *   validation policy does not accept an algorithm at all ([algorithmRefused]) and so gives no date.
 * @property deadlineIsFinal Whether passing [dueAt] closes the window **for good**. Only the signing
 *   certificate's expiry does that, because revocation data for it need not be obtainable after that
 *   point and nothing brings it back. Every other deadline here is a horizon rather than a wall: a
 *   revocation response's `nextUpdate` lies in the past for any document that has been sitting for a
 *   while, and simply means newer data should be fetched. A caller deciding whether a failure is
 *   permanent must consult this and never infer it from [dueAt] being in the past.
 * @property algorithmRefused Whether the validation policy already refuses an algorithm or key size of
 *   a timestamp that calls for the renewal, because it does not accept it at all, which leaves [dueAt]
 *   `null`, or because its date has passed, rather than only from a date still to come. Sealing such a
 *   timestamp with one the policy accepts is progress whatever the dates of the two are. No instant in
 *   [dueAt] could say so: one such as now would be later at every assessment, and look like progress
 *   each time.
 * @property unreadPolicyFile The custom validation policy file the document should have been judged
 *   by too, when it could not be read, so that only the default policy's algorithm dates counted;
 *   `null` when every policy was read.
 * @property lostSignatures The signatures that can no longer be preserved. They are set aside, so the rest of
 *   the assessment speaks of the others. Empty when [need] is [RenewalNeed.UNRECOVERABLE], which leaves none
 *   to speak of.
 * @property signaturesBelowLt The DSS identifiers of the other signatures that are below B-LT, also when they
 *   are not what [reason] is about: an archive timestamp that is due comes before them.
 * @property expiredSigners The names in the signing certificates whose expiry set a deadline that is final
 *   ([deadlineIsFinal]) and has passed. Empty when none has, and when a verdict that an earlier version kept is
 *   replayed.
 * @property strandedSigners The names of the signers of the other signatures, when [need] is
 *   [RenewalNeed.UNRECOVERABLE] only because nothing can be added to the document any more. They lack nothing
 *   for reasons of their own, but their protection cannot be renewed either.
 */
data class RenewalAssessment(
    val need: RenewalNeed,
    val reason: RenewalReason? = null,
    val dueAt: Instant? = null,
    val deadlineIsFinal: Boolean = false,
    val algorithmRefused: Boolean = false,
    val unreadPolicyFile: String? = null,
    val lostSignatures: List<LostSignature> = emptyList(),
    val signaturesBelowLt: Set<String> = emptySet(),
    val expiredSigners: List<String> = emptyList(),
    val strandedSigners: List<String> = emptyList(),
) {
    /**
     * The DSS identifiers of all signatures that are lost or below B-LT, without those that do not verify
     * ([LostSignature.isBroken]), which an extension passes over.
     */
    val unpreserved: Set<String>
        get() = signaturesBelowLt + lostSignatures.filterNot { it.isBroken }.map { it.id }

    companion object {
        /** The document needs no action; nothing is due. */
        fun notNeeded(): RenewalAssessment = RenewalAssessment(RenewalNeed.NOT_NEEDED)

        /**
         * The document needs the step implied by [reason], due at [dueAt].
         *
         * @param deadlineIsFinal `true` only when [dueAt] is the signing certificate's expiry, after
         *   which the step becomes impossible rather than merely overdue.
         * @param algorithmRefused `true` when the validation policy refuses an algorithm of the
         *   document's timestamp already.
         */
        fun needed(
            reason: RenewalReason,
            dueAt: Instant? = null,
            deadlineIsFinal: Boolean = false,
            algorithmRefused: Boolean = false,
        ): RenewalAssessment =
            RenewalAssessment(RenewalNeed.NEEDED, reason, dueAt, deadlineIsFinal, algorithmRefused)

        /**
         * The step implied by [reason] can no longer be performed, its deadline [dueAt] having
         * passed. Reported once rather than retried, since no later attempt can succeed.
         *
         * @param expiredSigners Whose signing certificates expired by that deadline or after it.
         * @param strandedSigners The signers of the other signatures, which cannot be renewed either.
         */
        fun unrecoverable(
            reason: RenewalReason,
            dueAt: Instant? = null,
            expiredSigners: List<String> = emptyList(),
            strandedSigners: List<String> = emptyList(),
        ): RenewalAssessment =
            RenewalAssessment(
                RenewalNeed.UNRECOVERABLE, reason, dueAt, deadlineIsFinal = true,
                expiredSigners = expiredSigners, strandedSigners = strandedSigners,
            )

        /** The document carries no signature for signature-scoped renewal to extend. */
        fun noSignature(): RenewalAssessment = RenewalAssessment(RenewalNeed.NO_SIGNATURE)
    }
}
