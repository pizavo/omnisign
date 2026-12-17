package cz.pizavo.omnisign.domain.model.validation

import eu.europa.esig.dss.enumerations.SignatureQualification

/**
 * Maps a DSS [SignatureQualification] to the domain [SignatureTrustTier].
 *
 * The mapping follows EU Regulation 910/2014 (eIDAS):
 *
 * | DSS qualification                                     | Trust tier     | eIDAS basis                            |
 * |-------------------------------------------------------|----------------|----------------------------------------|
 * | `QESIG`, `QESEAL`                                     | QUALIFIED_QSCD | Annex I or III + Annex II              |
 * | `UNKNOWN_QC_QSCD`                                     | QUALIFIED_QSCD | AdES, unknown-type QC + QSCD           |
 * | `NOT_ADES_QC_QSCD`                                    | QUALIFIED_QSCD | Failed AdES validation, QC + QSCD      |
 * | `INDETERMINATE_QESIG`, `INDETERMINATE_QESEAL`         | QUALIFIED_QSCD | QC + QSCD (indeterminate)              |
 * | `INDETERMINATE_UNKNOWN_QC_QSCD`                       | QUALIFIED_QSCD | Unknown-type QC + QSCD (indeterminate) |
 * | `ADESIG_QC`, `ADESEAL_QC`                             | QUALIFIED      | Annex I or III, no QSCD                |
 * | `UNKNOWN_QC`                                          | QUALIFIED      | AdES, unknown-type QC                  |
 * | `NOT_ADES_QC`                                         | QUALIFIED      | Failed AdES validation, QC             |
 * | `INDETERMINATE_ADESIG_QC`, `INDETERMINATE_ADESEAL_QC` | QUALIFIED      | QC (indeterminate)                     |
 * | `INDETERMINATE_UNKNOWN_QC`                            | QUALIFIED      | Unknown-type QC (indeterminate)        |
 * | Everything else (`ADESIG`, `NA`, …)                   | NOT_QUALIFIED  | No qualified certificate               |
 *
 * Annex I is about qualified certificates for signatures, Annex III about those for seals, and
 * Annex II about the devices (QSCD) their keys reside in.
 *
 * The `UNKNOWN_*` qualifications are signatures that passed AdES validation on a qualified
 * certificate whose type, signature or seal, DSS could not tell. The `NOT_ADES_*` ones are
 * signatures whose AdES validation failed (`TOTAL_FAILED`), and the `INDETERMINATE_*` ones
 * signatures it could not conclude on; both still take the tier of their certificate, so a tier
 * says what the certificate is and where its key resides, not that the signature is valid.
 */
fun SignatureQualification.toTrustTier(): SignatureTrustTier = when (this) {
	SignatureQualification.QESIG,
	SignatureQualification.QESEAL,
	SignatureQualification.NOT_ADES_QC_QSCD,
	SignatureQualification.UNKNOWN_QC_QSCD,
	SignatureQualification.INDETERMINATE_QESIG,
	SignatureQualification.INDETERMINATE_QESEAL,
	SignatureQualification.INDETERMINATE_UNKNOWN_QC_QSCD,
	-> SignatureTrustTier.QUALIFIED_QSCD

	SignatureQualification.ADESIG_QC,
	SignatureQualification.ADESEAL_QC,
	SignatureQualification.NOT_ADES_QC,
	SignatureQualification.UNKNOWN_QC,
	SignatureQualification.INDETERMINATE_ADESIG_QC,
	SignatureQualification.INDETERMINATE_ADESEAL_QC,
	SignatureQualification.INDETERMINATE_UNKNOWN_QC,
	-> SignatureTrustTier.QUALIFIED

	SignatureQualification.ADESIG,
	SignatureQualification.ADESEAL,
	SignatureQualification.NOT_ADES,
	SignatureQualification.UNKNOWN,
	SignatureQualification.INDETERMINATE_ADESIG,
	SignatureQualification.INDETERMINATE_ADESEAL,
	SignatureQualification.INDETERMINATE_UNKNOWN,
	SignatureQualification.NA,
	-> SignatureTrustTier.NOT_QUALIFIED
}


