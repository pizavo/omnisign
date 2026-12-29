package cz.pizavo.omnisign.data.repository

import arrow.core.left
import arrow.core.right
import cz.pizavo.omnisign.ades.policy.DefaultPolicyDates
import cz.pizavo.omnisign.data.service.Pkcs11SessionCache
import cz.pizavo.omnisign.data.service.Pkcs11TokenLocks
import cz.pizavo.omnisign.domain.model.config.AlgorithmConstraintsConfig
import cz.pizavo.omnisign.domain.model.config.ResolvedConfig
import cz.pizavo.omnisign.domain.model.config.ValidationConfig
import cz.pizavo.omnisign.domain.model.config.enums.AlgorithmConstraintLevel
import cz.pizavo.omnisign.domain.model.config.enums.AlgorithmConstraintLevel.FAIL
import cz.pizavo.omnisign.domain.model.config.enums.AlgorithmConstraintLevel.IGNORE
import cz.pizavo.omnisign.domain.model.config.enums.AlgorithmConstraintLevel.INFORM
import cz.pizavo.omnisign.domain.model.config.enums.EncryptionAlgorithm
import cz.pizavo.omnisign.domain.model.config.enums.SignatureLevel
import cz.pizavo.omnisign.domain.model.config.enums.TokenType
import cz.pizavo.omnisign.domain.model.error.OperationError
import cz.pizavo.omnisign.domain.model.error.SigningError
import cz.pizavo.omnisign.domain.model.parameters.SigningParameters
import cz.pizavo.omnisign.domain.model.result.SigningResult
import cz.pizavo.omnisign.domain.model.text.LocalizableText
import cz.pizavo.omnisign.domain.model.text.MessageKey
import cz.pizavo.omnisign.domain.repository.TrustStore
import cz.pizavo.omnisign.domain.service.AlgorithmExpirationChecker
import cz.pizavo.omnisign.domain.service.CertificateEntry
import cz.pizavo.omnisign.domain.service.TimestampHashAlgorithmGuard
import cz.pizavo.omnisign.domain.service.TokenInfo
import cz.pizavo.omnisign.domain.service.TokenService
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.types.shouldBeInstanceOf
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.TimeZone
import kotlinx.datetime.atStartOfDayIn
import kotlinx.datetime.plus
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Instant

/**
 * Verifies that [DssSigningRepository] judges the type and size of the signing key by the expiration dates
 * validation judges the signature by: a key past its date signs with a warning under a WARN level, and is
 * refused under a FAIL level before it signs, before a timestamp is requested, and before the PIN of a token
 * that lists its certificates without one.
 */
class DssSigningRepositoryExpiredKeyTest : FunSpec({

	val scene = autoClose(LoopbackSigning(tempdir()))
	val signer = scene.signer("Signer", keySize = 2048)
	val expiryDay = DefaultPolicyDates().expiryOf2048Bits()
	val expiry = expiryDay.atStartOfDayIn(TimeZone.UTC)
	val lastMoment = expiry - 1.milliseconds

	lateinit var trustStore: TrustStore
	beforeSpec { trustStore = scene.trusting(scene.signerCa, scene.timestampCa) }

	/** The message about a key of [size] bits that signs with [algorithm] and expired on [date]. */
	fun expired(algorithm: String, size: Int, date: String) =
		LocalizableText.of(MessageKey.SIGNING_KEY_EXPIRED, algorithm, size.toString(), date)

	/** Check that this error refuses a key of [size] bits that signs with [algorithm] and expired on [date]. */
	fun OperationError.shouldBeExpiredKey(algorithm: String, size: Int, date: String) {
		shouldBeInstanceOf<SigningError.ExpiredKey>().text shouldBe expired(algorithm, size, date)
	}

	/** The warnings of this result that a key has expired. */
	fun SigningResult.keyWarnings(): List<LocalizableText> = annotatedWarnings.map { it.summary }
		.filter { (it as? LocalizableText.Keyed)?.key == MessageKey.SIGNING_KEY_EXPIRED }

	/**
	 * A configuration with [level] for every expired algorithm and the expiration dates in [overrides], that
	 * signs with [encryption] when one is given.
	 */
	fun configured(
		level: AlgorithmConstraintLevel?,
		vararg overrides: Pair<String, String>,
		encryption: EncryptionAlgorithm? = null,
	): ResolvedConfig =
		ResolvedConfig.resolve(
			scene.global(
				validation = ValidationConfig(
					algorithmConstraints = AlgorithmConstraintsConfig(
						expirationLevel = level,
						expirationLevelAfterUpdate = level,
						expirationDateOverrides = mapOf(*overrides),
					),
				),
			).copy(defaultEncryptionAlgorithm = encryption),
			null, null,
		).getOrNull().shouldNotBeNull()

	test("by default a 2048-bit RSA key signs without a word until the policy's date and with a warning from then on") {
		/** The warnings about the key of a signature made at [now]. */
		suspend fun warningsAt(now: Instant): List<LocalizableText> =
			scene.signing(signer, trustStore, now)
				.signDocument(scene.parameters(signer, SignatureLevel.PADES_BASELINE_B))
				.shouldBeRight().keyWarnings()

		warningsAt(lastMoment) shouldBe emptyList()
		warningsAt(expiry) shouldBe listOf(expired("RSA", 2048, "$expiryDay"))
	}

	test("under a FAIL level the key is refused from the first moment of its date, before a timestamp is requested") {
		val parameters = scene.parameters(signer, SignatureLevel.PADES_BASELINE_T, config = configured(FAIL))
		scene.signing(signer, trustStore, lastMoment).signDocument(parameters).shouldBeRight()
		val requested = scene.tsa.requestedDigests.size

		val error = scene.signing(signer, trustStore, expiry).signDocument(parameters).shouldBeLeft()

		error shouldBe SigningError.ExpiredKey(
			expired("RSA", 2048, "$expiryDay"),
			"Sign with a certificate whose key is larger or of another type.",
		)
		error.message shouldContain "RSA with 2048 bits, expired on $expiryDay"
		scene.tsa.requestedDigests shouldHaveSize requested
	}

	test("a level below WARN signs with an expired key and says nothing, as validation does") {
		listOf(INFORM, IGNORE).forEach { level ->
			withClue(level) {
				scene.signing(signer, trustStore, expiry)
					.signDocument(scene.parameters(signer, SignatureLevel.PADES_BASELINE_B, config = configured(level)))
					.shouldBeRight().keyWarnings() shouldBe emptyList()
			}
		}
	}

	test("the user's date for the size of the key takes the place of the policy's") {
		val dayAfter = expiryDay.plus(1, DateTimeUnit.DAY)

		scene.signing(signer, trustStore, expiry).signDocument(
			scene.parameters(
				signer, SignatureLevel.PADES_BASELINE_B, config = configured(FAIL, "RSA:1900" to "$dayAfter"),
			),
		).shouldBeRight().keyWarnings() shouldBe emptyList()
	}

	test("a key is judged under the algorithm it signs with, which for an RSA key may be RSA-PSS") {
		val config = configured(FAIL, "RSASSA-PSS:1900" to "2026-07-01")
		val now = Instant.parse("2026-07-01T00:00:00Z")
		val parameters = scene.parameters(signer, SignatureLevel.PADES_BASELINE_B, config = config)

		scene.signing(signer, trustStore, now).signDocument(parameters).shouldBeRight()
		scene.signing(signer, trustStore, now)
			.signDocument(parameters.copy(encryptionAlgorithm = EncryptionAlgorithm.RSA_SSA_PSS)).shouldBeLeft()
			.message shouldContain "RSASSA-PSS with 2048 bits, expired on 2026-07-01"
	}

	val card = TokenInfo(
		id = "pkcs11-CARD", name = "Card", type = TokenType.PKCS11,
		path = "/lib/opensc.so", requiresPin = true, pkcs11SlotId = 0L,
	)

	/** A certificate on [card] as it is listed without a login, with a key of [size] bits of the type [algorithm]. */
	fun listed(algorithm: String?, size: Int?) = CertificateEntry(
		alias = "User-7@pkcs11-CARD", subjectDN = "CN=User", issuerDN = "CN=CA", serialNumber = "7",
		validFrom = Instant.parse("2024-01-01T00:00:00Z"), validTo = Instant.parse("2030-01-01T00:00:00Z"),
		keyUsages = listOf("nonRepudiation"), tokenInfo = card, pkcs11SlotId = 0L,
		keyAlgorithm = algorithm, keySize = size,
	)

	/** A card without a stored PIN that lists [certificates] without a login, and whose PIN prompt is closed. */
	fun lockedCard(ownPinPad: Boolean, vararg certificates: CertificateEntry) = mockk<TokenService>().also {
		coEvery { it.discoverTokens() } returns listOf(card).right()
		coEvery { it.probeTokenPresent(any()) } returns true
		coEvery { it.hasOwnPinPad(any()) } returns ownPinPad
		coEvery { it.listCertificatesNoLogin(any()) } returns certificates.toList().right()
		coEvery { it.openSigningToken(any(), null) } returns SigningError.createSigningTokenFailed().left()
		coEvery { it.requestPin(any()) } returns null
	}

	/** What signing with the certificate on [tokens] ends with at [now] when [encryption] is chosen. */
	suspend fun signOn(
		tokens: TokenService,
		now: Instant = expiry,
		encryption: EncryptionAlgorithm? = null,
		config: ResolvedConfig = configured(FAIL),
		fingerprint: String? = null,
	) = DssSigningRepository(
		tokens, scene.configRepository(), mockk(relaxed = true) { coEvery { getPassword(any(), any()) } returns null },
		scene.factory, AlgorithmExpirationChecker(), DssWarningSanitizer(), TspErrorDetector(),
		trustStore, DocumentInputErrorDetector(), Pkcs11SessionCache(), SignatureSpaceErrorDetector(), DssLogCapture(),
		TimestampHashAlgorithmGuard(AlgorithmExpirationChecker()), Pkcs11TokenLocks(), signingKeyCheckerAt(now),
	).signDocument(
		SigningParameters(
			inputBytes = scene.plainPdf(), inputName = "contract.pdf", certificateAlias = "User-7@pkcs11-CARD",
			certificateFingerprint = fingerprint, certificateSlotId = 0L, encryptionAlgorithm = encryption,
			resolvedConfig = config,
		),
	)

	listOf(false, true).forEach { ownPinPad ->
		val pad = if (ownPinPad) "a token with its own PIN pad" else "a token"
		test("the key of a certificate $pad lists without a login is refused before the PIN is asked for") {
			val tokens = lockedCard(ownPinPad, listed("RSA", 2048))

			signOn(tokens).shouldBeLeft().shouldBeExpiredKey("RSA", 2048, "$expiryDay")

			coVerify(exactly = 0) { tokens.requestPin(any()) }
			coVerify(exactly = 0) { tokens.openSigningToken(any(), any()) }
		}
	}

	test("before the PIN too, a key is judged under the algorithm chosen for it, or else under its own") {
		val config = configured(FAIL, "RSASSA-PSS:1900" to "2026-07-01")
		val now = Instant.parse("2026-07-01T00:00:00Z")

		signOn(lockedCard(false, listed("RSA", 2048)), now, EncryptionAlgorithm.RSA_SSA_PSS, config).shouldBeLeft()
			.shouldBeExpiredKey("RSASSA-PSS", 2048, "2026-07-01")
		signOn(lockedCard(false, listed("RSA", 2048)), now, config = config).shouldBeLeft() shouldBe
			SigningError.pinEntryCancelled(card.name)
		signOn(lockedCard(false, listed("EC", 224)), now, EncryptionAlgorithm.RSA_SSA_PSS, config).shouldBeLeft()
			.shouldBeExpiredKey("ECDSA", 224, "2021-10-01")
	}

	test("before the PIN too, the algorithm of the configuration counts when the request names none, and only then") {
		val configured = configured(
			FAIL, "RSASSA-PSS:1900" to "2026-07-01", encryption = EncryptionAlgorithm.RSA_SSA_PSS,
		)
		val now = Instant.parse("2026-07-01T00:00:00Z")

		signOn(lockedCard(false, listed("RSA", 2048)), now, config = configured).shouldBeLeft()
			.shouldBeExpiredKey("RSASSA-PSS", 2048, "2026-07-01")
		signOn(lockedCard(false, listed("RSA", 2048)), now, EncryptionAlgorithm.RSA, configured).shouldBeLeft() shouldBe
			SigningError.pinEntryCancelled(card.name)
	}

	listOf(
		"has not expired" to listOf(listed("RSA", 3072)),
		"is of an unknown type" to listOf(listed(null, 2048)),
		"is of an unknown size" to listOf(listed("RSA", null)),
		"is not on the list" to listOf(listed("RSA", 2048).copy(alias = "Other-8@pkcs11-CARD")),
	).forEach { (key, certificates) ->
		test("the PIN is asked for when the key $key") {
			val tokens = lockedCard(false, *certificates.toTypedArray())

			signOn(tokens).shouldBeLeft() shouldBe SigningError.pinEntryCancelled(card.name)

			coVerify(exactly = 1) { tokens.requestPin(card) }
		}
	}

	test("before the PIN too, the key of the certificate chosen by its fingerprint is the one judged") {
		val tokens = lockedCard(
			false, listed("RSA", 3072).copy(fingerprint = "aa"), listed("RSA", 2048).copy(fingerprint = "bb"),
		)

		signOn(tokens, fingerprint = "bb").shouldBeLeft().shouldBeExpiredKey("RSA", 2048, "$expiryDay")
		coVerify(exactly = 0) { tokens.requestPin(any()) }

		for (fingerprint in listOf("aa", "cc")) {
			signOn(tokens, fingerprint = fingerprint).shouldBeLeft() shouldBe SigningError.pinEntryCancelled(card.name)
		}
	}

	test("under a WARN level the PIN is asked for with an expired key too") {
		val tokens = lockedCard(false, listed("RSA", 2048))

		signOn(tokens, config = configured(AlgorithmConstraintLevel.WARN)).shouldBeLeft() shouldBe
			SigningError.pinEntryCancelled(card.name)
	}
})
