package cz.pizavo.omnisign.ui.layout

import cz.pizavo.omnisign.domain.model.text.shownInReport
import cz.pizavo.omnisign.domain.model.value.commonNameOf
import cz.pizavo.omnisign.domain.repository.AvailableCertificateInfo

/**
 * The human-readable common name (the `CN=` RDN) of this certificate's subject DN, for
 * display in the certificate dropdown.
 *
 * Display-only: the certificate's identity for selection and signing-key resolution stays
 * the full unique [AvailableCertificateInfo.alias] (`CN-<serialHex>@<sourceId>`, with a short
 * fingerprint after the serial number where two certificates of one source share that), so two
 * certificates that share a subject CN (a renewal overlap, or the same cert on two
 * sources) remain unambiguously resolvable even though they show the same name here — the
 * row disambiguates them visually by validity and source instead.
 *
 * Delegates extraction to [commonNameOf] — the single CN-from-DN implementation shared
 * with the signing-critical alias derivation, which reads the same RFC 2253 form of the
 * subject that [AvailableCertificateInfo.subjectDN] holds, so display and identity always
 * agree.  When the subject has no `CN=` RDN, or a blank one, the full subject DN is
 * returned so the label is never blank.  Either is written with [shownInReport], so a line break
 * or a mark that reverses text in a name shows as an escape.
 *
 * @return The subject common name, or the full subject DN when no usable `CN=` is present.
 */
internal fun AvailableCertificateInfo.commonName(): String =
	shownInReport(commonNameOf(subjectDN) ?: subjectDN)
