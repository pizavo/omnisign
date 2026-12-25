package cz.pizavo.omnisign.data.service

import cz.pizavo.omnisign.data.repository.selectSigningKeyByAlias
import cz.pizavo.omnisign.domain.model.config.enums.TokenType
import cz.pizavo.omnisign.domain.model.value.commonNameOf
import cz.pizavo.omnisign.domain.model.value.sensitive
import cz.pizavo.omnisign.domain.service.TokenInfo
import cz.pizavo.omnisign.platform.PasswordCallback
import eu.europa.esig.dss.token.Pkcs12SignatureToken
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import org.bouncycastle.asn1.DERUTF8String
import org.bouncycastle.asn1.x500.X500NameBuilder
import org.bouncycastle.asn1.x500.style.BCStyle
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder
import java.math.BigInteger
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.cert.X509Certificate
import java.util.Date
import kotlin.io.encoding.Base64
import kotlin.io.path.absolutePathString
import kotlin.io.path.createTempFile
import kotlin.io.path.deleteIfExists
import kotlin.io.path.name
import kotlin.io.path.outputStream

/**
 * Verifies that [DssTokenService] gives the subject and the issuer of a certificate it lists in
 * the RFC 2253 form its alias takes the common name from, so that the name the certificate
 * dropdown shows, which [commonNameOf] reads from the subject, is the one in the alias, and so
 * that [selectSigningKeyByAlias] finds a listed certificate's own key by its alias.
 *
 * The certificates are issued here by a CA whose organisation name holds a comma, which the
 * RFC 1779 form `X500Principal.toString()` puts in quotes where RFC 2253 escapes it, and one
 * subject's common name is in quotes, which RFC 1779 leaves as they are. They are listed from a
 * PKCS#12 file written to a temporary file, and from a PKCS#11 token without logging in, whose
 * probe output is scripted on a [Pkcs11Prober] mock; no PKCS#11 library is loaded.
 */
class DssTokenServiceCertificateNamesTest : FunSpec({

	val password = "test1234"
	val libraryPath = "/usr/lib/middleware-pkcs11.so"
	val generator = KeyPairGenerator.getInstance("EC").apply { initialize(256) }
	val authority = generator.generateKeyPair()

	/**
	 * A key pair and a certificate for it with the serial number [serial], issued by the CA
	 * `Example CA` of `Example, a.s.` in `CZ` to [commonName] of `Example` in `CZ`.
	 */
	fun issue(commonName: String, serial: Long): Pair<KeyPair, X509Certificate> {
		val keyPair = generator.generateKeyPair()
		val issuer = X500NameBuilder(BCStyle.INSTANCE)
			.addRDN(BCStyle.C, "CZ")
			.addRDN(BCStyle.O, "Example, a.s.")
			.addRDN(BCStyle.CN, "Example CA")
			.build()
		val subject = X500NameBuilder(BCStyle.INSTANCE)
			.addRDN(BCStyle.C, "CZ")
			.addRDN(BCStyle.O, "Example")
			.addRDN(BCStyle.CN, DERUTF8String(commonName))
			.build()
		val holder = JcaX509v3CertificateBuilder(
			issuer,
			BigInteger.valueOf(serial),
			Date(1_735_689_600_000L),
			Date(2_051_222_400_000L),
			subject,
			keyPair.public,
		).build(JcaContentSignerBuilder("SHA256withECDSA").build(authority.private))
		return keyPair to JcaX509CertificateConverter().getCertificate(holder)
	}

	val (moraviaKeys, moravia) = issue("\"Moravia\"", 1)
	val (acmeKeys, acme) = issue("ACME, s.r.o.", 2)
	val issuerName = """CN=Example CA,O=Example\, a.s.,C=CZ"""

	val keystore = createTempFile("certificate-names", ".p12")
	afterSpec { keystore.deleteIfExists() }
	val store = KeyStore.getInstance("PKCS12").apply {
		load(null, null)
		setKeyEntry("moravia", moraviaKeys.private, password.toCharArray(), arrayOf(moravia))
		setKeyEntry("acme", acmeKeys.private, password.toCharArray(), arrayOf(acme))
	}
	keystore.outputStream().use { store.store(it, password.toCharArray()) }
	val file = TokenInfo(
		id = "keystore-${keystore.name}",
		name = keystore.name,
		type = TokenType.FILE,
		path = keystore.absolutePathString(),
		requiresPin = false,
	)

	val card = TokenInfo(
		id = pkcs11TokenId("SN-NAMES"),
		name = "Card",
		type = TokenType.PKCS11,
		path = libraryPath,
		requiresPin = true,
		pkcs11SlotId = 1L,
	)
	val probeOutput = listOf(
		"Card\tSN-NAMES\t1",
		"CERT\t1\t01\t${Base64.encode("label".encodeToByteArray())}\t${Base64.encode(moravia.encoded)}",
		Pkcs11Prober.OUTPUT_TERMINATOR,
	).joinToString("\n")
	val parser = Pkcs11SubprocessProber()
	val prober = mockk<Pkcs11Prober> {
		every { runCertProbe(libraryPath, any()) } returns
			Pkcs11SubprocessResult.Success(pid = 1L, stdout = probeOutput)
		every { parseIdentities(any(), any()) } answers { parser.parseIdentities(firstArg(), secondArg()) }
	}
	val discoverer = mockk<Pkcs11Discoverer> { every { discoveryRunning } returns MutableStateFlow(false) }
	val service = DssTokenService(mockk<PasswordCallback>(), pkcs11Discoverer = discoverer, prober = prober)

	test("a certificate listed from a file gives its subject and issuer as RFC 2253 writes them") {
		val listed = service.loadCertificatesSilent(file, password.sensitive()).shouldBeRight()

		listed.map { it.subjectDN to it.issuerDN } shouldContainExactlyInAnyOrder listOf(
			"""CN=\"Moravia\",O=Example,C=CZ""" to issuerName,
			"""CN=ACME\, s.r.o.,O=Example,C=CZ""" to issuerName,
		)
	}

	test("the common name a certificate listed from a file shows is the one in its alias") {
		val listed = service.loadCertificatesSilent(file, password.sensitive()).shouldBeRight()

		listed.map { commonNameOf(it.subjectDN) to it.alias } shouldContainExactlyInAnyOrder listOf(
			"\"Moravia\"" to "\"Moravia\"-1@${file.id}",
			"ACME, s.r.o." to "ACME, s.r.o.-2@${file.id}",
		)
	}

	test("a certificate listed from a file selects its own key, not the file's first") {
		val listed = service.loadCertificatesSilent(file, password.sensitive()).shouldBeRight()

		Pkcs12SignatureToken(keystore.toFile(), KeyStore.PasswordProtection(password.toCharArray())).use { token ->
			val keys = token.keys
			val first = keys.first().certificate.certificate.serialNumber.toString()
			val chosen = listed.single { it.serialNumber != first }

			selectSigningKeyByAlias(keys, chosen.alias, file).shouldBeRight()
				?.certificate?.certificate?.serialNumber?.toString() shouldBe chosen.serialNumber
		}
	}

	test("a certificate listed from a token without logging in gives the same names") {
		val listed = service.listCertificatesNoLogin(card).shouldBeRight().single()

		listed.subjectDN shouldBe """CN=\"Moravia\",O=Example,C=CZ"""
		listed.issuerDN shouldBe issuerName
		listed.alias shouldBe "${commonNameOf(listed.subjectDN)}-1@${card.id}"
	}

	test("a certificate gives the type and size of its key, listed from a file and from a token without logging in") {
		val fromFile = service.loadCertificatesSilent(file, password.sensitive()).shouldBeRight()
		val fromToken = service.listCertificatesNoLogin(card).shouldBeRight()

		(fromFile + fromToken).map { it.keyAlgorithm to it.keySize } shouldBe List(3) { "EC" to 256 }
	}
})
