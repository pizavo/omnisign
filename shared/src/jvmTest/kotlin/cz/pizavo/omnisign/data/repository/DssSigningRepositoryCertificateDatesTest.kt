package cz.pizavo.omnisign.data.repository

import arrow.core.left
import arrow.core.right
import cz.pizavo.omnisign.data.service.DssTokenService
import cz.pizavo.omnisign.data.service.Pkcs11Discoverer
import cz.pizavo.omnisign.data.service.Pkcs11SessionCache
import cz.pizavo.omnisign.data.service.Pkcs11TokenLocks
import cz.pizavo.omnisign.data.util.toKotlinInstant
import cz.pizavo.omnisign.domain.model.config.ResolvedConfig
import cz.pizavo.omnisign.domain.model.config.ValidationConfig
import cz.pizavo.omnisign.domain.model.config.enums.SignatureLevel
import cz.pizavo.omnisign.domain.model.config.enums.TokenType
import cz.pizavo.omnisign.domain.model.error.SigningError
import cz.pizavo.omnisign.domain.model.parameters.SigningParameters
import cz.pizavo.omnisign.domain.model.value.DateFormat
import cz.pizavo.omnisign.domain.model.value.InstantFormatter
import cz.pizavo.omnisign.domain.model.value.sensitive
import cz.pizavo.omnisign.domain.repository.TrustStore
import cz.pizavo.omnisign.domain.service.AlgorithmExpirationChecker
import cz.pizavo.omnisign.domain.service.CertificateEntry
import cz.pizavo.omnisign.domain.service.TimestampHashAlgorithmGuard
import cz.pizavo.omnisign.domain.service.TokenInfo
import cz.pizavo.omnisign.domain.service.TokenService
import cz.pizavo.omnisign.e2e.TestPki
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.datetime.TimeZone
import java.io.File
import java.util.Date
import kotlin.time.Clock
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

/**
 * Verifies that a certificate that has expired or is not valid yet is refused with an error that names it and the date,
 * before the PIN where the token lists it, and that the setting that allows expired certificates goes on working.
 */
class DssSigningRepositoryCertificateDatesTest : FunSpec({

	val directory = tempdir()
	val scene = autoClose(LoopbackSigning(directory))
	lateinit var trustStore: TrustStore

	beforeSpec { trustStore = scene.trusting(scene.signerCa) }

	/** This time as an error shows it. */
	fun Instant.shown() =
		InstantFormatter.formatDateTime(this, TimeZone.currentSystemDefault(), DateFormat.ISO_8601)

	/** A configuration that signs at [level] and lets an expired certificate sign when [allowed]. */
	fun configured(allowed: Boolean?, level: SignatureLevel = SignatureLevel.PADES_BASELINE_B): ResolvedConfig =
		ResolvedConfig.resolve(
			scene.global(level, ValidationConfig(allowExpiredCertificate = allowed)), null, null,
		).getOrNull().shouldNotBeNull()

	val expired = scene.signer("Expired Signer", keySize = 2048, validForDays = -1)
	val tomorrow = Date(System.currentTimeMillis() + 86_400_000L)
	val future = scene.unpublishedAuthority.let { TestPki(it.certificate, it.privateKey) }
		.issueLeaf("Future Signer", tomorrow, Date(tomorrow.time + 86_400_000L), keySize = 2048)

	val hasExpired =
		SigningError.certificateExpired("Expired Signer", expired.certificate.notAfter.toKotlinInstant().shown())
	val isTooEarly =
		SigningError.certificateNotYetValid("Future Signer", future.certificate.notBefore.toKotlinInstant().shown())

	test("an expired certificate is refused with the date it expired on, before a timestamp is requested") {
		val requested = scene.tsa.requestedDigests.size

		listOf(null, false).forEach { allowed ->
			val parameters = scene.parameters(
				expired, SignatureLevel.PADES_BASELINE_T, config = configured(allowed, SignatureLevel.PADES_BASELINE_T),
			)
			scene.signing(expired, trustStore).signDocument(parameters).shouldBeLeft() shouldBe hasExpired
		}
		scene.tsa.requestedDigests shouldHaveSize requested
	}

	test("a configuration that allows expired certificates still signs with one") {
		scene.signing(expired, trustStore)
			.signDocument(scene.parameters(expired, SignatureLevel.PADES_BASELINE_B, config = configured(true)))
			.shouldBeRight()
	}

	test("a certificate that is not valid yet is refused with its date, whatever the configuration allows") {
		listOf(null, false, true).forEach { allowed ->
			scene.signing(future, trustStore)
				.signDocument(scene.parameters(future, SignatureLevel.PADES_BASELINE_B, config = configured(allowed)))
				.shouldBeLeft() shouldBe isTooEarly
		}
	}

	test("a certificate is valid from its first moment to its last") {
		val from = Instant.parse("2026-01-01T00:00:00Z")
		val to = Instant.parse("2027-01-01T00:00:00Z")

		/** The error for that certificate at [now]. */
		fun errorAt(now: Instant, allowed: Boolean? = null) =
			certificateDateError("Signer", from, to, ValidationConfig(allowExpiredCertificate = allowed), now)

		errorAt(from).shouldBeNull()
		errorAt(to).shouldBeNull()
		errorAt(from - 1.seconds) shouldBe SigningError.certificateNotYetValid("Signer", from.shown())
		errorAt(from - 1.seconds, allowed = true) shouldBe SigningError.certificateNotYetValid("Signer", from.shown())
		errorAt(to + 1.seconds) shouldBe SigningError.certificateExpired("Signer", to.shown())
		errorAt(to + 1.seconds, allowed = false) shouldBe SigningError.certificateExpired("Signer", to.shown())
		errorAt(to + 1.seconds, allowed = true).shouldBeNull()
	}

	val card = TokenInfo(
		id = "pkcs11-CARD", name = "Card", type = TokenType.PKCS11,
		path = "/lib/opensc.so", requiresPin = true, pkcs11SlotId = 0L,
	)
	val now = Clock.System.now()

	/** A certificate on [card], valid [from] to [to], as it is listed without a login, of which no key is known. */
	fun listed(from: Instant, to: Instant) = CertificateEntry(
		alias = "User-7@pkcs11-CARD", subjectDN = "CN=User,O=Office", issuerDN = "CN=CA", serialNumber = "7",
		validFrom = from, validTo = to, keyUsages = listOf("nonRepudiation"), tokenInfo = card, pkcs11SlotId = 0L,
		keyAlgorithm = null, keySize = null,
	)

	/** A card that lists [certificate] without a login, and whose PIN prompt is closed. */
	fun lockedCard(ownPinPad: Boolean, certificate: CertificateEntry) = mockk<TokenService>().also {
		coEvery { it.discoverTokens() } returns listOf(card).right()
		coEvery { it.probeTokenPresent(any()) } returns true
		coEvery { it.hasOwnPinPad(any()) } returns ownPinPad
		coEvery { it.listCertificatesNoLogin(any()) } returns listOf(certificate).right()
		coEvery { it.openSigningToken(any(), null) } returns SigningError.createSigningTokenFailed().left()
		coEvery { it.requestPin(any()) } returns null
	}

	/** A repository that signs with the keys of [tokens]. */
	fun signingWith(tokens: TokenService) = DssSigningRepository(
		tokens, scene.configRepository(), mockk(relaxed = true) { coEvery { getPassword(any(), any()) } returns null },
		scene.factory, AlgorithmExpirationChecker(), DssWarningSanitizer(), TspErrorDetector(),
		trustStore, DocumentInputErrorDetector(), Pkcs11SessionCache(), SignatureSpaceErrorDetector(), DssLogCapture(),
		TimestampHashAlgorithmGuard(AlgorithmExpirationChecker()), Pkcs11TokenLocks(),
		signingKeyCheckerAt(Instant.parse("2026-06-01T00:00:00Z")),
	)

	test("the certificate of a keystore file is judged alike") {
		val file = File(directory, "expired-keystore.p12").apply { writeBytes(expired.p12) }
		val parameters = scene.parameters(expired, SignatureLevel.PADES_BASELINE_B, config = configured(null)).copy(
			certificateAlias = null, keystoreFile = file.path, keystorePassword = "test1234".sensitive(),
		)
		val discoverer = mockk<Pkcs11Discoverer>()
		every { discoverer.discoveryRunning } returns MutableStateFlow(false)
		every { discoverer.getCachedTokens() } returns emptyList()
		val repository = signingWith(DssTokenService(mockk(), pkcs11Discoverer = discoverer))

		repository.signDocument(parameters).shouldBeLeft() shouldBe hasExpired
		repository.signDocument(parameters.copy(resolvedConfig = configured(true))).shouldBeRight()
	}

	/** What signing with the certificate on [tokens] ends with when an expired one may sign if [allowed]. */
	suspend fun signOn(tokens: TokenService, allowed: Boolean?) = signingWith(tokens).signDocument(
		SigningParameters(
			inputBytes = scene.plainPdf(), inputName = "contract.pdf", certificateAlias = "User-7@pkcs11-CARD",
			certificateSlotId = 0L, resolvedConfig = configured(allowed),
		),
	).shouldBeLeft()

	listOf(false, true).forEach { ownPinPad ->
		val pad = if (ownPinPad) "a token with its own PIN pad" else "a token"
		test("a certificate $pad lists without a login is judged before the PIN is asked for") {
			val from = now - 20.days

			val late = lockedCard(ownPinPad, listed(from, now - 1.days))
			signOn(late, allowed = null) shouldBe SigningError.certificateExpired("User", (now - 1.days).shown())
			val early = lockedCard(ownPinPad, listed(now + 1.days, now + 2.days))
			signOn(early, allowed = true) shouldBe SigningError.certificateNotYetValid("User", (now + 1.days).shown())

			listOf(late, early).forEach { tokens ->
				coVerify(exactly = 0) { tokens.requestPin(any()) }
				coVerify(exactly = 0) { tokens.openSigningToken(any(), any()) }
			}
		}
	}

	test("the PIN is asked for with a certificate that is valid, or has expired and may sign") {
		listOf(
			lockedCard(false, listed(now - 1.days, now + 1.days)) to null,
			lockedCard(false, listed(now - 2.days, now - 1.days)) to true,
		).forEach { (tokens, allowed) ->
			withClue("allowed: $allowed") {
				signOn(tokens, allowed) shouldBe SigningError.pinEntryCancelled(card.name)
				coVerify(exactly = 1) { tokens.requestPin(card) }
			}
		}
	}
})
