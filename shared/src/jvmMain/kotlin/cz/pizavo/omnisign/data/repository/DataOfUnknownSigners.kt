package cz.pizavo.omnisign.data.repository

import eu.europa.esig.dss.pades.validation.PAdESCertificateSource
import eu.europa.esig.dss.pades.validation.PAdESSignature
import eu.europa.esig.dss.pades.validation.PdfRevision
import eu.europa.esig.dss.pades.validation.dss.PdfCompositeDssDictionary
import eu.europa.esig.dss.pdf.PdfDocDssRevision
import eu.europa.esig.dss.pdf.PdfSignatureRevision
import eu.europa.esig.dss.spi.signature.AdvancedSignature
import eu.europa.esig.dss.spi.x509.CandidatesForSigningCertificate
import eu.europa.esig.dss.spi.x509.revocation.ListRevocationSource

/**
 * These revisions of a document, in which a signature whose signing certificate is missing has no validation data.
 *
 * The validation data of a document belongs to its other signatures then. DSS asks all the same whether it is complete
 * for this one, and throws when neither the signature nor a timestamp over it has a certificate that the data could be
 * for. The last timestamp does not count once it covers another one. That would end the validation of the whole
 * document, and every look at the level of a signature in it. DSS hands the data to a signature in two ways, so
 * [forgetDataOfUnknownSigners] has to follow.
 */
internal fun List<PdfRevision>.withoutDataOfUnknownSigners(): List<PdfRevision> = map { revision ->
	if (revision is PdfSignatureRevision && revision.dssDictionary != null && !revision.knowsSigner()) {
		PdfSignatureRevision(
			revision.pdfSigDictInfo, PdfCompositeDssDictionary(), null, revision.fields, revision.signedData,
			revision.previousRevision, revision.areAllOriginalBytesCovered(),
		)
	} else {
		revision
	}
}

/**
 * These signatures, once those whose signing certificate is missing have lost the validation data that DSS gave them
 * beside that of their revisions ([withoutDataOfUnknownSigners]).
 */
internal fun List<AdvancedSignature>.forgetDataOfUnknownSigners(): List<AdvancedSignature> = onEach { signature ->
	if (signature is PAdESSignature && !signature.candidatesForSigningCertificate.haveCertificate()) {
		signature.setDssCRLSource(ListRevocationSource())
		signature.setDssOCSPSource(ListRevocationSource())
	}
}

/**
 * These revisions of a document, the newest first, without the signatures that can stop DSS from extending any: those
 * whose signing certificate is missing, with validation data after them.
 *
 * DSS asks for the level of every signature first, and can throw for one of these ([withoutDataOfUnknownSigners]).
 * Before the document gets any data it cannot, and then such a signature stays in sight ([passOver]), so that DSS
 * covers it with a timestamp first. Any program that is built on DSS can validate the document once it is archived.
 */
internal fun List<PdfRevision>.withoutSignaturesThatStopDss(): List<PdfRevision> {
	val data = indexOfFirst { it is PdfDocDssRevision }
	return filterIndexed { index, revision ->
		revision !is PdfSignatureRevision || data !in 0..<index || revision.knowsSigner()
	}
}

/** Whether the signing certificate of the signature in this revision is there, or in the validation data. */
private fun PdfSignatureRevision.knowsSigner(): Boolean {
	val signer = cms.signerInfos.signers.firstOrNull() ?: return true
	return PAdESCertificateSource(this, "", signer).getCandidatesForSigningCertificate(null).haveCertificate()
}

/** Whether the certificate that the signature names is among these. */
private fun CandidatesForSigningCertificate.haveCertificate(): Boolean = theBestCandidate?.certificateToken != null
