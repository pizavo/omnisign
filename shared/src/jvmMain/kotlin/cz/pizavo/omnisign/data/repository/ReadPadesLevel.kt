package cz.pizavo.omnisign.data.repository

import cz.pizavo.omnisign.domain.model.config.enums.SignatureLevel
import cz.pizavo.omnisign.domain.model.config.enums.toDomainOrNull
import eu.europa.esig.dss.model.InMemoryDocument
import eu.europa.esig.dss.pades.validation.PDFDocumentValidator
import eu.europa.esig.dss.pdf.IPdfObjFactory
import eu.europa.esig.dss.spi.signature.AdvancedSignature
import eu.europa.esig.dss.spi.validation.CertificateVerifier
import eu.europa.esig.dss.spi.validation.CertificateVerifierBuilder
import io.github.oshai.kotlinlogging.KotlinLogging

private val logger = KotlinLogging.logger {}

/**
 * The PAdES baseline level [pdfBytes] actually reached, as DSS reads it back out of the document.
 *
 * Delegates to DSS's own `getDataFoundUpToLevel`, the same determination that drives the level shown
 * in a validation report, so the two can never disagree. That is what makes it worth paying for: an
 * operation that requested B-LT but embedded a DSS dictionary holding certificates and no revocation
 * data reports B-T here, and a caller that echoed its *request* back at the user would have called
 * that document B-LT.
 *
 * **[verifier] must carry the same trust anchors the operation itself used.** DSS's baseline-LT check
 * walks each certificate chain until it reaches a certificate that is self-signed *or trusted*, and
 * requires revocation data for everything below that point. A trust anchor needs no revocation data
 * and none is embedded for it, so judging the same bytes without anchors demands data that was never
 * supposed to be there and reports B-T for a conformant B-LT document. The divergence is invisible
 * whenever the anchor is a self-signed root — the walk stops there either way — and appears as soon
 * as a trusted list pins an *issuing* CA, which is the ordinary shape for a qualified TSA.
 *
 * The verifier is reduced to an offline, silent copy before use
 * ([CertificateVerifierBuilder.buildOfflineAndSilentCopy]), which keeps the trust and revocation
 * material but drops the AIA/CRL/OCSP sources: callers may hand in the very verifier their operation
 * ran with, and nothing here reaches the network. It is the same reduction DSS applies internally
 * when it builds a signature's baseline-requirements checker.
 *
 * A failure here is logged and gives `null`, which lets callers tell "did not reach the level" from "could
 * not be established". It does not tell whether the document is sound: DSS can fail on one that PDFBox
 * opens, but it also fails on one that nothing opens any more, so an operation that produced the document
 * has to ask [DocumentInputErrorDetector.keepsAll] before it hands it out.
 *
 * @param pdfBytes The document to inspect.
 * @param verifier The operation's certificate verifier, for its trust anchors; reduced to an offline
 *   copy here, so an online one is safe to pass.
 * @param pdfObjectFactory The PDF object factory to parse with, so that a document large enough to
 *   matter spills to disk exactly as it does everywhere else.
 * @param besides The DSS identifiers of the signatures that do not count, as the broken ones do not in an
 *   extension ([HeldSignature.isBroken]).
 * @return The lowest level among the signatures, or `null` when the document could not be parsed, carries
 *   no signature, or none of its signatures has one of the four PAdES baseline levels. One without such a
 *   level does not count beside others.
 */
internal fun readPadesLevel(
	pdfBytes: ByteArray,
	verifier: CertificateVerifier,
	pdfObjectFactory: IPdfObjFactory,
	besides: Set<String> = emptySet(),
): SignatureLevel? =
	levelsBySignature(pdfBytes, verifier, pdfObjectFactory) { it.dataFoundUpToLevel?.toDomainOrNull() }
		.minus(besides).values.minOrNull()

/**
 * The PAdES baseline level whose additions every signature of [pdfBytes] holds, whatever its form: a
 * timestamp at B-T, revocation data at B-LT and an archive timestamp over it at B-LTA.
 *
 * An extension adds the same to a signature that has no baseline level, such as a plain PKCS#7 one, as to
 * any other, but [readPadesLevel] gives `null` for a document that has none but such signatures. This
 * tells whether an extension of one delivered. It is no level to claim for the document.
 *
 * The parameters are those of [readPadesLevel].
 *
 * @return That level, or `null` when the document could not be parsed or carries no signature.
 */
internal fun readLevelOfAdditions(
	pdfBytes: ByteArray,
	verifier: CertificateVerifier,
	pdfObjectFactory: IPdfObjFactory,
	besides: Set<String> = emptySet(),
): SignatureLevel? =
	readLevelsOfAdditions(pdfBytes, verifier, pdfObjectFactory).minus(besides).values.minOrNull()

/**
 * The PAdES baseline level whose additions each signature of [pdfBytes] holds, as [readLevelOfAdditions]
 * describes it, by the identifier DSS gives the signature, which an extension of the document does not change.
 *
 * The parameters are those of [readPadesLevel].
 *
 * @return The levels, or none when the document could not be parsed or carries no signature.
 */
internal fun readLevelsOfAdditions(
	pdfBytes: ByteArray,
	verifier: CertificateVerifier,
	pdfObjectFactory: IPdfObjFactory,
): Map<String, SignatureLevel> =
	levelsBySignature(pdfBytes, verifier, pdfObjectFactory) { it.levelOfAdditions() }

/**
 * The PAdES baseline level whose additions this signature holds, whatever its form. It is the level DSS
 * names for one that has a baseline level.
 */
internal fun AdvancedSignature.levelOfAdditions(): SignatureLevel = when {
	!hasTProfile() -> SignatureLevel.PADES_BASELINE_B
	!hasLTProfile() -> SignatureLevel.PADES_BASELINE_T
	!hasLTAProfile() -> SignatureLevel.PADES_BASELINE_LT
	else -> SignatureLevel.PADES_BASELINE_LTA
}

/**
 * The [level] of each signature of [pdfBytes] that has one, by the signature's DSS identifier. It is empty when
 * none has or the document could not be parsed.
 */
@Suppress("TooGenericExceptionCaught")
private fun levelsBySignature(
	pdfBytes: ByteArray,
	verifier: CertificateVerifier,
	pdfObjectFactory: IPdfObjFactory,
	level: (AdvancedSignature) -> SignatureLevel?,
): Map<String, SignatureLevel> =
	try {
		PDFDocumentValidator(InMemoryDocument(pdfBytes))
			.apply {
				setCertificateVerifier(CertificateVerifierBuilder(verifier).buildOfflineAndSilentCopy())
				setPdfObjFactory(pdfObjectFactory)
			}
			.signatures
			.forgetDataOfUnknownSigners()
			.mapNotNull { signature -> level(signature)?.let { signature.id to it } }
			.toMap()
	} catch (e: Exception) {
		logger.warn(e) { "Could not read the achieved PAdES level back out of the produced document" }
		emptyMap()
	}
