package cz.pizavo.omnisign.data.repository

import cz.pizavo.omnisign.domain.model.result.AnnotatedWarning
import cz.pizavo.omnisign.domain.model.text.LocalizableText
import cz.pizavo.omnisign.domain.model.text.MessageKey
import eu.europa.esig.dss.model.InMemoryDocument
import eu.europa.esig.dss.model.x509.CertificateToken
import eu.europa.esig.dss.pades.validation.PDFDocumentValidator
import eu.europa.esig.dss.pdf.IPdfObjFactory
import eu.europa.esig.dss.pdf.PdfDocDssRevision
import eu.europa.esig.dss.pdf.PdfDocTimestampRevision
import eu.europa.esig.dss.spi.DSSASN1Utils
import eu.europa.esig.dss.spi.signature.AdvancedSignature
import eu.europa.esig.dss.spi.validation.CertificateVerifier
import eu.europa.esig.dss.spi.validation.CertificateVerifierBuilder
import eu.europa.esig.dss.spi.validation.SignatureValidationContext
import eu.europa.esig.dss.spi.x509.CertificateSource
import eu.europa.esig.dss.spi.x509.aia.AIASource
import eu.europa.esig.dss.spi.x509.tsp.TimestampToken
import io.github.oshai.kotlinlogging.KotlinLogging
import java.util.Date

private val logger = KotlinLogging.logger {}

/**
 * A document timestamp whose server nobody trusts, as its certificate leads to no trusted one ([TrustSearch]), and
 * that does harm.
 *
 * It proves nothing, and DSS asks for no revocation data in such a chain. But DSS lets a signature reach B-LT only
 * while it has that data for every timestamp over it but the last. One such timestamp, which anybody can add, would
 * then keep every signature below it from being archived. So an extension and a renewal pass it over: DSS does not see
 * it ([TimestampHidingPdfObjectFactory]), and it neither helps nor harms. It stays in the document, and counts once its
 * server is trusted.
 *
 * It does no harm when each signature below it has that data all the same and another timestamp covers it that counts,
 * as when the document was archived while its server was trusted, or by another program. Then it is none of these and
 * stays in sight, because DSS would judge the one above it otherwise without it: a timestamp that covers no other one
 * does not archive a signature but dates it, and the document would have to be archived again.
 *
 * None is passed over while a signature needs it ([TimestampTrust.signaturesInNeedOf]). It may prove something yet, as
 * an authority can be trusted at any later time. Nor is any while a signature has no other one and the configured
 * server could give it none that lasts ([TimestampTrust.leaveUndated]).
 *
 * The timestamps by the configured server are no exception for an extension. But a renewal check, which would have
 * another one added in every run, counts the newest timestamp of a document all the same when it is by that server
 * ([isByAuthorityOf]).
 *
 * This is about document timestamps alone. The timestamp in a signature is a part of it, and nothing takes its place.
 *
 * @property id The identifier DSS gives the timestamp, which nothing that is added to the document changes.
 * @property server The name in the certificate of the timestamp server.
 * @property certificates That certificate and those known to stand above it, its own first.
 * @property brought Those of the [certificates] that came with the timestamp, its own first. Another part of the
 *   document can hold more, and whoever made it may have written them so that somebody else seems to stand above.
 * @property isNewest Whether no other document timestamp was added after it, by the lengths that they cover. One whose
 *   length does not hold in the document is not, as whoever made the document can write any.
 */
internal data class UntrustedTimestamp(
	val id: String,
	val server: String,
	val certificates: List<CertificateToken>,
	val brought: List<CertificateToken>,
	val isNewest: Boolean,
) {
	/**
	 * Whether the timestamp comes from the same authority as those of a server that signed with [known] certificates
	 * ([brought]): from the same certificate, or from one that has an issuer in common with it. A server gets a new
	 * certificate every few years. An authority with several certificates for its key and its name is one issuer, and
	 * the certificate of an issuer need not have come with both.
	 */
	fun isByAuthorityOf(known: List<CertificateToken>): Boolean = certificates.any { own ->
		known.any { it.entityKey == own.entityKey || it.isSignedBy(own) || own.isSignedBy(it) }
	}
}

/**
 * What is known of the servers of the document timestamps in [pdfBytes], or nothing ([TimestampTrust.UNKNOWN]) when the
 * document cannot be read. An operation that goes on then meets whatever is wrong with the document itself, and reports
 * it.
 *
 * @param verifier The verifier of the operation, for every certificate that its configuration trusts. While a trusted
 *   list could not be loaded, nobody can tell whom it names, so this is not to be asked then. It is reduced to an
 *   offline copy here, so an online one is safe to pass.
 * @param downloads Gives the issuers that the document lacks ([TrustSearch]).
 * @param pdfObjectFactory The PDF object factory to parse with.
 */
@Suppress("TooGenericExceptionCaught")
internal fun readTimestampTrust(
	pdfBytes: ByteArray,
	verifier: CertificateVerifier,
	downloads: AIASource,
	pdfObjectFactory: IPdfObjFactory,
): TimestampTrust =
	try {
		PDFDocumentValidator(InMemoryDocument(pdfBytes)).apply { setPdfObjFactory(pdfObjectFactory) }
			.timestampTrust(verifier, downloads)
	} catch (e: Exception) {
		logger.info(e) { "Could not read the timestamps a document holds before something is added to it" }
		TimestampTrust.UNKNOWN
	}

/**
 * What is known of the servers of the document timestamps that this validator finds in its document, with the
 * [verifier] and the [downloads] that [readTimestampTrust] describes. A timestamp without the certificate of its server
 * counts whatever is trusted, as nobody can tell who made it.
 */
internal fun PDFDocumentValidator.timestampTrust(verifier: CertificateVerifier, downloads: AIASource): TimestampTrust {
	val timestamps = documentTimestamps()
	if (timestamps.isEmpty()) return TimestampTrust(emptyList(), isSettled = true)
	val search = TrustSearch(verifier.trustedCertSources, downloads, certificateSources())
	val newest = timestamps.map { it.byteRange }.filter { it.isValid }.maxOfOrNull { it.length }
	val untrusted = mutableListOf<UntrustedTimestamp>()
	var isSettled = true
	var isCovered = false
	for (revision in timestamps) {
		val timestamp = revision.timestampToken
		val server = timestamp.candidatesForSigningCertificate.theBestCandidate?.certificateToken ?: continue
		val finding = search.above(server)
		isSettled = isSettled && finding != TrustSearch.Finding.Open
		if (finding !is TrustSearch.Finding.Untrusted) {
			isCovered = isCovered || timestamp.verifiesFor(server)
		} else if (!isCovered || !harmsNone(timestamp, verifier)) {
			val brought = timestamp.certificates.toSet() + server
			untrusted += UntrustedTimestamp(
				timestamp.dssIdAsString, DSSASN1Utils.getHumanReadableName(server), finding.chain,
				finding.chain.filter { it in brought },
				isNewest = revision.byteRange.let { it.isValid && it.length == newest },
			)
		}
	}
	if (untrusted.isEmpty()) return TimestampTrust(emptyList(), isSettled)
	val ids = untrusted.ids()
	val trust = TimestampTrust(
		untrusted, isSettled, proofsOfExpired(Date()),
		leaveUndated = signatures.any { signature -> signature.timestamps().all { it.dssIdAsString in ids } },
	)
	if (trust.signaturesInNeedOf(ids).isEmpty()) return trust
	val needed = timestamps.map { it.timestampToken }.filter { it.dssIdAsString in ids }
	return trust.copy(lackOnlySeal = haveDataAbout(needed, signatures.filterNot { it.isBroken() }, verifier))
}

/** Whether [server] made this timestamp, and it covers what the document still holds. */
private fun TimestampToken.verifiesFor(server: CertificateToken): Boolean =
	isSignedBy(server) && isMessageImprintDataIntact

/**
 * Whether [timestamp] harms none of the signatures below it once another one covers it: each that verifies has the
 * revocation data about its server without which DSS does not let it reach B-LT. What another signature brought does
 * not count for it.
 */
private fun PDFDocumentValidator.harmsNone(timestamp: TimestampToken, verifier: CertificateVerifier): Boolean =
	signatures.none {
		timestamp in it.documentTimestamps && !it.isBroken() &&
			!haveDataAbout(listOf(timestamp), listOf(it), verifier)
	}

/**
 * Whether [signatures] have, taken together, all revocation data that DSS asks for about the servers of [timestamps],
 * by its own rule and under an offline copy of [verifier].
 */
private fun haveDataAbout(
	timestamps: List<TimestampToken>,
	signatures: List<AdvancedSignature>,
	verifier: CertificateVerifier,
): Boolean {
	DocumentWork.current()?.check()
	return SignatureValidationContext().run {
		initialize(CertificateVerifierBuilder(verifier).buildOfflineAndSilentCopy())
		for (signature in signatures) {
			addDocumentCertificateSource(signature.completeCertificateSource)
			addDocumentCRLSource(signature.completeCRLSource)
			addDocumentOCSPSource(signature.completeOCSPSource)
		}
		timestamps.forEach(::addTimestampTokenForVerification)
		validate()
		checkAllRequiredRevocationDataPresent()
	}
}

/** The timestamps that say when this signature was made at the latest: its own, and those over the document with it. */
private fun AdvancedSignature.timestamps(): List<TimestampToken> = signatureTimestamps + documentTimestamps

/**
 * The timestamps from before a certificate expired, for each signature of the document that verifies and whose
 * certificate has expired by [now] ([TimestampTrust.proofs]). What a timestamp states is enough here, as in
 * [HeldSignature.lapsedOn]. Whether it counts is up to DSS.
 */
private fun PDFDocumentValidator.proofsOfExpired(now: Date): Map<String, Set<String>> = buildMap {
	for (signature in signatures) {
		val expiredAt = signature.signingCertificateToken?.notAfter?.takeIf { it <= now } ?: continue
		val proofs = signature.timestamps()
			.filter { timestamp -> timestamp.creationDate?.let { it <= expiredAt } == true }
		if (proofs.isNotEmpty() && !signature.isBroken()) {
			put(signature.id, proofs.mapTo(mutableSetOf()) { it.dssIdAsString })
		}
	}
}

/** The document timestamps of the document, whoever made them, the newest first. */
private fun PDFDocumentValidator.documentTimestamps(): List<PdfDocTimestampRevision> =
	revisions.filterIsInstance<PdfDocTimestampRevision>()

/** The certificates in the signatures of the document, in its timestamps and in its validation data. */
private fun PDFDocumentValidator.certificateSources(): List<CertificateSource> =
	revisions.mapNotNull { revision ->
		when (revision) {
			is PdfDocTimestampRevision -> revision.timestampToken.certificateSource
			is PdfDocDssRevision -> revision.certificateSource
			else -> null
		}
	} + signatures.flatMap { signature ->
		signature.signatureTimestamps.map { it.certificateSource } + signature.certificateSource
	}

/**
 * Those of these timestamps of a document that an extension of [original] added to it, which are all that [original]
 * lacks. The lengths that they cover would not tell, as whoever made [original] can write any for a timestamp in it,
 * which would then pass for one by the configured server.
 *
 * @param pdfObjectFactory The PDF object factory to parse [original] with. It has to show all its timestamps.
 */
internal fun List<UntrustedTimestamp>.addedTo(
	original: ByteArray,
	pdfObjectFactory: IPdfObjFactory,
): List<UntrustedTimestamp> {
	if (isEmpty()) return this
	val held = PDFDocumentValidator(InMemoryDocument(original)).apply { setPdfObjFactory(pdfObjectFactory) }
		.documentTimestamps().mapTo(mutableSetOf()) { it.timestampToken.dssIdAsString }
	return filterNot { it.id in held }
}

/** The DSS identifiers of these timestamps. */
internal fun List<UntrustedTimestamp>.ids(): Set<String> = mapTo(mutableSetOf()) { it.id }

/** What an operation that passes these timestamps over says of them: one warning for each server. */
internal fun List<UntrustedTimestamp>.warnings(): List<LocalizableText> =
	named(MessageKey.WARNING_TIMESTAMP_PASSED_OVER)

/** What an extension that added these timestamps, all by the configured server, says of them: one warning for it. */
internal fun List<UntrustedTimestamp>.warningsOfAdded(): List<LocalizableText> =
	named(MessageKey.WARNING_TIMESTAMP_SERVER_UNTRUSTED)

/**
 * Whether [warningsOfAdded] says all that [warning] does and more: that one only counts timestamps by untrusted
 * servers, and all it counts are these.
 */
internal fun List<UntrustedTimestamp>.saysMoreThan(warning: AnnotatedWarning): Boolean =
	(warning.summary as? LocalizableText.Keyed)?.key == MessageKey.WARNING_TIMESTAMP_UNTRUSTED &&
		warning.affectedIds.isNotEmpty() && ids().containsAll(warning.affectedIds)

/** The message [key] about each server that made one of these timestamps. */
private fun List<UntrustedTimestamp>.named(key: MessageKey): List<LocalizableText> =
	map { it.server }.distinct().map { LocalizableText.of(key, it) }
