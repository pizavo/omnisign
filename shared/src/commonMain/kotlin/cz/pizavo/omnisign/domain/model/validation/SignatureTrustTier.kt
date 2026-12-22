package cz.pizavo.omnisign.domain.model.validation

import cz.pizavo.omnisign.domain.model.text.LocalizableText
import cz.pizavo.omnisign.domain.model.text.MessageKey
import kotlinx.serialization.Serializable

/**
 * Trust tier classification of a signature's signing certificate, derived from the signature's
 * eIDAS qualification.
 *
 * The tier is derived from the DSS `SignatureQualification` and reflects
 * EU Regulation 910/2014 (eIDAS):
 *
 * - [QUALIFIED_QSCD] — the signing certificate is a qualified certificate (Annex I for a
 *   signature, Annex III for a seal) whose private key resides in a qualified signature or seal
 *   creation device (Annex II) at the best-signature time.
 * - [QUALIFIED] — the signing certificate is a qualified certificate (Annex I or III), but
 *   the QSCD status could not be confirmed.
 * - [NOT_QUALIFIED] — the certificate is not qualified, or qualification could not be determined.
 *
 * The tier is certificate-level: it says what the signing certificate is and where its key
 * resides, not that the signature is valid or that it is a Qualified Electronic Signature. DSS
 * gives [QUALIFIED_QSCD] to a qualified electronic signature (`QESig`), but also to a qualified
 * electronic seal (`QESeal`), to a signature on a qualified certificate of unknown type
 * (`Unknown-QC-QSCD`), to a signature it could not conclude on (`Indeterminate QESig` and the
 * other indeterminate `_QSCD` qualifications), and to a signature whose validation failed
 * (`Not AdES but QC with QSCD`). Only a signature whose
 * [SignatureValidationResult.signatureQualification] is `QESig` and whose
 * [SignatureValidationResult.indication] is [ValidationIndication.TOTAL_PASSED] is a Qualified
 * Electronic Signature.
 *
 * This classification is independent of the trusted list source — it applies equally to
 * certificates found on the EU LOTL and on custom ETSI trusted lists.
 *
 */
@Serializable
enum class SignatureTrustTier {
	/** Qualified certificate whose key resides in a QSCD (eIDAS Annex I or III, and Annex II). */
	QUALIFIED_QSCD,

	/** Qualified certificate without confirmed QSCD (eIDAS Annex I or III). */
	QUALIFIED,

	/** Not qualified or qualification could not be determined. */
	NOT_QUALIFIED,
}

/**
 * Localizable display label for this tier — `Qualified` / `Recognized` / `Not qualified`. The
 * certificate-details panel resolves it to the active locale; the plain-text report renders its
 * [LocalizableText.english].
 */
fun SignatureTrustTier.label(): LocalizableText = when (this) {
	SignatureTrustTier.QUALIFIED_QSCD -> LocalizableText.of(MessageKey.TRUST_TIER_QUALIFIED)
	SignatureTrustTier.QUALIFIED -> LocalizableText.of(MessageKey.TRUST_TIER_RECOGNIZED)
	SignatureTrustTier.NOT_QUALIFIED -> LocalizableText.of(MessageKey.TRUST_TIER_NOT_QUALIFIED)
}

/**
 * A one-line confirmation — for the qualification-info surface — that the signing key resides in a
 * qualified signature creation device at the best-signature time. Returned only for
 * [SignatureTrustTier.QUALIFIED_QSCD], the tier of the `_QSCD` qualifications, which DSS gives when
 * the certificate's qualification at the best-signature time says the key is on a QSCD: DSS takes
 * the QSCD status of the final qualification from that time alone. It is the positive inverse of
 * DSS's warning that the private key does not reside in a QSCD at (best) signing time, which never
 * comes with this tier. DSS's other warning, that the key did not reside in a QSCD when the
 * certificate was issued, can: the trusted list may record the issuing service as having added the
 * QSCD status after it issued the certificate. `null` for the other tiers, where no such
 * confirmation applies.
 */
fun SignatureTrustTier.qscdResidenceInfo(): LocalizableText? = when (this) {
	SignatureTrustTier.QUALIFIED_QSCD -> LocalizableText.of(MessageKey.SIGNATURE_QSCD_RESIDENCE)
	SignatureTrustTier.QUALIFIED, SignatureTrustTier.NOT_QUALIFIED -> null
}

