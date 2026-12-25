package cz.pizavo.omnisign.data.repository

import arrow.core.Either
import arrow.core.getOrElse
import arrow.core.left
import arrow.core.right
import cz.pizavo.omnisign.ades.policy.AdESPolicy
import cz.pizavo.omnisign.data.file.isReadableDataFile
import cz.pizavo.omnisign.data.pdf.PageComparison
import cz.pizavo.omnisign.data.trust.certFingerprint
import cz.pizavo.omnisign.data.util.extractCertificateDetails
import cz.pizavo.omnisign.data.util.readableDistinguishedName
import cz.pizavo.omnisign.data.util.sha256FingerprintOf
import cz.pizavo.omnisign.data.util.toKotlinInstant
import cz.pizavo.omnisign.domain.model.config.ResolvedConfig
import cz.pizavo.omnisign.domain.model.config.TrustedCertificateType
import cz.pizavo.omnisign.domain.model.config.enums.EncryptionAlgorithm
import cz.pizavo.omnisign.domain.model.config.enums.HashAlgorithm
import cz.pizavo.omnisign.domain.model.config.enums.ValidationPolicyType
import cz.pizavo.omnisign.domain.model.config.enums.toDss
import cz.pizavo.omnisign.domain.model.error.ValidationError
import cz.pizavo.omnisign.domain.model.parameters.RawReportFormat
import cz.pizavo.omnisign.domain.model.parameters.ValidationParameters
import cz.pizavo.omnisign.domain.model.text.LocalizableText
import cz.pizavo.omnisign.domain.model.text.MessageKey
import cz.pizavo.omnisign.domain.model.result.OperationResult
import cz.pizavo.omnisign.domain.model.signature.CertificateChainLink
import cz.pizavo.omnisign.domain.model.signature.CertificateDetailSection
import cz.pizavo.omnisign.domain.model.signature.CertificateInfo
import cz.pizavo.omnisign.domain.model.signature.CertificateTrustSource
import cz.pizavo.omnisign.domain.model.trust.ResolvedTrustAnchor
import cz.pizavo.omnisign.domain.model.trust.TrustScope
import cz.pizavo.omnisign.domain.model.trust.TrustedCertificate
import cz.pizavo.omnisign.domain.model.validation.*
import cz.pizavo.omnisign.domain.repository.TrustStore
import cz.pizavo.omnisign.domain.repository.ValidationRepository
import eu.europa.esig.dss.detailedreport.DetailedReport
import eu.europa.esig.dss.diagnostic.CertificateWrapper
import eu.europa.esig.dss.diagnostic.DiagnosticData
import eu.europa.esig.dss.diagnostic.TimestampWrapper
import eu.europa.esig.dss.enumerations.DigestAlgorithm
import eu.europa.esig.dss.enumerations.Indication
import eu.europa.esig.dss.enumerations.SignatureQualification
import eu.europa.esig.dss.enumerations.SubIndication
import eu.europa.esig.dss.enumerations.TokenExtractionStrategy
import eu.europa.esig.dss.enumerations.TimestampQualification
import eu.europa.esig.dss.model.InMemoryDocument
import eu.europa.esig.dss.model.policy.ValidationPolicy
import eu.europa.esig.dss.model.x509.CertificateToken
import eu.europa.esig.dss.pades.validation.PDFDocumentValidator
import eu.europa.esig.dss.simplereport.SimpleReport
import eu.europa.esig.dss.spi.DSSUtils
import eu.europa.esig.dss.spi.validation.CertificateVerifier
import eu.europa.esig.dss.spi.validation.executor.CompleteValidationContextExecutor
import eu.europa.esig.dss.spi.validation.executor.DefaultValidationContextExecutor
import eu.europa.esig.dss.spi.validation.executor.ValidationContextExecutor
import eu.europa.esig.dss.spi.x509.aia.AIASource
import eu.europa.esig.dss.validation.SignedDocumentValidator
import eu.europa.esig.dss.validation.reports.Reports
import io.github.oshai.kotlinlogging.KotlinLogging
import java.util.Locale
import kotlin.io.path.Path

private val logger = KotlinLogging.logger {}

/**
 * DSS sub-indications ([SubIndication.toString], i.e. the enum name our report stores) that mean the
 * signing certificate has no chain to a *trusted* anchor — the outcome when the EU LOTL failed to
 * load and no other trust covers the certificate. Emitted by DSS's `ProspectiveCertificateChainCheck`
 * when neither the certificate nor its chain is trusted; [SubIndication.NO_CERTIFICATE_CHAIN_FOUND_NO_POE]
 * is the past-validation variant (the anchor is not trusted at the relevant time).
 */
private val NO_TRUSTED_CHAIN_SUBINDICATIONS: Set<String> = setOf(
	SubIndication.NO_CERTIFICATE_CHAIN_FOUND.name,
	SubIndication.NO_CERTIFICATE_CHAIN_FOUND_NO_POE.name,
)

/**
 * Whether a "EU LOTL unavailable" validation warning is warranted: the configuration uses the EU
 * LOTL ([useEuLotl]), the LOTL failed to load ([euLotlTrustLoaded] is `false` — it holds no trust),
 * and at least one signature/timestamp is [ValidationIndication.INDETERMINATE] *with a
 * no-trusted-chain sub-indication* ([NO_TRUSTED_CHAIN_SUBINDICATIONS]) — so the missing EU trust
 * actually left something unverified.
 *
 * When everything passed (trust came from a direct anchor or a custom list), the LOTL loaded fine, or
 * the INDETERMINATE is for an unrelated reason (e.g. stale revocation on an otherwise-trusted chain),
 * no warning is warranted. The pairing of "EU LOTL holds no trust" with the sub-indication is what
 * tells "untrusted *because* the list didn't load" apart from a certificate that simply isn't on the
 * LOTL (same sub-indication, but the list *did* load) or a non-trust INDETERMINATE.
 *
 * @param results The (indication, sub-indication) of every signature and document-level timestamp.
 * @param useEuLotl Whether the active configuration enables the EU LOTL.
 * @param euLotlTrustLoaded Whether the EU LOTL currently holds trust (see [DssServiceFactory.isEuLotlTrustLoaded]).
 */
internal fun euLotlUnavailableWarranted(
	results: List<Pair<ValidationIndication, String?>>,
	useEuLotl: Boolean,
	euLotlTrustLoaded: Boolean,
): Boolean =
	useEuLotl && !euLotlTrustLoaded &&
		results.any { (indication, subIndication) ->
			indication == ValidationIndication.INDETERMINATE && subIndication in NO_TRUSTED_CHAIN_SUBINDICATIONS
		}

/**
 * JVM implementation of [ValidationRepository] using the EU DSS library.
 *
 * Builds a certificate verifier with online CRL/OCSP sources, AIA support, optional EU LOTL and
 * custom trusted lists, and the directly-trusted certificates resolved from the [TrustStore] for
 * the active scope — all driven by the [ResolvedConfig] supplied in [ValidationParameters].
 *
 * Per-reference trust types are enforced as a post-validation downgrade: a signature or timestamp
 * DSS accepts is flagged [SignatureValidationResult.policyUntrusted] /
 * [TimestampValidationResult.policyUntrusted] when the trust anchor DSS validated its chain
 * against is a store anchor trusted only for the other role, and no trusted list trusts that
 * anchor at the validation time (see [managedAnchorType] and [isDowngradedByPolicy]).
 *
 * DSS knows nothing of these roles, so it lets a downgraded timestamp prove when a signature existed. It
 * also stops a chain at the first trusted certificate without asking whether that one is an authority, so
 * it takes what any trusted certificate has issued for trusted. A document that has such a timestamp, or
 * a signature, timestamp or revocation data that only a trusted certificate which is no authority vouches
 * for (see [vouchedForByNonAuthority]), is therefore judged a second time, in which nobody trusts the
 * authorities of these and none of these timestamps proves anything, and the signatures and the other
 * timestamps take their results from there (see [TrustPolicyExecutor] and [underTrustPolicy]). The raw
 * reports stay those of the first judgement: what DSS makes of the document without OmniSign's trust policy.
 *
 * DSS gathers the revocation data before there is any verdict, and downloads none for a certificate while the
 * document holds some that is newer than a timestamp proves the signature to be. When a timestamp it relied on
 * does not count in the verdict, whatever the reason, that data may be too old. So the document is validated again
 * without the timestamp, three times at most (see [OcspResponderVerifier.agreesOnProofs]).
 *
 * A trust store that cannot be read never stops the validation: it goes on without any of the store's
 * certificates, and so without the roles the store limits them to, and the report says so in
 * [ValidationReport.notices].
 *
 * Revocation data that predates the time it has to cover is reported as a warning without changing
 * the indication, because it does not make the signature invalid — it makes it under-evidenced (see
 * [annotateRevocationCoverage]). A warning that concerns no signature or timestamp of the document goes
 * to [ValidationReport.notices] too, and [ValidationReport.tlWarnings] holds what concerns trusted lists
 * alone.
 */
class DssValidationRepository(
	private val dssServiceFactory: DssServiceFactory,
	private val trustStore: TrustStore,
	private val warningSanitizer: DssWarningSanitizer,
	private val documentInputErrorDetector: DocumentInputErrorDetector,
	private val workLimits: DocumentWorkLimits = DocumentWorkLimits.FOR_ANYONES_DOCUMENTS,
) : ValidationRepository {
	
	private val adeSPolicy = AdESPolicy()
	
	/**
	 * What the trust store gives one validation, read in one go.
	 *
	 * @property anchors The directly trusted certificates of the active scope.
	 * @property globalFingerprints The fingerprints of the certificates in the global scope.
	 * @property profileFingerprints The fingerprints of the certificates in the active profile's scope,
	 *   or none without a profile.
	 * @property unreadableSubjects The subjects of the certificates that are in one of these scopes but
	 *   could not be read, and so are in none of the other properties.
	 */
	private class StoredTrust(
		val anchors: List<ResolvedTrustAnchor> = emptyList(),
		val globalFingerprints: Set<String> = emptySet(),
		val profileFingerprints: Set<String> = emptySet(),
		val unreadableSubjects: List<String> = emptyList(),
	)
	
	/**
	 * Runs DSS's [CompleteValidationContextExecutor], which evaluates the verifier alerts that
	 * [DssServiceFactory.buildValidationCertificateVerifier] leaves active, unless validation has
	 * no certificate to work with, as for a document without signatures or timestamps. Then it
	 * runs the [DefaultValidationContextExecutor], which validates without evaluating the alerts.
	 *
	 * DSS orders the certificates into chains before it evaluates the alerts, and throws "No
	 * signing certificate found" when there are none, so an unsigned document would fail to
	 * validate instead of being reported as [ValidationResult.NO_SIGNATURES]. Without a
	 * certificate there is no revocation data for the alerts to judge.
	 *
	 * Before the alerts, the check of [verifier] looks at the signers of all OCSP answers
	 * ([OcspResponderVerifier.checkAllResponders]).
	 */
	private fun validationContextExecutor(verifier: CertificateVerifier) = ValidationContextExecutor { context ->
		if (context.processedCertificates.isEmpty()) {
			DefaultValidationContextExecutor.INSTANCE.validate(context)
		} else {
			context.validate()
			(verifier.revocationDataVerifier as? OcspResponderVerifier)?.checkAllResponders(context)
			CompleteValidationContextExecutor.INSTANCE.validate(context)
		}
	}
	
	/**
	 * Validate [parameters]'s document and map DSS's reports into the domain [ValidationReport].
	 *
	 * Report messages are localized through the validator's [SignedDocumentValidator.setLocale] to
	 * [ValidationParameters.language] when set — the server resolves it per request from the client's
	 * `Accept-Language` header — otherwise to the JVM default locale, which the desktop sets from the
	 * user's language preference via `LocalAppLocale`. DSS ships only an English message bundle, so the
	 * bundled `dss-messages_cs.properties` / `dss-messages_sk.properties` (shared JVM resources) supply
	 * Czech / Slovak. Any other locale gets DSS's English, whatever the JVM default locale is:
	 * [dssMessageLocale] picks the locale DSS is given, so that its lookup cannot fall back to a Czech
	 * or Slovak default.
	 *
	 * A custom validation policy that cannot be used, because no file is set for it or its file is
	 * missing, unreadable or not a validation policy, gives a [ValidationError.InvalidPolicy] before
	 * the document is read, instead of a report made under the default policy.
	 *
	 * A document that is not a PDF, or is one that cannot be read, gives a
	 * [ValidationError.InvalidDocument] (see [DocumentInputErrorDetector.isUnreadable]), and one whose streams unpack
	 * to too much data a [ValidationError.OversizedDocument] (see [withinUnpackingLimits]).
	 *
	 * A document that takes more computing time than [workLimits] allow gives a
	 * [ValidationError.DocumentTooCostly] (see [DocumentWork]).
	 *
	 * A JVM [Error], which [Either.catch] lets pass, is returned as a [ValidationError] (see [loggedDetailsOf]).
	 */
	override suspend fun validateDocument(parameters: ValidationParameters): OperationResult<ValidationReport> =
		withinWorkLimits(workLimits, { ValidationError.documentTooCostly(details = it.message, cause = it) }) {
			withinUnpackingLimits(parameters.inputBytes.size.toLong(), ValidationError.unpacksTooLarge()) {
				try {
					validate(parameters)
				} catch (e: Error) {
					ValidationError.validationFailed(details = loggedDetailsOf(e), cause = e).left()
				}
			}
		}

	/**
	 * Do what [validateDocument] describes, except that a JVM [Error] is thrown.
	 */
	private suspend fun validate(parameters: ValidationParameters): OperationResult<ValidationReport> {
		val policy = resolveValidationPolicy(parameters.resolvedConfig, parameters.customPolicyPath)
			.getOrElse { return it.left() }
		return Either.catch {
			val document = InMemoryDocument(parameters.inputBytes, parameters.inputName)

			val statusAlert = CollectingStatusAlert()
			val profileName = parameters.resolvedConfig?.profileName
			val readTrust = readStoredTrust(profileName)
				.onLeft { logger.warn { "Validating without the trust store: ${it.message} (${it.details})" } }
			val storedTrust = readTrust.getOrElse { StoredTrust() }
			val (cv, tlWarnings, revocationDownloads) = dssServiceFactory.buildValidationCertificateVerifier(
				parameters.resolvedConfig, storedTrust.anchors
			) { statusAlert }
			cv.rememberDownloads()
			val comparison = PageComparison()
			val executor = TrustPolicyExecutor()
			val validator = validatorFor(document, policy)
				.apply {
					setCertificateVerifier(cv)
					setValidationContextExecutor(validationContextExecutor(cv))
					setProcessExecutor(executor)
					setTokenExtractionStrategy(TokenExtractionStrategy.EXTRACT_CERTIFICATES_ONLY)
					val requested = parameters.language?.let { Locale.forLanguageTag(it) } ?: Locale.getDefault()
					setLocale(dssMessageLocale(requested))
					val pdf = dssServiceFactory.buildPdfObjectFactory()
					setPdfObjFactory(pdf.apply { setPdfDifferencesFinder(comparison) })
				}

			val disabledHash = parameters.resolvedConfig?.disabledHashAlgorithms ?: emptySet()
			val disabledEncryption = parameters.resolvedConfig?.disabledEncryptionAlgorithms ?: emptySet()
			val storedCertificates = storedTrust.anchors.map { DSSUtils.loadCertificate(it.der) to it.type }
			val anchorTypes = anchorTypesOf(storedCertificates)
			val trustSourcesOf: (CertificateWrapper) -> List<CertificateTrustSource> = { cert ->
				trustSourcesFor(cert, storedTrust.globalFingerprints, storedTrust.profileFingerprints, profileName)
			}

			/** Whether a trusted list trusts [cert] at the validation time of [data]. */
			fun trustedByList(data: DiagnosticData, cert: CertificateWrapper): Boolean = cert.binaries?.let {
				isTrustedByListAt(cv.trustedCertSources.sources, DSSUtils.loadCertificate(it), data.validationDate)
			} == true

			/** [reports] as our report, with what DSS's [messages] say of the data it gathered for them. */
			fun reportOf(reports: Reports, messages: List<String>): ValidationReport {
				val summariesConcerning: ((String?) -> Boolean) -> List<LocalizableText> = { concerns ->
					warningSanitizer.sanitize(messages, concerns = concerns).annotatedSummaries.map { it.summary }
				}
				val report = convertReports(reports, parameters.inputName, anchorTypes, trustSourcesOf) {
					trustedByList(reports.diagnosticData, it)
				}.withUncompared(comparison.uncompared, reports.detailedReport)
					.withCarriedChanges(comparison.carriedChanges)
				return report.copy(
					signatures = report.signatures.map { sig ->
						annotateRevocationCoverage(
							annotateDisabledAlgorithms(sig, disabledHash, disabledEncryption),
							summariesConcerning,
							reports,
						)
					},
					timestamps = report.timestamps.map { annotateRevocationCoverage(it, summariesConcerning, reports) },
					notices = unattributableSummaries(summariesConcerning, reports),
				)
			}

			val nonAuthorities = nonAuthoritiesAmong(storedCertificates.map { (certificate, _) -> certificate })
			val responderRule = cv.ocspResponderRule(storedCertificates)
			val responderCheck = cv.revocationDataVerifier as? OcspResponderVerifier
			responderCheck?.let { cv.timestampTokenVerifier = CountingTimestampVerifier(it) }

			/**
			 * The report on the document under the trust policy, or `null` when DSS relied on a timestamp that does not
			 * count in it while it gathered its data. The next validation does without that one.
			 *
			 * A timestamp may pass in DSS's verdict only because one that the trust policy rejects vouches for it. It
			 * proves nothing either, so what counts is asked again with the timestamps that pass without the rejected
			 * ones, until each that proves something passes in the verdict that rests on it.
			 */
			fun judgeSoundly(): ValidationReport? {
				val reports = validator.validateDocument(policy)
				val messages = statusAlert.drain()
				val data = reports.diagnosticData
				val dssVerdicts = reportOf(reports, messages)
				val unvouched = data.vouchedForByNonAuthority(nonAuthorities) { trustedByList(data, it) }
				val rejected = dssVerdicts.rejectedTimestamps() - unvouched
				val refused = data.refusedOcspAnswers(responderRule, cv.trustedCertSources)
				val behind = data.renewedKeysBehindAnswers(responderRule, cv.trustedCertSources)
				val newest = data.newestAcceptableData(policy)

				/** What counts while no timestamp but the [valid] ones may prove anything. */
				fun countingWith(valid: Set<String>): CountingEvidence =
					data.withAnswersOfRevokedResponders(refused, behind, newest) { it.id in valid }

				var valid = dssVerdicts.passedTimestamps() - unvouched
				var counting = countingWith(valid)
				if (responderCheck?.agreesOnProofs(counting.timestamps) == false) return null

				val rawReports = extractRawReports(reports, parameters.rawReportFormats)
				val distrusted = rejected + unvouched
				if (distrusted.isEmpty() && counting.refused.isEmpty()) return dssVerdicts.copy(rawReports = rawReports)
				val downgraded = data.timestampsDowngradedByPolicy(anchorTypes) { trustedByList(data, it) }

				/** The report when only what is [counting] counts. */
				fun strictly(counting: CountingEvidence): ValidationReport {
					val withoutAnswer = data.restingOn(counting.refused.keys)
					val strictReports = executor.judgeWithout(distrusted + downgraded, counting.refused)
					return dssVerdicts
						.underTrustPolicy(rejected, unvouched, withoutAnswer, reportOf(strictReports, messages))
				}

				var report = strictly(counting)
				while (true) {
					valid = valid intersect report.passedTimestamps()
					val left = countingWith(valid)
					if (left == counting) break
					counting = left
					report = strictly(left)
				}
				return report.copy(rawReports = rawReports)
					.takeIf { responderCheck?.agreesOnProofs(counting.timestamps) != false }
			}

			val report = generateSequence { Unit }.firstNotNullOf { judgeSoundly() }
			val euLotlWarning = if (
				euLotlUnavailableWarranted(
					results = report.signatures.map { it.indication to it.subIndication } +
						report.timestamps.map { it.indication to it.subIndication },
					useEuLotl = parameters.resolvedConfig?.validation?.useEuLotl == true,
					euLotlTrustLoaded = dssServiceFactory.isEuLotlTrustLoaded(),
				)
			) listOf(LocalizableText.Keyed(MessageKey.VALIDATION_EU_LOTL_UNAVAILABLE)) else emptyList()
			val trustStoreNotice = if (readTrust.isLeft()) {
				listOf(LocalizableText.of(MessageKey.VALIDATION_TRUST_STORE_UNREADABLE))
			} else {
				storedTrust.unreadableSubjects.map {
					LocalizableText.of(MessageKey.VALIDATION_TRUSTED_CERTIFICATE_UNREADABLE, it)
				}
			}
			report.copy(
				tlWarnings = euLotlWarning + tlWarnings,
				notices = trustStoreNotice + revocationDownloads.warnings() + report.notices,
			)
		}.mapLeft { exception ->
			if (documentInputErrorDetector.isUnreadable(exception, parameters.inputBytes)) {
				ValidationError.invalidDocument(details = exception.message, cause = exception)
			} else {
				ValidationError.validationFailed(details = exception.message, cause = exception)
			}
		}
	}
	
	/**
	 * Have this verifier download the issuers and the revocation data of each certificate only once, however
	 * often the document is validated with it (see [RememberingRevocationSource]).
	 */
	private fun CertificateVerifier.rememberDownloads() {
		crlSource = crlSource?.let { RememberingRevocationSource(it) }
		ocspSource = ocspSource?.let { RememberingRevocationSource(it) }
		aiaSource = aiaSource?.let { source ->
			val issuers = mutableMapOf<String, Set<CertificateToken>>()
			AIASource { certificate ->
				issuers.getOrPut(certificate.dssIdAsString) { source.getCertificatesByAIA(certificate) }
			}
		}
	}

	/**
	 * Read what the trust store holds for the global scope and for [profileName]'s, or return the first
	 * error. When any of these reads fails, the store counts as unreadable as a whole, so that a report never
	 * rests on some of its certificates while it says that none was used. A single certificate that cannot be
	 * read is no such error: the validation goes on with the others, and the report names the one it lacks.
	 */
	private suspend fun readStoredTrust(profileName: String?): OperationResult<StoredTrust> {
		val trust = trustStore.resolveReadable(TrustScope.of(profileName)).getOrElse { return it.left() }
		val global = trustStore.list(TrustScope.Global).getOrElse { return it.left() }
		val profile = profileName
			?.let { name -> trustStore.list(TrustScope.Profile(name)).getOrElse { return it.left() } }
			.orEmpty()
		val unreadable = trust.unreadable.map { it.fingerprint }.toSet()
		return StoredTrust(
			anchors = trust.anchors,
			globalFingerprints = global.fingerprints() - unreadable,
			profileFingerprints = profile.fingerprints() - unreadable,
			unreadableSubjects = trust.unreadable.map { it.subjectDN },
		).right()
	}

	/** The fingerprints of these certificates. */
	private fun List<TrustedCertificate>.fingerprints(): Set<String> = map { it.fingerprint }.toSet()

	/**
	 * The [ValidationPolicy] to validate under: the file at [customPolicyPath] when one is given,
	 * otherwise the file [config] names when its policy type is [ValidationPolicyType.CUSTOM_FILE],
	 * otherwise DSS's built-in default ETSI policy, with [config]'s algorithm constraints applied
	 * and its disabled hash / encryption algorithms removed, so that DSS itself treats them as
	 * non-compliant.
	 *
	 * A custom policy is never replaced by the default one, which could report valid what the
	 * custom policy rejects. A custom policy without a path, a path that names no readable file that
	 * holds data ([isReadableDataFile]), and a file that does not load as a validation policy each give
	 * a [ValidationError.InvalidPolicy].
	 */
	private fun resolveValidationPolicy(
		config: ResolvedConfig?,
		customPolicyPath: String?,
	): Either<ValidationError, ValidationPolicy> {
		val policyPath = customPolicyPath
			?: config?.validation?.takeIf { it.policyType == ValidationPolicyType.CUSTOM_FILE }
				?.let { it.customPolicyPath.orEmpty() }
		if (policyPath != null && policyPath.isBlank()) return ValidationError.policyFileNotSet().left()
		val policyFile = policyPath?.let { path ->
			runCatching { Path(path) }.getOrNull()
				?.takeIf { it.isReadableDataFile() }
				?.toFile()
				?: return ValidationError.policyFileUnreadable(path).left()
		}
		val constraints = config?.validation?.algorithmConstraints
		val disabledHash = config?.disabledHashAlgorithms ?: emptySet()
		val disabledEncryption = config?.disabledEncryptionAlgorithms ?: emptySet()
		return Either.catch { adeSPolicy.load(policyFile, constraints, disabledHash, disabledEncryption) }
			.mapLeft { exception ->
				val reason = generateSequence(exception) { it.cause }.firstNotNullOfOrNull { it.message }
				if (policyPath != null) {
					ValidationError.policyFileInvalid(policyPath, reason, exception)
				} else {
					ValidationError.validationFailed(reason, exception)
				}
			}
	}
	
	/**
	 * Convert DSS [Reports] into our domain [ValidationReport].
	 *
	 * A date DSS does not give stays `null`, such as the validity of the signing certificate of a
	 * signature that carries none. No other date is ever put in its place.
	 *
	 * @param anchorTypes The per-reference trust types of the store-managed anchors, as [anchorTypesOf] finds
	 *   them, used to apply the post-validation downgrade.
	 * @param trustedByList Whether a trusted list trusts a certificate at the validation time, which
	 *   exempts a store anchor from the downgrade (see [managedAnchorType]).
	 */
	internal fun convertReports(
		reports: Reports,
		documentName: String,
		anchorTypes: Map<String, TrustedCertificateType>,
		trustSourcesOf: (CertificateWrapper) -> List<CertificateTrustSource>,
		trustedByList: (CertificateWrapper) -> Boolean,
	): ValidationReport {
		val simpleReport = reports.simpleReport
		val detailedReport = reports.detailedReport
		val diagnosticData = reports.diagnosticData
		
		val allTimestampResults = diagnosticData.getTimestampList().associate { tsw ->
			tsw.id to convertTimestamp(tsw, simpleReport, detailedReport, anchorTypes, trustSourcesOf, trustedByList)
		}

		val sealedRevocationIds = timestampSealedRevocationIds(diagnosticData, allTimestampResults)

		val signatureTimestampIds = mutableSetOf<String>()
		
		val signatures = simpleReport.signatureIdList.map { sigId ->
			val sigWrapper = diagnosticData.getSignatureById(sigId)
			val sigTsIds = sigWrapper?.timestampList
				?.filter { it.type == eu.europa.esig.dss.enumerations.TimestampType.SIGNATURE_TIMESTAMP }
				?.map { it.id }
				?: emptyList()
			signatureTimestampIds.addAll(sigTsIds)
			
			val sigTimestamps = sigTsIds.mapNotNull { tsId -> allTimestampResults[tsId] }
			
			convertSignature(
				simpleReport, detailedReport, diagnosticData, sigId, anchorTypes, sealedRevocationIds, trustSourcesOf,
				trustedByList,
			).copy(
				timestamps = sigTimestamps
			)
		}
		
		val documentTimestamps = allTimestampResults
			.filterKeys { it !in signatureTimestampIds }
			.values.toList()
		
		return ValidationReport(
			documentName = documentName,
			validationTime = kotlin.time.Clock.System.now(),
			overallResult = overallResultOf(signatures),
			signatures = signatures,
			timestamps = documentTimestamps
		)
	}
	
	/**
	 * Convert a single DSS [TimestampWrapper] into a [TimestampValidationResult].
	 *
	 * Indication is resolved with a cascade, so the most authoritative available source is used:
	 *
	 * 1. [SimpleReport.getIndication] — the context-aware, aggregated result for independent
	 *    (top-level) timestamps such as the `DOCUMENT_TIMESTAMP` in a PAdES-BASELINE-LTA document.
	 * 2. [SimpleReport.getSignatureTimestamps] lookup — for `SIGNATURE_TIMESTAMP` tokens that are
	 *    embedded inside a PAdES signature and not listed as top-level simple-report tokens.
	 * 3. [DetailedReport] archival-data / basic-timestamp APIs — defensive last resort.
	 *
	 * **DSS indication mapping:** DSS uses [Indication.PASSED] / [Indication.FAILED] for
	 * individual validation objects (timestamps, building blocks), while
	 * [Indication.TOTAL_PASSED] / [Indication.TOTAL_FAILED] are reserved for the overall
	 * signature validation result.  Both pairs are mapped to the corresponding domain
	 * [ValidationIndication] value.
	 *
	 * **Note on expected INDETERMINATE status:** In a valid PAdES-BASELINE-LTA signature it
	 * can happen that DSS reports one or both timestamps as `INDETERMINATE` — typically with
	 * sub-indication `NO_POE` — when the TSA certificate is not directly identified as a trust
	 * service in the loaded trusted lists.  This does not affect the overall `TOTAL_PASSED`
	 * result of the containing signature.  When the TSA certificate *is* a trust anchor
	 * (e.g., directly listed in the EU LOTL), DSS reports the timestamp as `PASSED`.
	 *
	 * The sub-indication is resolved from the simple-report first, falling back to the BBB
	 * conclusion (which commonly carries `NO_POE`) so callers have a human-readable reason code.
	 */
	private fun convertTimestamp(
		tsw: TimestampWrapper,
		simpleReport: SimpleReport,
		detailedReport: DetailedReport,
		anchorTypes: Map<String, TrustedCertificateType>,
		trustSourcesOf: (CertificateWrapper) -> List<CertificateTrustSource>,
		trustedByList: (CertificateWrapper) -> Boolean,
	): TimestampValidationResult {
		DocumentWork.current()?.check()
		val id = tsw.id
		
		var rawIndication: Indication? = simpleReport.getIndication(id)
		var rawSubIndication: SubIndication? = simpleReport.getSubIndication(id)
		
		if (rawIndication == null) {
			val sigId = tsw.timestampedSignatures.firstOrNull()?.id
			if (sigId != null) {
				val srTs = simpleReport.getSignatureTimestamps(sigId).find { it.id == id }
				rawIndication = srTs?.indication
				rawSubIndication = srTs?.subIndication
			}
		}
		
		if (rawIndication == null) {
			rawIndication = detailedReport.getArchiveDataTimestampValidationIndication(id)
				?: detailedReport.getBasicTimestampValidationIndication(id)
			rawSubIndication = rawSubIndication
				?: detailedReport.getArchiveDataTimestampValidationSubIndication(id)
						?: detailedReport.getBasicTimestampValidationSubIndication(id)
		}
		
		val indication = when (rawIndication) {
			Indication.TOTAL_PASSED, Indication.PASSED -> ValidationIndication.TOTAL_PASSED
			Indication.TOTAL_FAILED, Indication.FAILED -> ValidationIndication.TOTAL_FAILED
			else -> ValidationIndication.INDETERMINATE
		}
		
		val bbb = detailedReport.getBasicBuildingBlockById(id)
		
		if (rawSubIndication == null) {
			rawSubIndication = bbb?.conclusion?.subIndication
				?: detailedReport.getBasicBuildingBlocksSubIndication(id)
						?: detailedReport.getArchiveDataTimestampValidationSubIndication(id)
						?: detailedReport.getBasicTimestampValidationSubIndication(id)
		}
		
		val subIndication = rawSubIndication?.toString()
		
		val qualification = try {
			detailedReport.getTimestampQualification(id)
				?.takeIf { it != TimestampQualification.NA }
				?.readable
		} catch (_: Exception) {
			null
		}
		
		val errors: List<LocalizableText> = bbb?.conclusion?.errors?.map { LocalizableText.Literal(it.value) } ?: emptyList()
		val warnings: List<LocalizableText> = bbb?.conclusion?.warnings?.map { LocalizableText.Literal(it.value) } ?: emptyList()
		val infos = bbb?.conclusion?.infos?.map { it.value } ?: emptyList()
		
		val tsaSubjectDN = tsw.signingCertificate?.getCertificateDN()?.let(::readableDistinguishedName)
		val policyUntrusted = isDowngradedByPolicy(
			managedAnchorType(tsw.signingCertificate, bbb?.xcv, anchorTypes, trustedByList),
			TrustedCertificateType.TSA,
		)

		return TimestampValidationResult(
			timestampId = id,
			type = tsw.type?.name?.replace('_', ' ')?.lowercase()?.replaceFirstChar { it.uppercase() } ?: "Unknown",
			indication = indication,
			subIndication = subIndication,
			productionTime = tsw.productionTime?.toKotlinInstant(),
			qualification = qualification,
			tsaSubjectDN = tsaSubjectDN,
			euLotlBacked = isEuLotlBacked(tsw.certificateChain),
			errors = if (policyUntrusted) errors + LocalizableText.of(MessageKey.VALIDATION_TIMESTAMP_POLICY_UNTRUSTED) else errors,
			warnings = warnings,
			infos = infos,
			qualificationErrors = detailedReport.getQualificationErrors(id).map { it.value },
			qualificationWarnings = detailedReport.getQualificationWarnings(id).map { it.value },
			qualificationInfos = detailedReport.getQualificationInfos(id).map { it.value },
			policyUntrusted = policyUntrusted,
			chain = buildCertificateChain(tsw.certificateChain, trustSourcesOf),
		)
	}
	
	/**
	 * Convert a single DSS signature entry into a [SignatureValidationResult],
	 * pulling rich certificate details from the [DiagnosticData].
	 *
	 * @param detailedReport Where DSS records which revocation tokens it accepted for the signing
	 *   certificate (see [acceptedRevocationIds]), and the trust anchor it validated the signature's
	 *   chain against.
	 * @param sealedRevocationIds Ids of revocation tokens protected by a document/archive timestamp
	 *   (see [timestampSealedRevocationIds]), used to mark the signing certificate's revocation
	 *   evidence as timestamp-sealed.
	 * @param trustedByList Whether a trusted list trusts a certificate at the validation time (see
	 *   [managedAnchorType]).
	 */
	private fun convertSignature(
		simpleReport: SimpleReport,
		detailedReport: DetailedReport,
		diagnosticData: DiagnosticData,
		signatureId: String,
		anchorTypes: Map<String, TrustedCertificateType>,
		sealedRevocationIds: Set<String>,
		trustSourcesOf: (CertificateWrapper) -> List<CertificateTrustSource>,
		trustedByList: (CertificateWrapper) -> Boolean,
	): SignatureValidationResult {
		DocumentWork.current()?.check()
		val indication = when (simpleReport.getIndication(signatureId)) {
			Indication.TOTAL_PASSED, Indication.PASSED -> ValidationIndication.TOTAL_PASSED
			Indication.TOTAL_FAILED, Indication.FAILED -> ValidationIndication.TOTAL_FAILED
			else -> ValidationIndication.INDETERMINATE
		}
		
		val errors: List<LocalizableText> = simpleReport.getAdESValidationErrors(signatureId).map { LocalizableText.Literal(it.value) }
		val warnings: List<LocalizableText> = simpleReport.getAdESValidationWarnings(signatureId).map { LocalizableText.Literal(it.value) }
		val infos = simpleReport.getAdESValidationInfo(signatureId).map { it.value }
		val qualificationErrors = simpleReport.getQualificationErrors(signatureId).map { it.value }
		val qualificationWarnings = simpleReport.getQualificationWarnings(signatureId).map { it.value }
		val dssQualification = simpleReport.getSignatureQualification(signatureId)
		val trustTier = dssQualification?.toTrustTier() ?: SignatureTrustTier.NOT_QUALIFIED
		val qualificationInfos = simpleReport.getQualificationInfo(signatureId).map { it.value }
		
		val signedBy = simpleReport.getSignedBy(signatureId) ?: "Unknown"
		val signatureLevel = simpleReport.getSignatureFormat(signatureId)?.toString() ?: "Unknown"
		val signatureTime = simpleReport.getBestSignatureTime(signatureId)?.toKotlinInstant()
		
		val sigWrapper = diagnosticData.getSignatureById(signatureId)
		val signingCert = sigWrapper?.signingCertificate
		val revocations = signingCert?.let {
			extractRevocations(
				it,
				sealedRevocationIds,
				detailedReport.acceptedRevocationIds(diagnosticData, signatureId, it.id),
			)
		} ?: emptyList()
		val policyUntrusted = isDowngradedByPolicy(
			managedAnchorType(
				signingCert,
				detailedReport.getBasicBuildingBlockById(signatureId)?.xcv,
				anchorTypes,
				trustedByList,
			),
			TrustedCertificateType.CA,
		)
		
		val euLotlBacked = isEuLotlBacked(sigWrapper?.certificateChain)
		
		val certificate = CertificateInfo(
			subjectDN = signingCert?.getCertificateDN()?.let(::readableDistinguishedName) ?: signedBy,
			issuerDN = signingCert?.getCertificateIssuerDN()?.let(::readableDistinguishedName) ?: "Unknown",
			serialNumber = signingCert?.serialNumber ?: "Unknown",
			validFrom = signingCert?.notBefore?.toKotlinInstant(),
			validTo = signingCert?.notAfter?.toKotlinInstant(),
			keyUsages = signingCert?.keyUsages?.map { it.name } ?: emptyList(),
			isQualified = trustTier != SignatureTrustTier.NOT_QUALIFIED,
			publicKeyAlgorithm = signingCert?.encryptionAlgorithm?.name,
			sha256Fingerprint = signingCert?.binaries?.let(::sha256FingerprintOf),
			chain = buildCertificateChain(sigWrapper?.certificateChain, trustSourcesOf),
		)
		
		val signatureQualification = dssQualification
			?.takeIf { it != SignatureQualification.NA }
			?.readable
		
		return SignatureValidationResult(
			signatureId = signatureId,
			indication = indication,
			subIndication = simpleReport.getSubIndication(signatureId)?.toString(),
			errors = if (policyUntrusted) errors + LocalizableText.of(MessageKey.VALIDATION_SIGNATURE_POLICY_UNTRUSTED) else errors,
			warnings = warnings,
			infos = infos,
			qualificationErrors = qualificationErrors,
			qualificationWarnings = qualificationWarnings,
			qualificationInfos = qualificationInfos,
			signedBy = signedBy,
			signatureLevel = signatureLevel,
			signatureTime = signatureTime,
			certificate = certificate,
			signatureQualification = signatureQualification,
			trustTier = trustTier,
			euLotlBacked = euLotlBacked,
			hashAlgorithm = sigWrapper?.digestAlgorithm?.name,
			encryptionAlgorithm = sigWrapper?.encryptionAlgorithm?.name,
			policyUntrusted = policyUntrusted,
			revocations = revocations,
		)
	}

	/**
	 * Ids of revocation tokens covered by a document or archive timestamp that passed validation. Such a
	 * timestamp seals the embedded revocation data: it proves that the data already existed when the timestamp
	 * was made and has not changed since. A timestamp DSS could not confirm proves neither. One the trust
	 * policy rejects proves neither as well; DSS cannot confirm it in the validation without its authority,
	 * which the report takes the revocation data from (see [underTrustPolicy]).
	 */
	private fun timestampSealedRevocationIds(
		diagnosticData: DiagnosticData,
		timestampResults: Map<String, TimestampValidationResult>,
	): Set<String> =
		diagnosticData.getTimestampList()
			.filter {
				it.type == eu.europa.esig.dss.enumerations.TimestampType.DOCUMENT_TIMESTAMP ||
					it.type == eu.europa.esig.dss.enumerations.TimestampType.ARCHIVE_TIMESTAMP
			}
			.filter { timestampResults[it.id]?.indication == ValidationIndication.TOTAL_PASSED }
			.flatMap { it.timestampedRevocations }
			.map { it.id }
			.toSet()

	/**
	 * Build the signing certificate's full chain (leaf-first, up to the trust anchor) as
	 * [CertificateChainLink]s, parsing every certificate's DER into a complete field dump. A
	 * certificate whose binaries DSS did not extract is skipped. Drives the full-certificate dialog.
	 */
	private fun buildCertificateChain(
		chain: List<CertificateWrapper>?,
		trustSourcesOf: (CertificateWrapper) -> List<CertificateTrustSource>,
	): List<CertificateChainLink> =
		chain.orEmpty().mapNotNull { cert ->
			DocumentWork.current()?.check()
			val der = cert.binaries ?: return@mapNotNull null
			val details = extractCertificateDetails(der)
			CertificateChainLink(
				commonName = subjectCommonName(details),
				subjectDN = readableDistinguishedName(cert.getCertificateDN()),
				selfSigned = cert.getCertificateDN() == cert.getCertificateIssuerDN(),
				trustedVia = trustSourcesOf(cert),
				details = details,
				der = der,
			)
		}

	/**
	 * The trust sources that vouch for [cert] under the validation's environment — empty unless
	 * [cert] is itself a trust anchor ([CertificateWrapper.isTrusted]). This gate matters because
	 * DSS's `trustServices` reflects a certificate's chain relationship to a trusted-list CA and is
	 * populated on the leaf too; only the anchor is actually trusted, so a leaf covered by a
	 * TL-listed CA must not be marked.
	 *
	 * For an anchor, store membership is matched against our own per-scope fingerprints (so global
	 * and profile are attributed distinctly); a trusted certificate not in our store is anchored by
	 * a trusted list, named EU LOTL when it is backed by it.
	 */
	private fun trustSourcesFor(
		cert: CertificateWrapper,
		globalTrustedFingerprints: Set<String>,
		profileTrustedFingerprints: Set<String>,
		profileName: String?,
	): List<CertificateTrustSource> {
		if (!cert.isTrusted) return emptyList()
		val fingerprint = cert.binaries?.let { certFingerprint(it) }
		val storeSources = buildList {
			if (fingerprint != null) {
				if (fingerprint in globalTrustedFingerprints) add(CertificateTrustSource.GlobalStore)
				if (profileName != null && fingerprint in profileTrustedFingerprints) {
					add(CertificateTrustSource.ProfileStore(profileName))
				}
			}
		}
		return storeSources.ifEmpty {
			listOf(CertificateTrustSource.TrustedList(if (isEuLotlBackedCert(cert)) "EU LOTL" else null))
		}
	}

	/** Whether [cert]'s trust services place it on the EU LOTL (or a national list that is a member). */
	private fun isEuLotlBackedCert(cert: CertificateWrapper): Boolean =
		cert.trustServices.any { ts ->
			ts.listOfTrustedLists?.url == DssServiceFactory.EU_LOTL_URL ||
				ts.trustedList?.let {
					it.url == DssServiceFactory.EU_LOTL_URL || it.parent?.url == DssServiceFactory.EU_LOTL_URL
				} == true
		}

	/**
	 * Pull the subject common name out of an already-parsed [details] dump for a concise chain-row
	 * label, or `null` when the subject carries none. Reads the "Subject" section's CN field produced
	 * by [extractCertificateDetails]; on absence returns `null` so the caller shows the full DN.
	 */
	private fun subjectCommonName(details: List<CertificateDetailSection>): String? =
		details.firstOrNull { it.title == "Subject" }
			?.fields?.firstOrNull { it.label.endsWith("(CN)") }
			?.value

	/**
	 * Map *every* revocation token DSS holds for the signing certificate into [RevocationInfo],
	 * newest first, so the caller can present all of them — typically an embedded token sealed at
	 * signing time and a fresh one fetched online during validation — without choosing between them.
	 * [sealedRevocationIds] marks tokens a document/archive timestamp protects (see
	 * [timestampSealedRevocationIds]), and [acceptedRevocationIds] the tokens DSS accepted as
	 * evidence about the signing certificate, as `DetailedReport.acceptedRevocationIds` finds them;
	 * every other token is marked as not accepted.
	 */
	private fun extractRevocations(
		signingCert: CertificateWrapper,
		sealedRevocationIds: Set<String>,
		acceptedRevocationIds: Set<String>,
	): List<RevocationInfo> =
		signingCert.certificateRevocationData
			.sortedByDescending { it.productionDate?.time ?: Long.MIN_VALUE }
			.map { revocation ->
				RevocationInfo(
					method = revocation.revocationType?.name ?: "Unknown",
					status = revocation.status?.name ?: "UNKNOWN",
					revoked = revocation.isRevoked,
					embedded = revocation.isInternalRevocationOrigin,
					sealedByTimestamp = revocation.id in sealedRevocationIds,
					origin = revocation.origin?.name ?: "Unknown",
					sourceUrl = revocation.sourceAddress?.takeIf { it.isNotBlank() },
					producedAt = revocation.productionDate?.toKotlinInstant(),
					thisUpdate = revocation.thisUpdate?.toKotlinInstant(),
					nextUpdate = revocation.nextUpdate?.toKotlinInstant(),
					revocationDate = revocation.revocationDate?.toKotlinInstant(),
					reason = revocation.reason?.name,
					accepted = revocation.id in acceptedRevocationIds,
				)
			}
	
	/**
	 * Whether a certificate chain's eIDAS trust anchor is published on the EU LOTL (or a national
	 * trusted list that is a member of it), as opposed to a user-added custom trusted list. Applies
	 * to both signing certificates and TSA certificates.
	 *
	 * Walks [certificateChain] and checks the trust services that govern its trust anchor: it is
	 * EU-LOTL-backed when any such service's trusted list (or the list of trusted lists it belongs
	 * to) is the EU LOTL ([DssServiceFactory.EU_LOTL_URL]).
	 */
	private fun isEuLotlBacked(certificateChain: List<CertificateWrapper>?): Boolean =
		certificateChain?.any { isEuLotlBackedCert(it) } ?: false

	/**
	 * Append warnings to a [SignatureValidationResult] when the signature's hash or
	 * encryption algorithm is in the disabled set.
	 *
	 * This serves as a safety net on top of the DSS policy patching performed in
	 * [AdESPolicy.load]: even when a custom policy file is loaded (which may not
	 * reflect the disabled sets), the user always sees an explicit warning.
	 *
	 * [SignatureValidationResult.hashAlgorithm] and [SignatureValidationResult.encryptionAlgorithm]
	 * hold the names of DSS's enum constants, such as `SHA3_256` and `RSASSA_PSS`, which are not
	 * always spelled as the `dssName` of the domain enums, so each disabled algorithm is compared
	 * by the constant DSS maps it to.
	 */
	internal fun annotateDisabledAlgorithms(
		sig: SignatureValidationResult,
		disabledHash: Set<HashAlgorithm>,
		disabledEncryption: Set<EncryptionAlgorithm>,
	): SignatureValidationResult {
		val extra = mutableListOf<LocalizableText>()

		val sigHashName = sig.hashAlgorithm
		if (sigHashName != null && disabledHash.any { DigestAlgorithm.forName(it.dssName).name == sigHashName }) {
			extra += LocalizableText.of(MessageKey.VALIDATION_HASH_DISABLED, sigHashName)
		}

		val sigEncName = sig.encryptionAlgorithm
		if (sigEncName != null && disabledEncryption.any { it.toDss().name == sigEncName }) {
			extra += LocalizableText.of(MessageKey.VALIDATION_ENCRYPTION_DISABLED, sigEncName)
		}
		
		return if (extra.isEmpty()) sig
		else sig.copy(warnings = sig.warnings + extra)
	}

	/**
	 * Attach the certificate verifier's revocation-coverage warnings to the signature, and to each
	 * of its timestamps, that they are actually about.
	 *
	 * DSS raises these against the validation context as a whole while naming the certificates they
	 * concern, so a document carrying several signatures would otherwise see one signature's gap
	 * repeated on all of them. Each warning is placed where it belongs: one naming the signing chain
	 * goes to the signature, one naming a timestamp's own chain goes to that timestamp. Where one
	 * names certificates of several of them, each is told of its own alone: how many of its
	 * certificates are concerned, and the time by which newer revocation data is due for those.
	 *
	 * The indication is deliberately left untouched. Revocation data issued before the time it has
	 * to cover does not make a signature invalid — the ETSI process reaches PASSED without it, since
	 * DSS's default policy sets revocation freshness to `IGNORE` — but it does leave the signature
	 * resting on evidence that could not have recorded a revocation happening after that evidence
	 * was issued. That is a warning, not a failure.
	 *
	 * @param summariesConcerning The summaries of the verifier's warnings about the objects whose DSS
	 *   identifiers the predicate accepts, those alone (see [DssWarningSanitizer.sanitize]).
	 */
	private fun annotateRevocationCoverage(
		sig: SignatureValidationResult,
		summariesConcerning: ((String?) -> Boolean) -> List<LocalizableText>,
		reports: Reports,
	): SignatureValidationResult {
		val chainIds = reports.diagnosticData.getSignatureById(sig.signatureId)
			?.certificateChain
			?.map { it.id }
			?.toSet()
			?: emptySet()
		return sig.copy(
			warnings = sig.warnings + summariesConcerning { it in chainIds },
			timestamps = sig.timestamps.map { annotateRevocationCoverage(it, summariesConcerning, reports) },
		)
	}

	/**
	 * Attach the revocation-coverage warnings naming [timestamp] itself or a certificate of its
	 * chain — the proof-of-existence gap DSS reports when a timestamp's TSA chain has no revocation
	 * data issued after the timestamp it has to cover.
	 *
	 * @param summariesConcerning As in the overload for a signature.
	 */
	private fun annotateRevocationCoverage(
		timestamp: TimestampValidationResult,
		summariesConcerning: ((String?) -> Boolean) -> List<LocalizableText>,
		reports: Reports,
	): TimestampValidationResult {
		val ownedIds = reports.diagnosticData.getTimestampList()
			.find { it.id == timestamp.timestampId }
			?.let { tsw -> tsw.certificateChain.map { it.id }.toSet() + tsw.id }
			?: emptySet()
		return timestamp.copy(warnings = timestamp.warnings + summariesConcerning { it in ownedIds })
	}

	/**
	 * The summaries of what [annotateRevocationCoverage] cannot place on a signature or a timestamp of
	 * the document: a warning DSS raised without naming its objects at all, and, of one that names
	 * some, the objects that belong to no chain. Reported in [ValidationReport.notices] so that a
	 * warning is never silently dropped.
	 */
	private fun unattributableSummaries(
		summariesConcerning: ((String?) -> Boolean) -> List<LocalizableText>,
		reports: Reports,
	): List<LocalizableText> {
		val attributable = attributableDssIds(reports)
		return summariesConcerning { it !in attributable }
	}

	/**
	 * Every DSS identifier a signature or a timestamp of the document answers for: the certificates
	 * of each signing chain, each timestamp, and the certificates of each timestamp's own chain.
	 */
	private fun attributableDssIds(reports: Reports): Set<String> {
		val diagnosticData = reports.diagnosticData
		val ids = mutableSetOf<String>()
		reports.simpleReport.signatureIdList
			.mapNotNull { diagnosticData.getSignatureById(it) }
			.forEach { signature -> signature.certificateChain.forEach { ids += it.id } }
		diagnosticData.getTimestampList().forEach { timestamp ->
			ids += timestamp.id
			timestamp.certificateChain.forEach { ids += it.id }
		}
		return ids
	}

	/**
	 * Marshal the raw DSS report XML strings the caller actually requested via
	 * [ValidationParameters.rawReportFormats] so they can be carried on the domain
	 * [ValidationReport] for later export.
	 *
	 * Each `reports.xml*` getter triggers a JAXB marshalling pass (the diagnostic-data
	 * report in particular can be large), so formats absent from [formats] are never
	 * marshaled, and an empty [formats] set, the default, skips marshalling entirely. The
	 * strings are the ones DSS writes itself, with no round-trip through the domain model.
	 *
	 * A report DSS cannot marshal is left out and logged: the validation is complete by then,
	 * so its verdict must not be lost with the raw report.
	 */
	internal fun extractRawReports(
		reports: Reports,
		formats: Set<RawReportFormat>,
	): Map<RawReportFormat, String> = buildMap {
		for (format in formats) {
			DocumentWork.current()?.check()
			runCatching {
				when (format) {
					RawReportFormat.XML_DETAILED -> reports.xmlDetailedReport
					RawReportFormat.XML_SIMPLE -> reports.xmlSimpleReport
					RawReportFormat.XML_DIAGNOSTIC -> reports.xmlDiagnosticData
					RawReportFormat.XML_ETSI -> reports.xmlValidationReport
				}
			}
				.onFailure { logger.warn(it) { "DSS could not write its ${format.name} report" } }
				.getOrNull()
				?.let { put(format, it) }
		}
	}
}
