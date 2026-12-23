package cz.pizavo.omnisign.data.service

import cz.pizavo.omnisign.domain.model.config.enums.TokenType
import cz.pizavo.omnisign.domain.model.value.sensitive
import cz.pizavo.omnisign.domain.service.CertificateEntry
import cz.pizavo.omnisign.domain.service.TokenInfo
import cz.pizavo.omnisign.platform.PasswordCallback
import eu.europa.esig.dss.token.AbstractSignatureTokenConnection
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder
import java.io.File
import java.math.BigInteger
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.util.Date

/**
 * Verifies that [DssTokenService] logs in to a token, and opens a keystore file, with the exact text of the PIN or
 * the password it is given, the empty one and one with letters outside ASCII among them, and that it asks for one
 * only when it is given none.
 *
 * The PKCS#11 token is a mock that the service opens through its token factory, which records the PIN each login is
 * made with, and the discovery and the probes are mocks too, so no PKCS#11 library is loaded and no process started.
 * The keystore files are PKCS#12 files written to a temporary directory.
 */
class DssTokenServicePasswordTest : FunSpec({

	val card = TokenInfo(
		id = "pkcs11-PASSWORD", name = "Card", type = TokenType.PKCS11,
		path = "/lib/opensc.so", requiresPin = true, pkcs11SlotId = 1L,
	)
	val pins = listOf("1234", "", " 12 ", "Řeřicha €")

	/** A token service that opens PKCS#11 tokens with [open] and asks [passwordCallback] for a PIN. */
	fun serviceOpening(
		passwordCallback: PasswordCallback = mockk(),
		open: (KeyStore.PasswordProtection) -> AbstractSignatureTokenConnection,
	) = DssTokenService(
		passwordCallback,
		pkcs11Discoverer = mockk { every { discoveryRunning } returns MutableStateFlow(false) },
		probeCache = mockk(),
		candidateCollector = Pkcs11CandidateCollector(mockk(), mockk(), mockk()),
		prober = mockk(),
		openPkcs11Token = { _, protection -> open(protection) },
	)

	/** A token service that adds the PIN of each PKCS#11 login to [logins] and asks [passwordCallback] for a PIN. */
	fun service(logins: MutableList<String>, passwordCallback: PasswordCallback = mockk()) =
		serviceOpening(passwordCallback) { protection ->
			logins += protection.password.concatToString()
			mockk<AbstractSignatureTokenConnection>(relaxed = true) { every { keys } returns emptyList() }
		}

	/** A PKCS#12 file with one key, written into [directory] with [password] for the file and for the key. */
	fun keystoreFile(directory: File, password: String): TokenInfo {
		val keyPair = KeyPairGenerator.getInstance("EC").apply { initialize(256) }.generateKeyPair()
		val subject = X500Name("CN=Keystore Signer")
		val holder = JcaX509v3CertificateBuilder(
			subject, BigInteger.ONE, Date(1_735_689_600_000L), Date(2_051_222_400_000L), subject, keyPair.public,
		).build(JcaContentSignerBuilder("SHA256withECDSA").build(keyPair.private))
		val store = KeyStore.getInstance("PKCS12").apply {
			load(null, null)
			setKeyEntry(
				"signer", keyPair.private, password.toCharArray(),
				arrayOf(JcaX509CertificateConverter().getCertificate(holder)),
			)
		}
		val file = File.createTempFile("password", ".p12", directory)
		file.outputStream().use { store.store(it, password.toCharArray()) }
		return TokenInfo(
			id = "keystore-${file.name}", name = file.name, type = TokenType.FILE,
			path = file.path, requiresPin = false,
		)
	}

	test("every way into a PKCS#11 token logs in with the exact PIN it is given") {
		for (pin in pins) {
			val logins = mutableListOf<String>()
			val entry = mockk<CertificateEntry> { every { tokenInfo } returns card }

			service(logins).loadCertificates(card, pin.sensitive()).shouldBeRight()
			service(logins).loadCertificatesSilent(card, pin.sensitive()).shouldBeRight()
			service(logins).openSigningToken(card, pin.sensitive()).shouldBeRight()
			service(logins).getSigningToken(entry, pin.sensitive()).shouldBeRight()

			logins shouldBe List(4) { pin }
		}
	}

	test("the PIN the dialog gives is the one the token is unlocked with, and a cancelled dialog logs in with none") {
		for (pin in pins) {
			val logins = mutableListOf<String>()
			val dialog = mockk<PasswordCallback> { every { requestPassword(any(), any()) } returns pin.sensitive() }

			service(logins, dialog).loadCertificates(card, null).shouldBeRight()

			logins shouldBe listOf(pin)
		}
		val logins = mutableListOf<String>()
		val cancelled = mockk<PasswordCallback> { every { requestPassword(any(), any()) } returns null }

		service(logins, cancelled).loadCertificates(card, null).shouldBeLeft()

		logins.shouldBeEmpty()
	}

	test("a keystore file is opened with the exact password it is given, an empty one among them, and with no other") {
		val directory = tempdir()
		for (password in listOf("test1234", "", " padded ")) {
			val file = keystoreFile(directory, password)

			withClue("'$password'") {
				val service = service(mutableListOf())

				service.loadCertificatesSilent(file, password.sensitive()).shouldBeRight() shouldHaveSize 1
				service.loadCertificatesSilent(file, "$password!".sensitive()).shouldBeLeft()
			}
		}
	}

	test("an error for a refused PIN or password names no PIN and no password") {
		val refusing = serviceOpening { error("CKR_PIN_INCORRECT") }
		val file = keystoreFile(tempdir(), "test1234")

		val errors = listOf(
			refusing.loadCertificates(card, "Tajemství".sensitive()).shouldBeLeft(),
			refusing.loadCertificatesSilent(card, "Tajemství".sensitive()).shouldBeLeft(),
			refusing.openSigningToken(card, "Tajemství".sensitive()).shouldBeLeft(),
			refusing.loadCertificatesSilent(file, "Tajemství".sensitive()).shouldBeLeft(),
		)

		errors.filter { "Tajemství" in it.toString() || "Tajemství" in it.message }.shouldBeEmpty()
	}
})
