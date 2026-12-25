package cz.pizavo.omnisign.data.repository

import eu.europa.esig.dss.enumerations.ExtendedKeyUsage
import eu.europa.esig.dss.model.InMemoryDocument
import eu.europa.esig.dss.model.x509.CertificateToken
import eu.europa.esig.dss.pades.validation.PDFDocumentValidator
import eu.europa.esig.dss.pdf.IPdfObjFactory
import eu.europa.esig.dss.spi.validation.CertificateVerifier
import io.github.oshai.kotlinlogging.KotlinLogging

private val logger = KotlinLogging.logger {}

/**
 * Those certificates of [ids] whose missing issuer matters, by their DSS identifiers.
 *
 * DSS logs that it found no issuer for every certificate at the end of a chain that is not self-signed,
 * whether or not anything is wrong. A certificate that [verifier] trusts is left out here: its chain ends
 * with it, so its issuer is not needed. A certificate found in neither place goes by its identifier.
 *
 * @param ids The identifiers of the certificates DSS found no issuer for.
 * @param verifier The operation's certificate verifier, for its trust anchors.
 * @param known Certificates at hand, looked through first: those of the signer when the operation makes a
 *   signature. The certificate of another signer is then not taken for one without an authority
 *   ([IssuerlessCertificate.isWithoutAuthority]), as the new signature does without its issuer.
 * @param embedded Gives the certificates of the finished document (see [certificatesIn]). It is asked only
 *   when [known] lacks one of [ids], as reading them takes parsing the document.
 */
internal fun holdersWithoutIssuer(
	ids: Set<String>,
	verifier: CertificateVerifier,
	known: Collection<CertificateToken> = emptyList(),
	embedded: () -> Collection<CertificateToken>,
): Map<String, IssuerlessCertificate> {
	val atHand = known.associateBy { it.dssIdAsString }
	val certificates =
		if (atHand.keys.containsAll(ids)) atHand else embedded().associateBy { it.dssIdAsString } + atHand
	return ids
		.filterNot { id -> certificates[id]?.let(verifier.trustedCertSources::isTrusted) == true }
		.associateWith { id ->
			certificates[id]?.let { certificate ->
				IssuerlessCertificate(
					extractSubjectCN(certificate.certificate.subjectX500Principal),
					isWithoutAuthority = !certificate.mayIssueCertificates() &&
						(known.isEmpty() || id in atHand || certificate.isMarkedFor(ExtendedKeyUsage.TIMESTAMPING)),
				)
			} ?: IssuerlessCertificate(id)
		}
}

/**
 * Every certificate that the signatures and the timestamps of [pdfBytes] hold, or none when the document
 * cannot be read, which is logged: the operation that wrote it has succeeded, and only a name is missing.
 * Nothing is verified, so nothing reaches the network.
 *
 * @param pdfBytes The finished document.
 * @param pdfObjectFactory The PDF object factory to parse with.
 */
@Suppress("TooGenericExceptionCaught")
internal fun certificatesIn(pdfBytes: ByteArray, pdfObjectFactory: IPdfObjFactory): List<CertificateToken> =
	try {
		val validator = PDFDocumentValidator(InMemoryDocument(pdfBytes)).apply { setPdfObjFactory(pdfObjectFactory) }
		val signatures = validator.signatures
		val timestamps = signatures.flatMap { it.allTimestamps } + validator.detachedTimestamps
		(signatures.flatMap { it.certificates } + timestamps.flatMap { it.certificates }).distinct()
	} catch (e: Exception) {
		logger.warn(e) { "Could not read the certificates back out of the produced document" }
		emptyList()
	}
