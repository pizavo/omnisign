package cz.pizavo.omnisign.domain.model.parameters

import cz.pizavo.omnisign.domain.model.config.ResolvedConfig
import cz.pizavo.omnisign.domain.model.config.enums.EncryptionAlgorithm
import cz.pizavo.omnisign.domain.model.config.enums.HashAlgorithm
import cz.pizavo.omnisign.domain.model.config.enums.SignatureLevel
import cz.pizavo.omnisign.domain.model.result.RenewalReason

/**
 * Parameters for extending an already-signed PDF to a higher PAdES level, or for renewing the
 * archival timestamp of one already at B-LTA.
 *
 * The document is carried as raw bytes rather than a filesystem path so the same parameters
 * flow through every entry point: the CLI and desktop read the bytes off disk, the server
 * reads them from the multipart upload, and the web target ships them to the server. The
 * on-disk destination, where one exists, is chosen by the caller at the platform boundary.
 *
 * @property inputBytes Raw bytes of the signed PDF to extend.
 * @property inputName Original document name, used for diagnostics and as the suggested output name.
 * @property targetLevel The PAdES level to extend to. Use [SignatureLevel.PADES_BASELINE_T] to add a
 *   timestamp to a B-B document, [SignatureLevel.PADES_BASELINE_LT] to embed revocation data, or
 *   [SignatureLevel.PADES_BASELINE_LTA] for a full archival timestamp, which on a document already
 *   at B-LTA renews its protection with one more. [SignatureLevel.PADES_BASELINE_B] is refused, as
 *   nothing extends to it. There is no default here because the entry points differ when their user
 *   names no level: the CLI extends to B-T, the server to B-LTA.
 * @property resolvedConfig Pre-resolved configuration; falls back to the active config when null.
 *   Honoured by the JVM ([cz.pizavo.omnisign.domain.repository.ArchivingRepository]) implementation.
 * @property profileName Named configuration profile to resolve server-side. Ignored by the JVM
 *   implementation (which uses [resolvedConfig]); forwarded by the web client so the server
 *   resolves the same profile the user selected.
 * @property disabledHashAlgorithms Hash algorithms to additionally disable for this request,
 *   union-merged server-side. Ignored by the JVM implementation.
 * @property disabledEncryptionAlgorithms Encryption algorithms to additionally disable for this
 *   request, union-merged server-side. Ignored by the JVM implementation.
 * @property lostSignatures The DSS identifiers of the signatures that a renewal has given up
 *   ([cz.pizavo.omnisign.domain.model.result.RenewalAssessment.lostSignatures]). They neither stop the
 *   extension for the others nor count towards what it achieved. Empty unless a renewal extends the
 *   document: a user who asks for an extension is to learn why one of the signatures stands in its way.
 *   Ignored by the web client, which renews nothing.
 * @property renewalReason Why a renewal extends the document. A renewal does not keep a document that still lacks
 *   what the step for this reason was to bring, and would pay for its timestamps again in every run. So the
 *   extension to B-LTA then ends, before the timestamp server is asked for anything, when its result would not be
 *   kept. `null` unless a renewal extends the document: a user who asks for an extension decides about its result.
 *   Ignored by the web client, too.
 */
data class ArchivingParameters(
    val inputBytes: ByteArray,
    val inputName: String,
    val targetLevel: SignatureLevel,
    val resolvedConfig: ResolvedConfig? = null,
    val profileName: String? = null,
    val disabledHashAlgorithms: Set<HashAlgorithm> = emptySet(),
    val disabledEncryptionAlgorithms: Set<EncryptionAlgorithm> = emptySet(),
    val lostSignatures: Set<String> = emptySet(),
    val renewalReason: RenewalReason? = null,
) {
    /**
     * Structural equality that compares [inputBytes] by content rather than by reference.
     */
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is ArchivingParameters) return false
        return inputBytes.contentEquals(other.inputBytes) &&
                inputName == other.inputName &&
                targetLevel == other.targetLevel &&
                resolvedConfig == other.resolvedConfig &&
                profileName == other.profileName &&
                disabledHashAlgorithms == other.disabledHashAlgorithms &&
                disabledEncryptionAlgorithms == other.disabledEncryptionAlgorithms &&
                lostSignatures == other.lostSignatures &&
                renewalReason == other.renewalReason
    }

    /**
     * Hash code consistent with [equals], hashing [inputBytes] by content.
     */
    override fun hashCode(): Int {
        var result = inputBytes.contentHashCode()
        result = 31 * result + inputName.hashCode()
        result = 31 * result + targetLevel.hashCode()
        result = 31 * result + (resolvedConfig?.hashCode() ?: 0)
        result = 31 * result + (profileName?.hashCode() ?: 0)
        result = 31 * result + disabledHashAlgorithms.hashCode()
        result = 31 * result + disabledEncryptionAlgorithms.hashCode()
        result = 31 * result + lostSignatures.hashCode()
        result = 31 * result + (renewalReason?.hashCode() ?: 0)
        return result
    }
}