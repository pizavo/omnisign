package cz.pizavo.omnisign.data.repository

import cz.pizavo.omnisign.domain.model.config.enums.toDomainOrNull
import eu.europa.esig.dss.model.InMemoryDocument
import eu.europa.esig.dss.pades.validation.PAdESSignature
import eu.europa.esig.dss.pades.validation.PDFDocumentValidator
import eu.europa.esig.dss.pdf.IPdfObjFactory
import eu.europa.esig.dss.spi.validation.CertificateVerifier
import eu.europa.esig.dss.spi.validation.CertificateVerifierBuilder
import io.github.oshai.kotlinlogging.KotlinLogging

private val logger = KotlinLogging.logger {}

/**
 * The signature [pdfBytes] gained last, as DSS reads it back out of the document: the identifier
 * DSS gives it and the PAdES baseline level it reached. The same reading tells which of the signatures
 * made before it do not verify, so that the operation can say so.
 *
 * A document may carry signatures made before the one a signing operation adds, each at a level
 * of its own, so the level of the document as a whole, which [readPadesLevel] gives the archiving
 * path, would report a co-signer's B-B as the level of a new B-T signature. Each signature covers
 * its revision of the PDF through its `/ByteRange`, which ends where that revision ends, and a
 * signature is added in an incremental update appended to the file, so the signature whose byte
 * range is the longest is the newest. The document timestamps a B-LTA signature gains are no
 * signatures and do not count.
 *
 * The level is read as [readPadesLevel] reads it, through an offline, silent copy of [verifier],
 * which must carry the trust anchors the signature was made with; the identifier is derived from
 * the signature alone, so a validation report of the document lists the signature under it.
 *
 * A failure here is logged, and `null` is returned. It does not tell whether the document is sound, so a
 * signing operation has to ask [DocumentInputErrorDetector.keepsAll] before it hands the document out.
 *
 * @param pdfBytes The signed document.
 * @param verifier The signing operation's certificate verifier, for its trust anchors.
 * @param pdfObjectFactory The PDF object factory to parse with.
 * @return The newest signature, or `null` when the document could not be parsed or carries none.
 */
@Suppress("TooGenericExceptionCaught")
internal fun readCreatedSignature(
	pdfBytes: ByteArray,
	verifier: CertificateVerifier,
	pdfObjectFactory: IPdfObjFactory,
): CreatedSignature? =
	try {
		val signatures = PDFDocumentValidator(InMemoryDocument(pdfBytes))
			.apply {
				setCertificateVerifier(CertificateVerifierBuilder(verifier).buildOfflineAndSilentCopy())
				setPdfObjFactory(pdfObjectFactory)
			}
			.signatures
			.filterIsInstance<PAdESSignature>()
		signatures.maxByOrNull { it.pdfRevision.byteRange.length }?.let { created ->
			CreatedSignature(
				id = created.id,
				level = created.dataFoundUpToLevel?.toDomainOrNull(),
				brokenSigners = signatures.filter { it !== created && it.isBroken() }.map { it.signerName() },
			)
		}
	} catch (e: Exception) {
		logger.warn(e) { "Could not read the created signature back out of the signed document" }
		null
	}
