package cz.pizavo.omnisign.data.repository

import arrow.core.left
import arrow.core.right
import cz.pizavo.omnisign.data.service.Pkcs11SessionCache
import cz.pizavo.omnisign.data.service.Pkcs11TokenLocks
import cz.pizavo.omnisign.data.service.SunPkcs11LibraryNames
import cz.pizavo.omnisign.data.service.TokenListingLimit
import cz.pizavo.omnisign.data.trust.FileTrustStore
import cz.pizavo.omnisign.domain.model.config.AppConfig
import cz.pizavo.omnisign.domain.model.config.GlobalConfig
import cz.pizavo.omnisign.domain.model.config.enums.TokenType
import cz.pizavo.omnisign.domain.model.error.SigningError
import cz.pizavo.omnisign.domain.model.parameters.SigningParameters
import cz.pizavo.omnisign.domain.model.value.sensitive
import cz.pizavo.omnisign.domain.repository.TokenDiscoveryWarning
import cz.pizavo.omnisign.domain.service.AlgorithmExpirationChecker
import cz.pizavo.omnisign.domain.service.CertificateEntry
import cz.pizavo.omnisign.domain.service.CredentialStore
import cz.pizavo.omnisign.domain.service.TimestampHashAlgorithmGuard
import cz.pizavo.omnisign.domain.service.TokenInfo
import cz.pizavo.omnisign.domain.service.TokenService
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlin.time.Instant

/**
 * Verifies what [DssSigningRepository] does with a PKCS#11 token whose library the JDK cannot load from the folder it
 * lies in ([SunPkcs11LibraryNames]), as on a Czech Windows that keeps no short name for `Jiří`: the listing names it
 * in a warning that says why, and offers neither its certificates nor an unlock, though it lists the public
 * certificates of the other tokens; and neither an unlock nor a signature asks for its PIN.
 *
 * The [TokenService] is a mock, and the libraries are empty files, which nothing loads.
 */
class DssSigningRepositoryUnloadableLibraryTest : FunSpec({

	val folder = tempdir()

	/** An empty file standing in for a library, in the folder [name]. */
	fun libraryIn(name: String): String =
		folder.resolve(name).apply { mkdirs() }.resolve("token.dll").apply { writeText("") }.path

	val unloadable = TokenInfo(
		id = "pkcs11-FAR", name = "Card of Jiří", type = TokenType.PKCS11,
		path = libraryIn("Jiří"), requiresPin = true, pkcs11SlotId = 0L,
	)
	val other = unloadable.copy(id = "pkcs11-OTHER", name = "Other card", path = libraryIn("plain"))
	val notLoadable = SigningError.libraryNotLoadable(unloadable.name)
	val storedPin = "1234".sensitive()

	/** The certificate that [token] lists without a login. */
	fun certificateOf(token: TokenInfo) = CertificateEntry(
		alias = "User-7@${token.id}", subjectDN = "CN=User", issuerDN = "CN=CA", serialNumber = "7",
		validFrom = Instant.parse("2024-01-01T00:00:00Z"), validTo = Instant.parse("2027-01-01T00:00:00Z"),
		keyUsages = listOf("nonRepudiation"), tokenInfo = token, pkcs11SlotId = 0L,
	)

	lateinit var tokenService: TokenService

	beforeTest {
		tokenService = mockk()
		coEvery { tokenService.discoverTokens() } returns listOf(unloadable, other).right()
		coEvery { tokenService.probeTokenPresent(any()) } returns true
		coEvery { tokenService.hasOwnPinPad(any()) } returns false
		coEvery { tokenService.listCertificatesNoLogin(any()) } answers {
			listOf(certificateOf(firstArg())).right()
		}
	}

	/** A repository on a Czech Windows without short names, whose keychain holds [pin] for every token. */
	fun repository(pin: String? = null) = DssSigningRepository(
		tokenService, mockk { coEvery { getCurrentConfig() } returns AppConfig(global = GlobalConfig()) },
		mockk<CredentialStore> { every { getPassword(any(), any()) } returns pin?.sensitive() },
		mockk(relaxed = true), AlgorithmExpirationChecker(), DssWarningSanitizer(), TspErrorDetector(),
		FileTrustStore(tempdir().toPath()), DocumentInputErrorDetector(), Pkcs11SessionCache(),
		SignatureSpaceErrorDetector(), DssLogCapture(), TimestampHashAlgorithmGuard(AlgorithmExpirationChecker()),
		Pkcs11TokenLocks(), signingKeyCheckerAt(), TokenListingLimit(),
		SunPkcs11LibraryNames(onWindows = true, ansiCodePage = { 1250 }, shortPath = { null }),
	)

	test("a token whose library cannot be loaded is named in a warning, and offered neither to sign nor to unlock") {
		val listing = repository().listAvailableCertificates(promptForLocked = true).shouldBeRight()

		listing.certificates.map { it.alias } shouldBe listOf(certificateOf(other).alias)
		listing.tokenWarnings shouldBe listOf(TokenDiscoveryWarning(unloadable.id, unloadable.name, notLoadable.text))
		listing.lockedTokens.shouldBeEmpty()
		coVerify(exactly = 0) { tokenService.requestPin(any()) }
	}

	test("the PIN stored for a token whose library cannot be loaded is not submitted to it") {
		coEvery { tokenService.loadCertificatesSilent(other, storedPin) } returns listOf(certificateOf(other)).right()

		val listing = repository(pin = "1234").listAvailableCertificates(promptForLocked = false).shouldBeRight()

		listing.tokenWarnings.map { it.tokenId } shouldBe listOf(unloadable.id)
		coVerify(exactly = 0) { tokenService.loadCertificatesSilent(unloadable, any()) }
	}

	test("nobody is asked for the PIN of a token whose library cannot be loaded, to unlock it or to sign") {
		val repository = repository()
		repository.listAvailableCertificates(promptForLocked = false).shouldBeRight()

		repository.unlockToken(unloadable.id).shouldBeLeft() shouldBe notLoadable
		repository.signDocument(
			SigningParameters(
				inputBytes = "%PDF-1.7".encodeToByteArray(), inputName = "input.pdf",
				certificateAlias = certificateOf(unloadable).alias, addTimestamp = false,
			),
		).shouldBeLeft() shouldBe notLoadable

		coVerify(exactly = 0) { tokenService.requestPin(any()) }
		coVerify(exactly = 0) { tokenService.loadCertificates(any(), any()) }
	}

	test("a signature with the PIN stored for a token whose library cannot be loaded says why it failed") {
		coEvery { tokenService.openSigningToken(unloadable, storedPin) } returns notLoadable.left()

		repository(pin = "1234").signDocument(
			SigningParameters(
				inputBytes = "%PDF-1.7".encodeToByteArray(), inputName = "input.pdf",
				certificateAlias = certificateOf(unloadable).alias, addTimestamp = false,
			),
		).shouldBeLeft() shouldBe notLoadable
	}
})
