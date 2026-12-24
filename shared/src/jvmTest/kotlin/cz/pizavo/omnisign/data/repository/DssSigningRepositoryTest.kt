package cz.pizavo.omnisign.data.repository

import arrow.core.left
import arrow.core.right
import cz.pizavo.omnisign.data.service.Pkcs11SessionCache
import cz.pizavo.omnisign.data.service.Pkcs11TokenLocks
import cz.pizavo.omnisign.data.trust.FileTrustStore
import cz.pizavo.omnisign.domain.model.config.AppConfig
import cz.pizavo.omnisign.domain.model.config.GlobalConfig
import cz.pizavo.omnisign.domain.model.config.enums.EncryptionAlgorithm
import cz.pizavo.omnisign.domain.model.config.enums.HashAlgorithm
import cz.pizavo.omnisign.domain.model.config.enums.SignatureLevel
import cz.pizavo.omnisign.domain.model.config.enums.TokenType
import cz.pizavo.omnisign.domain.model.config.service.TimestampServerConfig
import cz.pizavo.omnisign.domain.model.error.SigningError
import cz.pizavo.omnisign.domain.model.parameters.SigningParameters
import cz.pizavo.omnisign.domain.model.result.OperationResult
import cz.pizavo.omnisign.domain.model.result.SigningResult
import cz.pizavo.omnisign.domain.model.text.LocalizableText
import cz.pizavo.omnisign.domain.model.text.MessageKey
import cz.pizavo.omnisign.domain.model.value.sensitive
import cz.pizavo.omnisign.domain.repository.AvailableCertificateInfo
import cz.pizavo.omnisign.domain.repository.CertificateDiscoveryResult
import cz.pizavo.omnisign.domain.repository.ConfigRepository
import cz.pizavo.omnisign.domain.service.*
import eu.europa.esig.dss.pades.exception.ProtectedDocumentException
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.types.shouldBeInstanceOf
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import java.io.File
import java.net.URI
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant

/**
 * Verifies [DssSigningRepository] error handling and certificate aggregation
 * using Arrow [arrow.core.Either] matchers.
 */
class DssSigningRepositoryTest : FunSpec({
	
	val tmpDir = tempdir()
	
	val tokenService: TokenService = mockk()
	val configRepository: ConfigRepository = mockk()
	val credentialStore: CredentialStore = mockk()
	val dssServiceFactory: DssServiceFactory = mockk(relaxed = true)
	val sessionCache = Pkcs11SessionCache()
	val trustStore = FileTrustStore(tempdir().toPath())
	val logCapture = DssLogCapture()

	/** A repository over this spec's mocks that holds unlocked PKCS#11 sessions in [cache]. */
	fun repositoryWith(cache: Pkcs11SessionCache) = DssSigningRepository(
		tokenService, configRepository, credentialStore, dssServiceFactory,
		AlgorithmExpirationChecker(), DssWarningSanitizer(), TspErrorDetector(),
		trustStore, DocumentInputErrorDetector(), cache, SignatureSpaceErrorDetector(), logCapture,
		TimestampHashAlgorithmGuard(AlgorithmExpirationChecker()), Pkcs11TokenLocks(), signingKeyCheckerAt(),
	)

	val repository = repositoryWith(sessionCache)

	beforeTest {
		sessionCache.invalidateAll()
		coEvery { tokenService.hasOwnPinPad(any()) } returns false
		coEvery { tokenService.listCertificatesNoLogin(any()) } returns emptyList<CertificateEntry>().right()
	}
	
	fun defaultConfig() = AppConfig(
		global = GlobalConfig(
			defaultHashAlgorithm = HashAlgorithm.SHA256,
			defaultSignatureLevel = SignatureLevel.PADES_BASELINE_B
		)
	)
	
	fun tmpFile(name: String) = File(tmpDir, name).also { it.writeBytes("%PDF-1.7".encodeToByteArray()) }

	fun dssKey(subjectDN: String, issuerDN: String, serial: String): eu.europa.esig.dss.token.DSSPrivateKeyEntry {
		val mockX509 = mockk<java.security.cert.X509Certificate> {
			every { subjectX500Principal } returns javax.security.auth.x500.X500Principal(subjectDN)
			every { issuerX500Principal } returns javax.security.auth.x500.X500Principal(issuerDN)
			every { serialNumber } returns java.math.BigInteger(serial)
		}
		val mockCertToken = mockk<eu.europa.esig.dss.model.x509.CertificateToken> {
			every { certificate } returns mockX509
		}
		return mockk<eu.europa.esig.dss.token.DSSPrivateKeyEntry> {
			every { certificate } returns mockCertToken
			every { certificateChain } returns arrayOf(mockCertToken)
		}
	}

	fun signingTokenFor(vararg entries: CertificateEntry): SigningToken {
		val keyEntries = entries.map { dssKey(it.subjectDN, it.issuerDN, it.serialNumber) }
		val mockDssToken = mockk<eu.europa.esig.dss.token.AbstractSignatureTokenConnection>(relaxed = true) {
			every { keys } returns keyEntries
		}
		return mockk<SigningToken> { every { getDssToken() } returns mockDssToken }
	}

	/**
	 * Two PIN-protected PKCS#11 tokens of one middleware whose ids end in [prefix] and `-A` or
	 * `-B`, the first pinned to slot 1 and the second to slot 2.
	 */
	fun twoCards(prefix: String): Pair<TokenInfo, TokenInfo> {
		val first = TokenInfo(
			id = "pkcs11-$prefix-A", name = "Card A", type = TokenType.PKCS11,
			path = "/lib/middleware.so", requiresPin = true, pkcs11SlotId = 1L,
		)
		return first to first.copy(id = "pkcs11-$prefix-B", name = "Card B", pkcs11SlotId = 2L)
	}

	/** The certificate `CN=User` with serial number 7 that [card] holds in the slot it is pinned to. */
	fun userCertificateOf(card: TokenInfo) = CertificateEntry(
		alias = "User-7@${card.id}", subjectDN = "CN=User", issuerDN = "CN=CA",
		serialNumber = "7", validFrom = Instant.parse("2024-01-01T00:00:00Z"), validTo = Instant.parse("2026-01-01T00:00:00Z"),
		keyUsages = emptyList(), tokenInfo = card, pkcs11SlotId = card.pkcs11SlotId,
	)

	test("signDocument returns the error token discovery failed with, not that no certificate was found") {
		val discoveryFailure = SigningError.discoverTokensFailed(details = "PKCS#11 module could not be loaded")
		coEvery { configRepository.getCurrentConfig() } returns defaultConfig()
		coEvery { tokenService.discoverTokens() } returns discoveryFailure.left()

		val params = SigningParameters(
			inputBytes = tmpFile("input.pdf").readBytes(),
			inputName = "input.pdf",
			certificateAlias = "User-7@pkcs11-GONE",
			addTimestamp = false
		)

		repository.signDocument(params).shouldBeLeft() shouldBe discoveryFailure
	}
	
	test("signDocument returns TokenAccessError when no tokens are available") {
		coEvery { configRepository.getCurrentConfig() } returns defaultConfig()
		coEvery { tokenService.discoverTokens() } returns emptyList<TokenInfo>().right()
		
		val params = SigningParameters(
			inputBytes = tmpFile("input2.pdf").readBytes(),
			inputName = "input2.pdf",
			addTimestamp = false
		)
		
		repository.signDocument(params)
			.shouldBeLeft()
			.shouldBeInstanceOf<SigningError.TokenAccessError>()
			.text shouldBe LocalizableText.of(MessageKey.SIGNING_NO_CERT_FOUND)
	}
	
	test("signDocument returns TokenAccessError when requested alias is absent") {
		val tokenInfo = TokenInfo(id = "t1", name = "Test Token", type = TokenType.FILE, requiresPin = false)
		val certEntry = CertificateEntry(
			alias = "my-cert", subjectDN = "CN=Test", issuerDN = "CN=CA",
			serialNumber = "1", validFrom = Instant.parse("2024-01-01T00:00:00Z"), validTo = Instant.parse("2026-01-01T00:00:00Z"),
			keyUsages = emptyList(), tokenInfo = tokenInfo
		)

		coEvery { configRepository.getCurrentConfig() } returns defaultConfig()
		coEvery { tokenService.discoverTokens() } returns listOf(tokenInfo).right()
		coEvery { tokenService.probeTokenPresent(tokenInfo) } returns true
		coEvery { tokenService.openSigningToken(tokenInfo, null) } returns signingTokenFor(certEntry).right()

		val params = SigningParameters(
			inputBytes = tmpFile("input3.pdf").readBytes(),
			inputName = "input3.pdf",
			certificateAlias = "nonexistent-alias",
			addTimestamp = false
		)

		repository.signDocument(params)
			.shouldBeLeft()
			.shouldBeInstanceOf<SigningError.TokenAccessError>()
			.text shouldBe LocalizableText.of(MessageKey.SIGNING_NO_CERT_FOUND_FOR_ALIAS, "nonexistent-alias")
	}

	test("signDocument returns the error a signing token failed to open with, not that no certificate was found") {
		val tokenInfo = TokenInfo(id = "t1", name = "Test Token", type = TokenType.FILE, requiresPin = false)
		val certEntry = CertificateEntry(
			alias = "my-cert", subjectDN = "CN=Test", issuerDN = "CN=CA",
			serialNumber = "1", validFrom = Instant.parse("2024-01-01T00:00:00Z"), validTo = Instant.parse("2026-01-01T00:00:00Z"),
			keyUsages = emptyList(), tokenInfo = tokenInfo
		)

		coEvery { configRepository.getCurrentConfig() } returns defaultConfig()
		coEvery { tokenService.discoverTokens() } returns listOf(tokenInfo).right()
		coEvery { tokenService.probeTokenPresent(tokenInfo) } returns true
		coEvery { tokenService.openSigningToken(tokenInfo, null) } returns SigningError.TokenAccessError(
			text = LocalizableText.Literal("PIN incorrect")
		).left()

		val params = SigningParameters(
			inputBytes = tmpFile("input4.pdf").readBytes(),
			inputName = "input4.pdf",
			addTimestamp = false
		)

		repository.signDocument(params)
			.shouldBeLeft()
			.shouldBeInstanceOf<SigningError.TokenAccessError>()
			.text shouldBe LocalizableText.Literal("PIN incorrect")
	}
	
	test("signDocument returns the error a token failed to open with once the user entered its PIN") {
		val tokenInfo = TokenInfo(id = "pin-file", name = "PIN Token", type = TokenType.FILE, requiresPin = true)
		val refusal = SigningError.createSigningTokenFailed(details = "keystore password was incorrect")

		coEvery { configRepository.getCurrentConfig() } returns defaultConfig()
		coEvery { tokenService.discoverTokens() } returns listOf(tokenInfo).right()
		coEvery { tokenService.probeTokenPresent(tokenInfo) } returns true
		coEvery { credentialStore.getPassword(any(), "pin-file") } returns null
		coEvery { tokenService.requestPin(tokenInfo) } returns "1234".sensitive()
		coEvery { tokenService.openSigningToken(tokenInfo, "1234".sensitive()) } returns refusal.left()

		val params = SigningParameters(
			inputBytes = tmpFile("input-pin.pdf").readBytes(),
			inputName = "input-pin.pdf",
			addTimestamp = false
		)

		repository.signDocument(params).shouldBeLeft() shouldBe refusal
	}

	test("signDocument reports a cancelled PIN prompt, not that the selected certificate does not exist") {
		val (card, _) = twoCards("CANCEL")
		val certificate = userCertificateOf(card)

		coEvery { configRepository.getCurrentConfig() } returns defaultConfig()
		coEvery { tokenService.discoverTokens() } returns listOf(card).right()
		coEvery { tokenService.probeTokenPresent(card) } returns true
		coEvery { credentialStore.getPassword(any(), card.id) } returns null
		coEvery { tokenService.requestPin(card) } returns null

		val params = SigningParameters(
			inputBytes = tmpFile("cancelled-pin.pdf").readBytes(),
			inputName = "cancelled-pin.pdf",
			certificateAlias = certificate.alias,
			certificateSlotId = card.pkcs11SlotId,
			addTimestamp = false,
		)

		repository.signDocument(params).shouldBeLeft() shouldBe SigningError.pinEntryCancelled(card.name)
		io.mockk.coVerify(exactly = 0) { tokenService.openSigningToken(card, any()) }
	}

	test("signDocument passes over a token whose PIN prompt was cancelled and takes the key on the next token") {
		val (cardA, cardB) = twoCards("SKIP")
		val tokenOfB = signingTokenFor(userCertificateOf(cardB))

		coEvery { configRepository.getCurrentConfig() } returns defaultConfig()
		coEvery { tokenService.discoverTokens() } returns listOf(cardA, cardB).right()
		coEvery { tokenService.probeTokenPresent(cardA) } returns true
		coEvery { tokenService.probeTokenPresent(cardB) } returns true
		coEvery { credentialStore.getPassword(any(), cardA.id) } returns null
		coEvery { credentialStore.getPassword(any(), cardB.id) } returns null
		coEvery { tokenService.requestPin(cardA) } returns null
		coEvery { tokenService.requestPin(cardB) } returns "pin-b".sensitive()
		coEvery { tokenService.openSigningToken(cardB, "pin-b".sensitive()) } returns tokenOfB.right()

		val params = SigningParameters(
			inputBytes = tmpFile("skip-cancelled.pdf").readBytes(),
			inputName = "skip-cancelled.pdf",
			addTimestamp = false,
		)

		repository.signDocument(params).shouldBeLeft() shouldNotBe SigningError.pinEntryCancelled(cardA.name)
		io.mockk.coVerify(exactly = 1) { tokenService.openSigningToken(cardB, "pin-b".sensitive()) }
	}

	test("signDocument passes over a token that failed to open and takes the key on the next token") {
		val (cardA, cardB) = twoCards("NEXT")
		val refusal = SigningError.createSigningTokenFailed(details = "CKR_PIN_INCORRECT")
		val tokenOfB = signingTokenFor(userCertificateOf(cardB))
		val dssTokenOfB = tokenOfB.getDssToken() as eu.europa.esig.dss.token.AbstractSignatureTokenConnection

		coEvery { configRepository.getCurrentConfig() } returns defaultConfig()
		coEvery { tokenService.discoverTokens() } returns listOf(cardA, cardB).right()
		coEvery { tokenService.probeTokenPresent(cardA) } returns true
		coEvery { tokenService.probeTokenPresent(cardB) } returns true
		coEvery { credentialStore.getPassword(any(), cardA.id) } returns null
		coEvery { credentialStore.getPassword(any(), cardB.id) } returns null
		coEvery { tokenService.requestPin(cardA) } returns "pin-a".sensitive()
		coEvery { tokenService.requestPin(cardB) } returns "pin-b".sensitive()
		coEvery { tokenService.openSigningToken(cardA, "pin-a".sensitive()) } returns refusal.left()
		coEvery { tokenService.openSigningToken(cardB, "pin-b".sensitive()) } returns tokenOfB.right()

		val params = SigningParameters(
			inputBytes = tmpFile("next-card.pdf").readBytes(),
			inputName = "next-card.pdf",
			addTimestamp = false,
		)

		repository.signDocument(params).shouldBeLeft() shouldNotBe refusal
		io.mockk.verify { dssTokenOfB.close() }
	}

	test("signDocument reports that no certificate was found when every token opened without a key") {
		val emptyToken = TokenInfo(id = "empty-file", name = "Empty", type = TokenType.FILE, requiresPin = false)
		val foreignToken = TokenInfo(id = "foreign-file", name = "Foreign", type = TokenType.FILE, requiresPin = false)
		val emptySigningToken = signingTokenFor()
		val emptyDssToken = emptySigningToken.getDssToken() as eu.europa.esig.dss.token.AbstractSignatureTokenConnection

		coEvery { configRepository.getCurrentConfig() } returns defaultConfig()
		coEvery { tokenService.discoverTokens() } returns listOf(emptyToken, foreignToken).right()
		coEvery { tokenService.probeTokenPresent(emptyToken) } returns true
		coEvery { tokenService.probeTokenPresent(foreignToken) } returns true
		coEvery { tokenService.openSigningToken(emptyToken, null) } returns emptySigningToken.right()
		coEvery { tokenService.openSigningToken(foreignToken, null) } returns
			mockk<SigningToken> { every { getDssToken() } returns Any() }.right()

		val params = SigningParameters(
			inputBytes = tmpFile("no-key.pdf").readBytes(),
			inputName = "no-key.pdf",
			addTimestamp = false,
		)

		repository.signDocument(params).shouldBeLeft() shouldBe SigningError.noCertificateFound()
		io.mockk.verify { emptyDssToken.close() }
	}

	test("listAvailableCertificates aggregates from multiple tokens") {
		val tokenInfo1 = TokenInfo(id = "t1", name = "Token 1", type = TokenType.FILE, requiresPin = false)
		val tokenInfo2 = TokenInfo(id = "t2", name = "Token 2", type = TokenType.WINDOWS_MY, requiresPin = false)
		val cert1 = CertificateEntry(
			alias = "cert-a", subjectDN = "CN=A", issuerDN = "CN=CA",
			serialNumber = "1", validFrom = Instant.parse("2024-01-01T00:00:00Z"), validTo = Instant.parse("2026-01-01T00:00:00Z"),
			keyUsages = emptyList(), tokenInfo = tokenInfo1
		)
		val cert2 = CertificateEntry(
			alias = "cert-b", subjectDN = "CN=B", issuerDN = "CN=CA",
			serialNumber = "2", validFrom = Instant.parse("2024-01-01T00:00:00Z"), validTo = Instant.parse("2026-01-01T00:00:00Z"),
			keyUsages = emptyList(), tokenInfo = tokenInfo2
		)

		coEvery { tokenService.discoverTokens() } returns listOf(tokenInfo1, tokenInfo2).right()
		coEvery { tokenService.probeTokenPresent(tokenInfo1) } returns true
		coEvery { tokenService.probeTokenPresent(tokenInfo2) } returns true
		coEvery { tokenService.loadCertificatesSilent(tokenInfo1, null) } returns listOf(cert1).right()
		coEvery { tokenService.loadCertificatesSilent(tokenInfo2, null) } returns listOf(cert2).right()

		val result = repository.listAvailableCertificates().shouldBeRight()
		result.certificates.shouldHaveSize(2)
		result.certificates.map { it.alias } shouldBe listOf("cert-a", "cert-b")
		result.tokenWarnings.shouldBeEmpty()
	}

	test("listAvailableCertificates silently skips tokens that are not physically present") {
		val tokenInfo1 = TokenInfo(id = "t1", name = "Token 1", type = TokenType.FILE, requiresPin = false)
		val tokenInfo2 = TokenInfo(id = "t2", name = "Token 2", type = TokenType.PKCS11, path = "/lib/fake.so", requiresPin = false)
		val cert1 = CertificateEntry(
			alias = "cert-a", subjectDN = "CN=A", issuerDN = "CN=CA",
			serialNumber = "1", validFrom = Instant.parse("2024-01-01T00:00:00Z"), validTo = Instant.parse("2026-01-01T00:00:00Z"),
			keyUsages = emptyList(), tokenInfo = tokenInfo1
		)

		coEvery { tokenService.discoverTokens() } returns listOf(tokenInfo1, tokenInfo2).right()
		coEvery { tokenService.probeTokenPresent(tokenInfo1) } returns true
		coEvery { tokenService.probeTokenPresent(tokenInfo2) } returns false
		coEvery { tokenService.loadCertificatesSilent(tokenInfo1, null) } returns listOf(cert1).right()

		val result = repository.listAvailableCertificates().shouldBeRight()
		result.certificates.shouldHaveSize(1)
		result.certificates.first().alias shouldBe "cert-a"
		result.tokenWarnings.shouldBeEmpty()
	}

	test("listAvailableCertificates returns warning for tokens that fail to load") {
		val tokenInfo1 = TokenInfo(id = "t1", name = "Token 1", type = TokenType.FILE, requiresPin = false)
		val tokenInfo2 = TokenInfo(id = "t2", name = "Token 2", type = TokenType.FILE, requiresPin = false)
		val cert1 = CertificateEntry(
			alias = "cert-a", subjectDN = "CN=A", issuerDN = "CN=CA",
			serialNumber = "1", validFrom = Instant.parse("2024-01-01T00:00:00Z"), validTo = Instant.parse("2026-01-01T00:00:00Z"),
			keyUsages = emptyList(), tokenInfo = tokenInfo1
		)

		coEvery { tokenService.discoverTokens() } returns listOf(tokenInfo1, tokenInfo2).right()
		coEvery { tokenService.probeTokenPresent(tokenInfo1) } returns true
		coEvery { tokenService.probeTokenPresent(tokenInfo2) } returns true
		coEvery { tokenService.loadCertificatesSilent(tokenInfo1, null) } returns listOf(cert1).right()
		coEvery { tokenService.loadCertificatesSilent(tokenInfo2, null) } returns SigningError.TokenAccessError(
			text = LocalizableText.Literal("Access denied")
		).left()

		val result = repository.listAvailableCertificates().shouldBeRight()
		result.certificates.shouldHaveSize(1)
		result.certificates.first().alias shouldBe "cert-a"
		result.tokenWarnings.shouldHaveSize(1)
		result.tokenWarnings.first().tokenId shouldBe "t2"
		result.tokenWarnings.first().message.english() shouldBe "Access denied"
	}
	
	test("listAvailableCertificates returns TokenAccessError when discovery fails") {
		coEvery { tokenService.discoverTokens() } returns SigningError.TokenAccessError(
			text = LocalizableText.Literal("No tokens")
		).left()
		
		repository.listAvailableCertificates()
			.shouldBeLeft()
			.shouldBeInstanceOf<SigningError.TokenAccessError>()
	}
	
	test("signDocument returns TimestampError when the level carries a timestamp but no TSA is configured") {
		val tokenInfo = TokenInfo(id = "t1", name = "Test Token", type = TokenType.FILE, requiresPin = false)
		val certEntry = CertificateEntry(
			alias = "my-cert", subjectDN = "CN=Test", issuerDN = "CN=CA",
			serialNumber = "1", validFrom = Instant.parse("2024-01-01T00:00:00Z"), validTo = Instant.parse("2026-01-01T00:00:00Z"),
			keyUsages = emptyList(), tokenInfo = tokenInfo
		)

		coEvery { configRepository.getCurrentConfig() } returns defaultConfig()
		coEvery { tokenService.discoverTokens() } returns listOf(tokenInfo).right()
		coEvery { tokenService.probeTokenPresent(tokenInfo) } returns true
		coEvery { tokenService.loadCertificatesSilent(tokenInfo, "".sensitive()) } returns listOf(certEntry).right()

		val params = SigningParameters(
			inputBytes = tmpFile("input5.pdf").readBytes(),
			inputName = "input5.pdf",
			signatureLevel = SignatureLevel.PADES_BASELINE_T,
			addTimestamp = true
		)

		val error = repository.signDocument(params)
			.shouldBeLeft()
			.shouldBeInstanceOf<SigningError.TimestampError>()
		error.text shouldBe LocalizableText.of(MessageKey.SIGNING_TSA_REQUIRED, "PADES_BASELINE_T")
		error.message shouldNotContain "omnisign"
	}

	test("signDocument asks for no TSA at PADES_BASELINE_B, even when addTimestamp is true") {
		coEvery { configRepository.getCurrentConfig() } returns defaultConfig()

		val params = SigningParameters(
			inputBytes = "not a PDF".encodeToByteArray(),
			inputName = "input5b.pdf",
			addTimestamp = true,
		)

		repository.signDocument(params)
			.shouldBeLeft()
			.shouldBeInstanceOf<SigningError.MalformedDocument>()
	}

	test("signDocument refuses to leave the timestamp out at a level that carries one, requested or configured") {
		val withTsa = defaultConfig().global.copy(
			timestampServer = TimestampServerConfig(url = "http://127.0.0.1:1/tsa"),
		)
		val notPdf = "not a PDF".encodeToByteArray()

		coEvery { configRepository.getCurrentConfig() } returns AppConfig(global = withTsa)
		val requested = repository.signDocument(
			SigningParameters(
				inputBytes = notPdf,
				inputName = "requested.pdf",
				signatureLevel = SignatureLevel.PADES_BASELINE_LTA,
				addTimestamp = false,
			)
		).shouldBeLeft().shouldBeInstanceOf<SigningError.InvalidParameters>()
		requested.text shouldBe LocalizableText.of(MessageKey.SIGNING_LEVEL_NEEDS_TIMESTAMP, "PADES_BASELINE_LTA")
		requested.message shouldBe "A signature at level PADES_BASELINE_LTA carries an RFC 3161 timestamp, so it " +
			"cannot be made without one. Sign at level PADES_BASELINE_B to leave the timestamp out."

		coEvery { configRepository.getCurrentConfig() } returns AppConfig(
			global = withTsa.copy(defaultSignatureLevel = SignatureLevel.PADES_BASELINE_T),
		)
		val configured = repository.signDocument(
			SigningParameters(inputBytes = notPdf, inputName = "configured.pdf", addTimestamp = false)
		).shouldBeLeft().shouldBeInstanceOf<SigningError.InvalidParameters>()
		configured.text shouldBe LocalizableText.of(MessageKey.SIGNING_LEVEL_NEEDS_TIMESTAMP, "PADES_BASELINE_T")
	}
	
	test("signDocument returns InvalidParameters when encryption and hash algorithms are incompatible") {
		coEvery { configRepository.getCurrentConfig() } returns defaultConfig()
		
		val params = SigningParameters(
			inputBytes = tmpFile("input6.pdf").readBytes(),
			inputName = "input6.pdf",
			hashAlgorithm = HashAlgorithm.WHIRLPOOL,
			encryptionAlgorithm = EncryptionAlgorithm.RSA,
			addTimestamp = false
		)
		
		repository.signDocument(params)
			.shouldBeLeft()
			.shouldBeInstanceOf<SigningError.InvalidParameters>()
	}
	
	test("signDocument returns InvalidParameters when DSA is used with RIPEMD160") {
		coEvery { configRepository.getCurrentConfig() } returns defaultConfig()
		
		val params = SigningParameters(
			inputBytes = tmpFile("input7.pdf").readBytes(),
			inputName = "input7.pdf",
			hashAlgorithm = HashAlgorithm.RIPEMD160,
			encryptionAlgorithm = EncryptionAlgorithm.DSA,
			addTimestamp = false
		)
		
		repository.signDocument(params)
			.shouldBeLeft()
			.shouldBeInstanceOf<SigningError.InvalidParameters>()
	}

	test("listAvailableCertificates with promptForLocked=false separates locked tokens from warnings") {
		val pinToken = TokenInfo(id = "t1", name = "PIN Token", type = TokenType.PKCS11, path = "/lib/fake.so", requiresPin = true)
		val freeToken = TokenInfo(id = "t2", name = "Free Token", type = TokenType.WINDOWS_MY, requiresPin = false)
		val cert = CertificateEntry(
			alias = "cert-a", subjectDN = "CN=A", issuerDN = "CN=CA",
			serialNumber = "1", validFrom = Instant.parse("2024-01-01T00:00:00Z"), validTo = Instant.parse("2026-01-01T00:00:00Z"),
			keyUsages = emptyList(), tokenInfo = freeToken
		)

		coEvery { tokenService.discoverTokens() } returns listOf(pinToken, freeToken).right()
		coEvery { tokenService.probeTokenPresent(pinToken) } returns true
		coEvery { tokenService.probeTokenPresent(freeToken) } returns true
		coEvery { credentialStore.getPassword(any(), "t1") } returns null
		coEvery { tokenService.listCertificatesNoLogin(pinToken) } returns emptyList<CertificateEntry>().right()
		coEvery { tokenService.loadCertificatesSilent(freeToken, null) } returns listOf(cert).right()

		val result = repository.listAvailableCertificates(promptForLocked = false).shouldBeRight()
		result.certificates.shouldHaveSize(1)
		result.lockedTokens.shouldHaveSize(1)
		result.lockedTokens.first().tokenId shouldBe "t1"
		result.tokenWarnings.shouldBeEmpty()
	}

	test("listAvailableCertificates surfaces a PIN token's certs without a PIN when public") {
		val pinToken = TokenInfo(id = "t1", name = "PIN Token", type = TokenType.PKCS11, path = "/lib/fake.so", requiresPin = true)
		val publicCert = CertificateEntry(
			alias = "Vojtech Piza-15dc279", subjectDN = "CN=Vojtech Piza", issuerDN = "CN=PostSignum Qualified CA 4",
			serialNumber = "22921849", validFrom = Instant.parse("2024-01-01T00:00:00Z"), validTo = Instant.parse("2026-01-01T00:00:00Z"),
			keyUsages = listOf("nonRepudiation"), tokenInfo = pinToken,
		)

		coEvery { tokenService.discoverTokens() } returns listOf(pinToken).right()
		coEvery { tokenService.probeTokenPresent(pinToken) } returns true
		coEvery { credentialStore.getPassword(any(), "t1") } returns null
		coEvery { tokenService.listCertificatesNoLogin(pinToken) } returns listOf(publicCert).right()

		val result = repository.listAvailableCertificates(promptForLocked = false).shouldBeRight()
		result.certificates.shouldHaveSize(1)
		result.certificates.first().alias shouldBe "Vojtech Piza-15dc279"
		result.lockedTokens.shouldBeEmpty()
		result.tokenWarnings.shouldBeEmpty()
	}

	test("listAvailableCertificates with promptForLocked=true loads certs from prompted token") {
		val pinToken = TokenInfo(id = "t1", name = "PIN Token", type = TokenType.PKCS11, path = "/lib/fake.so", requiresPin = true)
		val cert = CertificateEntry(
			alias = "cert-prompt", subjectDN = "CN=Prompt", issuerDN = "CN=CA",
			serialNumber = "9", validFrom = Instant.parse("2024-01-01T00:00:00Z"), validTo = Instant.parse("2026-01-01T00:00:00Z"),
			keyUsages = listOf("digitalSignature"), tokenInfo = pinToken,
		)

		coEvery { tokenService.discoverTokens() } returns listOf(pinToken).right()
		coEvery { tokenService.probeTokenPresent(pinToken) } returns true
		coEvery { credentialStore.getPassword(any(), "t1") } returns null
		coEvery { tokenService.listCertificatesNoLogin(pinToken) } returns emptyList<CertificateEntry>().right()
		coEvery { tokenService.requestPin(pinToken) } returns "1234".sensitive()
		coEvery { tokenService.loadCertificates(pinToken, "1234".sensitive()) } returns listOf(cert).right()

		val result = repository.listAvailableCertificates(promptForLocked = true).shouldBeRight()
		result.certificates.shouldHaveSize(1)
		result.certificates.first().alias shouldBe "cert-prompt"
		result.lockedTokens.shouldBeEmpty()
		result.tokenWarnings.shouldBeEmpty()
	}

	listOf(null, "0000").forEach { typed ->
		val how = if (typed == null) "its prompt is cancelled" else "it refuses the PIN"

		test("listAvailableCertificates with promptForLocked=true keeps a token locked when $how") {
			val pinToken = TokenInfo(id = "t1", name = "PIN Token", type = TokenType.PKCS11, path = "/lib/fake.so")

			coEvery { tokenService.discoverTokens() } returns listOf(pinToken).right()
			coEvery { tokenService.probeTokenPresent(pinToken) } returns true
			coEvery { credentialStore.getPassword(any(), "t1") } returns null
			coEvery { tokenService.listCertificatesNoLogin(pinToken) } returns emptyList<CertificateEntry>().right()
			coEvery { tokenService.requestPin(pinToken) } returns typed?.sensitive()
			coEvery { tokenService.loadCertificates(pinToken, "0000".sensitive()) } returns
				SigningError.loadCertificatesFromTokenFailed("PIN Token", "CKR_PIN_INCORRECT").left()

			val result = repository.listAvailableCertificates(promptForLocked = true).shouldBeRight()
			result.certificates.shouldBeEmpty()
			result.tokenWarnings.shouldBeEmpty()
			result.lockedTokens.map { it.tokenId } shouldBe listOf("t1")
		}
	}

	test("resolvePrivateKey does not prompt for PIN when cert is found on a non-PIN token") {
		val qscd = TokenInfo(id = "qscd-1", name = "QSCD Token", type = TokenType.PKCS11, path = "/lib/qscd.so", requiresPin = true)
		val winStore = TokenInfo(id = "windows-my", name = "Windows MY", type = TokenType.WINDOWS_MY, requiresPin = false)
		val winCert = CertificateEntry(
			alias = "WinUser-2a@windows-my", subjectDN = "CN=WinUser", issuerDN = "CN=CA",
			serialNumber = "42", validFrom = Instant.parse("2024-01-01T00:00:00Z"), validTo = Instant.parse("2026-01-01T00:00:00Z"),
			keyUsages = emptyList(), tokenInfo = winStore,
		)

		coEvery { configRepository.getCurrentConfig() } returns defaultConfig()
		coEvery { tokenService.discoverTokens() } returns listOf(qscd, winStore).right()
		coEvery { tokenService.probeTokenPresent(qscd) } returns true
		coEvery { tokenService.probeTokenPresent(winStore) } returns true
		coEvery { credentialStore.getPassword(any(), "qscd-1") } returns null
		coEvery { tokenService.openSigningToken(winStore, null) } returns signingTokenFor(winCert).right()

		val params = SigningParameters(
			inputBytes = tmpFile("pin-skip-input.pdf").readBytes(),
			inputName = "pin-skip-input.pdf",
			certificateAlias = "WinUser-2a@windows-my",
			addTimestamp = false,
		)

		repository.signDocument(params)

		io.mockk.coVerify(exactly = 0) { tokenService.requestPin(qscd) }
	}

	test("signDocument pins the PKCS#11 token to the slot supplied in SigningParameters") {
		val card = TokenInfo(
			id = "pkcs11-XYZ", name = "Card", type = TokenType.PKCS11,
			path = "/lib/opensc.so", requiresPin = true, pkcs11SlotId = 0L,
		)
		val slotBToken = card.copy(pkcs11SlotId = 12L)
		val cert = CertificateEntry(
			alias = "User-7@pkcs11-XYZ", subjectDN = "CN=User", issuerDN = "CN=CA",
			serialNumber = "7", validFrom = Instant.parse("2024-01-01T00:00:00Z"), validTo = Instant.parse("2026-01-01T00:00:00Z"),
			keyUsages = emptyList(), tokenInfo = slotBToken, pkcs11SlotId = 12L,
		)

		coEvery { configRepository.getCurrentConfig() } returns defaultConfig()
		coEvery { tokenService.discoverTokens() } returns listOf(card).right()
		coEvery { tokenService.probeTokenPresent(card) } returns true
		coEvery { credentialStore.getPassword(any(), "pkcs11-XYZ") } returns "1234".sensitive()
		coEvery { tokenService.openSigningToken(slotBToken, "1234".sensitive()) } returns signingTokenFor(cert).right()

		val params = SigningParameters(
			inputBytes = tmpFile("slot-input.pdf").readBytes(),
			inputName = "slot-input.pdf",
			certificateAlias = "User-7@pkcs11-XYZ",
			certificateSlotId = 12L,
			addTimestamp = false,
		)

		repository.signDocument(params)

		io.mockk.coVerify { tokenService.openSigningToken(slotBToken, "1234".sensitive()) }
		io.mockk.coVerify(exactly = 0) { tokenService.openSigningToken(card, "1234".sensitive()) }
	}

	test("signDocument falls back to the all-slots probe to find an alias in a non-pinned slot") {
		val card = TokenInfo(
			id = "pkcs11-FALLBACK", name = "Card", type = TokenType.PKCS11,
			path = "/lib/opensc.so", requiresPin = true, pkcs11SlotId = 0L,
		)
		val slotBToken = card.copy(pkcs11SlotId = 12L)
		val slotACert = CertificateEntry(
			alias = "Other-1@pkcs11-FALLBACK", subjectDN = "CN=Other", issuerDN = "CN=CA",
			serialNumber = "1", validFrom = Instant.parse("2024-01-01T00:00:00Z"), validTo = Instant.parse("2026-01-01T00:00:00Z"),
			keyUsages = emptyList(), tokenInfo = card, pkcs11SlotId = 0L,
		)
		val slotBCert = CertificateEntry(
			alias = "User-7@pkcs11-FALLBACK", subjectDN = "CN=User", issuerDN = "CN=CA",
			serialNumber = "7", validFrom = Instant.parse("2024-01-01T00:00:00Z"), validTo = Instant.parse("2026-01-01T00:00:00Z"),
			keyUsages = emptyList(), tokenInfo = slotBToken, pkcs11SlotId = 12L,
		)

		coEvery { configRepository.getCurrentConfig() } returns defaultConfig()
		coEvery { tokenService.discoverTokens() } returns listOf(card).right()
		coEvery { tokenService.probeTokenPresent(card) } returns true
		coEvery { credentialStore.getPassword(any(), "pkcs11-FALLBACK") } returns "1234".sensitive()
		coEvery { tokenService.openSigningToken(card, "1234".sensitive()) } returns signingTokenFor(slotACert).right()
		coEvery { tokenService.listCertificatesNoLogin(card) } returns listOf(slotACert, slotBCert).right()
		coEvery { tokenService.openSigningToken(slotBToken, "1234".sensitive()) } returns
			signingTokenFor(slotBCert).right()

		val params = SigningParameters(
			inputBytes = tmpFile("fallback-input.pdf").readBytes(),
			inputName = "fallback-input.pdf",
			certificateAlias = "User-7@pkcs11-FALLBACK",
			addTimestamp = false,
		)

		repository.signDocument(params)

		io.mockk.coVerify { tokenService.openSigningToken(card, "1234".sensitive()) }
		io.mockk.coVerify { tokenService.listCertificatesNoLogin(card) }
		io.mockk.coVerify { tokenService.openSigningToken(slotBToken, "1234".sensitive()) }
	}

	test("signDocument returns the error the alias's token failed to open with when no other slot holds the alias") {
		val card = TokenInfo(
			id = "pkcs11-NOSLOT", name = "Card", type = TokenType.PKCS11,
			path = "/lib/opensc.so", requiresPin = true, pkcs11SlotId = 0L,
		)
		val refusal = SigningError.createSigningTokenFailed(details = "CKR_TOKEN_NOT_RECOGNIZED")

		coEvery { configRepository.getCurrentConfig() } returns defaultConfig()
		coEvery { tokenService.discoverTokens() } returns listOf(card).right()
		coEvery { tokenService.probeTokenPresent(card) } returns true
		coEvery { credentialStore.getPassword(any(), card.id) } returns null
		coEvery { tokenService.requestPin(card) } returns "1234".sensitive()
		coEvery { tokenService.openSigningToken(card, "1234".sensitive()) } returns refusal.left()
		coEvery { tokenService.listCertificatesNoLogin(card) } returns emptyList<CertificateEntry>().right()

		val params = SigningParameters(
			inputBytes = tmpFile("no-slot.pdf").readBytes(),
			inputName = "no-slot.pdf",
			certificateAlias = "User-7@pkcs11-NOSLOT",
			addTimestamp = false,
		)

		repository.signDocument(params).shouldBeLeft() shouldBe refusal
		io.mockk.coVerify { tokenService.listCertificatesNoLogin(card) }
		io.mockk.coVerify(exactly = 1) { tokenService.openSigningToken(match { it.id == card.id }, any()) }
	}

	test("signDocument does not open the pinned slot again when the probe finds the alias there") {
		val card = TokenInfo(
			id = "pkcs11-SAMESLOT", name = "Card", type = TokenType.PKCS11,
			path = "/lib/opensc.so", requiresPin = true, pkcs11SlotId = 0L,
		)
		val listed = userCertificateOf(card)

		coEvery { configRepository.getCurrentConfig() } returns defaultConfig()
		coEvery { tokenService.discoverTokens() } returns listOf(card).right()
		coEvery { tokenService.probeTokenPresent(card) } returns true
		coEvery { credentialStore.getPassword(any(), card.id) } returns "1234".sensitive()
		coEvery { tokenService.openSigningToken(card, "1234".sensitive()) } returns signingTokenFor().right()
		coEvery { tokenService.listCertificatesNoLogin(card) } returns listOf(listed).right()

		val params = SigningParameters(
			inputBytes = tmpFile("same-slot.pdf").readBytes(),
			inputName = "same-slot.pdf",
			certificateAlias = listed.alias,
			addTimestamp = false,
		)

		repository.signDocument(params).shouldBeLeft() shouldBe SigningError.noCertificateFoundForAlias(listed.alias)
		io.mockk.coVerify(exactly = 1) { tokenService.openSigningToken(match { it.id == card.id }, any()) }
	}

	test("signDocument asks only the selected certificate's token for a PIN") {
		val (cardA, cardB) = twoCards("ASK")
		val certificate = userCertificateOf(cardB)

		coEvery { configRepository.getCurrentConfig() } returns defaultConfig()
		coEvery { tokenService.discoverTokens() } returns listOf(cardA, cardB).right()
		coEvery { tokenService.probeTokenPresent(cardA) } returns true
		coEvery { tokenService.probeTokenPresent(cardB) } returns true
		coEvery { credentialStore.getPassword(any(), cardA.id) } returns null
		coEvery { credentialStore.getPassword(any(), cardB.id) } returns null
		coEvery { tokenService.requestPin(cardA) } returns "pin-a".sensitive()
		coEvery { tokenService.requestPin(cardB) } returns "pin-b".sensitive()
		coEvery { tokenService.openSigningToken(cardB, "pin-b".sensitive()) } returns
			signingTokenFor(certificate).right()

		val params = SigningParameters(
			inputBytes = tmpFile("other-card-prompt.pdf").readBytes(),
			inputName = "other-card-prompt.pdf",
			certificateAlias = certificate.alias,
			certificateSlotId = 2L,
			addTimestamp = false,
		)

		repository.signDocument(params)

		io.mockk.coVerify(exactly = 0) { tokenService.requestPin(cardA) }
		io.mockk.coVerify(exactly = 0) { tokenService.openSigningToken(match { it.id == cardA.id }, any()) }
		io.mockk.coVerify(exactly = 1) { tokenService.openSigningToken(cardB, "pin-b".sensitive()) }
	}

	test("signDocument sends no other token's stored PIN to the selected certificate's slot") {
		val (cardA, cardB) = twoCards("STORED")
		val certificate = userCertificateOf(cardB)

		coEvery { configRepository.getCurrentConfig() } returns defaultConfig()
		coEvery { tokenService.discoverTokens() } returns listOf(cardA, cardB).right()
		coEvery { tokenService.probeTokenPresent(cardA) } returns true
		coEvery { tokenService.probeTokenPresent(cardB) } returns true
		coEvery { credentialStore.getPassword(any(), cardA.id) } returns "pin-a".sensitive()
		coEvery { credentialStore.getPassword(any(), cardB.id) } returns "pin-b".sensitive()
		coEvery { tokenService.openSigningToken(cardB, "pin-b".sensitive()) } returns
			signingTokenFor(certificate).right()

		val params = SigningParameters(
			inputBytes = tmpFile("other-card-stored.pdf").readBytes(),
			inputName = "other-card-stored.pdf",
			certificateAlias = certificate.alias,
			certificateSlotId = 2L,
			addTimestamp = false,
		)

		repository.signDocument(params)

		io.mockk.coVerify(exactly = 0) { tokenService.openSigningToken(match { it.id == cardA.id }, any()) }
		io.mockk.coVerify(exactly = 1) { tokenService.openSigningToken(cardB, "pin-b".sensitive()) }
	}

	test("signDocument does not open an unlocked token at the slot of another token's certificate") {
		val (cardA, cardB) = twoCards("UNLOCKED")
		val certificate = userCertificateOf(cardB)
		val cachedToken = mockk<eu.europa.esig.dss.token.AbstractSignatureTokenConnection>(relaxed = true)
		val keyOfA = dssKey(subjectDN = "CN=Card A User", issuerDN = "CN=CA", serial = "5")
		sessionCache.put(cardA.id, Pkcs11SessionCache.CachedSession(cachedToken, listOf(keyOfA)))

		coEvery { configRepository.getCurrentConfig() } returns defaultConfig()
		coEvery { tokenService.discoverTokens() } returns listOf(cardA, cardB).right()
		coEvery { tokenService.probeTokenPresent(cardA) } returns true
		coEvery { tokenService.probeTokenPresent(cardB) } returns true
		coEvery { credentialStore.getPassword(any(), cardB.id) } returns null
		coEvery { tokenService.requestPin(cardB) } returns "pin-b".sensitive()
		coEvery { tokenService.openSigningToken(cardB, "pin-b".sensitive()) } returns
			signingTokenFor(certificate).right()

		val params = SigningParameters(
			inputBytes = tmpFile("other-card-unlocked.pdf").readBytes(),
			inputName = "other-card-unlocked.pdf",
			certificateAlias = certificate.alias,
			certificateSlotId = 2L,
			addTimestamp = false,
		)

		repository.signDocument(params)

		io.mockk.coVerify(exactly = 0) { tokenService.openSigningToken(match { it.id == cardA.id }, any()) }
		io.mockk.coVerify(exactly = 1) { tokenService.openSigningToken(cardB, "pin-b".sensitive()) }
	}

	test("signDocument by an alias without a slot opens no token but the one the alias names") {
		val (cardA, cardB) = twoCards("ALIAS")
		val certificate = userCertificateOf(cardB)

		coEvery { configRepository.getCurrentConfig() } returns defaultConfig()
		coEvery { tokenService.discoverTokens() } returns listOf(cardA, cardB).right()
		coEvery { tokenService.probeTokenPresent(cardA) } returns true
		coEvery { tokenService.probeTokenPresent(cardB) } returns true
		coEvery { credentialStore.getPassword(any(), cardA.id) } returns "pin-a".sensitive()
		coEvery { credentialStore.getPassword(any(), cardB.id) } returns "pin-b".sensitive()
		coEvery { tokenService.openSigningToken(cardB, "pin-b".sensitive()) } returns
			signingTokenFor(certificate).right()

		val params = SigningParameters(
			inputBytes = tmpFile("other-card-alias.pdf").readBytes(),
			inputName = "other-card-alias.pdf",
			certificateAlias = certificate.alias,
			addTimestamp = false,
		)

		repository.signDocument(params)

		io.mockk.coVerify(exactly = 0) { tokenService.openSigningToken(match { it.id == cardA.id }, any()) }
		io.mockk.coVerify(exactly = 0) { tokenService.listCertificatesNoLogin(cardA) }
		io.mockk.coVerify(exactly = 1) { tokenService.openSigningToken(cardB, "pin-b".sensitive()) }
	}

	test("signDocument skips a token whose id is a prefix of the id the alias names") {
		val (first, second) = twoCards("PREFIX")
		val shortCard = first.copy(id = "pkcs11-PREFIX-0123")
		val longCard = second.copy(id = "pkcs11-PREFIX-01234")
		val certificate = userCertificateOf(longCard)

		coEvery { configRepository.getCurrentConfig() } returns defaultConfig()
		coEvery { tokenService.discoverTokens() } returns listOf(shortCard, longCard).right()
		coEvery { tokenService.probeTokenPresent(shortCard) } returns true
		coEvery { tokenService.probeTokenPresent(longCard) } returns true
		coEvery { credentialStore.getPassword(any(), shortCard.id) } returns "pin-short".sensitive()
		coEvery { credentialStore.getPassword(any(), longCard.id) } returns "pin-long".sensitive()
		coEvery { tokenService.openSigningToken(longCard, "pin-long".sensitive()) } returns
			signingTokenFor(certificate).right()

		val params = SigningParameters(
			inputBytes = tmpFile("prefix-card.pdf").readBytes(),
			inputName = "prefix-card.pdf",
			certificateAlias = certificate.alias,
			certificateSlotId = 2L,
			addTimestamp = false,
		)

		repository.signDocument(params)

		io.mockk.coVerify(exactly = 0) { tokenService.openSigningToken(match { it.id == shortCard.id }, any()) }
		io.mockk.coVerify(exactly = 1) { tokenService.openSigningToken(longCard, "pin-long".sensitive()) }
	}

	test("signDocument without an alias still looks for a key on every token") {
		val (cardA, cardB) = twoCards("ANY")
		val certificate = userCertificateOf(cardB)

		coEvery { configRepository.getCurrentConfig() } returns defaultConfig()
		coEvery { tokenService.discoverTokens() } returns listOf(cardA, cardB).right()
		coEvery { tokenService.probeTokenPresent(cardA) } returns true
		coEvery { tokenService.probeTokenPresent(cardB) } returns true
		coEvery { credentialStore.getPassword(any(), cardA.id) } returns "pin-a".sensitive()
		coEvery { credentialStore.getPassword(any(), cardB.id) } returns "pin-b".sensitive()
		coEvery { tokenService.openSigningToken(cardA, "pin-a".sensitive()) } returns signingTokenFor().right()
		coEvery { tokenService.openSigningToken(cardB, "pin-b".sensitive()) } returns
			signingTokenFor(certificate).right()

		val params = SigningParameters(
			inputBytes = tmpFile("any-card.pdf").readBytes(),
			inputName = "any-card.pdf",
			addTimestamp = false,
		)

		repository.signDocument(params)

		io.mockk.coVerify(exactly = 1) { tokenService.openSigningToken(cardA, "pin-a".sensitive()) }
		io.mockk.coVerify(exactly = 1) { tokenService.openSigningToken(cardB, "pin-b".sensitive()) }
	}

	test("selectSigningKey resolves the certificate by serial when several share a subject DN") {
		val expiredKey = dssKey(subjectDN = "CN=User", issuerDN = "CN=CA", serial = "100")
		val validKey = dssKey(subjectDN = "CN=User", issuerDN = "CN=CA", serial = "200")
		val selectedValid = CertificateEntry(
			alias = "User-c8@pkcs11-XYZ", subjectDN = "CN=User", issuerDN = "CN=CA",
			serialNumber = "200", validFrom = Instant.parse("2025-01-01T00:00:00Z"),
			validTo = Instant.parse("2027-01-01T00:00:00Z"), keyUsages = emptyList(),
			tokenInfo = TokenInfo(id = "pkcs11-XYZ", name = "Card", type = TokenType.PKCS11, requiresPin = true),
		)

		selectSigningKey(listOf(expiredKey, validKey), selectedValid) shouldBe validKey
	}

	test("selectSigningKey falls back to the first key when no certificate matches") {
		val onlyKey = dssKey(subjectDN = "CN=User", issuerDN = "CN=CA", serial = "100")
		val selectedUnknown = CertificateEntry(
			alias = "User-ff@pkcs11-XYZ", subjectDN = "CN=User", issuerDN = "CN=CA",
			serialNumber = "999", validFrom = Instant.parse("2024-01-01T00:00:00Z"),
			validTo = Instant.parse("2026-01-01T00:00:00Z"), keyUsages = emptyList(),
			tokenInfo = TokenInfo(id = "pkcs11-XYZ", name = "Card", type = TokenType.PKCS11, requiresPin = true),
		)

		selectSigningKey(listOf(onlyKey), selectedUnknown) shouldBe onlyKey
	}

	test("listAvailableCertificates uses stored password for PIN token") {
		val pinToken = TokenInfo(id = "t1", name = "PIN Token", type = TokenType.PKCS11, path = "/lib/fake.so", requiresPin = true)
		val cert = CertificateEntry(
			alias = "cert-a", subjectDN = "CN=A", issuerDN = "CN=CA",
			serialNumber = "1", validFrom = Instant.parse("2024-01-01T00:00:00Z"), validTo = Instant.parse("2026-01-01T00:00:00Z"),
			keyUsages = emptyList(), tokenInfo = pinToken
		)

		coEvery { tokenService.discoverTokens() } returns listOf(pinToken).right()
		coEvery { tokenService.probeTokenPresent(pinToken) } returns true
		coEvery { credentialStore.getPassword(any(), "t1") } returns "1234".sensitive()
		coEvery { tokenService.loadCertificatesSilent(pinToken, "1234".sensitive()) } returns listOf(cert).right()

		val result = repository.listAvailableCertificates().shouldBeRight()
		result.certificates.shouldHaveSize(1)
		result.lockedTokens.shouldBeEmpty()
	}

	test("signDocument returns MalformedDocument when the input is not a PDF") {
		val tokenInfo = TokenInfo(id = "win", name = "Windows MY", type = TokenType.WINDOWS_MY, requiresPin = false)
		val cert = CertificateEntry(
			alias = "my-cert", subjectDN = "CN=Test", issuerDN = "CN=CA",
			serialNumber = "1", validFrom = Instant.parse("2024-01-01T00:00:00Z"), validTo = Instant.parse("2026-01-01T00:00:00Z"),
			keyUsages = emptyList(), tokenInfo = tokenInfo,
		)

		coEvery { configRepository.getCurrentConfig() } returns defaultConfig()
		coEvery { tokenService.discoverTokens() } returns listOf(tokenInfo).right()
		coEvery { tokenService.probeTokenPresent(tokenInfo) } returns true
		coEvery { tokenService.openSigningToken(tokenInfo, null) } returns signingTokenFor(cert).right()

		val params = SigningParameters(
			inputBytes = "this is plainly not a pdf".encodeToByteArray(),
			inputName = "not-a-pdf.pdf",
			certificateAlias = "Test-1@win",
			addTimestamp = false,
		)

		repository.signDocument(params)
			.shouldBeLeft()
			.shouldBeInstanceOf<SigningError.MalformedDocument>()
	}

	test("signDocument reuses an unlocked cached session without re-opening or closing the token") {
		val card = TokenInfo(
			id = "pkcs11-CACHED", name = "Card", type = TokenType.PKCS11,
			path = "/lib/opensc.so", requiresPin = true, pkcs11SlotId = 3L,
		)
		val key = dssKey(subjectDN = "CN=Cached User", issuerDN = "CN=CA", serial = "171")
		val cachedToken = mockk<eu.europa.esig.dss.token.AbstractSignatureTokenConnection>(relaxed = true)
		sessionCache.put(card.id, Pkcs11SessionCache.CachedSession(cachedToken, listOf(key)))

		coEvery { configRepository.getCurrentConfig() } returns defaultConfig()
		coEvery { tokenService.discoverTokens() } returns listOf(card).right()
		coEvery { tokenService.probeTokenPresent(card) } returns true

		val params = SigningParameters(
			inputBytes = tmpFile("cached-input.pdf").readBytes(),
			inputName = "cached-input.pdf",
			certificateAlias = "Cached User-ab@pkcs11-CACHED",
			certificateSlotId = 3L,
			addTimestamp = false,
		)

		repository.signDocument(params)

		io.mockk.coVerify(exactly = 0) { tokenService.openSigningToken(card, any()) }
		io.mockk.coVerify(exactly = 0) { tokenService.requestPin(card) }
		io.mockk.verify(exactly = 0) { cachedToken.close() }
	}

	test("signDocument hands an unlocked session back once it has signed, so the session closes after going unused") {
		runTest {
			val cache = Pkcs11SessionCache(idleTimeout = 5.minutes, scope = backgroundScope)
			val card = TokenInfo(
				id = "pkcs11-HANDBACK", name = "Card", type = TokenType.PKCS11,
				path = "/lib/opensc.so", requiresPin = true, pkcs11SlotId = 3L,
			)
			val key = dssKey(subjectDN = "CN=Cached User", issuerDN = "CN=CA", serial = "171")
			val cachedToken = mockk<eu.europa.esig.dss.token.AbstractSignatureTokenConnection>(relaxed = true)
			cache.put(card.id, Pkcs11SessionCache.CachedSession(cachedToken, listOf(key)))
			coEvery { configRepository.getCurrentConfig() } returns defaultConfig()
			coEvery { tokenService.discoverTokens() } returns listOf(card).right()
			coEvery { tokenService.probeTokenPresent(card) } returns true

			repositoryWith(cache).signDocument(
				SigningParameters(
					inputBytes = tmpFile("handback.pdf").readBytes(),
					inputName = "handback.pdf",
					certificateAlias = "Cached User-ab@pkcs11-HANDBACK",
					certificateSlotId = 3L,
					addTimestamp = false,
				)
			)

			io.mockk.coVerify(exactly = 0) { tokenService.openSigningToken(card, any()) }
			advanceTimeBy(5.minutes - 1.milliseconds)
			runCurrent()
			io.mockk.verify(exactly = 0) { cachedToken.close() }
			advanceTimeBy(1.milliseconds)
			runCurrent()
			io.mockk.verify(exactly = 1) { cachedToken.close() }
		}
	}

	test("signDocument borrows the unlocked session it signs with, and hands it back after signing") {
		val cache = mockk<Pkcs11SessionCache>()
		val card = TokenInfo(
			id = "pkcs11-BORROW", name = "Card", type = TokenType.PKCS11,
			path = "/lib/opensc.so", requiresPin = true, pkcs11SlotId = 3L,
		)
		val key = dssKey(subjectDN = "CN=Cached User", issuerDN = "CN=CA", serial = "171")
		val cachedToken = mockk<eu.europa.esig.dss.token.AbstractSignatureTokenConnection>(relaxed = true)
		val session = Pkcs11SessionCache.CachedSession(cachedToken, listOf(key))
		coEvery { cache.get(card.id) } returns session
		coEvery { cache.borrow(card.id) } returns session
		coEvery { cache.release(any(), any()) } returns Unit
		coEvery { configRepository.getCurrentConfig() } returns defaultConfig()
		coEvery { tokenService.discoverTokens() } returns listOf(card).right()
		coEvery { tokenService.probeTokenPresent(card) } returns true

		repositoryWith(cache).signDocument(
			SigningParameters(
				inputBytes = tmpFile("borrow.pdf").readBytes(),
				inputName = "borrow.pdf",
				certificateAlias = "Cached User-ab@pkcs11-BORROW",
				certificateSlotId = 3L,
				addTimestamp = false,
			)
		)

		io.mockk.coVerifyOrder {
			cache.borrow(card.id)
			cache.release(card.id, cachedToken)
		}
		io.mockk.coVerify(exactly = 1) { cache.release(any(), any()) }
		io.mockk.verify(exactly = 0) { cachedToken.close() }
	}

	test("signDocument hands back an unlocked session whose keys cannot be matched, and reports the failure") {
		runTest {
			val cache = Pkcs11SessionCache(idleTimeout = 5.minutes, scope = backgroundScope)
			val card = TokenInfo(
				id = "pkcs11-BADKEY", name = "Card", type = TokenType.PKCS11,
				path = "/lib/opensc.so", requiresPin = true, pkcs11SlotId = 1L,
			)
			val unreadable = mockk<eu.europa.esig.dss.token.DSSPrivateKeyEntry> {
				every { certificate } throws IllegalStateException("The certificate could not be read")
			}
			val cachedToken = mockk<eu.europa.esig.dss.token.AbstractSignatureTokenConnection>(relaxed = true)
			cache.put(card.id, Pkcs11SessionCache.CachedSession(cachedToken, listOf(unreadable)))
			coEvery { configRepository.getCurrentConfig() } returns defaultConfig()
			coEvery { tokenService.discoverTokens() } returns listOf(card).right()
			coEvery { tokenService.probeTokenPresent(card) } returns true

			repositoryWith(cache).signDocument(
				SigningParameters(
					inputBytes = tmpFile("bad-key.pdf").readBytes(),
					inputName = "bad-key.pdf",
					certificateAlias = "User-7@pkcs11-BADKEY",
					addTimestamp = false,
				)
			).shouldBeLeft().details shouldBe "The certificate could not be read"

			advanceTimeBy(5.minutes)
			runCurrent()
			io.mockk.verify(exactly = 1) { cachedToken.close() }
		}
	}

	test("without a timestamp server, a failure that mentions a timestamp token is a signing failure") {
		runTest {
			val cache = Pkcs11SessionCache(idleTimeout = 5.minutes, scope = backgroundScope)
			val card = TokenInfo(
				id = "pkcs11-NOTSA", name = "Card", type = TokenType.PKCS11,
				path = "/lib/opensc.so", requiresPin = true, pkcs11SlotId = 1L,
			)
			val failing = mockk<eu.europa.esig.dss.token.DSSPrivateKeyEntry> {
				every { certificate } throws IllegalStateException("No timestamp token has been retrieved")
			}
			val cachedToken = mockk<eu.europa.esig.dss.token.AbstractSignatureTokenConnection>(relaxed = true)
			cache.put(card.id, Pkcs11SessionCache.CachedSession(cachedToken, listOf(failing)))
			coEvery { configRepository.getCurrentConfig() } returns defaultConfig()
			coEvery { tokenService.discoverTokens() } returns listOf(card).right()
			coEvery { tokenService.probeTokenPresent(card) } returns true

			val error = repositoryWith(cache).signDocument(
				SigningParameters(
					inputBytes = tmpFile("no-tsa.pdf").readBytes(),
					inputName = "no-tsa.pdf",
					certificateAlias = "User-7@pkcs11-NOTSA",
					addTimestamp = false,
				)
			).shouldBeLeft().shouldBeInstanceOf<SigningError.SigningFailed>()

			error.details shouldBe "No timestamp token has been retrieved"
		}
	}

	/** How signing fails when it is stopped by [exception] while the timestamp server is configured at [url]. */
	suspend fun TestScope.failureOf(exception: Exception, url: String): SigningError {
		val cache = Pkcs11SessionCache(idleTimeout = 5.minutes, scope = backgroundScope)
		val card = TokenInfo(
			id = "pkcs11-TSAURL", name = "Card", type = TokenType.PKCS11,
			path = "/lib/opensc.so", requiresPin = true, pkcs11SlotId = 1L,
		)
		val failing = mockk<eu.europa.esig.dss.token.DSSPrivateKeyEntry> { every { certificate } throws exception }
		val cachedToken = mockk<eu.europa.esig.dss.token.AbstractSignatureTokenConnection>(relaxed = true)
		cache.put(card.id, Pkcs11SessionCache.CachedSession(cachedToken, listOf(failing)))
		coEvery { configRepository.getCurrentConfig() } returns
			AppConfig(global = defaultConfig().global.copy(timestampServer = TimestampServerConfig(url = url)))
		coEvery { tokenService.discoverTokens() } returns listOf(card).right()
		coEvery { tokenService.probeTokenPresent(card) } returns true

		return repositoryWith(cache).signDocument(
			SigningParameters(
				inputBytes = tmpFile("tsa-url.pdf").readBytes(),
				inputName = "tsa-url.pdf",
				certificateAlias = "User-7@pkcs11-TSAURL",
				addTimestamp = false,
			)
		).shouldBeLeft().shouldBeInstanceOf<SigningError>()
	}

	test("a failed timestamp request is reported without the credentials in the timestamp server's URL") {
		runTest {
			val url = "https://bob:secret@tsa.example.com/tsr?key=secret"
			val error = failureOf(
				IllegalStateException("Unable to process POST call for url [$url]. Reason : [HTTP 401]"),
				url,
			).shouldBeInstanceOf<SigningError.TimestampError>()

			error.message shouldContain "https://...@tsa.example.com/tsr?..."
			error.message shouldNotContain "secret"
			error.details shouldBe
				"Unable to process POST call for url [https://...@tsa.example.com/tsr?...]. Reason : [HTTP 401]"
		}
	}

	test("a timestamp server's URL that is no URI is reported as its error, without the credentials in it") {
		runTest {
			val url = "https://user:p^SECRET@example.org"
			val error = failureOf(shouldThrow<IllegalArgumentException> { URI.create(url) }, url)
				.shouldBeInstanceOf<SigningError.TimestampError>()

			error.message shouldBe "Timestamp server (https://...@example.org) failed to produce a timestamp token"
			error.details shouldBe "Illegal character in authority at index 14: https://...@example.org"
		}
	}

	test("whatever stops a signature, its details name the timestamp server without the credentials in its URL") {
		runTest {
			val url = "https://bob:secret@tsa.example.com/tsr"
			listOf(
				ProtectedDocumentException("Failed at $url"),
				SignatureRestrictionException("Failed at $url"),
				IllegalStateException("Failed at $url", IllegalStateException("There is not enough space")),
				IllegalStateException("Failed at $url"),
			).map { failureOf(it, url) }.also { errors ->
				errors.map { it::class } shouldBe listOf(
					SigningError.EncryptedDocument::class,
					SigningError.LockedDocument::class,
					SigningError.SigningFailed::class,
					SigningError.SigningFailed::class,
				)
			}.forEach { it.details shouldBe "Failed at https://...@tsa.example.com/tsr" }
		}
	}

	test("signDocument hands back an unlocked session that holds no key for the alias, and opens the token instead") {
		runTest {
			val cache = Pkcs11SessionCache(idleTimeout = 5.minutes, scope = backgroundScope)
			val card = TokenInfo(
				id = "pkcs11-NOKEY", name = "Card", type = TokenType.PKCS11,
				path = "/lib/opensc.so", requiresPin = true, pkcs11SlotId = 1L,
			)
			val certificate = userCertificateOf(card)
			val cachedToken = mockk<eu.europa.esig.dss.token.AbstractSignatureTokenConnection>(relaxed = true)
			val otherKey = dssKey(subjectDN = "CN=Other User", issuerDN = "CN=CA", serial = "5")
			cache.put(card.id, Pkcs11SessionCache.CachedSession(cachedToken, listOf(otherKey)))
			coEvery { configRepository.getCurrentConfig() } returns defaultConfig()
			coEvery { tokenService.discoverTokens() } returns listOf(card).right()
			coEvery { tokenService.probeTokenPresent(card) } returns true
			val opened = signingTokenFor(certificate)
			val openedToken = opened.getDssToken() as eu.europa.esig.dss.token.AbstractSignatureTokenConnection
			coEvery { credentialStore.getPassword(any(), card.id) } returns null
			coEvery { tokenService.requestPin(card) } returns "1234".sensitive()
			coEvery { tokenService.openSigningToken(card, any()) } returns opened.right()

			repositoryWith(cache).signDocument(
				SigningParameters(
					inputBytes = tmpFile("no-key.pdf").readBytes(),
					inputName = "no-key.pdf",
					certificateAlias = certificate.alias,
					addTimestamp = false,
				)
			)

			io.mockk.coVerify(exactly = 1) { tokenService.openSigningToken(card, "1234".sensitive()) }
			io.mockk.verify(exactly = 1) { openedToken.close() }
			advanceTimeBy(5.minutes)
			runCurrent()
			io.mockk.verify(exactly = 1) { cachedToken.close() }
		}
	}

	/**
	 * A repository over [tokens] and [config] instead of this spec's shared mocks, for the specs
	 * that cancel an operation at one of their calls.
	 */
	fun repositoryOver(tokens: TokenService, config: ConfigRepository = configRepository) = DssSigningRepository(
		tokens, config, credentialStore, dssServiceFactory,
		AlgorithmExpirationChecker(), DssWarningSanitizer(), TspErrorDetector(),
		trustStore, DocumentInputErrorDetector(), Pkcs11SessionCache(), SignatureSpaceErrorDetector(), logCapture,
		TimestampHashAlgorithmGuard(AlgorithmExpirationChecker()), Pkcs11TokenLocks(), signingKeyCheckerAt(),
	)

	/** The cancellation of the calling coroutine, raised where an operation suspends. */
	fun cancellation() = CancellationException("cancelled")

	test("signDocument passes on a cancellation rather than returning it as a failed signature") {
		val config = mockk<ConfigRepository> { coEvery { getCurrentConfig() } throws cancellation() }

		shouldThrow<CancellationException> {
			repositoryOver(mockk(), config).signDocument(
				SigningParameters(
					inputBytes = tmpFile("cancelled.pdf").readBytes(),
					inputName = "cancelled.pdf",
					addTimestamp = false,
				)
			)
		}
	}

	test("signDocument cancelled while a keystore refuses an empty password ends cancelled and asks for none") {
		lateinit var signing: Job
		var outcome: OperationResult<SigningResult>? = null
		val tokens = mockk<TokenService> {
			coEvery { loadCertificatesSilent(any(), any()) } coAnswers {
				signing.cancel()
				SigningError.loadCertificatesFromTokenFailed("cancelled-keystore.p12").left()
			}
			coEvery { requestPassword(any(), any()) } returns null
		}

		signing = launch(start = CoroutineStart.LAZY) {
			outcome = repositoryOver(tokens).signDocument(
				SigningParameters(
					inputBytes = tmpFile("cancelled-keystore.pdf").readBytes(),
					inputName = "cancelled-keystore.pdf",
					keystoreFile = tmpFile("cancelled-keystore.p12").path,
					addTimestamp = false,
				)
			)
		}
		signing.join()

		signing.isCancelled shouldBe true
		outcome.shouldBeNull()
		io.mockk.coVerify(exactly = 0) { tokens.requestPassword(any(), any()) }
	}

	test("signDocument cancelled while a keystore's password dialog is open, then closed, ends cancelled") {
		lateinit var signing: Job
		var outcome: OperationResult<SigningResult>? = null
		val tokens = mockk<TokenService> {
			coEvery { loadCertificatesSilent(any(), any()) } returns
				SigningError.loadCertificatesFromTokenFailed("cancelled-dialog.p12").left()
			coEvery { requestPassword(any(), any()) } coAnswers {
				signing.cancel()
				null
			}
		}

		signing = launch(start = CoroutineStart.LAZY) {
			outcome = repositoryOver(tokens).signDocument(
				SigningParameters(
					inputBytes = tmpFile("cancelled-dialog.pdf").readBytes(),
					inputName = "cancelled-dialog.pdf",
					keystoreFile = tmpFile("cancelled-dialog.p12").path,
					addTimestamp = false,
				)
			)
		}
		signing.join()

		signing.isCancelled shouldBe true
		outcome.shouldBeNull()
		io.mockk.coVerify(exactly = 1) { tokens.requestPassword(any(), any()) }
	}

	test("listAvailableCertificates passes on a cancellation rather than returning it as a failed listing") {
		val tokens = mockk<TokenService> { coEvery { discoverTokens() } throws cancellation() }

		shouldThrow<CancellationException> { repositoryOver(tokens).listAvailableCertificates() }
	}

	listOf(
		Triple("before its first prompt", 0, null),
		Triple("while its prompt is open, which then gives no PIN,", 1, null),
		Triple("while its prompt is open, which then gives a PIN,", 1, "1234"),
	).forEach { (moment, prompts, typed) ->
		test("a listing cancelled $moment sends no PIN and prompts no more") {
			val locked = List(2) { TokenInfo(id = "pkcs11-$it", name = "Card $it", type = TokenType.PKCS11) }
			lateinit var listing: Job
			var outcome: OperationResult<CertificateDiscoveryResult>? = null
			val tokens = mockk<TokenService> {
				coEvery { discoverTokens() } returns locked.right()
				coEvery { probeTokenPresent(any()) } returns true
				coEvery { listCertificatesNoLogin(any()) } returns emptyList<CertificateEntry>().right()
				coEvery { hasOwnPinPad(any()) } answers {
					if (prompts == 0) listing.cancel()
					false
				}
				coEvery { requestPin(any()) } answers {
					listing.cancel()
					typed?.sensitive()
				}
			}
			locked.forEach { coEvery { credentialStore.getPassword(any(), it.id) } returns null }
			val repository = repositoryOver(tokens)

			listing = launch(start = CoroutineStart.LAZY) { outcome = repository.listAvailableCertificates() }
			listing.join()

			listing.isCancelled shouldBe true
			outcome.shouldBeNull()
			coVerify(exactly = prompts) { tokens.requestPin(any()) }
			coVerify(exactly = 0) { tokens.loadCertificates(any(), any()) }
		}
	}

	test("unlockToken passes on a cancellation rather than returning it as a failed unlock") {
		val token = TokenInfo(id = "pkcs11-CANCEL", name = "Card", type = TokenType.PKCS11, requiresPin = true)
		val tokens = mockk<TokenService> {
			coEvery { discoverTokens() } returns listOf(token).right()
			coEvery { probeTokenPresent(token) } returns false
			coEvery { loadCertificates(token, null) } throws cancellation()
		}
		val repository = repositoryOver(tokens)
		repository.listAvailableCertificates().shouldBeRight()

		shouldThrow<CancellationException> { repository.unlockToken(token.id) }
	}

	test("unlockToken that fails once its caller was cancelled ends cancelled rather than as a failed unlock") {
		lateinit var unlocking: Job
		var outcome: OperationResult<List<AvailableCertificateInfo>>? = null
		val token = TokenInfo(id = "pkcs11-CANCEL", name = "Card", type = TokenType.PKCS11, requiresPin = true)
		val tokens = mockk<TokenService> {
			coEvery { discoverTokens() } returns listOf(token).right()
			coEvery { probeTokenPresent(token) } returns false
			coEvery { loadCertificates(token, null) } coAnswers {
				unlocking.cancel()
				throw IllegalStateException("CKR_FUNCTION_CANCELED")
			}
		}
		val repository = repositoryOver(tokens)
		repository.listAvailableCertificates().shouldBeRight()

		unlocking = launch(start = CoroutineStart.LAZY) { outcome = repository.unlockToken(token.id) }
		unlocking.join()

		unlocking.isCancelled shouldBe true
		outcome.shouldBeNull()
	}

	test("loadCertificatesFromFile passes on a cancellation rather than returning it as a failed load") {
		val tokens = mockk<TokenService> { coEvery { requestPassword(any(), any()) } throws cancellation() }

		shouldThrow<CancellationException> {
			repositoryOver(tokens).loadCertificatesFromFile(tmpFile("cancelled-prompt.p12").path)
		}
	}

	test("listCertificatesFromKeystore passes on a cancellation rather than returning it as a failed listing") {
		val tokens = mockk<TokenService> { coEvery { loadCertificatesSilent(any(), any()) } throws cancellation() }

		shouldThrow<CancellationException> {
			repositoryOver(tokens).listCertificatesFromKeystore(tmpFile("cancelled-listing.p12").path, null)
		}
	}

	test("every operation returns a JVM error as its own failure, whose details name the error") {
		val missingClass = NoClassDefFoundError("jdk/net/Sockets")
		val token = TokenInfo(id = "pkcs11-UNLINKED", name = "Card", type = TokenType.PKCS11, requiresPin = true)
		val tokens = mockk<TokenService> {
			coEvery { discoverTokens() } returns listOf(token).right() andThenThrows missingClass
			coEvery { probeTokenPresent(token) } returns false
			coEvery { loadCertificates(token, null) } throws missingClass
			coEvery { requestPassword(any(), any()) } throws missingClass
			coEvery { loadCertificatesSilent(any(), any()) } throws missingClass
		}
		val config = mockk<ConfigRepository> { coEvery { getCurrentConfig() } throws missingClass }
		val repository = repositoryOver(tokens, config)
		repository.listAvailableCertificates().shouldBeRight()
		val pdf = tmpFile("unlinked.pdf")
		val keystore = tmpFile("unlinked.p12").path

		val errors = listOf(
			repository.signDocument(
				SigningParameters(inputBytes = pdf.readBytes(), inputName = pdf.name, addTimestamp = false)
			),
			repository.listAvailableCertificates(),
			repository.unlockToken(token.id),
			repository.loadCertificatesFromFile(keystore),
			repository.listCertificatesFromKeystore(keystore, null),
		).map { it.shouldBeLeft() }

		val details = "java.lang.NoClassDefFoundError: jdk/net/Sockets"
		errors shouldBe listOf(
			SigningError.signingFailed(details, missingClass),
			SigningError.listCertificatesFailed(details, missingClass),
			SigningError.unlockTokenFailed(details, missingClass),
			SigningError.loadCertificatesFromFileFailed(details, missingClass),
			SigningError.listCertificatesFailed(details, missingClass),
		)
	}
})
