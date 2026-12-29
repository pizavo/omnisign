package cz.pizavo.omnisign.data.repository

import arrow.core.getOrElse
import arrow.core.left
import arrow.core.right
import cz.pizavo.omnisign.ades.policy.AdESPolicy
import cz.pizavo.omnisign.data.file.isDataFile
import cz.pizavo.omnisign.data.util.toKotlinInstant
import cz.pizavo.omnisign.domain.model.config.AlgorithmConstraintsConfig
import cz.pizavo.omnisign.domain.model.config.ResolvedConfig
import cz.pizavo.omnisign.domain.model.config.enums.HashAlgorithm
import cz.pizavo.omnisign.domain.model.config.enums.SignatureLevel
import cz.pizavo.omnisign.domain.model.config.enums.ValidationPolicyType
import cz.pizavo.omnisign.domain.model.config.enums.toDomainOrNull
import cz.pizavo.omnisign.domain.model.config.enums.toDss
import cz.pizavo.omnisign.domain.model.config.service.TimestampServerConfig
import cz.pizavo.omnisign.domain.model.error.ArchivingError
import cz.pizavo.omnisign.domain.model.parameters.ArchivingParameters
import cz.pizavo.omnisign.domain.model.result.*
import cz.pizavo.omnisign.domain.model.text.LocalizableText
import cz.pizavo.omnisign.domain.model.text.shownInReport
import cz.pizavo.omnisign.domain.model.text.shownUrl
import cz.pizavo.omnisign.domain.model.trust.ResolvedTrustAnchor
import cz.pizavo.omnisign.domain.model.trust.TrustScope
import cz.pizavo.omnisign.domain.port.RenewalCheckCache
import cz.pizavo.omnisign.domain.repository.ArchivingRepository
import cz.pizavo.omnisign.domain.repository.ConfigRepository
import cz.pizavo.omnisign.domain.repository.TrustStore
import cz.pizavo.omnisign.domain.service.TimestampHashAlgorithmGuard
import eu.europa.esig.dss.diagnostic.CertificateRevocationWrapper
import eu.europa.esig.dss.diagnostic.CertificateWrapper
import eu.europa.esig.dss.diagnostic.DiagnosticData
import eu.europa.esig.dss.diagnostic.RevocationWrapper
import eu.europa.esig.dss.diagnostic.SignatureWrapper
import eu.europa.esig.dss.diagnostic.TimestampWrapper
import eu.europa.esig.dss.enumerations.CertificateStatus
import eu.europa.esig.dss.enumerations.DigestAlgorithm
import eu.europa.esig.dss.enumerations.RevocationReason
import eu.europa.esig.dss.enumerations.TimestampType
import eu.europa.esig.dss.enumerations.TokenExtractionStrategy
import eu.europa.esig.dss.model.DSSDocument
import eu.europa.esig.dss.model.FileDocument
import eu.europa.esig.dss.model.InMemoryDocument
import eu.europa.esig.dss.model.policy.CryptographicSuite
import eu.europa.esig.dss.model.x509.CertificateToken
import eu.europa.esig.dss.pades.PAdESSignatureParameters
import eu.europa.esig.dss.pades.signature.PAdESService
import eu.europa.esig.dss.pades.validation.PDFDocumentValidator
import eu.europa.esig.dss.policy.EtsiValidationPolicyFactory
import eu.europa.esig.dss.spi.DSSASN1Utils
import eu.europa.esig.dss.spi.DSSUtils
import eu.europa.esig.dss.spi.validation.CertificateVerifier
import eu.europa.esig.dss.spi.validation.CertificateVerifierBuilder
import eu.europa.esig.dss.spi.validation.SignatureValidationContext
import eu.europa.esig.dss.spi.x509.CommonCertificateSource
import eu.europa.esig.dss.spi.x509.aia.AIASource
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.apache.pdfbox.Loader
import java.io.File
import java.util.*
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.cancellation.CancellationException
import kotlin.io.path.Path
import kotlin.time.Clock
import kotlin.time.Duration.Companion.days
import kotlin.time.Instant

private val logger = KotlinLogging.logger {}

/**
 * JVM implementation of [ArchivingRepository] backed by the EU DSS library.
 *
 * Uses [PAdESService.extendDocument] to promote a signed PDF to any higher PAdES level:
 * - **B-T**: embeds an RFC 3161 document timestamp (requires a TSA endpoint).
 * - **B-LT**: additionally embeds CRL/OCSP revocation data.
 * - **B-LTA**: additionally applies an archival document timestamp covering the revocation data.
 *
 * All target levels ≥ B-T require a TSA endpoint in the resolved configuration.
 *
 * Extension uses [DssServiceFactory.buildExtendCertificateVerifier], which — unlike the signing
 * verifier — reports revocation data it could not obtain. For a target of B-LT or higher that
 * condition means the output lacks what the requested level needs, and it is surfaced as
 * [ArchivingResult.revocationDataMissing]; a B-T target needs no revocation data, so it never sets
 * the flag. What DSS says of missing revocation data counts only for a certificate the output holds
 * none for: DSS says so also before it has looked for any, as when it adds the timestamp a B-B
 * document lacks (see [certificatesWithUsableRevocation]). A download that failed counts for a
 * certificate with data as well when that data is older than a signature or timestamp it has to cover
 * (see [certificatesWithStaleRevocation]) and the run obtained none (see
 * [certificatesWithNewRevocation]): the refresh failed, and the document holds what it held before.
 * Revocation data that was obtained but cannot be used sets the flag too, and that is judged on the
 * output itself as well, as DSS does not always report it (see
 * [signingCertificatesWithUnusableRevocation]).
 *
 * An extension that stays below its target is not a failure for DSS either. The level is therefore read
 * back from the output and compared with the one asked for, and the first warning of a result that falls
 * short, or whose level cannot be read back, says so and why ([withLevelShortfall]). DSS extends every
 * signature of a document, so the lowest level among them counts. When none has a baseline level, as plain
 * PKCS#7 ones do not, what the extension added to them counts instead ([readLevelOfAdditions]).
 *
 * A [CancellationException] is passed on rather than returned as an [ArchivingError]: cancelling
 * the coroutine an operation runs in, as stopping a renewal run or a request does, is no failure
 * of the document. A JVM [Error] is returned as an [ArchivingError] (see [loggedDetailsOf]).
 *
 * A document whose streams unpack to too much data gives an [ArchivingError.OversizedDocument] from every
 * operation (see [withinUnpackingLimits]), and one that takes more computing time than [workLimits] allow
 * an [ArchivingError.DocumentTooCostly] (see [DocumentWork]).
 */
class DssArchivingRepository(
	private val configRepository: ConfigRepository,
	private val dssServiceFactory: DssServiceFactory,
	private val warningSanitizer: DssWarningSanitizer,
	private val tspErrorDetector: TspErrorDetector,
	private val revocationErrorDetector: RevocationErrorDetector,
	private val documentInputErrorDetector: DocumentInputErrorDetector,
	private val trustStore: TrustStore,
	private val renewalCheckCache: RenewalCheckCache,
	private val signatureSpaceErrorDetector: SignatureSpaceErrorDetector,
	private val logCapture: DssLogCapture,
	private val timestampHashAlgorithmGuard: TimestampHashAlgorithmGuard,
	private val workLimits: DocumentWorkLimits = DocumentWorkLimits.FOR_ANYONES_DOCUMENTS,
) : ArchivingRepository {
	
	private val adesPolicy = AdESPolicy()

	/** Gives the timestamps of the extensions that are only tried ([rehearse]). */
	private val standIn by lazy { StandInTimestampServer() }

	/**
	 * The dates that decide whether a timestamp's algorithms have aged out, for each set of algorithm
	 * constraints and path of a custom policy file a document was judged under so far, since the renewal
	 * jobs of one run may name profiles with different ones. Read through [algorithmDates].
	 */
	private val algorithmDatesByPolicy =
		ConcurrentHashMap<Pair<AlgorithmConstraintsConfig, String?>, RenewalAlgorithmDates>()

	override suspend fun extendDocument(parameters: ArchivingParameters): OperationResult<ArchivingResult> =
		withinLimits(parameters.inputBytes.size.toLong()) { extend(parameters) }

	/**
	 * Run [operation] on a document of [size] bytes within the limits on the computing time and on the memory it takes.
	 *
	 * @param openedDirectly The document, if [operation] opens it with PDFBox before DSS does.
	 */
	private suspend fun <T> withinLimits(
		size: Long,
		openedDirectly: ByteArray? = null,
		operation: suspend () -> OperationResult<T>,
	): OperationResult<T> =
		withinWorkLimits(workLimits, { ArchivingError.documentTooCostly(details = it.message, cause = it) }) {
			withinUnpackingLimits(size, ArchivingError.unpacksTooLarge(), openedDirectly, operation)
		}

	/**
	 * Do what [extendDocument] does, except for the limits on what the document takes.
	 *
	 * An extension covers every signature of the document. One that is above that level already does not stop it
	 * while another gains from it, but a document whose signatures all are is refused before the timestamp server
	 * is asked for anything.
	 *
	 * One that does not verify gains nothing by the extension, and does not stop it either ([passOver]). It is named in
	 * a warning, and neither its level nor what the document lacks for it alone counts. A document without any
	 * signature that verifies is refused before the timestamp server is asked for anything, too. The signatures a
	 * renewal has given up ([ArchivingParameters.lostSignatures]) are passed over in the same way, but get no warning
	 * here, as the renewal tells of them itself.
	 *
	 * So is one with something else before its PDF header ([DocumentInputErrorDetector.hasBytesBeforeHeader]), and one
	 * that is damaged and would lose something to the extension ([DocumentInputErrorDetector.losesObjectsInUpdate]).
	 * An extended document that lacks something of the original all the same is never returned
	 * ([DocumentInputErrorDetector.keepsAll]), as renewal puts what it gets in the place of the user's file.
	 *
	 * The document timestamps that do harm, as nobody trusts their servers, are passed over, too
	 * ([UntrustedTimestamp]): the document is read and extended as if they were not in it. A warning names each such
	 * server. None is while a signature other than those given up needs one, or while all that they lack is the archive
	 * timestamp that a renewal adds ([TimestampTrust.passedOverWith]), nor while the configured server could not
	 * replace them ([ifReplaceableBy]) or a trusted list could not be loaded, as the list may name the server. The
	 * timestamps that the extension itself adds count as DSS counts them, whoever trusts their server. When nobody
	 * does, a warning says so, and the certificates of the server are kept ([RenewalCheckCache.keepUntrustedServer]),
	 * by which later checks know its timestamps ([passedOverInCheck]).
	 *
	 * The document timestamps that do not verify are always passed over, with a warning
	 * ([TimestampHidingPdfObjectFactory]), and none of them verifies in the extended document
	 * ([TimestampHidingPdfObjectFactory.readyToExtend]). When the extension itself added one, the timestamp server
	 * failed, and the extended document is not returned.
	 *
	 * A renewal keeps an extended document only when its step brought what it was for. So before the timestamp server
	 * is asked for anything, the extension to B-LTA is tried in memory ([rehearse]) and judged by the rule that decides
	 * about the real one ([Extension.refusalFor]). What the certificate of the timestamp server itself needs only shows
	 * in a timestamp by it, so the first document that is not kept for the sake of that does cost timestamps. The
	 * server is remembered then, and the next documents and runs ask about its certificate first ([serverRefusal]).
	 *
	 * The trust anchors are read before the document is parsed or the timestamp server is asked for
	 * anything. An extension without the certificates the user trusts would leave out the revocation data
	 * of every chain they anchor, and would call that expected.
	 */
	@Suppress("TooGenericExceptionCaught", "ReturnCount")
	private suspend fun extend(parameters: ArchivingParameters): OperationResult<ArchivingResult> {
		var tsaUrl: String? = null
		var tsaHashAlgorithm: HashAlgorithm? = null
		return try {
			val config = configRepository.getCurrentConfig()
			val resolvedConfig = parameters.resolvedConfig ?: ResolvedConfig.resolve(
				global = config.global,
				profile = config.activeProfile?.let { config.profiles[it] },
				operationOverrides = null
			).getOrElse { error ->
				return ArchivingError.ExtensionFailed(error.text).left()
			}
			
			if (parameters.targetLevel == SignatureLevel.PADES_BASELINE_B) {
				return ArchivingError.targetLevelNotHigher().left()
			}
			
			val tsConfig = resolvedConfig.timestampServer
				?: return ArchivingError.timestampServerRequired(parameters.targetLevel.name).left()
			tsaUrl = tsConfig.url
			tsaHashAlgorithm = tsConfig.hashAlgorithm
			val hashWarnings = mutableListOf<LocalizableText>()
			timestampHashAlgorithmGuard.refusal(resolvedConfig, hashWarnings)?.let { return it.left() }

			if (!documentInputErrorDetector.looksLikePdf(parameters.inputBytes)) {
				return ArchivingError.malformedPdf(details = NO_PDF_HEADER).left()
			}
			if (documentInputErrorDetector.hasBytesBeforeHeader(parameters.inputBytes)) {
				return ArchivingError.bytesBeforePdf().left()
			}
			if (documentInputErrorDetector.losesObjectsInUpdate(parameters.inputBytes)) {
				return ArchivingError.breaksWhenChanged().left()
			}

			val anchors = trustStore.resolve(TrustScope.of(resolvedConfig.profileName)).getOrElse { return it.left() }

			val dssLevel = parameters.targetLevel.toDss()
			val statusAlert = CollectingStatusAlert()
			val (service, verifier, tlWarnings, revocationDownloads) =
				buildExtendService(resolvedConfig, anchors, tsConfig, statusAlert)

			val downloads = searchDownloads(resolvedConfig)

			/** What is known of the servers of the document timestamps in [bytes]. */
			fun timestampTrustIn(bytes: ByteArray): TimestampTrust = if (tlWarnings.isEmpty()) {
				readTimestampTrust(bytes, verifier, downloads, pdfObjectFactory(verifier))
			} else {
				TimestampTrust.UNKNOWN
			}

			val untrusted = timestampTrustIn(parameters.inputBytes).ifReplaceableBy(tsConfig.url, verifier, downloads)
				.passedOverWith(parameters.lostSignatures)
			val hidden = untrusted.ids()
			val reading = pdfObjectFactory(verifier, hidden)
			service.setPdfObjFactory(SignatureHidingPdfObjectFactory(reading))
			val signatures = readHeldSignatures(parameters.inputBytes, verifier, reading)
			val brokenTimestamps = reading.broken
			val broken = signatures.brokenIds() + parameters.lostSignatures
			val before = signatures.associate { it.id to it.level }
			val held = signatures.filterNot { it.isBroken }.associate { it.id to it.level }
			if (signatures.isNotEmpty() && held.isEmpty()) {
				return ArchivingError.signaturesBroken(details = signatures.joinToString { shownInReport(it.signer) }).left()
			}
			if (held.isNotEmpty() && held.values.all { it > parameters.targetLevel }) {
				return ArchivingError.signaturesAboveTarget().left()
			}
			verifier.passOver(broken)
			val renewalReason =
				parameters.renewalReason.takeIf { parameters.targetLevel == SignatureLevel.PADES_BASELINE_LTA }
			val needsTimestamp = signatures.any { it.level == SignatureLevel.PADES_BASELINE_B }
			val document = InMemoryDocument(reading.readyToExtend(parameters.inputBytes), parameters.inputName)
			if (renewalReason != null) {
				val trial = rehearse(document, resolvedConfig, anchors, broken, hidden, before).extension
				trial.refusalFor(renewalReason)?.let { return it.left() }
				if (!trial.keepsDocument()) return ArchivingError.breaksWhenChanged().left()
				if (needsTimestamp && !trial.isUrgent) {
					serverRefusal(tsConfig.url, verifier)?.let { return it.left() }
				}
			}
			val extendParams = PAdESSignatureParameters().apply {
				setSignatureLevel(dssLevel)
				dssServiceFactory.applyTimestampContentSize(this)
				dssServiceFactory.applyTimestampHashAlgorithm(this, tsConfig.hashAlgorithm)
				passOver(broken)
			}
			val logSession = logCapture.start()
			try {
				val extendedDocument = service.extendDocument(document, extendParams)

				val warnings = statusAlert.drain() + logSession.stop()

				val outputBytes = withContext(Dispatchers.IO) {
					extendedDocument.openStream().use { it.readAllBytes() }
				}
				if (!documentInputErrorDetector.keepsAll(parameters.inputBytes, outputBytes)) {
					return ArchivingError.breaksWhenChanged().left()
				}
				val achieved = readPadesLevel(outputBytes, verifier, reading, broken)
				if ((reading.broken - brokenTimestamps).isNotEmpty()) {
					return ArchivingError.timestampNotVerified(shownUrl(tsConfig.url)).left()
				}
				val reached = achieved ?: readLevelOfAdditions(outputBytes, verifier, reading, broken)
				val added = timestampTrustIn(outputBytes).untrusted
					.addedTo(parameters.inputBytes, dssServiceFactory.buildPdfObjectFactory())
				keepServer(tsConfig.url, added)
				if (parameters.targetLevel == SignatureLevel.PADES_BASELINE_T &&
					losesLongTermData(held, outputBytes, verifier, hidden)
				) {
					return ArchivingError.longTermDataLost().left()
				}

				val fallsShort = reached == null || reached < parameters.targetLevel
				val extension = Extension(
					parameters.inputBytes, outputBytes, parameters.targetLevel, verifier, anchors,
					warnings,
					brokenSignatureWarnings(signatures.brokenSigners()) + untrusted.warnings() +
						added.warningsOfAdded() + hashWarnings + tlWarnings + revocationDownloads.warnings() +
						listOfNotNull(fieldLockWarning(InMemoryDocument(outputBytes))),
					broken,
					hidden,
					before,
					brokenTimestamps,
				)
				if (renewalReason != null && needsTimestamp) {
					renewalCheckCache.keepDoubtedServer(
						tsConfig.url,
						extension.refusalFor(renewalReason)?.let { extension.lastTimestampServer() }.orEmpty(),
					)
				}
				val sanitized = extension.sanitized
					.let { if (fallsShort) it.withLevelShortfall(reached, parameters.targetLevel) else it }

				ArchivingResult(
					outputBytes = outputBytes,
					outputName = parameters.inputName,
					newSignatureLevel = (reached ?: parameters.targetLevel).name,
					annotatedWarnings = sanitized.annotatedSummaries.filterNot(added::saysMoreThan),
					rawWarnings = sanitized.raw,
					revocationDataMissing = extension.isDataMissing,
					achievedLevel = achieved,
					revocationNotRefreshed = sanitized.revocationNotRefreshed && extension.needsRevocationData,
					missingDataUnobtainable = extension.isDataUnobtainable,
					hidesMissingData = extension.hidesMissingData,
				).right()
			} finally {
				logSession.stop()
			}
		} catch (e: CancellationException) {
			throw e
		} catch (e: Exception) {
			val url = tsaUrl
			val details = tspErrorDetector.details(e, url)
			if (url != null &&
				(tspErrorDetector.isTspException(e) || tspErrorDetector.isTimestampRequestFailure(e, url))
			) {
				return ArchivingError.TimestampFailed(
					tspErrorDetector.userMessage(e, url, tsaHashAlgorithm),
					details = details,
					cause = e,
					kind = tspErrorDetector.classify(e, url),
				).left()
			}
			
			if (documentInputErrorDetector.isEncrypted(e, parameters.inputBytes)) {
				return ArchivingError.pdfEncrypted(details = details, cause = e).left()
			}

			if (documentInputErrorDetector.isDamaged(e, parameters.inputBytes)) {
				return ArchivingError.malformedPdf(details = details, cause = e).left()
			}

			if (signatureSpaceErrorDetector.isSignatureTooLarge(e)) {
				return ArchivingError.timestampTooLarge(details = details, cause = e).left()
			}

			if (revocationErrorDetector.isRevocationException(e)) {
				ArchivingError.revocationInfoFailed(details = details, cause = e).left()
			} else {
				ArchivingError.extensionFailed(details = details, cause = e).left()
			}
		} catch (e: Error) {
			ArchivingError.extensionFailed(details = loggedDetailsOf(e), cause = e).left()
		}
	}
	
	/**
	 * What an extension of [input] to [targetLevel] made of it, [output], and what the [warnings] that DSS gave on the
	 * way say of that.
	 *
	 * [extendDocument] reports a document by this, and judges by it whether a renewal would keep one that was only
	 * tried ([rehearse]), so that the two cannot disagree.
	 *
	 * @param verifier The verifier of the extension.
	 * @param anchors The directly-trusted certificates [verifier] was built with.
	 * @param ownWarnings What this app has to say of the extension itself.
	 * @param broken The DSS identifiers of the signatures that do not verify, or that are lost. What the document lacks
	 *   for them alone counts for nothing.
	 * @param hidden The DSS identifiers of the document timestamps the extension passed over ([UntrustedTimestamp]).
	 * @param before The level each signature was at before, by its DSS identifier.
	 * @param brokenTimestamps The DSS identifiers of the document timestamps that do not verify, to warn of. DSS saw
	 *   none of them ([TimestampHidingPdfObjectFactory]), so it says nothing of them.
	 */
	private inner class Extension(
		private val input: ByteArray,
		private val output: ByteArray,
		private val targetLevel: SignatureLevel,
		private val verifier: CertificateVerifier,
		anchors: List<ResolvedTrustAnchor>,
		private val warnings: List<String>,
		private val ownWarnings: List<LocalizableText>,
		private val broken: Set<String>,
		private val hidden: Set<String>,
		private val before: Map<String, SignatureLevel>,
		private val brokenTimestamps: Set<String> = emptySet(),
	) {
		/** Whether the document is to have revocation data now. */
		val needsRevocationData = targetLevel >= SignatureLevel.PADES_BASELINE_LT

		/**
		 * The document as DSS reads it now without the [hidden] timestamps, or `null` when it needs no revocation data
		 * or cannot be read.
		 */
		val finished: DiagnosticData?

		/** The certificates that DSS finds not to be revoked when it reads the [finished] document. */
		private val foundGood: Set<String>

		init {
			val (document, notRevoked) = findingNotRevoked(verifier) {
				if (needsRevocationData) diagnosticDataOrNull(output, verifier, hidden) else null
			}
			finished = document
			foundGood = notRevoked
		}

		/** The OCSP answers in the document that do not count ([refusedAnswers]). */
		val refused: Map<String, Set<String>> = finished?.let { refusedAnswers(it, verifier, anchors) }.orEmpty()

		/** The certificates in the document, which is read again for them only when one is asked for. */
		private val held by lazy { certificatesIn(output, pdfObjectFactory(verifier)) }

		/** The certificates that the document uses, or `null` when it was not read. */
		private val used: Set<String>? = finished?.usedCertificates?.mapTo(mutableSetOf()) { it.id }

		/** The certificates that only [broken] signatures use. */
		private val usedByBroken: Set<String> = finished?.signatures.orEmpty()
			.partition { it.id in broken }
			.let { (unsound, sound) -> certificatesOfNoneBut(unsound, sound) }

		/** The certificates that need newer data ([certificatesWithStaleRevocation]), but none [usedByBroken]. */
		private val outdated: Set<String> =
			finished?.let { certificatesWithStaleRevocation(it, targetLevel, refused) }.orEmpty() - usedByBroken

		/** What the warnings say of the whole document, apart from its [broken] signatures. */
		val sanitized: SanitizedWarnings = sanitize { true }

		/** Whether the document lacks revocation data that it is to have. */
		val isDataMissing: Boolean = sanitized.longTermMaterialMissing && needsRevocationData

		/** The level each signature counts at in renewal now ([renewalLevels]). */
		val levels: Map<SignatureWrapper, SignatureLevel> by lazy {
			renewalLevels(finished?.signatures.orEmpty()) {
				readLevelsOfAdditions(output, verifier, pdfObjectFactory(verifier, hidden))
			}
		}

		/** The certificates no later run looks for data for ([certificatesPastHelp], [certificatesSealedBefore]). */
		private val pastHelp: Set<String> by lazy {
			finished?.let {
				certificatesPastHelp(it, levels, refused, Clock.System.now()) +
					certificatesSealedBefore(it, before, broken)
			}.orEmpty()
		}

		/** Whether some data is missing and all of it is for certificates that are [pastHelp]. */
		val isDataUnobtainable: Boolean = isDataMissing && pastHelp.isNotEmpty() && !isDataAwaited { true }

		/** Whether the document lacks data that a later run may still obtain. */
		val isIncomplete: Boolean = isDataMissing && !isDataUnobtainable

		/** The signatures, apart from the [broken] ones, that were below B-LT before and no longer are. */
		private val broughtUp: List<SignatureWrapper> by lazy {
			levels.keys.filter {
				it.id !in broken && levels.getValue(it) >= SignatureLevel.PADES_BASELINE_LT &&
					levelBefore(it) < SignatureLevel.PADES_BASELINE_LT
			}
		}

		/**
		 * Whether a signature that this extension [broughtUp] lacks data that a later run may still obtain. No later
		 * run would look for it, as the signature reads as complete.
		 *
		 * What is missing for a certificate that only the other signatures use says nothing against the document: one
		 * that is still below B-LT is looked at again, and one that had data before keeps what it had. A certificate
		 * that a signature brought up uses too counts, and so does one that no signature is known to use.
		 *
		 * When the certificate behind a timestamp that no other covered before [ends soon][endSoon], no data is worth
		 * the wait: what that timestamp protects would be lost for good.
		 */
		val hidesMissingData: Boolean by lazy {
			isIncomplete && broughtUp.isNotEmpty() && !endSoon(uncoveredBefore) &&
				certificatesOfNoneBut(levels.keys.filterNot { it in broughtUp }, broughtUp)
					.let { elsewhere -> isDataAwaited { it !in elsewhere } }
		}

		/**
		 * The certificates behind the timestamps of the original document that no other in it covers, apart from those
		 * that protect none but [broken] signatures.
		 */
		private val uncoveredBefore: List<CertificateWrapper?>
			get() = relevantTimestamps(finished?.timestampList.orEmpty().filterNot(::isAdded))
				.filter { timestamp -> timestamp.timestampedSignatures.any { it.id !in broken } }
				.map { it.signingCertificate }

		/** Whether the extension added [timestamp]: what it covers ends behind the [input], which stays as it was. */
		private fun isAdded(timestamp: TimestampWrapper): Boolean =
			timestamp.pdfRevision?.signatureByteRange.orEmpty().takeLast(2).sumOf { it.toLong() } > input.size

		/**
		 * Whether the certificate of a signer or of a timestamp server in the document [ends soon][endSoon], so that a
		 * renewal cannot wait until the configured server is out of doubt ([serverRefusal]).
		 */
		val isUrgent: Boolean
			get() {
				val signers = finished?.signatures.orEmpty().filterNot { it.id in broken }.map { it.signingCertificate }
				return endSoon(signers + finished?.timestampList.orEmpty().map { it.signingCertificate })
			}

		/** Whether one of [certificates] ends within the time that a server stays in doubt, a week. */
		private fun endSoon(certificates: List<CertificateWrapper?>): Boolean {
			val now = Clock.System.now()
			return certificates.mapNotNull { it?.notAfter?.toKotlinInstant() }
				.any { it > now && it <= now + RenewalCheckCache.SERVER_DOUBT_LASTS }
		}

		/**
		 * Why a renewal for [reason] does not keep the document, or `null` when it does, as far as the document tells.
		 *
		 * A step that is to obtain revocation data has to bring every signature up to B-LT with all the data that a
		 * later run may still obtain. One that seals what there is may leave a signature below B-LT that was there
		 * before, as long as it takes no other down there, and brings none up without all of its data
		 * ([hidesMissingData]). The renewal run goes by the same rule when it decides about the document.
		 */
		fun refusalFor(reason: RenewalReason): ArchivingError? {
			val (belowLt, others) = levels.keys.filterNot { it.id in broken }
				.partition { levels.getValue(it) < SignatureLevel.PADES_BASELINE_LT }
			val short = belowLt.filter { reason.obtainsData || levelBefore(it) >= SignatureLevel.PADES_BASELINE_LT }
			val (untrusted, awaiting) = short.partition { leadsToNoTrust(it, verifier) }
			return when {
				awaiting.isNotEmpty() -> ArchivingError.revocationDataAwaited(namesOf(awaiting))
				untrusted.isNotEmpty() -> ArchivingError.chainUntrusted(namesOf(untrusted))
				reason.obtainsData && isIncomplete ->
					ArchivingError.revocationDataAwaited(namesOf(waitingAmong(others)))
				hidesMissingData -> ArchivingError.revocationDataAwaited(namesOf(waitingAmong(broughtUp)))
				else -> null
			}
		}

		/**
		 * Those of [signatures] to name when data is missing for some certificate in the document: the ones that use
		 * such a certificate ([certificatesOf]). When none is known to, all that were not archived before are named.
		 */
		private fun waitingAmong(signatures: List<SignatureWrapper>): List<SignatureWrapper> =
			signatures.filter { signature -> certificatesOf(signature).let { own -> isDataAwaited { it in own } } }
				.ifEmpty { signatures.filter { levelBefore(it) < SignatureLevel.PADES_BASELINE_LTA } }

		/** The level [signature] was at before the extension. */
		private fun levelBefore(signature: SignatureWrapper): SignatureLevel =
			before[signature.id] ?: levels.getValue(signature)

		/** Whether nothing of the document is lost ([DocumentInputErrorDetector.keepsAll]). */
		fun keepsDocument(): Boolean = documentInputErrorDetector.keepsAll(input, output)

		/** The certificates of the server that made the archive timestamp added last, DER-encoded, its own first. */
		fun lastTimestampServer(): List<ByteArray> =
			relevantTimestamps(finished?.timestampList.orEmpty()).lastOrNull()
				?.certificateChain.orEmpty().mapNotNull { it.binaries }

		/** Whether data that a later run may still obtain is missing for one of the objects that [concerns] accepts. */
		private fun isDataAwaited(concerns: (String?) -> Boolean): Boolean =
			sanitize { it !in pastHelp && concerns(it) }.longTermMaterialMissing

		/**
		 * Whom it concerns what DSS says of the object with this [id]: that object, and when it is the certificate of
		 * an OCSP responder, also those that the responder answered for and that are [outdated].
		 *
		 * DSS looks for revocation data about a responder too, and when it finds none, it takes no answer of that
		 * responder into the document. This is no matter for a certificate that has new enough data from elsewhere, nor
		 * for the document as a whole, unless it uses the responder for something else, such as an older answer.
		 */
		private fun concernedBy(id: String?): Set<String?> {
			val check = verifier.revocationDataVerifier as? OcspResponderVerifier
			val answered = id?.let { check?.answeredFor(it) }.orEmpty()
			val waiting = answered intersect outdated
			return if (answered.isEmpty() || used == null || id in used) waiting + id else waiting
		}

		/**
		 * What the warnings say of the objects that [concerns] accepts, but not of those [usedByBroken]. What they say
		 * of an OCSP responder counts for the certificates that wait for its answers too ([concernedBy]).
		 */
		private fun sanitize(concerns: (String?) -> Boolean): SanitizedWarnings {
			val unusable = finished?.let(::signingCertificatesWithUnusableRevocation).orEmpty()
			return warningSanitizer.sanitize(
				warnings,
				suppressedCategories = if (needsRevocationData) emptySet() else TIMESTAMP_SUPPRESSED_CATEGORIES,
				findings = mapOf(
					DssWarningSanitizer.WarningCategory.REVOCATION_AFTER_CERTIFICATE_EXPIRY to unusable,
					DssWarningSanitizer.WarningCategory.TIMESTAMP_BROKEN to brokenTimestamps,
				).filterValues { it.isNotEmpty() },
				ownWarnings = ownWarnings,
				embeddedFor = finished?.let { certificatesWithUsableRevocation(it, refused) }.orEmpty(),
				notRevoked = finished?.let { certificatesNotRevoked(it, refused, foundGood) }.orEmpty(),
				staleFor = outdated,
				obtainedFor = { certificatesWithNewRevocation(it, finished, input, verifier, refused) },
				withoutIssuer = { certificates -> holdersWithoutIssuer(certificates, verifier) { held } },
				concerns = { id -> concernedBy(id).any { it !in usedByBroken && concerns(it) } },
			)
		}
	}

	/**
	 * Whether a signature that [held] long-term validation data, which it does from B-LT on, no longer does in
	 * the [extended] document, or cannot be found there.
	 *
	 * An extension to B-T can take a signature that far down. DSS reads one at B-LT only while the document
	 * holds revocation data for the certificates of every timestamp but the last, and the document timestamp
	 * the extension adds covers the one that was last until then. The extension brings no revocation data for
	 * the certificate of that one, so unless the document has some already, as when both are of one authority,
	 * every signature below the new timestamp drops to B-T. An extension to B-LT or B-LTA embeds that data, and
	 * one that cannot falls short of its target, which is reported.
	 *
	 * @param held The level whose additions each signature that verifies held before, by its DSS identifier, as
	 *   [readLevelsOfAdditions] gives it.
	 * @param hidden The DSS identifiers of the document timestamps the extension passed over.
	 */
	private fun losesLongTermData(
		held: Map<String, SignatureLevel>,
		extended: ByteArray,
		verifier: CertificateVerifier,
		hidden: Set<String>,
	): Boolean {
		val withLongTermData = held.filterValues { it >= SignatureLevel.PADES_BASELINE_LT }.keys
		if (withLongTermData.isEmpty()) return false
		val holds = readLevelsOfAdditions(extended, verifier, pdfObjectFactory(verifier, hidden))
		return withLongTermData.any { id -> holds[id].let { it == null || it < SignatureLevel.PADES_BASELINE_LT } }
	}

	/**
	 * Assess [filePath] under the trust anchors and algorithm dates of [resolvedConfig], or of the
	 * active profile when it is `null` (see [ArchivingRepository.needsArchivalRenewal]).
	 *
	 * A cached verdict is replayed only when the profile that reached it is the one judging now,
	 * since another profile's anchors can read the same file at another level, and only while the
	 * dates that decide when its algorithms age out are the ones it was reached with, since an
	 * algorithm given an earlier date can make the file due at once. It is never replayed when the
	 * configuration could not be resolved, which leaves the profile unknown, nor when it was cached
	 * before the profile or the dates were recorded. Edits to the profile's own trust anchors or
	 * trusted lists go unnoticed, so a verdict reached before one is replayed until the file changes
	 * or, unless it is terminal, until it falls due.
	 *
	 * Anchors the trust store cannot read fail the assessment, before a cached verdict is replayed too:
	 * the renewal the assessment decides on would fail for the same reason, so a run that reported the
	 * document as not needing one would hide that until the deadline is near or past.
	 *
	 * When the configuration could not be resolved, or a trusted list it uses failed to load, the file is
	 * judged without the anchors that are missing, and that verdict is not cached, so it cannot outlive
	 * the problem.
	 *
	 * The document timestamps that do harm, as nobody trusts their servers, are passed over, as in the extension that
	 * follows ([UntrustedTimestamp]), but for the newest one of the file when it is by the configured server
	 * ([passedOverInCheck]). They prove no signature, seal no data and set no deadline. A verdict on a file
	 * that has any such timestamp is not cached either, so that it counts again as soon as somebody trusts its
	 * server, and no longer counts once another server is configured. Neither is one on a file with a timestamp of
	 * which nobody can tell yet who trusts its server ([TimestampTrust.isSettled]), as it may have to be passed over
	 * tomorrow. While the anchors that are missing may be the ones that say so, none is passed over.
	 *
	 * Those that do not verify are passed over in every check ([TimestampHidingPdfObjectFactory]), even when their
	 * servers are trusted. That changes only with the file, so a verdict without them can be cached. But a verdict
	 * without one that lacks the certificate of its server ([TimestampHidingPdfObjectFactory.unattributed]) is not, as
	 * that timestamp counts as soon as the user trusts the certificate. While a trusted list that failed to load may
	 * hold the certificate, a file that only such a timestamp could save fails the assessment, rather than being given
	 * up.
	 *
	 * Nor is any when the document could not be archived without them, because nothing would be left to save, nothing
	 * else that counts would prove one of the signatures left, or the configured server could not replace them
	 * ([ifReplaceableBy]). DSS would refuse the extension then, or the extension would count them itself or come to
	 * nothing. Such a document is judged as if all its timestamps counted, and waits for them to, rather than being
	 * given up. So is one whose timestamps lack only an archive timestamp to keep what proves a signature
	 * ([TimestampTrust.lackOnlySeal]), as the extension counts them then. But what the document needs without them is
	 * due all the same.
	 */
	override suspend fun needsArchivalRenewal(
		filePath: String,
		renewalBufferDays: Int,
		resolvedConfig: ResolvedConfig?,
	): OperationResult<RenewalAssessment> =
		withinLimits(File(filePath).length()) { assessRenewal(filePath, renewalBufferDays, resolvedConfig) }

	/**
	 * Do what [needsArchivalRenewal] describes, except for the limits on what the document takes.
	 *
	 * @param passesOver Whether any document timestamp is passed over ([UntrustedTimestamp]).
	 * @param due What the document needs without the timestamps that would be passed over, if anything. An extension
	 *   gives it that with these in sight when an archive timestamp is all they lack ([TimestampTrust.lackOnlySeal]).
	 */
	@Suppress("TooGenericExceptionCaught", "ReturnCount")
	private suspend fun assessRenewal(
		filePath: String,
		renewalBufferDays: Int,
		resolvedConfig: ResolvedConfig?,
		passesOver: Boolean = true,
		due: RenewalAssessment? = null,
	): OperationResult<RenewalAssessment> {
		return try {
			val file = File(filePath)
			if (!file.exists()) {
				return ArchivingError.fileNotFound(filePath).left()
			}

			val now = Clock.System.now()
			val renewalThreshold = now + renewalBufferDays.days
			val resolved = resolvedConfig ?: activeResolvedConfig()
			val profile = resolved?.profileName
			val algorithmDates = algorithmDates(resolved)
			val anchors = inspectionAnchors(resolved).getOrElse { return it.left() }

			val cached = renewalCheckCache.get(filePath)
			if (cached != null &&
				resolved != null &&
				cached.profileRecorded &&
				cached.profile == profile &&
				cached.algorithmDates != null &&
				cached.algorithmDates == algorithmDates.fingerprint &&
				cached.untrustedTimestampsPassedOver &&
				cached.sizeBytes == file.length() &&
				cached.lastModifiedMillis == file.lastModified()
			) {
				if (cached.terminal) {
					return RenewalAssessment.unrecoverable(
						RenewalReason.BELOW_LT, cached.earliestRenewalAt,
						expiredSigners = cached.lostSignatures.map { it.signer ?: it.id },
					).right()
				}
				if (now < cached.earliestRenewalAt - renewalBufferDays.days) {
					return RenewalAssessment.notNeeded().copy(lostSignatures = cached.lostSignatures).right()
				}
			}

			val inspection = levelInspection(resolved, anchors)
			val cacheable =
				resolved != null && inspection.tlWarnings.isEmpty() && algorithmDates.fingerprint != null
			val document = FileDocument(file)
			val reading = pdfObjectFactory(inspection.verifier)
			val everything = validatorOf(document, inspection.verifier, reading)
			val timestampTrust = if (passesOver && resolved != null && inspection.tlWarnings.isEmpty()) {
				val downloads = searchDownloads(resolved)
				everything.timestampTrust(inspection.verifier, downloads)
					.ifReplaceableBy(resolved.timestampServer?.url, inspection.verifier, downloads)
			} else {
				TimestampTrust.UNKNOWN
			}
			val hidden = passedOverInCheck(timestampTrust.untrusted, resolved)
			val validator = if (hidden.isEmpty()) {
				everything
			} else {
				validatorOf(document, inspection.verifier, pdfObjectFactory(inspection.verifier, hidden))
			}
			val diagnosticData = validator.validateDocument().diagnosticData
			val signatures = diagnosticData.signatures

			if (signatures.isEmpty()) {
				renewalCheckCache.remove(filePath)
				if (documentInputErrorDetector.hidesSignature(file.readBytes())) {
					return ArchivingError.breaksWhenChanged().left()
				}
				return RenewalAssessment.noSignature().right()
			}

			val refused = refusedAnswers(diagnosticData, inspection.verifier, anchors.orEmpty())
			val levels = renewalLevels(signatures) {
				validator.signatures.associate { it.id to it.levelOfAdditions() }
			}
			val (broken, sound) = signatures.partition(::isBroken)
			val passedOver = timestampTrust.untrusted.ids()
			val inNeed = timestampTrust.signaturesInNeedOf(passedOver)
			val needsTimestamp = signatures.any { hasNoTimestampBut(passedOver, it) }
			val hopeless = sound.filter { isLost(it, levels.getValue(it), now, refused) }
			val doubted = if (hopeless.size < sound.size || needsTimestamp) {
				hopeless
			} else {
				hopeless.filter { levels.getValue(it) < SignatureLevel.PADES_BASELINE_LT }
			}
			val refreshed by lazy {
				resolved?.let {
					withNewRevocationData(
						document, reading, it, anchors.orEmpty(), now, broken.idsOf { true }, passedOver,
						before = levels.mapKeys { (signature) -> signature.id },
					)
				}
			}
			val givenUp = doubted.filter {
				levels.getValue(it) == SignatureLevel.PADES_BASELINE_B || refreshed?.lost?.contains(it.id) ?: true
			}

			/**
			 * Whether DSS would refuse an extension for the sake of this signature, whose data in itself counts, or the
			 * extension would pass no timestamp over for its sake ([TimestampTrust.passedOverWith]).
			 */
			fun isUnproven(signature: SignatureWrapper): Boolean = signature.id in inNeed ||
				levels.getValue(signature) > SignatureLevel.PADES_BASELINE_B && hasExpired(signature, now) &&
				refreshed?.let { signature.id in it.unproven - it.lost } == true

			/** Whether a renewal would extend the document for the sake of [others]. */
			fun isExtensionDue(others: List<SignatureWrapper>): Boolean = due != null ||
				others.any { levels.getValue(it) < SignatureLevel.PADES_BASELINE_LTA } || dueRenewal(
					timestampsOf(others, besides = signatures - others.toSet(), diagnosticData.timestampList),
					now, renewalThreshold, algorithmDates,
				) != null

			val barring = signaturesBarringExtension(
				levels, (broken + givenUp.filter { levels.getValue(it) > SignatureLevel.PADES_BASELINE_B }).toSet(),
				now, resolved,
			).toSet()
			val standing = sound - givenUp.toSet()
			val barred = standing.unlessAll { it in barring }
			val provable = standing - barred.toSet()
			val untrusted = if (resolved != null && inspection.tlWarnings.isEmpty()) {
				provable.unlessAll {
					levels.getValue(it) < SignatureLevel.PADES_BASELINE_LT &&
						leadsToNoTrust(it, inspection.verifier, passedOver)
				}
			} else {
				emptyList()
			}
			val remaining = provable - untrusted.toSet()
			val unproven = if (remaining.size > 1 && isExtensionDue(remaining)) {
				remaining.unlessAll(::isUnproven)
			} else {
				emptyList()
			}
			val withoutProof = barred + unproven
			val lost = givenUp + withoutProof + untrusted
			val settled = cacheable && timestampTrust.isSettled && timestampTrust.untrusted.isEmpty() &&
				reading.unattributed.isEmpty() && withoutProof.isEmpty() && untrusted.isEmpty() && givenUp.all {
					levels.getValue(it) == SignatureLevel.PADES_BASELINE_B ||
						refreshed?.answered?.contains(it.id) ?: false
				}
			val kept = sound - lost.toSet()
			val needsPassedOver = passedOver.isNotEmpty() && sound.isNotEmpty() &&
				(barring.containsAll(kept) || isExtensionDue(kept) && kept.any(::isUnproven))
			if (needsPassedOver) {
				return assessRenewal(filePath, renewalBufferDays, resolvedConfig, passesOver = false)
			}
			val mayLackServer =
				reading.unattributed.isNotEmpty() && (resolved == null || inspection.tlWarnings.isNotEmpty())
			if (mayLackServer && sound.isNotEmpty() && barring.containsAll(kept)) {
				renewalCheckCache.remove(filePath)
				val reasons = listOf(
					"$filePath holds a timestamp without the certificate of its server, which may be in a trusted " +
						"list that could not be loaded.",
				) + inspection.tlWarnings.map { it.english() }
				return ArchivingError.renewalStatusUndeterminable(details = reasons.joinToString(" ")).left()
			}
			val belowLt = kept.filter { levels.getValue(it) < SignatureLevel.PADES_BASELINE_LT }
			val unsealed = kept.filter { levels.getValue(it) == SignatureLevel.PADES_BASELINE_LT }
			val archived = kept.filter { levels.getValue(it) == SignatureLevel.PADES_BASELINE_LTA }
			val unusable =
				unsealed.filterNot { hasUsableSigningCertificateRevocation(it, refused, levels.getValue(it)) }
			val signers = validator.signatures.associate { it.id to it.signerName() }
			val lostSignatures = lost.map {
				lostSignature(it, isUnproven = it in withoutProof, isUntrusted = it in untrusted || it.id in inNeed)
			} + broken.map { LostSignature(it.id, signers[it.id], expiredAt = null) }
			val archiveTimestamps =
				timestampsOf(archived, besides = signatures - archived.toSet(), diagnosticData.timestampList)
			val dueSeal = if (archived.size == kept.size) {
				null
			} else {
				dueRenewal(archiveTimestamps, now, renewalThreshold, algorithmDates)
			}

			/**
			 * The renewal of an archive timestamp that is due, when no newer data can be had for one of [unsealed], or
			 * when a run would not keep the document with it, as data for another certificate is missing.
			 */
			fun dueSealWithoutNewData(): RenewalAssessment? = dueSeal?.takeIf {
				refreshed?.let { new -> new.isIncomplete || unsealed.any { it.id in new.outdated } } ?: true
			}

			val assessed = when {
				sound.isEmpty() -> {
					renewalCheckCache.remove(filePath)
					RenewalAssessment.unrecoverable(RenewalReason.SIGNATURES_BROKEN).right()
				}

				kept.isEmpty() -> assessLost(filePath, file, lost, profile, algorithmDates, settled)

				barring.containsAll(kept) -> {
					renewalCheckCache.remove(filePath)
					RenewalAssessment.unrecoverable(
						RenewalReason.BELOW_LT, barring.minOf { it.signingCertificate.notAfter.toKotlinInstant() },
						expiredSigners = barring.map(::signerOf),
					).right()
				}

				belowLt.isNotEmpty() -> dueSeal?.also { renewalCheckCache.remove(filePath) }?.right()
					?: assessBelowLt(filePath, belowLt, now, refused)

				unusable.isNotEmpty() || unsealed.any { isStale(it, refused) } ->
					dueSealWithoutNewData()?.also { renewalCheckCache.remove(filePath) }?.right()
						?: if (unusable.isNotEmpty()) {
							assessUnusableRevocation(filePath, unsealed, unusable.filter { hasExpired(it, now) })
						} else {
							assessLt(filePath, unsealed, refused)
						}

				unsealed.isNotEmpty() -> assessLt(filePath, unsealed, refused)

				due != null -> due.copy(sealsRefresh = due.reason == RenewalReason.LT_REFRESH_NEEDED).right()

				else -> assessArchival(
					filePath, file, archiveTimestamps, now, renewalThreshold,
					profile, algorithmDates, settled, lostSignatures,
				)
			}.map {
				val judged = it.copy(unreadPolicyFile = algorithmDates.unreadPolicyFile)
				if (it.need == RenewalNeed.UNRECOVERABLE) {
					judged
				} else {
					judged.copy(
						lostSignatures = lostSignatures,
						signaturesBelowLt = belowLt.mapTo(mutableSetOf()) { signature -> signature.id },
						sealsRefresh = it.sealsRefresh ||
							it.reason == RenewalReason.LT_REFRESH_NEEDED && needsTimestamp,
					)
				}
			}
			if (!timestampTrust.lackOnlySeal) return assessed
			val needed = assessed.getOrElse { return it.left() }.takeIf { it.need == RenewalNeed.NEEDED }
			assessRenewal(filePath, renewalBufferDays, resolvedConfig, passesOver = false, due = needed)
		} catch (e: CancellationException) {
			throw e
		} catch (e: Exception) {
			ArchivingError.renewalCheckFailed(details = e.message, cause = e).left()
		} catch (e: Error) {
			ArchivingError.renewalCheckFailed(details = loggedDetailsOf(e), cause = e).left()
		}
	}

	/**
	 * The dates the algorithms of a document's timestamps are held to when it is judged under
	 * [resolved]: the default validation policy's and those of the custom policy file that configuration
	 * validates under, if it does, each with its expiration date overrides, as validation applies them.
	 * The default policy counts beside a custom one because the document is validated elsewhere too. The
	 * policies are loaded once for each set of constraints and file, and not for each document. Without a
	 * configuration, the default policy's own dates apply.
	 */
	private fun algorithmDates(resolved: ResolvedConfig?): RenewalAlgorithmDates {
		val validation = resolved?.validation
		val constraints = validation?.algorithmConstraints ?: AlgorithmConstraintsConfig()
		val customPolicy = validation?.takeIf { it.policyType == ValidationPolicyType.CUSTOM_FILE }
			?.let { it.customPolicyPath.orEmpty() }
		return algorithmDatesByPolicy.computeIfAbsent(constraints to customPolicy) {
			val default = runCatching { adesPolicy.cryptographicSuite(constraints) }.getOrNull()
			val custom = customPolicy?.let { customSuite(it, constraints) }
			RenewalAlgorithmDates(
				suites = if (customPolicy == null) listOf(default) else listOf(default, custom),
				unreadPolicyFile = customPolicy.takeIf { custom == null },
			)
		}
	}

	/**
	 * The cryptographic suite of the validation policy file at [path] with [constraints], or `null`,
	 * with a warning in the log, when there is no such file or it cannot be read as a policy: renewal then
	 * goes by the default policy alone rather than not at all, and caches no verdict. DSS reads a policy's
	 * dates only when it is asked for its algorithms, so they are asked for here, where a date format it
	 * cannot use fails as any other fault in the file does.
	 */
	private fun customSuite(path: String, constraints: AlgorithmConstraintsConfig): CryptographicSuite? =
		runCatching {
			require(Path(path).isDataFile()) { "there is no such file, or it is not a file that holds data" }
			checkNotNull(adesPolicy.cryptographicSuite(constraints, File(path))) { "DSS reads no algorithms in it" }
				.also { it.acceptableSignatureAlgorithms }
		}.onFailure {
			logger.warn(it) {
				"The custom validation policy file '$path' cannot be read, so renewal goes by the algorithm " +
					"dates of the default policy alone, and checks every document again until it can be"
			}
		}.getOrNull()

	/**
	 * The level each of [signatures] counts at in renewal: the one whose additions it holds.
	 *
	 * DSS names a baseline level only for a PAdES baseline signature. One of another form, a plain PKCS#7
	 * signature or one that lacks an entry the baseline demands, gets the same from an extension, a timestamp,
	 * revocation data and an archive timestamp, so it is judged by these too. Its named level would say of an
	 * archived one that it has nothing yet, and have every run archive it once more. This is no level to show
	 * a user.
	 *
	 * @param additions The level whose additions each signature of the document holds, by its DSS identifier
	 *   ([levelOfAdditions]), asked only when one has no baseline level. A signature it lacks counts at B-B.
	 */
	private fun renewalLevels(
		signatures: List<SignatureWrapper>,
		additions: () -> Map<String, SignatureLevel>,
	): Map<SignatureWrapper, SignatureLevel> {
		val held by lazy(additions)
		return signatures.associateWith {
			it.signatureFormat?.toDomainOrNull() ?: held[it.id] ?: SignatureLevel.PADES_BASELINE_B
		}
	}

	/**
	 * What [document] would hold once an extension has brought it the revocation data that can be had now
	 * ([rehearse]), or `null` when it cannot be extended. The file stays as it is.
	 *
	 * What a document holds does not tell alone whether one of its signatures is lost ([isLost]) or its data can be
	 * replaced. A revocation list from before the end of a certificate may still be published, an authority may go
	 * on vouching for the certificates that have expired, and DSS may need no data at all for one. So this is asked
	 * before a signature is given up, and before an archive timestamp that is due seals data that newer data should
	 * replace. It takes from the computing time and the memory that the check of the document may take.
	 *
	 * An unproven signature ([UnprovenSignatureCollector]) does not end the extension here, as it would end that of
	 * the document. It is reported, so that a renewal can go on without it, and what the document lacks for it alone
	 * does not count.
	 *
	 * @param reading The PDF object factory that [document] has been read with.
	 * @param resolved The configuration whose revocation sources and trusted lists the extension uses.
	 * @param anchors The certificates the [TrustStore] holds for the profile of [resolved].
	 * @param broken The DSS identifiers of the signatures that do not verify, which an extension passes over.
	 * @param hidden Those of the document timestamps it passes over ([UntrustedTimestamp]).
	 * @param before The level of each signature, by its DSS identifier.
	 */
	@Suppress("TooGenericExceptionCaught")
	private fun withNewRevocationData(
		document: DSSDocument,
		reading: TimestampHidingPdfObjectFactory,
		resolved: ResolvedConfig,
		anchors: List<ResolvedTrustAnchor>,
		now: Instant,
		broken: Set<String>,
		hidden: Set<String>,
		before: Map<String, SignatureLevel>,
	): RefreshedSignatures? = try {
		val ready = reading.readyToExtend(document.openStream().use { it.readAllBytes() })
		val trial = rehearse(
			InMemoryDocument(ready, document.name), resolved, anchors, broken, hidden, before, goesOnUnproven = true,
		)
		val refused = trial.extension.refused
		trial.extension.finished?.signatures?.let { signatures ->
			val levels = trial.extension.levels
			val lost = signatures.filter {
				isLost(it, before.getValue(it.id), now, refused) && !needsNoRevocationData(it, trial.verifier)
			}
			RefreshedSignatures(
				lost = lost.idsOf { true },
				answered = lost.idsOf { trial.inquiry.isAnswered(it.signingCertificate) },
				outdated = signatures.idsOf {
					!hasUsableSigningCertificateRevocation(it, refused, levels.getValue(it)) || isStale(it, refused)
				},
				isIncomplete = trial.extension.isIncomplete,
				unproven = trial.unproven,
			)
		}
	} catch (e: CancellationException) {
		throw e
	} catch (e: Exception) {
		logger.info(e) { "Could not look for newer revocation data for '${document.name}'" }
		null
	}

	/**
	 * Try in memory what an extension of [document] to B-LTA would make of it now. The timestamps come from
	 * [standIn], so the timestamp server is asked for nothing. All else is as in the real extension, the downloads of
	 * revocation data included, and what DSS refuses is thrown here as it would be there.
	 *
	 * Nobody knows the certificate of the timestamp server before it is asked for a timestamp, so two things escape
	 * this. The certificate may itself lack data ([serverRefusal]). And DSS lets a revocation list count for every
	 * certificate of its issuer, so the one it fetches for the server can save a signer of the same authority whose own
	 * list does not count.
	 *
	 * @param resolved The configuration whose revocation sources and trusted lists the extension uses.
	 * @param anchors The certificates the [TrustStore] holds for the profile of [resolved].
	 * @param passedOver The DSS identifiers of the signatures an extension passes over: those that do not verify, and
	 *   those a renewal has given up.
	 * @param hidden The DSS identifiers of the document timestamps it passes over ([UntrustedTimestamp]).
	 * @param before The level of each signature, by its DSS identifier.
	 * @param goesOnUnproven Whether to collect the signatures nothing proves ([Rehearsal.unproven]), rather than have
	 *   DSS refuse the document for one.
	 */
	private fun rehearse(
		document: InMemoryDocument,
		resolved: ResolvedConfig,
		anchors: List<ResolvedTrustAnchor>,
		passedOver: Set<String>,
		hidden: Set<String>,
		before: Map<String, SignatureLevel>,
		goesOnUnproven: Boolean = false,
	): Rehearsal {
		val trusted = anchors + standIn.anchor
		val statusAlert = CollectingStatusAlert()
		val (verifier, _, downloads) =
			dssServiceFactory.buildExtendCertificateVerifier(resolved, trusted) { statusAlert }
		verifier.passOver(passedOver)
		val collector = if (goesOnUnproven) verifier.collectUnproven() else null
		val inquiry = RevocationInquiry(verifier)
		val service = PAdESService(verifier).apply {
			setPdfObjFactory(SignatureHidingPdfObjectFactory(pdfObjectFactory(verifier, hidden)))
			setTspSource(RevocationRefreshingTspSource(standIn.source, downloads))
		}
		val target = SignatureLevel.PADES_BASELINE_LTA
		val parameters = PAdESSignatureParameters().apply {
			setSignatureLevel(target.toDss())
			passOver(passedOver)
		}
		val logSession = logCapture.start()
		val (extended, warnings) = try {
			service.extendDocument(document, parameters).openStream().use { it.readAllBytes() } to
				statusAlert.drain() + logSession.stop()
		} finally {
			logSession.stop()
		}
		val unproven = collector?.signatures.orEmpty()
		val extension = Extension(
			document.bytes, extended, target, verifier, trusted, warnings, ownWarnings = emptyList(),
			passedOver + unproven, hidden, before,
		)
		return Rehearsal(extension, verifier, inquiry, unproven)
	}

	/**
	 * An extension that was only tried ([rehearse]).
	 *
	 * @property extension What it made of the document.
	 * @property verifier The verifier it ran with.
	 * @property inquiry What the sources of revocation data answered.
	 * @property unproven The DSS identifiers of the signatures for which DSS would refuse to extend the document
	 *   ([UnprovenSignatureCollector]), when it was to go on in spite of them.
	 */
	private class Rehearsal(
		val extension: Extension,
		val verifier: CertificateVerifier,
		val inquiry: RevocationInquiry,
		val unproven: Set<String>,
	)

	/**
	 * Why the timestamp server at [url] cannot serve a renewal that has to add a timestamp before the revocation data,
	 * or `null` when it can, or when nothing is known against it.
	 *
	 * The archive timestamp that follows seals the first one, so the document needs revocation data for the server's
	 * own certificate, and without it no signature stays at B-LT. That only shows once the server has made a timestamp,
	 * so the certificates with which a renewal came to nothing are kept for a while
	 * ([RenewalCheckCache.doubtedServer]), and their data is looked for here, with the sources of [verifier], before
	 * the server is asked again. What cannot be read as a certificate, as in a file that somebody changed, says
	 * nothing against the server.
	 */
	private fun serverRefusal(url: String, verifier: CertificateVerifier): ArchivingError? {
		val certificates = renewalCheckCache.doubtedServer(url).toCertificates()
		if (certificates.isEmpty() || hasRevocationData(certificates, verifier)) return null
		return ArchivingError.timestampServerDoubted(DSSASN1Utils.getHumanReadableName(certificates.first()))
	}

	/** Whether the sources of [verifier] have the revocation data that DSS asks for about each of [certificates]. */
	private fun hasRevocationData(certificates: List<CertificateToken>, verifier: CertificateVerifier): Boolean =
		SignatureValidationContext().run {
			initialize(verifier)
			certificates.forEach(::addCertificateTokenForVerification)
			validate()
			checkAllRequiredRevocationDataPresent()
		}

	/**
	 * These findings about a document, or [TimestampTrust.UNKNOWN], so that all its timestamps count, where passing
	 * some over would leave a signature without any ([TimestampTrust.leaveUndated]) and the configured server, at
	 * [url], is known to give it none that lasts.
	 *
	 * Nobody trusts that server either, as the certificates kept of it tell ([RenewalCheckCache.untrustedServer]), so
	 * DSS looks for no revocation data about it. A timestamp by it keeps a signature from B-LT as well once the archive
	 * timestamp covers it. A renewal would ask for both in vain, and find a document that strangers archived in need
	 * of them in every run. A server whose certificate needs no such data, as a self-signed one, does replace the
	 * others, and so does one from the day on that somebody trusts its authority.
	 *
	 * What is kept of a server is kept for good, and tells neither that it has moved to another authority since nor
	 * that the document holds the data about it. Such a document waits as well, until somebody trusts the authority.
	 *
	 * @param downloads Gives the issuers of the server that are missing ([TrustSearch]).
	 */
	private fun TimestampTrust.ifReplaceableBy(
		url: String?,
		verifier: CertificateVerifier,
		downloads: AIASource,
	): TimestampTrust {
		if (!leaveUndated || url == null) return this
		val certificates = renewalCheckCache.untrustedServer(url).toCertificates()
		if (certificates.isEmpty()) return this
		val held = CommonCertificateSource().apply { certificates.forEach { addCertificate(it) } }
		val search = TrustSearch(verifier.trustedCertSources, downloads, listOf(held))
		val isTrusted = certificates.any { search.above(it) == TrustSearch.Finding.Trusted }
		val offline = CertificateVerifierBuilder(verifier).buildOfflineAndSilentCopy()
		return if (isTrusted || hasRevocationData(certificates, offline)) this else TimestampTrust.UNKNOWN
	}

	/** The certificates in these encodings, without what cannot be read as one. */
	private fun List<ByteArray>.toCertificates(): List<CertificateToken> =
		mapNotNull { runCatching { DSSUtils.loadCertificate(it) }.getOrNull() }

	/**
	 * Keep the certificates of the timestamp server at [url] when it made these [added] timestamps, which nobody
	 * trusts. What came with a timestamp by an authority that is kept for the server already tells nothing new.
	 */
	private fun keepServer(url: String, added: List<UntrustedTimestamp>) {
		if (added.isEmpty()) return
		val known = renewalCheckCache.untrustedServer(url).toCertificates()
		added.filterNot { it.isByAuthorityOf(known) }.flatMap { it.brought }.distinct()
			.takeIf { it.isNotEmpty() }
			?.let { renewalCheckCache.keepUntrustedServer(url, it.map(CertificateToken::getEncoded)) }
	}

	/**
	 * The DSS identifiers of those of the [untrusted] timestamps of a document that a check of it under [resolved]
	 * passes over: all but the newest timestamp of the document when the configured server made it.
	 *
	 * An extension passes that one over, too, and adds one by the same server, which is the newest then. If it did not
	 * count either, every run would add another. It may also save the document yet, once its authority is trusted, and
	 * until then it is due for renewal when its own certificate ends. An older one gives nothing that the newest does
	 * not give, and DSS would hold it against the signatures below.
	 */
	private suspend fun passedOverInCheck(untrusted: List<UntrustedTimestamp>, resolved: ResolvedConfig?): Set<String> {
		val newest = untrusted.firstOrNull { it.isNewest } ?: return untrusted.ids()
		val isOwn = timestampServersFor(resolved).any { url ->
			newest.isByAuthorityOf(renewalCheckCache.untrustedServer(url).toCertificates())
		}
		return if (isOwn) (untrusted - newest).ids() else untrusted.ids()
	}

	/**
	 * Gives the issuers of timestamp servers that a document lacks to one search under [resolved]
	 * ([DssServiceFactory.buildSearchAiaSource]). It is built with the first download, as most documents need none.
	 */
	private fun searchDownloads(resolved: ResolvedConfig): AIASource {
		val source by lazy { dssServiceFactory.buildSearchAiaSource(resolved) }
		return AIASource { source.getCertificatesByAIA(it) }
	}

	/**
	 * The URLs of the servers whose timestamps count as those of the configured one in a check under [resolved]: its
	 * own and, when nobody trusts that one, those of the renewal jobs. Two jobs with a server each can renew the same
	 * document, and if neither took the timestamps of the other for its own, each would add one in every run.
	 */
	private suspend fun timestampServersFor(resolved: ResolvedConfig?): Set<String> {
		val own = resolved?.timestampServer?.url ?: return emptySet()
		if (renewalCheckCache.untrustedServer(own).isEmpty()) return setOf(own)
		val config = configRepository.getCurrentConfig()
		return config.renewalJobs.values.mapNotNullTo(mutableSetOf(own)) { job ->
			val profile = (job.profile ?: config.activeProfile)?.let { config.profiles[it] }
			(profile?.timestampServer ?: config.global.timestampServer)?.url
		}
	}

	/**
	 * Whether [signature] cannot reach B-LT, or stay there under another timestamp, because its chain or that of one of
	 * its timestamps leads to no trusted certificate. DSS asks for no revocation data in such a chain, so none is
	 * missing for a while only. A chain whose certificates have all the data they need is no reason.
	 *
	 * @param passedOver The DSS identifiers of the document timestamps that an extension passes over. They count only
	 *   when the signature has no other, as it cannot be archived without one.
	 */
	private fun leadsToNoTrust(
		signature: SignatureWrapper,
		verifier: CertificateVerifier,
		passedOver: Set<String> = emptySet(),
	): Boolean {
		val timestamps = signature.timestampList.filterNot { it.id in passedOver }.ifEmpty { signature.timestampList }
		return (listOf(signature.certificateChain) + timestamps.map { it.certificateChain }).any { chain ->
			chain.none { it.isTrusted } && chain.any {
				it.certificateRevocationData.orEmpty().isEmpty() && !needsNoRevocationData(signature, verifier, it)
			}
		}
	}

	/**
	 * Whether no timestamp says when [signature] was made, or none but those that an extension has [passedOver], given
	 * by their DSS identifiers. The extension adds one for it then, before it looks for revocation data.
	 */
	private fun hasNoTimestampBut(passedOver: Set<String>, signature: SignatureWrapper): Boolean =
		(signature.signatureTimestamps + signature.documentTimestamps).all { it.id in passedOver }

	/** The names in the signing certificates of [signatures], each once, for a message. */
	private fun namesOf(signatures: List<SignatureWrapper>): String =
		signatures.map(::signerOf).distinct().joinToString()

	/** Those of these signatures that [match], or none when all of them do, as a renewal is to leave one to save. */
	private fun List<SignatureWrapper>.unlessAll(match: (SignatureWrapper) -> Boolean): List<SignatureWrapper> =
		filter(match).takeIf { it.size < size }.orEmpty()

	/** Whether DSS asks for no revocation data for this [holder] in the chain of [signature], as for a trusted one. */
	private fun needsNoRevocationData(
		signature: SignatureWrapper,
		verifier: CertificateVerifier,
		holder: CertificateWrapper? = signature.signingCertificate,
	): Boolean {
		val certificate = holder?.binaries?.let(DSSUtils::loadCertificate) ?: return false
		val provenAt = bestSignatureTime(signature)?.let { Date(it.toEpochMilliseconds()) } ?: Date()
		return verifier.revocationDataVerifier.isRevocationDataSkip(certificate, provenAt)
	}

	/** The DSS identifiers of those of these signatures that [match]. */
	private fun List<SignatureWrapper>.idsOf(match: (SignatureWrapper) -> Boolean): Set<String> =
		filter(match).mapTo(mutableSetOf()) { it.id }

	/**
	 * What the signatures of a document would be with the revocation data that can be had now
	 * ([withNewRevocationData]), by their DSS identifiers.
	 *
	 * @property lost Those that would be lost all the same ([isLost]).
	 * @property answered Those of the [lost] ones whose authority has said all it has to say of the signing
	 *   certificate ([RevocationInquiry.isAnswered]).
	 * @property outdated Those whose data for it would still not count, or be older than the signature ([isStale]).
	 * @property isIncomplete Whether the document would lack revocation data that may still be had later, for any
	 *   certificate in it. A renewal run does not keep it then.
	 * @property unproven Those for which DSS would refuse to extend the document ([UnprovenSignatureCollector]).
	 */
	private class RefreshedSignatures(
		val lost: Set<String>,
		val answered: Set<String>,
		val outdated: Set<String>,
		val isIncomplete: Boolean,
		val unproven: Set<String>,
	)

	/** The name in the signing certificate of [signature], or its identifier when that is not in the document. */
	private fun signerOf(signature: SignatureWrapper): String =
		signature.signingCertificate?.readableCertificateName ?: signature.id

	/**
	 * Whether [signature], which is at [level], can no longer be preserved with what its document holds: it is
	 * below B-LTA, its signing certificate has expired by [now], and none of the revocation data in the document
	 * counts for that certificate, without what is [refused] ([hasUsableSigningCertificateRevocation]). It is lost
	 * when the data that can be had now changes nothing of that ([withNewRevocationData]). At B-B it is lost in any
	 * case, since no timestamp can prove any more that it was made while its certificate was valid.
	 *
	 * Such a signature is set aside. DSS extends every signature of a document or none, so an extension the
	 * others need goes on covering it, but it gains nothing by one, and neither its certificate nor its own
	 * timestamps say anything about the others. One for which the document does hold data that counts lacks
	 * something else, such as the data for the certificate of a timestamp, which an extension can still bring.
	 *
	 * DSS reads one at B-LT once the document holds any revocation data for its certificate, also data issued
	 * after it expired, and so an extension brings a lost signature there without helping it. A document with
	 * no signature but such ones at B-LT is not written off by this check alone: [assessUnusableRevocation]
	 * has one extension look for data that counts. That costs nothing, unless a signature at B-B has the extension
	 * ask for a timestamp first, and then such a document is written off like any other.
	 */
	private fun isLost(
		signature: SignatureWrapper,
		level: SignatureLevel,
		now: Instant,
		refused: Map<String, Set<String>>,
	): Boolean =
		level < SignatureLevel.PADES_BASELINE_LTA && hasExpired(signature, now) &&
			!hasUsableSigningCertificateRevocation(signature, refused, level)

	/** Whether the signing certificate of [signature] has expired by [now]. One DSS could not resolve has not. */
	private fun hasExpired(signature: SignatureWrapper, now: Instant): Boolean =
		signature.signingCertificate?.notAfter?.toKotlinInstant()?.let { it <= now } == true

	/** Whether [signature] does not verify, by the rule of [HeldSignature.isBroken], whose answer DSS hands on here. */
	private fun isBroken(signature: SignatureWrapper): Boolean = !signature.isSignatureValid

	/**
	 * What a renewal reports of [signature], which [isLost], or which has no timestamp that counts ([isUnproven]) or a
	 * chain that leads nowhere ([isUntrusted]).
	 */
	private fun lostSignature(
		signature: SignatureWrapper,
		isUnproven: Boolean = false,
		isUntrusted: Boolean = false,
	): LostSignature = LostSignature(
		id = signature.id,
		signer = signature.signingCertificate?.readableCertificateName,
		expiredAt = signature.signingCertificate?.notAfter?.toKotlinInstant().takeUnless { isUntrusted },
		isUnproven = isUnproven,
		isUntrusted = isUntrusted,
	)

	/**
	 * The signatures that keep DSS from extending the document whose signatures have [levels], as their signing
	 * certificates have expired.
	 *
	 * An extension first adds a document timestamp when a signature has no timestamp yet, and so is at B-B,
	 * and DSS adds none to a document that has a signature whose certificate has expired, unless a timestamp
	 * shows that this signature existed before, or the signature is among those [passedOver] by the extension. No
	 * timestamp can prove any more when such a signature was made, so a renewal gives it up while another one is left
	 * to save, and the document otherwise. Neither verdict is cached, because it does not hold once [resolved] allows
	 * expired certificates.
	 */
	private fun signaturesBarringExtension(
		levels: Map<SignatureWrapper, SignatureLevel>,
		passedOver: Set<SignatureWrapper>,
		now: Instant,
		resolved: ResolvedConfig?,
	): List<SignatureWrapper> {
		if (resolved?.validation?.allowExpiredCertificate == true) return emptyList()
		if (levels.values.none { it == SignatureLevel.PADES_BASELINE_B }) return emptyList()
		return (levels.keys - passedOver).filter { hasExpired(it, now) }.filter { signature ->
			val proof = bestSignatureTime(signature)
			proof == null || proof > signature.signingCertificate.notAfter.toKotlinInstant()
		}
	}

	/**
	 * The [timestamps] of a document that [signatures] have, or that no signature has, and so without those of
	 * the signatures [besides] them alone, such as the signature timestamp of a lost one.
	 */
	private fun timestampsOf(
		signatures: List<SignatureWrapper>,
		besides: List<SignatureWrapper>,
		timestamps: List<TimestampWrapper>,
	): List<TimestampWrapper> {
		if (signatures.isEmpty()) return emptyList()
		if (besides.isEmpty()) return timestamps
		val shared = signatures.flatMapTo(mutableSetOf()) { signature -> signature.timestampList.map { it.id } }
		val others = besides.flatMapTo(mutableSetOf()) { signature -> signature.timestampList.map { it.id } } - shared
		return timestamps.filterNot { it.id in others }
	}

	/**
	 * Assess a document whose signatures are all [lost] ([isLost]). It can never reach B-LT, so it is reported
	 * as [RenewalNeed.UNRECOVERABLE] rather than as work that a later run might complete, and the verdict is
	 * cached as final.
	 *
	 * @param profile The profile whose trust anchors judged the level, recorded with the cached verdict.
	 * @param algorithmDates The dates the configuration holds algorithms to, recorded with it too.
	 * @param cacheable Whether the document was judged with every trust anchor and validation policy the
	 *   configuration provides, and with what the authorities of the signers say today; a verdict reached short of
	 *   some is not cached.
	 */
	private fun assessLost(
		filePath: String,
		file: File,
		lost: List<SignatureWrapper>,
		profile: String?,
		algorithmDates: RenewalAlgorithmDates,
		cacheable: Boolean,
	): OperationResult<RenewalAssessment> {
		val expiredAt = lost.minOf { it.signingCertificate.notAfter.toKotlinInstant() }
		if (cacheable) {
			renewalCheckCache.put(
				filePath,
				RenewalCheckCacheEntry(
					file.length(), file.lastModified(), expiredAt,
					terminal = true, profile = profile, profileRecorded = true,
					algorithmDates = algorithmDates.fingerprint, untrustedTimestampsPassedOver = true,
					lostSignatures = lost.map(::lostSignature),
				),
			)
		} else {
			renewalCheckCache.remove(filePath)
		}
		return RenewalAssessment.unrecoverable(RenewalReason.BELOW_LT, expiredAt, lost.map(::signerOf)).right()
	}

	/**
	 * Assess a document in which [signatures], those below B-LT that are not lost ([isLost]), lack long-term
	 * validation material. The step is due now: waiting gains nothing and the window only shrinks.
	 *
	 * The deadline is the earliest expiry of their signing certificates after which nothing more can be done:
	 * that of one for which the document holds no revocation data that counts, since none can be obtained then,
	 * and that of one without a timestamp, since DSS adds none then ([signaturesBarringExtension]). A signature that
	 * has both lacks something an extension can bring afterwards too, so its certificate sets no deadline.
	 */
	private fun assessBelowLt(
		filePath: String,
		signatures: List<SignatureWrapper>,
		now: Instant,
		refused: Map<String, Set<String>>,
	): OperationResult<RenewalAssessment> {
		renewalCheckCache.remove(filePath)
		val deadline = signatures
			.filterNot { signature ->
				hasExpired(signature, now) || bestSignatureTime(signature) != null &&
					signature.signingCertificate?.let { hasUsableRevocation(it, refused) } == true
			}
			.mapNotNull { it.signingCertificate?.notAfter?.toKotlinInstant() }
			.minOrNull()
		return RenewalAssessment.needed(RenewalReason.BELOW_LT, deadline, deadlineIsFinal = deadline != null).right()
	}

	/**
	 * Assess a B-LT document in which the embedded revocation data of one of [signatures], those below
	 * B-LTA, cannot actually be used, so it must be replaced before anything is sealed over it.
	 *
	 * A signature at B-LTA whose revocation data this check doubts sends no document here, and a document
	 * that has only such signatures goes to [assessArchival]. The refresh this reason asks for targets
	 * B-LT, a level below that of every signature, which [extendDocument] refuses, and a B-LTA target would
	 * add an archive timestamp on every run for as long as the doubt stays. Its archive timestamps are
	 * renewed as they age instead, and [getDocumentTimestampInfo] still reports the doubted data as unusable.
	 *
	 * This is the case the level cannot see. DSS's baseline-LT requirement counts revocation binaries
	 * that are *present*; whether they are *acceptable* is decided separately, at validation time, by
	 * [eu.europa.esig.dss.spi.validation.RevocationDataVerifier]. A CRL fetched after the signing
	 * certificate expired satisfies the former and fails the latter, so a document can read as B-LT
	 * and still have nothing a validator will accept. Sealing it would freeze that.
	 *
	 * Reported as [RenewalReason.LT_REFRESH_NEEDED] rather than as terminal, even when the signing
	 * certificate has long expired and no newer data can help. The extension attempt decides: it runs
	 * with the configured revocation sources and may obtain a response carrying the
	 * `expiredCertsOnCRL`, `archiveCutoff` or matching `certHash` the embedded data lacks, so a
	 * document this check doubts may still be promotable. If what it embeds is still unusable, the
	 * attempt reports [ArchivingResult.revocationDataMissing] and the original is left alone — an
	 * honest failure beats a premature "never".
	 *
	 * @param expired Those whose data cannot be used and whose certificates have expired, which that failure names.
	 */
	private fun assessUnusableRevocation(
		filePath: String,
		signatures: List<SignatureWrapper>,
		expired: List<SignatureWrapper>,
	): OperationResult<RenewalAssessment> {
		renewalCheckCache.remove(filePath)
		val deadline = signatures.mapNotNull { it.signingCertificate?.notAfter?.toKotlinInstant() }.minOrNull()
		return RenewalAssessment.needed(RenewalReason.LT_REFRESH_NEEDED, deadline, deadlineIsFinal = true)
			.copy(expiredSigners = expired.map(::signerOf)).right()
	}

	/**
	 * Whether [signature]'s signing certificate has the revocation data a validator needs: a usable
	 * one among the responses embedded for it, or none at all in a signature that DSS reads at B-LT or
	 * higher.
	 *
	 * Mirrors DSS's `RevocationHasInformationAboutCertificateCheck`, which is the rule that decides
	 * acceptability: revocation data counts for a certificate when a matching `certHash` proves the
	 * responder knew that exact certificate, or when the certificate had not yet expired at the time
	 * from which the issuer vouches for it. That time is the response's `thisUpdate`, brought earlier
	 * by a CRL `expiredCertsOnCRL` or an OCSP `archiveCutoff` extension when one is present — the
	 * issuer's explicit statement that it reports on certificates that expired that long ago.
	 *
	 * DSS relates no revocation data to a certificate that needs none: a self-signed or trusted one,
	 * or one carrying an extension that exempts it, such as `id-pkix-ocsp-nocheck`. It reads a
	 * signature at B-LT only when every certificate of its chain that does need revocation data has
	 * some, so a signing certificate with none in such a signature is exempt, and there is nothing to
	 * refresh for it. Below B-LT, none is not enough.
	 *
	 * Deliberately does not consider the `expiredCertsRevocationInfo` extension a trusted list can
	 * carry, which DSS's validation consults when neither response extension is present — and neither
	 * does DSS's own check of a response it fetches while augmenting, which this rule stands in for
	 * after an extension (see [signingCertificatesWithUnusableRevocation]). It can therefore be
	 * stricter than a full validation would be, which is why [assessUnusableRevocation] treats its
	 * verdict as "refresh" rather than "hopeless".
	 *
	 * An OCSP answer whose signer may not answer for the certificate counts for nothing, whatever it says
	 * (see [OcspResponderRule]). A signature that has no other revocation data needs newer data, too.
	 *
	 * @param refused The answers that do not count, as [refusedAnswers] finds them.
	 * @param level The level [signature] is at, or `null` when it has none.
	 */
	internal fun hasUsableSigningCertificateRevocation(
		signature: SignatureWrapper,
		refused: Map<String, Set<String>> = emptyMap(),
		level: SignatureLevel? = signature.signatureFormat?.toDomainOrNull(),
	): Boolean {
		val certificate = signature.signingCertificate ?: return false
		if (certificate.notAfter == null) return false
		if (certificate.certificateRevocationData.orEmpty().isEmpty()) {
			return level != null && level >= SignatureLevel.PADES_BASELINE_LT
		}
		return hasUsableRevocation(certificate, refused)
	}

	/**
	 * Whether any of the revocation data embedded for [certificate], without what is [refused], counts for it
	 * (see [isUsable]).
	 */
	private fun hasUsableRevocation(certificate: CertificateWrapper, refused: Map<String, Set<String>>): Boolean =
		countingRevocations(certificate, refused).any { isUsable(it, certificate) }

	/**
	 * Whether [revocation] counts for [certificate], by the rule [hasUsableSigningCertificateRevocation]
	 * describes.
	 */
	private fun isUsable(revocation: RevocationWrapper, certificate: CertificateWrapper): Boolean {
		val notAfter = certificate.notAfter ?: return false
		val certHashProves = revocation.isCertHashExtensionPresent && revocation.isCertHashExtensionMatch
		return certHashProves || !notAfter.before(vouchedForSince(revocation))
	}

	/**
	 * The instant from which [revocation]'s issuer vouches for the certificate it covers: its
	 * `thisUpdate`, moved earlier by an `expiredCertsOnCRL` or `archiveCutoff` extension when one is
	 * present and does precede it, exactly as DSS resolves it.
	 */
	private fun vouchedForSince(revocation: RevocationWrapper): Date {
		var since = revocation.thisUpdate
		revocation.expiredCertsOnCRL?.takeIf { it.before(since) }?.let { since = it }
		revocation.archiveCutOff?.takeIf { it.before(since) }?.let { since = it }
		return since
	}

	/**
	 * The OCSP answers in [data] that do not count because their signer may not answer for the certificate, or
	 * because its own was revoked or that of the key it answers by, by the identifier of the certificate.
	 *
	 * @param verifier The verifier that [data] was gathered with, for the trusted lists it trusts.
	 * @param anchors The directly-trusted certificates [verifier] was built with.
	 */
	private fun refusedAnswers(
		data: DiagnosticData,
		verifier: CertificateVerifier,
		anchors: List<ResolvedTrustAnchor>,
	): Map<String, Set<String>> {
		val stored = anchors.map { DSSUtils.loadCertificate(it.der) to it.type }
		val authorities = verifier.timestampAuthorityRule(stored)
		val newest by lazy {
			data.newestAcceptableData(EtsiValidationPolicyFactory().loadDefaultValidationPolicy())
		}
		val rule = verifier.ocspResponderRule(stored)
		return data.withAnswersOfRevokedResponders(
			data.refusedOcspAnswers(rule, verifier.trustedCertSources),
			data.renewedKeysBehindAnswers(rule, verifier.trustedCertSources),
			{ newest(it) },
		) { it.isIntactAndTrusted(authorities) }.refused
	}

	/** The revocation data embedded for [certificate], without what is [refused]. */
	private fun countingRevocations(
		certificate: CertificateWrapper,
		refused: Map<String, Set<String>>,
	): List<CertificateRevocationWrapper> =
		certificate.certificateRevocationData.orEmpty().filterNot { it.id in refused[certificate.id].orEmpty() }

	/** The revocation data embedded for the signing certificate of [signature], without what is [refused]. */
	private fun countingRevocations(
		signature: SignatureWrapper,
		refused: Map<String, Set<String>>,
	): List<CertificateRevocationWrapper> =
		signature.signingCertificate?.let { countingRevocations(it, refused) }.orEmpty()

	/**
	 * The earliest time at which a timestamp proves that [signature] existed, or `null` when none does.
	 *
	 * That proof is a signature timestamp when the signature was made at B-T or higher, and a
	 * document timestamp covering it when the signature was extended there from B-B, since DSS
	 * cannot add a signature timestamp to an existing signature; both count.
	 */
	private fun bestSignatureTime(signature: SignatureWrapper): Instant? =
		(signature.signatureTimestamps + signature.documentTimestamps)
			.mapNotNull { it.productionTime?.toKotlinInstant() }
			.minOrNull()

	/**
	 * Assess a B-LT document: revocation data is embedded, but nothing proves when that of [signatures],
	 * those below B-LTA, existed. An archive timestamp seals the data of the others already.
	 *
	 * Both outcomes are due now, and they differ in what has to happen. When the embedded revocation
	 * data predates the earliest timestamp that proves the signature existed ([bestSignatureTime]) it
	 * covers nothing, so it has to be refreshed before anything is sealed over it
	 * ([RenewalReason.LT_REFRESH_NEEDED]); sealing first would freeze the gap. Otherwise the data is
	 * sound and only needs anchoring ([RenewalReason.LT_NOT_SEALED]) before the earlier of its own
	 * `nextUpdate` and its issuer's expiry, after which it can no longer be validated on its own.
	 *
	 * A signing certificate with no revocation data embedded for it needs none, as
	 * [hasUsableSigningCertificateRevocation] has established before this is called, so it has nothing
	 * to refresh.
	 */
	private fun assessLt(
		filePath: String,
		signatures: List<SignatureWrapper>,
		refused: Map<String, Set<String>>,
	): OperationResult<RenewalAssessment> {
		renewalCheckCache.remove(filePath)
		return if (signatures.any { isStale(it, refused) }) {
			RenewalAssessment.needed(RenewalReason.LT_REFRESH_NEEDED, revocationHorizon(signatures, refused)).right()
		} else {
			RenewalAssessment.needed(RenewalReason.LT_NOT_SEALED, revocationHorizon(signatures, refused)).right()
		}
	}

	/**
	 * Whether the revocation data embedded for the signing certificate of [signature], without what is [refused],
	 * is older than the earliest proof that the signature existed ([bestSignatureTime]), and so says nothing of the
	 * time it was made.
	 */
	private fun isStale(signature: SignatureWrapper, refused: Map<String, Set<String>>): Boolean {
		val revocations = countingRevocations(signature, refused)
		val bestSignatureTime = bestSignatureTime(signature)
		val newest = revocations.mapNotNull { it.thisUpdate?.toKotlinInstant() }.maxOrNull()
		return bestSignatureTime != null && revocations.isNotEmpty() && (newest == null || newest < bestSignatureTime)
	}

	/**
	 * The instant after which the embedded revocation data of [signatures] can no longer be
	 * validated on its own: the earliest of each response's `nextUpdate` and the expiry of the
	 * certificate that signed it. `null` when neither could be read, or when no signing certificate
	 * has revocation data embedded for it because none needs any.
	 */
	private fun revocationHorizon(signatures: List<SignatureWrapper>, refused: Map<String, Set<String>>): Instant? =
		signatures.flatMap { countingRevocations(it, refused) }
			.flatMap { revocation ->
				listOfNotNull(
					revocation.nextUpdate?.toKotlinInstant(),
					revocation.signingCertificate?.notAfter?.toKotlinInstant(),
				)
			}
			.minOrNull()

	/**
	 * The renewal that [timestamps] call for by the coverage-aware rule ([needsRenewal]), or `null` when they
	 * call for none, or when that cannot be determined.
	 *
	 * One is due whatever else the document lacks: a signature below B-LT can be brought up later, while an
	 * archive timestamp that ages out takes the protection of those it covers with it.
	 *
	 * An algorithm one of the policies refuses leaves the assessment without a deadline when that policy gives
	 * it no date, since the document is overdue then and the certificate's expiry says nothing about it.
	 *
	 * @param now The instant that decides whether an algorithm is refused already
	 *   ([RenewalAssessment.algorithmRefused]) rather than only before [renewalThreshold].
	 */
	private fun dueRenewal(
		timestamps: List<TimestampWrapper>,
		now: Instant,
		renewalThreshold: Instant,
		algorithmDates: RenewalAlgorithmDates,
	): RenewalAssessment? {
		val suites = algorithmDates.suites
		if (suites.none { needsRenewal(timestamps, renewalThreshold, it) == RenewalDecision.NEEDED }) return null
		val reason = if (suites.any { algorithmsDriveRenewal(timestamps, it, renewalThreshold) }) {
			RenewalReason.ALGORITHM_WEAKENING
		} else {
			RenewalReason.TIMESTAMP_EXPIRING
		}
		val refused = suites.any { algorithmsDriveRenewal(timestamps, it, now) }
		return RenewalAssessment.needed(reason, dueDate(timestamps, algorithmDates), algorithmRefused = refused)
	}

	/**
	 * The earliest date any of the policies in [algorithmDates] gives for the renewal of [timestamps]
	 * ([earliestRenewalAt]), or `null` when one of them gives none.
	 */
	private fun dueDate(timestamps: List<TimestampWrapper>, algorithmDates: RenewalAlgorithmDates): Instant? {
		val deadlines = algorithmDates.suites.map { earliestRenewalAt(timestamps, it) }
		return if (null in deadlines) null else deadlines.filterNotNull().min()
	}

	/**
	 * Assess a document whose signatures are at B-LTA, apart from lost ones ([isLost]), with the
	 * coverage-aware timestamp rule — the aging case, and the only one where waiting until a deadline
	 * approaches is correct, because the protection is complete and merely needs renewing before it ages out.
	 *
	 * @param timestamps The timestamps of the signatures at B-LTA ([timestampsOf]).
	 * @param now The instant that decides whether an algorithm is refused already.
	 * @param profile The profile whose trust anchors judged the level, recorded with a cached
	 *   verdict.
	 * @param algorithmDates The dates the timestamps' algorithms are held to, recorded with it too. The
	 *   earliest date any of its policies gives counts.
	 * @param cacheable Whether the document was judged with every trust anchor and validation policy the
	 *   configuration provides, and with what the authorities of the lost signers say today; a verdict reached
	 *   short of some is not cached.
	 * @param lost The lost signatures beside them, recorded with a cached verdict.
	 */
	private fun assessArchival(
		filePath: String,
		file: File,
		timestamps: List<TimestampWrapper>,
		now: Instant,
		renewalThreshold: Instant,
		profile: String?,
		algorithmDates: RenewalAlgorithmDates,
		cacheable: Boolean,
		lost: List<LostSignature>,
	): OperationResult<RenewalAssessment> {
		dueRenewal(timestamps, now, renewalThreshold, algorithmDates)?.let {
			renewalCheckCache.remove(filePath)
			return it.right()
		}
		val due = dueDate(timestamps, algorithmDates)
		return when (needsRenewal(timestamps, renewalThreshold, algorithmDates.suites.first())) {
			RenewalDecision.NEEDED, RenewalDecision.NOT_NEEDED -> {
				if (due != null && cacheable) {
					renewalCheckCache.put(
						filePath,
						RenewalCheckCacheEntry(
							file.length(), file.lastModified(), due, profile = profile, profileRecorded = true,
							algorithmDates = algorithmDates.fingerprint, untrustedTimestampsPassedOver = true,
							lostSignatures = lost,
						),
					)
				} else {
					renewalCheckCache.remove(filePath)
				}
				RenewalAssessment.notNeeded().right()
			}
			RenewalDecision.UNDETERMINABLE -> {
				renewalCheckCache.remove(filePath)
				ArchivingError.renewalStatusUndeterminable(details = "$filePath has a renewal-relevant timestamp whose signing (TSA) certificate — and thus its expiry — DSS could not resolve; the document may be missing the LT/LTA validation material required to assess it").left()
			}
		}
	}

	/**
	 * Whether it is a weakening algorithm, rather than an expiring certificate, that drives renewal
	 * for [timestamps] under [suite]: one it refuses, or that expires before [deadline]. Used only to
	 * say why a renewal is due; [needsRenewal] has already decided.
	 */
	private fun algorithmsDriveRenewal(
		timestamps: List<TimestampWrapper>,
		suite: CryptographicSuite?,
		deadline: Instant,
	): Boolean = relevantTimestamps(timestamps).any { algorithmsExpireBefore(it, suite, deadline) }

	/**
	 * Decide whether [timestamps] — the full timestamp list of a validated PAdES document — call
	 * for archival re-timestamping against [renewalThreshold].
	 *
	 * The rule is **coverage-aware**: only a timestamp that no other timestamp seals can drive a
	 * renewal. An *uncovered* signature- or document-timestamp triggers renewal when either its
	 * signing (TSA) certificate expires before [renewalThreshold], or one of its cryptographic
	 * algorithms — the message-imprint digest, the TSA signature digest, or the TSA signature
	 * algorithm with its key size — is no longer acceptable or expires before [renewalThreshold]
	 * under [cryptographicSuite]. This collapses the renewal cases:
	 *
	 * 1. the outermost document timestamp (the B-LTA seal, which nothing covers) is itself aging;
	 * 2. a B-LT document with no document timestamp yet has an aging signature timestamp;
	 * 3. a signature timestamp applied after the last archival timestamp — and therefore not sealed
	 *    by it — is aging;
	 * 4. any of the above is sealed with a hash or signature algorithm that has weakened.
	 *
	 * Timestamps already sealed by a current document timestamp are deliberately ignored: that seal
	 * carries their proof-of-existence, so re-timestamping them would grow the file on every
	 * scheduler run without adding protection. In a PAdES archival chain each document timestamp
	 * covers every earlier token, so an aged inner timestamp never re-triggers renewal once a fresher
	 * seal exists.
	 *
	 * @param timestamps All timestamps DSS reported for the document, in any order.
	 * @param renewalThreshold The instant (now + renewal buffer) a certificate or algorithm must
	 *   outlast to be considered safe.
	 * @param cryptographicSuite The cryptographic schedule used to judge algorithm obsolescence, or
	 *   null to skip the algorithm check and decide on certificate expiry alone.
	 * @return [RenewalDecision.NEEDED] when at least one uncovered, renewal-relevant timestamp has an
	 *   expiring certificate or a weakening algorithm; [RenewalDecision.UNDETERMINABLE] when none does
	 *   but one has an unresolvable signing certificate; otherwise [RenewalDecision.NOT_NEEDED].
	 */
	internal fun needsRenewal(
		timestamps: List<TimestampWrapper>,
		renewalThreshold: Instant,
		cryptographicSuite: CryptographicSuite?,
	): RenewalDecision {
		val relevant = relevantTimestamps(timestamps)
		val needed = relevant.any { timestamp ->
			val notAfter = signingCertificateNotAfter(timestamp)
			(notAfter != null && notAfter < renewalThreshold) ||
				algorithmsExpireBefore(timestamp, cryptographicSuite, renewalThreshold)
		}
		return when {
			needed -> RenewalDecision.NEEDED
			relevant.any { signingCertificateNotAfter(it) == null } -> RenewalDecision.UNDETERMINABLE
			else -> RenewalDecision.NOT_NEEDED
		}
	}

	/**
	 * The timestamps that can drive archival renewal: those no other timestamp seals (uncovered)
	 * whose type is a signature- or document/archive-timestamp. Covered timestamps are excluded
	 * because a current document timestamp already carries their proof-of-existence.
	 */
	private fun relevantTimestamps(timestamps: List<TimestampWrapper>): List<TimestampWrapper> {
		val coveredTimestampIds = timestamps.flatMapTo(mutableSetOf()) { seal ->
			seal.timestampedTimestamps.map { it.id }
		}
		return timestamps.filter { it.id !in coveredTimestampIds && drivesArchivalRenewal(it) }
	}

	/**
	 * Whether [timestamp] is a timestamp type whose expiry can drive archival renewal: a PAdES
	 * signature timestamp (B-T) or a document/archive timestamp (the B-LTA seal). Content-,
	 * validation-data- and VRI-timestamps never trigger renewal on their own.
	 */
	private fun drivesArchivalRenewal(timestamp: TimestampWrapper): Boolean =
		timestamp.type == TimestampType.SIGNATURE_TIMESTAMP ||
			timestamp.type == TimestampType.DOCUMENT_TIMESTAMP ||
			timestamp.type == TimestampType.ARCHIVE_TIMESTAMP

	/**
	 * The `notAfter` instant of [timestamp]'s signing (TSA) certificate, or `null` when DSS could not
	 * resolve that certificate — and therefore its expiry is unknown. A conformant PAdES LT/LTA
	 * archive embeds the validation material needed to resolve it, so `null` marks a non-conformant or
	 * lower-level document rather than a safe one, and [needsRenewal] reports it as
	 * [RenewalDecision.UNDETERMINABLE] instead of silently treating it as not-expiring.
	 */
	private fun signingCertificateNotAfter(timestamp: TimestampWrapper): Instant? =
		timestamp.signingCertificate?.notAfter?.toKotlinInstant()

	/**
	 * Whether any cryptographic algorithm protecting [timestamp] is no longer acceptable, or expires
	 * before [renewalThreshold], under [suite]: the message-imprint digest (the hash binding the
	 * timestamp to the data), the TSA signature digest, and the TSA signature algorithm with its key
	 * size. The severity the configuration gives an expired algorithm makes no difference: validation
	 * may only warn about it, but the document needs a stronger timestamp all the same. When [suite] is
	 * null the algorithms cannot be judged and this returns false, leaving the certificate-expiry rule
	 * to decide. A question a custom policy does not ask refuses nothing, as in validation.
	 */
	private fun algorithmsExpireBefore(
		timestamp: TimestampWrapper,
		suite: CryptographicSuite?,
		renewalThreshold: Instant,
	): Boolean = refusesAlgorithms(timestamp, suite) ||
		algorithmExpiries(timestamp, suite).any { it < renewalThreshold }

	/**
	 * Whether [suite] does not accept an algorithm protecting [timestamp], or its key size, at all: it is
	 * refused on every date, so no date tells since when. A null [suite] refuses none.
	 */
	private fun refusesAlgorithms(timestamp: TimestampWrapper, suite: CryptographicSuite?): Boolean {
		if (suite == null) return false
		val signatureAlgorithm = timestamp.signatureAlgorithm
		return digestsJudgedAlone(timestamp).any { suite.refuses(it) } ||
			(signatureAlgorithm != null && suite.refuses(signatureAlgorithm, signingKeySize(timestamp)))
	}

	/**
	 * The expiration instants of [timestamp]'s cryptographic algorithms under [suite] — the
	 * message-imprint digest, and the TSA signature algorithm with its key size — for those that have
	 * a defined expiry. DSS judges the encryption and digest algorithms of a signature as one pair, so
	 * the pair's expiry is capped by its digest's. Algorithms with no expiry are omitted, and a null
	 * [suite] yields an empty list. A key whose size DSS does not know is treated as not expiring.
	 */
	private fun algorithmExpiries(timestamp: TimestampWrapper, suite: CryptographicSuite?): List<Instant> {
		if (suite == null) return emptyList()
		val signatureAlgorithm = timestamp.signatureAlgorithm
		val keySize = signingKeySize(timestamp)
		val signatureExpiry = if (signatureAlgorithm != null && keySize != null) {
			suite.expirationOf(signatureAlgorithm, keySize)
		} else {
			null
		}
		return digestsJudgedAlone(timestamp).mapNotNull { suite.expirationOf(it) } + listOfNotNull(signatureExpiry)
	}

	/**
	 * The digest algorithms protecting [timestamp] that are judged apart from a signature algorithm: that
	 * of its message imprint, which binds it to the data, and that of its signature when the pair it makes
	 * with the key cannot be judged, because DSS does not know the encryption algorithm or the key size.
	 */
	private fun digestsJudgedAlone(timestamp: TimestampWrapper): List<DigestAlgorithm> {
		val pairIsKnown = timestamp.signatureAlgorithm != null && signingKeySize(timestamp) != null
		return listOfNotNull(
			timestamp.messageImprint?.digestMethod,
			timestamp.digestAlgorithm.takeUnless { pairIsKnown },
		)
	}

	/** The size in bits of the key that signed [timestamp], or `null` when DSS does not know it. */
	private fun signingKeySize(timestamp: TimestampWrapper): Int? =
		timestamp.keyLengthUsedToSignThisToken?.toIntOrNull()?.takeIf { it > 0 }

	/**
	 * The earliest instant at which [timestamps] will need archival renewal: the soonest expiry —
	 * signing-certificate or algorithm — among the uncovered, renewal-relevant timestamps, judged
	 * with [suite]. Returns `null` when no determinable due date exists: nothing drives renewal, a
	 * relevant timestamp's signing certificate is unresolvable, or [suite] does not accept an algorithm of
	 * one at all, so that it is overdue without a date to tell since when. Used to cache how long
	 * a not-yet-due document may be skipped; stays consistent with [needsRenewal], which reports
	 * renewal as needed once the renewal threshold reaches this instant.
	 */
	@Suppress("ReturnCount")
	internal fun earliestRenewalAt(timestamps: List<TimestampWrapper>, suite: CryptographicSuite?): Instant? {
		val relevant = relevantTimestamps(timestamps)
		if (relevant.isEmpty()) return null
		return relevant.minOf { timestamp ->
			val notAfter = signingCertificateNotAfter(timestamp) ?: return null
			if (refusesAlgorithms(timestamp, suite)) return null
			(listOf(notAfter) + algorithmExpiries(timestamp, suite)).min()
		}
	}

	/**
	 * Inspect [inputBytes] for the timestamp and level state the extension dialog needs.
	 *
	 * [DocumentTimestampInfo.hasDocumentTimestamp] is a structural fact read with PDFBox, but the
	 * level — and with it [DocumentTimestampInfo.containsLtData] — comes from [readHeldSignatures], so
	 * that the dialog reports what the document *is* rather than what its structure hints at. It is the
	 * lowest of the signatures that verify, as an extension helps no other, or of all when none does. It is
	 * read under the trust anchors of [resolvedConfig], or of the active profile when it is `null`,
	 * without which a conformant B-LT document reads as B-T and the dialog offers to add validation
	 * material the document already carries. Anchors the trust store cannot read therefore fail the
	 * inspection with the store's error, which the extension the dialog offers would fail with too. The
	 * document timestamps whose servers nobody trusts count as in the renewal check ([passedOverInCheck]), and
	 * all of them do when that extension passes none over ([ifReplaceableBy], [TimestampTrust.passedOverWith]).
	 * Those that do not verify never do.
	 *
	 * An input without a PDF header, one with something else before that header, or a PDF too damaged to open, fails
	 * with [ArchivingError.MalformedDocument], and a PDF that does not open without its password, or without the
	 * certificate it is encrypted for, with [ArchivingError.EncryptedDocument], so that neither reads as a
	 * fault of OmniSign. An encrypted PDF that opens without a password, as one with an owner password alone
	 * does, is inspected as any other.
	 *
	 * The presence of a `/DSS` dictionary is deliberately **not** consulted, not even as a fallback.
	 * That dictionary can be present and hold nothing usable — certificates but no revocation data,
	 * or nothing at all — which is precisely how a B-T document comes to be labelled B-LT by tools
	 * that read structure instead of content. An undeterminable level therefore yields
	 * `containsLtData = false`: the honest answer to "does this carry usable long-term validation
	 * material" when nothing could be established is no, and it errs toward offering the user more
	 * protection rather than less.
	 */
	override suspend fun getDocumentTimestampInfo(
		inputBytes: ByteArray,
		resolvedConfig: ResolvedConfig?,
	): OperationResult<DocumentTimestampInfo> =
		withinLimits(inputBytes.size.toLong(), openedDirectly = inputBytes) { inspect(inputBytes, resolvedConfig) }

	/**
	 * Do what [getDocumentTimestampInfo] describes, except for the limits on what the document takes.
	 */
	@Suppress("TooGenericExceptionCaught", "ReturnCount")
	private suspend fun inspect(
		inputBytes: ByteArray,
		resolvedConfig: ResolvedConfig?,
	): OperationResult<DocumentTimestampInfo> {
		return try {
			if (!documentInputErrorDetector.looksLikePdf(inputBytes)) {
				return ArchivingError.malformedPdf(details = NO_PDF_HEADER).left()
			}
			if (documentInputErrorDetector.hasBytesBeforeHeader(inputBytes)) {
				return ArchivingError.bytesBeforePdf().left()
			}

			val resolved = resolvedConfig ?: activeResolvedConfig()
			val anchors = inspectionAnchors(resolved).getOrElse { return it.left() }
			val (verifier, tlWarnings) = levelInspection(resolved, anchors)
			val timestampTrust = if (resolved != null && tlWarnings.isEmpty()) {
				val downloads = searchDownloads(resolved)
				readTimestampTrust(inputBytes, verifier, downloads, pdfObjectFactory(verifier))
					.ifReplaceableBy(resolved.timestampServer?.url, verifier, downloads)
			} else {
				TimestampTrust.UNKNOWN
			}
			val hidden = passedOverInCheck(timestampTrust.passedOverWith(lost = emptySet()), resolved)
			timestampInfoOf(inputBytes, verifier, anchors, hidden).right()
		} catch (e: CancellationException) {
			throw e
		} catch (e: Exception) {
			when {
				documentInputErrorDetector.isEncrypted(e, inputBytes) ->
					ArchivingError.pdfEncrypted(details = e.message, cause = e)

				documentInputErrorDetector.isDamaged(e, inputBytes) ->
					ArchivingError.malformedPdf(details = e.message, cause = e)

				else -> ArchivingError.timestampInspectFailed(details = e.message, cause = e)
			}.left()
		} catch (e: Error) {
			ArchivingError.timestampInspectFailed(details = loggedDetailsOf(e), cause = e).left()
		}
	}

	/**
	 * What [getDocumentTimestampInfo] tells of [inputBytes], judged under [verifier], which was built with
	 * [anchors], and without the document timestamps that are [hidden].
	 */
	private fun timestampInfoOf(
		inputBytes: ByteArray,
		verifier: CertificateVerifier,
		anchors: List<ResolvedTrustAnchor>,
		hidden: Set<String>,
	): DocumentTimestampInfo {
		val hasDocumentTimestamp = Loader.loadPDF(inputBytes).use { pdf ->
			pdf.signatureDictionaries.any { sig -> sig.subFilter == PADES_TIMESTAMP_SUBFILTER }
		}
		val signatures = readHeldSignatures(inputBytes, verifier, pdfObjectFactory(verifier, hidden))
		val level =
			signatures.filterNot { it.isBroken }.ifEmpty { signatures }.mapNotNull { it.baselineLevel }.minOrNull()
		val containsLtData = level != null && level >= SignatureLevel.PADES_BASELINE_LT
		return DocumentTimestampInfo(
			hasDocumentTimestamp = hasDocumentTimestamp,
			containsLtData = containsLtData,
			hasSignatureTimestamp = detectSignatureTimestamp(inputBytes, verifier),
			level = level,
			ltMaterialUsable = !containsLtData || hasUsableLtMaterial(inputBytes, verifier, anchors, hidden),
		)
	}

	/**
	 * Whether the long-term validation material embedded in [pdfBytes] can be used, judged by the
	 * same rule the renewal assessment applies (see [hasUsableSigningCertificateRevocation]).
	 *
	 * Called only for a document that has such material, so the extra parse is paid where the answer
	 * changes what the dialog should offer: a document carrying revocation data no validator will
	 * accept needs that data refreshed, not sealed.
	 *
	 * Takes [verifier] from the caller so it judges under the same trust anchors as the level it
	 * accompanies, and shares the parse cost of resolving them; the verifier carries no revocation
	 * sources, so what is judged is the revocation data the document embeds, never data fetched now.
	 *
	 * A document that cannot be parsed is reported as usable rather than not: this drives a caveat in
	 * the UI, and inventing a warning out of a failed inspection would be worse than staying quiet —
	 * the level itself is already `null` in that case, which is the honest signal.
	 */
	@Suppress("TooGenericExceptionCaught")
	private fun hasUsableLtMaterial(
		pdfBytes: ByteArray,
		verifier: CertificateVerifier,
		anchors: List<ResolvedTrustAnchor>,
		hidden: Set<String>,
	): Boolean =
		try {
			val data = diagnosticDataOf(pdfBytes, verifier, hidden)
			val refused = refusedAnswers(data, verifier, anchors)
			val levels = renewalLevels(data.signatures) {
				readLevelsOfAdditions(pdfBytes, verifier, pdfObjectFactory(verifier, hidden))
			}
			levels.all { (signature, level) ->
				isBroken(signature) || hasUsableSigningCertificateRevocation(signature, refused, level)
			}
		} catch (e: Exception) {
			logger.warn(e) { "Could not judge whether the document's validation material is usable" }
			true
		}

	/**
	 * The DSS identifiers of the signing certificates in the [finished] document that have revocation
	 * data embedded, none of which is usable by the rule in [hasUsableSigningCertificateRevocation].
	 *
	 * This is how an extension learns that it embedded revocation data no validator will accept,
	 * without depending on DSS to say so. DSS checks a response when it fetches one, but reuses a CRL
	 * fetched for one certificate for the other certificates of the same issuer without checking it
	 * again. When two signatures share an issuing CA, or a signature shares one with its timestamp
	 * authority, a CRL that postdates one signing certificate's expiry is therefore embedded without
	 * a word; judging the output itself catches it whichever order DSS fetched in.
	 *
	 * A certificate with no revocation data at all is not named: DSS's missing-revocation alert
	 * reports that, and it is not a case of data that is present but cannot be used.
	 */
	private fun signingCertificatesWithUnusableRevocation(finished: DiagnosticData): Set<String> =
		finished.signatures
			.filterNot { hasUsableSigningCertificateRevocation(it) }
			.mapNotNull { signature ->
				signature.signingCertificate?.takeIf { it.certificateRevocationData.orEmpty().isNotEmpty() }?.id
			}
			.toSet()

	/**
	 * The DSS identifiers of the certificates in the [finished] document, those of its timestamps and
	 * issuers included, for which it holds revocation data that can be used (see [hasUsableRevocation]). An OCSP
	 * answer that is [refused] is none.
	 *
	 * This is how an extension tells what DSS said of missing revocation data on the way from what the
	 * document lacks in the end. Before DSS adds the timestamp a B-B signature needs, it checks that
	 * signature without any source of revocation data, and it logs each certificate it finds none for
	 * exactly as it does when a download brought nothing. A revocation list fetched for one certificate
	 * also covers the others of its issuer, whose own address may have failed before.
	 */
	private fun certificatesWithUsableRevocation(
		finished: DiagnosticData,
		refused: Map<String, Set<String>>,
	): Set<String> =
		finished.usedCertificates.filter { hasUsableRevocation(it, refused) }.mapTo(mutableSetOf()) { it.id }

	/**
	 * Those of the certificates that DSS [foundGood] when it read the [finished] document that are good by all
	 * revocation data in it, without what is [refused], as is every authority above them.
	 *
	 * DSS checks the timestamps that a document has before it has looked for any data, too. Of a server about which
	 * the document has none, it says then what it says of one whose certificate is revoked: that it is not known not
	 * to be. Only the finished document tells the two apart, where DSS checks the timestamps again. It accepts no data
	 * there that is signed with SHA-1, or older than the certificate, or signed by an authority that it doubts itself.
	 * But one that says good is enough for it, also beside a newer one that says revoked.
	 *
	 * What DSS said of an authority or an OCSP responder that only signers need stays. It says that only once it has
	 * looked for all data there is, and does not ask again when it reads the finished document. Nor does it ask there
	 * about a responder whose answers it can do without by then, so what it said of that one stays too.
	 */
	private fun certificatesNotRevoked(
		finished: DiagnosticData,
		refused: Map<String, Set<String>>,
		foundGood: Set<String>,
	): Set<String> =
		finished.usedCertificates
			.filter { it.id in foundGood }
			.filter { held ->
				(held.certificateChain + held).flatMap { countingRevocations(it, refused) }
					.all { it.status == CertificateStatus.GOOD }
			}
			.mapTo(mutableSetOf()) { it.id }

	/**
	 * The DSS identifiers of the certificates in the [finished] document for which no later extension obtains
	 * revocation data either, or for which that makes no difference any more: the signing certificates that have
	 * expired by [now], since their issuers stop reporting on them, and those that only lost signatures use
	 * ([isLost], [certificatesOf]).
	 *
	 * @param levels The level of each signature of the document ([renewalLevels]).
	 */
	private fun certificatesPastHelp(
		finished: DiagnosticData,
		levels: Map<SignatureWrapper, SignatureLevel>,
		refused: Map<String, Set<String>>,
		now: Instant,
	): Set<String> {
		val (lost, kept) = finished.signatures.partition { isLost(it, levels.getValue(it), now, refused) }
		val expired = finished.signatures.filter { hasExpired(it, now) }.map { it.signingCertificate.id }
		return expired.toSet() + certificatesOfNoneBut(lost, kept)
	}

	/**
	 * The DSS identifiers of the certificates in the [finished] document that only signatures rest on that were at
	 * B-LTA [before], apart from the [broken] ones, and none of the timestamps in it. An archive timestamp sealed what
	 * the document holds for them before, and no renewal looks for more on their account ([assessUnusableRevocation]),
	 * so when some is missing, or does not count, that is no reason to keep another signature from being archived. The
	 * data for a timestamp still is, as the next archive timestamp seals the data for the last one.
	 */
	private fun certificatesSealedBefore(
		finished: DiagnosticData,
		before: Map<String, SignatureLevel>,
		broken: Set<String>,
	): Set<String> {
		val (sealed, others) = finished.signatures.filterNot { it.id in broken }
			.partition { before[it.id] == SignatureLevel.PADES_BASELINE_LTA }
		val elsewhere = others.flatMap(::certificatesOf) +
			finished.timestampList.orEmpty().flatMap { it.certificateChain }.map { it.id }
		return sealed.flatMap { it.certificateChain }.mapTo(mutableSetOf()) { it.id } - elsewhere.toSet()
	}

	/** The DSS identifiers of the certificates that [signatures] use ([certificatesOf]) and the [others] do not. */
	private fun certificatesOfNoneBut(signatures: List<SignatureWrapper>, others: List<SignatureWrapper>): Set<String> =
		signatures.flatMapTo(mutableSetOf(), ::certificatesOf) - others.flatMapTo(mutableSetOf(), ::certificatesOf)

	/**
	 * The DSS identifiers of the certificates that [signature] rests on: those in its chain and in the chains of its
	 * timestamps, and those of whoever signed the revocation data for any of them, as an OCSP responder does.
	 */
	private fun certificatesOf(signature: SignatureWrapper): Set<String> {
		val used = mutableSetOf<String>()
		var next = signature.certificateChain + signature.timestampList.flatMap { it.certificateChain }
		while (next.isNotEmpty()) {
			next = next.filter { used.add(it.id) }
				.flatMap { it.certificateRevocationData.orEmpty() }.flatMap { it.certificateChain }
		}
		return used
	}

	/**
	 * The DSS identifiers of the certificates in the [finished] document whose revocation data is older than
	 * something it has to cover, so that an extension to [targetLevel] had to look for newer data.
	 *
	 * Every use of a certificate has to be covered by data issued after it: each signature whose chain holds
	 * the certificate, from its [bestSignatureTime] on, and each timestamp whose chain holds it, from its
	 * production time on. A certificate used by neither, such as an OCSP responder's, has to be covered from
	 * the earliest timestamp that covers the certificate itself on. A time that is not known, or that no
	 * timestamp gives, is never covered. Data covers nothing when it is not usable (see [isUsable]), when it is
	 * an OCSP answer that is [refused], or when it only suspends the certificate, since a suspension can be
	 * lifted.
	 *
	 * DSS goes by these times too when it decides whether to download again, but not by them alone. It
	 * leaves out a timestamp it does not accept as proof, such as one whose authority is not trusted; a
	 * document with one falls short of B-LT anyway, which is reported. It also downloads again when a list is
	 * past its `nextUpdate` and nothing proves that the document held it before, and, for a certificate that
	 * only timestamps use, when no data is newer than the earliest proof of the certificate itself. When either
	 * download fails, nothing is lost by it. DSS's alert about old data is no help: it compares the data of
	 * every signer with the earliest timestamp in the whole document, and so says nothing of a list issued
	 * between the timestamps of two signatures.
	 *
	 * The archive timestamp that an extension to B-LTA adds last does not count. Nothing was to be downloaded
	 * for it, as no issuer can have published anything newer yet. It is the one timestamp in the document
	 * that no other covers (see [relevantTimestamps]).
	 */
	private fun certificatesWithStaleRevocation(
		finished: DiagnosticData,
		targetLevel: SignatureLevel,
		refused: Map<String, Set<String>>,
	): Set<String> {
		val addedLast = if (targetLevel == SignatureLevel.PADES_BASELINE_LTA) {
			relevantTimestamps(finished.timestampList.orEmpty()).map { it.id }
		} else {
			emptyList()
		}
		val timestamps = finished.timestampList.orEmpty().filter { it.id !in addedLast }
		val uses = finished.signatures.map { it.certificateChain to bestSignatureTime(it) } +
			timestamps.map { it.certificateChain to it.productionTime?.toKotlinInstant() }
		return finished.usedCertificates.filterNot { certificate ->
			val times = uses.filter { (chain) -> chain.any { it.id == certificate.id } }.map { (_, time) -> time }
				.ifEmpty { listOf(earliestProofOf(certificate, timestamps)) }
			countingRevocations(certificate, refused)
				.filter { it.reason != RevocationReason.CERTIFICATE_HOLD && isUsable(it, certificate) }
				.mapNotNull { it.thisUpdate?.toKotlinInstant() }
				.any { issued -> times.all { it != null && issued > it } }
		}.mapTo(mutableSetOf()) { it.id }
	}

	/** The earliest time at which one of [timestamps] covers [certificate], or `null` when none does. */
	private fun earliestProofOf(certificate: CertificateWrapper, timestamps: List<TimestampWrapper>): Instant? =
		timestamps
			.filter { timestamp -> timestamp.timestampedCertificates.any { it.id == certificate.id } }
			.mapNotNull { it.productionTime?.toKotlinInstant() }
			.minOrNull()

	/**
	 * Those of [certificates], given by their DSS identifiers, for which an extension obtained revocation
	 * data: the [finished] document holds some for the certificate, other than an OCSP answer that is [refused],
	 * that the [input] it was made from held for none. It is empty when either document cannot be judged.
	 *
	 * What the finished document holds for the certificate itself counts, as the run can have obtained data
	 * for another one only. What the input held counts whichever certificate it was related to: a list in it
	 * also covers a certificate the extension added, such as that of another timestamp server of the same
	 * issuer, without anything having been fetched.
	 *
	 * The input is judged under the trust anchors of [verifier], as the finished document is.
	 */
	private fun certificatesWithNewRevocation(
		certificates: Set<String>,
		finished: DiagnosticData?,
		input: ByteArray,
		verifier: CertificateVerifier,
		refused: Map<String, Set<String>>,
	): Set<String> {
		val before = finished?.let { diagnosticDataOrNull(input, verifier) } ?: return emptySet()
		val heldBefore = before.allRevocationData.mapTo(mutableSetOf()) { it.id }
		return finished.usedCertificates
			.filter { certificate -> certificate.id in certificates }
			.filter { certificate -> countingRevocations(certificate, refused).any { it.id !in heldBefore } }
			.mapTo(mutableSetOf()) { it.id }
	}

	/**
	 * What [read] returns, and the certificates that DSS finds not to be revoked while it runs, which only a check of
	 * this app's own in [verifier] tells ([WorkCheckingRevocationDataVerifier.findingNotRevoked]).
	 */
	private fun <T> findingNotRevoked(verifier: CertificateVerifier, read: () -> T): Pair<T, Set<String>> =
		(verifier.revocationDataVerifier as? WorkCheckingRevocationDataVerifier)?.findingNotRevoked(read)
			?: (read() to emptySet())

	/**
	 * [diagnosticDataOf] a document an extension produced or was given, or `null` when it cannot be
	 * parsed. Without the produced one, nothing DSS said is taken back and no finding is added, and the
	 * level read-back has already reported it as one of an unknown level. [verifier] is the operation's; it
	 * is reduced to an offline copy, so nothing is fetched.
	 *
	 * @param hidden The DSS identifiers of the document timestamps that the operation passes over.
	 */
	@Suppress("TooGenericExceptionCaught")
	private fun diagnosticDataOrNull(
		pdfBytes: ByteArray,
		verifier: CertificateVerifier,
		hidden: Set<String> = emptySet(),
	): DiagnosticData? =
		try {
			diagnosticDataOf(pdfBytes, CertificateVerifierBuilder(verifier).buildOfflineAndSilentCopy(), hidden)
		} catch (e: Exception) {
			logger.warn(e) { "Could not judge the revocation data in a document that was extended" }
			null
		}

	/**
	 * Validate [pdfBytes] under [verifier] and return DSS's diagnostic data with the certificates in full, which
	 * is where embedded revocation data is related to the certificate it covers. [verifier] must be offline
	 * where the document is to be judged as it stands, rather than by what can be fetched now.
	 *
	 * @param hidden The DSS identifiers of the document timestamps to leave out.
	 */
	private fun diagnosticDataOf(
		pdfBytes: ByteArray,
		verifier: CertificateVerifier,
		hidden: Set<String>,
	): DiagnosticData =
		validatorOf(InMemoryDocument(pdfBytes), verifier, pdfObjectFactory(verifier, hidden))
			.validateDocument().diagnosticData

	/** The validator of [document] under [verifier] for [diagnosticDataOf], which reads it with [reading]. */
	private fun validatorOf(
		document: DSSDocument,
		verifier: CertificateVerifier,
		reading: TimestampHidingPdfObjectFactory,
	): PDFDocumentValidator = PDFDocumentValidator(document).apply {
		setCertificateVerifier(verifier)
		setPdfObjFactory(reading)
		setTokenExtractionStrategy(TokenExtractionStrategy.EXTRACT_CERTIFICATES_ONLY)
		setProcessExecutor(WorkCheckingProcessExecutor())
	}

	/**
	 * The PDF object factory to read a document with. The document timestamps that do not verify are passed over, and
	 * so are those with one of the [hidden] DSS identifiers.
	 *
	 * @param verifier The verifier of the operation, for every certificate that its configuration trusts.
	 */
	private fun pdfObjectFactory(
		verifier: CertificateVerifier,
		hidden: Set<String> = emptySet(),
	): TimestampHidingPdfObjectFactory =
		TimestampHidingPdfObjectFactory(dssServiceFactory.buildPdfObjectFactory(), hidden) {
			verifier.trustedCertSources.certificates
		}

	/**
	 * Whether any signature in [inputBytes] embeds a signature timestamp — the unsigned attribute
	 * that marks PAdES BASELINE-T.
	 *
	 * Parses the signatures with DSS but runs no validation, so nothing is looked up over the network
	 * whatever sources [verifier] carries. This is what lets the dialog tell a B-B document (no
	 * timestamp) apart from a B-T one, which the PDF-structure flags in [getDocumentTimestampInfo]
	 * cannot. A parse failure degrades to `false` — the dialog then offers the B-B options, which is
	 * the safe direction — and is logged rather than swallowed, so the reason a document is
	 * mislabelled in the dialog is recoverable from the log.
	 *
	 * Unlike the level, the answer does not depend on which certificates are trusted: an embedded
	 * signature timestamp is either present or it is not. The verifier is shared with the rest of the
	 * inspection only to avoid resolving trust twice.
	 *
	 * @param inputBytes The raw PDF bytes to inspect.
	 * @param verifier The inspection verifier, shared with the level read-back.
	 * @return `true` when at least one signature carries a signature timestamp.
	 */
	@Suppress("TooGenericExceptionCaught")
	private fun detectSignatureTimestamp(inputBytes: ByteArray, verifier: CertificateVerifier): Boolean =
		try {
			val validator = PDFDocumentValidator(InMemoryDocument(inputBytes)).apply {
				setCertificateVerifier(verifier)
				setPdfObjFactory(pdfObjectFactory(verifier))
			}
			validator.signatures.any { it.signatureTimestamps.isNotEmpty() }
		} catch (e: Exception) {
			logger.warn(e) { "Could not inspect the document for a signature timestamp; treating it as absent" }
			false
		}

	/**
	 * Build a [PAdESService] wired for document extension with revocation and TSA sources. It still lacks its PDF
	 * object factory, as which timestamps that is to hide only shows with the verifier behind the service.
	 *
	 * Loads EU LOTL and custom trusted-list sources together with the directly-trusted certificates, so
	 * that TSA and certificate chains are properly trusted during the extension operation.
	 *
	 * Uses [DssServiceFactory.buildExtendCertificateVerifier] rather than the signing verifier, so
	 * that revocation data the target level needs but the extension could not obtain is reported
	 * instead of silently absent from the output.
	 *
	 * @param anchors The certificates the [TrustStore] holds for [config]'s profile.
	 * @param statusAlert A [CollectingStatusAlert] that will capture verifier warnings
	 *   fired during the extension operation.
	 * @return The wired [PAdESService], the verifier behind it, and any TL-loading warnings.
	 */
	private fun buildExtendService(
		config: ResolvedConfig,
		anchors: List<ResolvedTrustAnchor>,
		tsConfig: TimestampServerConfig,
		statusAlert: CollectingStatusAlert,
	): ExtendService {
		val (cv, tlWarnings, revocationDownloads) =
			dssServiceFactory.buildExtendCertificateVerifier(config, anchors) { statusAlert }
		val service = PAdESService(cv).apply {
			setTspSource(RevocationRefreshingTspSource(dssServiceFactory.buildTspSource(tsConfig), revocationDownloads))
		}
		return ExtendService(service, cv, tlWarnings, revocationDownloads)
	}

	/**
	 * A [PAdESService] wired for extension, together with the [CertificateVerifier] behind it.
	 *
	 * The verifier is carried out of [buildExtendService] because reading the produced level back
	 * needs the same trust anchors the extension ran with — see [readPadesLevel]. Taking it from here
	 * rather than building a second one keeps the two in step by construction and costs nothing: the
	 * trusted lists have already been composed into it.
	 *
	 * @property service The service to extend with.
	 * @property verifier The verifier the service validates against.
	 * @property warnings TL-loading warnings, which a frontend shows in its user's language.
	 * @property revocationDownloads The revocation data the extension fetches.
	 */
	private data class ExtendService(
		val service: PAdESService,
		val verifier: CertificateVerifier,
		val warnings: List<LocalizableText>,
		val revocationDownloads: RevocationDownloadBudget,
	)

	/**
	 * The active profile's configuration, for an inspection whose caller named none, or `null` when
	 * the configuration cannot be read or resolved. A cancellation of the calling coroutine while the
	 * configuration is read is passed on rather than taken for a configuration that cannot be read.
	 */
	private suspend fun activeResolvedConfig(): ResolvedConfig? = runCatching {
		val config = configRepository.getCurrentConfig()
		ResolvedConfig.resolve(
			global = config.global,
			profile = config.activeProfile?.let { config.profiles[it] },
			operationOverrides = null,
		).getOrNull()
	}.onFailure { if (it is CancellationException) throw it }.getOrNull()

	/**
	 * The trust anchors the trust store holds for [resolved]'s profile, none when there is no
	 * configuration to name one, or the store's error when it cannot be read.
	 */
	private suspend fun inspectionAnchors(resolved: ResolvedConfig?): OperationResult<List<ResolvedTrustAnchor>> =
		resolved?.let { trustStore.resolve(TrustScope.of(it.profileName)) } ?: emptyList<ResolvedTrustAnchor>().right()

	/**
	 * A verifier for the inspections that run on their own, outside any signing or augmenting
	 * operation — [getDocumentTimestampInfo] and [needsArchivalRenewal] — carrying [anchors], the
	 * trusted lists [resolved] selects, and no revocation sources, with the warnings of any of those
	 * lists that failed to load. It keeps an AIA source, under the limits that
	 * [DssServiceFactory.buildLevelInspectionVerifier] explains.
	 *
	 * Both inspections judge a document's PAdES level, and that judgement depends on which
	 * certificates count as trust anchors (see [readPadesLevel]). Taking the anchors from the
	 * configuration of the extension the inspection decides on keeps them agreeing with that
	 * extension, which validates the document under the same anchors.
	 *
	 * A `null` [resolved], for a configuration that could not be read or resolved, yields a verifier
	 * short of anchors rather than an error. That understates the level — a document may be reported as
	 * B-T when it is B-LT — which errs toward offering the user more protection and toward attempting a
	 * renewal that turns out to be unnecessary, rather than toward sealing or skipping something on a
	 * level it does not have. Anchors the trust store cannot read never get here: they fail the inspection
	 * ([inspectionAnchors]).
	 */
	private fun levelInspection(
		resolved: ResolvedConfig?,
		anchors: List<ResolvedTrustAnchor>,
	): CertificateVerifierResult = dssServiceFactory.buildLevelInspectionVerifier(resolved, anchors)

	companion object {
		/**
		 * PDF SubFilter value identifying a PAdES document timestamp (RFC 3161).
		 */
		private const val PADES_TIMESTAMP_SUBFILTER = "ETSI.RFC3161"

		/** The details of the error for an input that is no PDF at all. */
		private const val NO_PDF_HEADER = "input has no %PDF- header"

		/**
		 * The warnings left out of an extension to B-T: that no revocation data was found. A B-T document
		 * needs none, and DSS looks for none, but it logs that it has none as it checks the signatures.
		 */
		private val TIMESTAMP_SUPPRESSED_CATEGORIES = setOf(DssWarningSanitizer.WarningCategory.REVOCATION_NOT_FOUND)
	}
}

