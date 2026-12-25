package cz.pizavo.omnisign.data.repository

import arrow.core.right
import cz.pizavo.omnisign.data.service.CertificateAliases
import cz.pizavo.omnisign.data.service.Pkcs11SessionCache
import cz.pizavo.omnisign.data.service.Pkcs11TokenLocks
import cz.pizavo.omnisign.data.service.fingerprintOf
import cz.pizavo.omnisign.data.service.fingerprintedPkcs11CertAlias
import cz.pizavo.omnisign.data.service.pkcs11CertAlias
import cz.pizavo.omnisign.data.trust.FileTrustStore
import cz.pizavo.omnisign.domain.model.config.GlobalConfig
import cz.pizavo.omnisign.domain.model.config.ResolvedConfig
import cz.pizavo.omnisign.domain.model.config.enums.SignatureLevel
import cz.pizavo.omnisign.domain.model.config.enums.TokenType
import cz.pizavo.omnisign.domain.model.error.SigningError
import cz.pizavo.omnisign.domain.model.parameters.SigningParameters
import cz.pizavo.omnisign.domain.model.result.OperationResult
import cz.pizavo.omnisign.domain.model.result.SigningResult
import cz.pizavo.omnisign.domain.model.value.sensitive
import cz.pizavo.omnisign.domain.service.AlgorithmExpirationChecker
import cz.pizavo.omnisign.domain.service.CertificateEntry
import cz.pizavo.omnisign.domain.service.CredentialStore
import cz.pizavo.omnisign.domain.service.SigningToken
import cz.pizavo.omnisign.domain.service.TimestampHashAlgorithmGuard
import cz.pizavo.omnisign.domain.service.TokenInfo
import cz.pizavo.omnisign.domain.service.TokenService
import eu.europa.esig.dss.model.InMemoryDocument
import eu.europa.esig.dss.pades.validation.PDFDocumentValidator
import eu.europa.esig.dss.pdf.pdfbox.PdfBoxNativeObjectFactory
import eu.europa.esig.dss.spi.validation.CommonCertificateVerifier
import eu.europa.esig.dss.token.AbstractSignatureTokenConnection
import eu.europa.esig.dss.token.DSSPrivateKeyEntry
import eu.europa.esig.dss.token.Pkcs12SignatureToken
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import org.apache.pdfbox.pdmodel.PDDocument
import org.apache.pdfbox.pdmodel.PDPage
import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder
import java.io.ByteArrayOutputStream
import java.io.File
import java.math.BigInteger
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.cert.X509Certificate
import java.security.spec.ECGenParameterSpec
import java.util.Date
import kotlin.time.Clock
import kotlin.time.Duration.Companion.days
import kotlin.time.Instant

/**
 * Verifies what [DssSigningRepository.signDocument] does with an alias that two certificates of one PKCS#11 token
 * share, having the same common name and serial number from two issuers: it refuses it with an error that lists both,
 * whether the token is kept unlocked, opened with a stored PIN or still locked, and whether both lie in one slot or in
 * two, and gives back or closes what it had opened. So it does when the token shows only one of the two before it is
 * logged in to, and has the key of the other one after that. Under the alias of its own, each certificate signs, and
 * so does the one whose fingerprint is given beside the alias, as the desktop gives it, and never the other one.
 *
 * The keys are those of a PKCS#12 file, which stand for the card's, and the service that opens the card is a mock.
 */
class DssSigningRepositorySharedAliasTest : FunSpec({

	val password = "test1234"
	val storedPin = "1234".sensitive()
	val card = TokenInfo(
		id = "pkcs11-USB", name = "USB token", type = TokenType.PKCS11,
		path = "/lib/middleware.so", requiresPin = true, pkcs11SlotId = 1L,
	)

	/** A PKCS#12 file with a key and a certificate for `CN=Jan` with serial number 31 from each of [issuers]. */
	fun tokenOf(vararg issuers: String): Pkcs12SignatureToken {
		val store = KeyStore.getInstance("PKCS12").apply { load(null, null) }
		val now = Clock.System.now()
		val generator = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }
		issuers.forEach { issuer ->
			val keyPair = generator.generateKeyPair()
			val holder = JcaX509v3CertificateBuilder(
				X500Name("CN=$issuer"),
				BigInteger.valueOf(31),
				Date(now.minus(1.days).toEpochMilliseconds()),
				Date(now.plus(365.days).toEpochMilliseconds()),
				X500Name("CN=Jan"),
				keyPair.public,
			).build(JcaContentSignerBuilder("SHA256withECDSA").build(generator.generateKeyPair().private))
			val certificate = JcaX509CertificateConverter().getCertificate(holder)
			store.setKeyEntry(issuer, keyPair.private, password.toCharArray(), arrayOf(certificate))
		}
		val file = File(tempdir(), "keys.p12")
		file.outputStream().use { store.store(it, password.toCharArray()) }
		return Pkcs12SignatureToken(file, KeyStore.PasswordProtection(password.toCharArray()))
	}

	val keys = tokenOf("First CA", "Second CA").keys

	/** The certificate of this key. */
	fun DSSPrivateKeyEntry.x509(): X509Certificate = certificate.certificate

	/** The common name of the authority that issued this key's certificate. */
	fun DSSPrivateKeyEntry.issuer(): String = x509().issuerX500Principal.name.removePrefix("CN=")

	val first = keys.single { it.issuer() == "First CA" }
	val second = keys.single { it.issuer() == "Second CA" }
	val shared = pkcs11CertAlias(first.x509(), card)
	val aliasOfFirst = fingerprintedPkcs11CertAlias(first.x509(), card)
	val aliasOfSecond = fingerprintedPkcs11CertAlias(second.x509(), card)

	val notUnique = SigningError.aliasNotUnique(shared, "$aliasOfFirst (First CA); $aliasOfSecond (Second CA)")

	/** An open connection to the card, whose keys are [held], and that counts how often it is closed. */
	class CardConnection(private val held: List<DSSPrivateKeyEntry>) : AbstractSignatureTokenConnection() {
		var closed = 0
		override fun getKeys(): List<DSSPrivateKeyEntry> = held
		override fun close() {
			closed++
		}
	}

	/** What the card lists without a login: the certificate of each key with the slot it lies in. */
	fun listing(vararg located: Pair<DSSPrivateKeyEntry, Long>): List<CertificateEntry> =
		located.toList().zip(CertificateAliases.of(located.map { it.first.x509() }, card)) { (key, slot), aliases ->
			CertificateEntry(
				alias = aliases.listed, subjectDN = "CN=Jan", issuerDN = key.x509().issuerX500Principal.name,
				serialNumber = "31", validFrom = Instant.parse("2024-01-01T00:00:00Z"),
				validTo = Instant.parse("2030-01-01T00:00:00Z"), keyUsages = emptyList(), tokenInfo = card,
				pkcs11SlotId = slot, otherAliases = aliases.others, sharedAliases = aliases.shared,
				fingerprint = fingerprintOf(key.x509()),
			)
		}

	val dssServiceFactory = mockk<DssServiceFactory>(relaxed = true)
	every { dssServiceFactory.buildPdfObjectFactory() } answers { PdfBoxNativeObjectFactory() }
	every { dssServiceFactory.buildSigningCertificateVerifier(any(), any(), any()) } answers {
		CertificateVerifierResult(CommonCertificateVerifier())
	}

	lateinit var tokenService: TokenService

	beforeTest {
		tokenService = mockk()
		coEvery { tokenService.probeTokenPresent(any()) } returns true
		coEvery { tokenService.hasOwnPinPad(any()) } returns false
		coEvery { tokenService.listCertificatesNoLogin(any()) } returns emptyList<CertificateEntry>().right()
	}

	/** A repository that finds [found] alone, with [pin] stored for it and the unlocked sessions of [sessionCache]. */
	fun repository(
		found: TokenInfo = card,
		pin: String? = null,
		sessionCache: Pkcs11SessionCache = Pkcs11SessionCache(),
	): DssSigningRepository {
		coEvery { tokenService.discoverTokens() } returns listOf(found).right()
		return DssSigningRepository(
			tokenService, mockk(), mockk<CredentialStore> { every { getPassword(any(), any()) } returns pin?.sensitive() },
			dssServiceFactory, AlgorithmExpirationChecker(), DssWarningSanitizer(), TspErrorDetector(),
			FileTrustStore(tempdir().toPath()), DocumentInputErrorDetector(), sessionCache, SignatureSpaceErrorDetector(),
			DssLogCapture(), TimestampHashAlgorithmGuard(AlgorithmExpirationChecker()), Pkcs11TokenLocks(),
			signingKeyCheckerAt(),
		)
	}

	/** Let [found], as it is pinned to its slot, open with the stored PIN as [connection]. */
	fun opens(found: TokenInfo, connection: AbstractSignatureTokenConnection) {
		coEvery { tokenService.openSigningToken(found, storedPin) } returns
			mockk<SigningToken> { every { getDssToken() } returns connection }.right()
	}

	/**
	 * Sign a one-page PDF at PAdES-B with the certificate [alias] names, in the slot [slotId] when it is given, or
	 * with the one of [chosen] when that key is given.
	 */
	suspend fun DssSigningRepository.sign(
		alias: String,
		slotId: Long? = null,
		chosen: DSSPrivateKeyEntry? = null,
	): OperationResult<SigningResult> {
		val pdf = ByteArrayOutputStream()
		PDDocument().use { document ->
			document.addPage(PDPage())
			document.save(pdf)
		}
		return signDocument(
			SigningParameters(
				inputBytes = pdf.toByteArray(), inputName = "input.pdf", certificateAlias = alias,
				certificateFingerprint = chosen?.let { fingerprintOf(it.x509()) }, certificateSlotId = slotId,
				addTimestamp = false,
				resolvedConfig = ResolvedConfig.resolve(
					GlobalConfig(defaultSignatureLevel = SignatureLevel.PADES_BASELINE_B),
					profile = null, operationOverrides = null,
				).shouldBeRight(),
			),
		)
	}

	/** The name of the authority that issued the certificate behind the signed document's one signature. */
	fun OperationResult<SigningResult>.issuerOfSigner(): String =
		PDFDocumentValidator(InMemoryDocument(shouldBeRight().outputBytes))
			.apply { setCertificateVerifier(CommonCertificateVerifier()) }
			.signatures.single().signingCertificateToken.certificate.issuerX500Principal.name.removePrefix("CN=")

	test("a token kept unlocked refuses the alias its two certificates share, and stays unlocked") {
		val connection = CardConnection(listOf(first, second))
		val sessionCache = Pkcs11SessionCache().apply {
			put(card.id, Pkcs11SessionCache.CachedSession(connection, listOf(first, second)))
		}
		val repository = repository(sessionCache = sessionCache)

		repository.sign(shared).shouldBeLeft() shouldBe notUnique

		repository.sign(aliasOfFirst).issuerOfSigner() shouldBe "First CA"
		repository.sign(aliasOfSecond).issuerOfSigner() shouldBe "Second CA"
		coVerify(exactly = 0) { tokenService.openSigningToken(any(), any()) }
		connection.closed shouldBe 0
	}

	test("a token opened with its stored PIN refuses the alias its two certificates share, and is closed") {
		val connection = CardConnection(listOf(first, second))
		opens(card, connection)

		repository(pin = storedPin.value).sign(shared).shouldBeLeft() shouldBe notUnique

		coVerify(exactly = 1) { tokenService.openSigningToken(any(), any()) }
		coVerify(exactly = 0) { tokenService.listCertificatesNoLogin(any()) }
		connection.closed shouldBe 1
	}

	test("a token opened with its stored PIN signs with the certificate that each alias of its own names") {
		opens(card, CardConnection(listOf(first, second)))
		val repository = repository(pin = storedPin.value)

		repository.sign(aliasOfFirst).issuerOfSigner() shouldBe "First CA"
		repository.sign(aliasOfSecond).issuerOfSigner() shouldBe "Second CA"
		coVerify(exactly = 0) { tokenService.listCertificatesNoLogin(any()) }
	}

	test("nobody is asked for the PIN of a locked token whose listing shows that two certificates share the alias") {
		coEvery { tokenService.listCertificatesNoLogin(card) } returns listing(first to 1L, second to 1L).right()

		repository().sign(shared).shouldBeLeft() shouldBe notUnique

		coVerify(exactly = 0) { tokenService.requestPin(any()) }
	}

	test("an alias shared by certificates in two slots of a card is refused before the card is opened") {
		val dual = card.copy(severalSlots = true)
		coEvery { tokenService.listCertificatesNoLogin(dual) } returns listing(first to 1L, second to 2L).right()

		repository(dual, pin = storedPin.value).sign(shared).shouldBeLeft() shouldBe notUnique

		coVerify(exactly = 0) { tokenService.openSigningToken(any(), any()) }
	}

	test("the slot a request names tells which of two certificates that share an alias signs") {
		val dual = card.copy(severalSlots = true)
		coEvery { tokenService.listCertificatesNoLogin(dual) } returns listing(first to 1L, second to 2L).right()
		opens(dual.copy(pkcs11SlotId = 2L), CardConnection(listOf(second)))

		repository(dual, pin = storedPin.value).sign(shared, slotId = 2L).issuerOfSigner() shouldBe "Second CA"
	}

	/** Let [found] ask for its PIN, get [storedPin] from the user, and open with it as [connection]. */
	fun unlocks(found: TokenInfo, connection: AbstractSignatureTokenConnection) {
		coEvery { tokenService.requestPin(found) } returns storedPin
		opens(found, connection)
	}

	test("the hidden certificate of the slot opened first does not sign for the one listed in the other slot") {
		val dual = card.copy(severalSlots = true)
		coEvery { tokenService.listCertificatesNoLogin(dual) } returns listing(second to 2L).right()
		val hidden = CardConnection(listOf(first))
		opens(dual, hidden)

		repository(dual, pin = storedPin.value).sign(shared).shouldBeLeft() shouldBe notUnique

		hidden.closed shouldBe 1
	}

	test("a hidden certificate of the slot a request names does not sign for the one listed in that slot") {
		val dual = card.copy(severalSlots = true)
		coEvery { tokenService.listCertificatesNoLogin(dual) } returns listing(second to 2L).right()
		val hidden = CardConnection(listOf(first))
		opens(dual.copy(pkcs11SlotId = 2L), hidden)

		repository(dual, pin = storedPin.value).sign(shared, slotId = 2L).shouldBeLeft() shouldBe notUnique

		hidden.closed shouldBe 1
	}

	for (slotId in listOf(null, 1L)) {
		test("a certificate hidden until the login does not sign for the one listed, chosen in slot $slotId") {
			coEvery { tokenService.listCertificatesNoLogin(card) } returns listing(second to 1L).right()
			val hidden = CardConnection(listOf(first))
			unlocks(card, hidden)

			repository().sign(shared, slotId).shouldBeLeft() shouldBe notUnique

			hidden.closed shouldBe 1
		}
	}

	test("a certificate hidden until the login does not sign for the one listed on a card with its own PIN pad") {
		coEvery { tokenService.listCertificatesNoLogin(card) } returns listing(second to 1L).right()
		coEvery { tokenService.hasOwnPinPad(card) } returns true
		val hidden = CardConnection(listOf(first))
		coEvery { tokenService.openSigningToken(card, null) } returns
			mockk<SigningToken> { every { getDssToken() } returns hidden }.right()

		repository().sign(shared).shouldBeLeft() shouldBe notUnique

		hidden.closed shouldBe 1
	}

	test("the certificate listed without a login signs once the card is unlocked, and so does one listed nowhere") {
		coEvery { tokenService.listCertificatesNoLogin(card) } returns listing(second to 1L).right()
		unlocks(card, CardConnection(listOf(second)))
		repository().sign(shared).issuerOfSigner() shouldBe "Second CA"

		coEvery { tokenService.listCertificatesNoLogin(card) } returns emptyList<CertificateEntry>().right()
		unlocks(card, CardConnection(listOf(first)))
		repository().sign(shared).issuerOfSigner() shouldBe "First CA"
	}

	test("a certificate listed in another slot than the one chosen does not keep the chosen one from signing") {
		coEvery { tokenService.listCertificatesNoLogin(card) } returns listing(second to 2L).right()
		unlocks(card, CardConnection(listOf(first)))

		repository().sign(shared, slotId = 1L).issuerOfSigner() shouldBe "First CA"
	}

	test("a session kept for one slot does not sign for a certificate chosen in another slot") {
		val connection = CardConnection(listOf(first))
		val sessionCache = Pkcs11SessionCache().apply {
			put(card.id, Pkcs11SessionCache.CachedSession(connection, listOf(first)))
		}
		opens(card.copy(pkcs11SlotId = 2L), CardConnection(listOf(second)))
		val repository = repository(pin = storedPin.value, sessionCache = sessionCache)

		repository.sign(shared, slotId = 1L).issuerOfSigner() shouldBe "First CA"
		repository.sign(shared, slotId = 2L).issuerOfSigner() shouldBe "Second CA"
	}

	test("an alias of its own finds the certificate in the other slot of the card") {
		val dual = card.copy(severalSlots = true)
		coEvery { tokenService.listCertificatesNoLogin(dual) } returns listing(first to 1L, second to 2L).right()
		opens(dual, CardConnection(listOf(first)))
		opens(dual.copy(pkcs11SlotId = 2L), CardConnection(listOf(second)))
		val repository = repository(dual, pin = storedPin.value)

		repository.sign(aliasOfSecond).issuerOfSigner() shouldBe "Second CA"
		repository.sign(aliasOfFirst).issuerOfSigner() shouldBe "First CA"
	}

	val noCertificate = SigningError.noCertificateFoundForAlias(shared)

	for (slotId in listOf(null, 1L, 2L)) {
		test("with a stored PIN, a slot that holds another certificate does not sign for the chosen one, slot $slotId") {
			val dual = card.copy(severalSlots = true)
			coEvery { tokenService.listCertificatesNoLogin(dual) } returns listing(second to 2L).right()
			val connections = listOf(1L, 2L).map { slot ->
				CardConnection(listOf(first)).also { opens(dual.copy(pkcs11SlotId = slot), it) }
			}

			repository(dual, pin = storedPin.value).sign(shared, slotId, chosen = second).shouldBeLeft() shouldBe
				noCertificate

			connections.map { it.closed } shouldBe listOf(if (slotId == 2L) 0 else 1, if (slotId == 1L) 0 else 1)
			coVerify(exactly = if (slotId == null) 1 else 0) { tokenService.listCertificatesNoLogin(any()) }
		}
	}

	test("with a stored PIN, a token of one slot that holds another certificate does not sign for the chosen one") {
		val connection = CardConnection(listOf(first))
		opens(card, connection)

		repository(pin = storedPin.value).sign(shared, slotId = 1L, chosen = second).shouldBeLeft() shouldBe noCertificate

		connection.closed shouldBe 1
		coVerify(exactly = 0) { tokenService.listCertificatesNoLogin(any()) }
	}

	test("a token kept unlocked signs with the chosen certificate under the alias it shares, and with no other one") {
		val both = CardConnection(listOf(first, second))
		val sessionCache = Pkcs11SessionCache().apply {
			put(card.id, Pkcs11SessionCache.CachedSession(both, listOf(first, second)))
		}
		val repository = repository(sessionCache = sessionCache)
		repository.sign(shared, slotId = 1L, chosen = first).issuerOfSigner() shouldBe "First CA"
		repository.sign(shared, slotId = 1L, chosen = second).issuerOfSigner() shouldBe "Second CA"
		both.closed shouldBe 0

		sessionCache.put(card.id, Pkcs11SessionCache.CachedSession(CardConnection(listOf(first)), listOf(first)))
		val opened = CardConnection(listOf(first))
		unlocks(card, opened)
		repository.sign(shared, slotId = 1L, chosen = second).shouldBeLeft() shouldBe noCertificate
		opened.closed shouldBe 1
	}

	for ((name, key) in listOf("the certificate shown" to second, "the one that was hidden" to first)) {
		test("after the login, $name before it signs when it is the one chosen") {
			coEvery { tokenService.listCertificatesNoLogin(card) } returns listing(second to 1L).right()
			unlocks(card, CardConnection(listOf(first, second)))

			repository().sign(shared, slotId = 1L, chosen = key).issuerOfSigner() shouldBe key.issuer()

			coVerify(exactly = 1) { tokenService.requestPin(any()) }
		}
	}

	for (ownPinPad in listOf(false, true)) {
		val login = if (ownPinPad) "on its own PIN pad" else "with the PIN entered"
		test("a token logged in to $login that holds another certificate does not sign for the chosen one") {
			coEvery { tokenService.hasOwnPinPad(card) } returns ownPinPad
			val connection = CardConnection(listOf(first))
			unlocks(card, connection)
			coEvery { tokenService.openSigningToken(card, null) } returns
				mockk<SigningToken> { every { getDssToken() } returns connection }.right()

			repository().sign(shared, slotId = 1L, chosen = second).shouldBeLeft() shouldBe noCertificate

			connection.closed shouldBe 1
		}
	}

	test("a chosen certificate given without its slot is found in the slot that lists it, whichever shares its alias") {
		val dual = card.copy(severalSlots = true)
		coEvery { tokenService.listCertificatesNoLogin(dual) } returns listing(first to 1L, second to 2L).right()
		opens(dual, CardConnection(listOf(first)))
		opens(dual.copy(pkcs11SlotId = 2L), CardConnection(listOf(second)))
		val repository = repository(dual, pin = storedPin.value)

		repository.sign(shared, chosen = second).issuerOfSigner() shouldBe "Second CA"
		repository.sign(shared, chosen = first).issuerOfSigner() shouldBe "First CA"
	}

	test("a list of the token's certificates tells the fingerprint of each") {
		coEvery { tokenService.loadCertificatesSilent(card, storedPin) } returns
			listing(first to 1L, second to 1L).right()

		val listed = repository(pin = storedPin.value).listAvailableCertificates().shouldBeRight().certificates

		listed.associate { it.issuerDN to it.fingerprint } shouldBe
			listOf(first, second).associate { "CN=${it.issuer()}" to fingerprintOf(it.x509()) }
	}
})
