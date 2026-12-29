package cz.pizavo.omnisign.data.repository

import eu.europa.esig.dss.model.DSSDocument
import eu.europa.esig.dss.model.x509.CertificateToken
import eu.europa.esig.dss.pades.validation.PDFDocumentValidator
import eu.europa.esig.dss.pades.validation.PdfRevision
import eu.europa.esig.dss.pdf.IPdfObjFactory
import eu.europa.esig.dss.pdf.PDFSignatureService
import eu.europa.esig.dss.pdf.PdfDocDssRevision
import eu.europa.esig.dss.pdf.PdfDocTimestampRevision
import eu.europa.esig.dss.spi.x509.CommonCertificateSource
import eu.europa.esig.dss.spi.x509.SignerIdentifier
import eu.europa.esig.dss.spi.x509.revocation.ocsp.OCSPCertificateSource
import eu.europa.esig.dss.spi.x509.revocation.ocsp.OCSPResponseBinary
import eu.europa.esig.dss.spi.x509.tsp.TimestampToken

/**
 * Where DSS finds the certificate of the server that made [timestamp] when the timestamp came without it: among
 * [certificates], which are asked for only then.
 *
 * A timestamp names that certificate by its issuer and its number, or by its key, and DSS takes any of which that is
 * true for the server's. But anybody can write one with the name and the number of another. So this gives DSS one that
 * did sign the timestamp whenever there is one. Several can have, as anybody can write a certificate for the key of
 * another, too. The timestamp states the digest of the one its server used, which counts first.
 *
 * When none signed it, the one with that digest shows that the timestamp does not verify. This gives any other only
 * when there is none like that. It says nothing, as it is not the server's.
 */
internal class ServerCertificateSource(
	private val timestamp: TimestampToken,
	private val certificates: () -> Collection<CertificateToken>,
) : CommonCertificateSource() {

	override fun getBySignerIdentifier(signerIdentifier: SignerIdentifier): Set<CertificateToken> {
		val named = certificates().filter {
			DocumentWork.current()?.step()
			signerIdentifier.isRelatedToCertificate(it)
		}.sortedByDescending(::isStatedByTimestamp)
		return setOfNotNull(named.firstOrNull(timestamp::isSignedBy) ?: named.firstOrNull())
	}

	/** Whether the server stated in what it signed that [certificate] is its own. */
	private fun isStatedByTimestamp(certificate: CertificateToken): Boolean =
		timestamp.certificateSource.signingCertificateRefs.any { reference ->
			reference.certDigest?.let { it.value contentEquals certificate.getDigest(it.algorithm) } == true
		}
}

/**
 * All certificates that DSS can find in [document], which [pwd] opens: those of its signatures, of its timestamps, of
 * its validation data, and of the OCSP answers in any of these.
 *
 * DSS reads the signatures here as if the document had no document timestamps. It would go through the OCSP answers of
 * each such timestamp below another one, and fail at one that holds something else in place of a certificate.
 */
internal fun IPdfObjFactory.allCertificates(document: DSSDocument, pwd: CharArray?): Set<CertificateToken> {
	val service = newPAdESSignatureService()
	val (stamps, others) = service.getRevisions(document, pwd).partition { it is PdfDocTimestampRevision }
	val withoutStamps = object : PDFSignatureService by service {
		override fun getRevisions(document: DSSDocument, pwd: CharArray?): List<PdfRevision> = others
	}
	val validator = PDFDocumentValidator(document)
	validator.setPdfObjFactory(object : IPdfObjFactory by this {
		override fun newPAdESSignatureService(): PDFSignatureService = withoutStamps
	})
	val timestamps = stamps.map { (it as PdfDocTimestampRevision).timestampToken }
	val answers = timestamps.flatMap { it.ocspSource.allRevocationBinaries } +
		validator.signatures.flatMap { it.completeOCSPSource.allRevocationBinaries } +
		others.filterIsInstance<PdfDocDssRevision>().flatMap { it.ocspSource.allRevocationBinaries }
	return (timestamps.map { it.certificateSource } + validator.certificateSources())
		.flatMapTo(mutableSetOf()) { it.certificates }
		.apply { answers.filterIsInstance<OCSPResponseBinary>().distinct().forEach { addAll(it.certificates()) } }
}

/**
 * The certificates in this OCSP answer, or none when DSS cannot use one of them. Anybody can write an answer into a
 * document, and DSS may never look at it, so it must not end what is done with the document.
 */
@Suppress("TooGenericExceptionCaught")
private fun OCSPResponseBinary.certificates(): List<CertificateToken> = try {
	OCSPCertificateSource(basicOCSPResp).certificates
} catch (_: Exception) {
	emptyList()
}
