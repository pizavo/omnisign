package cz.pizavo.omnisign.data.repository

import arrow.core.flatMap
import arrow.core.getOrElse
import arrow.core.left
import arrow.core.right
import cz.pizavo.omnisign.ades.policy.SigningKeyExpirationChecker
import cz.pizavo.omnisign.data.service.MissingTokenPinException
import cz.pizavo.omnisign.data.service.Pkcs11SessionCache
import cz.pizavo.omnisign.data.service.Pkcs11TokenLocks
import cz.pizavo.omnisign.data.service.SunPkcs11LibraryNames
import cz.pizavo.omnisign.data.service.TokenListingAccess
import cz.pizavo.omnisign.data.service.TokenListingLimit
import cz.pizavo.omnisign.data.service.aliases
import cz.pizavo.omnisign.data.service.conflictWith
import cz.pizavo.omnisign.data.service.missingTokenPin
import cz.pizavo.omnisign.data.service.namedBy
import cz.pizavo.omnisign.data.util.toKotlinInstant
import cz.pizavo.omnisign.domain.model.config.ResolvedConfig
import cz.pizavo.omnisign.domain.model.config.enums.EncryptionAlgorithm
import cz.pizavo.omnisign.domain.model.config.enums.HashAlgorithm
import cz.pizavo.omnisign.domain.model.config.enums.SignatureLevel
import cz.pizavo.omnisign.domain.model.config.enums.TokenType
import cz.pizavo.omnisign.domain.model.config.enums.toDomainOrNull
import cz.pizavo.omnisign.domain.model.config.enums.toDss
import cz.pizavo.omnisign.domain.model.error.ConfigurationError
import cz.pizavo.omnisign.domain.model.error.OperationError
import cz.pizavo.omnisign.domain.model.error.SigningError
import cz.pizavo.omnisign.domain.model.error.localizableText
import cz.pizavo.omnisign.domain.model.parameters.SigningParameters
import cz.pizavo.omnisign.domain.model.result.OperationResult
import cz.pizavo.omnisign.domain.model.result.SigningResult
import cz.pizavo.omnisign.domain.model.text.LocalizableText
import cz.pizavo.omnisign.domain.model.text.MessageKey
import cz.pizavo.omnisign.domain.model.text.shownInReport
import cz.pizavo.omnisign.domain.model.trust.ResolvedTrustAnchor
import cz.pizavo.omnisign.domain.model.trust.TrustScope
import cz.pizavo.omnisign.domain.model.value.Sensitive
import cz.pizavo.omnisign.domain.model.value.commonNameOf
import cz.pizavo.omnisign.domain.repository.*
import cz.pizavo.omnisign.domain.service.*
import eu.europa.esig.dss.enumerations.DigestAlgorithm
import eu.europa.esig.dss.enumerations.SignatureAlgorithm
import eu.europa.esig.dss.enumerations.SignaturePackaging
import eu.europa.esig.dss.model.InMemoryDocument
import eu.europa.esig.dss.model.SignatureValue
import eu.europa.esig.dss.model.ToBeSigned
import eu.europa.esig.dss.pades.PAdESSignatureParameters
import eu.europa.esig.dss.pades.signature.PAdESService
import eu.europa.esig.dss.spi.DSSPKUtils
import eu.europa.esig.dss.spi.validation.CertificateVerifier
import eu.europa.esig.dss.spi.x509.revocation.RevocationToken
import eu.europa.esig.dss.token.AbstractSignatureTokenConnection
import eu.europa.esig.dss.token.DSSPrivateKeyEntry
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.bouncycastle.asn1.x509.SubjectPublicKeyInfo
import java.io.File
import java.security.PublicKey
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Clock
import eu.europa.esig.dss.enumerations.EncryptionAlgorithm as DssEncryptionAlgorithm
import eu.europa.esig.dss.enumerations.SignatureLevel as DssSignatureLevel

/**
 * JVM implementation of [SigningRepository] backed by the EU DSS library.
 *
 * Handles the complete PAdES signing flow:
 * - Certificate and token selection
 * - Optional RFC 3161 timestamp embedding
 * - Optional visible signature appearance
 * - CRL/OCSP revocation data for B-LT and B-LTA levels
 * - PdfBox memory-efficient document handling
 *
 * [SigningResult.signatureLevel] is read back out of the signed bytes with [readCreatedSignature] rather
 * than echoed from the request, so a document that fell short of the level it was signed at — most
 * often a B-LT request whose revocation data could not be fetched — is reported as what it is. It is
 * the level of the signature just made, as [SigningResult.signatureId] is the identifier DSS gives it:
 * the signatures the document carried before do not count. A
 * signing tool that overstated a conformance level would be worse than one that declined to state
 * it, and the request alone is not evidence of anything. The first warning of such a result, and of one
 * whose level cannot be read back, says so and why ([withLevelShortfall]), and
 * [SigningResult.hasRevocationWarnings] has the frontends act on it.
 *
 * A [CancellationException] is passed on rather than returned as a [SigningError]: cancelling the
 * coroutine an operation runs in, as closing the window or a client hanging up does, is no failure
 * of the operation. A JVM [Error] is returned as a [SigningError] (see [loggedDetailsOf]).
 *
 * @property libraryNames Tells whether the JDK can load the library of a PKCS#11 token from where it lies. A token
 *   whose library it cannot load is refused before its PIN is asked for ([unusable]).
 */
class DssSigningRepository(
	private val tokenService: TokenService,
	private val configRepository: ConfigRepository,
	private val credentialStore: CredentialStore,
	private val dssServiceFactory: DssServiceFactory,
	private val algorithmExpirationChecker: AlgorithmExpirationChecker,
	private val warningSanitizer: DssWarningSanitizer,
	private val tspErrorDetector: TspErrorDetector,
	private val trustStore: TrustStore,
	private val documentInputErrorDetector: DocumentInputErrorDetector,
	private val sessionCache: Pkcs11SessionCache,
	private val signatureSpaceErrorDetector: SignatureSpaceErrorDetector,
	private val logCapture: DssLogCapture,
	private val timestampHashAlgorithmGuard: TimestampHashAlgorithmGuard,
	private val tokenLocks: Pkcs11TokenLocks,
	private val signingKeyExpirationChecker: SigningKeyExpirationChecker,
	private val listingLimit: TokenListingLimit<List<CertificateEntry>?> = TokenListingLimit(),
	private val libraryNames: SunPkcs11LibraryNames = SunPkcs11LibraryNames(),
	private val workLimits: DocumentWorkLimits = DocumentWorkLimits.FOR_ANYONES_DOCUMENTS,
) : SigningRepository {
	
	/**
	 * The tokens the last discovery found, among which [unlockToken] looks. It is volatile, as an unlock can run on
	 * another thread than the discovery, and so can several discoveries at once. Each replaces the list as a whole.
	 */
	@Volatile
	private var discoveredTokens: List<TokenInfo> = emptyList()
	
	/**
	 * Stored PINs that a token slot has refused, kept so that they are not submitted to it again;
	 * see [loginWithStoredPin].
	 */
	private val refusedStoredPins = ConcurrentHashMap<StoredPinSlot, Sensitive<String>>()

	/**
	 * One lock per token slot, held while a stored PIN is submitted to it; see [loginWithStoredPin].
	 */
	private val storedPinLocks = ConcurrentHashMap<StoredPinSlot, Mutex>()
	
	/**
	 * Sign the document in [parameters] with the key they select, at the level and with the hash and
	 * encryption algorithms that they or the resolved configuration choose. When neither names an
	 * encryption algorithm, the one the key implies signs, and an EdDSA key signs with the hash its
	 * curve fixes, whatever hash they choose.
	 *
	 * Fails with [ConfigurationError.InvalidConfiguration] before any key is looked up when the hash
	 * algorithm, or an encryption algorithm that [parameters] or the configuration names, is disabled
	 * in the resolved configuration, and once the key is known when the encryption algorithm the key
	 * implies, or the hash an EdDSA key's curve fixes, is disabled there; [signatureAlgorithmFor]
	 * lists the other refusals that need the key. Only the resolved configuration's disabled sets
	 * count: the per-request sets on [SigningParameters] are for the web target, which sends them to
	 * the server.
	 *
	 * Fails with [SigningError.ExpiredAlgorithm] before any key is looked up when the hash algorithm
	 * is past its expiration date under a FAIL level, and once the key is known when the hash an
	 * EdDSA key's curve fixes is; under a WARN level, either signs with a warning instead.
	 *
	 * Fails with [SigningError.ExpiredKey] once the key is known, before it signs, when keys of its type
	 * and size are past their expiration date under a FAIL level, and signs with a warning when they are
	 * under a WARN level ([SigningKeyExpirationChecker]). A key on a token that lists its certificates
	 * without a login is refused before the PIN is asked for ([resolveFromLockedToken]). A key whose
	 * algorithm the validation policy does not list, as EdDSA, signs with a warning.
	 *
	 * Fails with [SigningError.ExpiredCertificate] or [SigningError.CertificateNotYetValid] when the signing
	 * certificate is not valid at this time ([certificateDateError]), also before the PIN where a token lists it.
	 *
	 * The level, requested or configured, alone decides whether the signature carries a timestamp:
	 * a [SignatureLevel.PADES_BASELINE_B] signature carries none, needs no timestamp server and never
	 * sets one up, and every higher level carries one. At such a level, signing fails with
	 * [SigningError.InvalidParameters] before any key is looked up when [SigningParameters.addTimestamp]
	 * is `false`, and with [SigningError.TimestampError] when no timestamp server is configured.
	 *
	 * Fails with [ConfigurationError.InvalidConfiguration] before any key is looked up when the
	 * level carries a timestamp and [TimestampHashAlgorithmGuard] refuses the hash algorithm the
	 * timestamp server is set to: it is disabled, or past its expiration date under a FAIL level.
	 * Under a WARN level the document is signed with a warning instead. Every timestamp the signature
	 * gets digests with that algorithm.
	 *
	 * Fails with the [TrustStore]'s error before any key is looked up, whatever the level, when the
	 * certificates trusted for the profile cannot all be read. Without them the revocation check below would
	 * pass over a certificate whose chain they anchor, so a revoked one could sign, and a B-LT or B-LTA
	 * signature would lack its revocation data. A store that was never used holds no certificates and is
	 * no failure.
	 *
	 * Fails with [SigningError.CertificateRevoked] before the key signs when the revocation data
	 * fetched for the signing certificate's chain shows the certificate, or one above it, revoked or
	 * suspended; see [signingChainRevocation]. The check is skipped when the resolved configuration
	 * turns revocation checking off, as the verifier then has no revocation source. It runs before
	 * the DSS log capture starts, so that what DSS logs while it fetches the data, such as that the
	 * chain is untrusted or that no data could be found, does not become a warning: B-B and B-T
	 * signing fetched no revocation data before, and at B-LT and B-LTA DSS fetches it again while it
	 * embeds it, and logs the same then.
	 *
	 * A PKCS#11 token is used with its lock held ([Pkcs11TokenLocks]), from before the token is opened, or a
	 * session of it kept unlocked is borrowed, until the key has signed: the token is given back then
	 * ([giveBack]), before any timestamp is requested, so that a slow server holds up no other signature.
	 * The revocation check runs with the lock held all the same. It needs the signing certificate, which is
	 * only known once the token is open, and opening the token again to sign would ask for the PIN a second
	 * time on a token with its own PIN pad.
	 *
	 * Fails with [SigningError.TimestampError] when the timestamp server, which signing at B-T and
	 * above calls, cannot be reached, refuses the request, an HTTP error status included, or answers
	 * with something other than a timestamp token. [TspErrorDetector] attributes the failure to the
	 * server whose URL the resolved configuration gives, and its message names that server, and the
	 * remedy when the server refused the hash algorithm it is set to. Without a timestamp server in
	 * the resolved configuration no failure is blamed on one, as none can have caused it.
	 *
	 * Fails with [SigningError.MalformedDocument] before any key is looked up when the document has no PDF header,
	 * when something else comes before that header ([DocumentInputErrorDetector.hasBytesBeforeHeader]), or when it
	 * is damaged and would lose something to a signature ([DocumentInputErrorDetector.losesObjectsInUpdate]). A signed
	 * document that lacks something of the original all the same is never returned
	 * ([DocumentInputErrorDetector.keepsAll]): signing fails with that error then too.
	 *
	 * Fails with [SigningError.LockedDocument] when a certification or the lock of an earlier signature forbids a new
	 * one, and with [SigningError.EncryptedDocument] when the document needs a password or its permissions forbid a
	 * signature, both before any key is looked up too ([SignatureRestrictionChecker.checkNewSignature]). DSS checks
	 * the same once more when it prepares the signature.
	 *
	 * At B-LT and above, DSS covers the signatures the document already holds along with the new one, so these are
	 * looked at before any key is looked up. Signing fails with [SigningError.EarlierCertificateExpired] then when DSS
	 * would add no timestamp to the document because of one of them ([barringTimestamp]), unless the resolved
	 * configuration allows expired certificates. One that does not verify is passed over ([passOver]). The new
	 * signature has to pass every check of DSS all the same.
	 *
	 * An earlier signature that does not verify stops signing at no level, but a warning names its signer. Below B-LT
	 * it is found when the finished document is read ([readCreatedSignature]), which takes no reading of its own.
	 *
	 * Fails with [SigningError.OversizedDocument] when the document's streams unpack to too much data (see
	 * [withinUnpackingLimits]).
	 *
	 * Fails with [SigningError.DocumentTooCostly] when the document takes more computing time than
	 * [workLimits] allow (see [DocumentWork]): the signature itself takes little, but DSS reads the signatures
	 * the document already carries, and at B-LT and B-LTA checks their certificates to embed what they need.
	 *
	 * An exception that stops a signature whose caller was cancelled by then, such as the one a login given up
	 * on the token's PIN pad ends with, ends it cancelled rather than with an error, and so does finding no key
	 * by then, as when its PIN dialog was closed without a PIN.
	 */
	override suspend fun signDocument(parameters: SigningParameters): OperationResult<SigningResult> =
		withinWorkLimits(workLimits, { SigningError.documentTooCostly(details = it.message, cause = it) }) {
			withinUnpackingLimits(parameters.inputBytes.size.toLong(), SigningError.unpacksTooLarge()) {
				sign(parameters)
			}
		}

	/**
	 * Do what [signDocument] describes, except for the limits on what the document unpacks to.
	 */
	@Suppress("TooGenericExceptionCaught", "CyclomaticComplexMethod", "LongMethod", "ReturnCount")
	private suspend fun sign(parameters: SigningParameters): OperationResult<SigningResult> {
		var tsaUrl: String? = null
		var tsaHashAlgorithm: HashAlgorithm? = null
		return try {
			val document = InMemoryDocument(parameters.inputBytes, parameters.inputName)
			
			val resolvedConfigResult = resolveConfig(parameters)
			if (resolvedConfigResult.isLeft()) return resolvedConfigResult.leftOrNull()!!.left()
			val resolvedConfig = resolvedConfigResult.getOrNull()!!
			tsaUrl = resolvedConfig.timestampServer?.url
			tsaHashAlgorithm = resolvedConfig.timestampServer?.hashAlgorithm
			val effectiveLevel = parameters.signatureLevel ?: resolvedConfig.signatureLevel
			val effectiveHash = parameters.hashAlgorithm ?: resolvedConfig.hashAlgorithm
			val effectiveEncryption = parameters.encryptionAlgorithm ?: resolvedConfig.encryptionAlgorithm
			disabledHashError(effectiveHash, resolvedConfig)?.let { return it.left() }
			effectiveEncryption?.let { disabledEncryptionError(it, resolvedConfig) }?.let { return it.left() }
			val dssSignatureLevel = effectiveLevel.toDss()

			if (effectiveEncryption != null && !effectiveEncryption.isCompatibleWith(effectiveHash)) {
				return SigningError.hashEncryptionIncompatible(
					hash = effectiveHash.name,
					encryption = effectiveEncryption.name,
					compatibleHashes = effectiveEncryption.compatibleHashAlgorithms.joinToString { it.name },
				).left()
			}

			val expiryWarnings = mutableListOf<LocalizableText>()
			expiredHashError(effectiveHash, resolvedConfig, expiryWarnings)?.let { return it.left() }

			val requiresTimestamp = effectiveLevel != SignatureLevel.PADES_BASELINE_B
			if (requiresTimestamp && !parameters.addTimestamp) {
				return SigningError.levelNeedsTimestamp(effectiveLevel.name).left()
			}
			if (requiresTimestamp && resolvedConfig.timestampServer == null) {
				return SigningError.timestampServerRequired(effectiveLevel.name).left()
			}
			if (requiresTimestamp) {
				timestampHashAlgorithmGuard.refusal(resolvedConfig, expiryWarnings)?.let { return it.left() }
			}
			
			if (!documentInputErrorDetector.looksLikePdf(parameters.inputBytes)) {
				return SigningError.malformedDocument(details = "input has no %PDF- header").left()
			}
			if (documentInputErrorDetector.hasBytesBeforeHeader(parameters.inputBytes)) {
				return SigningError.bytesBeforePdf().left()
			}
			val outline = documentInputErrorDetector.outline(parameters.inputBytes)
			if (outline.losesObjectsInUpdate) {
				return SigningError.breaksWhenChanged().left()
			}
			if (outline.mayForbidSignature) SignatureRestrictionChecker().checkNewSignature(document)
			val earlier = if (outline.isSigned && effectiveLevel >= SignatureLevel.PADES_BASELINE_LT) {
				earlierSignatures(parameters.inputBytes)
			} else {
				emptyList()
			}
			if (resolvedConfig.validation.allowExpiredCertificate != true) {
				earlier.barringTimestamp()?.let {
					return SigningError.earlierCertificateExpired(it.signer, it.lapsedOn.toString()).left()
				}
			}

			val anchors = trustStore.resolve(TrustScope.of(resolvedConfig.profileName)).getOrElse { return it.left() }
			parameters.visibleSignature?.let { look ->
				visibleSignatureImage(document, look, Clock.System.now()).onLeft { return it.left() }
			}

			val keyResult = if (parameters.keystoreFile != null) {
				resolveKeyFromKeystore(parameters)
			} else {
				resolvePrivateKey(parameters, resolvedConfig)
			}
			val resolvedKey = keyResult.getOrElse {
				currentCoroutineContext().ensureActive()
				return it.left()
			}
			
			try {
				if (resolvedKey.tokenType == TokenType.WINDOWS_MY && !effectiveHash.isMscapiCompatible) {
					return SigningError.hashNotSupportedByWindowsStore(
						hash = effectiveHash.name,
						details = "Windows CNG only supports SHA-256, SHA-384 and SHA-512 for ECDSA and RSA " +
								"signing with certificate store keys. " +
								"Change the hash algorithm to SHA256, SHA384, or SHA512 in your profile or with --hash.",
					).left()
				}
				
				val privateKey = resolvedKey.privateKey
				val certificate = privateKey.certificate.certificate
				certificateDateError(
					extractSubjectCN(certificate.subjectX500Principal),
					certificate.notBefore.toKotlinInstant(),
					certificate.notAfter.toKotlinInstant(),
					resolvedConfig.validation,
					Clock.System.now(),
				)?.let { return it.left() }
				val signatureAlgorithm = signatureAlgorithmFor(
					privateKey, effectiveEncryption, effectiveHash,
					resolvedKey.tokenType, resolvedConfig, expiryWarnings,
				).getOrElse { return it.left() }
				expiredKeyError(
					signatureAlgorithm.encryptionAlgorithm,
					DSSPKUtils.getPublicKeySize(privateKey.certificate.publicKey),
					resolvedConfig,
					expiryWarnings,
				)?.let { return it.left() }
				signingKeyExpirationChecker
					.unlistedWarning(signatureAlgorithm.encryptionAlgorithm, resolvedConfig.validation)
					?.let { expiryWarnings += it }
				val statusAlert = CollectingStatusAlert()
				val (service, verifier, tlWarnings, revocationDownloads) = buildSigningService(
					resolvedConfig,
					anchors,
					dssSignatureLevel,
					statusAlert
				)
				verifier.passOver(earlier.brokenIds())
				val signatureParams = buildSignatureParameters(
					privateKey, signatureAlgorithm, dssSignatureLevel, parameters, tsaHashAlgorithm,
				).apply { passOver(earlier.brokenIds()) }
				parameters.visibleSignature?.let { look ->
					signatureParams.imageParameters = visibleSignatureImage(
						document,
						look,
						signatureParams.bLevel().signingDate.toKotlinInstant(),
						extractSubjectCN(certificate.subjectX500Principal),
					).getOrElse { return it.left() }
					expiryWarnings +=
						listOfNotNull(transparentImageWarning(document, signatureParams.imageParameters.image))
				}
				if (resolvedConfig.validation.checkRevocation != false) {
					signingChainRevocation(signatureParams, verifier)?.let { return certificateRevokedError(it).left() }
				}
				val certIdNames = buildCertIdNames(privateKey)
				val keyLogSession = logCapture.start()
				val (signatureValue, keyWarnings) = try {
					val dataToSign: ToBeSigned = service.getDataToSign(document, signatureParams)
					signWith(resolvedKey, dataToSign, signatureParams.signatureAlgorithm) to keyLogSession.stop()
				} finally {
					keyLogSession.stop()
				}
				giveBack(resolvedKey)
				val logSession = logCapture.start()
				try {
					val signedDocument = service.signDocument(document, signatureParams, signatureValue)
					val signingWarnings = statusAlert.drain() + (keyWarnings + logSession.stop()).distinct()
					
					val outputBytes = withContext(Dispatchers.IO) {
						signedDocument.openStream().use { it.readAllBytes() }
					}
					
					if (!documentInputErrorDetector.keepsAll(parameters.inputBytes, outputBytes)) {
						return SigningError.breaksWhenChanged().left()
					}
					val created =
						readCreatedSignature(outputBytes, verifier, dssServiceFactory.buildPdfObjectFactory())
					val reachedLevel = created?.level
					val fallsShort = reachedLevel == null || reachedLevel < effectiveLevel
					val sanitized = warningSanitizer.sanitize(
						signingWarnings,
						certIdNames,
						if (fallsShort) SHORTFALL_SUPPRESSED_CATEGORIES else SIGNING_SUPPRESSED_CATEGORIES,
						ownWarnings = brokenSignatureWarnings(created?.brokenSigners ?: earlier.brokenSigners()) +
							expiryWarnings + tlWarnings + revocationDownloads.warnings(),
						withoutIssuer = { certificates ->
							holdersWithoutIssuer(certificates, verifier, signatureParams.certificateChain) {
								certificatesIn(outputBytes, dssServiceFactory.buildPdfObjectFactory())
							}
						},
					).let { if (fallsShort) it.withLevelShortfall(reachedLevel, effectiveLevel) else it }

					SigningResult(
						outputBytes = outputBytes,
						outputName = parameters.inputName,
						signatureId = created?.id ?: fallbackSignatureId(parameters.inputName),
						signatureLevel = reachedLevel?.name ?: SigningResult.UNKNOWN_LEVEL,
						annotatedWarnings = sanitized.annotatedSummaries,
						rawWarnings = sanitized.raw,
						hasRevocationWarnings = fallsShort || sanitized.hasRevocationWarnings,
					).right()
				} finally {
					logSession.stop()
				}
			} finally {
				giveBack(resolvedKey)
			}
		} catch (e: CancellationException) {
			throw e
		} catch (e: Exception) {
			currentCoroutineContext().ensureActive()
			val url = tsaUrl
			val details = tspErrorDetector.details(e, url)
			if (url != null &&
				(tspErrorDetector.isTspException(e) || tspErrorDetector.isTimestampRequestFailure(e, url))
			) {
				SigningError.TimestampError(
					text = tspErrorDetector.userMessage(e, url, tsaHashAlgorithm),
					details = details,
					cause = e,
				).left()
			} else if (documentInputErrorDetector.isEncrypted(e, parameters.inputBytes)) {
				SigningError.pdfEncrypted(details = details, cause = e).left()
			} else if (documentInputErrorDetector.isLocked(e)) {
				SigningError.pdfLocked(details = details, cause = e).left()
			} else if (documentInputErrorDetector.isDamaged(e, parameters.inputBytes)) {
				SigningError.malformedDocument(details = details, cause = e).left()
			} else if (signatureSpaceErrorDetector.isSignatureTooLarge(e)) {
				SigningError.signatureTooLarge(details = details, cause = e).left()
			} else {
				SigningError.signingFailed(details = details, cause = e).left()
			}
		} catch (e: Error) {
			SigningError.signingFailed(details = loggedDetailsOf(e), cause = e).left()
		}
	}

	/**
	 * The signatures that the document [inputBytes] holds before it is signed once more, read without any trust anchor,
	 * as the operation asks of them only what does not depend on one.
	 */
	private fun earlierSignatures(inputBytes: ByteArray): List<HeldSignature> =
		readHeldSignatures(
			inputBytes,
			dssServiceFactory.buildLevelInspectionVerifier(config = null).verifier,
			dssServiceFactory.buildPdfObjectFactory(),
		)

	/**
	 * Sign [dataToSign] with the key that [resolved] holds, using [algorithm].
	 *
	 * An unlocked session that [resolved] borrowed from the [sessionCache] and that fails to sign
	 * is closed and dropped from the cache rather than handed back, as the token it was opened on
	 * is most likely gone: a token that is not a smart card can be unplugged and plugged back in
	 * without any PC/SC event, which leaves a session that no longer works. The next signature then
	 * opens the token again and asks for its PIN instead of failing the same way. A JVM [Error] that
	 * stops the signature drops the session as an exception does.
	 */
	@Suppress("TooGenericExceptionCaught")
	private suspend fun signWith(
		resolved: ResolvedKey,
		dataToSign: ToBeSigned,
		algorithm: SignatureAlgorithm,
	): SignatureValue = try {
		resolved.token.sign(dataToSign, algorithm, resolved.privateKey)
	} catch (e: Throwable) {
		resolved.borrowedFrom?.let { sessionCache.invalidate(it) }
		throw e
	}

	@Suppress("TooGenericExceptionCaught")
	override suspend fun listAvailableCertificates(
		promptForLocked: Boolean,
	): OperationResult<CertificateDiscoveryResult> {
		return try {
			val tokensResult = tokenService.discoverTokens()
			tokensResult.fold(
				ifLeft = { return it.left() },
				ifRight = { tokens ->
					discoveredTokens = tokens
					
					val partialResults = coroutineScope {
						tokens.map { token -> async { discoverTokenCertificatesSilent(token) } }.awaitAll()
					}
					val certificates = partialResults.flatMap { it.certificates }.toMutableList()
					val warnings = partialResults.flatMap { it.tokenWarnings }.toMutableList()
					val locked = partialResults.flatMap { it.lockedTokens }
					
					val stillLocked = mutableListOf<LockedTokenInfo>()
					if (promptForLocked && locked.isNotEmpty()) {
						val tokensById = tokens.associateBy { it.id }
						for (entry in locked) {
							val token = tokensById[entry.tokenId]
							if (token == null) {
								stillLocked.add(entry)
								continue
							}
							loadPromptedCertificates(token).fold(
								ifLeft = { error ->
									if (error.isTokenNotAnswering()) {
										warnings.addAll(inaccessible(token, error).tokenWarnings)
									} else {
										stillLocked.add(entry)
									}
								},
								ifRight = { certs -> certificates.addAll(certs.toAvailableCertificateInfoList(token)) },
							)
						}
					} else {
						stillLocked.addAll(locked)
					}
					
					CertificateDiscoveryResult(
						certificates = certificates,
						tokenWarnings = warnings,
						lockedTokens = stillLocked,
					).right()
				}
			)
		} catch (e: CancellationException) {
			throw e
		} catch (e: Exception) {
			SigningError.listCertificatesFailed(details = e.message, cause = e).left()
		} catch (e: Error) {
			SigningError.listCertificatesFailed(details = loggedDetailsOf(e), cause = e).left()
		}
	}
	
	/**
	 * List the certificates of the locked [token] once the user has entered its PIN.
	 *
	 * Only what follows the entry of the PIN is given up after a while ([TokenListingLimit]). A token of a library
	 * the user marked as having its own PIN pad has no limit, as nothing tells when the PIN was typed there.
	 *
	 * The PIN is not asked for while an earlier listing of the token hangs, as nothing would log in with it.
	 */
	private suspend fun loadPromptedCertificates(token: TokenInfo): OperationResult<List<CertificateEntry>> {
		listingLimit.awaitEarlier(token)?.let { return it.left() }
		if (tokenService.hasOwnPinPad(token)) return tokenService.loadCertificates(token, null)
		currentCoroutineContext().ensureActive()
		val pin = tokenService.requestPin(token)
		currentCoroutineContext().ensureActive()
		if (pin == null) return SigningError.pinEntryCancelled(token.name).left()
		return listingLimit.run(token, TokenListingAccess.TypedPin(pin)) { tokenService.loadCertificates(token, pin) }
			.map { it.orEmpty() }
	}

	/**
	 * Probe and enumerate certificates for a single [token] without prompting for credentials.
	 *
	 * Returns a partial [CertificateDiscoveryResult] containing only the data relevant to
	 * this token.  Results from all tokens are merged by [listAvailableCertificates] after
	 * all parallel probes complete; the optional prompted pass then re-attempts any
	 * `lockedTokens` it produced.
	 *
	 * A PIN-protected token with a PIN stored for it is logged in to with that PIN through
	 * [loginWithStoredPin] and reported as locked when the login fails. A stored PIN that the
	 * token's slot refuses, now or before, is not submitted to it again; the token is then listed
	 * as though no PIN were stored. A listing cancelled by then submits no stored PIN.
	 *
	 * That login is given up after a while ([TokenListingLimit]), so that a token that hangs keeps
	 * no other from being listed, and so is the listing of an OS key store. All of
	 * [loginWithStoredPin] runs under the limit rather than the login alone, so that a PIN the token
	 * refuses only after that is remembered as refused all the same, and not submitted again.
	 *
	 * PIN-protected tokens without a usable stored credential are listed by [discoverWithoutLogin].
	 * Tokens that are physically absent are silently skipped. Load errors for PINless tokens
	 * (e.g., OS key stores) are reported as warnings so the user can diagnose the issue, and so is a
	 * token that does not answer, one whose session has still not closed ([Pkcs11SessionCache.isHanging])
	 * included. It is not reported as locked, as its PIN would then be asked for in vain. So is a token whose
	 * library the JDK cannot load ([unusable]), whose public certificates are not offered either, as none of
	 * them could sign.
	 */
	@Suppress("TooGenericExceptionCaught")
	private suspend fun discoverTokenCertificatesSilent(token: TokenInfo): CertificateDiscoveryResult {
		if (!tokenService.probeTokenPresent(token)) {
			return CertificateDiscoveryResult(certificates = emptyList())
		}
		unusable(token)?.let { return inaccessible(token, it) }
		if (token.requiresPin) {
			val storedPin = readStoredPin(token) ?: return discoverWithoutLogin(token)
			currentCoroutineContext().ensureActive()
			return listingLimit.run(token, TokenListingAccess.StoredPin(storedPin)) {
				loginWithStoredPin(token, storedPin, refusalIn = { it.leftOrNull()?.cause }) {
					tokenService.loadCertificatesSilent(token, storedPin)
				} ?: null.right()
			}.fold(
				ifLeft = { error -> if (error.isTokenNotAnswering()) inaccessible(token, error) else locked(token) },
				ifRight = { certs ->
					certs?.let { CertificateDiscoveryResult(certificates = it.toAvailableCertificateInfoList(token)) }
						?: discoverWithoutLogin(token)
				},
			)
		}
		return listingLimit.run(token, TokenListingAccess.NoPin) {
			tokenService.loadCertificatesSilent(token, null)
		}.fold(
			ifLeft = { error -> inaccessible(token, error) },
			ifRight = { certs ->
				CertificateDiscoveryResult(certificates = certs.orEmpty().toAvailableCertificateInfoList(token))
			},
		)
	}

	/**
	 * Why [token] cannot be logged in to now, whatever its PIN: the JDK cannot load its PKCS#11 library from where
	 * it lies ([SunPkcs11LibraryNames]), or a session of it has still not closed, so that it does not answer. Or
	 * `null`, when neither is so.
	 */
	private suspend fun unusable(token: TokenInfo): OperationError? {
		val library = token.path?.takeIf { token.type == TokenType.PKCS11 }
		return when {
			library != null && libraryNames.loadableName(library) == null -> SigningError.libraryNotLoadable(token.name)
			sessionCache.isHanging(token.id) -> SigningError.tokenNotAnswering(token.name)
			else -> null
		}
	}

	/** Whether this is the error that a token does not answer ([SigningError.tokenNotAnswering]). */
	private fun OperationError.isTokenNotAnswering(): Boolean =
		(localizableText() as? LocalizableText.Keyed)?.key == MessageKey.SIGNING_TOKEN_NOT_ANSWERING

	/** The listing of [token], which could not be read for [error], as a warning that says why. */
	private fun inaccessible(token: TokenInfo, error: OperationError): CertificateDiscoveryResult =
		CertificateDiscoveryResult(
			certificates = emptyList(),
			tokenWarnings = listOf(
				TokenDiscoveryWarning(
					tokenId = token.id,
					tokenName = token.name,
					message = error.details?.let { LocalizableText.Literal(it) } ?: error.localizableText(),
					details = error.cause?.cause?.let { deepCause ->
						generateSequence(deepCause) { it.cause }
							.mapNotNull { it.message?.trim() }.firstOrNull { it.isNotBlank() }
							?.takeIf { it != (error.details ?: error.message) }
					},
				)
			),
		)

	/** The listing of [token], whose certificates can only be read once the user has unlocked it. */
	private fun locked(token: TokenInfo): CertificateDiscoveryResult = CertificateDiscoveryResult(
		certificates = emptyList(),
		lockedTokens = listOf(LockedTokenInfo(token.id, token.name, token.type.name)),
	)

	/**
	 * List the certificates of a PIN-protected [token] that has no usable stored PIN, without
	 * logging in to it.
	 *
	 * Tries an unauthenticated listing via [TokenService.listCertificatesNoLogin]: when the token
	 * exposes public certificate objects (verified for Czech qualified tokens) those are returned
	 * so the certificate is selectable immediately and the PIN is deferred to signing, where the
	 * shared deterministic alias resolves the same key.  A token the user unlocked earlier whose
	 * session is still open is listed with the certificates of that session too.  When that yields
	 * nothing — certs are private and the token is not unlocked, or the probe failed — the token is
	 * reported as locked instead.
	 */
	private suspend fun discoverWithoutLogin(token: TokenInfo): CertificateDiscoveryResult {
		val noLoginCerts = tokenService.listCertificatesNoLogin(token)
			.fold(ifLeft = { emptyList() }, ifRight = { it })
		return if (noLoginCerts.isNotEmpty()) {
			CertificateDiscoveryResult(certificates = noLoginCerts.toAvailableCertificateInfoList(token))
		} else {
			locked(token)
		}
	}

	/**
	 * Submit [pin], the PIN stored for [token], through [login], unless the slot [token] is pinned
	 * to has refused that very PIN before.
	 *
	 * Nobody watches a stored PIN being submitted, so a wrong one would otherwise be sent again on
	 * every listing and every signature until the token blocks its PIN. A refusal — recognised by
	 * [isPinRejection] in an exception [login] throws, or in the failure [refusalIn] finds in its
	 * result — is therefore remembered for the slot, PIN retries being counted per slot, and that
	 * PIN is not submitted to the slot again until the stored value changes or the process
	 * restarts. Logins with a stored PIN hold one lock per slot, so that concurrent requests cannot
	 * each spend a retry on a PIN before the first refusal is known.
	 * That lock is taken before the token's own ([Pkcs11TokenLocks]), which [login] waits for, and nobody who
	 * holds the token's waits for it.
	 *
	 * @param token Token, pinned to the slot that [login] logs in to.
	 * @param pin The PIN stored for [token].
	 * @param refusalIn Picks the failure to inspect out of a result of [login], if it holds one.
	 * @param login Logs in to [token] with [pin] and returns what it read.
	 * @return The result of [login], or `null` when the slot refused [pin], before or now.
	 */
	@Suppress("TooGenericExceptionCaught")
	private suspend fun <T> loginWithStoredPin(
		token: TokenInfo,
		pin: Sensitive<String>,
		refusalIn: (T) -> Throwable? = { null },
		login: suspend () -> T,
	): T? {
		val slot = StoredPinSlot(token.id, token.pkcs11SlotId)
		return storedPinLocks.computeIfAbsent(slot) { Mutex() }.withLock {
			if (refusedStoredPins[slot] == pin) return@withLock null
			val result = try {
				login()
			} catch (e: Exception) {
				if (!e.isPinRejection()) throw e
				refuseStoredPin(token, slot, pin, e)
				return@withLock null
			}
			val refusal = refusalIn(result)
			if (refusal?.isPinRejection() == true) {
				refuseStoredPin(token, slot, pin, refusal)
				return@withLock null
			}
			refusedStoredPins.remove(slot)
			result
		}
	}

	/**
	 * Remember that [slot] of [token] refused [pin], the PIN stored for [token], and say so in the
	 * log, the only place an operator of a signing server learns that the stored PIN has stopped
	 * working.
	 *
	 * Nobody is told of [refusal], the exception the login failed with, as the PIN is asked for instead.
	 * A JVM [Error] the token then failed to close with, which [refusal] holds as a suppressed exception,
	 * is therefore logged here, with its stack trace.
	 */
	private fun refuseStoredPin(token: TokenInfo, slot: StoredPinSlot, pin: Sensitive<String>, refusal: Throwable) {
		refusedStoredPins[slot] = pin
		logger.warn {
			"Token '${token.name}'${slot.slotId?.let { " (slot $it)" } ?: ""} refused the PIN stored " +
				"for it in the keychain under service '$TOKEN_CREDENTIAL_SERVICE', account '${token.id}'. " +
				"OmniSign will not submit that PIN to it again until the stored PIN changes or OmniSign restarts."
		}
		refusal.suppressedExceptions.filterIsInstance<Error>().forEach { error ->
			logger.warn(error) { "A JVM error stopped token '${token.name}' from closing; it may stay logged in" }
		}
	}

	/**
	 * Whether any slot of [token] has refused [pin], the PIN stored for [token].
	 */
	private fun hasRefusedStoredPin(token: TokenInfo, pin: Sensitive<String>): Boolean =
		refusedStoredPins.any { (slot, refused) -> slot.tokenId == token.id && refused == pin }

	@Suppress("TooGenericExceptionCaught")
	override suspend fun unlockToken(tokenId: String): OperationResult<List<AvailableCertificateInfo>> {
		return try {
			val token = discoveredTokens.find { it.id == tokenId }
				?: return SigningError.tokenNotFound(tokenId).left()
			unusable(token)?.let { return it.left() }
			val certsResult = tokenService.loadCertificates(token, null)
			certsResult.map { certs -> certs.toAvailableCertificateInfoList(token) }
		} catch (e: CancellationException) {
			throw e
		} catch (e: Exception) {
			currentCoroutineContext().ensureActive()
			SigningError.unlockTokenFailed(details = e.message, cause = e).left()
		} catch (e: Error) {
			SigningError.unlockTokenFailed(details = loggedDetailsOf(e), cause = e).left()
		}
	}
	
	@Suppress("TooGenericExceptionCaught")
	override suspend fun loadCertificatesFromFile(filePath: String): OperationResult<List<AvailableCertificateInfo>> {
		return try {
			val file = File(filePath)
			if (!file.exists()) return SigningError.fileNotFound(file.path).left()
			val password = tokenService.requestPassword(
				LocalizableText.of(MessageKey.SIGNING_PKCS12_PASSWORD_PROMPT, file.name),
				LocalizableText.of(MessageKey.SIGNING_PKCS12_PASSWORD_PROMPT_TITLE),
			) ?: return SigningError.passwordEntryCancelled().left()
			keystoreCertificates(file, password)
		} catch (e: CancellationException) {
			throw e
		} catch (e: Exception) {
			SigningError.loadCertificatesFromFileFailed(details = e.message, cause = e).left()
		} catch (e: Error) {
			SigningError.loadCertificatesFromFileFailed(details = loggedDetailsOf(e), cause = e).left()
		}
	}

	@Suppress("TooGenericExceptionCaught")
	override suspend fun listCertificatesFromKeystore(
		keystoreFile: String,
		keystorePassword: Sensitive<String>?,
	): OperationResult<List<AvailableCertificateInfo>> {
		return try {
			val file = File(keystoreFile)
			if (!file.exists()) return SigningError.fileNotFound(file.path).left()
			keystoreCertificates(file, keystorePassword ?: Sensitive(""))
		} catch (e: CancellationException) {
			throw e
		} catch (e: Exception) {
			SigningError.listCertificatesFailed(details = e.message, cause = e).left()
		} catch (e: Error) {
			SigningError.listCertificatesFailed(details = loggedDetailsOf(e), cause = e).left()
		}
	}

	/**
	 * The certificates of the PKCS#12 keystore at [file], opened with [password] as the token that
	 * [keystoreTokenInfo] builds for it, so that each alias is the one [resolveKeyFromKeystore]
	 * matches when a document is signed from the same file.
	 */
	private suspend fun keystoreCertificates(
		file: File,
		password: Sensitive<String>,
	): OperationResult<List<AvailableCertificateInfo>> {
		val token = keystoreTokenInfo(file)
		return tokenService.loadCertificatesSilent(token, password).map { it.toAvailableCertificateInfoList(token) }
	}

	/**
	 * Resolve the effective [ResolvedConfig] for [parameters], falling back to the stored config.
	 * Returns [OperationResult] so that disabled-algorithm violations propagate as errors.
	 */
	private suspend fun resolveConfig(parameters: SigningParameters): OperationResult<ResolvedConfig> {
		if (parameters.resolvedConfig != null) return parameters.resolvedConfig.right()
		val config = configRepository.getCurrentConfig()
		return ResolvedConfig.resolve(
			global = config.global,
			profile = config.activeProfile?.let { config.profiles[it] },
			operationOverrides = null
		)
	}
	
	/**
	 * Build a [PAdESService] wired with a certificate verifier, PDF factory, and optional TSA.
	 *
	 * The TSA is wired in only above PAdES-BASELINE-B: a B-B signature carries no timestamp, so DSS
	 * would never contact it.
	 *
	 * Uses [DssServiceFactory.buildSigningCertificateVerifier], which loads EU LOTL and custom
	 * trusted-list sources together with the directly-trusted certificates, so that TSA and
	 * certificate chains are properly trusted.
	 *
	 * @param anchors The certificates the [TrustStore] holds for [resolvedConfig]'s profile.
	 * @param statusAlert A [CollectingStatusAlert] that will capture verifier warnings
	 *   (missing revocation data, uncovered POE, etc.) fired during the signing operation.
	 * @return The wired [PAdESService], the verifier behind it, and any TL-loading warnings.
	 */
	private fun buildSigningService(
		resolvedConfig: ResolvedConfig,
		anchors: List<ResolvedTrustAnchor>,
		signatureLevel: DssSignatureLevel,
		statusAlert: CollectingStatusAlert,
	): SigningService {
		val (cv, tlWarnings, revocationDownloads) = dssServiceFactory.buildSigningCertificateVerifier(
			resolvedConfig,
			anchors
		) { statusAlert }
		val service = PAdESService(cv).apply {
			setPdfObjFactory(SignatureHidingPdfObjectFactory(dssServiceFactory.buildPdfObjectFactory()))
			resolvedConfig.timestampServer
				?.takeIf { signatureLevel != DssSignatureLevel.PAdES_BASELINE_B }
				?.let { dssServiceFactory.buildTspSource(it) }
				?.let { setTspSource(RevocationRefreshingTspSource(it, revocationDownloads)) }
		}
		return SigningService(service, cv, tlWarnings, revocationDownloads)
	}

	/**
	 * A [PAdESService] wired for signing, together with the [CertificateVerifier] behind it.
	 *
	 * The verifier is carried out of [buildSigningService] so that the level can be read back out of
	 * the signed bytes by [readCreatedSignature] under the same trust anchors the signature was made
	 * with — see [readPadesLevel], which explains why anchorless answers are wrong. Reusing this one rather than
	 * building a second costs nothing, since its trusted lists are already composed.
	 *
	 * @property service The service to sign with.
	 * @property verifier The verifier the service validates against.
	 * @property warnings TL-loading warnings, which a frontend shows in its user's language.
	 * @property revocationDownloads The revocation data the signature fetches.
	 */
	private data class SigningService(
		val service: PAdESService,
		val verifier: CertificateVerifier,
		val warnings: List<LocalizableText>,
		val revocationDownloads: RevocationDownloadBudget,
	)

	/**
	 * Return the first [DSSPrivateKeyEntry] that matches the requested alias, looked for on the
	 * token the alias names, or the first available key of any discovered token when no alias is
	 * requested, together with its [AbstractSignatureTokenConnection] and the source [TokenType].
	 *
	 * When no token yields a matching key, the error is the one the last token that could not be
	 * opened failed with, such as a PKCS#12 file that refuses its password, or
	 * [SigningError.pinEntryCancelled] for a token whose PIN prompt was cancelled or, as on a server,
	 * could not be shown, so that the user learns why instead of being told that no certificate was
	 * found. Only when every token tried opened is the error that no certificate, or none for the
	 * requested alias, was found. When the tokens cannot be discovered at all, the error is the one
	 * discovery failed with.
	 *
	 * Uses a two-pass strategy to avoid unnecessary PIN prompts:
	 *
	 * 1. **Silent pass** — tries every token that does not require interactive input:
	 *    tokens without a PIN requirement and PIN-protected tokens whose credential is
	 *    already stored in the [CredentialStore].  If the requested certificate is found
	 *     here, the method returns immediately and no PIN dialog is ever shown.  A token
	 *    that refuses its stored PIN, now or on an earlier listing or signature, is left
	 *    for the interactive pass as though no PIN were stored; see [loginWithStoredPin].
	 * 2. **Interactive pass** — reached only when the silent pass did not produce a match.
	 *    Iterates over the PIN-protected tokens that were skipped and prompts the user
	 *    for each ([resolveFromLockedToken]).
	 *
	 * A PKCS#11 token whose session the [sessionCache] keeps unlocked is tried through that session
	 * first ([keptSessionKey]), before its stored PIN is read or the user is asked for one. When the
	 * session holds no matching key, the token is opened as one with no kept session is, with its
	 * stored PIN or one the user enters, and never with an empty PIN in its place: SunPKCS11 logs in
	 * with whatever PIN it is given to a slot that is not logged in, such as another slot of the card
	 * or one whose session was closed meanwhile, and a card may count an empty PIN as a wrong one.
	 *
	 * The hardware presence of PKCS#11 tokens is probed via [TokenService.probeTokenPresent]
	 * before any PIN prompt.  Tokens whose card is not inserted are silently skipped.
	 * The PIN obtained from the credential store or the user is reused for both
	 * [TokenService.loadCertificatesSilent] and [TokenService.getSigningToken] so it is never
	 * entered twice and never discarded.
	 *
	 * Within each token, [tryResolveFromToken] opens the PKCS#11 slot that actually holds the
	 * selected certificate's private key, which need not be the slot discovery pinned the
	 * [TokenInfo] to on a card that presents several token-present slots.
	 *
	 * When an alias is requested, only the token it names is tried. An alias ends with the id of
	 * the token it was listed from (`…@<token id>`, see
	 * [pkcs11CertAlias][cz.pizavo.omnisign.data.service.pkcs11CertAlias]) and
	 * [selectSigningKeyByAlias] matches it whole, so no other token can hold the certificate.
	 * Trying another PKCS#11 token of the same middleware would open it at
	 * [SigningParameters.certificateSlotId], a slot of the named token, and log in to that slot
	 * with the other token's PIN, spending one of the named token's PIN attempts.
	 *
	 * Two certificates of the token can share an alias, and it may show only one of them before a login. When
	 * [parameters] give the fingerprint of the certificate the user chose from a list, no other one signs. By the
	 * alias alone, one that names two certificates is refused with an error that lists them
	 * ([SigningError.aliasNotUnique]), before the token is opened where its listing without a login shows both
	 * ([refusalBeforePin]), and otherwise once its keys are read. The certificate of the key found is held against
	 * that listing as well ([confirmedBy]). The listing starts a process, so it is read only for a token in several
	 * slots, of which one is opened at a time, and for one that is still locked. For any other, an alias counts as
	 * chosen from the keys read after a login, as they are here.
	 */
	private suspend fun resolvePrivateKey(
		parameters: SigningParameters,
		config: ResolvedConfig,
	): OperationResult<ResolvedKey> {
		val alias = parameters.certificateAlias
		val noKey = alias?.let { SigningError.noCertificateFoundForAlias(it) } ?: SigningError.noCertificateFound()
		val tokens = tokenService.discoverTokens().getOrElse { return it.left() }
		
		val presentTokens = tokens
			.filter { alias == null || alias.endsWith("@${it.id}") }
			.filter { tokenService.probeTokenPresent(it) }
		val deferredPinTokens = mutableListOf<TokenInfo>()
		var openFailure: OperationError? = null
		
		for (tokenInfo in presentTokens) {
			val byAliasInSlots = tokenInfo.severalSlots && parameters.certificateFingerprint == null
			val listed = if (byAliasInSlots) listedWithoutLogin(tokenInfo, parameters) else emptyList()
			listed.chosenBy(parameters).leftOrNull()?.takeIf { parameters.certificateSlotId == null }
				?.let { return it.left() }
			keptSessionKey(tokenInfo, parameters).getOrElse { return it.left() }
				?.let { return it.confirmedBy(listed, tokenInfo, parameters) }
			val storedPin = if (tokenInfo.requiresPin) {
				readStoredPin(tokenInfo)
					?: run { deferredPinTokens.add(tokenInfo); continue }
			} else {
				null
			}

			tryResolveFromToken(tokenInfo, storedPin, parameters, passwordIsStored = storedPin != null)
				.onLeft { openFailure = it }
				.getOrNull()?.let { return it.confirmedBy(listed, tokenInfo, parameters) }
			if (storedPin != null && hasRefusedStoredPin(tokenInfo, storedPin)) deferredPinTokens.add(tokenInfo)
		}
		
		for (tokenInfo in deferredPinTokens) {
			resolveFromLockedToken(tokenInfo, parameters, config)
				.onLeft { openFailure = it }
				.getOrNull()?.let { return it.right() }
		}
		
		return (openFailure ?: noKey).left()
	}
	
	/**
	 * The certificates [tokenInfo] lists without a login, in whichever slot, or none when they cannot be listed or
	 * [parameters] give no alias to look for among them.
	 */
	private suspend fun listedWithoutLogin(
		tokenInfo: TokenInfo,
		parameters: SigningParameters,
	): List<CertificateEntry> =
		if (parameters.certificateAlias == null) {
			emptyList()
		} else {
			tokenService.listCertificatesNoLogin(tokenInfo).getOrNull().orEmpty()
		}

	/**
	 * The one of these certificates, listed from one token, that [parameters] name: the one with their fingerprint
	 * when they give one, and otherwise the one with their alias; `null` when it is not here, or they name none; or
	 * the error that the alias names several.
	 */
	private fun List<CertificateEntry>.chosenBy(parameters: SigningParameters): OperationResult<CertificateEntry?> {
		val fingerprint = parameters.certificateFingerprint
		return if (fingerprint != null) {
			firstOrNull { it.fingerprint == fingerprint }.right()
		} else {
			parameters.certificateAlias?.let { alias -> namedBy(alias) { it.aliases() } } ?: null.right()
		}
	}

	/**
	 * This key, found on [tokenInfo] for the alias [parameters] give, or the error that the alias names several
	 * certificates, when [listed], what the token listed without a login, has another certificate under it
	 * ([conflictWith]). The key is given back then ([giveBack]). One found by the fingerprint that [parameters]
	 * give is the one chosen, whatever its alias.
	 */
	private suspend fun ResolvedKey.confirmedBy(
		listed: List<CertificateEntry>,
		tokenInfo: TokenInfo,
		parameters: SigningParameters,
	): OperationResult<ResolvedKey> {
		val conflict = parameters.certificateAlias?.takeIf { parameters.certificateFingerprint == null }?.let { alias ->
			listed.conflictWith(privateKey.certificate.certificate, alias, parameters.certificateSlotId, tokenInfo)
		} ?: return right()
		giveBack(this)
		return conflict.left()
	}

	/**
	 * Resolve a signing key for [parameters] from [tokenInfo], a token that is still locked and has no PIN
	 * stored for it, or one it refused, with the PIN the user enters through [TokenService.requestPin].
	 *
	 * When the token lists the certificate [parameters] name without a login and [config] refuses its key as
	 * expired, or lists two that the alias names, that error is returned and no PIN is asked for
	 * ([refusalBeforePin]). When the key found after the login belongs to another certificate than the one listed
	 * under the alias, it is refused then ([confirmedBy]).
	 *
	 * A token whose library the user registered as having its own PIN pad ([TokenService.hasOwnPinPad]) is
	 * opened with no PIN first, which it asks for on that pad. When it has no pad after all, that login
	 * ends before anything is sent to the token ([MissingTokenPinException]), and the PIN is asked for
	 * here, once. Where the user cancels the prompt, or nobody can answer it, as on a server, the
	 * error then says that the token needs its PIN.
	 *
	 * A signature cancelled by then, as while the token refused its stored PIN, ends cancelled instead of
	 * prompting, as it does instead of opening the token ([resolveKeyFromSlot]). The PIN of a token that does not
	 * answer, or whose library the JDK cannot load ([unusable]), is not asked for at all, as the token would not
	 * be logged in to with it.
	 *
	 * @return A [ResolvedKey] when a matching certificate and key are found, `null` when they are not, or
	 *   the error the token failed to open with.
	 */
	private suspend fun resolveFromLockedToken(
		tokenInfo: TokenInfo,
		parameters: SigningParameters,
		config: ResolvedConfig,
	): OperationResult<ResolvedKey?> {
		unusable(tokenInfo)?.let { return it.left() }
		val listed = listedWithoutLogin(tokenInfo, parameters)
		refusalBeforePin(listed, parameters, config)?.let { return it.left() }
		var missingPin: MissingTokenPinException? = null
		if (tokenService.hasOwnPinPad(tokenInfo)) {
			try {
				return tryResolveFromToken(tokenInfo, null, parameters, passwordIsStored = false)
					.flatMap { it?.confirmedBy(listed, tokenInfo, parameters) ?: null.right() }
			} catch (e: Exception) {
				missingPin = e.missingTokenPin() ?: throw e
			}
		}
		currentCoroutineContext().ensureActive()
		val pin = tokenService.requestPin(tokenInfo)
			?: return SigningError.pinEntryCancelled(tokenInfo.name, missingPin?.message, missingPin).left()
		return tryResolveFromToken(tokenInfo, pin, parameters, passwordIsStored = false)
			.flatMap { it?.confirmedBy(listed, tokenInfo, parameters) ?: null.right() }
	}

	/**
	 * The error that refuses the certificate [parameters] name for its dates, or its key as expired under [config],
	 * or the one that their alias names two certificates, or `null` when nothing refuses it or that certificate is
	 * not among those the token [listed] without a login. Certificate and key are judged again once the token is
	 * open, which is also when a warning about the key is given, and so is the alias, which is left to that when
	 * [parameters] say which slot is meant.
	 */
	@Suppress("ReturnCount")
	private fun refusalBeforePin(
		listed: List<CertificateEntry>,
		parameters: SigningParameters,
		config: ResolvedConfig,
	): OperationError? {
		val named = listed.chosenBy(parameters)
			.getOrElse { shared -> return shared.takeIf { parameters.certificateSlotId == null } }
			?: return null
		val holder = commonNameOf(named.subjectDN) ?: named.subjectDN
		certificateDateError(holder, named.validFrom, named.validTo, config.validation, Clock.System.now())
			?.let { return it }
		val keyAlgorithm = DssEncryptionAlgorithm.forName(named.keyAlgorithm, null) ?: return null
		val keySize = named.keySize ?: return null
		val requested = (parameters.encryptionAlgorithm ?: config.encryptionAlgorithm)?.toDss()
		val algorithm = requested?.takeIf { it.isEquivalent(keyAlgorithm) } ?: keyAlgorithm
		return expiredKeyError(algorithm, keySize, config, mutableListOf())
	}

	/**
	 * The PIN stored for [token] in the [CredentialStore], or null when none is. An empty one counts as
	 * none, as no token takes one.
	 */
	private fun readStoredPin(token: TokenInfo): Sensitive<String>? =
		credentialStore.getPassword(TOKEN_CREDENTIAL_SERVICE, token.id)?.takeIf { it.value.isNotEmpty() }
	
	/**
	 * Resolve a signing key for [parameters] from [tokenInfo], opening the PKCS#11 slot that
	 * actually holds the selected certificate's private key.
	 *
	 * A card can present more than one token-present slot, yet discovery collapses it to a
	 * single [TokenInfo] pinned to the first slot seen.  Signing must therefore target the
	 * slot of the *chosen* certificate, resolved in two steps:
	 *
	 * 1. The token's pinned slot is tried first, overridden by
	 *    [SigningParameters.certificateSlotId] when the UI supplied it from the selected
	 *    certificate — so the common path needs no extra probe.
	 * 2. Only when that misses (the alias is absent from the pinned slot) *and* the caller
	 *    gave an alias without a slot — e.g. the CLI `--alias` path — the no-login listing of
	 *    every slot that holds this token locates the alias's real slot and resolution is
	 *    retried there.
	 *
	 * Slot overriding applies to PKCS#11 tokens only; other token types resolve unchanged.
	 *
	 * An alias that names two certificates, in the slot opened or in that listing, is refused.
	 *
	 * @param passwordIsStored Whether [password] was read from the [CredentialStore] rather than
	 *   entered by the user; see [resolveKeyFromSlot].
	 * @return A [ResolvedKey] when a matching certificate and key are found, `null` when they are
	 *   not, or the error the token failed to open with, at the alias's own slot when it was tried.
	 */
	private suspend fun tryResolveFromToken(
		tokenInfo: TokenInfo,
		password: Sensitive<String>?,
		parameters: SigningParameters,
		passwordIsStored: Boolean,
	): OperationResult<ResolvedKey?> {
		val primaryToken = parameters.certificateSlotId
			?.takeIf { tokenInfo.type == TokenType.PKCS11 }
			?.let { tokenInfo.copy(pkcs11SlotId = it) }
			?: tokenInfo
		val primary = resolveKeyFromSlot(primaryToken, password, parameters, passwordIsStored)
		if (primary.getOrNull() != null || primary.leftOrNull()?.isAliasNotUnique() == true) return primary
		
		if (tokenInfo.type != TokenType.PKCS11 ||
			parameters.certificateSlotId != null ||
			parameters.certificateAlias == null
		) {
			return primary
		}
		
		val aliasSlot = tokenService.listCertificatesNoLogin(tokenInfo).getOrNull().orEmpty()
			.chosenBy(parameters)
			.getOrElse { return it.left() }
			?.pkcs11SlotId
		if (aliasSlot == null || aliasSlot == tokenInfo.pkcs11SlotId) return primary
		
		return resolveKeyFromSlot(tokenInfo.copy(pkcs11SlotId = aliasSlot), password, parameters, passwordIsStored)
	}
	
	/** Whether this is the error that an alias names more than one certificate ([SigningError.aliasNotUnique]). */
	private fun OperationError.isAliasNotUnique(): Boolean =
		((this as? SigningError)?.text as? LocalizableText.Keyed)?.key == MessageKey.SIGNING_ALIAS_NOT_UNIQUE

	/**
	 * Resolve a signing key for [tokenInfo] at whatever slot it is pinned to, matching [parameters].
	 *
	 * The token is opened by [openAndSelectKey], and a [password] read from the [CredentialStore]
	 * is submitted through [loginWithStoredPin], so a slot that has refused it is not sent it again
	 * and no key is returned instead. A session the [sessionCache] keeps unlocked for the token is
	 * not tried here: [resolvePrivateKey] tries it first ([keptSessionKey]), before it reads a stored
	 * PIN or asks for one.
	 *
	 * Every login of a signature to a token goes through here, and none is started once it was cancelled, on
	 * the token's own PIN pad least of all: the signature ends cancelled instead.
	 *
	 * The key is matched to [SigningParameters.certificateFingerprint], or without one to
	 * [SigningParameters.certificateAlias], by [selectSigningKeyByAlias]. The alias embeds the serial
	 * number, so a slot holding several certificates with the same subject (e.g. a renewed certificate
	 * beside its expired predecessor) still signs with the chosen one.  When the requested certificate is
	 * absent from the slot opened, the method closes the transient token and returns `null`, so
	 * [tryResolveFromToken] can retry on the certificate's real slot.
	 *
	 * @param passwordIsStored Whether [password] was read from the [CredentialStore] rather than
	 *   entered by the user.
	 * @return A [ResolvedKey] when a matching certificate and key are present, `null` when they are
	 *   not or the slot refused a stored [password], or the error the token failed to open with.
	 */
	private suspend fun resolveKeyFromSlot(
		tokenInfo: TokenInfo,
		password: Sensitive<String>?,
		parameters: SigningParameters,
		passwordIsStored: Boolean,
	): OperationResult<ResolvedKey?> {
		currentCoroutineContext().ensureActive()
		return if (passwordIsStored && password != null) {
			loginWithStoredPin(tokenInfo, password) { openAndSelectKey(tokenInfo, password, parameters) }
				?: null.right()
		} else {
			openAndSelectKey(tokenInfo, password, parameters)
		}
	}

	/**
	 * The key [parameters] asks for from the session the [sessionCache] keeps unlocked for the
	 * PKCS#11 token [tokenInfo], borrowed from the cache ([Pkcs11SessionCache.borrow]) and named by
	 * the returned [ResolvedKey], so that the signature hands it back; or null, with nothing left
	 * borrowed, when [tokenInfo] is not a PKCS#11 token, no session is kept for it, or the session
	 * holds no such key; or the error that the alias in [parameters] names several of its keys, with
	 * nothing left borrowed either.
	 *
	 * A session has the keys of the slot [tokenInfo] is pinned to. When [parameters] name another slot, the
	 * certificate chosen there is not looked for in it, as another one could have its alias here.
	 *
	 * The token's lock ([Pkcs11TokenLocks]) is taken before the cache is asked, so that a signature waits for an
	 * unlock under way and then uses its session, and the [ResolvedKey] keeps it until it is given back.
	 */
	private suspend fun keptSessionKey(
		tokenInfo: TokenInfo,
		parameters: SigningParameters,
	): OperationResult<ResolvedKey?> {
		if (tokenInfo.type != TokenType.PKCS11) return null.right()
		val slotId = parameters.certificateSlotId ?: tokenInfo.pkcs11SlotId
		if (tokenInfo.pkcs11SlotId != null && slotId != tokenInfo.pkcs11SlotId) return null.right()
		val tokenLease = tokenLocks.acquire(tokenInfo.id)
		var resolved: ResolvedKey? = null
		try {
			val unlocked = sessionCache.borrow(tokenInfo.id) ?: return null.right()
			val selected = runCatching { unlocked.keys.chosenBy(parameters, tokenInfo) }
				.onFailure { sessionCache.release(tokenInfo.id, unlocked.token) }
				.getOrThrow()
			val key = selected.getOrNull()
			if (key == null) {
				sessionCache.release(tokenInfo.id, unlocked.token)
				return selected.map { null }
			}
			resolved = ResolvedKey(
				key, unlocked.token, tokenInfo.type, borrowedFrom = tokenInfo.id, tokenLease = tokenLease,
			)
			return resolved.right()
		} finally {
			if (resolved == null) tokenLease.release()
		}
	}

	/** The one of these keys, all read from [tokenInfo], that [parameters] ask for ([selectSigningKeyByAlias]). */
	private fun List<DSSPrivateKeyEntry>.chosenBy(
		parameters: SigningParameters,
		tokenInfo: TokenInfo,
	): OperationResult<DSSPrivateKeyEntry?> =
		selectSigningKeyByAlias(this, parameters.certificateAlias, tokenInfo, parameters.certificateFingerprint)

	/**
	 * Open [tokenInfo] at the slot it is pinned to with [password] and pick the key [parameters]
	 * asks for.
	 *
	 * The token is opened **once** via [TokenService.openSigningToken] and its keys read **once** —
	 * both the certificate selection and the subsequent signature run off that single enumeration —
	 * and the result is marked transient (closed right after signing). The token is closed at once
	 * when it holds no matching key, or several that the alias names, or when reading its keys fails, as it
	 * does when the token refuses [password], or ends with a JVM [Error]. Each of these closes goes through
	 * [closeTransient], so that a PKCS#11 token's session kept in the [sessionCache] is dropped with it.
	 *
	 * When the token fails to close as well after its keys could not be read, that failure is added to
	 * the first as a suppressed exception. Thrown in its place, it would hide that the token refused
	 * [password], and [loginWithStoredPin] would submit a stored PIN again with the next signature.
	 *
	 * A PKCS#11 token is opened with its lock held ([Pkcs11TokenLocks]), as closing the connection logs the
	 * token out for every other one. The [ResolvedKey] keeps the lock until it is given back, and otherwise it
	 * is released here once the token has closed.
	 *
	 * @return A transient [ResolvedKey], `null` when the token holds no matching key, or the error
	 *   the token failed to open with, or that the alias names several of its keys.
	 */
	@Suppress("TooGenericExceptionCaught")
	private suspend fun openAndSelectKey(
		tokenInfo: TokenInfo,
		password: Sensitive<String>?,
		parameters: SigningParameters,
	): OperationResult<ResolvedKey?> {
		val pkcs11TokenId = tokenInfo.id.takeIf { tokenInfo.type == TokenType.PKCS11 }
		val tokenLease = pkcs11TokenId?.let { tokenLocks.acquire(it) }
		var resolved: ResolvedKey? = null
		try {
			val dssToken = tokenService.openSigningToken(tokenInfo, password).getOrElse { return it.left() }
				.getDssToken() as? AbstractSignatureTokenConnection ?: return null.right()
			val selected = try {
				dssToken.keys.chosenBy(parameters, tokenInfo)
			} catch (e: Throwable) {
				runCatching { closeTransient(dssToken, pkcs11TokenId) }.exceptionOrNull()?.let(e::addSuppressed)
				throw e
			}
			val key = selected.getOrNull()
			if (key == null) {
				closeTransient(dssToken, pkcs11TokenId)
				return selected.map { null }
			}
			resolved = ResolvedKey(
				key, dssToken, tokenInfo.type, openedOn = pkcs11TokenId, tokenLease = tokenLease,
			)
			return resolved.right()
		} finally {
			if (resolved == null) tokenLease?.release()
		}
	}

	/**
	 * Close [connection], a connection opened for one signature alone, and drop the session the
	 * [sessionCache] keeps unlocked for [pkcs11TokenId], the PKCS#11 token it was opened on, if any.
	 *
	 * Closing any connection to a PKCS#11 token logs the token out for every session this process
	 * holds with it, the kept one included, as when a session that held no key for the chosen
	 * certificate gave way to a connection opened for it. Kept, that session would fail the next
	 * signature; dropped, the next signature asks for the token's PIN again. It is dropped even when
	 * the connection fails to close, and even when the calling coroutine is cancelled.
	 */
	private suspend fun closeTransient(connection: AbstractSignatureTokenConnection, pkcs11TokenId: String?) {
		try {
			connection.close()
		} finally {
			pkcs11TokenId?.let { sessionCache.invalidate(it) }
		}
	}
	
	/**
	 * Give back what [resolved] holds, on the first call for it only: a borrowed session to the [sessionCache],
	 * and otherwise the connection opened for the signature, which is closed ([closeTransient]). The lock of its
	 * PKCS#11 token is released after that, even when the connection fails to close, and both happen even when
	 * the calling coroutine is cancelled.
	 *
	 * Signing calls it as soon as the key has signed, and once more as it ends, for a signature that ended before.
	 */
	private suspend fun giveBack(resolved: ResolvedKey) {
		if (resolved.givenBack) return
		resolved.givenBack = true
		try {
			val borrowedFrom = resolved.borrowedFrom
			if (borrowedFrom == null) {
				closeTransient(resolved.token, resolved.openedOn)
			} else {
				sessionCache.release(borrowedFrom, resolved.token)
			}
		} finally {
			resolved.tokenLease?.release()
		}
	}

	/**
	 * Build the transient [TokenInfo] for the PKCS#12 keystore at [file].
	 *
	 * Shared by [resolveKeyFromKeystore] (signing) and [keystoreCertificates] (the listing behind
	 * [loadCertificatesFromFile] and [listCertificatesFromKeystore]) so both derive the *same*
	 * [TokenInfo.id] — and therefore the same deterministic `<CN>-<serial>@<id>` alias (see
	 * `pkcs11CertAlias`). This agreement is load-bearing: it is what lets a certificate listed for
	 * the signing dialog be handed straight back as [SigningParameters.certificateAlias], with the
	 * file as [SigningParameters.keystoreFile], and resolve to the same key when signing.
	 */
	private fun keystoreTokenInfo(file: File): TokenInfo = TokenInfo(
		id = "keystore-${file.name}",
		name = file.name,
		type = TokenType.FILE,
		path = file.absolutePath,
		requiresPin = true,
	)

	/**
	 * Resolve a signing key directly from the PKCS#12 keystore at [SigningParameters.keystoreFile],
	 * bypassing token discovery (which only surfaces PKCS#11 and OS-store tokens).
	 *
	 * The keystore password is taken from [SigningParameters.keystorePassword] when supplied;
	 * otherwise an attempt is made with an empty password and, only if that fails because the keystore
	 * is protected, the user is prompted with hidden input via [TokenService.requestPassword], unless the
	 * signature was cancelled meanwhile, which ends it cancelled.
	 * [SigningParameters.certificateAlias] selects the certificate within the keystore, and may be left
	 * out only for a keystore that holds a single key: of several, none is guessed at, and signing is
	 * refused, as it is when the alias names two of them. The keystore [TokenInfo] is built by
	 * [keystoreTokenInfo], shared with [keystoreCertificates] so the alias a client selects from the
	 * listing matches here.
	 *
	 * The keystore is closed right after signing. When it holds no key for that certificate, or several,
	 * or reading its keys fails or ends with a JVM [Error], it is closed at once, as [openAndSelectKey]
	 * closes a token; when that fails as well, its failure is added to the first as a suppressed one.
	 */
	@Suppress("TooGenericExceptionCaught")
	private suspend fun resolveKeyFromKeystore(
		parameters: SigningParameters,
	): OperationResult<ResolvedKey> {
		val file = File(parameters.keystoreFile!!)
		if (!file.exists()) return SigningError.fileNotFound(file.path).left()
		val fileToken = keystoreTokenInfo(file)

		val provided = parameters.keystorePassword
		var password = provided ?: Sensitive("")
		var loaded = tokenService.loadCertificatesSilent(fileToken, password)
		if (loaded.isLeft() && provided == null) {
			currentCoroutineContext().ensureActive()
			password = tokenService.requestPassword(
				LocalizableText.of(MessageKey.SIGNING_KEYSTORE_PASSWORD_PROMPT, file.name),
				LocalizableText.of(MessageKey.SIGNING_KEYSTORE_PASSWORD_PROMPT_TITLE),
			) ?: return SigningError.passwordEntryCancelled().left()
			loaded = tokenService.loadCertificatesSilent(fileToken, password)
		}
		val certs = loaded.getOrElse { return it.left() }
		
		val selected = if (parameters.certificateAlias != null) {
			certs.chosenBy(parameters).getOrElse { return it.left() }
				?: return SigningError.noCertificateFoundForAlias(parameters.certificateAlias).left()
		} else {
			when (certs.size) {
				0 -> return SigningError.noCertificateFound().left()
				1 -> certs.single()
				else -> return SigningError.keystoreCertificateRequired().left()
			}
		}
		
		val dssToken = tokenService.getSigningToken(selected, password).getOrElse { return it.left() }
			.getDssToken() as? AbstractSignatureTokenConnection
			?: return SigningError.createSigningTokenFailed().left()
		val chosen = try {
			selectSigningKeyByAlias(dssToken.keys, selected.alias, fileToken, selected.fingerprint)
		} catch (e: Throwable) {
			runCatching { closeTransient(dssToken, pkcs11TokenId = null) }.exceptionOrNull()?.let(e::addSuppressed)
			throw e
		}
		val key = chosen.getOrNull()
		if (key == null) {
			closeTransient(dssToken, pkcs11TokenId = null)
			return (chosen.leftOrNull() ?: SigningError.noCertificateFound()).left()
		}
		return ResolvedKey(key, dssToken, TokenType.FILE).right()
	}
	
	/**
	 * Holds the resolved private key entry, its DSS token connection, and the source [TokenType], until the
	 * signature gives them back ([giveBack]).
	 *
	 * @property borrowedFrom The id of the token whose unlocked session [Pkcs11SessionCache] lent
	 *   [token], or null when [token] is transient. A borrowed session is handed back to the cache
	 *   after signing and **not** closed (the cache closes it once it goes unused, on card removal or
	 *   at shutdown), unless it failed to sign, when [signWith] closes it and drops it from the
	 *   cache; a transient token is closed right after signing.
	 * @property openedOn The id of the PKCS#11 token a transient [token] was opened on, whose session
	 *   kept in the [Pkcs11SessionCache] is dropped when [token] closes ([closeTransient]), or null
	 *   for a borrowed session and a token of another type.
	 * @property tokenLease The lock of the PKCS#11 token that [token] uses, or null for a token of another
	 *   type.
	 */
	private class ResolvedKey(
		val privateKey: DSSPrivateKeyEntry,
		val token: AbstractSignatureTokenConnection,
		val tokenType: TokenType,
		val borrowedFrom: String? = null,
		val openedOn: String? = null,
		val tokenLease: Pkcs11TokenLocks.Lease? = null,
	) {

		/** Whether [giveBack] has been called for this key. */
		var givenBack = false
	}
	
	/**
	 * A token slot that a stored PIN is submitted to.
	 *
	 * PIN retries are counted per slot, and a card that presents several slots may protect each
	 * with a PIN of its own, so a slot refusing the stored PIN says nothing about the others.
	 *
	 * @property tokenId The token's [TokenInfo.id], which is also the stored PIN's account.
	 * @property slotId The PKCS#11 slot, or null when the token is not pinned to one.
	 */
	private data class StoredPinSlot(val tokenId: String, val slotId: Long?)

	private companion object {
		val logger = KotlinLogging.logger {}

		const val TOKEN_CREDENTIAL_SERVICE = "omnisign-token"

		/**
		 * Reservation for a B-B signature, which carries no timestamp token.
		 */
		const val BARE_SIGNATURE_CONTENT_SIZE = 13_312

		/**
		 * Reservation for every level that carries a signature timestamp (B-T and above).
		 * Below [DssServiceFactory.PDFA_MAX_STRING_LENGTH]; see [contentSizeForLevel] for why it does not grow
		 * with the level.
		 */
		const val TIMESTAMPED_CONTENT_SIZE = 30_720

		/**
		 * The encryption algorithms DSS signs with under JCE names only the BouncyCastle provider
		 * offers, such as `SHA256withRSAandMGF1` and `SHA256withPLAIN-ECDSA`.
		 */
		val BOUNCY_CASTLE_ALGORITHMS = setOf(EncryptionAlgorithm.RSA_SSA_PSS, EncryptionAlgorithm.PLAIN_ECDSA)

		/**
		 * The token types whose keys only their own provider can sign with: SunPKCS11 for a PKCS#11
		 * token, which offers RSASSA-PSS and plain ECDSA under other names than DSS asks for, and
		 * SunMSCAPI for the Windows Certificate Store, whose keys BouncyCastle cannot use.
		 */
		val PROVIDER_BOUND_TOKENS = setOf(TokenType.PKCS11, TokenType.WINDOWS_MY)

		/**
		 * Warning categories suppressed for a signature that reached the level asked for;
		 * [SHORTFALL_SUPPRESSED_CATEGORIES] are those for one that did not.
		 *
		 * [DssWarningSanitizer.WarningCategory.REVOCATION_NOT_FOUND] is suppressed because the PAdES
		 * extension process embeds revocation data independently of the certificate verifier's
		 * pre-extension check, which runs before anything has been embedded: on a signing operation
		 * that reaches B-LT or B-LTA the warning describes a gap the very next step closes.
		 *
		 * Suppressing it is only defensible because [SigningResult.signatureLevel] is read back out of
		 * the signed bytes with [readCreatedSignature] rather than echoed from the request. Should that
		 * step *not* have closed the gap, the signature comes back as B-T, and the warning is kept then: it
		 * is the reason, and names the certificates concerned.
		 *
		 * This holds only while *signing*. Augmenting an already-signed document has no later step to
		 * close the gap, which is why the archiving path keeps the category — see
		 * [DssServiceFactory.buildExtendCertificateVerifier] and
		 * [DssWarningSanitizer.WarningCategory.blocksLongTermMaterial].
		 *
		 * [DssWarningSanitizer.WarningCategory.FRESH_REVOCATION_MISSING] is suppressed because it is
		 * unavoidable here: it reports revocation data that does not postdate the signature, and no
		 * revocation data in existence can postdate a signature that is only being made now. The
		 * signer has nothing to act on. Validation reports it instead, where it carries real
		 * information — that nothing covering the signature could be obtained *since*, either.
		 *
		 * [DssWarningSanitizer.WarningCategory.CERTIFICATE_PARSE_ERROR] is suppressed because DSS
		 * raises it while parsing non-standard extensions (typically a Subject Alternative Name
		 * `otherName`) on the EU LOTL / trusted-list certificates it consults to establish trust —
		 * third-party material the signer neither owns nor can act on. DSS skips the offending
		 * entry and continues, so the signature is unaffected and the warning carries no actionable
		 * information for the signer.
		 */
		val SIGNING_SUPPRESSED_CATEGORIES = setOf(
			DssWarningSanitizer.WarningCategory.REVOCATION_NOT_FOUND,
			DssWarningSanitizer.WarningCategory.FRESH_REVOCATION_MISSING,
			DssWarningSanitizer.WarningCategory.CERTIFICATE_PARSE_ERROR,
		)

		/**
		 * Warning categories suppressed for a signature below the level asked for, or of an unknown level:
		 * [SIGNING_SUPPRESSED_CATEGORIES] without the revocation data that could not be retrieved.
		 */
		val SHORTFALL_SUPPRESSED_CATEGORIES =
			SIGNING_SUPPRESSED_CATEGORIES - DssWarningSanitizer.WarningCategory.REVOCATION_NOT_FOUND
	}
	
	/**
	 * Map a list of [CertificateEntry] to [AvailableCertificateInfo] for the given token.
	 */
	private fun List<CertificateEntry>.toAvailableCertificateInfoList(
		token: TokenInfo,
	): List<AvailableCertificateInfo> = map { cert ->
		AvailableCertificateInfo(
			alias = cert.alias,
			subjectDN = cert.subjectDN,
			issuerDN = cert.issuerDN,
			validFrom = cert.validFrom,
			validTo = cert.validTo,
			tokenType = token.type.name,
			tokenName = token.name,
			keyUsages = cert.keyUsages,
			isQualified = cert.isQualified,
			isQscd = cert.isQscd,
			pkcs11SlotId = cert.pkcs11SlotId,
			otherAliases = cert.otherAliases,
			fingerprint = cert.fingerprint,
		)
	}
	
	/**
	 * Build [PAdESSignatureParameters] that sign with [signatureAlgorithm] at [dssLevel], with the
	 * key in [privateKey] and the reason, location and contact in [parameters]. The timestamps they
	 * request digest with [timestampHashAlgorithm], or with DSS's default when it is `null` and no
	 * timestamp server is set.
	 *
	 * The signing certificate is set before the algorithms: setting it resets the encryption
	 * algorithm to the one the certificate's key implies, which would undo a choice such as RSA-PSS
	 * on an RSA key.
	 */
	private fun buildSignatureParameters(
		privateKey: DSSPrivateKeyEntry,
		signatureAlgorithm: SignatureAlgorithm,
		dssLevel: DssSignatureLevel,
		parameters: SigningParameters,
		timestampHashAlgorithm: HashAlgorithm?,
	): PAdESSignatureParameters = PAdESSignatureParameters().apply {
		setSignatureLevel(dssLevel)
		signaturePackaging = SignaturePackaging.ENVELOPED
		setSigningCertificate(privateKey.certificate)
		setEncryptionAlgorithm(signatureAlgorithm.encryptionAlgorithm)
		setDigestAlgorithm(signatureAlgorithm.digestAlgorithm)
		certificateChain = privateKey.certificateChain.toMutableList()
		contentSize = contentSizeForLevel(dssLevel)
		dssServiceFactory.applyTimestampContentSize(this)
		timestampHashAlgorithm?.let { dssServiceFactory.applyTimestampHashAlgorithm(this, it) }

		parameters.reason?.let { reason = it }
		parameters.location?.let { location = it }
		parameters.contactInfo?.let { contactInfo = it }
	}

	/**
	 * The signature algorithm the key in [privateKey] signs with: the encryption algorithm
	 * [requested] names, or the one the key implies when it names none, paired with [hash]; for an
	 * EdDSA key, the algorithm of its curve, which [edDsaAlgorithm] picks.
	 *
	 * Fails with [SigningError.SigningFailed] when the key is of a type OmniSign cannot sign with,
	 * such as the key-agreement types X25519 and X448. Fails with [SigningError.InvalidParameters]
	 * when [requested] does not fit the key, as [fitsKey] judges it; when [hash] does not pair with
	 * the algorithm; and when the algorithm is one of [BOUNCY_CASTLE_ALGORITHMS] and the key is on
	 * one of the [PROVIDER_BOUND_TOKENS]. Fails with [ConfigurationError.InvalidConfiguration] when
	 * [config] disables the algorithm, which [signDocument] could check before the key was known
	 * only when one was named. For an EdDSA key, also fails as [edDsaAlgorithm] does.
	 */
	@Suppress("ReturnCount")
	private fun signatureAlgorithmFor(
		privateKey: DSSPrivateKeyEntry,
		requested: EncryptionAlgorithm?,
		hash: HashAlgorithm,
		tokenType: TokenType,
		config: ResolvedConfig,
		warnings: MutableList<LocalizableText>,
	): OperationResult<SignatureAlgorithm> {
		val publicKey = privateKey.certificate.publicKey
		val keyAlgorithm: DssEncryptionAlgorithm? = DssEncryptionAlgorithm.forName(publicKey.algorithm, null)
		val keyEncryption = keyAlgorithm?.toDomainOrNull()
			?: return SigningError.signingFailed(
				details = "OmniSign cannot sign with a key of type ${keyAlgorithm?.getName() ?: publicKey.algorithm}",
			).left()
		if (requested != null && !fitsKey(requested, keyEncryption)) {
			return SigningError.encryptionDoesNotFitKey(encryption = requested.name, keyAlgorithm = keyEncryption.name).left()
		}
		val encryption = requested ?: keyEncryption
		disabledEncryptionError(encryption, config)?.let { return it.left() }
		if (encryption in BOUNCY_CASTLE_ALGORITHMS && tokenType in PROVIDER_BOUND_TOKENS) {
			return SigningError.encryptionNotSupportedByToken(
				encryption = encryption.name,
				details = "DSS signs ${encryption.name} under a JCE name only the BouncyCastle provider offers, " +
						"and a ${tokenType.name} key can be used only through its own provider",
			).left()
		}
		if (encryption == EncryptionAlgorithm.EDDSA) return edDsaAlgorithm(publicKey, hash, config, warnings)
		return SignatureAlgorithm.getAlgorithm(encryption.toDss(), DigestAlgorithm.forName(hash.dssName))?.right()
			?: SigningError.hashEncryptionIncompatible(
				hash = hash.name,
				encryption = encryption.name,
				compatibleHashes = encryption.compatibleHashAlgorithms.joinToString { it.name },
			).left()
	}

	/**
	 * Whether [requested] can sign with a key whose own algorithm is [keyEncryption]: it has to be of
	 * the key's family, as RSA-PSS is for an RSA key while ECDSA is not. A key whose certificate
	 * marks it for RSASSA-PSS fits RSA-PSS alone, as RFC 4055 allows such a key no other signature.
	 */
	private fun fitsKey(requested: EncryptionAlgorithm, keyEncryption: EncryptionAlgorithm): Boolean =
		requested.toDss().isEquivalent(keyEncryption.toDss()) &&
				(keyEncryption != EncryptionAlgorithm.RSA_SSA_PSS || requested == EncryptionAlgorithm.RSA_SSA_PSS)

	/**
	 * The EdDSA signature algorithm of the curve [publicKey] lies on: Ed25519, which hashes with
	 * SHA-512, or Ed448, which hashes with SHAKE256.
	 *
	 * Fails as [disabledHashError] and [expiredHashError] do when [config] disables the curve's hash
	 * or its date has passed under a FAIL level, with details that say the key fixes the hash, and
	 * adds a warning to [warnings] when its date has passed under a WARN level. A curve hash that is
	 * the configured [hash] is not checked again, as [signDocument] checked it before the key was
	 * known. SHAKE256 is no [HashAlgorithm], so nothing disables or dates it.
	 */
	private fun edDsaAlgorithm(
		publicKey: PublicKey,
		hash: HashAlgorithm,
		config: ResolvedConfig,
		warnings: MutableList<LocalizableText>,
	): OperationResult<SignatureAlgorithm> {
		val curve = SubjectPublicKeyInfo.getInstance(publicKey.encoded).algorithm.algorithm.id
		val algorithm = SignatureAlgorithm.forOID(curve)
		val curveHash = HashAlgorithm.entries.firstOrNull { DigestAlgorithm.forName(it.dssName) == algorithm.digestAlgorithm }
		if (curveHash == null || curveHash == hash) return algorithm.right()
		val fixedHash = "An ${algorithm.jceId} key signs with ${curveHash.name}, whatever hash algorithm is chosen"
		disabledHashError(curveHash, config, details = "$fixedHash. Enable ${curveHash.name}, or sign with another key.")
			?.let { return it.left() }
		expiredHashError(
			curveHash,
			config,
			warnings,
			remedy = "$fixedHash. Sign with another key, or lower the algorithm expiration level to WARN to override.",
		)?.let { return it.left() }
		return algorithm.right()
	}

	/**
	 * The error that refuses [hash] when [config] disables it, with [details] when given, or `null`
	 * when [config] does not disable it.
	 */
	private fun disabledHashError(
		hash: HashAlgorithm,
		config: ResolvedConfig,
		details: String? = null,
	): ConfigurationError.InvalidConfiguration? =
		if (hash in config.disabledHashAlgorithms) {
			ConfigurationError.hashDisabled(hash.name, details)
		} else {
			null
		}

	/** The error that refuses [encryption] when [config] disables it, or `null` when it does not. */
	private fun disabledEncryptionError(
		encryption: EncryptionAlgorithm,
		config: ResolvedConfig,
	): ConfigurationError.InvalidConfiguration? =
		if (encryption in config.disabledEncryptionAlgorithms) {
			ConfigurationError.encryptionDisabled(encryption.name)
		} else {
			null
		}

	/**
	 * Check [hash] against the expiration dates of [config]'s validation policy, as of today: the
	 * error that refuses it once its date has passed under a FAIL level, with [remedy] as its
	 * details, or `null`, after adding a warning to [warnings] when its date has passed under a WARN
	 * level.
	 */
	private fun expiredHashError(
		hash: HashAlgorithm,
		config: ResolvedConfig,
		warnings: MutableList<LocalizableText>,
		remedy: String = "Change the hash algorithm, or lower the algorithm expiration level to WARN to override.",
	): SigningError.ExpiredAlgorithm? {
		val constraints = config.validation.algorithmConstraints
		return when (algorithmExpirationChecker.check(hash, constraints)) {
			AlgorithmStatus.EXPIRED_FAIL -> SigningError.expiredAlgorithm(
				algorithm = hash.name,
				expirationDate = algorithmExpirationChecker.effectiveExpirationDate(hash, constraints).toString(),
				details = remedy,
			)

			AlgorithmStatus.EXPIRED_WARN -> {
				warnings += algorithmExpirationChecker.warningMessage(hash, constraints)
				null
			}

			AlgorithmStatus.VALID, AlgorithmStatus.EXPIRED_SILENT -> null
		}
	}

	/**
	 * Check a key of [keySize] bits that signs with [algorithm] against the expiration dates of [config]'s
	 * validation policy ([SigningKeyExpirationChecker]): the error that refuses it once its date has
	 * passed under a FAIL level, or `null`, after adding a warning to [warnings] when its date has passed
	 * under a WARN level.
	 */
	private fun expiredKeyError(
		algorithm: DssEncryptionAlgorithm,
		keySize: Int,
		config: ResolvedConfig,
		warnings: MutableList<LocalizableText>,
	): SigningError.ExpiredKey? {
		val expired = signingKeyExpirationChecker.expiredKey(algorithm, keySize, config.validation.algorithmConstraints)
			?: return null
		val error = SigningError.expiredKey(
			keyType = algorithm.getName(),
			keySize = keySize,
			expirationDate = expired.date.toString(),
			details = "Sign with a certificate whose key is larger or of another type, or lower the algorithm " +
				"expiration level to WARN to override.",
		)
		if (expired.refused) return error
		warnings += error.text
		return null
	}

	/**
	 * The refusal to sign under a chain that [revocation] shows a certificate of revoked or
	 * suspended: [SigningError.CertificateRevoked], naming the certificate by its common name, with
	 * its subject, serial number and issuer and the revocation's date and reason as the details,
	 * where the names are written with [shownInReport].
	 */
	private fun certificateRevokedError(revocation: RevocationToken<*>): SigningError.CertificateRevoked {
		val certificate = revocation.relatedCertificate.certificate
		return SigningError.certificateRevoked(
			certificate = extractSubjectCN(certificate.subjectX500Principal),
			details = "Subject: ${shownInReport(certificate.subjectX500Principal.name)}; " +
					"serial number: ${certificate.serialNumber}; " +
					"issuer: ${shownInReport(certificate.issuerX500Principal.name)}; " +
					"revoked on: ${revocation.revocationDate?.toKotlinInstant() ?: "unknown"}; " +
					"reason: ${revocation.reason?.shortName ?: "unspecified"}",
		)
	}

	/**
	 * Returns the `/Contents` reservation in bytes for [level] — the space set aside in the PDF for
	 * the CMS signature before that signature exists.
	 *
	 * A reservation is unavoidable: `/ByteRange` must state exact byte offsets before the document
	 * can be digested, so the size of `/Contents` is fixed before the CMS that fills it has been
	 * produced, and it cannot be shrunk afterwards without moving every following byte and
	 * invalidating the digest just signed. DSS passes the value straight to PDFBox as
	 * `setPreferredSignatureSize`; neither grows it, so a CMS that does not fit fails the save.
	 * The reservation must therefore over-estimate, and the unused tail stays as zero padding.
	 *
	 * **The reservation does not scale with the signature level above B-T.** Only three things ever
	 * occupy `/Contents`: the signing certificate chain, the signature value, and at most one
	 * signature timestamp token. Per ETSI EN 319 142-1 the B-LT validation data goes into the
	 * document-level `/DSS` dictionary, and the B-LTA archive timestamp is a separate signature
	 * dictionary with its own reservation — neither passes through here. Measured payloads: 6,441
	 * bytes for a single self-signed RSA-3072 certificate, 6,965 for a two-certificate RSA-2048
	 * chain, and 8,442 for a real qualified signature (PostSignum chain, RSA-4096, SHA-512,
	 * qualified TSA) of which the timestamp token alone is 5,052.
	 *
	 * The upper bound is a conformance constraint, not a capacity one. PDF/A-1, -2 and -3 inherit
	 * ISO 32000-1 Annex C Table C.1, which caps a string object at [DssServiceFactory.PDFA_MAX_STRING_LENGTH] bytes
	 * (ISO 19005-3 clause 6.1.13, test 3; clause 6.1.12 test 2 for PDF/A-1). Because PDF/A measures
	 * the declared string length rather than its meaningful content, an over-large reservation
	 * alone makes a signed PDF/A document non-conformant even though the signature itself is
	 * unaffected. Any value between the real payload and that cap is equally correct, so
	 * [TIMESTAMPED_CONTENT_SIZE] sits near the top of the window rather than the bottom: an
	 * over-large reservation costs only file bytes, whereas one that is too small fails the save
	 * outright, and does so only for the users whose certificate chain or TSA happens to be larger
	 * than the ones measured here. It leaves roughly 2x headroom over a pessimistic 16 KB estimate
	 * for a three-certificate qualified chain. PDF 2.0 dropped Annex C, so PDF/A-4 has no such
	 * limit — this ceiling exists for PDF/A-1/2/3 inputs.
	 *
	 * @param level The PAdES level being produced.
	 * @return Bytes to reserve, always at most [DssServiceFactory.PDFA_MAX_STRING_LENGTH].
	 */
	private fun contentSizeForLevel(level: DssSignatureLevel): Int = when (level) {
		DssSignatureLevel.PAdES_BASELINE_B -> BARE_SIGNATURE_CONTENT_SIZE
		else -> TIMESTAMPED_CONTENT_SIZE
	}
	
	/**
	 * An identifier for a signature that [readCreatedSignature] could not read back out of the
	 * signed document, made of the document's base name and the time; unlike the identifier DSS
	 * gives a signature, no validation report lists it.
	 */
	private fun fallbackSignatureId(documentName: String): String {
		val baseName = documentName.substringBeforeLast('.').ifEmpty { documentName }
		return "sig-$baseName-${Clock.System.now().toEpochMilliseconds()}"
	}
	
	/**
	 * Build a mapping from DSS certificate identifier (`C-XXXX`) to human-readable
	 * subject name for every certificate in the signing chain.
	 *
	 * The resulting map is passed to [DssWarningSanitizer.sanitize] so that warnings
	 * referencing these IDs can display a friendly name in the UI.
	 */
	private fun buildCertIdNames(privateKey: DSSPrivateKeyEntry): Map<String, String> =
		privateKey.certificateChain
			.associate { it.dssIdAsString to extractSubjectCN(it.certificate.subjectX500Principal) }
}
