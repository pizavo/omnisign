package cz.pizavo.omnisign.data.repository

import cz.pizavo.omnisign.data.util.toKotlinInstant
import cz.pizavo.omnisign.domain.model.config.enums.SignatureLevel
import cz.pizavo.omnisign.domain.model.config.enums.toDomainOrNull
import cz.pizavo.omnisign.domain.model.text.LocalizableText
import cz.pizavo.omnisign.domain.model.text.MessageKey
import eu.europa.esig.dss.model.InMemoryDocument
import eu.europa.esig.dss.pades.validation.PDFDocumentValidator
import eu.europa.esig.dss.pdf.IPdfObjFactory
import eu.europa.esig.dss.spi.DSSASN1Utils
import eu.europa.esig.dss.spi.signature.AdvancedSignature
import eu.europa.esig.dss.spi.validation.CertificateVerifier
import eu.europa.esig.dss.spi.validation.CertificateVerifierBuilder
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlin.time.Clock
import kotlin.time.Instant
import kotlinx.datetime.LocalDate
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime

private val logger = KotlinLogging.logger {}

/**
 * A signature that a document holds when an operation is about to add something to the document.
 *
 * @property id The identifier DSS gives the signature, which nothing that is added to the document changes. No copy
 *   of the signature shares it ([withCopiesRenamed]).
 * @property signer The name in the signing certificate, or [id] when that certificate is not in the document.
 * @property hasCertificate Whether the document has the signing certificate, in the signature or in its validation
 *   data. Nobody can verify the signature without it, so it [isBroken] then.
 * @property isBroken Whether the signature does not verify ([AdvancedSignature.isBroken]). Nothing added to the
 *   document mends it, and an operation goes on without it ([passOver]).
 * @property level The level whose additions the signature holds ([levelOfAdditions]).
 * @property baselineLevel The PAdES baseline level of the signature, or `null` when it has none.
 * @property lapsedOn The day in UTC on which the signing certificate expired, if no timestamp proves that the
 *   signature was made before, and `null` otherwise.
 */
internal data class HeldSignature(
	val id: String,
	val signer: String,
	val hasCertificate: Boolean,
	val isBroken: Boolean,
	val level: SignatureLevel,
	val baselineLevel: SignatureLevel?,
	val lapsedOn: LocalDate?,
)

/**
 * The signatures that [pdfBytes] holds, or none when it has none or cannot be read. An operation that goes on then
 * meets whatever is wrong with the document itself, and reports it.
 *
 * DSS reads the document and verifies each signature against it, but validates none, so nothing is looked up over
 * the network: the verifier is reduced to an offline copy, as [readPadesLevel] explains.
 *
 * @param verifier The verifier of the operation, for its trust anchors, without which a level from B-LT on cannot be
 *   told.
 * @param pdfObjectFactory The PDF object factory to parse with.
 */
@Suppress("TooGenericExceptionCaught")
internal fun readHeldSignatures(
	pdfBytes: ByteArray,
	verifier: CertificateVerifier,
	pdfObjectFactory: IPdfObjFactory,
): List<HeldSignature> =
	try {
		val now = Clock.System.now()
		PDFDocumentValidator(InMemoryDocument(pdfBytes))
			.apply {
				setCertificateVerifier(CertificateVerifierBuilder(verifier).buildOfflineAndSilentCopy())
				setPdfObjFactory(pdfObjectFactory)
			}
			.signatures
			.forgetDataOfUnknownSigners()
			.map { it.toHeldSignature(now) }
	} catch (e: Exception) {
		logger.info(e) { "Could not read the signatures a document holds before something is added to it" }
		emptyList()
	}

/** What an operation has to know of this signature, judged at [now]. */
private fun AdvancedSignature.toHeldSignature(now: Instant): HeldSignature {
	val certificate = signingCertificateToken
	val expiredAt = certificate?.notAfter?.toKotlinInstant()?.takeIf { it <= now }
	val provenAt = (signatureTimestamps + documentTimestamps)
		.mapNotNull { it.creationDate?.toKotlinInstant() }
		.minOrNull()
	return HeldSignature(
		id = id,
		signer = signerName() ?: id,
		hasCertificate = certificate != null,
		isBroken = isBroken(),
		level = levelOfAdditions(),
		baselineLevel = dataFoundUpToLevel?.toDomainOrNull(),
		lapsedOn = expiredAt?.takeIf { provenAt == null || provenAt > it }?.toLocalDateTime(TimeZone.UTC)?.date,
	)
}

/**
 * Whether this signature does not verify: the document or the signature was changed after it was made, or its signing
 * certificate is missing. That certificate need not be in the signature itself. DSS also takes it from the validation
 * data of the document.
 */
internal fun AdvancedSignature.isBroken(): Boolean = !signatureCryptographicVerification.isSignatureValid

/** The name in the signing certificate of this signature, or `null` when that is not in the document. */
internal fun AdvancedSignature.signerName(): String? =
	signingCertificateToken?.let { DSSASN1Utils.getHumanReadableName(it) }

/** The DSS identifiers of those of these signatures that do not verify. */
internal fun List<HeldSignature>.brokenIds(): Set<String> = filter { it.isBroken }.mapTo(mutableSetOf()) { it.id }

/** The signers of those of these signatures that do not verify, `null` for one whose certificate is missing. */
internal fun List<HeldSignature>.brokenSigners(): List<String?> =
	filter { it.isBroken }.map { signature -> signature.signer.takeIf { signature.hasCertificate } }

/**
 * What an operation says of the signatures by [signers], which do not verify: one warning for each signer, and one for
 * all whose certificate is missing, which are `null` there.
 */
internal fun brokenSignatureWarnings(signers: List<String?>): List<LocalizableText> = signers.distinct().map {
	if (it == null) {
		LocalizableText.of(MessageKey.WARNING_SIGNATURE_UNVERIFIABLE)
	} else {
		LocalizableText.of(MessageKey.WARNING_SIGNATURE_BROKEN, it)
	}
}

/** Whether this is one of the [brokenSignatureWarnings]. */
internal fun LocalizableText.isAboutBrokenSignature(): Boolean = this is LocalizableText.Keyed &&
	(key == MessageKey.WARNING_SIGNATURE_BROKEN || key == MessageKey.WARNING_SIGNATURE_UNVERIFIABLE)

/**
 * The signature among these that keeps DSS from adding a timestamp to their document, or `null` when none does.
 *
 * Signing and extending at B-LT or higher cover every signature of a document, and add a document timestamp first
 * when one of them has no timestamp. DSS adds none while the certificate of a signature that verifies has expired and
 * no timestamp proves that the signature was made before. One that does not verify gains nothing by a timestamp, so
 * its certificate is not looked at ([passOver]).
 */
internal fun List<HeldSignature>.barringTimestamp(): HeldSignature? =
	if (none { it.level == SignatureLevel.PADES_BASELINE_B }) {
		null
	} else {
		firstOrNull { !it.isBroken && it.lapsedOn != null }
	}
